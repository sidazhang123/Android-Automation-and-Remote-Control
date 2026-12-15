package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.control.AgentService;
import dev.lowlatency.remote.device.RootBridge;
import dev.lowlatency.remote.engine.AutomationContext;
import dev.lowlatency.remote.engine.AutomationModule;
import dev.lowlatency.remote.engine.AutomationResult;
import dev.lowlatency.remote.engine.WorkflowProcess;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 将真实工作线程和外部子进程留给运行器收尾，核查关镜像、终态和下一轮调度的先后关系。 */
public final class AutomationRunnerTest implements AutomationModule {
    final CountDownLatch ready=new CountDownLatch(1),finished=new CountDownLatch(1);
    final CountDownLatch confirmed=new CountDownLatch(1);
    volatile boolean jobExited,screenClosed,reported;
    volatile WorkflowProcess child;
    volatile String state,message;
    byte[] jpeg;
    int progress,failureNotices;
    final String mode;

    /** 关屏幕资源时不能再有子任务或子进程。 */
    public static void onScreenClosed(){
        AutomationRunnerTest run=AutomationRegistry.current;
        if(!run.jobExited||run.child.isAlive())throw new AssertionError("子任务未退出");
        run.screenClosed=true;
    }

    /** 用模式控制返回、抛错、停止和看门狗四种路径。 */
    AutomationRunnerTest(String mode){this.mode=mode;}
    /** 固定测试标识。 */
    public String id(){return "runner-test";}
    /** 使用本轮模式作为显示名。 */
    public String name(){return mode;}
    /** 提示这不是正式注册的业务模块。 */
    public String description(){return "生命周期检查";}

    /** 仅已持久化的最终失败能触发通知，通知异常不应影响记录或回收。 */
    public void onFailure(android.content.Context app){
        if(app==null || !reported || !"failed".equals(state) || !screenClosed || finished.getCount()==0)
            throw new AssertionError("通知时序错误");
        failureNotices++;
        if(mode.equals("business-failure"))throw new IllegalStateException("模拟通知失败");
    }

    /** 故意不显式关闭句柄，检查模块退出时的统一回收。 */
    public AutomationResult run(AutomationContext ctx)throws Exception{
        String executable=new File(System.getProperty("java.home"),File.separatorChar=='\\'?"bin/java.exe":"bin/java").getAbsolutePath();
        child=ctx.tasks().startProcess(executable,"-cp",System.getProperty("java.class.path"),getClass().getName(),"idle");
        ctx.tasks().async(()->{
            try{
                ready.countDown();
                ctx.waitFor(10_000);
                return true;
            }finally{jobExited=true;}
        });
        if(!ready.await(2,TimeUnit.SECONDS))throw new AssertionError("子任务没有启动");
        if(mode.equals("failure"))throw new java.io.IOException();
        if(mode.equals("business-failure")||mode.equals("cancel-at-finish"))return AutomationResult.failure("流程失败");
        if(mode.startsWith("confirmed")){
            checkContext(ctx);
            confirmed.countDown();
            if(mode.equals("confirmed-error"))throw new java.io.IOException();
        }
        if(!mode.equals("success"))try {
            ctx.waitFor(10_000);
        } catch(InterruptedException stop) {
            if(mode.equals("stop")){
                ctx.completeSuccess("取消后的结果",image("jpeg",1));
                throw new AssertionError("已停止仍提交成功");
            }
            throw stop;
        }
        return AutomationResult.success();
    }

    /** 生成真实格式的测试图片，在本机验证尺寸和类型限制。 */
    private static byte[] image(String format,int width)throws Exception{
        java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(width,1,java.awt.image.BufferedImage.TYPE_INT_RGB),format,out);
        return out.toByteArray();
    }

    /** 只读查询可从子任务调用，提前成功只接受工作线程的首次有效 JPEG。 */
    private void checkContext(AutomationContext ctx)throws Exception{
        RootBridge.ops=null;
        if(ctx.foreground("one")!=-1)throw new AssertionError("助手失联");
        RootBridge.ops=name->{
            if("fail".equals(name))throw new android.os.RemoteException();
            return "one".equals(name)?1:0;
        };
        if(ctx.tasks().async(()->ctx.foreground("one")).await(1000)!=1||ctx.foreground("two")!=0||ctx.foreground("fail")!=-1)
            throw new AssertionError("前台检测结果错误");
        RootBridge.ops=name->{Thread.currentThread().interrupt();return 1;};
        try{
            ctx.foreground("one");
            throw new AssertionError("查询期间停止仍接受旧前台结果");
        }catch(InterruptedException expected){Thread.interrupted();}
        jpeg=image("jpeg",1920);
        try{
            ctx.tasks().async(()->{ctx.completeSuccess("子任务",jpeg);return true;}).await(1000);
            throw new AssertionError("子任务提交成功");
        }catch(IllegalStateException expected){}
        for(byte[] invalid:new byte[][]{null,new byte[0],new byte[300*1024+1],image("png",1),image("jpeg",1921)}){
            try{
                ctx.completeSuccess("无效图片",invalid);
                throw new AssertionError("接受了错误图片");
            }catch(IllegalArgumentException expected){}
        }
        ctx.report("提交前");
        ctx.completeSuccess("已确认",jpeg);
        ctx.completeSuccess("重复提交",jpeg);
        ctx.report("提交后");
        ctx.reportImage("提交后",new android.graphics.Bitmap());
        if(!reported||progress!=1||screenClosed||finished.getCount()==0)throw new AssertionError("提前提交顺序错误");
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
            if(mode.startsWith("confirmed")){
                if(!confirmed.await(3,TimeUnit.SECONDS)||!"已确认".equals(message))
                    throw new AssertionError("提前成功未立即提交");
                if(mode.equals("confirmed-stop"))runner.cancel("current");
                if(mode.equals("confirmed-timeout"))clock.watchdog.run();
            }
            if(mode.equals("timeout"))clock.watchdog.run();
            if(!finished.await(3,TimeUnit.SECONDS)||!reported||!expected.equals(state))
                throw new AssertionError(mode+" 终态错误 "+state);
            if(runner.cancel("current"))throw new AssertionError("终态后仍接收停止请求");
            if(failureNotices!=("failed".equals(expected)?1:0))throw new AssertionError(mode+" 失败通知次数不符");
            if(mode.equals("timeout")&&!"运行超时".equals(message))throw new AssertionError("超时被记为普通失败");
            if(!screenClosed||android.os.PowerManager.WakeLock.held)throw new AssertionError("提前释放执行位");
        }finally{clock.shutdownNow();}
    }

    /** 无参数跑全部路径，额外参数表示作为子进程等待回收。 */
    public static void main(String[] args)throws Exception{
        if(args.length>0){Thread.sleep(10_000);return;}
        new AutomationRunnerTest("success").verify("success");
        new AutomationRunnerTest("failure").verify("failed");
        new AutomationRunnerTest("business-failure").verify("failed");
        new AutomationRunnerTest("cancel-at-finish").verify("cancelled");
        new AutomationRunnerTest("stop").verify("cancelled");
        new AutomationRunnerTest("timeout").verify("failed");
        new AutomationRunnerTest("confirmed-error").verify("success");
        new AutomationRunnerTest("confirmed-stop").verify("success");
        new AutomationRunnerTest("confirmed-timeout").verify("success");
        System.out.println("PASS: runner cleanup, foreground query, cancellation and early success across errors, stop and watchdog");
    }
}

/** 以下替身只模拟运行器周边，不替换线程池、计时器、子进程和取消路径。 */
final class AutomationRegistry {
    static AutomationRunnerTest current;
    static AutomationModule find(String id){return current;}
}

final class AutomationScheduler {
    static final class Job {final String runId="current",moduleId="runner-test",source="phone";}
    /** 显式提交时，业务终态可先于资源回收，图片须使用原始字节。 */
    static boolean completeSuccess(AgentService s,String id,String text,byte[] jpeg){
        AutomationRunnerTest run=AutomationRegistry.current;
        if(run.reported||run.screenClosed||!android.os.PowerManager.WakeLock.held||run.jpeg!=jpeg||!"current".equals(id))
            throw new AssertionError("确认顺序或图片错误");
        run.reported=true;run.state="success";run.message=text;
        return true;
    }
    /** 普通模块只有镜像及电源均已释放才可公布终态。 */
    static String finish(AgentService s,String id,String state,String text){
        AutomationRunnerTest run=AutomationRegistry.current;
        if(!run.screenClosed||android.os.PowerManager.WakeLock.held||run.reported)throw new AssertionError("终态顺序错误");
        if("cancel-at-finish".equals(run.mode))state="cancelled";
        run.reported=true;run.state=state;run.message=text;
        return state;
    }
}

final class AutomationSync {
    static void event(AgentService s,String id,String module,String source,String state,String text,int percent,byte[] jpeg){
        AutomationRunnerTest run=AutomationRegistry.current;
        if(run.reported||!"running".equals(state))throw new AssertionError("终态后还在发送进度");
        run.progress++;
    }
}
