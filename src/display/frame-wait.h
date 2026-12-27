/*
** frame-wait.h
**
** Waits between two frames, for the engine's frame rate limiter
*/

#ifndef FRAMEWAIT_H
#define FRAMEWAIT_H

#include <cstdint>

/* Returns once the performance counter (SDL_GetPerformanceCounter) has
 * reached the given value. A frame lasts a few milliseconds: this wait is
 * precise to a small part of one, where the usual Windows sleeps can last
 * until the next system tick, up to 15.6 ms later */
void waitForCounter(uint64_t target);

#endif // FRAMEWAIT_H
