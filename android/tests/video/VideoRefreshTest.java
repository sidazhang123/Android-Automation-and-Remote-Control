package dev.lowlatency.remote.control;

import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.webrtc.CapturerObserver;
import org.webrtc.EncodedImage;
import org.webrtc.EncodedImage.FrameType;
import org.webrtc.VideoCodecStatus;
import org.webrtc.VideoEncoder;
import org.webrtc.VideoFrame;

final class VideoRefreshTest {
    private static final FrameType KEY = FrameType.VideoFrameKey;
    private static final FrameType DELTA = FrameType.VideoFrameDelta;

    public static void main(String[] args) throws Exception {
        checkStaticScreenTimestamps();
        checkInputFrameWatch();
        checkKeyRequestsAndOutput();
        System.out.println("PASS: real capture timestamps, one trailing sample per burst, bounded input recovery, encoder startup and refresh, native key requests, encoder output counters");
    }

    private static void checkStaticScreenTimestamps() {
        // The capture wrapper borrows a buffer. It must not copy, retain or release it.
        VideoFrame.Buffer buffer = (VideoFrame.Buffer) Proxy.newProxyInstance(
                VideoFrame.Buffer.class.getClassLoader(), new Class<?>[]{VideoFrame.Buffer.class},
                (proxy, method, args) -> { throw new AssertionError("Unexpected buffer call: " + method); });
        List<Long> deliveries = new ArrayList<>();
        TailTimer timer = new TailTimer();
        ScreenFrameClock clock = new ScreenFrameClock(new CapturerObserver() {
            public void onCapturerStarted(boolean success) {}
            public void onCapturerStopped() {}
            public void onFrameCaptured(VideoFrame frame) {
                check(frame.getBuffer() == buffer && frame.getRotation() == 90, "Buffer or rotation changed");
                deliveries.add(frame.getTimestampNs());
            }
        }, new AtomicLong(), () -> timer.now, () -> timer.quietMs, timer::schedule, () -> timer.emitted++);

        clock.onFrameCaptured(new VideoFrame(buffer, 90, 0));
        check(deliveries.isEmpty() && clock.sourceChanges.get()==0, "Empty BufferQueue advanced the source");
        for (long sourceTime : new long[]{111, 111, 111, 222, 222}) {
            clock.onFrameCaptured(new VideoFrame(buffer, 90, sourceTime));
        }
        check(clock.sourceChanges.get() == 2, "Refreshing an unchanged source advanced its change counter");
        check(deliveries.size() == 5, "A repeated capture was dropped");
        for (int i = 1; i < deliveries.size(); i++) {
            check(deliveries.get(i) > deliveries.get(i - 1), "Delivery timestamps did not advance");
        }

        // Continue changing the real texture every 5 ms. The timer should remain
        // single even though the WebRTC frame adapter may skip the last source frame.
        for (int i = 1; i <= 60; i++) {
            timer.advanceTo(i * 5);
            clock.onFrameCaptured(new VideoFrame(buffer, 90, 222 + i));
        }
        timer.advanceTo(619);
        check(timer.emitted == 0, "Trailing sample fired before the texture settled");
        timer.advanceTo(620);
        check(timer.emitted == 1 && timer.pending == null, "Expected exactly one final sample");

        // Simulate forceFrame returning the current texture timestamp at a later delivery time.
        clock.onFrameCaptured(new VideoFrame(buffer, 90, 282));
        timer.advanceTo(10_000);
        check(timer.emitted == 1 && timer.pending == null, "Stationary screen rearmed the trailing sample");

        // A later burst can produce its own sample. If the session ends before
        // the timer runs, neither the pending timer nor later frames can send.
        clock.onFrameCaptured(new VideoFrame(buffer, 90, 283));
        timer.advanceTo(10_320);
        check(timer.emitted == 2, "A second burst did not produce a trailing sample");
        clock.onFrameCaptured(new VideoFrame(buffer, 90, 284));
        timer.quietMs = 0;
        timer.advanceTo(11_000);
        clock.onFrameCaptured(new VideoFrame(buffer, 90, 285));
        check(timer.emitted == 2 && timer.pending == null, "Disconnected session produced a trailing sample");
    }

    private static void checkInputFrameWatch() {
        InputFrameWatch watch=new InputFrameWatch();
        check(!watch.waitingForSource(14) && !watch.afterRefresh(2000,14),"Idle session armed recovery");
        watch.input(2000,14);
        check(watch.waitingForSource(14) && watch.remaining(2000,-15000)==900,"Stalled input not detected");
        check(!watch.waitingForSource(15),"Healthy source requested rebuild");
        check(watch.afterRefresh(3400,15) && watch.waitingForSource(15),"Stale texture following refresh missed");
        check(!watch.afterRefresh(3500,15) && watch.remaining(3500,2000)==2500,"Recovery bypassed cooldown or rearmed");
        watch.clear();
        check(!watch.waitingForSource(15) && !watch.afterRefresh(3600,15),"Successful rebuild rearmed recovery");
        watch.input(5000,18);
        check(!watch.afterRefresh(16000,18),"Idle refresh associated with old input");
    }

    private static final class TailTimer {
        int quietMs = 320;
        long now, due;
        int emitted;
        Runnable pending;

        void schedule(Runnable task, long delay) {
            check(pending == null && delay > 0, "More than one timer armed or delay was zero");
            pending = task;
            due = now + delay;
        }

        void advanceTo(long time) {
            while (pending != null && due <= time) {
                now = due;
                Runnable next = pending;
                pending = null;
                next.run();
            }
            now = time;
        }
    }

    private static void checkKeyRequestsAndOutput() throws Exception {
        AtomicLong firstOutputs=new AtomicLong();
        RefreshEncoderFactory factory = new RefreshEncoderFactory(null,firstOutputs::incrementAndGet);
        RecordingEncoder hardware = new RecordingEncoder();
        // Supply a controllable codec to the production wrapper without probing Android hardware.
        Constructor<?> constructor = Class.forName(RefreshEncoderFactory.class.getName() + "$Encoder")
                .getDeclaredConstructor(RefreshEncoderFactory.class, VideoEncoder.class);
        constructor.setAccessible(true);
        VideoEncoder encoder = (VideoEncoder) constructor.newInstance(factory, hardware);
        List<FrameType> output = new ArrayList<>();
        VideoEncoder.Callback sink = (image, info) -> output.add(image.frameType);
        VideoEncoder.EncodeInfo delta = new VideoEncoder.EncodeInfo(new FrameType[]{DELTA});
        VideoEncoder.EncodeInfo nativeKey = new VideoEncoder.EncodeInfo(new FrameType[]{KEY});

        encoder.initEncode(null, sink);
        encoder.encode(null, delta);
        encoder.encode(null, delta);
        factory.requestKeyFrame();
        factory.requestKeyFrame();
        encoder.encode(null, delta);
        encoder.encode(null, delta);
        encoder.encode(null, nativeKey);
        check(hardware.requests.equals(List.of(KEY, DELTA, KEY, DELTA, KEY)),
                "Wrong frame requests at startup, after explicit refresh, or after native key request");
        check(delta.frameTypes[0] == DELTA, "The caller's requested frame types were modified");
        check(factory.encodedFrames.get() == 0 && factory.keyFrames.get() == 0 && output.isEmpty(),
                "Encoder requests were counted before hardware produced output");
        check(firstOutputs.get()==0,"An encode request was reported as encoded output");

        hardware.emit(DELTA);
        check(factory.encodedFrames.get() == 1 && factory.keyFrames.get() == 0, "Delta counted as keyframe");
        hardware.emit(KEY);
        check(factory.encodedFrames.get() == 2 && factory.keyFrames.get() == 1, "Incorrect output counters");
        check(firstOutputs.get()==1,"First encoded output must be reported once per session");
        check(output.equals(List.of(DELTA, KEY)), "Encoded frames did not reach the WebRTC callback");

        encoder.release();
        encoder.initEncode(null, sink);
        encoder.encode(null, delta);
        check(hardware.requests.get(5) == KEY, "Encoder reinitialization did not request a fresh keyframe");
    }

    private static final class RecordingEncoder implements VideoEncoder {
        final List<FrameType> requests = new ArrayList<>();
        Callback callback;

        public VideoCodecStatus initEncode(Settings settings, Callback callback) {
            this.callback = callback;
            return VideoCodecStatus.OK;
        }

        public VideoCodecStatus encode(VideoFrame frame, EncodeInfo info) {
            requests.add(info.frameTypes[0]);
            return VideoCodecStatus.OK;
        }

        void emit(FrameType type) {
            EncodedImage image = EncodedImage.builder().setBuffer(ByteBuffer.allocate(1), () -> {})
                    .setFrameType(type).createEncodedImage();
            try {
                callback.onEncodedFrame(image, null);
            } finally {
                image.release();
            }
        }

        public VideoCodecStatus release() { return VideoCodecStatus.OK; }
        public VideoCodecStatus setRateAllocation(BitrateAllocation allocation, int fps) { throw new AssertionError(); }
        public ScalingSettings getScalingSettings() { throw new AssertionError(); }
        public String getImplementationName() { return "recording"; }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
