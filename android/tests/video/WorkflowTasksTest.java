package dev.lowlatency.remote.engine;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** 用真实线程和单调时钟验证每次运行独立的任务边界，不需要 Android 设备。 */
final class WorkflowTasksTest {
    /** 所有等待都有上限，避免调度回归时测试进程无限阻塞。 */
    public static void main(String[] args)throws Exception{
        if(args.length!=0){
            // 作为本测试自己的短命子进程，模拟外部工具两种退出方式。
            if("sleep".equals(args[0]))Thread.sleep(10_000);
            else System.exit(7);
            return;
        }
        processes();
        timers();
        parallel();
        cleanup();
        externalStop();
        System.out.println("PASS: child processes, monotonic waits, asynchronous results, parallel ordering, failure, timeout, stop and cleanup");
    }

    /** 使用当前 JDK 创建真实子进程，验证正常退出、超时、异常返回和跨运行隔离。 */
    private static void processes()throws Exception{
        String javaPath=new java.io.File(System.getProperty("java.home"),
            java.io.File.separatorChar=='\\'?"bin/java.exe":"bin/java").getAbsolutePath();
        String cp=System.getProperty("java.class.path"),entry=WorkflowTasksTest.class.getName();
        String[] pause={javaPath,"-cp",cp,entry,"sleep"};
        WorkflowProcess leaked=null;
        try(WorkflowTasks other=new WorkflowTasks(()->true)){
            WorkflowProcess independent=other.startProcess(pause);
            try(WorkflowTasks scope=new WorkflowTasks(()->true)){
                expect(IllegalArgumentException.class,()->scope.startProcess("relative"));
                WorkflowProcess finished=scope.startProcess(javaPath,"-cp",cp,entry,"exit");
                check(finished.await(3000)==7&&!finished.isAlive(),"exit code lost");
                WorkflowProcess longJob=scope.startProcess(pause);
                expect(TimeoutException.class,()->longJob.await(100));
                check(!longJob.isAlive(),"timed out process alive");
                leaked=scope.startProcess(pause);
                check(leaked.isAlive(),"test process missing");
                throw new java.io.IOException("module failure");
            }catch(java.io.IOException expected){
                check("module failure".equals(expected.getMessage()),"unexpected process startup failure: "+expected);
            }
            check(leaked!=null&&!leaked.isAlive(),"module failure leaked child");
            check(independent.isAlive(),"stopped other module's process");
            independent.close();
            check(!independent.isAlive(),"explicit close missed child");
        }
        WorkflowTasks stopped=new WorkflowTasks(()->true);
        WorkflowProcess child=stopped.startProcess(pause);
        Thread stopper=new Thread(stopped::stop);
        stopper.start();
        stopper.join(1000);
        try(stopped){
            expect(InterruptedException.class,()->child.await(1000));
            expect(InterruptedException.class,()->stopped.startProcess(pause));
        }
        check(!child.isAlive(),"stop leaked child");
        WorkflowProcess forgotten;
        try(WorkflowTasks scope=new WorkflowTasks(()->true)){
            forgotten=scope.startProcess(pause);
        }
        check(!forgotten.isAlive(),"normal return leaked child");
    }

    /** 测试预算、首次立即探测、慢条件、输入边界及授权撤销。 */
    private static void timers()throws Exception{
        AtomicBoolean allowed=new AtomicBoolean(true);
        try(WorkflowTasks scope=new WorkflowTasks(allowed::get)){
            AtomicInteger calls=new AtomicInteger();
            scope.waitUntil(1000,1,()->calls.incrementAndGet()==3);
            check(calls.get()==3,"probe count");
            WorkflowTasks.Timer timer=scope.timer(20);
            scope.waitFor(25);
            check(timer.expired()&&timer.elapsedMs()>=20&&timer.remainingMs()==0,"elapsed budget");
            expect(TimeoutException.class,()->timer.remaining());
            expect(TimeoutException.class,()->scope.waitUntil(20,1,()->{Thread.sleep(30);return true;}));
            expect(TimeoutException.class,()->scope.waitUntil(20,1000,()->false));
            expect(IllegalArgumentException.class,()->scope.waitUntil(100,0,()->true));
            expect(IllegalArgumentException.class,()->scope.waitFor(-1));
            expect(IllegalArgumentException.class,()->scope.timer(0));
            allowed.set(false);
            expect(InterruptedException.class,()->scope.waitFor(0));
            expect(InterruptedException.class,()->scope.async(()->true));
        }
    }

    /** 两个分支互等栅栏，倒序完成也须按提交顺序返回。禁止在子线程内再提交任务。 */
    private static void parallel()throws Exception{
        try(WorkflowTasks scope=new WorkflowTasks(()->true)){
            CountDownLatch second=new CountDownLatch(1);
            List<Integer> values=scope.parallel(3000,
                ()->{check(second.await(1,TimeUnit.SECONDS),"not concurrent");return 1;},
                ()->{second.countDown();return 2;},()->3);
            check(values.equals(Arrays.asList(1,2,3)),"wrong result order");
            CountDownLatch release=new CountDownLatch(1);
            try(WorkflowTasks.Task<String> job=scope.async(()->{
                check(release.await(1,TimeUnit.SECONDS),"submission blocked");
                return "result";
            })){
                check(!job.isDone(),"async did not return early");
                release.countDown();
                check("result".equals(job.await(1000))&&job.isDone(),"result missing");
            }
            expect(IllegalStateException.class,()->scope.async(()->scope.async(()->true)).await(1000));
            expect(IllegalArgumentException.class,()->scope.parallel(100));
            expect(java.io.IOException.class,()->scope.async(()->{throw new java.io.IOException();}).await(1000));
            for(int i=0;i<40;i++)check(scope.async(()->true).await(1000),"completed handle not removed");
        }
    }

    /** 异常与超时先中断另一分支，等待其 finally 完成后才允许父线程回收资源。 */
    private static void cleanup()throws Exception{
        AtomicInteger cleaned=new AtomicInteger();
        CountDownLatch started=new CountDownLatch(1);
        Callable<Integer> slow=()->{
            try{started.countDown();Thread.sleep(5000);return 0;}
            finally{Thread.sleep(20);cleaned.incrementAndGet();}
        };
        try(WorkflowTasks scope=new WorkflowTasks(()->true)){
            expect(java.io.IOException.class,()->scope.parallel(2000,slow,()->{
                check(started.await(1,TimeUnit.SECONDS),"sibling not started");
                throw new java.io.IOException("stop");
            }));
            check(cleaned.get()==1,"failed sibling still running");
            expect(TimeoutException.class,()->scope.parallel(150,slow,slow));
            check(cleaned.get()==3,"group timeout leaked jobs");
            expect(TimeoutException.class,()->scope.async(slow).await(150));
            check(cleaned.get()==4,"async timeout leaked job");
            CountDownLatch occupied=new CountDownLatch(2);
            Callable<Integer> busy=()->{occupied.countDown();return slow.call();};
            scope.async(busy);scope.async(busy);
            check(occupied.await(1,TimeUnit.SECONDS),"workers not started");
            AtomicBoolean ran=new AtomicBoolean();
            WorkflowTasks.Task<Boolean> queued=scope.async(()->{ran.set(true);return true;});
            queued.cancel();
            check(queued.isDone()&&!ran.get(),"queued cancellation");
            for(int i=0;i<14;i++)scope.async(()->true);
            expect(IllegalStateException.class,()->scope.async(()->true));
            Thread.currentThread().interrupt();
        }
        check(Thread.interrupted(),"owner interrupt lost");
        check(cleaned.get()==6,"scope returned before cleanup");
    }

    /** 从看门狗线程停止，验证等待会退出且下次运行不继承旧的取消状态。 */
    private static void externalStop()throws Exception{
        try(WorkflowTasks scope=new WorkflowTasks(()->true)){
            CountDownLatch started=new CountDownLatch(1);
            AtomicBoolean done=new AtomicBoolean();
            WorkflowTasks.Task<Integer> task=scope.async(()->{
                started.countDown();
                try{scope.waitFor(5000);return 0;}finally{done.set(true);}
            });
            check(started.await(1,TimeUnit.SECONDS),"job missing");
            Thread stop=new Thread(scope::stop);
            stop.start();stop.join(1000);
            check(!stop.isAlive(),"stop blocked");
            expect(InterruptedException.class,()->task.await(500));
            check(done.get(),"external stop leaked job");
            expect(InterruptedException.class,()->scope.async(()->true));
        }
        try(WorkflowTasks next=new WorkflowTasks(()->true)){
            check(next.async(()->true).await(1000),"new run stopped");
        }
    }

    /** 支持抛出检查异常的测试动作。 */
    interface Action { /** 执行预期会失败的一步。 */ void run()throws Exception; }

    /** 检查原始异常类型，防止任务封装掩盖超时或中断。 */
    private static void expect(Class<? extends Exception> type,Action action)throws Exception{
        try{action.run();}
        catch(Exception e){if(type.isInstance(e))return;throw e;}
        throw new AssertionError("missing "+type);
    }

    /** 输入为断言和失败原因，失败时中止。 */
    private static void check(boolean condition,String reason){if(!condition)throw new AssertionError(reason);}
}
