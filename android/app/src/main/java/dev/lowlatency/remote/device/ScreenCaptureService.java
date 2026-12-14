package dev.lowlatency.remote.device;

import dev.lowlatency.remote.IPrivilegedOps;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.Surface;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.webrtc.EglBase;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.ThreadUtils;
import org.webrtc.VideoFrame;

/**
 * 进程内唯一的 Root 屏幕镜像，远控和流程各持一个订阅。只有图检需要原始尺寸，
 * 远控独用时沿用原画质节能。纹理回调不进入 LOCK，避免与停止监听互等。
 */
public final class ScreenCaptureService {
    /** 视频接收者只同步借用帧，镜像更换时以新的 source 标识首帧。 */
    public interface Video { void frame(VideoFrame frame, long source); }

    private static final Object LOCK = new Object();
    private static boolean initialized;
    private static EglBase group;
    private static int users;
    private static long sequence;
    private static volatile Source source;
    private static volatile ScreenCaptureService video;
    private static ScreenCaptureService automation;
    private final Context app;
    private final boolean remote;
    private final BooleanSupplier allowed;
    private final RootBridge.Lease binding;
    private final Object delivery = new Object();
    private volatile boolean closed;
    private Video consumer;
    private int longEdge;

    /** 仅加载 WebRTC 原生库，允许远控预热或自动化首先进入。 */
    public static synchronized void initialize(Context context) {
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(
                context.getApplicationContext()).createInitializationOptions());
            initialized=true;
        }
    }

    /** 在使用者工作线程持有 EGL 共享组和 Root 使用权，未打开镜像时也必须成对释放。 */
    public ScreenCaptureService(Context context,boolean remote,BooleanSupplier allowed) {
        this.app=context.getApplicationContext();
        this.remote=remote;
        this.allowed=allowed;
        initialize(app);
        synchronized (LOCK) {
            if (group==null) group=EglBase.create();
            users++;
            binding=RootBridge.retain(remote);
        }
    }

    /** 供远控创建可读取共享纹理、寿命独立的编码上下文。 */
    public EglBase.Context eglContext() {
        synchronized (LOCK) { check(); return group.getEglBaseContext(); }
    }

    /** 仅在工作线程等待绑定。镜像失败返回 false，调用方可以改用已授予的系统录屏。 */
    public boolean open(Video sink, int edge) throws Exception {
        if (remote!=(sink!=null)) throw new IllegalArgumentException("采集角色与接收端不一致");
        IPrivilegedOps ops=RootBridge.get(app,45_000,()->!closed && allowed.getAsBoolean());
        synchronized (LOCK) {
            check();
            if ((remote?video:automation)!=null) throw new IllegalStateException("该采集角色已订阅");
            longEdge=edge;
            if (!configure(ops,RootDisplay.read(app),!remote || automation!=null,edge,false)) return false;
            if (remote) {
                synchronized (delivery) { consumer=sink; }
                video=this;
            } else automation=this;
            source.texture.forceFrame();
            return true;
        }
    }

    /** 撤销订阅、停止远控或取消流程后拒绝新操作。 */
    private void check() {
        if (closed || !allowed.getAsBoolean()) throw new CancellationException("屏幕操作已取消");
    }

    /** 在锁内按消费者需求选尺寸。刷新仅在全机无活动触点时替换，失败继续沿用旧表面。 */
    private static boolean configure(IPrivilegedOps ops,RootDisplay display,boolean nativeSize,int edge,boolean recovery)
            throws RemoteException {
        if (ops==null) return false;
        int[] size=display.bounds(nativeSize?4096:edge,!nativeSize);
        Source old=source;
        if (!recovery && old!=null && old.ops==ops && old.matches(display,size)) return true;
        Source next=new Source(display,size,ops,++sequence);
        try {
            boolean ready=recovery?ops.refreshMirrorIfIdle(next.surface,size[0],size[1])
                :ops.mirror(next.surface,size[0],size[1]);
            if (!ready) return false;
            source=next;
            if (old!=null) old.dispose();
            next.texture.forceFrame();
            return true;
        } finally {
            if (source!=next) next.dispose();
        }
    }

    /** 远控切换画质或设备旋转。存在图检时，画质只改变编码输出。 */
    public boolean resize(int edge,boolean recovery) throws RemoteException {
        synchronized (LOCK) {
            if (closed || video!=this) return false;
            longEdge=edge;
            return configure(RootBridge.connected(),RootDisplay.read(app),automation!=null,edge,recovery);
        }
    }

    /** 静态画面重送也保留纹理原始时间戳，由 ScreenFrameClock 区分真实变化。 */
    public void forceFrame() {
        synchronized (LOCK) {
            if (!closed && video==this && source!=null) source.texture.forceFrame();
        }
    }

    /** 关闭时先停止分发，再等待仍在同步借用帧的接收者返回。 */
    private void deliver(VideoFrame frame,Source origin) {
        synchronized (delivery) {
            if (!closed && consumer!=null && source==origin) consumer.frame(frame,origin.id);
        }
    }

    /** 按需读取当前画面。旋转或恢复换表面时重新申请，等待全程可取消且受同一个截止时刻约束。 */
    Bitmap capture(long timeoutMs) throws Exception {
        long until=SystemClock.elapsedRealtime()+Math.max(1,timeoutMs);
        while (SystemClock.elapsedRealtime()<until) {
            CompletableFuture<Bitmap> result=new CompletableFuture<>();
            final Source requested;
            synchronized (LOCK) {
                check();
                if (automation!=this) throw new IllegalStateException("自动化未订阅屏幕");
                if (!configure(RootBridge.connected(),RootDisplay.read(app),true,0,false))
                    throw new IllegalStateException("无法更新屏幕镜像");
                requested=source;
                if (!requested.pending.compareAndSet(null,result)) throw new IllegalStateException("已有取图请求");
                requested.texture.forceFrame();
            }
            Bitmap bitmap=null;
            boolean transferred=false;
            try {
                while (source==requested) {
                    check();
                    long left=until-SystemClock.elapsedRealtime();
                    if (left<=0) throw new TimeoutException("等待有效屏幕图像超时");
                    try { bitmap=result.get(Math.min(left,100),TimeUnit.MILLISECONDS); }
                    catch (TimeoutException waiting) { continue; }
                    catch (ExecutionException failure) {
                        throw new IllegalStateException("读取屏幕图像失败",failure.getCause());
                    }
                    check();
                    if (source!=requested || !requested.display.same(RootDisplay.read(app))) break;
                    transferred=true;
                    return bitmap;
                }
            } finally {
                requested.pending.compareAndSet(result,null);
                if (!transferred) {
                    if (bitmap!=null) bitmap.recycle();
                    else if (!result.cancel(false)) result.thenAccept(Bitmap::recycle);
                }
            }
        }
        throw new TimeoutException("等待屏幕方向稳定超时");
    }

    /** 幂等移除自己的订阅，只有最后一个订阅者负责停镜像。快速重连可单独保留 Root 绑定。 */
    public void close(boolean keepBinding) {
        synchronized (LOCK) {
            if (closed) return;
            closed=true;
            try {
                if (video==this) {
                    video=null;
                    synchronized (delivery) { consumer=null; }
                }
                if (automation==this) {
                    automation=null;
                    if (video!=null) {
                        // 缩回仅远控所需的尺寸。缩小失败不打断正在进行的会话。
                        try { video.resize(video.longEdge,false); } catch (Exception ignored) {}
                    }
                }
                if (video==null && automation==null && source!=null) {
                    Source old=source;
                    source=null;
                    try { old.ops.stopMirror(); } catch (RemoteException ignored) {}
                    finally { old.dispose(); }
                }
            } finally {
                binding.release(keepBinding);
                if (--users==0) {
                    EglBase previous=group;
                    group=null;
                    previous.release();
                }
            }
        }
    }

    /** 每次重建独有的缓冲队列。读回与编码共同借用真实帧，平时不分配 CPU 像素缓冲。 */
    private static final class Source {
        final RootDisplay display;
        final int width,height;
        final long id;
        final IPrivilegedOps ops;
        final SurfaceTextureHelper texture;
        final Surface surface;
        final AtomicReference<CompletableFuture<Bitmap>> pending=new AtomicReference<>();
        private ScreenPixels pixels;

        /** 创建监听先于镜像绑定，避免错过首个静态画面。 */
        Source(RootDisplay display,int[] size,IPrivilegedOps ops,long id) {
            this.display=display; this.width=size[0]; this.height=size[1]; this.id=id; this.ops=ops;
            texture=SurfaceTextureHelper.create("RemoteCapture",group.getEglBaseContext());
            if (texture==null) throw new IllegalStateException("设备无法创建纹理采集");
            texture.setTextureSize(width,height);
            surface=new Surface(texture.getSurfaceTexture());
            texture.startListening(this::frame);
        }

        /** 旋转、分辨率或采集目标变化时才切换镜像。 */
        boolean matches(RootDisplay current,int[] size) {
            return display.same(current) && width==size[0] && height==size[1];
        }

        /** 由 GL 线程调用。失效或未收到首帧的纹理不能满足截图请求。 */
        void frame(VideoFrame frame) {
            if (source!=this || frame.getTimestampNs()<=0) return;
            ScreenCaptureService target=video;
            if (target!=null) target.deliver(frame,this);
            CompletableFuture<Bitmap> request=pending.get();
            if (request==null || request.isDone()) return;
            try {
                if (pixels==null) pixels=new ScreenPixels();
                Bitmap bitmap=pixels.read(frame);
                if (!request.complete(bitmap)) bitmap.recycle();
            } catch (RuntimeException failure) { request.completeExceptionally(failure); }
        }

        /** 同步排空旧纹理回调，先在其所属线程释放 GL 对象，再销毁表面。 */
        void dispose() {
            texture.stopListening();
            if (pixels!=null) ThreadUtils.invokeAtFrontUninterruptibly(texture.getHandler(),pixels::release);
            surface.release();
            texture.dispose();
        }
    }
}
