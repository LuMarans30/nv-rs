package org.nvrs.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Walks one SAF tree once into snapshot rows.
 *
 * <p>Every folder is a separate `DocumentsContract` query, and a modpack can hold more than a
 * thousand of them: walking them one after another took tens of seconds before the game's window
 * could draw. The folders are independent, so they are listed on a small pool of threads and the
 * result is sorted by path afterwards, which keeps the packed snapshot deterministic.
 */
final class SnapshotWalk {
    /** One tree's folders, by document ID. */
    interface Lister {
        List<SnapshotCodec.Entry> children(String docId) throws IOException;
    }

    /** The deepest a folder may be, as `mod-install::overlay::MAX_DEPTH`. */
    private static final int MAX_DEPTH = 64;

    /**
     * One pool for every tree: a modpack walks a tree per enabled mod, and a pool for each was
     * a thread churn the walk never needed. Its threads idle out on their own.
     */
    private static final ForkJoinPool POOL = new ForkJoinPool(
            Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors())));

    private SnapshotWalk() {
    }

    /**
     * The rows of the tree under `rootId`, with `rootPath` (for example `Data`) as their parent:
     * one row per file and folder, folders before the entries inside them, sorted by path.
     *
     * @param mod true for a mod's content root: hidden names and the installer's own files
     *            ({@link GameImport#isLeftOut}) never enter the game's Data.
     * @param allowed receives the document ID of every file (not folder) that was walked.
     */
    static List<SnapshotCodec.SnapshotRow> walk(Lister lister, String rootId, String rootPath,
            boolean mod, int maxEntries, Set<String> allowed) throws IOException {
        Walk walk = new Walk(lister, rootPath, mod, maxEntries, allowed);
        POOL.invoke(walk.task(rootId, rootPath, 0));
        // A revoked grant is a SecurityException the launcher turns into "select the folder
        // again"; flattening it into an IOException loses that answer.
        Throwable failure = walk.failure.get();
        if (failure instanceof IOException) throw (IOException) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        if (failure != null) throw new IOException(failure);
        if (walk.entries.get() > maxEntries) throw new IOException(walk.tooMany);
        walk.rows.sort(Comparator.comparing(row -> row.path));
        return walk.rows;
    }

    private static final class Walk {
        final Lister lister;
        final boolean mod;
        final int maxEntries;
        final Set<String> allowed;
        final List<SnapshotCodec.SnapshotRow> rows = new ArrayList<>();
        final AtomicInteger entries = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final String tooMany;

        Walk(Lister lister, String rootPath, boolean mod, int maxEntries, Set<String> allowed) {
            this.lister = lister;
            this.mod = mod;
            this.maxEntries = maxEntries;
            this.allowed = allowed;
            this.tooMany = mod ? "The mods folder has too many files." : "The Data folder has too many files.";
        }

        Dir task(String id, String path, int depth) {
            return new Dir(this, id, path, depth);
        }
    }

    private static final class Dir extends RecursiveAction {
        private final Walk walk;
        private final String id;
        private final String path;
        private final int depth;

        Dir(Walk walk, String id, String path, int depth) {
            this.walk = walk;
            this.id = id;
            this.path = path;
            this.depth = depth;
        }

        private boolean aborted() {
            return walk.failure.get() != null || walk.entries.get() > walk.maxEntries;
        }

        private void fail(String message) {
            walk.failure.compareAndSet(null, new IOException(message));
        }

        @Override protected void compute() {
            if (aborted()) return;
            List<SnapshotCodec.Entry> entries;
            try {
                entries = walk.lister.children(id);
            } catch (IOException | RuntimeException e) {
                walk.failure.compareAndSet(null, e);
                return;
            }
            List<Dir> folders = new ArrayList<>();
            // One lock for the folder's rows: a modpack can hold a hundred thousand files, and
            // each row is a fraction of the work one folder's query already costs.
            List<SnapshotCodec.SnapshotRow> local = new ArrayList<>(entries.size());
            for (SnapshotCodec.Entry entry : entries) {
                if (aborted()) return;
                String name;
                try {
                    name = GameImport.checkedName(entry.name);
                } catch (IOException e) {
                    walk.failure.compareAndSet(null, e);
                    return;
                }
                if (walk.mod) {
                    // Hidden entries and the installer's own files are not game files.
                    if (name.startsWith(".")) continue;
                    if (depth == 0 && GameImport.isLeftOut(name, entry.directory)) continue;
                }
                // The native game checks this filename with exact casing.
                if (depth == 0 && GameImport.MASTER.equalsIgnoreCase(name)) name = GameImport.MASTER;
                if (walk.entries.incrementAndGet() > walk.maxEntries) {
                    fail(walk.tooMany);
                    return;
                }
                String child = path + "/" + name;
                local.add(new SnapshotCodec.SnapshotRow(
                        entry.directory, entry.size, entry.modifiedMs, child, entry.id));
                if (entry.directory) {
                    if (depth + 1 > MAX_DEPTH) {
                        fail("A folder is nested too deeply.");
                        return;
                    }
                    folders.add(walk.task(entry.id, child, depth + 1));
                } else {
                    walk.allowed.add(entry.id);
                }
            }
            if (!local.isEmpty()) {
                synchronized (walk.rows) {
                    walk.rows.addAll(local);
                }
            }
            if (!folders.isEmpty()) invokeAll(folders);
        }
    }
}
