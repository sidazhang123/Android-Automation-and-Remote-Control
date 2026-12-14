package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.AutomationAlarm;
import dev.lowlatency.remote.control.AgentService;

import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 独立的单调时钟和自动化电源管理。信令握手、图像处理、网络重试均不能占用此线程。 */
public final class PowerCoordinator {
    private final AgentService service;
    private final ScheduledThreadPoolExecutor clock=new ScheduledThreadPoolExecutor(1,r->new Thread(r,"automation-clock"));
    private final ExecutorService inbox=Executors.newSingleThreadExecutor(r->new Thread(r,"automation-inbox"));
    private final AtomicBoolean checking=new AtomicBoolean(),dirty=new AtomicBoolean();
    private boolean initial=true;
    private final PowerManager.WakeLock cpu;
    private volatile AutomationRunner runner;
    private volatile boolean closed,precise;
    private volatile int pulls;
    private ScheduledFuture<?> next;

    /** 仅创建锁，不持有屏幕。 */
    public PowerCoordinator(AgentService service){
        this.service=service;
        clock.setRemoveOnCancelPolicy(true);
        clock.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        cpu=service.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"remote-control:automation-clock");
        cpu.setReferenceCounted(false);
    }
    /** 活跃会话与普通五分钟窗口由服务另外检查。 */
    boolean needsOnline(){return !closed&&(checking.get()||precise||runner!=null||pulls>0);}
    /** 只有普通窗口、人工会话和自动化的所有在线需求都消失才允许深待机。 */
    public boolean maySleep(boolean manual,boolean grace){return !manual&&!grace&&!needsOnline();}
    /** 区分正在执行与仅等待。 */
    public boolean executing(){return runner!=null;}
    /** 按实例停止，避免在领取与启动交接处遗漏停止请求。 */
    public synchronized void stop(String id) {
        AutomationRunner r=runner;
        if(r==null||!r.cancel(id))AutomationScheduler.cancelQueued(service,id);
        refresh();
    }
    /** 领取和公布执行器在同一临界区，避免停止回执先于取消生效。 */
    private synchronized void startReady() {
        if(closed||runner!=null)return;
        AutomationScheduler.Job job=AutomationScheduler.claim(service);
        if(job==null)return;
        runner=new AutomationRunner(service,job,()->submit(()->{
            runner=null;
            refresh();
        }));
        runner.start(clock);
    }
    /** 提交单调时钟任务。销毁后的回调直接忽略。 */
    private void submit(Runnable action) {
        if(!closed)try{clock.execute(()->{if(!closed)action.run();});}catch(RejectedExecutionException ignored){}
    }
    /** 合并重入，保持整个检查阶段都不能被旧的待机定时器终止。 */
    public void refresh(){
        if(closed)return;
        dirty.set(true);
        if(!checking.compareAndSet(false,true))return;
        submit(()->{
            dirty.set(false);
            try { evaluate(); }
            catch(RuntimeException failure){
                android.util.Log.e("Automation","无法读取自动化配置");
                precise=false;
            } finally {
                checking.set(false);
                if(dirty.get())refresh();
                service.automationEvaluated();
            }
        });
    }
    /** 复用在线连接通知，指令与批量报告分别调度。 */
    public synchronized void pull(){
        if(closed||pulls>=2||!AutomationScheduler.enabled(service))return;
        if(!cpu.isHeld())cpu.acquire(25_000L);
        pulls++;
        inbox.execute(()->{
            try { if(!closed)AutomationSync.pull(service); }
            finally { synchronized(PowerCoordinator.this){pulls--;refresh();} }
        });
    }
    /** 检查可运行任务、重排精确闹钟；有凭据锁屏或本机配置时仅保留待办。 */
    private void evaluate(){
        if(next!=null){next.cancel(false);next=null;}
        if(!AgentService.allowed(service)||closed)return;
        boolean enabled=AutomationScheduler.enabled(service);
        if(enabled)AutomationScheduler.check(service);
        if(!enabled&&runner!=null)runner.cancel(null);
        if(enabled&&runner==null&&AutomationScheduler.hasReady(service)&&service.automationAllowed())startReady();
        long now=SystemClock.elapsedRealtime();
        long boot=enabled?AutomationScheduler.nextBoot(service):0;
        long scheduled=enabled?AutomationScheduler.nextCheck(service):0;
        precise=boot>now;
        synchronized(this){
            if(closed)return;
            AutomationAlarm.schedule(service,precise?boot:0,initial);
            initial=false;
            if(runner!=null||precise)cpu.acquire(Math.max(0,boot-now)+(runner==null?5_000L:31*60_000L));
            else if(pulls>0)cpu.acquire(25_000L);
            else if(cpu.isHeld())cpu.release();
        }
        if(!enabled)return;
        long delay=30_000;
        if(precise)delay=Math.min(delay,boot-now);
        if(scheduled>now)delay=Math.min(delay,scheduled-now);
        if(AutomationScheduler.hasReady(service)&&runner==null&&service.automationAllowed())delay=1;
        next=clock.schedule(this::refresh,Math.max(1,delay-(SystemClock.elapsedRealtime()-now)),TimeUnit.MILLISECONDS);
    }
    /** 无论是否存在远控会话，服务退出均释放自己的唤醒锁并阻止后续输入。 */
    public synchronized void close(){
        if(closed)return;
        closed=true;
        if(runner!=null)runner.cancel(null);
        clock.shutdown();inbox.shutdownNow();
        if(cpu.isHeld())cpu.release();
    }
}
