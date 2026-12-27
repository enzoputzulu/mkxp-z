/*
** frame-wait.cpp
**
** Waits between two frames, for the engine's frame rate limiter
*/

#include "frame-wait.h"

#include <SDL_timer.h>

#ifdef _WIN32

#define WIN32_LEAN_AND_MEAN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#ifndef CREATE_WAITABLE_TIMER_HIGH_RESOLUTION
#define CREATE_WAITABLE_TIMER_HIGH_RESOLUTION 0x2
#endif

/* Timer that does not depend on the system tick (Windows 10 1803 and later;
 * null before) */
static HANDLE preciseTimer() {
    static HANDLE timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
    return timer;
}

void waitForCounter(uint64_t target) {
    const int64_t freq = SDL_GetPerformanceFrequency();
    /* The timer can wake up late by about half a millisecond, a plain sleep
     * by one system tick: the sleep stops that much early, and the rest is
     * spent giving way to other threads */
    const int64_t margin = preciseTimer() ? freq / 1000 : freq / 60;

    for (;;) {
        int64_t left = (int64_t)(target - SDL_GetPerformanceCounter());
        if (left <= 0)
            return;

        int64_t sleep = left - margin;
        if (sleep > 0 && preciseTimer()) {
            /* In units of 100 ns, negative: from now */
            LARGE_INTEGER due;
            due.QuadPart = -(LONGLONG)((double)sleep * 10000000.0 / (double)freq);
            if (due.QuadPart < 0 && SetWaitableTimer(preciseTimer(), &due, 0, nullptr, nullptr, FALSE)) {
                WaitForSingleObject(preciseTimer(), INFINITE);
                continue;
            }
        } else if (sleep >= freq / 1000) {
            Sleep((DWORD)(sleep * 1000 / freq));
            continue;
        }

        if (!SwitchToThread())
            YieldProcessor();
    }
}

#else

#include <cerrno>
#include <ctime>

void waitForCounter(uint64_t target) {
    const int64_t freq = SDL_GetPerformanceFrequency();
    int64_t left = (int64_t)(target - SDL_GetPerformanceCounter());
    if (left <= 0)
        return;

    const int64_t nsec = (int64_t)((double)left * 1000000000.0 / (double)freq);
    struct timespec req;
    req.tv_sec = nsec / 1000000000;
    req.tv_nsec = nsec % 1000000000;

    while (nanosleep(&req, &req) == -1 && errno == EINTR) {
    }
}

#endif
