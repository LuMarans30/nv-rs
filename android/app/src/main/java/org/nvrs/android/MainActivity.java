package org.nvrs.android;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Page {
    /** Stay well inside Binder's transaction limit when copying a large log to the clipboard. */
    private static final int CLIPBOARD_FALLBACK_CHARS = 48 * 1024;
    private static final long LOG_POLL_MS = 500L;
    private static final ExecutorService LOG_READER = Executors.newSingleThreadExecutor();
    private Button play;
    private TextView playHint, profileError, logView, logPath;
    private LogScrollView logScroll;
    private ImportProgress importProgress;
    private boolean resumed, launching, checkPlayerDataOnResume, pendingAutoScroll = true;
    private boolean pendingForceScroll;
    private LauncherWork.Operation<String> requestedPlay;
    private String recoveryError;
    private int launchState, logReadId;
    private File shownLogFile;
    private long shownLogLength = -1L, shownLogModified = -1L, shownLogSeq = -1L;
    private String displayedLogText;
    private final Handler syncUpdates = new Handler(Looper.getMainLooper());
    private final Runnable updateSync = this::refreshLaunchState;
    private final Runnable logListener = () -> scheduleLogRefresh(false);
    private final Runnable logPoll = new Runnable() {
        @Override public void run() {
            if (!resumed || isFinishing() || isDestroyed()) return;
            scheduleLogRefresh(false);
            syncUpdates.postDelayed(this, LOG_POLL_MS);
        }
    };
    private final Runnable scrollLogToBottom = () -> {
        if (logScroll != null && logView != null) {
            logScroll.scrollTo(0, Math.max(0, logView.getHeight() - logScroll.getHeight()));
        }
    };

    @Override Tab activeTab() { return Tab.HOME; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        // Only a configuration replacement receives this in-process request, never a cold start.
        @SuppressWarnings("unchecked")
        LauncherWork.Operation<String> retained = (LauncherWork.Operation<String>) getLastNonConfigurationInstance();
        requestedPlay = retained;
        page("nv-rs", false);
        // After `page`, which starts the log: before it, a cold start would only reach logcat.
        LaunchLog.line("Home created");
        body.addView(new View(this), 0, new LinearLayout.LayoutParams(-1, 0, 1f));
        play = primaryButton("PLAY", this::play);
        play.setEnabled(false);
        playHint = label("");
        playHint.setPadding(0, dp(8), 0, 0);
        playHint.setVisibility(View.GONE);
        importProgress = new ImportProgress();
        profileError = statusLabel();
        profileError.setTextColor(ERROR_INK);
        profileError.setPadding(0, dp(6), 0, 0);
        body.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1f));
        troubleshootingSection();
    }

    private void troubleshootingSection() {
        section("Troubleshooting");

        logScroll = new LogScrollView(this);
        logScroll.setBackground(box(this, INPUT_BG, BORDER, 2));
        logScroll.setVerticalScrollBarEnabled(true);
        logScroll.setFillViewport(true);

        logView = new TextView(this);
        logView.setText("Reading launch log…");
        logView.setTextSize(10);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(AMBER);
        logView.setLineSpacing(0f, 1.15f);
        logView.setTextIsSelectable(true);
        int pad = dp(8);
        logView.setPadding(pad, pad, pad, pad);
        logView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (pendingAutoScroll) scrollLogToBottom.run();
        });
        logScroll.addView(logView, new FrameLayout.LayoutParams(-1, -2));

        body.addView(logScroll, new LinearLayout.LayoutParams(-1, dp(92)));

        logPath = label("Log: ");
        logPath.setTextSize(9);
        logPath.setTypeface(Typeface.MONOSPACE);
        logPath.setPadding(0, dp(6), 0, 0);

        LinearLayout actions = buttonRow();
        rowButton(actions, "Copy logs", this::copyLogs);
        rowButton(actions, "Report issue", this::reportIssue);
    }

    private final class LogScrollView extends ScrollView {
        LogScrollView(MainActivity activity) {
            super(activity);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                    && (canScrollVertically(-1) || canScrollVertically(1))) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            return super.onInterceptTouchEvent(event);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            boolean handled = super.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE
                    || event.getActionMasked() == MotionEvent.ACTION_UP) {
                pendingAutoScroll = isLogAtBottom();
            }
            return handled;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        LaunchLog.line("Home resumed");
        String exit = LaunchLog.exitSummary(this);
        if (!exit.isEmpty()) LaunchLog.line(exit);
        launching = false;
        LauncherWork.Operation<?> active = LauncherWork.active();
        if (requestedPlay != null && active == requestedPlay) attachLaunchDecision();
        checkPlayerDataOnResume = active == null || (active.kind != LauncherWork.Kind.PLAY
                && active.kind != LauncherWork.Kind.PLAYER_CHECK);
        recoveryError = null;
        LauncherWork.addListener(updateSync);
        LaunchLog.addListener(logListener);
        refreshLaunchState();
        scheduleLogRefresh(false);
        syncUpdates.postDelayed(logPoll, LOG_POLL_MS);
    }

    @Override protected void onPause() {
        resumed = false;
        logReadId++;
        pendingForceScroll = false;
        // The old Activity must not launch, even when its replacement will take over the request.
        if (requestedPlay != null) requestedPlay.onReady = null;
        if (!isChangingConfigurations()) requestedPlay = null;
        LauncherWork.removeListener(updateSync);
        LaunchLog.removeListener(logListener);
        syncUpdates.removeCallbacks(updateSync);
        syncUpdates.removeCallbacks(logPoll);
        super.onPause();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return requestedPlay;
    }

    private void play() {
        if (!resumed || !play.isEnabled() || LauncherWork.active() != null || launching) return;
        LaunchLog.showCurrent();
        scheduleLogRefresh(true);
        requestedPlay = PlayOperation.start(this);
        if (requestedPlay != null) attachLaunchDecision();
        refreshLaunchState();
    }

    private void attachLaunchDecision() {
        requestedPlay.onReady = profile -> {
            requestedPlay = null;
            launchGame(profile);
        };
    }

    private void launchGame(String profile) {
        if (!resumed || isFinishing() || isDestroyed()) return;
        LaunchLog.stage("launching the game activity (" + profile + ")");
        startActivity(new Intent(this, GameActivity.class).putExtra(GameActivity.MODDED, "mods".equals(profile)));
        launching = true;
    }

    private void scheduleLogRefresh(boolean forceScroll) {
        if (!resumed || isFinishing() || isDestroyed()) return;
        pendingForceScroll |= forceScroll;
        int readId = logReadId;
        File prevFile = shownLogFile;
        long prevLength = shownLogLength;
        long prevModified = shownLogModified;
        long prevSeq = shownLogSeq;
        boolean force = pendingForceScroll;
        android.content.Context app = getApplicationContext();
        WeakReference<MainActivity> ref = new WeakReference<>(this);
        LOG_READER.execute(() -> {
            File target = LaunchLog.lastLaunch(app);
            long length = target.length();
            long modified = target.lastModified();
            long seq = LaunchLog.sequence();
            if (!force && target.equals(prevFile) && length == prevLength
                    && modified == prevModified && seq == prevSeq) {
                return;
            }
            String text = LaunchLog.readLive(target);
            long actualLength = target.length();
            long actualModified = target.lastModified();
            long actualSeq = LaunchLog.sequence();
            syncUpdates.post(() -> {
                MainActivity activity = ref.get();
                if (activity != null) {
                    activity.applyLog(readId, target, actualLength, actualModified, actualSeq, text);
                }
            });
        });
    }

    private void applyLog(int readId, File target, long length, long modified, long seq, String text) {
        if (!resumed || isFinishing() || isDestroyed() || readId != logReadId) return;
        if (logView.hasSelection()) return;
        boolean forceScroll = pendingForceScroll;
        pendingForceScroll = false;
        shownLogFile = target;
        shownLogLength = length;
        shownLogModified = modified;
        shownLogSeq = seq;
        if (logPath != null) {
            String pathText = "Log: " + target.getName();
            if (!pathText.contentEquals(logPath.getText())) logPath.setText(pathText);
        }
        if (text.equals(displayedLogText)) {
            if (forceScroll) {
                pendingAutoScroll = true;
                logScroll.post(scrollLogToBottom);
            }
            return;
        }
        pendingAutoScroll = forceScroll || displayedLogText == null || isLogAtBottom();
        displayedLogText = text;
        logView.setText(text.isEmpty() ? "No launch log yet. Tap Play to start." : text);
        if (pendingAutoScroll) logScroll.post(scrollLogToBottom);
    }

    private boolean isLogAtBottom() {
        if (logScroll == null || logView == null) return true;
        if (logView.getHeight() <= logScroll.getHeight()) return true;
        return logScroll.getScrollY() + logScroll.getHeight() >= logView.getHeight() - dp(12);
    }

    private void showPlayFailure(Throwable error) {
        LaunchLog.line("Play failed: " + LauncherWork.message(error));
        if (error instanceof PlayOperation.PlayerDataFailure) {
            showDialog(this, dialogBuilder(this, "Could not open player data")
                    .setMessage(LauncherWork.message(error))
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose folder", (dialog, which) -> {
                        if (LauncherWork.active() == null) startActivity(new Intent(this, SettingsActivity.class)
                                .putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true));
                    }));
        } else {
            showDialog(this, dialogBuilder(this, "Could not prepare game files")
                    .setMessage(LauncherWork.message(error)).setPositiveButton("OK", null));
        }
    }

    private void copyLogs() {
        String text = LaunchLog.readLast(this);
        if (text.isEmpty()) {
            Toast.makeText(this, "No launch log yet. Tap Play once, then come back here.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, copyLog(text) ? "Launch log copied"
                : "Could not copy the launch log", Toast.LENGTH_SHORT).show();
    }

    private void reportIssue() {
        String log = LaunchLog.readWhole(this);
        boolean copied = !log.isEmpty() && copyLog(log);
        EditText notes = new EditText(this);
        notes.setHint("What happened? Steps to reproduce (optional)");
        notes.setMinLines(3);
        notes.setGravity(Gravity.TOP | Gravity.START);
        Page.styleInput(this, notes);
        int pad = dp(16);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(pad, 0, pad, 0);
        wrap.addView(notes, new LinearLayout.LayoutParams(-1, -2));
        String message = (copied
                ? "The launch log is in your clipboard. "
                : "Tap Copy logs to put the launch log in your clipboard. ")
                + "Open GitHub and paste it where the issue says [ PASTE LOG HERE ]. "
                + "The device, build, driver and last startup stage are already filled in.";
        showDialog(this, dialogBuilder(this, "Report issue")
                .setMessage(message)
                .setView(wrap)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open GitHub",
                        (dialog, which) -> openIssue(notes.getText().toString())));
    }

    private void openIssue(String notes) {
        Uri issue = Uri.parse("https://github.com/LuMarans30/nv-rs/issues/new").buildUpon()
                .appendQueryParameter("title", "Android: " + Build.MODEL + " issue")
                .appendQueryParameter("body", LaunchLog.reportBody(this, notes))
                .build();
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, issue));
        } catch (ActivityNotFoundException e) {
            showDialog(this, dialogBuilder(this, "No browser")
                    .setMessage("Open this address in a browser:\n\n" + issue)
                    .setPositiveButton("OK", null));
        }
    }

    private boolean copyLog(String text) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) return false;
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("nv-rs launch log", text));
            return true;
        } catch (RuntimeException e) {
            if (text.length() <= CLIPBOARD_FALLBACK_CHARS) return false;
            String trimmed = "[... earlier log trimmed for clipboard ...]\n"
                    + text.substring(text.length() - CLIPBOARD_FALLBACK_CHARS);
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("nv-rs launch log", trimmed));
                return true;
            } catch (RuntimeException ignored) {
                return false;
            }
        }
    }

    private void refreshLaunchState() {
        if (!resumed || isFinishing() || isDestroyed()) return;
        int state = ++launchState;
        syncUpdates.removeCallbacks(updateSync);
        if (launching) return;

        LauncherWork.Operation<?> active = LauncherWork.active();
        GameImport.Progress progress = active == null ? null : active.progress;
        importProgress.show(progress);
        if (active != null) {
            showBusy(progress == null ? active.status : GameImport.syncStatus(progress.totalBytes));
            if (progress != null) syncUpdates.postDelayed(updateSync, 200);
            return;
        }

        LauncherWork.Operation<String> finished = PlayOperation.RESULTS.take();
        if (finished != null) {
            // Play can finish between the old Home pausing and the replacement resuming.
            boolean shouldLaunch = finished == requestedPlay && finished.isLatest();
            if (finished == requestedPlay) requestedPlay = null;
            try {
                String profile = finished.future.join();
                if (shouldLaunch) launchGame(profile);
            } catch (RuntimeException failure) {
                Throwable cause = LauncherWork.cause(failure);
                if (!(cause instanceof PlayOperation.ImportFailure)) showPlayFailure(cause);
            }
            if (launching) return;
        }
        LauncherWork.Operation<Void> recovery = PlayOperation.RECOVERY.take();
        if (recovery != null) recovery.future.whenComplete((unused, failure) -> {
            if (failure != null) recoveryError = "Could not restore the previous game files: " + LauncherWork.message(failure);
        });

        File files = getFilesDir();
        if (recoveryError == null && GameImport.hasInterruptedSwap(files) && PlayOperation.recover(files) != null) {
            showBusy("Restoring previous game files…");
            return;
        }
        PlayerData.Location location = PlayerData.location(this);
        boolean hasPlayerData = location.tree != null;
        if (checkPlayerDataOnResume) {
            checkPlayerDataOnResume = false;
            if (hasPlayerData && PlayerData.ensureSelectedDirectories(this) != null) {
                showBusy("Checking Player data folders…");
                return;
            }
        }
        Uri source = GameFolder.selected(this);
        boolean installed = GameImport.isInstalled(files);
        boolean readable = GameFolder.canRead(this, source);
        boolean hasGame = installed || readable;
        showStatus(playHint, !hasGame ? "Choose a game folder in Settings to play."
                : !hasPlayerData ? "Choose a Player data folder in Settings." : "");
        play.setEnabled(recoveryError == null && hasGame && hasPlayerData);
        String importError = installed && !readable ? null : gameSyncError(source);
        String problem = recoveryError != null ? recoveryError
                : importError != null ? importError : PlayerData.checkError();
        showProfileError(problem);
        if (problem == null && installed && hasPlayerData) {
            Profile.load(this, (values, error) -> {
                if (resumed && state == launchState && LauncherWork.active() == null) showProfileError(error);
            });
        }
    }

    private static String gameSyncError(Uri source) {
        GameImportService.Job last = GameImportService.lastJob();
        if (last == null || !last.tree.equals(source) || !last.future.isCompletedExceptionally()) return null;
        try {
            last.future.join();
            return null;
        } catch (CompletionException failure) {
            return "Could not sync game files: " + LauncherWork.message(failure);
        }
    }

    private void showProfileError(String error) {
        showStatus(profileError, error == null ? "" : error);
    }

    private void showBusy(String message) {
        play.setEnabled(false);
        if (!message.contentEquals(playHint.getText())) playHint.setText(message);
        playHint.setVisibility(View.VISIBLE);
        profileError.setVisibility(View.GONE);
    }
}
