package org.nvrs.android;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Page {
    /** Stay well inside Binder's transaction limit when copying a large log to the clipboard. */
    private static final int CLIPBOARD_FALLBACK_CHARS = 48 * 1024;
    private static final long LOG_POLL_MS = 500L;
    private static final ExecutorService LOG_READER = Executors.newSingleThreadExecutor();
    private Button play;
    private TextView playHint, profileError, logView, logPath;
    private TextView statusGame, statusPlayer, statusDriver, statusMods;
    private LogScrollView logScroll;
    private boolean resumed, launching, checkPlayerDataOnResume, pendingAutoScroll = true;
    private boolean troubleshootingOpen;
    private boolean pendingForceScroll;
    private LauncherWork.Operation<Intent> requestedPlay;
    private String cleanupError;
    private int launchState, logReadId;
    private File shownLogFile;
    private long shownLogLength = -1L, shownLogModified = -1L, shownLogSeq = -1L;
    private String displayedLogText;
    private final Handler syncUpdates = new Handler(Looper.getMainLooper());
    private final Runnable updateSync = this::refreshLaunchState;
    private final Runnable showSlowCheck = () -> {
        LauncherWork.Operation<?> active = LauncherWork.active();
        if (active == null || active.kind != LauncherWork.Kind.PLAYER_CHECK) return;
        play.setEnabled(false);
        play.setText("CHECKING…");
    };
    private final Runnable logListener = () -> scheduleLogRefresh(false);
    private final Runnable logPoll = new Runnable() {
        @Override public void run() {
            if (!resumed || !troubleshootingOpen || isFinishing() || isDestroyed()) return;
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
        LauncherWork.Operation<Intent> retained = (LauncherWork.Operation<Intent>) getLastNonConfigurationInstance();
        requestedPlay = retained;
        page("nv-rs", false);
        // After `page`, which starts the log: before it, a cold start would only reach logcat.
        LaunchLog.line("Home created");

        statusSection();
        troubleshootingSection();

        beginFooter();
        play = primaryButton("PLAY", this::play);
        ((LinearLayout.LayoutParams) play.getLayoutParams()).topMargin = 0;
        play.setMinimumHeight(dp(56));
        play.setTextSize(17.5f);
        play.setLetterSpacing(0.12f);
        play.setEnabled(false);
        playHint = label("");
        playHint.setGravity(Gravity.CENTER_HORIZONTAL);
        playHint.setTextColor(AMBER_DIM);
        playHint.setPadding(0, dp(8), 0, 0);
        playHint.setVisibility(View.GONE);
        profileError = statusLabel();
        profileError.setGravity(Gravity.CENTER_HORIZONTAL);
        profileError.setTextColor(ERROR_INK);
        profileError.setPadding(0, dp(6), 0, 0);
        endFooter();
    }

    private void statusSection() {
        section("System status");
        statusGame = statusRow("GAME FILES");
        hairline(this, body, 9, 9);
        statusPlayer = statusRow("PLAYER DATA");
        hairline(this, body, 9, 9);
        statusDriver = statusRow("GPU DRIVER");
        hairline(this, body, 9, 9);
        statusMods = statusRow("MOD PROFILE");
        endSection();
    }

    private TextView statusRow(String caption) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));

        TextView key = new TextView(this);
        key.setText(caption);
        key.setTextSize(12f);
        key.setTextColor(AMBER_DIM);
        key.setTypeface(condensedTypeface(true));
        key.setLetterSpacing(0.08f);
        key.setPadding(0, 0, dp(12), 0);
        row.addView(key, new LinearLayout.LayoutParams(-2, -2));

        TextView value = new TextView(this);
        value.setText("—");
        value.setTextSize(13.5f);
        value.setTextColor(AMBER_BODY);
        value.setTypeface(monoTypeface(true));
        value.setSingleLine(true);
        value.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        value.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        row.addView(value, new LinearLayout.LayoutParams(0, -2, 1f));
        return value;
    }

    private static void setStatusRow(TextView view, String text, int color) {
        if (!text.contentEquals(view.getText())) view.setText(text);
        if (view.getCurrentTextColor() != color) view.setTextColor(color);
    }

    private void troubleshootingSection() {
        // Folded until asked for: the log is a diagnostic, not something to read on every launch.
        section("Troubleshooting", open -> {
            troubleshootingOpen = open;
            // The poll only runs while the log is on screen: unfolding starts it, folding stops it.
            syncUpdates.removeCallbacks(logPoll);
            if (open) {
                scheduleLogRefresh(true);
                syncUpdates.postDelayed(logPoll, LOG_POLL_MS);
            }
        });

        logScroll = new LogScrollView(this);
        logScroll.setBackground(box(this, INPUT_BG, BORDER, 2));
        logScroll.setVerticalScrollBarEnabled(true);
        logScroll.setFillViewport(true);

        logView = new TextView(this);
        logView.setText("Reading launch log…");
        logView.setTextSize(10.5f);
        logView.setTypeface(monoTypeface(false));
        logView.setTextColor(AMBER_BODY);
        logView.setLineSpacing(0f, 1.2f);
        logView.setTextIsSelectable(true);
        int pad = dp(8);
        logView.setPadding(pad, pad, pad, pad);
        logView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (pendingAutoScroll) scrollLogToBottom.run();
        });
        logScroll.addView(logView, new FrameLayout.LayoutParams(-1, -2));

        body.addView(logScroll, new LinearLayout.LayoutParams(-1, dp(116)));

        logPath = label("Log: ");
        logPath.setTextSize(10);
        logPath.setTextColor(AMBER_DIM);
        logPath.setTypeface(monoTypeface(false));
        logPath.setPadding(0, dp(6), 0, 0);

        LinearLayout actions = buttonRow();
        rowButton(actions, "Copy logs", this::copyLogs);
        rowButton(actions, "Report issue", this::reportIssue);
        endSection();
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
        cleanupError = null;
        LauncherWork.addListener(updateSync);
        LaunchLog.addListener(logListener);
        refreshLaunchState();
        scheduleLogRefresh(false);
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
        syncUpdates.removeCallbacks(showSlowCheck);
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
        requestedPlay.onReady = game -> {
            requestedPlay = null;
            launchGame(game);
        };
    }

    private void launchGame(Intent game) {
        if (!resumed || isFinishing() || isDestroyed()) return;
        String profile = game.getBooleanExtra(GameActivity.MODDED, false) ? "mods" : "game";
        LaunchLog.stage("launching the game activity (" + profile + ")");
        startActivity(game);
        launching = true;
    }

    private void scheduleLogRefresh(boolean forceScroll) {
        if (!resumed || !troubleshootingOpen || isFinishing() || isDestroyed()) return;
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
            showDialog(this, dialogBuilder(this, "Could not start the game")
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

    private void updateQuickStatusRows(PlayerData.Location location, int state) {
        Uri selectedGame = GameFolder.selected(this);
        boolean hasGame = GameFolder.canRead(this, selectedGame);
        boolean hasPlayerData = location.tree != null;
        setStatusRow(statusGame,
                hasGame ? GameFolder.label(this) : (selectedGame != null ? "Access lost" : "Not set"),
                hasGame ? AMBER_BRIGHT : (selectedGame != null ? ERROR_INK : AMBER_DIM));
        setStatusRow(statusPlayer,
                hasPlayerData ? location.label : "Not set",
                hasPlayerData ? AMBER_BRIGHT : AMBER_DIM);
        refreshDriverRow(state);
        if (!hasPlayerData) {
            setStatusRow(statusMods, "Not set", AMBER_DIM);
        } else {
            ModStore.Listing cached = ModStore.cachedList(location.tree);
            if (cached != null) applyModStatus(cached);
        }
    }

    private void refreshLaunchState() {
        if (!resumed || isFinishing() || isDestroyed()) return;
        int state = ++launchState;
        syncUpdates.removeCallbacks(updateSync);
        syncUpdates.removeCallbacks(showSlowCheck);
        if (launching) return;
        if (!"PLAY".contentEquals(play.getText())) play.setText("PLAY");

        PlayerData.Location location = PlayerData.location(this);
        updateQuickStatusRows(location, state);

        LauncherWork.Operation<?> active = LauncherWork.active();
        if (active != null) {
            if (active.kind == LauncherWork.Kind.PLAYER_CHECK) checkingFolders();
            else showBusy(active.status);
            return;
        }

        LauncherWork.Operation<Intent> finished = PlayOperation.RESULTS.take();
        if (finished != null) {
            // Play can finish between the old Home pausing and the replacement resuming.
            boolean shouldLaunch = finished == requestedPlay && finished.isLatest();
            if (finished == requestedPlay) requestedPlay = null;
            try {
                Intent game = finished.future.join();
                if (shouldLaunch) launchGame(game);
            } catch (RuntimeException failure) {
                showPlayFailure(LauncherWork.cause(failure));
            }
            if (launching) return;
        }
        LauncherWork.Operation<Void> cleanup = PlayOperation.CLEANUP.take();
        if (cleanup != null) cleanup.future.whenComplete((unused, failure) -> {
            if (failure != null) {
                cleanupError = "Could not remove the old copied game files: "
                        + LauncherWork.message(failure);
            }
        });

        File files = getFilesDir();
        if (cleanupError == null && GameImport.hasLegacyStorage(files)
                && PlayOperation.cleanupLegacy(files) != null) {
            showBusy("Removing old copied game files…");
            return;
        }
        boolean hasPlayerData = location.tree != null;
        if (checkPlayerDataOnResume) {
            checkPlayerDataOnResume = false;
            if (hasPlayerData && PlayerData.ensureSelectedDirectories(this) != null) {
                checkingFolders();
                return;
            }
        }
        boolean hasGame = GameFolder.canRead(this, GameFolder.selected(this));
        showStatus(playHint, !hasGame ? "Choose a game folder in Settings to play."
                : !hasPlayerData ? "Choose a Player data folder in Settings." : "");
        play.setEnabled(cleanupError == null && hasGame && hasPlayerData);
        String problem = cleanupError != null ? cleanupError : PlayerData.checkError();
        showProfileError(problem);
        if (problem == null && hasGame && hasPlayerData) {
            Profile.load(this, (values, error) -> {
                if (resumed && state == launchState && LauncherWork.active() == null) showProfileError(error);
            });
            ModStore.list(this).whenComplete((listing, err) -> syncUpdates.post(() -> {
                if (!resumed || state != launchState || LauncherWork.active() != null) return;
                if (err != null) setStatusRow(statusMods, "Check Mod Manager", AMBER_DIM);
                else if (listing != null) applyModStatus(listing);
            }));
        }
    }

    private void refreshDriverRow(int state) {
        android.content.Context app = getApplicationContext();
        WeakReference<MainActivity> ref = new WeakReference<>(this);
        LOG_READER.execute(() -> {
            String summary = LaunchLog.driverSummary(app);
            syncUpdates.post(() -> {
                MainActivity activity = ref.get();
                if (activity == null || !activity.resumed || state != activity.launchState) return;
                boolean fallback = summary.startsWith("Stock on next launch.");
                String text = fallback ? "Stock (fallback)" : summary;
                int color = fallback ? ERROR_INK : ("Stock".equals(summary) ? AMBER_BODY : AMBER_BRIGHT);
                setStatusRow(activity.statusDriver, text, color);
            });
        });
    }

    private void applyModStatus(ModStore.Listing listing) {
        int enabled = 0;
        int total = 0;
        if (!listing.rows.isEmpty()) {
            for (String line : listing.rows.split("\n")) {
                if (line.isEmpty()) continue;
                total++;
                if (line.startsWith("1\t")) enabled++;
            }
        }
        if (total == 0) setStatusRow(statusMods, "Vanilla", AMBER_BODY);
        else if (enabled == 0) setStatusRow(statusMods, "0 / " + total + " enabled", AMBER_DIM);
        else setStatusRow(statusMods, enabled + " active", AMBER_BRIGHT);
    }

    private void showProfileError(String error) {
        showStatus(profileError, error == null ? "" : error);
    }

    private void checkingFolders() {
        // play() rejects active work immediately. Delay only the visual change so quick
        // resume checks neither dim PLAY nor grow the footer with a transient status line.
        syncUpdates.postDelayed(showSlowCheck, 250L);
    }

    private void showBusy(String message) {
        play.setEnabled(false);
        if (!message.contentEquals(playHint.getText())) playHint.setText(message);
        playHint.setVisibility(View.VISIBLE);
        profileError.setVisibility(View.GONE);
    }
}
