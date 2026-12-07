package org.nvrs.android;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Serializes launcher operations, independently of any Activity. ProfileSession still guards :game. */
final class LauncherWork {
    enum Kind { PLAY, RECOVERY, PLAYER_CHECK, PLAYER_CHOOSE, GAME_CHOOSE, DISPLAY_SAVE, MOD_CHANGE, MOD_FOLDER, DRIVER }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final AtomicReference<Operation<?>> ACTIVE = new AtomicReference<>();
    private static final AtomicLong STARTED = new AtomicLong();
    // Listener registration and completion, including the launch decision, run on the main thread.
    private static final List<Runnable> LISTENERS = new ArrayList<>();

    interface Task<T> { T run(Operation<T> op) throws Exception; }

    static final class Operation<T> {
        final Kind kind;
        final CompletableFuture<T> future = new CompletableFuture<>();
        private long sequence;
        volatile String status;
        volatile GameImport.Progress progress;
        // Play's optional, main-thread-only launch decision. Detach when the requesting page pauses.
        Consumer<T> onReady;

        private Operation(Kind kind, String status) {
            this.kind = kind;
            this.status = status;
        }

        // A recreated Home must not launch a prepared game after a newer operation altered it.
        boolean isLatest() { return sequence == STARTED.get(); }

        void phase(String status, GameImport.Progress progress) {
            this.status = status;
            this.progress = progress;
            notifyListeners();
        }

        private void run(Task<T> task) {
            T value = null;
            Throwable failure = null;
            try {
                value = task.run(this);
            } catch (Throwable t) {
                failure = t;
            } finally {
                T answer = value;
                Throwable error = failure;
                MAIN.post(() -> finish(answer, error));
            }
        }

        private void finish(T value, Throwable error) {
            try {
                if (error == null && onReady != null) onReady.accept(value);
            } catch (Throwable t) {
                error = t;
            } finally {
                onReady = null;
                ACTIVE.compareAndSet(this, null);
                if (error == null) future.complete(value);
                else future.completeExceptionally(error);
                notifyListeners();
            }
        }
    }

    /** Keep a result for a screen that may be paused or recreated before completion (main thread). */
    static final class Results<T> {
        private Operation<T> last;

        Operation<T> keep(Operation<T> op) {
            if (op != null) last = op;
            return op;
        }

        Operation<T> take() {
            if (last == null || !last.future.isDone()) return null;
            Operation<T> result = last;
            last = null;
            return result;
        }
    }

    /** Return null without invoking the task if another user operation is running. */
    static <T> Operation<T> start(Kind kind, String status, Task<T> task) {
        Operation<T> op = new Operation<>(kind, status);
        if (!ACTIVE.compareAndSet(null, op)) return null;
        op.sequence = STARTED.incrementAndGet();
        try {
            IO.execute(() -> op.run(task));
        } catch (Throwable t) {
            MAIN.post(() -> op.finish(null, t));
        }
        notifyListeners();
        return op;
    }

    static Operation<?> active() { return ACTIVE.get(); }
    // Queue metadata reads with writes so cached views cannot observe a partial launcher mutation.
    static Executor reader() { return IO; }

    static void addListener(Runnable listener) { LISTENERS.add(listener); }
    static void removeListener(Runnable listener) { LISTENERS.remove(listener); }

    private static void notifyListeners() {
        MAIN.post(() -> {
            for (Runnable listener : new ArrayList<>(LISTENERS)) listener.run();
        });
    }

    static Throwable cause(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        return error;
    }

    static String message(Throwable error) {
        Throwable cause = cause(error);
        String text = cause.getLocalizedMessage();
        return text == null || text.isEmpty() ? cause.toString() : text;
    }
}
