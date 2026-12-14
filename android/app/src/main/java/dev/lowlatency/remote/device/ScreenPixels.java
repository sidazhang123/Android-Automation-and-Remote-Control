package dev.lowlatency.remote.device;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.opengl.GLES20;
import java.nio.ByteBuffer;
import org.webrtc.GlRectDrawer;
import org.webrtc.GlTextureFrameBuffer;
import org.webrtc.GlUtil;
import org.webrtc.VideoFrame;
import org.webrtc.VideoFrameDrawer;

/** 仅在请求截图时从共享纹理读出原色像素。所有调用都在该纹理的 GL 线程上执行。 */
final class ScreenPixels {
    private final GlTextureFrameBuffer target = new GlTextureFrameBuffer(GLES20.GL_RGBA);
    private final GlRectDrawer drawer = new GlRectDrawer();
    private final VideoFrameDrawer frames = new VideoFrameDrawer();
    private final Matrix flip = new Matrix();
    private ByteBuffer rgba;

    /** GL 读回从下向上，绕图心翻转后与触控使用的左上角原点一致。 */
    ScreenPixels() { flip.setScale(1,-1,.5f,.5f); }

    /** 借用当前有效帧，返回调用者独占的 Bitmap。复用中间缓冲，不保留纹理引用。 */
    Bitmap read(VideoFrame frame) {
        int width=frame.getRotatedWidth(), height=frame.getRotatedHeight();
        int bytes=Math.multiplyExact(Math.multiplyExact(width,height),4);
        if (rgba==null || rgba.capacity()!=bytes) rgba=ByteBuffer.allocateDirect(bytes);
        rgba.clear();
        try {
            target.setSize(width,height);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,target.getFrameBufferId());
            frames.drawFrame(frame,drawer,flip,0,0,width,height);
            GLES20.glReadPixels(0,0,width,height,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,rgba);
            GlUtil.checkNoGLES2Error("读取屏幕像素");
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,0);
        }
        Bitmap result=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
        result.copyPixelsFromBuffer(rgba);
        return result;
    }

    /** 更换或关闭采集表面前释放其专属 GL 资源。 */
    void release() {
        frames.release();
        drawer.release();
        target.release();
        rgba=null;
    }
}
