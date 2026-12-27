package com.shiyu.sime.ime.engine;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Crash-recoverable replacement for small UTF-8 learning stores.
 * The previous file is retained as .bak until the new file is installed.
 */
public final class LearningFileIO {
    private LearningFileIO() {}

    private static final ThreadLocal<Boolean> DEFER_WRITES =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final AtomicLong WRITE_FAILURES = new AtomicLong();
    private static final AtomicLong REPORTED_WRITE_FAILURES = new AtomicLong();
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Sime-Learning-IO");
        thread.setDaemon(true);
        return thread;
    });

    /** Run in-memory learning updates immediately while queueing their disk writes. */
    public static void runWithDeferredWrites(Runnable task) {
        boolean previous = DEFER_WRITES.get();
        DEFER_WRITES.set(Boolean.TRUE);
        try {
            task.run();
        } finally {
            DEFER_WRITES.set(previous);
        }
    }

    public static synchronized void recover(File file) {
        if (file == null) return;
        File backup = new File(file.getPath() + ".bak");
        File temp = new File(file.getPath() + ".tmp");
        if (backup.exists()) {
            if (!file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                backup.renameTo(file);
            } else {
                //noinspection ResultOfMethodCallIgnored
                backup.delete();
            }
        }
        if (temp.exists()) {
            // A temp file is never considered committed without a successful rename.
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
    }

    public static boolean writeAtomically(File file, String content) {
        if (file == null || content == null) return false;
        if (Boolean.TRUE.equals(DEFER_WRITES.get())) {
            final File target = file;
            final String snapshot = content;
            try {
                WRITER.execute(() -> {
                    if (!writeAtomicallyNow(target, snapshot)) {
                        WRITE_FAILURES.incrementAndGet();
                    }
                });
                return true;
            } catch (RuntimeException rejected) {
                return false;
            }
        }
        flushPendingWrites();
        return writeAtomicallyNow(file, content);
    }

    /** Wait without a deadline until queued learning snapshots have been attempted. */
    public static void flushPendingWrites() {
        flushPendingWrites(0L);
    }

    /**
     * Wait for all writes queued before this barrier.
     *
     * @param timeoutMs maximum wait in milliseconds; zero or less means no deadline
     * @return true when the barrier completed and no queued write failed during this flush
     */
    public static boolean flushPendingWrites(long timeoutMs) {
        CountDownLatch barrier = new CountDownLatch(1);
        AtomicBoolean noNewFailures = new AtomicBoolean(false);
        try {
            WRITER.execute(() -> {
                long failuresAtBarrier = WRITE_FAILURES.get();
                long previouslyReported = REPORTED_WRITE_FAILURES.getAndSet(failuresAtBarrier);
                noNewFailures.set(failuresAtBarrier == previouslyReported);
                barrier.countDown();
            });
            boolean completed;
            if (timeoutMs > 0L) {
                completed = barrier.await(timeoutMs, TimeUnit.MILLISECONDS);
            } else {
                barrier.await();
                completed = true;
            }
            return completed && noNewFailures.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException rejected) {
            return false;
        }
    }

    private static synchronized boolean writeAtomicallyNow(File file, String content) {
        if (file == null || content == null) return false;
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        recover(file);
        File temp = new File(file.getPath() + ".tmp");
        File backup = new File(file.getPath() + ".bak");
        try (FileOutputStream out = new FileOutputStream(temp, false)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (IOException error) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return false;
        }

        boolean hadOriginal = file.exists();
        if (hadOriginal && !file.renameTo(backup)) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return false;
        }
        if (temp.renameTo(file)) {
            if (backup.exists()) {
                //noinspection ResultOfMethodCallIgnored
                backup.delete();
            }
            return true;
        }
        if (hadOriginal && backup.exists()) {
            //noinspection ResultOfMethodCallIgnored
            backup.renameTo(file);
        }
        return false;
    }
}
