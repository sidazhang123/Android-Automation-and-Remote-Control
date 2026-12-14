package dev.lowlatency.remote;

import android.app.KeyguardManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.widget.Toast;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** 独立可中断的单流程执行器。人工会话始终可以并行操作及独立断开。 */
final class AutomationRunner {
    private final AgentService service;
    private final AutomationScheduler.Job job;
    private final Thread worker;
    private final Runnable complete;
    private volatile boolean cancelled;
    private boolean timedOut,sealed;
    private ScheduledFuture<?> timeout;
    private volatile WorkflowTasks tasks;
    private static final long LIMIT=30*60_000L;

    /** 屏幕写操作由唯一流程工作线程发起，计算子任务按需创建。 */
    AutomationRunner(AgentService service,AutomationScheduler.Job job,Runnable complete) {
        this.service=service;this.job=job;this.complete=complete;
        worker=new Thread(this::execute,"automation-worker");
    }
    /** 看门狗限制意外长时间运行，超时按失败结束。 */
    void start(ScheduledExecutorService clock){
        timeout=clock.schedule(()->{requestStop(null,true);},LIMIT,TimeUnit.MILLISECONDS);
        worker.start();
    }
    /** 按运行编号取消，空编号仅用于本机总停止。 */
    boolean cancel(String run) {return requestStop(run,false);}

    /** 停止和最终提交只允许一方先完成裁决，旧请求不得影响新实例。 */
    private synchronized boolean requestStop(String run,boolean watchdog){
        if(sealed||(run!=null&&!job.runId.equals(run)))return false;
        if(cancelled)return true;
        timedOut=watchdog;
        cancelled=true;
        worker.interrupt();
        WorkflowTasks running=tasks;
        if(running!=null)running.stop();
        return true;
    }
    /** 本机授权或设备锁定状态变化后，停止继续截图及输入。 */
    private boolean allowed(){
        return !cancelled&&service.automationAllowed()&&!service.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }
    /** 使用系统文字 Toast，短提示避免长期遮挡被测画面。 */
    private void hint(String message){
        new Handler(Looper.getMainLooper()).post(()->Toast.makeText(service,message,Toast.LENGTH_SHORT).show());
    }
    /** 准备屏幕，运行模块，并在所有退出路径清理本次资源和记录结果。 */
    @SuppressWarnings("deprecation")
    private void execute(){
        AutomationModule module=AutomationRegistry.find(job.moduleId);
        String name=module==null?job.moduleId:module.name();
        String state="failed",text="流程执行失败";
        PowerManager power=service.getSystemService(PowerManager.class);
        PowerManager.WakeLock screen=power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK,"remote-control:automation-screen");
        boolean woke=false;
        ScreenController controls=null;
        long wokeAt=-1;
        RootBridge.Lease binding=RootBridge.retain(false);
        hint("开始自动化 · "+name);
        try {
            if(module==null)throw new IllegalStateException("模块不存在");
            if(cancelled||!service.automationAllowed()||!OwnerScreen.prepare(service))throw new InterruptedException();
            woke=!power.isInteractive();
            WakeGate.prepareAutomation(service);
            wokeAt=SystemClock.uptimeMillis();
            if(!allowed())throw new InterruptedException();
            screen.acquire(LIMIT);
            controls=new ScreenController(service,this::allowed);
            // try 资源逆序关闭，先收回子任务借用的位图，再释放共享屏幕源。
            try(ScreenController controller=controls; WorkflowTasks scope=new WorkflowTasks(this::allowed)){
                tasks=scope;
                controller.open();
                AutomationContext ctx=new AutomationContext(service,job,controller,scope);
                ctx.check();
                AutomationResult result=module.run(ctx);
                ctx.check();
                state=result.ok?"success":"failed";
                text=result.text;
            }
        } catch(InterruptedException|java.util.concurrent.CancellationException stop) {
            state="cancelled";text="本机操作或停止请求中断了流程";
        } catch(Exception|LinkageError failed) {
            state="failed";
            text=failed instanceof java.util.concurrent.TimeoutException?"流程步骤等待超时":
                "设备操作失败，请检查 Root、录屏和文字输入权限（"+failed.getClass().getSimpleName()+"）";
        } finally {
            tasks=null;
            timeout.cancel(false);
            Thread.interrupted();
            try {
                // 最后一次流程输入之后若有本机操作，保留用户已经接手的屏幕。
                long lastInput=controls==null?wokeAt:Math.max(wokeAt,controls.lastInputAt());
                if(woke&&lastInput>=0&&service.automationMaySleep())service.restoreAutomationScreen(lastInput);
            } finally {
                if(screen.isHeld())screen.release();
                binding.release(false);
                try {
                    synchronized(this){
                        sealed=true;
                        if(cancelled){state=timedOut?"failed":"cancelled";text=timedOut?"运行超时":"已停止";}
                    }
                    String saved=AutomationScheduler.finish(service,job.runId,state,text);
                    if(saved!=null)hint(name+" · "+("success".equals(saved)?"完成":"cancelled".equals(saved)?"已停止":"失败"));
                } finally { complete.run(); }
            }
        }
    }
}
