package dev.lowlatency.remote.engine;

import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.device.ImageInspector;
import dev.lowlatency.remote.device.RootBridge;
import dev.lowlatency.remote.device.ScreenController;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.RemoteException;
import java.io.ByteArrayOutputStream;

/** 单次运行的能力集合。所有等待都在工作线程，模块必须在取消或超时时退出。 */
public final class AutomationContext {
    /** 运行器负责上报和终态仲裁，流程无需依赖调度器或远控服务。 */
    public interface Reporter {
        boolean successCommitted();
        void progress(String message, int percent, byte[] jpeg);
        void completeSuccess(String message, byte[] jpeg) throws InterruptedException;
    }

    private final Context app;
    private final Reporter reporter;
    private final WorkflowTasks tasks;
    private final ScreenController screen;

    /** 上下文及屏幕资源只属于本次运行。 */
    public AutomationContext(Context context, Reporter reporter, ScreenController screen, WorkflowTasks tasks){
        this.app=context.getApplicationContext(); this.reporter=reporter; this.screen=screen; this.tasks=tasks;
    }
    /** 仅提供应用上下文，不把正在运行的服务交给流程持有。 */
    public Context application() { return app; }
    /** 返回本次运行的手势和应用控制器。 */
    public ScreenController screen(){return screen;}
    /** 文字输入沿用同一控制器及权限校验。 */
    public ScreenController input(){return screen;}
    /** 返回当前镜像对应的图像检查器。 */
    public ImageInspector vision(){return screen.vision();}
    /** 原像素读取 res/raw 中的图像模板，返回的位图由模块回收。 */
    public Bitmap template(int resourceId)throws InterruptedException {
        check();
        BitmapFactory.Options options=new BitmapFactory.Options();
        options.inScaled=false;
        Bitmap bitmap=BitmapFactory.decodeResource(app.getResources(),resourceId,options);
        if(bitmap==null)throw new IllegalArgumentException("模板图像无效");
        return bitmap;
    }
    /** 获取本次流程的并行、异步、条件等待和单调计时工具。 */
    public WorkflowTasks tasks(){return tasks;}
    /** 父子线程做长时间计算时都应定期检查停止标记。 */
    public void check() throws InterruptedException {tasks.check();}
    /** 短暂停顿，零毫秒只检查取消。 */
    public void waitFor(long ms)throws InterruptedException {tasks.waitFor(ms);}
    /** 允许本轮子任务只读查询。目标包在前台返回 1，其他包返回 0，助手失联或状态不明返回 -1。 */
    public int foreground(String packageName)throws InterruptedException {
        check();
        int state=-1;
        IPrivilegedOps ops=RootBridge.connected();
        if(ops!=null)try { state=ops.foreground(packageName); }
        catch(RemoteException|RuntimeException unavailable){ state=-1; }
        check();
        return state==0||state==1?state:-1;
    }
    /** 工作线程确认业务成功时立即提交原始 JPEG 和终态。首次提交生效，后续清理仍需响应取消。 */
    public void completeSuccess(String message,byte[] jpeg)throws InterruptedException {
        tasks.requireOwner();
        if(reporter.successCommitted())return;
        check();
        if(jpeg==null||jpeg.length==0||jpeg.length>300*1024)
            throw new IllegalArgumentException("成功截图须为不超过 300 KiB 的 JPEG");
        BitmapFactory.Options bounds=new BitmapFactory.Options();
        bounds.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(jpeg,0,jpeg.length,bounds);
        if(!"image/jpeg".equals(bounds.outMimeType)||bounds.outWidth<1||bounds.outHeight<1
            ||bounds.outWidth>1920||bounds.outHeight>1920)
            throw new IllegalArgumentException("成功截图须为长边不超过 1920 像素的 JPEG");
        reporter.completeSuccess(message,jpeg);
    }
    /** 上报不含敏感输入的文字。 */
    public void report(String message)throws InterruptedException { report(message,-1); }
    /** 上报百分比进度，-1 表示未指定进度。 */
    public void report(String message,int percent)throws InterruptedException {
        check();
        reporter.progress(message,percent,null);
    }
    /** 仅压缩和提交调用者主动选择的图像，原图仍由调用者释放。 */
    public void reportImage(String message,Bitmap bitmap)throws InterruptedException {
        check();
        if(reporter.successCommitted())return;
        int edge=Math.max(bitmap.getWidth(),bitmap.getHeight());
        for(int limit:new int[]{1440,960,640,400}) {
            check();
            double scale=Math.min(1.0,(double)limit/edge);
            Bitmap image=scale==1?bitmap:Bitmap.createScaledBitmap(bitmap,Math.max(1,(int)(bitmap.getWidth()*scale)),
                Math.max(1,(int)(bitmap.getHeight()*scale)),true);
            try {
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                if(!image.compress(Bitmap.CompressFormat.JPEG,80,out)||out.size()>300*1024)continue;
                check();
                reporter.progress(message,-1,out.toByteArray());
                return;
            } finally { if(image!=bitmap)image.recycle(); }
        }
        report("图片无法压缩到允许的大小");
    }
}
