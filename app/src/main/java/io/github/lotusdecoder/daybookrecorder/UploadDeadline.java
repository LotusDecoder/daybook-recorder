package io.github.lotusdecoder.daybookrecorder;

import java.net.SocketTimeoutException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One watchdog per request. HttpURLConnection's read timeout cannot interrupt a blocked write. */
final class UploadDeadline implements AutoCloseable {
    private static final long IDLE_SECONDS = 90;
    private static final long IDLE = TimeUnit.SECONDS.toNanos(IDLE_SECONDS);
    private static final long MAX_SECONDS = TimeUnit.HOURS.toSeconds(1);
    private static final long BYTES_PER_SECOND = 16 * 1024;

    private final ScheduledExecutorService timer;
    private final LongSupplier clock;
    private final Runnable disconnect;
    private final long start, limit;
    private long lastWrite;
    private ScheduledFuture<?> alarm;

    static UploadDeadline start(ScheduledExecutorService timer, LongSupplier clock, Runnable disconnect,
                                long bytes, boolean cleanup) {
        UploadDeadline deadline = new UploadDeadline(timer, clock, disconnect, bytes, cleanup);
        synchronized (deadline) {
            deadline.alarm = timer.schedule(deadline::check, IDLE, TimeUnit.NANOSECONDS);
        }
        return deadline;
    }

    private UploadDeadline(ScheduledExecutorService timer, LongSupplier clock, Runnable disconnect,
                           long bytes, boolean cleanup) {
        this.timer = timer;
        this.clock = clock;
        this.disconnect = disconnect;
        start = lastWrite = clock.getAsLong();
        // Keep cleanup verification inside DeviceCleanup's separate verification window.
        long transferSeconds = bytes <= 0 ? 0 : 1 + (bytes - 1) / BYTES_PER_SECOND;
        limit = cleanup ? IDLE : TimeUnit.SECONDS.toNanos(Math.min(MAX_SECONDS, IDLE_SECONDS + transferSeconds));
    }

    private long remaining(long now) {
        return Math.min(IDLE - (now - lastWrite), limit - (now - start));
    }

    private long activeTime() throws SocketTimeoutException {
        long now = clock.getAsLong();
        if (alarm == null || remaining(now) <= 0) throw new SocketTimeoutException("Upload deadline exceeded");
        return now;
    }

    synchronized void wrote() throws SocketTimeoutException {
        // A delayed alarm must not let a late write revive an expired request.
        lastWrite = activeTime();
    }

    synchronized void finish() throws SocketTimeoutException {
        activeTime();
        close();
    }

    private void check() {
        synchronized (this) {
            if (alarm == null) return;
            long delay = remaining(clock.getAsLong());
            if (delay > 0) {
                // Re-arm only when the previous alarm fires, never once per audio block.
                alarm = timer.schedule(this::check, delay, TimeUnit.NANOSECONDS);
                return;
            }
            alarm = null;
        }
        disconnect.run();
    }

    @Override public synchronized void close() {
        if (alarm != null) alarm.cancel(false);
        alarm = null;
    }
}
