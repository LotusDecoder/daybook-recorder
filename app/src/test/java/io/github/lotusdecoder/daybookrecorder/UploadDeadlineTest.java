package io.github.lotusdecoder.daybookrecorder;

import java.net.SocketTimeoutException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.*;

public class UploadDeadlineTest {
    private static final long MIB = 1024 * 1024;
    private long now;
    private int disconnects;
    private final ManualTimer timer = new ManualTimer();

    // Keep real Future cancellation, but run the captured callbacks on a virtual timeline.
    private final class ManualTimer extends ScheduledThreadPoolExecutor {
        Runnable next;
        ScheduledFuture<?> future;
        long at;
        int scheduled;

        ManualTimer() { super(1); }

        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            scheduled++;
            next = command;
            at = now + unit.toNanos(delay);
            future = super.schedule(command, 1, TimeUnit.DAYS);
            return future;
        }

        void fireAt(long seconds) {
            assertEquals(TimeUnit.SECONDS.toNanos(seconds), at);
            now = at;
            next.run();
        }
    }

    private UploadDeadline start(long bytes, boolean cleanup) {
        return UploadDeadline.start(timer, () -> now, () -> disconnects++, bytes, cleanup);
    }

    @After public void shutdown() { timer.shutdownNow(); }

    @Test public void slowUploadKeepsProgressingPastNinetySeconds() throws Exception {
        // 16 MiB at 64 KiB/s takes 256 seconds, with four successful writes per second.
        try (UploadDeadline deadline = start(16 * MIB, false)) {
            for (int block = 1; block <= 1024; block++) {
                long writeAt = TimeUnit.MILLISECONDS.toNanos(250L * block);
                if (timer.at <= writeAt) {
                    now = timer.at;
                    timer.next.run();
                }
                now = writeAt;
                deadline.wrote();
            }
            assertEquals(0, disconnects);
            assertEquals(3, timer.scheduled);
            deadline.finish();
        }
        assertTrue(timer.future.isCancelled());
    }

    @Test public void stalledFirstWriteDisconnectsOnlyOnce() {
        try (UploadDeadline ignored = start(16 * MIB, false)) {
            timer.fireAt(90);
            timer.next.run();
            assertEquals(1, disconnects);
        }
    }

    @Test public void stallIsMeasuredFromLastSuccessfulWrite() throws Exception {
        try (UploadDeadline deadline = start(16 * MIB, false)) {
            now = TimeUnit.SECONDS.toNanos(70);
            deadline.wrote();
            timer.fireAt(90);
            assertEquals(0, disconnects);
            timer.fireAt(160);
            assertEquals(1, disconnects);
        }
    }

    @Test public void sizeBudgetRoundsUpEvenIfThereIsProgress() throws Exception {
        try (UploadDeadline deadline = start(16385, false)) {
            now = TimeUnit.SECONDS.toNanos(89);
            deadline.wrote();
            timer.fireAt(90);
            assertEquals(0, disconnects);
            timer.fireAt(92);
            assertEquals(1, disconnects);
        }
    }

    @Test public void totalBudgetIsCappedEvenForVeryLargeFiles() throws Exception {
        try (UploadDeadline deadline = start(Long.MAX_VALUE, false)) {
            for (int s = 60; s < 3600; s += 60) {
                now = TimeUnit.SECONDS.toNanos(s);
                deadline.wrote();
                timer.fireAt(s + 30);
                assertEquals(0, disconnects);
            }
            timer.fireAt(3600);
            assertEquals(1, disconnects);
        }
    }

    @Test public void cleanupRetainsFixedDeadline() throws Exception {
        try (UploadDeadline deadline = start(16 * MIB, true)) {
            now = TimeUnit.SECONDS.toNanos(89);
            deadline.wrote();
            timer.fireAt(90);
            assertEquals(1, disconnects);
        }
    }

    @Test public void lateWriteCannotResetIdleLimitWhenSchedulerIsDelayed() {
        try (UploadDeadline deadline = start(16 * MIB, false)) {
            now = TimeUnit.SECONDS.toNanos(91);
            assertThrows(SocketTimeoutException.class, deadline::wrote);
        }
        assertTrue(timer.future.isCancelled());
    }

    @Test public void exactBlockSizeAndLateReplyRespectTotalLimit() throws Exception {
        try (UploadDeadline deadline = start(16384, false)) {
            now = TimeUnit.SECONDS.toNanos(89);
            deadline.wrote();
            now = TimeUnit.SECONDS.toNanos(91);
            assertThrows(SocketTimeoutException.class, deadline::finish);
        }
    }

    @Test public void lateCallbackAfterCloseDoesNotDisconnectOrRearm() {
        UploadDeadline deadline = start(16 * MIB, false);
        deadline.close();
        assertTrue(timer.future.isCancelled());
        timer.fireAt(90);
        assertEquals(0, disconnects);
        assertEquals(1, timer.scheduled);
    }
}
