package org.mkxpz.app;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;

import org.libsdl.app.SDLActivity;

/**
 * The keyboard that the touch controls and the Back gesture pretend to be. UI thread only.
 *
 * A key can have several holders (two fingers, or a button and the Back gesture): it is down as long
 * as one of them holds it. A key stays down for a few frames even when it is released at once: the
 * engine looks at the keyboard once per frame and would miss a shorter press.
 */
final class GameKeys {
    private static final long MIN_PRESS_MS = 60;

    private static final class Key implements Runnable {
        final int code;
        int holders;
        boolean down;
        long downTime;

        Key(int code) {
            this.code = code;
        }

        void up() {
            HANDLER.removeCallbacks(this);
            if (down) {
                down = false;
                SDLActivity.onNativeKeyUp(code);
            }
        }

        @Override
        public void run() {
            up();
        }
    }

    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static final SparseArray<Key> KEYS = new SparseArray<Key>();

    private GameKeys() {
    }

    static void press(int code) {
        Key key = KEYS.get(code);
        if (key == null) {
            key = new Key(code);
            KEYS.put(code, key);
        }
        if (key.holders++ == 0) {
            key.up(); // Its last release may still be waiting
            key.down = true;
            key.downTime = SystemClock.uptimeMillis();
            SDLActivity.onNativeKeyDown(code);
        }
    }

    static void release(int code) {
        Key key = KEYS.get(code);
        if (key == null || key.holders == 0 || --key.holders > 0) {
            return;
        }
        long wait = key.downTime + MIN_PRESS_MS - SystemClock.uptimeMillis();
        if (wait > 0) {
            HANDLER.postDelayed(key, wait);
        } else {
            key.up();
        }
    }

    static void releaseAll() {
        for (int i = 0; i < KEYS.size(); i++) {
            Key key = KEYS.valueAt(i);
            key.holders = 0;
            key.up();
        }
    }
}
