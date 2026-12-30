package org.mkxpz.app;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/** Decides which game folder to play. */
final class GameLocator {
    static final String ZIP_ASSET = "game.zip";
    private static final String VERSION_ASSET = "game.version";

    private GameLocator() {
    }

    /** Where a developer can copy a game with adb. Null when the shared storage is not available. */
    static File externalFolder(Context context) {
        File files = context.getExternalFilesDir(null);
        return files == null ? null : new File(files, GameInstaller.GAME);
    }

    /** The build id of the game bundled in the APK, or null when there is none. */
    static String bundledVersion(Context context) {
        try {
            String version = GameInstaller.readText(context.getAssets().open(VERSION_ASSET));
            return version.isEmpty() ? null : version;
        } catch (IOException e) {
            return null;
        }
    }

    /** Whether this folder is the game of the APK, and not the one of a developer. */
    static boolean isBundled(Context context, File game) {
        return game.equals(new File(context.getFilesDir(), GameInstaller.GAME));
    }

    /** The folder of the game when it is ready to be played, else null. */
    static File find(Context context) {
        File external = externalFolder(context);
        if (external != null && GameInstaller.isGame(external)) {
            return external;
        }
        String version = bundledVersion(context);
        if (version != null && GameInstaller.isInstalled(context.getFilesDir(), version)) {
            return new File(context.getFilesDir(), GameInstaller.GAME);
        }
        return null;
    }
}
