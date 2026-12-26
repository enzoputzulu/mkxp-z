package org.mkxpz.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
import java.util.Locale;

/** Installs the bundled game when needed, then hands over to GameActivity. */
public class LauncherActivity extends Activity {
    private static final String TAG = "mkxp-z";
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
        private final GameInstaller installer;
        private volatile boolean finished;
        private volatile IOException error;

        Installation(Context context, String version) {
            super("install");
            this.context = context;
            this.version = version;
            this.installer = new GameInstaller(context.getFilesDir());
        }

        @Override
        public void run() {
            long begin = System.nanoTime();
            try {
                AssetFileDescriptor asset = context.getAssets().openFd(GameLocator.ZIP_ASSET);
                try {
                    // The descriptor is the one of the whole APK, hence the offset
                    FileInputStream in = new FileInputStream(asset.getFileDescriptor());
                    installer.install(in.getChannel(), asset.getStartOffset(), asset.getLength(), version);
                } finally {
                    asset.close();
                }
                Log.i(TAG, "Game " + version + " installed in " + (System.nanoTime() - begin) / 1000000 + " ms");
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
    private Button retry;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        french = "fr".equals(Locale.getDefault().getLanguage());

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
            long total = installation.installer.total.get();
            long progress = installation.installer.progress.get();
            showProgress(total == 0 ? 0 : (double) progress / total);
            handler.postDelayed(update, REFRESH_MS);
            return;
        }

        IOException error = installation == null ? null : installation.error;
        if (error != null) {
            showError(describe(error));
            return;
        }
        installation = null;

        File game = GameLocator.find(this);
        if (game != null) {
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
        installation = new Installation(getApplicationContext(), version);
        installation.start();
        update();
    }

    private void startGame(File game) {
        Intent intent = new Intent(this, GameActivity.class);
        intent.putExtra(GameActivity.EXTRA_GAME, game.getPath());
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent.putExtra(GameActivity.EXTRA_ENV, getIntent().getStringExtra(GameActivity.EXTRA_ENV));
            intent.putExtra(GameActivity.EXTRA_ARGS, getIntent().getStringExtra(GameActivity.EXTRA_ARGS));
        }
        startActivity(intent);
        finish();
    }

    private String describe(IOException error) {
        if (error instanceof GameInstaller.NoSpaceException) {
            long megabytes = (((GameInstaller.NoSpaceException) error).missing >> 20) + 1;
            return text("Espace insuffisant. Libérez au moins " + megabytes + " Mo, puis réessayez.",
                    "Not enough space. Free at least " + megabytes + " MB, then try again.");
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
        retry.setVisibility(View.GONE);
    }

    private void showError(String error) {
        createViews();
        message.setText(error);
        bar.setVisibility(View.GONE);
        percent.setVisibility(View.GONE);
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

        retry = new Button(this);
        retry.setText(text("Réessayer", "Try again"));
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                installation = null;
                update();
            }
        });
        layout.addView(retry, new LinearLayout.LayoutParams(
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
