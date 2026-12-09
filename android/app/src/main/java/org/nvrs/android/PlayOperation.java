package org.nvrs.android;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletionException;

/** Play keeps the launcher slot from profile validation through the launch decision. */
final class PlayOperation {
    static final LauncherWork.Results<String> RESULTS = new LauncherWork.Results<>();
    static final LauncherWork.Results<Void> RECOVERY = new LauncherWork.Results<>();

    static final class PlayerDataFailure extends IOException {
        PlayerDataFailure(Throwable cause) {
            super(cause instanceof SecurityException ? "Android lost access to the folder. Select it again."
                    : LauncherWork.message(cause), cause);
        }
    }

    // The service retains the actual sync error for Home and Settings.
    static final class ImportFailure extends IOException {
        ImportFailure(Throwable cause) { super(cause); }
    }

    static LauncherWork.Operation<String> start(Context context) {
        Context app = context.getApplicationContext();
        return RESULTS.keep(LauncherWork.start(LauncherWork.Kind.PLAY, "Opening Player data folder…", op -> {
            File files = app.getFilesDir();
            LaunchLog.stage("Play: opening Player data folder");
            PlayerDataTree player;
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                player = PlayerData.prepareLocked(app);
            } catch (IOException | RuntimeException e) {
                LaunchLog.line("Play: could not open Player data: " + e);
                throw new PlayerDataFailure(e);
            }
            PlayerData.clearCheckError();
            LaunchLog.stage("Play: Player data ready");

            Uri source = GameFolder.selected(app);
            if (GameFolder.canRead(app, source)) {
                LaunchLog.stage("Play: syncing game files");
                GameImportService.Job job = GameImportService.start(app, source);
                if (job == null) throw new IOException("Game import is already running.");
                op.phase(GameImport.syncStatus(job.progress.totalBytes), job.progress);
                // The foreground service has its own worker, independent of this launcher queue.
                try {
                    job.future.join();
                } catch (CompletionException e) {
                    throw new ImportFailure(LauncherWork.cause(e));
                }
                LaunchLog.stage("Play: game files synced");
            }

            op.phase("Syncing mods…", null);
            LaunchLog.stage("Play: syncing mods");
            if (!GameImport.isInstalled(files)) throw new IOException("No game installation found.");
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                String profile = ModStore.prepareForPlay(files, player, op);
                LaunchLog.stage("Play: ready for " + profile);
                return profile;
            } catch (SecurityException e) {
                throw new IOException("Android lost access to Player data. Select the folder again.", e);
            }
        }));
    }

    static LauncherWork.Operation<Void> recover(File files) {
        return RECOVERY.keep(LauncherWork.start(LauncherWork.Kind.RECOVERY, "Restoring previous game files…", op -> {
            LaunchLog.stage("Play: restoring previous game files");
            GameImport.recoverInterruptedSwap(files);
            return null;
        }));
    }
}
