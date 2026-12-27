/*
 ** video.h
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

#ifndef VIDEO_H
#define VIDEO_H

#include <vector>

class Bitmap;
struct VideoPrivate;

/* A set of animation frames with transparency, stored as an AV1 video (IVF
 * file) and read in any order. A picture of the video holds one or more
 * "parts": a rectangle of colours, multiplied by the opacity, and a rectangle
 * of the same size elsewhere in the picture whose brightness is the opacity.
 * A part can also have a single colour of its own instead of the first one.
 *
 * Frames are decoded and converted by a thread of the video: the caller only
 * uploads them, and waits when a frame was not asked for early enough. */
class Video
{
public:
    struct Part
    {
        bool flat;          /* one colour (r, g, b) for the whole part */
        int r, g, b;
        int colorX, colorY; /* colours in the picture, when not flat */
        int alphaX, alphaY; /* opacities in the picture */
        int w, h;
    };

    /* Throws an Exception when the file can't be read or a part leaves the picture */
    Video(const char *filename, const std::vector<Part> &parts);
    ~Video();

    int width() const;
    int height() const;
    int frameCount() const;
    int partCount() const;

    /* Frames that will be needed soon, most urgent first; replaces the
     * previous wishes. Returns at once. */
    void prepare(const std::vector<int> &frames);

    /* Whether a frame is ready: draw would not wait */
    bool isReady(int frame);

    /* Writes a part of a frame in the bitmap at (x, y), opacity included;
     * needs the GL context. The part must fit in the bitmap. */
    void draw(Bitmap &bitmap, int frame, int part, int x, int y);

private:
    Video(const Video &);
    Video &operator=(const Video &);

    VideoPrivate *p;
};

#endif // VIDEO_H
