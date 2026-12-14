package dev.lowlatency.remote;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 将真实工作线程和外部子进程留给运行器收尾，核查关镜像、终态和下一轮调度的先后关系。 */
final class AutomationRunnerTest implements AutomationModule {
    final CountDownLatch ready=new CountDownLatch(1),finished=new CountDownLatch(1);
    volatile boolean jobExited,screenClosed,reported;
    volatile WorkflowProcess child;
    volatile String state,message;
    final String mode;

    /** 用模式控制返回、抛错、停止和看门狗四种路径。 */
    AutomationRunnerTest(String mode){this.mode=mode;}
    /** 固定测试标识。 */
    public String id(){return "runner-test";}
    /** 使用本轮模式作为显示名。 */
    public String name(){return mode;}
    /** 提示这不是正式注册的业务模块。 */
    public String description(){return "生命周期检查";}

    /** 故意不显式关闭句柄，检查模块退出时的统一回收。 */
    public AutomationResult run(AutomationContext ctx)throws Exception{
        String executable=new File(System.getProperty("java.home"),File.separatorChar=='\\'?"bin/java.exe":"bin/java").getAbsolutePath();
        child=ctx.tasks.startProcess(executable,"-cp",System.getProperty("java.class.path"),getClass().getName(),"idle");
        ctx.tasks.async(()->{
            try{
                ready.countDown();
                ctx.tasks.waitFor(10_000);
                return true;
            }finally{jobExited=true;}
        });
        if(!ready.await(2,TimeUnit.SECONDS))throw new AssertionError("子任务没有启动");
        if(mode.equals("failure"))throw new java.io.IOException();
        if(!mode.equals("success"))ctx.tasks.waitFor(10_000);
        return AutomationResult.success();
    }

    /** 截取实际注册的看门狗回调，不等待三十分钟。 */
    static final class Clock extends ScheduledThreadPoolExecutor {
        volatile Runnable watchdog;
        /** 用单线程模拟调度时钟。 */
        Clock(){super(1);}
        /** 保留原回调，供测试在确定的时刻触发。 */
        @Override public ScheduledFuture<?> schedule(Runnable task,long delay,TimeUnit unit){
            watchdog=task;
            return super.schedule(task,delay,unit);
        }
    }

    /** 每个用例使用独立运行器，确认过期停止命令无效。 */
    private void verify(String expected)throws Exception{
        AutomationRegistry.current=this;
        Clock clock=new Clock();
        try{
            AutomationRunner runner=new AutomationRunner(new AgentService(),new AutomationScheduler.Job(),finished::countDown);
            runner.start(clock);
            if(!ready.await(5,TimeUnit.SECONDS)){
                Thread.getAllStackTraces().forEach((t,s)->{
                    if(t.getName().contains("automation"))System.out.println(t+" "+java.util.Arrays.toString(s));
                });
                throw new AssertionError("模块未就绪 "+mode+" "+state+" "+message+" "+child);
            }
            if(mode.equals("stop")){
                if(runner.cancel("old")||!runner.cancel("current"))throw new AssertionError("停止实例不对");
            }
            if(mode.equals("timeout"))clock.watchdog.run();
            if(!finished.await(3,TimeUnit.SECONDS)||!reported||!expected.equals(state))
                throw new AssertionError(mode+" 终态错误 "+state);
            if(runner.cancel("current"))throw new AssertionError("终态后仍接收停止请求");
            if(mode.equals("timeout")&&!"运行超时".equals(message))throw new AssertionError("超时被记为普通失败");
        }finally{clock.shutdownNow();}
    }

    /** 无参数跑全部路径，额外参数表示作为子进程等待回收。 */
    public static void main(String[] args)throws Exception{
        if(args.length>0){Thread.sleep(10_000);return;}
        new AutomationRunnerTest("success").verify("success");
        new AutomationRunnerTest("failure").verify("failed");
        new AutomationRunnerTest("stop").verify("cancelled");
        new AutomationRunnerTest("timeout").verify("failed");
        System.out.println("PASS: runner cleans up before screen close and final report on return, failure, stop and watchdog");
    }
}

/** 以下替身只模拟运行器周边，不替换线程池、计时器、子进程和取消路径。 */
final class AutomationRegistry {
    static AutomationRunnerTest current;
    static AutomationModule find(String id){return current;}
}

final class AutomationScheduler {
    static final class Job {final String runId="current",moduleId="runner-test";}
    /** 只有镜像及电源均已释放才可公布终态。 */
    static String finish(AgentService s,String id,String state,String text){
        AutomationRunnerTest run=AutomationRegistry.current;
        if(!run.screenClosed||android.os.PowerManager.WakeLock.held||run.reported)throw new AssertionError("终态顺序错误");
        run.reported=true;run.state=state;run.message=text;
        return state;
    }
}

final class AutomationContext {
    final WorkflowTasks tasks;
    AutomationContext(AgentService s,AutomationScheduler.Job job,ScreenController screen,WorkflowTasks tasks){this.tasks=tasks;}
    void check()throws InterruptedException{tasks.check();}
}

final class ScreenController implements AutoCloseable {
    ScreenController(AgentService service,BooleanSupplier allowed){}
    void open(){}
    long lastInputAt(){return 0;}
    /** 关屏幕资源时不能再有子任务或子进程。 */
    public void close(){
        AutomationRunnerTest run=AutomationRegistry.current;
        if(!run.jobExited||run.child.isAlive())throw new AssertionError("子任务未退出");
        run.screenClosed=true;
    }
}

final class AgentService {
    boolean automationAllowed(){return true;}
    boolean automationMaySleep(){return false;}
    void restoreAutomationScreen(long stamp){}
    <T> T getSystemService(Class<T> type){
        return type.cast(type==android.os.PowerManager.class?new android.os.PowerManager():new android.app.KeyguardManager());
    }
}
final class RootBridge {
    static class Lease {void release(boolean keep){}}
    static Lease retain(boolean reconnect){return new Lease();}
}
final class OwnerScreen {static boolean prepare(AgentService s){return true;}}
final class WakeGate {static void prepareAutomation(AgentService s){}}
