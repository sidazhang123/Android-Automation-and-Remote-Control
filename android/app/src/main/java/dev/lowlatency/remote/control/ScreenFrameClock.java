package dev.lowlatency.remote.control;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.webrtc.CapturerObserver;
import org.webrtc.VideoFrame;

/** 纹理源可重送同一帧。区分真实源变化与编码提交，尾帧计时可在独立线程执行。 */
final class ScreenFrameClock implements CapturerObserver {
    private final CapturerObserver sink;
    private final LongSupplier nowMs;
    private final IntSupplier quietMs;
    private final BiConsumer<Runnable, Long> schedule;
    private final Runnable deliverTail;
    private final Runnable checkTail = this::onTailTimer;
    final AtomicLong sourceChanges;
    private long lastSurfaceTime = Long.MIN_VALUE;
    private long lastDeliveryTime = Long.MIN_VALUE;
    // 采集线程和尾帧定时器通过同一个监视器更新状态。
    private long lastChangeMs;
    private boolean tailPending;

    ScreenFrameClock(CapturerObserver sink, AtomicLong sourceChanges, LongSupplier nowMs, IntSupplier quietMs,
                     BiConsumer<Runnable, Long> schedule, Runnable deliverTail) {
        this.sink = sink;
        this.sourceChanges = sourceChanges;
        this.nowMs = nowMs;
        this.quietMs = quietMs;
        this.schedule = schedule;
        this.deliverTail = deliverTail;
    }

    private void onSourceChange() {
        int delay = quietMs.getAsInt();
        if (delay == 0) return;
        lastChangeMs = nowMs.getAsLong();
        if (!tailPending) {
            tailPending = true;
            schedule.accept(checkTail, (long) delay);
        }
    }

    private synchronized void onTailTimer() {
        int delay = quietMs.getAsInt();
        long remaining = lastChangeMs + delay - nowMs.getAsLong();
        if (delay > 0 && remaining > 0) {
            schedule.accept(checkTail, remaining);
            return;
        }
        tailPending = false;
        if (delay > 0) deliverTail.run();
    }
    @Override public void onCapturerStarted(boolean success) { sink.onCapturerStarted(success); }
    @Override public void onCapturerStopped() { sink.onCapturerStopped(); }
    @Override public synchronized void onFrameCaptured(VideoFrame frame) {
        // forceFrame() on a new BufferQueue can run before SurfaceFlinger has supplied any image.
        if (frame.getTimestampNs() <= 0) return;
        if (frame.getTimestampNs() != lastSurfaceTime) {
            lastSurfaceTime = frame.getTimestampNs();
            sourceChanges.incrementAndGet();
            onSourceChange();
        }
        lastDeliveryTime = Math.max(System.nanoTime(), lastDeliveryTime + 1);
        // Borrow the buffer for the same synchronous call as the original frame. The
        // capturer releases its reference on return, and retained encoder references remain valid.
        sink.onFrameCaptured(new VideoFrame(frame.getBuffer(), frame.getRotation(), lastDeliveryTime));
    }
}
