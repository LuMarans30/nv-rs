package org.nvrs.android;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Semaphore;

/**
 * Serializes launcher writes with the game process.
 *
 * <p>The lock is <b>not reentrant</b>: a second {@link #open} on the same thread fails at once with
 * "The profile is busy", it does not wait. Code that runs under a session must therefore call the
 * `*Locked` form of anything that might otherwise open one (for example
 * {@link GameImport#cleanupLegacyStorageLocked}).
 */
final class ProfileSession implements Closeable {
    // On POSIX, closing a second descriptor for the lock file can release the first lock.
    private static final Semaphore LOCAL = new Semaphore(1);
    private final FileChannel channel;
    private boolean closed;

    private ProfileSession(FileChannel channel) {
        this.channel = channel;
    }

    static ProfileSession open(File files, boolean gameStarting) throws IOException {
        if (!LOCAL.tryAcquire()) throw new IOException("The profile is busy. Try again shortly.");
        boolean acquired = false;
        try {
            FileChannel channel = FileChannel.open(new File(files, "profile-session.lock").toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                // Only game startup waits; launcher writes never wait for the game to exit.
                if ((gameStarting ? channel.lock() : channel.tryLock()) == null) {
                    throw new IOException("Quit the game before changing its files. "
                            + "If it is already closed, force-stop nv-rs and reopen it.");
                }
                acquired = true;
                return new ProfileSession(channel);
            } finally {
                if (!acquired) channel.close();
            }
        } finally {
            if (!acquired) LOCAL.release();
        }
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try { channel.close(); } finally { LOCAL.release(); }
    }
}
