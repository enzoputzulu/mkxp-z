/*
 ** video-binding.cpp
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


/* Ruby class Video: animation frames with transparency, read in any order.
 *
 *   v = Video.new("Graphics/gengar.ivf", [
 *         [0, 0, 0, 480, 600, 480],              # colours at (0, 0), opacity at (0, 480), 600 x 480
 *         [Color.new(28, 30, 46), 0, 960, 80, 40] # one colour, opacity at (0, 960), 80 x 40
 *       ])
 *   v.width; v.height; v.length     # size of the picture, number of frames
 *   v.prepare([12, 13, 14])         # decodes them behind the scenes, in this order
 *   v.ready?(12)
 *   v.draw(bitmap, 12, 0, 0, 0)     # part 0 of frame 12 in the bitmap, at (0, 0)
 *   v.dispose; v.disposed?
 *
 * The file is AV1, 8 bits, BT.709 full range, in an IVF container; colours are
 * multiplied by the opacity. draw replaces the pixels, it does not blend.
 * Video::API is the version of this interface. */

#include "binding-types.h"
#include "binding-util.h"
#include "sharedstate.h"
#include "graphics.h"
#include "bitmap.h"
#include "etc.h"
#include "video.h"
#include "exception.h"

#include <string>
#include <vector>

#if RAPI_FULL > 187
DEF_TYPE(Video);
#else
DEF_ALLOCFUNC(Video);
#endif

static const long MAX_PARTS = 8;
static const long MAX_WISHES = 32;

static Video *rawVideo(VALUE self)
{
#if RAPI_FULL > 187
    return static_cast<Video *>(RTYPEDDATA_DATA(self));
#else
    return static_cast<Video *>(DATA_PTR(self));
#endif
}

static Video *videoData(VALUE self)
{
    Video *v = rawVideo(self);
    if (!v)
        rb_raise(getRbData()->exc[RGSS], "disposed video");

    return v;
}

/* Runs f() and turns a C++ Exception into a Ruby one once every C++ object of
 * this frame is gone (rb_raise jumps over destructors). */
template<typename F>
static void guarded(bool graphics, F f)
{
    VALUE excClass = Qnil, msg = Qnil;

    if (graphics)
        GFX_LOCK;
    try {
        f();
    } catch (const Exception &exc) {
        excClass = exc.type == Exception::NoFileError ? getRbData()->exc[ErrnoENOENT] : getRbData()->exc[MKXP];
        msg = rb_str_new_cstr(exc.msg.c_str());
    }
    if (graphics)
        GFX_UNLOCK;

    if (!NIL_P(msg))
        rb_exc_raise(rb_exc_new_str(excClass, msg));
}

/* [colour x, colour y, opacity x, opacity y, w, h] or [Color, opacity x, opacity y, w, h] */
static Video::Part readPart(VALUE v)
{
    if (!RB_TYPE_P(v, RUBY_T_ARRAY))
        rb_raise(rb_eTypeError, "a part is an array");

    Video::Part part = Video::Part();
    long len = RARRAY_LEN(v);
    long at = 0;
    int n[6] = {0, 0, 0, 0, 0, 0};

    if (len == 5)
    {
        Color *c = getPrivateDataCheck<Color>(rb_ary_entry(v, 0), ColorType);
        part.flat = true;
        part.r = (int) c->red;
        part.g = (int) c->green;
        part.b = (int) c->blue;
        at = 1;
    }
    else if (len != 6)
    {
        rb_raise(rb_eArgError, "a part has 6 numbers, or a color and 4 numbers");
    }

    for (long i = at; i < len; ++i)
        n[i - at + (part.flat ? 2 : 0)] = NUM2INT(rb_ary_entry(v, i));

    part.colorX = n[0];
    part.colorY = n[1];
    part.alphaX = n[2];
    part.alphaY = n[3];
    part.w = n[4];
    part.h = n[5];

    return part;
}

RB_METHOD(videoInitialize) {
    if (argc != 2)
        rb_raise(rb_eArgError, "wrong number of arguments (%d for 2)", argc);
    VALUE name = argv[0];
    SafeStringValue(name);
    if (!RB_TYPE_P(argv[1], RUBY_T_ARRAY))
        rb_raise(rb_eTypeError, "Argument 1: Expected array");
    if (rawVideo(self))
        rb_raise(rb_eRuntimeError, "video already initialized");

    long count = RARRAY_LEN(argv[1]);
    if (count < 1 || count > MAX_PARTS)
        rb_raise(rb_eArgError, "a video has 1 to %ld parts", MAX_PARTS);

    Video::Part parts[MAX_PARTS];
    for (long i = 0; i < count; ++i)
        parts[i] = readPart(rb_ary_entry(argv[1], i));

    const char *path = StringValueCStr(name);
    Video *v = 0;
    guarded(false, [&] { v = new Video(path, std::vector<Video::Part>(parts, parts + count)); });

    setPrivateData(self, v);

    return self;
}

RB_METHOD(videoWidth) {
    RB_UNUSED_PARAM;
    return INT2NUM(videoData(self)->width());
}

RB_METHOD(videoHeight) {
    RB_UNUSED_PARAM;
    return INT2NUM(videoData(self)->height());
}

RB_METHOD(videoLength) {
    RB_UNUSED_PARAM;
    return INT2NUM(videoData(self)->frameCount());
}

RB_METHOD(videoPrepare) {
    if (argc != 1)
        rb_raise(rb_eArgError, "wrong number of arguments (%d for 1)", argc);
    Video *v = videoData(self);
    if (!RB_TYPE_P(argv[0], RUBY_T_ARRAY))
        rb_raise(rb_eTypeError, "Argument 0: Expected array");

    int frames[MAX_WISHES];
    long count = std::min(RARRAY_LEN(argv[0]), MAX_WISHES);
    for (long i = 0; i < count; ++i)
        frames[i] = NUM2INT(rb_ary_entry(argv[0], i));

    guarded(false, [&] { v->prepare(std::vector<int>(frames, frames + count)); });

    return self;
}

RB_METHOD(videoReady) {
    if (argc != 1)
        rb_raise(rb_eArgError, "wrong number of arguments (%d for 1)", argc);
    Video *v = videoData(self);

    return rb_bool_new(v->isReady(NUM2INT(argv[0])));
}

RB_METHOD(videoDraw) {
    if (argc != 5)
        rb_raise(rb_eArgError, "draw(bitmap, frame, part, x, y)");

    Video *v = videoData(self);
    Bitmap *b = getPrivateDataCheck<Bitmap>(argv[0], BitmapType);
    if (!b || b->isDisposed())
        rb_raise(getRbData()->exc[RGSS], "disposed bitmap");

    int n[4];
    for (int i = 0; i < 4; ++i)
        n[i] = NUM2INT(argv[i + 1]);

    guarded(true, [&] { v->draw(*b, n[0], n[1], n[2], n[3]); });

    return self;
}

RB_METHOD(videoDispose) {
    RB_UNUSED_PARAM;
    setPrivateData(self, 0); /* frees the video */

    return Qnil;
}

RB_METHOD(videoDisposed) {
    RB_UNUSED_PARAM;
    return rb_bool_new(rawVideo(self) == 0);
}

void videoBindingInit() {
    VALUE klass = rb_define_class("Video", rb_cObject);
#if RAPI_FULL > 187
    rb_define_alloc_func(klass, classAllocate<&VideoType>);
#else
    rb_define_alloc_func(klass, VideoAllocate);
#endif

    rb_define_const(klass, "API", INT2FIX(1));

    _rb_define_method(klass, "initialize", videoInitialize);
    _rb_define_method(klass, "width", videoWidth);
    _rb_define_method(klass, "height", videoHeight);
    _rb_define_method(klass, "length", videoLength);
    _rb_define_method(klass, "prepare", videoPrepare);
    _rb_define_method(klass, "ready?", videoReady);
    _rb_define_method(klass, "draw", videoDraw);
    _rb_define_method(klass, "dispose", videoDispose);
    _rb_define_method(klass, "disposed?", videoDisposed);
}
