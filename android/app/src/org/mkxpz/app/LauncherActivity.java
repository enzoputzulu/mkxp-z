package org.mkxpz.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.content.res.AssetFileDescriptor;
import android.graphics.Color;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Installs the bundled game when needed, then hands over to GameActivity.
 *
 * When the game has a second file (see GamePack), it asks for it before the first start, and again when the app needs
 * a newer one. The player can play without it, and comes back to it from the app's shortcut.
 *
 * It first offers the log of the game when the last run failed, or when the player asks for it
 * from the app's shortcut (a long press on its icon).
 */
public class LauncherActivity extends Activity {
    private static final String TAG = "mkxp-z";
    private static final String ACTION_LOG = "org.mkxpz.app.LOG";
    private static final String ACTION_PACK = "org.mkxpz.app.PACK";
    private static final int REQUEST_PACK = 1;
    private static final int BACKGROUND = 0xff101216;
    private static final int PROGRESS_STEPS = 1000;
    private static final long REFRESH_MS = 50;

    /**
     * One installation, on its own thread. It belongs to the process and not to an activity: an
     * activity created again while it runs shows the same one instead of starting a second.
     */
    private static final class Installation extends Thread {
        private final Context context;
        private final String version;
        /** The file that the player picked, or null for the game of the APK. */
        private final Uri picked;
        private final AtomicLong progress = new AtomicLong();
        private final AtomicLong total = new AtomicLong();
        private volatile boolean finished;
        private volatile IOException error;

        Installation(Context context, String version, Uri picked) {
            super("install");
            this.context = context;
            this.version = version;
            this.picked = picked;
        }

        private void installGame() throws IOException {
            GamePack.clean(context.getFilesDir()); // Its room may be needed
            AssetFileDescriptor asset = context.getAssets().openFd(GameLocator.ZIP_ASSET);
            try {
                // The descriptor is the one of the whole APK, hence the offset
                FileInputStream in = new FileInputStream(asset.getFileDescriptor());
                new GameInstaller(context.getFilesDir(), progress, total)
                        .install(in.getChannel(), asset.getStartOffset(), asset.getLength(), version);
            } finally {
                asset.close();
            }
        }

        private void installPack() throws IOException {
            ParcelFileDescriptor file = context.getContentResolver().openFileDescriptor(picked, "r");
            if (file == null) {
                throw new IOException("Cannot open " + picked);
            }
            try {
                GamePack.of(context).install(new FileInputStream(file.getFileDescriptor()).getChannel(), progress, total);
            } finally {
                file.close();
            }
        }

        @Override
        public void run() {
            long begin = System.nanoTime();
            try {
                if (picked == null) {
                    installGame();
                } else {
                    installPack();
                }
                Log.i(TAG, (picked == null ? "Game " + version : "Pack") + " installed in "
                        + (System.nanoTime() - begin) / 1000000 + " ms");
            } catch (IOException e) {
                Log.e(TAG, "Installation failed", e);
                error = e;
            } catch (RuntimeException e) {
                Log.e(TAG, "Installation failed", e);
                error = new IOException(e.toString(), e);
            }
            finished = true;
        }
    }

    /** Only used on the UI thread. */
    private static Installation installation;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable update = new Runnable() {
        @Override
        public void run() {
            update();
        }
    };

    private boolean french;
    private TextView message;
    private ProgressBar bar;
    private TextView percent;
    private Button send;
    private Button retry;

    /** The player asked for the log. */
    private boolean logAsked;
    /** The last run failed, and the player has not been told yet. */
    private GameLog.Failure failure;
    /** The screen of the log is up: the player decides what comes next. */
    private boolean logShown;
    /** The player asked for the second file of the game. */
    private boolean packAsked;
    /** The screen of the second file is up. */
    private boolean packShown;
    /** The second file has just been installed: the download is of no use any more. */
    private Uri packDownload;
    /** The report in the Downloads folder, written once per screen. */
    private Uri report;
    private String reportName;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        french = "fr".equals(Locale.getDefault().getLanguage());
        // Brought back from the list of recent apps, a task that the shortcut started carries its action again
        logAsked = ACTION_LOG.equals(getIntent().getAction())
                && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0;
        packAsked = ACTION_PACK.equals(getIntent().getAction())
                && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0;
        publishShortcuts();

        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        GameActivity.drawIntoCutout(window);
        GameActivity.hideSystemBars(window);
        // While a ready game starts, the player only sees this color
        window.getDecorView().setBackgroundColor(BACKGROUND);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            GameActivity.hideSystemBars(getWindow());
        }
    }

    // Everything happens between onResume and onPause: Android refuses to start an activity from the background
    @Override
    protected void onResume() {
        super.onResume();
        update();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(update);
        super.onPause();
    }

    private void update() {
        if (isFinishing()) {
            return;
        }
        if (installation != null && !installation.finished) {
            long total = installation.total.get();
            long progress = installation.progress.get();
            showProgress(total == 0 ? 0 : (double) progress / total);
            handler.postDelayed(update, REFRESH_MS);
            return;
        }

        IOException error = installation == null ? null : installation.error;
        if (error != null) {
            showError(describe(error));
            return;
        }
        if (installation != null && installation.picked != null) {
            GamePack installed = GamePack.of(this);
            packDownload = installed != null && installed.isComplete() ? installation.picked : null;
            packAsked = true;
        }
        installation = null;

        File game = GameLocator.find(this);
        if (game != null) {
            if (logShown || packShown) {
                return;
            }
            failure = GameLog.pendingFailure(this);
            if (failure != null || logAsked) {
                showLog();
                return;
            }
            GamePack pack = GameLocator.isBundled(this, game) ? GamePack.of(this) : null;
            if (pack != null) {
                if (packAsked || !pack.isComplete() && !pack.isDeclined() && testEnvironment() == null) {
                    showPack(pack);
                    return;
                }
                pack.link(game);
            }
            startGame(game);
            return;
        }
        String version = GameLocator.bundledVersion(this);
        if (version == null) {
            File external = GameLocator.externalFolder(this);
            showError(text("Aucun jeu trouvé. Copiez un jeu (le dossier qui contient mkxp.json ou Game.ini) dans :",
                    "No game found. Copy a game (the folder that contains mkxp.json or Game.ini) to:")
                    + "\n\n" + (external == null ? "?" : external.getPath()));
            return;
        }
        installation = new Installation(getApplicationContext(), version, null);
        installation.start();
        update();
    }

    private boolean isDebuggable() {
        return (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    /** The environment variables of a test, which nobody watches: the game starts without a question. Or null. */
    private String testEnvironment() {
        return isDebuggable() ? getIntent().getStringExtra(GameActivity.EXTRA_ENV) : null;
    }

    private void startGame(File game) {
        Intent intent = new Intent(this, GameActivity.class);
        intent.putExtra(GameActivity.EXTRA_GAME, game.getPath());
        if (isDebuggable()) {
            intent.putExtra(GameActivity.EXTRA_ENV, testEnvironment());
            intent.putExtra(GameActivity.EXTRA_ARGS, getIntent().getStringExtra(GameActivity.EXTRA_ARGS));
        }
        startActivity(intent);
        finish();
    }

    /** A long press on the app's icon then offers the log and the second file, whatever state the game is in. */
    private void publishShortcuts() {
        try {
            ShortcutManager shortcuts = getSystemService(ShortcutManager.class);
            if (shortcuts == null) {
                return;
            }
            List<ShortcutInfo> list = new ArrayList<ShortcutInfo>();
            list.add(shortcut("log", text("Journal du jeu", "Game log"), ACTION_LOG));
            if (GamePack.of(this) != null) {
                list.add(shortcut("pack", text("Second fichier", "Second file"), ACTION_PACK));
            }
            shortcuts.setDynamicShortcuts(list);
        } catch (RuntimeException e) {
            Log.w(TAG, "No shortcuts", e);
        }
    }

    private ShortcutInfo shortcut(String id, String label, String action) {
        return new ShortcutInfo.Builder(this, id)
                .setShortLabel(label)
                .setIcon(Icon.createWithResource(this, getApplicationInfo().icon))
                .setIntent(new Intent(action, null, this, LauncherActivity.class))
                .build();
    }

    private void showPack(GamePack pack) {
        packShown = true;
        createViews();
        boolean complete = pack.isComplete();
        String size = String.format(Locale.getDefault(), "%.1f ", pack.size / 1e9) + text("Go", "GB");
        String text;
        if (complete) {
            text = text("Le second fichier du jeu est installé.", "The second file of the game is installed.");
            if (packDownload != null) {
                text += "\n\n" + text("Le fichier téléchargé ne sert plus : vous pouvez l’effacer.",
                        "The downloaded file is of no use any more: you can delete it.");
            }
        } else if (isGameRunning()) {
            text = text("Pour installer le second fichier, enregistrez la partie et quittez d’abord le jeu.",
                    "To install the second file, save and leave the game first.");
        } else {
            text = (pack.isOutdated()
                    ? text("Le second fichier du jeu a une nouvelle version :", "The second file of the game has a new version:")
                    : text("Le jeu a un second fichier :", "The game has a second file:"))
                    + "\n" + pack.name + " (" + size + ")\n\n"
                    + text("Téléchargez-le au même endroit que l’application, puis choisissez-le ici. "
                            + "Sans lui, le jeu marche, mais une partie de ses images manque.",
                            "Download it from the same place as the app, then choose it here. "
                            + "Without it the game works, but some of its images are missing.");
        }
        message.setText(text);
        bar.setVisibility(View.GONE);
        percent.setVisibility(View.GONE);
        send.setText(packDownload != null ? text("Effacer le téléchargement", "Delete the download")
                : complete ? text("Le réinstaller", "Install it again") : text("Choisir le fichier", "Choose the file"));
        send.setVisibility(packDownload == null && isGameRunning() ? View.GONE : View.VISIBLE);
        retry.setText(complete || isGameRunning() ? text("Lancer le jeu", "Start the game")
                : text("Jouer sans", "Play without it"));
        retry.setVisibility(View.VISIBLE);
    }

    private void closePack() {
        GamePack pack = GamePack.of(this);
        if (!pack.isComplete() && !isGameRunning()) {
            pack.setDeclined(true);
            final File storage = getFilesDir();
            new Thread("clean") {
                @Override
                public void run() {
                    GamePack.clean(storage);
                }
            }.start();
        }
        packAsked = false;
        packShown = false;
        packDownload = null;
    }

    /** The engine lists the files of the game when it starts: they must not change under it. */
    private boolean isGameRunning() {
        ActivityManager manager = getSystemService(ActivityManager.class);
        List<ActivityManager.RunningAppProcessInfo> processes = manager.getRunningAppProcesses();
        if (processes != null) {
            for (ActivityManager.RunningAppProcessInfo process : processes) {
                if (process.processName.endsWith(":game")) {
                    return true;
                }
            }
        }
        return false;
    }

    private void choosePack() {
        if (packDownload != null) {
            deleteDownload();
            return;
        }
        if (isGameRunning()) {
            showPack(GamePack.of(this));
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*"); // Not every browser records that the download is a zip file
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "downloads"));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_PACK);
        } catch (RuntimeException e) {
            Log.e(TAG, "Cannot choose a file", e);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_PACK && result == RESULT_OK && data != null && data.getData() != null
                && (installation == null || installation.finished)) {
            packShown = false;
            installation = new Installation(getApplicationContext(), null, data.getData());
            installation.start(); // onResume comes next, and shows it
        }
    }

    private void deleteDownload() {
        boolean deleted = false;
        try {
            deleted = DocumentsContract.deleteDocument(getContentResolver(), packDownload);
        } catch (IOException e) {
            Log.w(TAG, "Cannot delete the download", e);
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot delete the download", e);
        }
        message.setText(deleted
                ? text("Le fichier téléchargé est effacé.", "The downloaded file is deleted.")
                : text("Le fichier n’a pas pu être effacé d’ici. Il est dans le dossier Téléchargements.",
                        "The file could not be deleted from here. It is in the Downloads folder."));
        packDownload = null;
        send.setVisibility(View.GONE);
    }

    private void showLog() {
        logShown = true;
        createViews();
        boolean exists = GameLog.exists(this);
        String text;
        if (failure == null) {
            text = exists
                    ? text("Le journal dit ce que le jeu a fait à son dernier lancement.",
                            "The log tells what the game did the last time it ran.")
                    : text("Aucun journal pour l’instant : le jeu n’a pas encore été lancé.",
                            "No log yet: the game has not run.");
        } else {
            text = (failure.outOfMemory
                    ? text("Android a arrêté le jeu la dernière fois : la mémoire manquait.",
                            "Android stopped the game last time: it ran out of memory.")
                    : text("Le jeu s’est arrêté sur une erreur la dernière fois.",
                            "The game stopped on an error last time."))
                    + "\n\n" + text("Son journal dit ce qui s’est passé. Envoyez-le à la personne qui s’occupe du jeu.",
                            "Its log tells what happened. Send it to the person who looks after the game.");
        }
        message.setText(text);
        bar.setVisibility(View.GONE);
        percent.setVisibility(View.GONE);
        send.setText(text("Envoyer le journal", "Send the log"));
        send.setVisibility(exists ? View.VISIBLE : View.GONE);
        retry.setText(text("Lancer le jeu", "Start the game"));
        retry.setVisibility(View.VISIBLE);
    }

    private void closeLog() {
        if (failure != null) {
            GameLog.markSeen(this, failure);
        }
        failure = null;
        logAsked = false;
        logShown = false;
    }

    /** Saves the report where the player finds it again, and offers the apps that can send it. */
    private void sendLog() {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        if (report == null) {
            reportName = GameLog.reportName(this);
            try {
                report = GameLog.export(this, reportName);
            } catch (IOException e) {
                Log.e(TAG, "Cannot save the log", e);
            }
        }
        intent.putExtra(Intent.EXTRA_SUBJECT, reportName);
        if (report != null) {
            intent.putExtra(Intent.EXTRA_STREAM, report);
            intent.setClipData(ClipData.newRawUri(reportName, report));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            message.setText(text("Journal enregistré dans le dossier Téléchargements :",
                    "Log saved in the Downloads folder:") + "\n" + reportName);
        } else {
            intent.putExtra(Intent.EXTRA_TEXT, GameLog.reportText(this));
        }
        try {
            startActivity(Intent.createChooser(intent, null));
        } catch (RuntimeException e) {
            Log.e(TAG, "Cannot send the log", e);
        }
    }

    private String describe(IOException error) {
        if (error instanceof GameInstaller.NoSpaceException) {
            long megabytes = (((GameInstaller.NoSpaceException) error).missing >> 20) + 1;
            return text("Espace insuffisant. Libérez au moins " + megabytes + " Mo, puis réessayez.",
                    "Not enough space. Free at least " + megabytes + " MB, then try again.");
        }
        if (error instanceof GamePack.WrongFileException) {
            GamePack pack = GamePack.of(this);
            return text("Ce n’est pas le fichier attendu. Choisissez dans le dossier Téléchargements :",
                    "This is not the expected file. In the Downloads folder, choose:") + "\n" + pack.name;
        }
        return text("L’installation du jeu a échoué.", "The game could not be installed.")
                + "\n\n" + error.getMessage();
    }

    private String text(String inFrench, String inEnglish) {
        return french ? inFrench : inEnglish;
    }

    private void showProgress(double progress) {
        createViews();
        message.setText(text("Préparation du jeu…", "Preparing the game…"));
        bar.setProgress((int) (progress * PROGRESS_STEPS));
        percent.setText((int) (progress * 100) + (french ? "\u00a0%" : "%"));
        bar.setVisibility(View.VISIBLE);
        percent.setVisibility(View.VISIBLE);
        send.setVisibility(View.GONE);
        retry.setVisibility(View.GONE);
    }

    private void showError(String error) {
        createViews();
        message.setText(error);
        bar.setVisibility(View.GONE);
        percent.setVisibility(View.GONE);
        send.setVisibility(View.GONE);
        retry.setText(text("Réessayer", "Try again"));
        retry.setVisibility(View.VISIBLE);
    }

    private void createViews() {
        if (message != null) {
            return;
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackgroundColor(BACKGROUND);
        layout.setPadding(dp(48), dp(24), dp(48), dp(24));

        TextView title = createText(28);
        title.setText(getApplicationInfo().loadLabel(getPackageManager()));
        layout.addView(title);

        message = createText(16);
        message.setTextIsSelectable(true);
        layout.addView(message);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(PROGRESS_STEPS);
        layout.addView(bar, new LinearLayout.LayoutParams(dp(360), LinearLayout.LayoutParams.WRAP_CONTENT));

        percent = createText(14);
        layout.addView(percent);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER);

        send = new Button(this);
        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (packShown) {
                    choosePack();
                } else {
                    sendLog();
                }
            }
        });
        LinearLayout.LayoutParams sendPlace = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sendPlace.setMarginEnd(dp(16));
        buttons.addView(send, sendPlace);

        retry = new Button(this);
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (logShown) {
                    closeLog();
                } else if (packShown) {
                    closePack();
                } else {
                    // After a wrong file, back to the choice
                    packAsked = packAsked || installation != null && installation.picked != null;
                    installation = null;
                }
                update();
            }
        });
        buttons.addView(retry, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        layout.addView(buttons, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(layout);
    }

    private TextView createText(int size) {
        TextView view = new TextView(this);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setTextColor(Color.WHITE);
        view.setGravity(Gravity.CENTER);
        view.setPadding(0, dp(8), 0, dp(8));
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
