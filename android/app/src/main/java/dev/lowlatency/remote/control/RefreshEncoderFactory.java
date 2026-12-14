package dev.lowlatency.remote.control;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import org.webrtc.EglBase;
import org.webrtc.EncodedImage;
import org.webrtc.HardwareVideoEncoderFactory;
import org.webrtc.VideoCodecInfo;
import org.webrtc.VideoCodecStatus;
import org.webrtc.VideoEncoder;
import org.webrtc.VideoFrame;

/** Keeps libwebrtc's normal codec selection and feedback while supporting an explicit screen refresh. */
final class RefreshEncoderFactory extends HardwareVideoEncoderFactory {
    private final AtomicLong refreshGeneration = new AtomicLong();
    final AtomicLong encodedFrames = new AtomicLong();
    final AtomicLong keyFrames = new AtomicLong();
    private final Runnable firstOutput;
    private static volatile org.webrtc.VideoCodecInfo[] preparedCodecs;

    RefreshEncoderFactory(EglBase.Context context,Runnable firstOutput) {
        super(context, true, false);
        this.firstOutput=firstOutput;
    }

    /** 只枚举当前硬编工厂公开的能力；本版本 SDK 的能力查询不需要 EGL 或实际编码器。 */
    static boolean prepareCapabilities(){
        VideoCodecInfo[] codecs=new HardwareVideoEncoderFactory(null,true,false).getSupportedCodecs();
        preparedCodecs=codecs.clone();
        for(VideoCodecInfo info:codecs)if("H264".equalsIgnoreCase(info.name))return true;
        return false;
    }

    /** 会话继续使用原有硬编工厂及真实的 EGL 上下文，仅复用同参数的进程级能力清单。 */
    @Override public VideoCodecInfo[] getSupportedCodecs(){
        VideoCodecInfo[] cached=preparedCodecs;
        return cached==null?super.getSupportedCodecs():cached.clone();
    }

    void requestKeyFrame() { refreshGeneration.incrementAndGet(); }

    @Override public VideoEncoder createEncoder(VideoCodecInfo info) {
        VideoEncoder hardware = super.createEncoder(info);
        return hardware == null ? null : new Encoder(hardware);
    }

    private final class Encoder implements VideoEncoder {
        private final VideoEncoder hardware;
        private long requestedGeneration = -1;

        Encoder(VideoEncoder hardware) { this.hardware = hardware; }

        @Override public VideoCodecStatus initEncode(Settings settings, Callback callback) {
            requestedGeneration = -1;
            return hardware.initEncode(settings, (image, info) -> {
                if(encodedFrames.incrementAndGet()==1)firstOutput.run();
                if (image.frameType == EncodedImage.FrameType.VideoFrameKey) keyFrames.incrementAndGet();
                callback.onEncodedFrame(image, info);
            });
        }

        @Override public VideoCodecStatus encode(VideoFrame frame, EncodeInfo info) {
            long generation = refreshGeneration.get();
            if (requestedGeneration != generation) {
                EncodedImage.FrameType[] types = new EncodedImage.FrameType[Math.max(1, info.frameTypes.length)];
                Arrays.fill(types, EncodedImage.FrameType.VideoFrameKey);
                info = new EncodeInfo(types);
                requestedGeneration = generation;
            }
            return hardware.encode(frame, info);
        }

        @Override public boolean isHardwareEncoder() { return hardware.isHardwareEncoder(); }
        @Override public VideoCodecStatus release() { return hardware.release(); }
        @Override public VideoCodecStatus setRates(RateControlParameters rates) { return hardware.setRates(rates); }
        @Override public VideoCodecStatus setRateAllocation(BitrateAllocation allocation, int fps) {
            return hardware.setRateAllocation(allocation, fps);
        }
        @Override public ScalingSettings getScalingSettings() { return hardware.getScalingSettings(); }
        @Override public ResolutionBitrateLimits[] getResolutionBitrateLimits() { return hardware.getResolutionBitrateLimits(); }
        @Override public EncoderInfo getEncoderInfo() { return hardware.getEncoderInfo(); }
        @Override public String getImplementationName() { return hardware.getImplementationName(); }
    }
}
