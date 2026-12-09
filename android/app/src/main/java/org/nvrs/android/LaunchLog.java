package org.nvrs.android;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The launch log both processes append to: app-private, bounded, and readable after a failed
 * {@code :game} start. The launcher starts a new log on a fresh process and keeps the previous one
 * when it saw a game launch. Rust redirects its stdout/stderr to the same file, so a panic or a
 * driver message is there too.
 */
final class LaunchLog {
    private static final String TAG = "nv-rs";
    private static final String CURRENT = "launch-current.log";
    private static final String PREVIOUS = "launch-previous.log";
    /** A log is trimmed to {@link #KEEP_BYTES} once it grows past this. */
    private static final long MAX_BYTES = 512 * 1024;
    private static final long KEEP_BYTES = 384 * 1024;
    /** What "Copy logs" copies at most. */
    private static final int SHOW_BYTES = 160 * 1024;
    /** Compact tail shown in Home's live log ticker. */
    private static final int LIVE_BYTES = 4 * 1024;
    private static final int LIVE_LINES = 24;
    /** A user's issue note is kept inside a browser's URL limit. */
    private static final int MAX_NOTES = 2000;
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean NOTIFY_PENDING = new AtomicBoolean();
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final Runnable NOTIFY = () -> {
        NOTIFY_PENDING.set(false);
        for (Runnable listener : LISTENERS) listener.run();
    };
    private static FileOutputStream stream;
    private static File currentFile;
    private static boolean launcherStarted;
    private static volatile boolean currentActive;
    private static volatile boolean currentHasGame;

    private LaunchLog() {}

    static void addListener(Runnable listener) {
        LISTENERS.addIfAbsent(listener);
    }

    static void removeListener(Runnable listener) {
        LISTENERS.remove(listener);
    }

    static long sequence() {
        return SEQUENCE.get();
    }

    static void showCurrent() {
        currentActive = true;
        SEQUENCE.incrementAndGet();
        notifyListeners();
    }

    private static void notifyListeners() {
        if (!LISTENERS.isEmpty() && NOTIFY_PENDING.compareAndSet(false, true)) {
            MAIN.post(NOTIFY);
        }
    }

    static File directory(Context context) {
        File dir = new File(context.getFilesDir(), "logs");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            Log.w(TAG, "Could not create the launch log directory");
        return dir;
    }

    static File current(Context context) {
        return new File(directory(context), CURRENT);
    }

    static File previous(Context context) {
        return new File(directory(context), PREVIOUS);
    }

    /** The file the {@code :game} process's native stdout and stderr are appended to. */
    static String nativePath(Context context) {
        return current(context).getAbsolutePath();
    }

    /**
     * Called once in the launcher process. A log that saw a game launch becomes the previous
     * one, so the newest failed launch survives the next app start.
     */
    static void beginLauncher(Context context) {
        synchronized (LOCK) {
            if (launcherStarted)
                return;
            launcherStarted = true;
            File current = current(context);
            File previous = previous(context);
            if (contains(current, "process: game")) {
                if (previous.exists() && !previous.delete())
                    Log.w(TAG, "Could not remove the old launch log");
                if (!current.renameTo(previous))
                    Log.w(TAG, "Could not rotate the launch log");
            }
            open(current);
            header(context, "launcher");
        }
    }

    /** Called once in {@code :game} before the native activity starts. */
    static void beginGame(Context context) {
        synchronized (LOCK) {
            if (stream != null)
                return;
            open(current(context));
            header(context, "game");
        }
    }

    private static void open(File file) {
        try {
            stream = new FileOutputStream(file, true);
            currentFile = file;
        } catch (IOException e) {
            Log.w(TAG, "Could not open the launch log", e);
        }
    }

    private static void header(Context context, String process) {
        line("===== nv-rs launch =====");
        line("process: " + process + " (pid " + android.os.Process.myPid() + ")");
        line("build: " + buildSummary(context));
        line("commit: " + BuildConfig.GIT_COMMIT);
        line("android: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        line("device: " + deviceSummary());
        line("abi: " + String.join(", ", Build.SUPPORTED_ABIS));
        line("gpu driver: " + driverSummary(context));
        line("stage: " + (process.equals("game") ? "game process started" : "launcher started"));
    }

    /** One line in the log and in Android's own log. */
    static void line(String text) {
        synchronized (LOCK) {
            Log.i(TAG, text);
            if (stream == null || currentFile == null)
                return;
            try {
                trim(currentFile);
                String prefix = TIME.format(Instant.now()) + " " + android.os.Process.myPid()
                        + " " + Thread.currentThread().getName() + " ";
                stream.write((prefix + text.replace('\0', ' ') + "\n")
                        .getBytes(StandardCharsets.UTF_8));
                stream.flush();
                SEQUENCE.incrementAndGet();
                notifyListeners();
            } catch (IOException e) {
                Log.w(TAG, "Could not write the launch log", e);
            }
        }
    }

    /** A startup stage, so a launch that stopped early says where. */
    static void stage(String stage) {
        currentActive = true;
        line("stage: " + stage);
    }

    /**
     * Keeps the log under {@link #MAX_BYTES}: the oldest half is dropped. The newest `stage:` line
     * is written again after the marker, because `reportBody` names it and a chatty renderer can
     * bury it under more output than the kept half holds.
     */
    private static void trim(File file) throws IOException {
        if (file.length() <= MAX_BYTES)
            return;
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            long length = raf.length();
            long keep = Math.min(KEEP_BYTES, length);
            byte[] dropped = new byte[(int) (length - keep)];
            raf.readFully(dropped);
            byte[] tail = new byte[(int) keep];
            raf.readFully(tail);
            String stage = lastStageLine(new String(tail, StandardCharsets.UTF_8));
            if (stage == null) stage = lastStageLine(new String(dropped, StandardCharsets.UTF_8));
            raf.setLength(0);
            raf.seek(0);
            raf.write(("[... earlier launch log trimmed ...]\n").getBytes(StandardCharsets.UTF_8));
            if (stage != null) raf.write((stage + "\n").getBytes(StandardCharsets.UTF_8));
            raf.write(tail);
        }
    }

    /** The last `stage:` line in `text`, with no trailing newline, or null if there is none. */
    private static String lastStageLine(String text) {
        int at = text.lastIndexOf("stage: ");
        if (at < 0) return null;
        int end = text.indexOf('\n', at);
        return text.substring(at, end < 0 ? text.length() : end).trim();
    }

    /** True when the text is in the file (read in bounded chunks). */
    private static boolean contains(File file, String text) {
        if (!file.isFile())
            return false;
        byte[] needle = text.getBytes(StandardCharsets.UTF_8);
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] buffer = new byte[64 * 1024];
            int carry = 0;
            int read;
            while ((read = raf.read(buffer, carry, buffer.length - carry)) > 0) {
                int total = carry + read;
                for (int i = 0; i + needle.length <= total; i++) {
                    boolean hit = true;
                    for (int k = 0; k < needle.length; k++)
                        if (buffer[i + k] != needle[k]) {
                            hit = false;
                            break;
                        }
                    if (hit)
                        return true;
                }
                carry = Math.min(needle.length - 1, total);
                System.arraycopy(buffer, total - carry, buffer, 0, carry);
            }
        } catch (IOException e) {
            Log.w(TAG, "Could not read the launch log", e);
        }
        return false;
    }

    /**
     * The log of the latest launch: the current one once Play starts or if it has a game start,
     * else the previous one (rotated on this app start), else the current one.
     */
    static File lastLaunch(Context context) {
        File current = current(context);
        File previous = previous(context);
        if (currentActive || currentHasGame || !previous.isFile())
            return current;
        if (contains(current, "process: game")) {
            currentHasGame = true;
            return current;
        }
        return previous;
    }

    /** The last {@link #SHOW_BYTES} of the latest log (nothing before any launch). */
    static String readLast(Context context) {
        return read(lastLaunch(context), SHOW_BYTES);
    }

    /** The whole latest log (it is bounded at {@link #MAX_BYTES}). */
    static String readWhole(Context context) {
        return read(lastLaunch(context), (int) MAX_BYTES);
    }

    /** Last {@link #LIVE_LINES} lines (up to {@link #LIVE_BYTES}) for Home's live ticker. */
    static String readLive(File file) {
        String text = read(file, LIVE_BYTES);
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        if (end < text.length()) text = text.substring(0, end);
        int lines = 0;
        for (int i = end - 1; i >= 0; i--) {
            if (text.charAt(i) == '\n' && ++lines == LIVE_LINES) {
                return text.substring(i + 1);
            }
        }
        return text;
    }

    static String read(File file, int maxBytes) {
        if (!file.isFile())
            return "";
        synchronized (LOCK) {
            try {
                if (stream != null && file.equals(currentFile))
                    stream.flush();
            } catch (IOException ignored) {
            }
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long keep = Math.min(maxBytes, length);
            byte[] tail = new byte[(int) keep];
            raf.seek(length - keep);
            raf.readFully(tail);
            String text = new String(tail, StandardCharsets.UTF_8);
            // A tail read may start inside a multi-byte character or a line.
            int newline = length > keep ? text.indexOf('\n') : -1;
            if (newline >= 0 && newline + 1 < text.length())
                text = text.substring(newline + 1);
            return text;
        } catch (IOException e) {
            Log.w(TAG, "Could not read the launch log", e);
            return "";
        }
    }

    /** The deepest "stage:" line of a launch log, or "unknown". */
    static String lastStage(File file) {
        String text = read(file, (int) MAX_BYTES);
        String stage = "unknown";
        int at = text.lastIndexOf("stage: ");
        if (at >= 0) {
            int end = text.indexOf('\n', at);
            String value = text.substring(at + "stage: ".length(), end < 0 ? text.length() : end).trim();
            if (!value.isEmpty())
                stage = value;
        }
        return stage;
    }

    /**
     * The most recent {@code :game} exit Android remembers (API 30+): its reason says whether a
     * launch crashed, was signalled, or was killed by the system.
     */
    static String exitSummary(Context context) {
        if (Build.VERSION.SDK_INT < 30)
            return "";
        try {
            return ExitInfo.summary(context);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read the game process's exit reason", e);
            return "";
        }
    }

    /** API 30's exit history, in its own class so older systems never resolve it. */
    private static final class ExitInfo {
        static String summary(Context context) {
            ActivityManager manager = context.getSystemService(ActivityManager.class);
            List<android.app.ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(
                    context.getPackageName(), 0, 10);
            for (android.app.ApplicationExitInfo exit : exits) {
                String process = exit.getProcessName();
                if (process == null || !process.endsWith(":game"))
                    continue;
                String description = exit.getDescription();
                return "last :game exit: " + reason(exit.getReason()) + " (status "
                        + exit.getStatus() + ")"
                        + (description == null || description.isEmpty() ? "" : ": " + description)
                        + " at " + TIME.format(Instant.ofEpochMilli(exit.getTimestamp()));
            }
            return "";
        }

        private static String reason(int reason) {
            switch (reason) {
                case android.app.ApplicationExitInfo.REASON_EXIT_SELF: return "exited itself";
                case android.app.ApplicationExitInfo.REASON_SIGNALED: return "signalled";
                case android.app.ApplicationExitInfo.REASON_LOW_MEMORY: return "low memory";
                case android.app.ApplicationExitInfo.REASON_CRASH: return "Java crash";
                case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE: return "native crash";
                case android.app.ApplicationExitInfo.REASON_ANR: return "not responding";
                case android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "initialization failure";
                case android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "permission change";
                case android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "excessive resource use";
                case android.app.ApplicationExitInfo.REASON_USER_REQUESTED: return "user requested";
                case android.app.ApplicationExitInfo.REASON_USER_STOPPED: return "user stopped";
                case android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "dependency died";
                case android.app.ApplicationExitInfo.REASON_OTHER: return "other";
                case android.app.ApplicationExitInfo.REASON_FREEZER: return "frozen by the system";
                case android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "package updated";
                case android.app.ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "package state changed";
                default: return "reason " + reason;
            }
        }
    }

    /** The device/build/GPU block the GitHub issue starts with. */
    static String reportBody(Context context, String notes) {
        File last = lastLaunch(context);
        String exit = exitSummary(context);
        StringBuilder body = new StringBuilder()
                .append("Device: ").append(deviceSummary()).append('\n')
                .append("Build: ").append(buildSummary(context)).append('\n')
                .append("Commit: ").append(BuildConfig.GIT_COMMIT).append('\n')
                .append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
                .append("ABI: ").append(String.join(", ", Build.SUPPORTED_ABIS)).append('\n')
                .append("GPU: ").append(driverSummary(context)).append('\n')
                .append("Last startup stage: ").append(lastStage(last)).append('\n');
        if (!exit.isEmpty())
            body.append(exit).append('\n');
        body.append("\nWhat happened:\n");
        String note = notes == null ? "" : notes.trim();
        if (note.length() > MAX_NOTES)
            note = note.substring(0, MAX_NOTES) + "...";
        body.append(note.isEmpty() ? "(describe what you saw and how to reproduce it)" : note);
        body.append("\n\nLaunch log:\n[ PASTE LOG HERE ]\n");
        return body.toString();
    }

    static String deviceSummary() {
        return Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")";
    }

    static String buildSummary(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return info.versionName + " (" + code + ")";
        } catch (Exception e) {
            return "unknown";
        }
    }

    static String driverSummary(Context context) {
        try {
            return driverValue(new DriverStore(context).summary());
        } catch (RuntimeException e) {
            return "unknown (" + e.getMessage() + ")";
        }
    }

    /** `Stock`, the selected driver's title, or the summary's own text without its label. */
    private static String driverValue(String summary) {
        for (String prefix : new String[] {
                "Current GPU driver: ", "GPU driver selected: ", "GPU driver: "}) {
            if (summary.startsWith(prefix))
                return summary.substring(prefix.length());
        }
        return summary;
    }
}
