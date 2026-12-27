package org.libsdl.app;

import android.content.Context;

/**
 * Replaces SDL's class of the same name. The engine's SDL is built without hidapi, so the native
 * methods of the original do not exist. Gamepads still work: they go through Android's own input
 * events (SDLControllerManager).
 */
public class HIDDeviceManager {
    private HIDDeviceManager() {
    }

    public static HIDDeviceManager acquire(Context context) {
        return new HIDDeviceManager();
    }

    public static void release(HIDDeviceManager manager) {
    }

    public void setFrozen(boolean frozen) {
    }
}
