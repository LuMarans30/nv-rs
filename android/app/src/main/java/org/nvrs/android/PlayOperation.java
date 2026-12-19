package org.nvrs.android;

import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.IOException;

/** Play keeps the launcher slot from profile validation through the launch decision. */
final class PlayOperation {
    static final LauncherWork.Results<Intent> RESULTS = new LauncherWork.Results<>();
    static final LauncherWork.Results<Void> CLEANUP = new LauncherWork.Results<>();

    static final class PlayerDataFailure extends IOException {
        PlayerDataFailure(Throwable cause) {
            super(cause instanceof SecurityException ? "Android lost access to the folder. Choose it again."
                    : LauncherWork.message(cause), cause);
        }
    }

    static LauncherWork.Operation<Intent> start(Context context) {
        Context app = context.getApplicationContext();
        return RESULTS.keep(LauncherWork.start(LauncherWork.Kind.PLAY, "Opening Player data folder…", op -> {
            File files = app.getFilesDir();
            // One session for the whole Play: a Play while the game holds the profile fails here
            // at once, instead of after a walk that changed nothing, and everything below reads
            // and writes one profile. Every call in here must stay aware that the lock is held
            // (ProfileSession is not reentrant: `GameImport.cleanupLegacyStorageLocked`).
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                LaunchLog.stage("Play: opening Player data folder");
                PlayerDataTree player;
                try {
                    player = PlayerData.prepareLocked(app);
                } catch (IOException | RuntimeException e) {
                    LaunchLog.line("Play: could not open Player data: " + e);
                    throw new PlayerDataFailure(e);
                }
                PlayerData.clearCheckError();
                LaunchLog.stage("Play: Player data ready");

                op.phase("Checking game folder…");
                LaunchLog.stage("Play: checking game folder");
                GameDocumentTree game = GameDocumentTree.granted(() -> {
                    GameDocumentTree opened = GameFolder.open(app);
                    if (opened == null) {
                        throw new IOException("Choose a game folder in Settings to play.");
                    }
                    opened.validateGame();
                    return opened;
                });
                LaunchLog.stage("Play: game folder ready");

                if (GameImport.hasLegacyStorage(files)) {
                    op.phase("Removing old copied game files…");
                    LaunchLog.stage("Play: cleaning up legacy copied files");
                    GameImport.cleanupLegacyStorageLocked(files);
                }

                // Both trees are indexed here, in the launcher: walking SAF blocks
                // `NativeActivity.onStart` on the Java UI thread inside the game process for longer
                // than Android's unresponsive-window watchdog allows, so the game starts from these
                // packed rows and its own start-up draws at once. A fingerprint of the few roots
                // whose change can alter the index lets a repeated Play keep the packed rows it
                // already has, without reading or rewriting them.
                long fingerprinted = android.os.SystemClock.elapsedRealtime();
                String baseFingerprint = GameDocumentTree.granted(game::fingerprint);
                LaunchLog.line("Play: game fingerprint took "
                        + (android.os.SystemClock.elapsedRealtime() - fingerprinted) + " ms");
                byte[] base = null;
                if (!GameVfs.current(files, false, baseFingerprint)) {
                    op.phase("Indexing game files…");
                    LaunchLog.stage("Play: indexing game files");
                    base = GameDocumentTree.granted(game::snapshot);
                }
                GameVfs.writeBase(files, baseFingerprint, base);

                op.phase("Preparing mods…");
                LaunchLog.stage("Play: preparing mods");
                // Reclaim abandoned uploads first: their staging names would otherwise look like
                // a change to the fingerprint, and a stale one would look like no change.
                player.prepareModsFolder();
                long modsStarted = android.os.SystemClock.elapsedRealtime();
                String modsFingerprint = player.modsFingerprint();
                LaunchLog.line("Play: mods fingerprint took "
                        + (android.os.SystemClock.elapsedRealtime() - modsStarted) + " ms");
                String profile = ModStore.prepareForPlay(files, player, game, op,
                        modsFingerprint, baseFingerprint);
                if ("mods".equals(profile)) {
                    byte[] mods = null;
                    String tree = player.treeUri().toString();
                    DllWarnings warnings = GameVfs.current(files, true, modsFingerprint)
                            ? DllWarnings.read(files, tree) : null;
                    if (warnings == null) {
                        op.phase("Indexing mod files…");
                        LaunchLog.stage("Play: indexing mod files");
                        warnings = new DllWarnings();
                        mods = player.snapshotEnabledMods(warnings);
                        warnings.save(files, tree);
                    }
                    GameVfs.writeMods(files, modsFingerprint, mods);
                    warnings.log(LaunchLog::line);
                } else {
                    GameVfs.removeMods(files);
                }
                TouchSettings touch;
                try {
                    touch = TouchStore.readLocked(app, player);
                } catch (IOException | RuntimeException e) {
                    LaunchLog.line("Play: using default touch controls: " + e);
                    touch = TouchSettings.DEFAULT;
                }
                LaunchLog.stage("Play: ready for " + profile);
                Intent launch = new Intent(app, GameActivity.class).putExtra(GameActivity.MODDED, "mods".equals(profile));
                return TouchStore.attach(launch, touch);
            } catch (SecurityException e) {
                throw new IOException("Android lost access to Player data. Choose the folder again.", e);
            }
        }));
    }

    /**
     * Settings' Maintenance Re-scan: clears one tree's packed rows so the next Play walks
     * that tree again.
     *
     * <p>Nothing is walked here: the files are a few kilobytes, and the next Play does the work
     * it would have done had a fingerprint changed. The installation and the mods are separate
     * trees, so clearing one leaves the other's rows (and the seconds their walk costs) alone.
     */
    static LauncherWork.Operation<Void> rescan(Context context, boolean mods) {
        Context app = context.getApplicationContext();
        String status = mods ? "Clearing the mods index…" : "Clearing the game index…";
        return LauncherWork.start(LauncherWork.Kind.RECOVERY, status, op -> {
            File files = app.getFilesDir();
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                if (mods) {
                    GameVfs.invalidateMods(files);
                    DllWarnings.clear(files);
                } else {
                    GameVfs.invalidateGame(files);
                }
            } catch (SecurityException e) {
                throw new IOException("Android lost access to the app's storage. Reopen nv-rs.", e);
            }
            LaunchLog.stage(mods ? "Re-scan: mods index cleared" : "Re-scan: game index cleared");
            return null;
        });
    }

    /** Home's background reclaim of the storage older releases used for their copies. */
    static LauncherWork.Operation<Void> cleanupLegacy(File files) {
        return CLEANUP.keep(LauncherWork.start(LauncherWork.Kind.RECOVERY,
                "Removing old copied game files…", op -> {
                    LaunchLog.stage("Cleanup: removing legacy copied game files");
                    GameImport.cleanupLegacyStorage(files);
                    return null;
                }));
    }
}
