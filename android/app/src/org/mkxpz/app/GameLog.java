package org.mkxpz.app;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.system.OsConstants;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The log of the game, kept in files so that a player can hand it over when the game fails.
 *
 * A player cannot read Android's system log. The engine adds its lines to the file named in the
 * MKXPZ_LOG variable; the app keeps the log of the last run and of the one before.
 */
final class GameLog {
    static final String ENVIRONMENT = "MKXPZ_LOG";

    private static final String TAG = "mkxp-z";
    private static final String FOLDER = "log";
    private static final String LAST = "last.txt";
    private static final String PREVIOUS = "previous.txt";
    private static final String PREFERENCES = "log";
    private static final String SEEN = "seen";
    private static final String GAME_PROCESS = ":game";
    private static final int EXITS = 8;
    /** A text handed to another app goes through one transaction, which is limited to about 1 MB. */
    private static final int TEXT_LIMIT = 100000;

    /** A failed run that the player has not been told about. */
    static final class Failure {
        final long time;
        final boolean outOfMemory;

        Failure(long time, boolean outOfMemory) {
            this.time = time;
            this.outOfMemory = outOfMemory;
        }
    }

    private GameLog() {
    }

    /** Not in the backups: a log says nothing about another device. */
    private static File folder(Context context) {
        return new File(context.getNoBackupFilesDir(), FOLDER);
    }

    static boolean exists(Context context) {
        return new File(folder(context), LAST).length() > 0;
    }

    /**
     * Starts the log of a run, with what there is to know about the device, and keeps the log of the
     * run before. Returns the file that the engine adds to, or null when there cannot be one.
     */
    static File begin(Context context) {
        File folder = folder(context);
        File last = new File(folder, LAST);
        if (!folder.isDirectory() && !folder.mkdirs()) {
            Log.e(TAG, "No folder for the log: " + folder);
            return null;
        }
        if (last.exists() && !last.renameTo(new File(folder, PREVIOUS))) {
            Log.e(TAG, "Cannot keep the previous log");
        }
        try {
            FileOutputStream out = new FileOutputStream(last);
            try {
                out.write(header(context).getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
        } catch (IOException | RuntimeException e) {
            // The game starts all the same
            Log.e(TAG, "Cannot start the log", e);
            return null;
        }
        return last;
    }

    /** Adds to the log what the engine cannot write itself: an error of the app's own code. */
    static void append(File log, String text) {
        try {
            FileOutputStream out = new FileOutputStream(log, true);
            try {
                out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
        } catch (IOException e) {
            Log.e(TAG, "Cannot write to the log", e);
        }
    }

    private static String header(Context context) {
        StringBuilder text = new StringBuilder();
        String version = "?";
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            version = info.versionName + " (" + info.versionCode + ")";
        } catch (PackageManager.NameNotFoundException e) {
            // Cannot happen for the app's own package
        }
        text.append("=== ").append(context.getApplicationInfo().loadLabel(context.getPackageManager()))
                .append(' ').append(version).append(", ").append(context.getPackageName()).append('\n');
        text.append("=== ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date()))
                .append('\n');
        text.append("=== ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append("), Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(')');
        if (Build.VERSION.SDK_INT >= 31) {
            text.append(", ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL);
        }
        text.append('\n');
        text.append("=== ABIs:");
        for (String abi : Build.SUPPORTED_ABIS) {
            text.append(' ').append(abi);
        }
        text.append('\n');

        WindowManager windows = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        Display display = windows.getDefaultDisplay();
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ((ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(memory);
        text.append(String.format(Locale.US, "=== Screen %d x %d, %.0f Hz, density %.2f; memory %d MB, %d MB available\n",
                metrics.widthPixels, metrics.heightPixels, display.getRefreshRate(), metrics.density,
                memory.totalMem >> 20, memory.availMem >> 20));
        return text.toString();
    }

    /**
     * How the game's process ended last time, when it failed and the player has not been told yet.
     * Android only keeps this from version 11 on.
     */
    static Failure pendingFailure(Context context) {
        if (Build.VERSION.SDK_INT < 30) {
            return null;
        }
        long seen = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getLong(SEEN, 0);
        for (ApplicationExitInfo exit : exits(context)) { // The most recent comes first
            if (exit.getTimestamp() <= seen || !isFailure(exit)) {
                return null;
            }
            return new Failure(exit.getTimestamp(), isOutOfMemory(exit));
        }
        return null;
    }

    static void markSeen(Context context, Failure failure) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putLong(SEEN, failure.time).apply();
    }

    /** The last exits of the game's process, the most recent first. */
    private static List<ApplicationExitInfo> exits(Context context) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        List<ApplicationExitInfo> exits = new java.util.ArrayList<ApplicationExitInfo>();
        for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(null, 0, EXITS)) {
            String process = exit.getProcessName();
            if (process != null && process.endsWith(GAME_PROCESS)) {
                exits.add(exit);
            }
        }
        return exits;
    }

    private static boolean isOutOfMemory(ApplicationExitInfo exit) {
        return exit.getReason() == ApplicationExitInfo.REASON_LOW_MEMORY;
    }

    private static boolean isFailure(ApplicationExitInfo exit) {
        switch (exit.getReason()) {
            case ApplicationExitInfo.REASON_CRASH:
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
            case ApplicationExitInfo.REASON_ANR:
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
                return true;
            case ApplicationExitInfo.REASON_EXIT_SELF:
                // The engine gives up with a status when it cannot go on (a lost GL context)
                return exit.getStatus() != 0;
            case ApplicationExitInfo.REASON_LOW_MEMORY:
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
                // Android also reclaims a game left in the background, which is no failure
                return exit.getImportance() <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
            case ApplicationExitInfo.REASON_SIGNALED:
                // The game ends its own process with SIGKILL when it is over (GameActivity.finish)
                int signal = exit.getStatus();
                return signal == OsConstants.SIGABRT || signal == OsConstants.SIGSEGV || signal == OsConstants.SIGBUS
                        || signal == OsConstants.SIGILL || signal == OsConstants.SIGFPE || signal == OsConstants.SIGTRAP
                        || signal == OsConstants.SIGSYS;
            default:
                return false;
        }
    }

    /** A name for the report, from the name of the app: "my-game-log-20260131-101500.txt". */
    static String reportName(Context context) {
        String label = context.getApplicationInfo().loadLabel(context.getPackageManager()).toString();
        String plain = Normalizer.normalize(label, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return (plain.isEmpty() ? "game" : plain) + "-log-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
    }

    /**
     * Writes the report in the Downloads folder, where the player and the other apps can read it.
     * Possible without any permission from Android 10 on; returns null before.
     */
    static Uri export(Context context, String name) throws IOException {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri;
        try {
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        } catch (RuntimeException e) {
            throw new IOException(e.toString(), e);
        }
        if (uri == null) {
            throw new IOException("No entry in the Downloads folder");
        }
        try {
            OutputStream out = resolver.openOutputStream(uri);
            if (out == null) {
                throw new IOException("Cannot write in the Downloads folder");
            }
            try {
                writeReport(context, out);
            } finally {
                out.close();
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
        } catch (IOException e) {
            resolver.delete(uri, null, null);
            throw e;
        } catch (RuntimeException e) {
            resolver.delete(uri, null, null);
            throw new IOException(e.toString(), e);
        }
        return uri;
    }

    /** The report as a text short enough to be handed to another app: its beginning and its end. */
    static String reportText(Context context) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            writeReport(context, bytes);
        } catch (IOException e) {
            Log.e(TAG, "Cannot read the log", e);
        }
        String text = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        if (text.length() <= TEXT_LIMIT) {
            return text;
        }
        return text.substring(0, TEXT_LIMIT / 4) + "\n[...]\n" + text.substring(text.length() - TEXT_LIMIT * 3 / 4);
    }

    /**
     * The device and the app as they are now (a log that got full has lost its own first lines), how
     * the last runs ended, then the log of the last run, then the log of the run before.
     */
    private static void writeReport(Context context, OutputStream out) throws IOException {
        StringBuilder text = new StringBuilder(header(context));
        if (Build.VERSION.SDK_INT >= 30) {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            for (ApplicationExitInfo exit : exits(context)) {
                text.append("=== Exit ").append(format.format(new Date(exit.getTimestamp())))
                        .append(": reason ").append(exit.getReason()).append(", status ").append(exit.getStatus())
                        .append(", importance ").append(exit.getImportance());
                if (exit.getDescription() != null) {
                    text.append(", ").append(exit.getDescription());
                }
                text.append('\n');
            }
        }
        out.write(text.toString().getBytes(StandardCharsets.UTF_8));
        File folder = folder(context);
        copy(new File(folder, LAST), "\n===== Last run =====\n", out);
        copy(new File(folder, PREVIOUS), "\n===== Run before =====\n", out);
    }

    private static void copy(File file, String title, OutputStream out) throws IOException {
        if (!file.exists()) {
            return;
        }
        out.write(title.getBytes(StandardCharsets.UTF_8));
        InputStream in = new FileInputStream(file);
        try {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
        } finally {
            in.close();
        }
    }
}
