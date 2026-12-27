package org.mkxpz.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Installs the bundled game into the app's private storage, and tells whether it is up to date.
 * The engine keeps the saves in the same storage: nothing but the three names below is ever touched.
 */
final class GameInstaller {
    static final String GAME = "game";
    private static final String TEMPORARY = "game.tmp";
    private static final String STAMP = "game.version";

    /** What one file can waste in its last block, and what we leave free for the saves. */
    private static final long BLOCK = 4096;
    private static final long SPACE_MARGIN = 32L << 20;

    static final class NoSpaceException extends IOException {
        private static final long serialVersionUID = 1;
        final long missing;

        NoSpaceException(long missing) {
            super("Not enough space: " + missing + " more bytes needed");
            this.missing = missing;
        }
    }

    private final File storage;
    /** Work done and total work, in the same arbitrary unit. The total is 0 until it is known. */
    final AtomicLong progress = new AtomicLong();
    final AtomicLong total = new AtomicLong();

    GameInstaller(File storage) {
        this.storage = storage;
    }

    static boolean isGame(File folder) {
        return new File(folder, "mkxp.json").isFile() || new File(folder, "Game.ini").isFile();
    }

    static boolean isInstalled(File storage, String version) {
        File stamp = new File(storage, STAMP);
        if (!stamp.isFile() || !isGame(new File(storage, GAME))) {
            return false;
        }
        try {
            return version.equals(readText(new FileInputStream(stamp)));
        } catch (IOException e) {
            return false;
        }
    }

    /** Installs the game from the zip file that the channel holds at [start, start + length). */
    void install(FileChannel channel, long start, long length, String version) throws IOException {
        File game = new File(storage, GAME);
        File temporary = new File(storage, TEMPORARY);
        File stamp = new File(storage, STAMP);

        StoredZip zip = new StoredZip(channel, start, length);
        progress.set(0);
        total.set(zip.totalWork());

        delete(temporary);
        long needed = zip.contentSize() + BLOCK * zip.entryCount() + SPACE_MARGIN;
        if (storage.getUsableSpace() < needed) {
            // No room for the old game next to the new one. The old one is of no use any more.
            delete(stamp);
            delete(game);
            long missing = needed - storage.getUsableSpace();
            if (missing > 0) {
                throw new NoSpaceException(missing);
            }
        }

        if (!temporary.mkdirs()) {
            throw new IOException("Cannot create the folder " + temporary);
        }
        int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        try {
            zip.extract(temporary, threads, progress);
            if (!isGame(temporary)) {
                throw new IOException("The bundled game has neither mkxp.json nor Game.ini");
            }
        } catch (IOException e) {
            long free = storage.getUsableSpace();
            delete(temporary);
            throw free < SPACE_MARGIN / 2 ? new NoSpaceException(SPACE_MARGIN) : e;
        }

        // The stamp goes first and comes back last: whenever we are stopped, a stamp means a complete game
        delete(stamp);
        delete(game);
        if (!temporary.renameTo(game)) {
            throw new IOException("Cannot rename " + temporary);
        }
        flushToDisk();
        FileOutputStream out = new FileOutputStream(stamp);
        try {
            out.write(version.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } finally {
            out.close();
        }
    }

    /**
     * Best effort: without it, a phone that loses power just after the installation could keep the stamp
     * but not the content of the last files. Syncing the 16,000 files one by one would take much longer.
     */
    private static void flushToDisk() {
        try {
            Process process = new ProcessBuilder("sync").start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroy();
            }
        } catch (IOException e) {
            // No such command
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void delete(File file) throws IOException {
        if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    delete(child);
                }
            }
        }
        Files.deleteIfExists(file.toPath());
    }

    /** Reads a short text and closes the stream. */
    static String readText(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        } finally {
            in.close();
        }
    }
}
