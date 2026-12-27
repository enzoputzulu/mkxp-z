/*
 ** video.cpp
 **
 ** This file is part of mkxp.
 **
 ** mkxp is free software: you can redistribute it and/or modify
 ** it under the terms of the GNU General Public License as published by
 ** the Free Software Foundation, either version 2 of the License, or
 ** (at your option) any later version.
 **
 ** mkxp is distributed in the hope that it will be useful,
 ** but WITHOUT ANY WARRANTY; without even the implied warranty of
 ** MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 ** GNU General Public License for more details.
 **
 ** You should have received a copy of the GNU General Public License
 ** along with mkxp.  If not, see <http://www.gnu.org/licenses/>.
 */

#include "video.h"

#include "bitmap.h"
#include "etc-internal.h"
#include "exception.h"
#include "filesystem.h"
#include "sharedstate.h"

#include <dav1d/dav1d.h>
#include <SDL_cpuinfo.h>
#include <SDL_mutex.h>
#include <SDL_rwops.h>
#include <SDL_thread.h>

#include <algorithm>
#include <errno.h>
#include <map>
#include <set>
#include <stdint.h>
#include <string.h>
#include <string>

/* Decoded frames kept besides those that were asked for */
static const size_t SPARE_FRAMES = 3;
/* Below and above these opacities a pixel is empty or opaque: the video is
 * not lossless, and a sprite must not leave a faint veil around it */
static const int ALPHA_EMPTY = 3;
static const int ALPHA_FULL = 252;
static const size_t MAX_FILE_SIZE = 256 * 1024 * 1024;

namespace {

struct LockGuard
{
    SDL_mutex *m;
    LockGuard(SDL_mutex *mutex) : m(mutex) { SDL_LockMutex(m); }
    ~LockGuard() { SDL_UnlockMutex(m); }
};

struct Packet
{
    size_t offset, size;
    int key; /* frame to start from to decode this one */
};

/* A decoded frame: the pixels of each part, RGBA, opacity not multiplied */
struct Pixels
{
    std::vector<std::vector<uint8_t> > parts;
    unsigned lastUse;
};

inline uint32_t le32(const uint8_t *b)
{
    return b[0] | (b[1] << 8) | (b[2] << 16) | ((uint32_t) b[3] << 24);
}

inline uint32_t le16(const uint8_t *b)
{
    return b[0] | (b[1] << 8);
}

void keepData(const uint8_t *, void *) {}

inline int clamp255(int v)
{
    return v < 0 ? 0 : v > 255 ? 255 : v;
}

/* BT.709, full range. Colours were multiplied by the opacity: divide them. */
void convert(const Dav1dPicture &pic, const Video::Part &part, uint8_t *dst)
{
    const int sx = pic.p.layout == DAV1D_PIXEL_LAYOUT_I444 ? 0 : 1;
    const int sy = pic.p.layout == DAV1D_PIXEL_LAYOUT_I420 ? 1 : 0;
    const bool gray = pic.p.layout == DAV1D_PIXEL_LAYOUT_I400;
    const uint8_t *planeY = (const uint8_t *) pic.data[0];
    const uint8_t *planeU = (const uint8_t *) pic.data[1];
    const uint8_t *planeV = (const uint8_t *) pic.data[2];

    for (int y = 0; y < part.h; ++y)
    {
        const uint8_t *a = planeY + (part.alphaY + y) * pic.stride[0] + part.alphaX;

        if (part.flat)
        {
            for (int x = 0; x < part.w; ++x, dst += 4)
            {
                dst[0] = part.r;
                dst[1] = part.g;
                dst[2] = part.b;
                dst[3] = a[x] < ALPHA_EMPTY ? 0 : a[x];
            }
            continue;
        }

        const int cy = part.colorY + y;
        const uint8_t *l = planeY + cy * pic.stride[0] + part.colorX;
        const uint8_t *u = gray ? 0 : planeU + (cy >> sy) * pic.stride[1];
        const uint8_t *v = gray ? 0 : planeV + (cy >> sy) * pic.stride[1];

        for (int x = 0; x < part.w; ++x, dst += 4)
        {
            int alpha = a[x];

            if (alpha < ALPHA_EMPTY)
            {
                memset(dst, 0, 4);
                continue;
            }

            const int cx = (part.colorX + x) >> sx;
            const int cb = gray ? 0 : u[cx] - 128;
            const int cr = gray ? 0 : v[cx] - 128;
            const int lum = (l[x] << 16) + (1 << 15);
            int r = (lum + 103206 * cr) >> 16;
            int g = (lum - 12276 * cb - 30679 * cr) >> 16;
            int b = (lum + 121609 * cb) >> 16;

            if (alpha < ALPHA_FULL)
            {
                r = r * 255 / alpha;
                g = g * 255 / alpha;
                b = b * 255 / alpha;
            }
            else
            {
                alpha = 255;
            }

            dst[0] = clamp255(r);
            dst[1] = clamp255(g);
            dst[2] = clamp255(b);
            dst[3] = alpha;
        }
    }
}

} // namespace

struct VideoPrivate
{
    std::string name;
    std::vector<uint8_t> file;
    std::vector<Packet> packets;
    std::vector<Video::Part> parts;
    int width, height;

    /* Only used by the thread */
    Dav1dContext *decoder;
    int position; /* last decoded frame, -1 at the start */

    /* Shared, under the lock */
    SDL_mutex *mutex;
    SDL_cond *wakeUp; /* for the thread: new wishes, or the end */
    SDL_cond *ready;  /* for draw: a frame is there, or failed */
    SDL_Thread *thread;
    bool quit;
    int urgent; /* frame draw waits for or is using, -1 if none */
    std::vector<int> wishes;
    std::map<int, Pixels *> frames;
    std::vector<Pixels *> pool; /* buffers to use again */
    std::set<int> failed;
    unsigned clock;

    VideoPrivate()
        : width(0), height(0), decoder(0), position(-1),
          mutex(0), wakeUp(0), ready(0), thread(0),
          quit(false), urgent(-1), clock(0)
    {}

    ~VideoPrivate()
    {
        if (thread)
        {
            SDL_LockMutex(mutex);
            quit = true;
            SDL_CondSignal(wakeUp);
            SDL_UnlockMutex(mutex);
            SDL_WaitThread(thread, 0);
        }

        if (decoder)
            dav1d_close(&decoder);

        for (std::map<int, Pixels *>::iterator i = frames.begin(); i != frames.end(); ++i)
            delete i->second;
        for (size_t i = 0; i < pool.size(); ++i)
            delete pool[i];

        SDL_DestroyCond(wakeUp);
        SDL_DestroyCond(ready);
        SDL_DestroyMutex(mutex);
    }

    void fail(const char *why)
    {
        throw Exception(Exception::MKXPError, "Video '%s': %s", name.c_str(), why);
    }

    void readFile()
    {
        SDL_RWops ops;
        shState->fileSystem().openReadRaw(ops, name.c_str());
        Sint64 size = SDL_RWsize(&ops);

        if (size > 0 && (size_t) size <= MAX_FILE_SIZE)
        {
            file.resize((size_t) size);
            if (SDL_RWread(&ops, &file[0], 1, file.size()) != file.size())
                file.clear();
        }

        SDL_RWclose(&ops);

        if (file.empty())
            fail("unable to read the file");
    }

    void readPackets()
    {
        if (file.size() < 32 || memcmp(&file[0], "DKIF", 4) || memcmp(&file[8], "AV01", 4))
            fail("not an AV1 video in an IVF file");

        size_t at = le16(&file[6]);
        int key = -1;

        while (at + 12 <= file.size())
        {
            Packet packet;
            packet.size = le32(&file[at]);
            packet.offset = at + 12;

            if (packet.size == 0 || packet.size > file.size() - packet.offset)
                fail("truncated file");

            /* The encoder writes the sequence header with every key frame */
            Dav1dSequenceHeader header;
            if (dav1d_parse_sequence_header(&header, &file[packet.offset], packet.size) == 0)
            {
                key = (int) packets.size();
                if (key == 0)
                {
                    width = header.max_width;
                    height = header.max_height;
                    if (header.hbd)
                        fail("more than 8 bits per component");
                }
                else if (header.max_width != width || header.max_height != height)
                {
                    fail("the size changes");
                }
            }

            if (key < 0)
                fail("the first frame is not a key frame");

            packet.key = key;
            packets.push_back(packet);
            at = packet.offset + packet.size;
        }

        if (packets.empty())
            fail("no frame");
    }

    static bool inside(int x, int y, int w, int h, int width, int height)
    {
        return x >= 0 && y >= 0 && w > 0 && h > 0 && w <= width && h <= height &&
               x <= width - w && y <= height - h;
    }

    void checkParts()
    {
        for (size_t i = 0; i < parts.size(); ++i)
        {
            const Video::Part &p = parts[i];
            if (!inside(p.alphaX, p.alphaY, p.w, p.h, width, height) ||
                (!p.flat && !inside(p.colorX, p.colorY, p.w, p.h, width, height)))
                fail("a part leaves the picture");
        }
    }

    void openDecoder()
    {
        Dav1dSettings settings;
        dav1d_default_settings(&settings);
        settings.n_threads = std::max(1, std::min(2, SDL_GetCPUCount() / 2));
        settings.max_frame_delay = 1; /* every packet gives its frame at once */
        settings.logger.callback = 0;

        if (dav1d_open(&decoder, &settings) < 0)
            fail("unable to start the decoder");
    }

    /* --- Thread --- */

    bool decodePacket(int frame, Dav1dPicture &pic)
    {
        const Packet &packet = packets[frame];
        Dav1dData data;
        memset(&data, 0, sizeof(data));

        if (dav1d_data_wrap(&data, &file[packet.offset], packet.size, keepData, 0) < 0)
            return false;

        bool got = false;

        while (true)
        {
            if (data.sz > 0)
            {
                int sent = dav1d_send_data(decoder, &data);
                if (sent < 0 && sent != DAV1D_ERR(EAGAIN))
                    break;
            }

            Dav1dPicture next;
            memset(&next, 0, sizeof(next));
            int res = dav1d_get_picture(decoder, &next);

            if (res == 0)
            {
                if (got)
                    dav1d_picture_unref(&pic);
                pic = next;
                got = true;
            }
            else if (res != DAV1D_ERR(EAGAIN) || data.sz == 0)
            {
                break;
            }
        }

        if (data.sz > 0)
        {
            dav1d_data_unref(&data);
            if (got)
                dav1d_picture_unref(&pic);
            return false;
        }

        return got;
    }

    bool decode(int frame, Pixels &out)
    {
        int from = position + 1;

        if (frame <= position || packets[frame].key > from)
            from = packets[frame].key;
        if (from != position + 1 || position < 0)
            dav1d_flush(decoder);

        for (int i = from; i <= frame; ++i)
        {
            Dav1dPicture pic;
            memset(&pic, 0, sizeof(pic));

            if (!decodePacket(i, pic))
            {
                position = -1;
                return false;
            }

            position = i;

            bool good = pic.p.w == width && pic.p.h == height && pic.p.bpc == 8;

            if (good && i == frame)
            {
                out.parts.resize(parts.size());
                for (size_t k = 0; k < parts.size(); ++k)
                {
                    out.parts[k].resize((size_t) parts[k].w * parts[k].h * 4);
                    convert(pic, parts[k], &out.parts[k][0]);
                }
            }

            dav1d_picture_unref(&pic);

            if (!good)
                return false;
        }

        return true;
    }

    bool wanted(int frame) const
    {
        return frame == urgent ||
               std::find(wishes.begin(), wishes.end(), frame) != wishes.end();
    }

    bool missing(int frame) const
    {
        return !frames.count(frame) && !failed.count(frame);
    }

    /* Next frame to decode, -1 if there is nothing to do */
    int nextFrame() const
    {
        if (urgent >= 0 && missing(urgent))
            return urgent;

        for (size_t i = 0; i < wishes.size(); ++i)
            if (missing(wishes[i]))
                return wishes[i];

        return -1;
    }

    /* A buffer, taken from the oldest frame nobody wants if there are enough */
    Pixels *takeBuffer()
    {
        size_t spare = 0;
        std::map<int, Pixels *>::iterator oldest = frames.end();

        for (std::map<int, Pixels *>::iterator i = frames.begin(); i != frames.end(); ++i)
        {
            if (wanted(i->first))
                continue;

            ++spare;
            if (oldest == frames.end() || (int) (i->second->lastUse - oldest->second->lastUse) < 0)
                oldest = i;
        }

        if (spare > SPARE_FRAMES)
        {
            pool.push_back(oldest->second);
            frames.erase(oldest);
        }

        if (pool.empty())
            return new Pixels();

        Pixels *pixels = pool.back();
        pool.pop_back();
        return pixels;
    }

    void run()
    {
        SDL_LockMutex(mutex);

        while (!quit)
        {
            int frame = nextFrame();

            if (frame < 0)
            {
                SDL_CondWait(wakeUp, mutex);
                continue;
            }

            Pixels *pixels = takeBuffer();

            SDL_UnlockMutex(mutex);
            bool good = decode(frame, *pixels);
            SDL_LockMutex(mutex);

            if (good)
            {
                pixels->lastUse = ++clock;
                frames[frame] = pixels;
            }
            else
            {
                pool.push_back(pixels);
                failed.insert(frame);
            }

            SDL_CondSignal(ready);
        }

        SDL_UnlockMutex(mutex);
    }

    static int threadFunction(void *data)
    {
        static_cast<VideoPrivate *>(data)->run();
        return 0;
    }
};

Video::Video(const char *filename, const std::vector<Part> &parts)
{
    p = new VideoPrivate();

    try
    {
        p->name = filename;
        p->parts = parts;
        p->readFile();
        p->readPackets();
        p->checkParts();
        p->openDecoder();

        p->mutex = SDL_CreateMutex();
        p->wakeUp = SDL_CreateCond();
        p->ready = SDL_CreateCond();
        if (p->mutex && p->wakeUp && p->ready)
            p->thread = SDL_CreateThread(VideoPrivate::threadFunction, "video", p);
        if (!p->thread)
            p->fail("unable to start the thread");
    }
    catch (...)
    {
        delete p;
        throw;
    }
}

Video::~Video()
{
    delete p;
}

int Video::width() const { return p->width; }
int Video::height() const { return p->height; }
int Video::frameCount() const { return (int) p->packets.size(); }
int Video::partCount() const { return (int) p->parts.size(); }

void Video::prepare(const std::vector<int> &frames)
{
    LockGuard lock(p->mutex);
    p->wishes.clear();

    for (size_t i = 0; i < frames.size(); ++i)
        if (frames[i] >= 0 && frames[i] < frameCount())
            p->wishes.push_back(frames[i]);

    SDL_CondSignal(p->wakeUp);
}

bool Video::isReady(int frame)
{
    LockGuard lock(p->mutex);
    return p->frames.count(frame) > 0;
}

void Video::draw(Bitmap &bitmap, int frame, int part, int x, int y)
{
    if (frame < 0 || frame >= frameCount() || part < 0 || part >= partCount())
        throw Exception(Exception::MKXPError, "Video '%s': no such frame or part", p->name.c_str());

    const Part &rect = p->parts[part];

    if (!VideoPrivate::inside(x, y, rect.w, rect.h, bitmap.width(), bitmap.height()))
        throw Exception(Exception::MKXPError, "Video '%s': the part leaves the bitmap", p->name.c_str());

    const uint8_t *pixels = 0;

    {
        LockGuard lock(p->mutex);

        /* The frame stays in place as long as it is the urgent one */
        p->urgent = frame;
        if (p->missing(frame))
            SDL_CondSignal(p->wakeUp);
        while (p->missing(frame))
            SDL_CondWait(p->ready, p->mutex);

        std::map<int, Pixels *>::iterator i = p->frames.find(frame);
        if (i != p->frames.end())
        {
            i->second->lastUse = ++p->clock;
            pixels = &i->second->parts[part][0];
        }
    }

    if (!pixels)
        throw Exception(Exception::MKXPError, "Video '%s': frame %d is damaged", p->name.c_str(), frame);

    bitmap.replaceRegion(IntRect(x, y, rect.w, rect.h), pixels);
}
