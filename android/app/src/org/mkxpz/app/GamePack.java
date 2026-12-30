package org.mkxpz.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The second file of a game that is too large for one APK: a zip file with some of its folders, which the player
 * downloads next to the app and picks once.
 *
 * Its folders are kept in "pack", outside of "game", so an update of the app does not lose them; links in the game's
 * tree lead to them. The APK lists the folders it does without (assets/pack.list, "digest path" lines), and the zip
 * file starts with the same list: a pack stays good as long as every folder that the APK lacks is in it, unchanged.
 */
final class GamePack {
    private static final String TAG = "mkxp-z";
    static final String PACK = "pack";
    private static final String TEMPORARY = "pack.tmp";
    private static final String LIST = "pack.list";
    private static final String NAME_ASSET = "pack.name";
    private static final String SIZE_ASSET = "pack.size";
    private static final String PREFERENCES = "pack";
    private static final String DECLINED = "declined";
    private static final Object LOCK = new Object();

    static final class WrongFileException extends IOException {
        private static final long serialVersionUID = 1;

        WrongFileException(String message) {
            super(message);
        }
    }

    /** What the player calls the file, and its size in bytes. */
    final String name;
    final long size;
    /** The folders that the APK does without: path, digest. */
    private final Map<String, String> expected;
    private final Context context;
    private final File storage;

    /** The pack that this app needs, or null. */
    static GamePack of(Context context) {
        try {
            Map<String, String> expected = parse(asset(context, LIST));
            return expected.isEmpty() ? null
                    : new GamePack(context, asset(context, NAME_ASSET), Long.parseLong(asset(context, SIZE_ASSET)), expected);
        } catch (IOException e) {
            return null; // The whole game is in the APK
        }
    }

    private GamePack(Context context, String name, long size, Map<String, String> expected) {
        this.context = context;
        this.storage = context.getFilesDir();
        this.name = name;
        this.size = size;
        this.expected = expected;
    }

    private static String asset(Context context, String name) throws IOException {
        return GameInstaller.readText(context.getAssets().open(name));
    }

    private static Map<String, String> parse(String list) {
        Map<String, String> folders = new LinkedHashMap<String, String>();
        for (String line : list.split("\n")) {
            int space = line.indexOf(' ');
            if (space > 0) {
                folders.put(line.substring(space + 1), line.substring(0, space));
            }
        }
        return folders;
    }

    private Map<String, String> installed() {
        File list = new File(new File(storage, PACK), LIST);
        if (list.isFile()) {
            try {
                return parse(GameInstaller.readText(new FileInputStream(list)));
            } catch (IOException e) {
                Log.w(TAG, "Unreadable list of the pack", e);
            }
        }
        return Collections.emptyMap();
    }

    /** How many of the folders that the APK lacks are not in this list, or have changed since. */
    private int missingFrom(Map<String, String> present) {
        int missing = 0;
        for (Map.Entry<String, String> folder : expected.entrySet()) {
            if (!folder.getValue().equals(present.get(folder.getKey()))) {
                missing++;
            }
        }
        return missing;
    }

    boolean isComplete() {
        return missingFrom(installed()) == 0;
    }

    /** An older pack is there: the game plays with it, without what came since. */
    boolean isOutdated() {
        Map<String, String> present = installed();
        return !present.isEmpty() && missingFrom(present) > 0;
    }

    /** The player chose to play without this file; the next one is offered again. */
    boolean isDeclined() {
        return name.equals(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(DECLINED, null));
    }

    void setDeclined(boolean declined) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString(DECLINED, declined ? name : null).apply();
    }

    /** Installs the pack from a zip file, instead of the previous one. */
    void install(FileChannel channel, AtomicLong progress, AtomicLong total) throws IOException {
        synchronized (LOCK) {
            installLocked(channel, progress, total);
        }
    }

    /** Deletes what an interrupted installation left. */
    static void clean(File storage) {
        synchronized (LOCK) {
            try {
                GameInstaller.delete(new File(storage, TEMPORARY));
            } catch (IOException e) {
                Log.w(TAG, "Cannot delete the remains of a pack", e);
            }
        }
    }

    private void installLocked(FileChannel channel, AtomicLong progress, AtomicLong total) throws IOException {
        StoredZip zip;
        String list;
        try {
            zip = new StoredZip(channel, 0, channel.size());
            list = zip.readText(LIST);
        } catch (IOException e) {
            throw new WrongFileException(e.getMessage());
        }
        Map<String, String> folders = list == null ? Collections.<String, String>emptyMap() : parse(list);
        // A pack that brings nothing more than the one in place is not the one of this app
        if (folders.isEmpty() || missingFrom(folders) > 0 && missingFrom(folders) >= missingFrom(installed())) {
            throw new WrongFileException("Not the pack of this app");
        }
        for (String entry : zip.names()) {
            if (!entry.equals(LIST) && !isInside(entry, folders)) {
                throw new WrongFileException("Not in the list of the pack: " + entry);
            }
        }

        File pack = new File(storage, PACK);
        File temporary = new File(storage, TEMPORARY);
        // The list goes first: a pack that is only partly deleted then counts as absent
        File oldList = new File(pack, LIST);
        GameInstaller.extract(zip, temporary, new File[] {oldList, pack}, progress, total);
        // The list means a complete pack: its files must be on the disk before it takes its place
        GameInstaller.flushToDisk();
        GameInstaller.delete(oldList);
        GameInstaller.delete(pack);
        if (!temporary.renameTo(pack)) {
            throw new IOException("Cannot rename " + temporary);
        }
        GameInstaller.flushToDisk();
        setDeclined(false);
    }

    private static boolean isInside(String entry, Map<String, String> folders) {
        for (int slash = entry.indexOf('/'); slash > 0; slash = entry.indexOf('/', slash + 1)) {
            if (folders.containsKey(entry.substring(0, slash))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Puts the installed folders in the game's tree. Called before each start: the game may have been installed again
     * since the pack was, or the other way round, and a link that is there costs next to nothing.
     */
    void link(File game) {
        File pack = new File(storage, PACK);
        Map<String, String> present = installed();
        for (String path : expected.keySet()) {
            File link = new File(game, path);
            boolean isLink = Files.isSymbolicLink(link.toPath());
            boolean wanted = present.containsKey(path) && new File(pack, path).isDirectory();
            try {
                if (isLink && !wanted) {
                    Files.delete(link.toPath());
                } else if (!isLink && wanted && !link.exists()) {
                    link.getParentFile().mkdirs();
                    // Relative: Android may move the app's storage
                    StringBuilder target = new StringBuilder();
                    for (int i = path.split("/").length; i > 0; i--) {
                        target.append("../");
                    }
                    Os.symlink(target.append(PACK).append('/').append(path).toString(), link.getPath());
                }
            } catch (ErrnoException e) {
                Log.w(TAG, "Cannot link " + path, e);
            } catch (IOException e) {
                Log.w(TAG, "Cannot remove the link " + path, e);
            }
        }
    }
}
