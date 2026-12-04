package org.nvrs.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Keeps the import and its read-only tree grant alive independently of Settings. */
public final class GameImportService extends Service {
    private static final String CHANNEL = "game-import";
    private static final int NOTIFICATION_ID = 1;
    private static final long WAKE_LOCK_TIMEOUT_MS = 60 * 60 * 1000L;

    static final class Job {
        final GameImport.Progress progress = new GameImport.Progress();
        final CompletableFuture<Void> future = new CompletableFuture<>();
    }

    // Accessed only from the main thread. Retain the last result for a reopened Settings page.
    private static Job lastJob;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean running;

    static Job lastJob() {
        return lastJob;
    }

    static CompletableFuture<Void> activeJob() {
        return lastJob == null || lastJob.future.isDone() ? null : lastJob.future;
    }

    static void start(Context context, Uri tree) {
        if (activeJob() != null) return;
        Job job = new Job();
        lastJob = job;
        // Unlike the picker's grant to Settings, this grant lasts until the service stops.
        Intent request = new Intent(context, GameImportService.class).setData(tree)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            context.startForegroundService(request);
        } catch (RuntimeException e) {
            job.future.completeExceptionally(new IOException("Could not start the background import. "
                    + "Open Settings and select the folder again.", e));
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        Job job = lastJob;
        Uri tree = intent == null ? null : intent.getData();
        if (activeJob() == null || tree == null) {
            stopSelf(startId);
            if (job != null && !job.future.isDone())
                job.future.completeExceptionally(new IOException("No folder was selected for import."));
            return START_NOT_STICKY;
        }

        try {
            startForeground(NOTIFICATION_ID, notification());
        } catch (RuntimeException e) {
            stopSelf(startId);
            job.future.completeExceptionally(new IOException("Could not start the background import.", e));
            return START_NOT_STICKY;
        }
        running = true;
        CompletableFuture.runAsync(() -> copy(tree, job.progress))
                .whenComplete((unused, failure) -> main.post(() -> {
                    running = false;
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                    if (failure == null) job.future.complete(null);
                    else job.future.completeExceptionally(failure);
                }));
        return START_NOT_STICKY;
    }

    private void copy(Uri tree, GameImport.Progress progress) {
        // A foreground service alone does not keep the CPU awake when the screen turns off.
        PowerManager.WakeLock wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nv-rs:game-import");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        try {
            GameDocumentTree source = new GameDocumentTree(getContentResolver(), tree);
            GameImport.install(getFilesDir(), source, source.rootId, source.displayPath(), progress);
        } catch (SecurityException e) {
            throw new CompletionException(new IOException("Cannot read the selected folder. "
                    + "Select it again using the Android file picker.", e));
        } catch (IOException e) {
            throw new CompletionException(e);
        } finally {
            wakeLock.release();
        }
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Game import",
                NotificationManager.IMPORTANCE_LOW));
        Intent settings = new Intent(this, SettingsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, settings, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Importing game files")
                .setContentText("Open nv-rs Settings to see progress.")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
