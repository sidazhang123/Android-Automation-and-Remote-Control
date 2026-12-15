package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.control.AgentService;
import dev.lowlatency.remote.control.OwnerScreen;
import dev.lowlatency.remote.device.RootBridge;
import dev.lowlatency.remote.device.ScreenController;
import dev.lowlatency.remote.device.WakeGate;
import dev.lowlatency.remote.engine.AutomationContext;
import dev.lowlatency.remote.engine.AutomationModule;
import dev.lowlatency.remote.engine.AutomationResult;
import dev.lowlatency.remote.engine.WorkflowTasks;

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
final class AutomationRunner implements AutomationContext.Reporter {
    private final AgentService service;
    private final AutomationScheduler.Job job;
    private final Thread worker;
    private final Runnable complete;
    private volatile boolean cancelled;
    private boolean timedOut,sealed,successCommitted;
    private ScheduledFuture<?> timeout;
    private volatile WorkflowTasks tasks;
    private static final long LIMIT=30*60_000L;

    /** 屏幕写操作由唯一流程工作线程发起，计算子任务按需创建。 */
    AutomationRunner(AgentService service,AutomationScheduler.Job job,Runnable complete) {
        this.service=service;this.job=job;this.complete=complete;
        worker=new Thread(this::execute,"automation-worker");
    }
    /** 看门狗超时停止本轮工作，仅未确认业务成功的运行按失败结束。 */
    void start(ScheduledExecutorService clock){
        timeout=clock.schedule(()->{requestStop(null,true);},LIMIT,TimeUnit.MILLISECONDS);
        worker.start();
    }
    /** 按运行编号取消，空编号仅用于本机总停止。 */
    boolean cancel(String run) {return requestStop(run,false);}

    /** 首次确认成功后，不再接收迟到的进度或重复的结果。 */
    @Override public synchronized boolean successCommitted(){return successCommitted;}

    /** 与成功提交共用运行器锁，迟到的子任务不能用执行中状态覆盖终态。 */
    @Override public synchronized void progress(String message,int percent,byte[] jpeg) {
        if(!cancelled&&!sealed&&!successCommitted)
            AutomationSync.event(service,job.runId,job.moduleId,job.source,"running",message,percent,jpeg);
    }

    /** 业务确认与停止串行裁决。成功只结束调度记录，执行位在屏幕和子任务释放后归还。 */
    @Override public synchronized void completeSuccess(String message,byte[] jpeg)throws InterruptedException {
        if(successCommitted)return;
        if(sealed||worker.isInterrupted()||!allowed()
            ||!AutomationScheduler.completeSuccess(service,job.runId,message,jpeg))throw new InterruptedException();
        successCommitted=true;
    }

    /** 停止请求仅影响本实例。成功确认后仍可中断剩余清理工作，但不得改写结果。 */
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
                AutomationContext ctx=new AutomationContext(service,this,controller,scope);
                ctx.check();
                AutomationResult result=module.run(ctx);
                ctx.check();
                state=result.isSuccess()?"success":"failed";
                text=result.message();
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
                        if(cancelled&&!successCommitted){state=timedOut?"failed":"cancelled";text=timedOut?"运行超时":"已停止";}
                    }
                    String saved=successCommitted?"success":AutomationScheduler.finish(service,job.runId,state,text);
                    if(saved!=null)hint(name+" · "+("success".equals(saved)?"完成":"cancelled".equals(saved)?"已停止":"失败"));
                    // 以调度器实际保存的终态为准，停止、重试和成功后的清理异常都不发送失败通知。
                    if(module!=null && "failed".equals(saved)){
                        try{module.onFailure(service.getApplicationContext());}
                        catch(InterruptedException stopped){Thread.currentThread().interrupt();}
                        catch(RuntimeException unavailable){/* 通知失败不影响已保存的终态或下一任务。 */}
                    }
                } finally { complete.run(); }
            }
        }
    }
}
