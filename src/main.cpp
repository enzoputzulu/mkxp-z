/*
** main.cpp
**
** This file is part of mkxp.
**
** Copyright (C) 2013 - 2021 Amaryllis Kulla <ancurio@mapleshrine.eu>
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

#ifndef VK_NO_PROTOTYPES
#  define VK_NO_PROTOTYPES
#endif

#include "icon.png.xxd"

#include <alc.h>
#include <alext.h>

#include <SDL.h>
#include <SDL_image.h>
#include <SDL_sound.h>
#include <SDL_ttf.h>

#include <cassert>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <string>
#include <unistd.h>

#ifdef __ANDROID__
#include <android/log.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/uio.h>
#include <time.h>
#endif

#include "binding.h"
#include "sharedstate.h"
#include "eventthread.h"
#include "util/debugwriter.h"
#include "util/exception.h"
#include "display/gl/gl-debug.h"
#include "display/gl/gl-fun.h"

#include "filesystem/filesystem.h"

#include "system/system.h"

#if defined(__WIN32__)
#include "resource.h"
#include <processenv.h>
#include <winsock2.h>
#include "util/win-consoleutils.h"

// Try to work around buggy GL drivers that tend to be in Optimus laptops
// by forcing MKXP to use the dedicated card instead of the integrated one
#include <windows.h>
extern "C" {
__declspec(dllexport) DWORD NvOptimusEnablement = 0x00000001;
__declspec(dllexport) int AmdPowerXpressRequestHighPerformance = 1;
}
#endif

#ifdef MKXPZ_STEAM
#include "steamshim_child.h"
#endif

#ifdef __APPLE__
#include <Availability.h>
#include "TouchBar.h"
#endif

#if !defined(__ANDROID__) && !defined(__APPLE__) && !defined(_WIN32)
#  define MKXPZ_CHECK_FOR_WAYLAND_SUPPORT
#endif

#if defined(MKXPZ_HAVE_ANGLE) && defined(MKXPZ_HAVE_ANGLE_VULKAN)
#  define MKXPZ_CHECK_FOR_LAVAPIPE
#  include <volk.h>
#endif

#ifndef MKXPZ_INIT_GL_LATER
#define GLINIT_SHOWERROR(s) showInitError(s)
#else
#define GLINIT_SHOWERROR(s) rgssThreadError(threadData, s)
#endif

#ifdef MKXPZ_HAVE_ANGLE
bool mkxp_use_angle = true;
#endif // MKXPZ_HAVE_ANGLE

static void rgssThreadError(RGSSThreadData *rtData, const std::string &msg);
static void showInitError(const std::string &msg);

static void mkxp_setenv(const char *key, const char *value) {
#ifdef _WIN32
  SetEnvironmentVariableA(key, value);
#else
  if (value != nullptr) {
    setenv(key, value, true);
  } else {
    unsetenv(key);
  }
#endif
}

static inline const char *glGetStringInt(GLenum name) {
  return (const char *)gl.GetString(name);
}

static void printGLInfo() {
  const std::string renderer(glGetStringInt(GL_RENDERER));
  const std::string version(glGetStringInt(GL_VERSION));

  Debug() << "GL Vendor    :" << glGetStringInt(GL_VENDOR);
  Debug() << "GL Renderer  :" << renderer;
  Debug() << "GL Version   :" << version;
  Debug() << "GLSL Version :" << glGetStringInt(GL_SHADING_LANGUAGE_VERSION);

  GLint maxTexSize = 0;
  gl.GetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTexSize);
  Debug() << "GL Max Tex.  :" << maxTexSize;
}

static SDL_GLContext initGL(SDL_Window *win, Config &conf,
                            RGSSThreadData *threadData);

int rgssThreadFun(void *userdata) {
  RGSSThreadData *threadData = static_cast<RGSSThreadData *>(userdata);

#ifdef MKXPZ_INIT_GL_LATER
  threadData->glContext =
      initGL(threadData->window, threadData->config, threadData);
  if (!threadData->glContext)
    return 0;
#else
  SDL_GL_MakeCurrent(threadData->window, threadData->glContext);
#endif

  /* Setup AL context */
  static const ALCint attrs[] = {
    /* HRTF is explicitly disabled here because it results in poor-quality audio
     * when enabled (see https://github.com/mkxp-z/mkxp-z/issues/341). By
     * default, it's enabled when OpenAL Soft detects that the user is using
     * headphones for audio drivers that support detecting if the user is using
     * headphones, and disabled regardless of whether or not the user is using
     * headphones if the audio driver does not support this detection. The HRTF
     * is required for positional audio support, so we'll need to find a way
     * around the audio quality issues and inconsistent detection of whether or
     * not the user is using headphones once we have positional audio support. */
    ALC_HRTF_SOFT, ALC_FALSE,
    0
  };
  ALCcontext *alcCtx = alcCreateContext(threadData->alcDev, attrs);

  if (!alcCtx) {
    rgssThreadError(threadData, "Error creating OpenAL context");
    return 0;
  }

  alcMakeContextCurrent(alcCtx);

  try {
    SharedState::initInstance(threadData);
  } catch (const Exception &exc) {
    rgssThreadError(threadData, exc.msg);
    alcDestroyContext(alcCtx);

    return 0;
  }

  /* Start script execution */
  scriptBinding->execute();

  threadData->rqTermAck.set();
  threadData->ethread->requestTerminate();

  SharedState::finiInstance();

  alcDestroyContext(alcCtx);

  return 0;
}

static void printRgssVersion(int ver) {
  const char *const makers[] = {"", "XP", "VX", "VX Ace"};

  char buf[128];
  snprintf(buf, sizeof(buf), "RGSS version %d (RPG Maker %s)", ver,
           makers[ver]);

  Debug() << buf;
}

static void rgssThreadError(RGSSThreadData *rtData, const std::string &msg) {
  rtData->rgssErrorMsg = msg;
  rtData->ethread->requestTerminate();
  rtData->rqTermAck.set();
}

static void showInitError(const std::string &msg) {
  Debug() << msg;
  SDL_ShowSimpleMessageBox(SDL_MESSAGEBOX_ERROR, "mkxp-z", msg.c_str(), 0);
}

static void setupWindowIcon(const Config &conf, SDL_Window *win) {
  SDL_RWops *iconSrc;

  if (conf.iconPath.empty())
    iconSrc = SDL_RWFromConstMem(mkxp_assets_icon_png, mkxp_assets_icon_png_len);
  else
    iconSrc = SDL_RWFromFile(conf.iconPath.c_str(), "rb");

  SDL_Surface *iconImg = IMG_Load_RW(iconSrc, SDL_TRUE);

  if (iconImg) {
    SDL_SetWindowIcon(win, iconImg);
    SDL_FreeSurface(iconImg);
  }
}

static SDL_Window *initVideo(const Config &conf) {
  Uint32 winFlags = SDL_WINDOW_OPENGL | SDL_WINDOW_INPUT_FOCUS | SDL_WINDOW_ALLOW_HIGHDPI;

  if (conf.winResizable)
    winFlags |= SDL_WINDOW_RESIZABLE;
  if (conf.fullscreen)
    winFlags |= SDL_WINDOW_FULLSCREEN_DESKTOP;

  if (SDL_Init(SDL_INIT_VIDEO) < 0) {
    return nullptr;
  }

  SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GetHintBoolean(SDL_HINT_OPENGL_ES_DRIVER, SDL_FALSE) ? SDL_GL_CONTEXT_PROFILE_ES : SDL_GL_CONTEXT_PROFILE_CORE | SDL_GL_CONTEXT_PROFILE_COMPATIBILITY);

  SDL_Window *window = SDL_CreateWindow(conf.windowTitle.c_str(), SDL_WINDOWPOS_UNDEFINED, SDL_WINDOWPOS_UNDEFINED, conf.defScreenW, conf.defScreenH, winFlags);
  if (window == nullptr) {
    SDL_QuitSubSystem(SDL_INIT_VIDEO);
  }
  return window;
}

#ifdef __ANDROID__
/* Android discards what a native program writes to stdout and stderr: the
 * console lines of the game (puts, p, script errors) and the shader logs would
 * be lost. Both streams are sent to the system log (tag "mkxp-z") instead.
 *
 * A player cannot read the system log. When the app names a file in MKXPZ_LOG,
 * each line of the two streams and of Debug() is also added to it, with the
 * time since the start, so that the app can hand it over after a failure. */
static int androidLogPipe[2] = {-1, -1};
static int androidLogFile = -1;
static struct timespec androidLogStart;
/* A game that prints for hours must not fill the storage. A full file starts
 * again: what a game printed last is what tells why it failed. */
static const long androidLogSize = 8L << 20;
static long androidLogRoom = androidLogSize;
static pthread_mutex_t androidLogLock = PTHREAD_MUTEX_INITIALIZER;

void mkxpAndroidLog(int priority, const char *tag, const char *text) {
  __android_log_write(priority, tag, text);
  if (androidLogFile < 0)
    return;
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  double seconds = (double)(now.tv_sec - androidLogStart.tv_sec) + (double)(now.tv_nsec - androidLogStart.tv_nsec) / 1e9;
  char stamp[32];
  int stampLength = snprintf(stamp, sizeof(stamp), "[%9.3f] ", seconds);
  size_t length = strlen(text);
  long cost = (long)length + stampLength + 1;

  /* Lines come from two threads at least: the reader of stdout and stderr, and whoever calls Debug() */
  pthread_mutex_lock(&androidLogLock);
  if (cost > androidLogRoom) {
    static const char again[] = "(the log was full: it starts again here)\n";
    if (ftruncate(androidLogFile, 0) == 0 && write(androidLogFile, again, sizeof(again) - 1) > 0)
      androidLogRoom = androidLogSize;
  }
  androidLogRoom -= cost;
  struct iovec parts[3] = {
      {stamp, (size_t)stampLength},
      {const_cast<char *>(text), length},
      {const_cast<char *>("\n"), 1}};
  ssize_t written = writev(androidLogFile, parts, 3);
  (void)written;
  pthread_mutex_unlock(&androidLogLock);
}

static void *androidLogThread(void *) {
  std::string line;
  char buf[1024];
  ssize_t n;
  while ((n = read(androidLogPipe[0], buf, sizeof(buf))) > 0) {
    for (ssize_t i = 0; i < n; i++) {
      if (buf[i] == '\n') {
        mkxpAndroidLog(ANDROID_LOG_INFO, "mkxp-z", line.c_str());
        line.clear();
      } else {
        line += buf[i];
      }
    }
  }
  return nullptr;
}

static void androidRedirectStdio() {
  clock_gettime(CLOCK_MONOTONIC, &androidLogStart);
  const char *file = getenv("MKXPZ_LOG");
  if (file && *file)
    androidLogFile = open(file, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);

  setvbuf(stdout, nullptr, _IOLBF, 0);
  setvbuf(stderr, nullptr, _IONBF, 0);
  if (pipe(androidLogPipe) != 0)
    return;
  dup2(androidLogPipe[1], STDOUT_FILENO);
  dup2(androidLogPipe[1], STDERR_FILENO);
  pthread_t thread;
  if (pthread_create(&thread, nullptr, androidLogThread, nullptr) == 0)
    pthread_detach(thread);
}
#endif

int main(int argc, char *argv[]) {
#ifdef __ANDROID__
    androidRedirectStdio();
#endif
    SDL_SetHint(SDL_HINT_VIDEO_MINIMIZE_ON_FOCUS_LOSS, "0");
    SDL_SetHint(SDL_HINT_ACCELEROMETER_AS_JOYSTICK, "0");

    SDL_SetHint(SDL_HINT_IME_SHOW_UI, "1");

    SDL_SetHint(
      SDL_HINT_OPENGL_ES_DRIVER,
      SDL_GetHintBoolean(
        SDL_HINT_OPENGL_ES_DRIVER,
#ifdef MKXPZ_USE_GLES_BY_DEFAULT
        SDL_TRUE
#else
        SDL_FALSE
#endif // MKXPZ_USE_GLES_BY_DEFAULT
      ) != SDL_FALSE ? "1" : "0"
    );

#ifndef WORKDIR_CURRENT
    char dataDir[512]{};
#if defined(__linux__)
    char *tmp{};
    tmp = getenv("SRCDIR");
    if (tmp) {
      std::strncpy(dataDir, tmp, sizeof(dataDir));
    }
#endif
    if (!dataDir[0]) {
      std::strncpy(dataDir, mkxp_fs::getDefaultGameRoot().c_str(), sizeof(dataDir));
    }
    mkxp_fs::setCurrentDirectory(dataDir);
#endif

    /* now we load the config */
    Config conf;
    conf.read(argc, argv);
    if (conf.windowTitle.empty())
      conf.windowTitle = conf.game.title;

#ifdef __ANDROID__
    /* The window of an Android app is its screen: ask SDL to hide the system bars */
    conf.fullscreen = true;
    /* The key bindings menu (F1) is a second window, and an Android app has one */
    conf.enableSettings = false;
#endif

#if defined(__WIN32__)
    // Create a debug console in debug mode
    if (conf.winConsole) {
      if (setupWindowsConsole()) {
        reopenWindowsStreams();
      } else {
        char buf[200];
        snprintf(buf, sizeof(buf), "Error allocating console: %lu",
                GetLastError());
        showInitError(std::string(buf));
      }
    }
#endif

    /* initialize SDL first */
    if (SDL_Init(SDL_INIT_GAMECONTROLLER | SDL_INIT_TIMER) < 0) {
      showInitError(std::string("Error initializing SDL: ") + SDL_GetError());
      return 0;
    }

    SDL_Window *win = nullptr;

#ifdef MKXPZ_CHECK_FOR_WAYLAND_SUPPORT
    {
      const char *sdl_videodriver = SDL_GetHint(SDL_HINT_VIDEODRIVER);
      if (sdl_videodriver == nullptr || sdl_videodriver[0] == 0) {
        /* Select SDL's Wayland video driver if SDL_VIDEODRIVER is unset and Wayland support is available on the user's machine */
        void *wayland_client = SDL_LoadObject(MKXPZ_WAYLAND_CLIENT_SONAME);
        void *wayland_cursor = SDL_LoadObject(MKXPZ_WAYLAND_CURSOR_SONAME);
        void *wayland_egl = SDL_LoadObject(MKXPZ_WAYLAND_EGL_SONAME);
        void *xkbcommon = SDL_LoadObject(MKXPZ_XKBCOMMON_SONAME);
        if (
          wayland_client != nullptr
            && wayland_cursor != nullptr
            && wayland_egl != nullptr
            && xkbcommon != nullptr
        ) {
          void *(*_wl_display_connect)(const char *name) = reinterpret_cast<void *(*)(const char *name)>(SDL_LoadFunction(wayland_client, "wl_display_connect"));
          void (*_wl_display_disconnect)(void *display) = reinterpret_cast<void (*)(void *display)>(SDL_LoadFunction(wayland_client, "wl_display_disconnect"));
          void *(*_wl_cursor_image_get_buffer)(void *image) = reinterpret_cast<void *(*)(void *image)>(SDL_LoadFunction(wayland_cursor, "wl_cursor_image_get_buffer"));
          void (*_wl_cursor_theme_destroy)(void *theme) = reinterpret_cast<void (*)(void *theme)>(SDL_LoadFunction(wayland_cursor, "wl_cursor_theme_destroy"));
          void *(*_wl_cursor_theme_get_cursor)(void *theme, const char *name) = reinterpret_cast<void *(*)(void *theme, const char *name)>(SDL_LoadFunction(wayland_cursor, "wl_cursor_theme_get_cursor"));
          void *(*_wl_cursor_theme_load)(const char *name, int size, void *shm) = reinterpret_cast<void *(*)(const char *name, int size, void *shm)>(SDL_LoadFunction(wayland_cursor, "wl_cursor_theme_load"));
          void *(*_wl_egl_window_create)(void *surface, int width, int height) = reinterpret_cast<void *(*)(void *surface, int width, int height)>(SDL_LoadFunction(wayland_egl, "wl_egl_window_create"));
          void (*_wl_egl_window_destroy)(void *egl_window) = reinterpret_cast<void (*)(void *egl_window)>(SDL_LoadFunction(wayland_egl, "wl_egl_window_destroy"));
          void (*_wl_egl_window_resize)(void *egl_window, int width, int height, int dx, int dy) = reinterpret_cast<void (*)(void *egl_window, int width, int height, int dx, int dy)>(SDL_LoadFunction(wayland_egl, "wl_egl_window_resize"));
          void *(*_xkb_context_new)(int flags) = reinterpret_cast<void *(*)(int flags)>(SDL_LoadFunction(xkbcommon, "xkb_context_new"));
          void (*_xkb_context_unref)(void *context) = reinterpret_cast<void (*)(void *context)>(SDL_LoadFunction(xkbcommon, "xkb_context_unref"));
          if (
            _wl_display_connect != nullptr
              && _wl_display_disconnect != nullptr
              && _wl_cursor_image_get_buffer != nullptr
              && _wl_cursor_theme_destroy != nullptr
              && _wl_cursor_theme_get_cursor != nullptr
              && _wl_cursor_theme_load != nullptr
              && _wl_egl_window_create != nullptr
              && _wl_egl_window_destroy != nullptr
              && _wl_egl_window_resize != nullptr
              && _xkb_context_new != nullptr
              && _xkb_context_unref != nullptr
          ) {
            void *display = _wl_display_connect(nullptr);
            if (display != nullptr) {
              _wl_display_disconnect(display);
              SDL_SetHintWithPriority(SDL_HINT_VIDEODRIVER, "wayland", SDL_HINT_OVERRIDE);
            }
          }
        }
        if (xkbcommon != nullptr) {
          SDL_UnloadObject(xkbcommon);
        }
        if (wayland_cursor != nullptr) {
          SDL_UnloadObject(wayland_cursor);
        }
        if (wayland_client != nullptr) {
          SDL_UnloadObject(wayland_client);
        }
      }
      sdl_videodriver = SDL_GetHint(SDL_HINT_VIDEODRIVER);
      if (sdl_videodriver == nullptr || sdl_videodriver[0] == 0) {
        /* Select SDL's X11 video driver, with fallback to KMSDRM, if SDL_VIDEODRIVER is unset and X11 support is available on the user's machine */
        void *x11 = SDL_LoadObject(MKXPZ_X11_SONAME);
        void *xcursor = SDL_LoadObject(MKXPZ_XCURSOR_SONAME);
        void *xext = SDL_LoadObject(MKXPZ_XEXT_SONAME);
        void *xfixes = SDL_LoadObject(MKXPZ_XFIXES_SONAME);
        void *xi = SDL_LoadObject(MKXPZ_XI_SONAME);
        void *xrandr = SDL_LoadObject(MKXPZ_XRANDR_SONAME);
        if (
          x11 != nullptr
            && xcursor != nullptr
            && xext != nullptr
            && xfixes != nullptr
            && xi != nullptr
            && xrandr != nullptr
        ) {
          SDL_SetHintWithPriority(SDL_HINT_VIDEODRIVER, "x11,kmsdrm", SDL_HINT_OVERRIDE);
        }
        if (x11 != nullptr) {
          SDL_UnloadObject(x11);
        }
        if (xcursor != nullptr) {
          SDL_UnloadObject(xcursor);
        }
        if (xext != nullptr) {
          SDL_UnloadObject(xext);
        }
        if (xfixes != nullptr) {
          SDL_UnloadObject(xfixes);
        }
        if (xi != nullptr) {
          SDL_UnloadObject(xi);
        }
        if (xrandr != nullptr) {
          SDL_UnloadObject(xrandr);
        }
      }
      sdl_videodriver = SDL_GetHint(SDL_HINT_VIDEODRIVER);
      if (sdl_videodriver == nullptr || sdl_videodriver[0] == 0) {
        /* Otherwise, use KMSDRM */
        SDL_SetHintWithPriority(SDL_HINT_VIDEODRIVER, "kmsdrm", SDL_HINT_OVERRIDE);
      }

      /* Prevent ANGLE from using Wayland if we haven't selected SDL's Wayland video driver */
      sdl_videodriver = SDL_GetHint(SDL_HINT_VIDEODRIVER);
      assert(sdl_videodriver != nullptr && sdl_videodriver[0] != 0); /* Should already have been explicitly set by the Wayland check above */
      if (
        (sdl_videodriver[0] != 'W' && sdl_videodriver[0] != 'w')
          || (sdl_videodriver[1] != 'A' && sdl_videodriver[1] != 'a')
          || (sdl_videodriver[2] != 'Y' && sdl_videodriver[2] != 'y')
          || (sdl_videodriver[3] != 'L' && sdl_videodriver[3] != 'l')
          || (sdl_videodriver[4] != 'A' && sdl_videodriver[4] != 'a')
          || (sdl_videodriver[5] != 'N' && sdl_videodriver[5] != 'n')
          || (sdl_videodriver[6] != 'D' && sdl_videodriver[6] != 'd')
          || sdl_videodriver[7] != 0
      ) {
        mkxp_setenv("WAYLAND_DISPLAY", nullptr);
      }
    }
#endif // MKXPZ_CHECK_FOR_WAYLAND_SUPPORT

#ifdef MKXPZ_HAVE_ANGLE
    bool angle_allow_fallback = false;
    {
      const char *angle_default_platform = getenv("ANGLE_DEFAULT_PLATFORM");
      switch (conf.renderer) {
        default:
          angle_allow_fallback = true;
          if (angle_default_platform == nullptr || angle_default_platform[0] == 0) {
#  ifdef MKXPZ_HAVE_ANGLE_METAL
            mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "metal");
#  elif !defined(MKXPZ_HAVE_ANGLE_DIRECT3D9) && !defined(MKXPZ_HAVE_ANGLE_DIRECT3D11)
#    ifdef MKXPZ_HAVE_ANGLE_VULKAN
#      ifdef MKXPZ_CHECK_FOR_LAVAPIPE
            /* Check if ANGLE's Vulkan backend would use LLVMpipe. If so, use OpenGL instead. */
            mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "gl");
            VkResult result = volkInitialize();
            VkInstance instance;
            uint32_t physicalDeviceCount;
            std::vector<VkPhysicalDevice> physicalDevices;
            if (result == VK_SUCCESS) {
              static const VkApplicationInfo applicationInfo {
                /*sType=*/VK_STRUCTURE_TYPE_APPLICATION_INFO,
                /*pNext=*/nullptr,
                /*pApplicationName=*/"",
                /*applicationVersion=*/0,
                /*pEngineName=*/"",
                /*engineVersion=*/0,
                /*apiVersion=*/VK_API_VERSION_1_0,
              };
              static const VkInstanceCreateInfo instanceCreateInfo {
                /*sType=*/VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                /*pNext=*/nullptr,
                /*flags=*/0,
                /*pApplicationInfo=*/&applicationInfo,
                /*enabledLayerCount=*/0,
                /*ppEnabledLayerNames=*/nullptr,
                /*enabledExtensionCount=*/0,
                /*ppEnabledExtensionNames=*/nullptr,
              };
              result = vkCreateInstance(&instanceCreateInfo, nullptr, &instance);
            }
            if (result == VK_SUCCESS) {
              volkLoadInstance(instance);
              result = vkEnumeratePhysicalDevices(instance, &physicalDeviceCount, nullptr);
              if (result == VK_SUCCESS) {
                physicalDevices.resize(physicalDeviceCount);
                result = vkEnumeratePhysicalDevices(instance, &physicalDeviceCount, physicalDevices.data());
              }
              if (result == VK_SUCCESS && !physicalDevices.empty()) {
                VkPhysicalDeviceProperties physicalDeviceProperties;
                VkPhysicalDevice preferredPhysicalDevice = physicalDevices[0];
                const char *anglePreferredDevice = getenv("ANGLE_PREFERRED_DEVICE");
                if (anglePreferredDevice == nullptr) {
                  anglePreferredDevice = "";
                }
                for (VkPhysicalDevice physicalDevice : physicalDevices) {
                  vkGetPhysicalDeviceProperties(physicalDevice, &physicalDeviceProperties);
                  if (std::strcmp(physicalDeviceProperties.deviceName, anglePreferredDevice) == 0) {
                    preferredPhysicalDevice = physicalDevice;
                    break;
                  }
                }
                vkGetPhysicalDeviceProperties(preferredPhysicalDevice, &physicalDeviceProperties);
                if (std::strncmp(physicalDeviceProperties.deviceName, "llvmpipe ", sizeof "llvmpipe " - 1) != 0) {
                  mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "vulkan");
                }
              }
              vkDestroyInstance(instance, nullptr);
            }
#      else
            mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "vulkan");
#      endif // MKXPZ_CHECK_FOR_LAVAPIPE
#    else
            mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "gl");
#    endif // MKXPZ_HAVE_ANGLE_VULKAN
#  endif
          }
          break;
#ifdef MKXPZ_HAVE_ANGLE_NULL
        case 1:
          mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "null");
          break;
#endif // MKXPZ_HAVE_ANGLE_NULL
        case 2:
          mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "gl");
          break;
#ifdef MKXPZ_HAVE_ANGLE_VULKAN
        case 3:
          mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "vulkan");
          break;
#endif // MKXPZ_HAVE_ANGLE_VULKAN
#ifdef MKXPZ_HAVE_ANGLE_METAL
        case 4:
          mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "metal");
          break;
#elif defined(MKXPZ_HAVE_ANGLE_DIRECT3D9) || defined(MKXPZ_HAVE_ANGLE_DIRECT3D11)
        case 4:
          mkxp_setenv("ANGLE_DEFAULT_PLATFORM", nullptr);
          break;
#elif defined(MKXPZ_HAVE_ANGLE_VULKAN)
        case 4:
          mkxp_setenv("ANGLE_DEFAULT_PLATFORM", "vulkan");
          break;
#endif // MKXPZ_HAVE_ANGLE_METAL
      }
      angle_default_platform = getenv("ANGLE_DEFAULT_PLATFORM");
      if (angle_default_platform != nullptr && std::strcmp(angle_default_platform, "gl") == 0) {
        mkxp_use_angle = false;
      }
    }

    if (mkxp_use_angle) {
      bool sdl_hint_opengl_es_driver = SDL_GetHintBoolean(SDL_HINT_OPENGL_ES_DRIVER, SDL_FALSE);
      bool sdl_hint_video_x11_force_egl = SDL_GetHintBoolean(SDL_HINT_VIDEO_X11_FORCE_EGL, SDL_FALSE);
      SDL_SetHintWithPriority(SDL_HINT_OPENGL_ES_DRIVER, "1", SDL_HINT_OVERRIDE);
      SDL_SetHintWithPriority(SDL_HINT_VIDEO_X11_FORCE_EGL, "1", SDL_HINT_OVERRIDE);
      if (angle_allow_fallback && (win = initVideo(conf)) == nullptr) {
        // Try again without ANGLE
        mkxp_use_angle = false;
        SDL_SetHintWithPriority(SDL_HINT_OPENGL_ES_DRIVER, sdl_hint_opengl_es_driver ? "1" : "0", SDL_HINT_OVERRIDE);
        SDL_SetHintWithPriority(SDL_HINT_VIDEO_X11_FORCE_EGL, sdl_hint_video_x11_force_egl ? "1" : "0", SDL_HINT_OVERRIDE);
      }
    }
#endif // MKXPZ_HAVE_ANGLE

    if (win == nullptr && (win = initVideo(conf)) == nullptr) {
      showInitError(std::string("Error creating window: ") + SDL_GetError());
      return 0;
    }

    if (!EventThread::allocUserEvents()) {
      showInitError("Error allocating SDL user events");
      return 0;
    }

#ifdef MKXPZ_STEAM
    if (!STEAMSHIM_init()) {
      showInitError("Failed to initialize Steamworks. The application cannot "
                    "continue launching.");
      SDL_Quit();
      return 0;
    }
#endif

    assert(conf.rgssVersion >= 1 && conf.rgssVersion <= 3);
    printRgssVersion(conf.rgssVersion);

    int imgFlags = IMG_INIT_PNG | IMG_INIT_JPG;
    if (IMG_Init(imgFlags) != imgFlags) {
      showInitError(std::string("Error initializing SDL_image: ") +
                    SDL_GetError());
      SDL_Quit();

#ifdef MKXPZ_STEAM
      STEAMSHIM_deinit();
#endif

      return 0;
    }

    if (TTF_Init() < 0) {
      showInitError(std::string("Error initializing SDL_ttf: ") +
                    SDL_GetError());
      IMG_Quit();
      SDL_Quit();

#ifdef MKXPZ_STEAM
      STEAMSHIM_deinit();
#endif

      return 0;
    }

    if (Sound_Init() == 0) {
      showInitError(std::string("Error initializing SDL_sound: ") +
                    Sound_GetError());
      TTF_Quit();
      IMG_Quit();
      SDL_Quit();

#ifdef MKXPZ_STEAM
      STEAMSHIM_deinit();
#endif

      return 0;
    }
#if defined(__WIN32__)
    WSAData wsadata = {0};
    if (WSAStartup(0x101, &wsadata) || wsadata.wVersion != 0x101) {
      char buf[200];
      snprintf(buf, sizeof(buf), "Error initializing winsock: %08X",
               WSAGetLastError());
      showInitError(
          std::string(buf)); // Not an error worth ending the program over
    }
#endif
    
#ifdef __APPLE__
    {
        std::string downloadsPath = "/Users/" + mkxp_sys::getUserName() + "/Downloads";
        
        if (mkxp_fs::getCurrentDirectory().find(downloadsPath) == 0) {
            showInitError(conf.game.title +
                          " cannot run from the Downloads directory.\n\n" +
                          "Please move the application to the Applications folder (or anywhere else) " +
                          "and try again.");
#ifdef MKXPZ_STEAM
            STEAMSHIM_deinit();
#endif
            return 0;
        }
    }
#endif
    
#ifdef __APPLE__
#define DEBUG_FSELECT_MSG "Select the folder from which to load game files. This is the folder containing the game's INI."
#define DEBUG_FSELECT_PROMPT "Load Game"
    if (conf.manualFolderSelect) {
        std::string dataDirStr = mkxp_fs::selectPath(win, DEBUG_FSELECT_MSG, DEBUG_FSELECT_PROMPT);
        if (!dataDirStr.empty()) {
            conf.gameFolder = dataDirStr;
            mkxp_fs::setCurrentDirectory(dataDirStr.c_str());
            Debug() << "Current directory set to" << dataDirStr;
            conf.read(argc, argv);
            conf.readGameINI();
        }
    }
#endif

    /* OSX and Windows have their own native ways of
     * dealing with icons; don't interfere with them */
#ifdef __LINUX__
    setupWindowIcon(conf, win);
#else
    (void)setupWindowIcon;
#endif

    ALCdevice *alcDev = alcOpenDevice(0);

    if (!alcDev) {
      showInitError("Could not detect an available audio device.");
      SDL_DestroyWindow(win);
      TTF_Quit();
      IMG_Quit();
      SDL_Quit();

#ifdef MKXPZ_STEAM
      STEAMSHIM_deinit();
#endif
      return 0;
    }

    SDL_DisplayMode mode;
    SDL_GetDisplayMode(0, 0, &mode);
    {
      /* The first mode in the list is the fastest one the screen has, not
       * always the one in use, and the game may be on another screen */
      SDL_DisplayMode current;
      int disp = SDL_GetWindowDisplayIndex(win);
      if (SDL_GetCurrentDisplayMode(disp < 0 ? 0 : disp, &current) == 0 && current.refresh_rate > 0)
        mode.refresh_rate = current.refresh_rate;
    }

    /* Can't sync to display refresh rate if its value is unknown */
    if (!mode.refresh_rate)
      conf.syncToRefreshrate = false;

#ifdef __ANDROID__
    /* More frames than the screen shows would only drain the battery */
    conf.refreshrateMultiplier = 1;
#endif
    if (!conf.syncToRefreshrate)
      conf.refreshrateMultiplier = 1;
    if (conf.syncToRefreshrate)
      Debug() << "Screen at" << mode.refresh_rate << "Hz, vsync" << (conf.vsync || conf.refreshrateMultiplier <= 1 ? "on" : "off")
              << "and frame rate limit (times the screen's, 1: vsync alone)" << conf.refreshrateMultiplier;

    /* High-res mode: scaling factors chosen from the screen the window is on */
    if (conf.enableHires && conf.hiresAutoWidth > 0 && conf.hiresAutoHeight > 0) {
      SDL_DisplayMode desk;
      int disp = SDL_GetWindowDisplayIndex(win);
      if (SDL_GetDesktopDisplayMode(disp < 0 ? 0 : disp, &desk) == 0 && desk.w > 0 && desk.h > 0) {
#ifdef __ANDROID__
        /* The game is played in landscape, whichever way the device is held when it starts */
        if (desk.w < desk.h)
          std::swap(desk.w, desk.h);
#endif
        double fit = std::min((double)desk.w / conf.hiresAutoWidth,
                              (double)desk.h / conf.hiresAutoHeight);
        int factor = (int)std::ceil(fit - 0.01);
        factor = std::max(1, std::min(factor, std::max(1, conf.hiresAutoMax)));
        conf.textureScalingFactor = factor;
        conf.framebufferScalingFactor = factor;
        Debug() << "High-res factor" << factor << "for a" << desk.w << "x" << desk.h << "screen";
      }
    }

    EventThread eventThread;

#ifndef MKXPZ_INIT_GL_LATER
    SDL_GLContext glCtx = initGL(win, conf, 0);
#else
    SDL_GLContext glCtx = NULL;
#endif

    RGSSThreadData rtData(&eventThread, argv[0], win, alcDev, mode.refresh_rate,
                          mkxp_sys::getScalingFactor(), conf, glCtx);

    int winW, winH, drwW, drwH;
    SDL_GetWindowSize(win, &winW, &winH);
    rtData.windowSizeMsg.post(Vec2i(winW, winH));
    
    SDL_GL_GetDrawableSize(win, &drwW, &drwH);
    rtData.drawableSizeMsg.post(Vec2i(drwW, drwH));

    /* Load and post key bindings */
    rtData.bindingUpdateMsg.post(loadBindings(conf));
    
#ifdef __APPLE__
    // Create Touch Bar
    initTouchBar(win, conf);
#endif

    /* Start RGSS thread */
    SDL_Thread *rgssThread = SDL_CreateThread(rgssThreadFun, "rgss", &rtData);

    /* Start event processing */
    eventThread.process(rtData);

    /* Request RGSS thread to stop */
    rtData.rqTerm.set();

    /* Wait for RGSS thread response */
    for (int i = 0; i < 1000; ++i) {
      /* We can stop waiting when the request was ack'd */
      if (rtData.rqTermAck) {
        Debug() << "RGSS thread ack'd request after" << i * 10 << "ms";
        break;
      }

      /* Give RGSS thread some time to respond */
      SDL_Delay(10);
    }

    /* If RGSS thread ack'd request, wait for it to shutdown,
     * otherwise abandon hope and just end the process as is. */
    if (rtData.rqTermAck)
      SDL_WaitThread(rgssThread, 0);
    else
      SDL_ShowSimpleMessageBox(
          SDL_MESSAGEBOX_ERROR, conf.game.title.c_str(),
          std::string("The RGSS script seems to be stuck. "+conf.game.title+" will now force quit.").c_str(),
          win);

    if (!rtData.rgssErrorMsg.empty()) {
      Debug() << rtData.rgssErrorMsg;
      SDL_ShowSimpleMessageBox(SDL_MESSAGEBOX_ERROR, conf.game.title.c_str(),
                               rtData.rgssErrorMsg.c_str(), win);
    }

    if (rtData.glContext)
      SDL_GL_DeleteContext(rtData.glContext);

    /* Clean up any remainin events */
    eventThread.cleanup();

    Debug() << "Shutting down.";

    alcCloseDevice(alcDev);
    SDL_DestroyWindow(win);

#if defined(__WIN32__)
    if (wsadata.wVersion)
      WSACleanup();
#endif

#ifdef MKXPZ_STEAM
    STEAMSHIM_deinit();
#endif
    Sound_Quit();
    TTF_Quit();
    IMG_Quit();
    SDL_Quit();

    return 0;
}

static SDL_GLContext initGL(SDL_Window *win, Config &conf,
                            RGSSThreadData *threadData) {
  SDL_GLContext glCtx{};

  /* Setup GL context. Must be done in main thread since macOS 10.15 */
  SDL_GL_SetAttribute(SDL_GL_DOUBLEBUFFER, 1);
    
  if (conf.debugMode)
    SDL_GL_SetAttribute(SDL_GL_CONTEXT_FLAGS, SDL_GL_CONTEXT_DEBUG_FLAG);

  glCtx = SDL_GL_CreateContext(win);

  if (!glCtx) {
    GLINIT_SHOWERROR(std::string("Could not create OpenGL context: ") + SDL_GetError());
    return 0;
  }

  try {
    initGLFunctions();
  } catch (const Exception &exc) {
    GLINIT_SHOWERROR(exc.msg);
    SDL_GL_DeleteContext(glCtx);

    return 0;
  }

  if (!conf.enableBlitting)
    gl.BlitFramebuffer = 0;

  gl.ClearColor(0, 0, 0, 1);
  gl.Clear(GL_COLOR_BUFFER_BIT);
  SDL_GL_SwapWindow(win);

  printGLInfo();

  bool vsync = conf.vsync || (conf.syncToRefreshrate && conf.refreshrateMultiplier <= 1);
  if (SDL_GL_SetSwapInterval(vsync ? 1 : 0) != 0)
    Debug() << "Could not turn vsync" << (vsync ? "on:" : "off:") << SDL_GetError();

  // GLDebugLogger dLogger;
  return glCtx;
}
