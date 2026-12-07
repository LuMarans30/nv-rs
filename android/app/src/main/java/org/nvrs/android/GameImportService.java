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

/** Syncs from the app's persisted read-only tree grant independently of Settings. */
public final class GameImportService extends Service {
    private static final String CHANNEL = "game-import";
    private static final int NOTIFICATION_ID = 1;
    private static final long WAKE_LOCK_TIMEOUT_MS = 60 * 60 * 1000L;

    static final class Job {
        final Uri tree;
        final GameImport.Progress progress = new GameImport.Progress();
        // False means the source was unavailable and the existing import was kept.
        final CompletableFuture<Boolean> future = new CompletableFuture<>();

        Job(Uri tree) {
            this.tree = tree;
        }
    }

    // Written by the launcher worker, read by the service and launcher pages.
    private static volatile Job lastJob;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean running;

    static Job lastJob() {
        return lastJob;
    }

    static Job start(Context context, Uri tree) {
        Job previous = lastJob;
        if (previous != null && !previous.future.isDone()) return null;
        Job job = new Job(tree);
        lastJob = job;
        try {
            context.startForegroundService(new Intent(context, GameImportService.class).setData(tree));
        } catch (RuntimeException e) {
            job.future.completeExceptionally(new IOException("Could not start the background sync. Try Play again.", e));
        }
        return job;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        Job job = lastJob;
        Uri tree = intent == null ? null : intent.getData();
        if (job == null || job.future.isDone() || !job.tree.equals(tree)) {
            if (job != null && !job.future.isDone())
                job.future.completeExceptionally(new IOException("No folder was selected for import."));
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        try {
            startForeground(NOTIFICATION_ID, notification());
        } catch (RuntimeException e) {
            job.future.completeExceptionally(new IOException("Could not start the background import.", e));
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        running = true;
        try {
            CompletableFuture.supplyAsync(() -> copy(tree, job.progress))
                    .whenComplete((synced, failure) -> main.post(() -> finish(job, synced, failure)));
        } catch (RuntimeException e) {
            finish(job, null, e);
        }
        return START_NOT_STICKY;
    }

    private void finish(Job job, Boolean synced, Throwable failure) {
        running = false;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        } finally {
            if (failure == null) job.future.complete(synced);
            else job.future.completeExceptionally(failure);
        }
    }

    private boolean copy(Uri tree, GameImport.Progress progress) {
        // A foreground service alone does not keep the CPU awake when the screen turns off.
        PowerManager.WakeLock wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nv-rs:game-import");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        try {
            GameImport.recoverInterruptedSwap(getFilesDir());
            GameDocumentTree source = new GameDocumentTree(getContentResolver(), tree);
            if (!source.rootAvailable()) {
                if (GameImport.isInstalled(getFilesDir())) return false;
                throw new IOException("The game folder is unavailable. Use Choose folder in Settings to select it again.");
            }
            GameImport.install(getFilesDir(), source, source.rootId, source.displayPath(), progress);
            if (!GameFolder.wasSynced(this, tree)) GameFolder.markSynced(this, tree);
            return true;
        } catch (SecurityException e) {
            throw new CompletionException(new IOException("Cannot read the selected folder. "
                    + "Use Choose folder to grant access again.", e));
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
        Intent home = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, home, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Syncing game files")
                .setContentText("Open nv-rs to see progress.")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
