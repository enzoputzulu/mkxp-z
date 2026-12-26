package org.mkxpz.app;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.RelativeLayout;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLControllerManager;
import org.libsdl.app.SDLSurface;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Runs the engine in SDL's activity, with the touch controls on top.
 *
 * It has its own process (see the manifest), which ends with it: the engine and its Ruby interpreter
 * can only start once per process.
 */
public class GameActivity extends SDLActivity {
    static final String EXTRA_GAME = "game";
    static final String EXTRA_ENV = "env";
    static final String EXTRA_ARGS = "args";

    private static final String TAG = "mkxp-z";
    private static final int BACK_KEY = KeyEvent.KEYCODE_X;
    private static final long QUIT_TIMEOUT_MS = 3000;

    private String[] arguments = new String[0];
    private final Map<String, String> environment = new LinkedHashMap<>();
    private File log;
    private TouchControlsView controls;
    private boolean backHeld;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Android may bring this activity back by itself, long after the launcher: the app may have been updated since
        Intent intent = getIntent();
        String path = intent.getStringExtra(EXTRA_GAME);
        File game = GameLocator.find(this);
        if (path == null || game == null || !game.getPath().equals(path)) {
            startActivity(new Intent(this, LauncherActivity.class));
            finish(); // Ends the process
            return;
        }

        setEnvironment("SRCDIR", path);
        log = GameLog.begin(this);
        if (log != null) {
            setEnvironment(GameLog.ENVIRONMENT, log.getPath());
            logUncaughtExceptions(log);
        }
        String extra = intent.getStringExtra(EXTRA_ENV);
        if (extra != null) {
            for (String line : extra.split("[\n;]")) {
                int equals = line.indexOf('=');
                if (equals > 0) {
                    setEnvironment(line.substring(0, equals).trim(), line.substring(equals + 1));
                }
            }
        }
        String args = intent.getStringExtra(EXTRA_ARGS);
        if (args != null && !args.trim().isEmpty()) {
            arguments = args.trim().split("\\s+");
        }

        final Window window = getWindow();
        drawIntoCutout(window);
        window.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        super.onCreate(savedInstanceState);

        if (mBrokenLibraries || mLayout == null) {
            return; // SDL shows the error
        }
        tellEngineEnvironment();
        controls = new TouchControlsView(this);
        // Unlike the window's flag, SDL never clears this one
        controls.setKeepScreenOn(true);
        mLayout.addView(controls, new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // SDL's onCreate has just posted a message that shows the system bars; this one runs after it
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                hideSystemBars(window);
            }
        });
    }

    private void setEnvironment(String name, String value) {
        environment.put(name, value);
        try {
            Os.setenv(name, value, true);
        } catch (ErrnoException e) {
            Log.e(TAG, "Cannot set " + name, e);
        }
    }

    /**
     * Where the engine's code is translated (an ARM library on an x86 device), it has a C library
     * of its own, which does not see what Os.setenv sets: the engine's library sets the variables
     * there, before the engine starts.
     */
    private void tellEngineEnvironment() {
        try {
            for (Map.Entry<String, String> variable : environment.entrySet()) {
                nativeSetenv(variable.getKey(), variable.getValue());
            }
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Cannot tell the engine its environment", e);
        }
    }

    /** An error in the app's own code ends the process: the log says which one. */
    private static void logUncaughtExceptions(final File log) {
        final Thread.UncaughtExceptionHandler next = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    GameLog.append(log, "Uncaught exception in thread " + thread.getName() + "\n"
                            + Log.getStackTraceString(error));
                } finally {
                    if (next != null) {
                        next.uncaughtException(thread, error);
                    }
                }
            }
        });
    }

    /** SDL only shows why the engine could not be loaded. The log keeps it. */
    @Override
    public void loadLibraries() {
        try {
            super.loadLibraries();
        } catch (UnsatisfiedLinkError | RuntimeException e) {
            if (log != null) {
                GameLog.append(log, "The engine could not be loaded\n" + Log.getStackTraceString(e));
            }
            throw e;
        }
    }

    @Override
    protected String[] getLibraries() {
        return new String[] { "main" };
    }

    @Override
    protected String[] getArguments() {
        return arguments;
    }

    /** SDL would let a resizable window turn to portrait. The manifest has the only say: landscape. */
    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
    }

    /** SDL reads the accelerometer all the time, for games that use it. Ours never do. */
    @Override
    protected SDLSurface createSDLSurface(Context context) {
        return new SDLSurface(context) {
            @Override
            public void enableSensor(int type, boolean enabled) {
            }
        };
    }

    static void drawIntoCutout(Window window) {
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams attributes = window.getAttributes();
            attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attributes);
        }
    }

    /** The same flags as SDL's when the engine asks for full screen: WindowInsetsController would compete with them. */
    static void hideSystemBars(Window window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN);
        window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        if (hasFocus) {
            hideSystemBars(getWindow());
        } else {
            releaseKeys();
        }
        super.onWindowFocusChanged(hasFocus);
    }

    @Override
    protected void onPause() {
        releaseKeys();
        super.onPause();
    }

    private void releaseKeys() {
        if (controls == null) {
            return; // Nothing was ever pressed, and the native library may be missing
        }
        backHeld = false;
        controls.releaseAll();
        GameKeys.releaseAll();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (controls != null) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && !isHandledBySdl(event)) {
                setBackHeld(event.getAction() == KeyEvent.ACTION_DOWN);
                return true;
            }
            InputDevice device = event.getDevice();
            if (device != null && !device.isVirtual() && !event.isSystem()) {
                controls.hide(); // A real keyboard or gamepad
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** The Back button of a gamepad, and the right button of a mouse, which SDL does not want as a key. */
    private static boolean isHandledBySdl(KeyEvent event) {
        return SDLControllerManager.isDeviceSDLJoystick(event.getDeviceId())
                || event.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    private void setBackHeld(boolean held) {
        if (held == backHeld) {
            return; // Key repeat
        }
        backHeld = held;
        if (held) {
            GameKeys.press(BACK_KEY);
        } else {
            GameKeys.release(BACK_KEY);
        }
    }

    /** Only reached when no key event came with it. The player leaves the game from its own menu. */
    @Override
    public void onBackPressed() {
        if (controls != null) {
            GameKeys.press(BACK_KEY);
            GameKeys.release(BACK_KEY);
        } else {
            finish();
        }
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (controls != null && event.isFromSource(InputDevice.SOURCE_JOYSTICK) && isStickPushed(event)) {
            controls.hide();
        }
        return super.dispatchGenericMotionEvent(event);
    }

    private static boolean isStickPushed(MotionEvent event) {
        return Math.abs(event.getAxisValue(MotionEvent.AXIS_X)) > 0.5f
                || Math.abs(event.getAxisValue(MotionEvent.AXIS_Y)) > 0.5f
                || Math.abs(event.getAxisValue(MotionEvent.AXIS_HAT_X)) > 0.5f
                || Math.abs(event.getAxisValue(MotionEvent.AXIS_HAT_Y)) > 0.5f;
    }

    /**
     * SDL calls this when the engine has ended. The process ends at once: were it to linger until
     * onDestroy, a player who starts the game again in the meantime would see it die.
     */
    @Override
    public void finish() {
        super.finish();
        Process.killProcess(Process.myPid());
    }

    /** Reached without finish() when the system closes the activity, for example from the list of recent apps. */
    @Override
    protected void onDestroy() {
        releaseKeys();
        // SDL asks the engine to quit and waits for it on this thread, possibly for ever
        Thread watchdog = new Thread("quit-watchdog") {
            @Override
            public void run() {
                SystemClock.sleep(QUIT_TIMEOUT_MS);
                Process.killProcess(Process.myPid());
            }
        };
        watchdog.setDaemon(true);
        watchdog.start();
        super.onDestroy();
        Process.killProcess(Process.myPid());
    }
}
