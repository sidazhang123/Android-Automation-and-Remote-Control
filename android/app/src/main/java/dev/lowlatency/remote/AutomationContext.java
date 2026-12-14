package dev.lowlatency.remote;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;

/** 单次运行的能力集合。所有等待都在工作线程，模块必须在取消或超时时退出。 */
public final class AutomationContext {
    final AgentService service;
    private final AutomationScheduler.Job job;
    private final WorkflowTasks tasks;
    private final ScreenController screen;

    /** 上下文及屏幕资源只属于本次运行。 */
    AutomationContext(AgentService service,AutomationScheduler.Job job,ScreenController screen,WorkflowTasks tasks){
        this.service=service; this.job=job; this.screen=screen; this.tasks=tasks;
    }
    /** 返回本次运行的手势和应用控制器。 */
    public ScreenController screen(){return screen;}
    /** 文字输入沿用同一控制器及权限校验。 */
    public ScreenController input(){return screen;}
    /** 返回当前镜像对应的图像检查器。 */
    public ImageInspector vision(){return screen.vision();}
    /** 原像素读取 res/raw 中的图像模板，返回的位图由模块回收。 */
    public Bitmap template(int resourceId)throws InterruptedException {
        check();
        android.graphics.BitmapFactory.Options options=new android.graphics.BitmapFactory.Options();
        options.inScaled=false;
        Bitmap bitmap=android.graphics.BitmapFactory.decodeResource(service.getResources(),resourceId,options);
        if(bitmap==null)throw new IllegalArgumentException("模板图像无效");
        return bitmap;
    }
    /** 获取本次流程的并行、异步、条件等待和单调计时工具。 */
    public WorkflowTasks tasks(){return tasks;}
    /** 父子线程做长时间计算时都应定期检查停止标记。 */
    public void check() throws InterruptedException {tasks.check();}
    /** 短暂停顿，零毫秒只检查取消。 */
    public void waitFor(long ms)throws InterruptedException {tasks.waitFor(ms);}
    /** 上报不含敏感输入的文字。 */
    public void report(String message)throws InterruptedException { report(message,-1); }
    /** 上报百分比进度，-1 表示未指定进度。 */
    public void report(String message,int percent)throws InterruptedException {
        check();
        AutomationSync.event(service,job.runId,job.moduleId,job.source,"running",message,percent);
    }
    /** 仅压缩和提交调用者主动选择的图像，原图仍由调用者释放。 */
    public void reportImage(String message,Bitmap bitmap)throws InterruptedException {
        check();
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
                AutomationSync.event(service,job.runId,job.moduleId,job.source,"running",message,-1,out.toByteArray());
                return;
            } finally { if(image!=bitmap)image.recycle(); }
        }
        report("图片无法压缩到允许的大小");
    }
}
