package dev.lowlatency.remote.device;

import dev.lowlatency.remote.common.Json;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 单次流程的屏幕能力。模块在自身工作线程顺序调用，坐标为当前方向下的 [0,1]，
 * 左上角为原点。远控会话可以并行操作，任意步骤之后均可用图像确认当前页面。
 */
public final class ScreenController implements AutoCloseable {
    // 同一帧的纯图检可并行。取新帧、手势和设备命令共享可变状态，由流程工作线程独占。
    private final Thread owner=Thread.currentThread();
    private final Context app;
    private final BooleanSupplier allowed;
    private final DeviceControl device;
    private final ImageInspector vision;
    private ScreenCaptureService capture;
    private volatile boolean closed;
    private int generation;
    private long seq;
    private long lastInputAt;

    /** 与系统电源记录使用相同的时钟，供退出时识别流程操作之后的本机输入。 */
    public long lastInputAt() { return lastInputAt; }

    /** 由运行器创建，allowed 同时约束手势、文字、截图与等待。 */
    public ScreenController(Context context, BooleanSupplier allowed) {
        app=context.getApplicationContext();
        this.allowed=allowed;
        device=new DeviceControl(app,this::active);
        vision=new ImageInspector(this);
    }

    /** 子任务只能读取已经取得的图像，不能重入采集、触点序列或设备操作。 */
    private void requireOwner(){
        if(Thread.currentThread()!=owner)throw new IllegalStateException("请在流程工作线程取图和操作设备");
    }

    /** 订阅共享 Root 屏幕源。部分打开失败时也清理自己的使用权。 */
    public void open() throws Exception {
        requireOwner();
        check();
        if (capture!=null) throw new IllegalStateException("屏幕已打开");
        capture=new ScreenCaptureService(app,false,this::active);
        boolean started=false;
        try {
            if (!capture.open(null,0)) throw new IllegalStateException("无法建立屏幕镜像");
            started=true;
        } finally { if (!started) close(); }
    }

    /** 只释放本流程的按下状态及镜像订阅，多次调用安全。 */
    @Override public void close() {
        requireOwner();
        if (closed) return;
        closed=true;
        try { device.release(); }
        finally { if (capture!=null) capture.close(false); }
    }

    /** 因为输入法可能切换到主线程，不能只检查当前线程中断标志。 */
    private boolean active() { return !closed && allowed.getAsBoolean(); }

    /** 运行器撤销或工作线程中断后退出，不在后台继续操作。 */
    public void check() throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || !active()) throw new InterruptedException("屏幕操作已取消");
    }

    /** 获取当前控制器的图像检查器，不另建镜像。 */
    public ImageInspector vision() { return vision; }

    /** 获取当前屏幕的独立位图。调用方负责在 finally 中 recycle。 */
    public Bitmap capture() throws Exception { return capture(3000); }

    /** 获取截图像素矩形，右、下边界不包含。拒绝空区域和越界区域，返回的位图由模块释放。 */
    public Bitmap capture(Rect region) throws Exception {
        if (region==null || region.isEmpty()) throw new IllegalArgumentException("截图区域不能为空");
        Rect area=new Rect(region);
        Bitmap frame=capture();
        Bitmap crop=null;
        try {
            check();
            if (area.left<0 || area.top<0 || area.right>frame.getWidth() || area.bottom>frame.getHeight())
                throw new IllegalArgumentException("截图区域超出屏幕");
            crop=Bitmap.createBitmap(frame,area.left,area.top,area.width(),area.height());
            return crop;
        } finally {
            if (crop!=frame) frame.recycle();
        }
    }

    /** 限时取图，供有总时限的循环检查使用。 */
    public Bitmap capture(long timeoutMs) throws Exception {
        requireOwner();
        check();
        if (capture==null) throw new IllegalStateException("屏幕未打开");
        return capture.capture(timeoutMs);
    }

    /** 仅打开应用自带的交互测试页。等待绑定时沿用本轮授权与时间预算。 */
    public boolean showTestActivity(long timeoutMs) throws Exception {
        requireOwner();
        check();
        return RootBridge.get(app, timeoutMs, this::active).showTestActivity();
    }

    /** 单击归一化位置。 */
    public void tap(double x,double y) throws Exception { longPress(x,y,50); }

    /** 保持按下指定毫秒数，取消时不会释放其他使用者的手指。 */
    public void longPress(double x,double y,long ms) throws Exception { drag(x,y,x,y,ms); }

    /** 在给定毫秒数内沿直线拖动；零时长只发送起终点。 */
    public void drag(double x1,double y1,double x2,double y2,long ms) throws Exception {
        gesture(new double[][]{{x1,y1,x2,y2}},ms);
    }

    /** 按指定时长滑动，较短时长可产生快速滚动。 */
    public void swipe(double x1,double y1,double x2,double y2,long ms) throws Exception {
        drag(x1,y1,x2,y2,ms);
    }

    /** 检查归一化坐标。拒绝无穷值，避免错误位置触发点击。 */
    static double coordinate(double value) {
        if (!Double.isFinite(value) || value<0 || value>1) throw new IllegalArgumentException("坐标必须在 0 到 1 之间");
        return value;
    }

    /**
     * 同步执行一至十指手势。每行依次为起点 x,y 和终点 x,y，所有手指共用时长。
     * 发送前完整校验，手势中锁定物理尺寸与方向，遇旋转或错误撤回本次触点。
     */
    public void gesture(double[][] paths,long ms) throws Exception {
        requireOwner();
        check();
        if (ms<0 || paths==null || paths.length==0 || paths.length>10)
            throw new IllegalArgumentException("需要非负时长和 1 至 10 条手指轨迹");
        boolean moving=false;
        for (double[] path : paths) {
            if (path==null || path.length!=4) throw new IllegalArgumentException("每条轨迹需要起点和终点");
            for (double v : path) coordinate(v);
            moving |= path[0]!=path[2] || path[1]!=path[3];
        }
        RootDisplay display=RootDisplay.read(app);
        generation++;
        boolean finished=false;
        try {
            for (int i=0;i<paths.length;i++) touch(display,i,"down",paths[i][0],paths[i][1]);
            long started=SystemClock.elapsedRealtime();
            while (true) {
                check();
                long elapsed=SystemClock.elapsedRealtime()-started;
                if (elapsed>=ms) break;
                Thread.sleep(Math.min(ms-elapsed,moving?16:100));
                if (!moving) continue;
                double at=Math.min(1.0,(double)(SystemClock.elapsedRealtime()-started)/ms);
                for (int i=0;i<paths.length;i++) {
                    double[] p=paths[i];
                    touch(display,i,"move",p[0]+(p[2]-p[0])*at,p[1]+(p[3]-p[1])*at);
                }
            }
            for (int i=paths.length-1;i>=0;i--) touch(display,i,"up",paths[i][2],paths[i][3]);
            finished=true;
        } finally { if (!finished) device.release(); }
    }

    /** 以每个控制器独立的序号构造已有触控协议，屏幕代次由本机提供。 */
    private void touch(RootDisplay display,int finger,String action,double x,double y) throws Exception {
        send(display,Json.of("type","touch","pointerId",finger,"action",action,"x",x,"y",y,
            "seq",++seq,"generation",generation));
    }

    /** 向当前焦点输入文字，中文沿用已由机主启用的输入辅助。 */
    public void text(String text) throws Exception {
        requireOwner();
        if (text==null) throw new IllegalArgumentException("输入文字不能为空引用");
        send(RootDisplay.read(app),Json.of("type","text","text",text));
    }

    /** 支持 BACK、HOME、RECENTS、ENTER、BACKSPACE。 */
    public void key(String key) throws Exception { requireOwner(); send(RootDisplay.read(app),Json.of("type","key","key",key)); }

    /** 按包名启动具有桌面入口的应用，由本机助手检查目标。 */
    public void launch(String packageName) throws Exception {
        requireOwner();
        send(RootDisplay.read(app),Json.of("type","app","action","launch","packageName",packageName));
    }

    /** 沿用远控的应用列表，返回包名、标签及系统可见的进程状态。 */
    public JSONArray apps() throws Exception {
        requireOwner();
        return send(RootDisplay.read(app),Json.of("type","apps")).getJSONArray("items");
    }

    /** 按包名移除可关闭的应用任务；没有对应任务时由系统助手报告错误。 */
    public void closeApp(String packageName) throws Exception {
        requireOwner();
        send(RootDisplay.read(app),Json.of("type","app","action","close","packageName",packageName));
    }

    /** 仅由内置流程工作线程按包名强制停止应用。沿用助手的目标保护和授权检查，拒绝时抛出异常。 */
    public void forceStopApp(String packageName) throws Exception {
        requireOwner();
        send(RootDisplay.read(app),Json.of("type","app","action","forceStop","packageName",packageName));
    }

    /** 仅在授权仍有效时调用既有命令通道，助手拒绝的操作向模块抛出异常。 */
    private JSONObject send(RootDisplay display,JSONObject message) throws Exception {
        requireOwner();
        check();
        JSONObject result=device.command(message,display.width,display.height,display.rotation,generation);
        if (!result.optBoolean("ok")) throw new IllegalStateException(result.optString("message","屏幕操作失败"));
        String type=message.optString("type","");
        if("touch".equals(type)||"key".equals(type)||"text".equals(type))lastInputAt=SystemClock.uptimeMillis();
        return result;
    }

    /** 将参考图上的像素坐标映射到当前方向。参考图方向须与目标画面一致。 */
    public Reference reference(int width,int height) { return new Reference(width,height); }

    /** 参考图像素索引从 0 到对应轴长度减 1，越界即拒绝。 */
    public final class Reference {
        private final int maxX,maxY;
        /** 参考图的两轴至少各有两个像素。 */
        private Reference(int width,int height) {
            if (width<2 || height<2) throw new IllegalArgumentException("参考图过小");
            maxX=width-1; maxY=height-1;
        }
        /** 横向像素转归一化坐标，也适用于图像检查。 */
        public double x(double pixel) { return coordinate(pixel/maxX); }
        /** 纵向像素转归一化坐标，也适用于图像检查。 */
        public double y(double pixel) { return coordinate(pixel/maxY); }
        /** 在参考图位置单击。 */
        public void tap(double px,double py) throws Exception { ScreenController.this.tap(x(px),y(py)); }
        /** 在参考图位置长按。 */
        public void longPress(double px,double py,long ms) throws Exception { ScreenController.this.longPress(x(px),y(py),ms); }
        /** 按参考图起点和终点拖动或滑动。 */
        public void drag(double x1,double y1,double x2,double y2,long ms) throws Exception {
            ScreenController.this.drag(x(x1),y(y1),x(x2),y(y2),ms);
        }
        /** 在参考图上执行同步的多指轨迹，保留原数组。 */
        public void gesture(double[][] paths,long ms) throws Exception {
            double[][] normalized=new double[paths.length][4];
            for (int i=0;i<paths.length;i++) {
                double[] p=paths[i];
                if (p.length!=4) throw new IllegalArgumentException("每条轨迹需要起点和终点");
                normalized[i]=new double[]{x(p[0]),y(p[1]),x(p[2]),y(p[3])};
            }
            ScreenController.this.gesture(normalized,ms);
        }
    }
}
