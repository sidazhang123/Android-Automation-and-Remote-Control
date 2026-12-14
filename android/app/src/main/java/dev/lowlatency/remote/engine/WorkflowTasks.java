package dev.lowlatency.remote.engine;

import android.os.SystemClock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * 一次流程私有的子任务与单调时钟。流程工作线程提交并收取结果，子线程只做独立计算，
 * 不持有触点或屏幕源。等待、超时和退出均先停止使用借入的资源，再把控制权还给调用者。
 */
public final class WorkflowTasks implements AutoCloseable {
    private static final int LIMIT=16;
    private static final long POLL_MS=100;
    private final Thread owner=Thread.currentThread();
    private final BooleanSupplier allowed;
    private final Set<Task<?>> pending=new LinkedHashSet<>();
    // 与 pending 使用同一把锁，停止请求不会漏掉刚完成创建的进程。
    private final Set<WorkflowProcess> processes=new LinkedHashSet<>();
    private final ThreadPoolExecutor pool=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(LIMIT),r->new Thread(r,"automation-analysis"));
    private volatile boolean stopped;

    /** 由运行器在流程工作线程创建。首次提交前不启动额外线程。 */
    public WorkflowTasks(BooleanSupplier allowed){this.allowed=allowed;}

    /** 可抛出检查异常的条件，例如确认页面、文件或设备是否就绪。 */
    @FunctionalInterface
    public interface Condition {
        /** 只检查一次，返回 true 结束等待，异常直接向上传递。 */
        boolean ready() throws Exception;
    }

    /** 单调时钟预算。多步操作可传递剩余时间，避免每一步重新获得全部时长。 */
    public static final class Timer {
        private final long start=SystemClock.elapsedRealtime();
        private final long budget;
        /** 毫秒预算必须大于零，用差值计算以避免截止时刻溢出。 */
        private Timer(long ms){
            if(ms<=0)throw new IllegalArgumentException("超时时间须大于零");
            budget=ms;
        }
        /** 自创建后经过的毫秒数，到期后仍可读取。 */
        public long elapsedMs(){return SystemClock.elapsedRealtime()-start;}
        /** 剩余毫秒数，最小为零。 */
        public long remainingMs(){return Math.max(0,budget-elapsedMs());}
        /** 预算用尽即返回 true。 */
        public boolean expired(){return remainingMs()==0;}
        /** 把预算传给下一个步骤，到期即抛出超时异常。 */
        public long remaining() throws TimeoutException {
            long ms=remainingMs();
            if(ms==0)throw new TimeoutException("流程步骤超时");
            return ms;
        }
    }

    /** 开始独立计时，不安排系统闹钟或延长电源租约。 */
    public Timer timer(long timeoutMs){return new Timer(timeoutMs);}

    /** 父子线程均可检查，失去运行授权或收到中断就退出。 */
    void check() throws InterruptedException {
        if(stopped||Thread.currentThread().isInterrupted()||!allowed.getAsBoolean())
            throw new InterruptedException("流程已停止");
    }

    /** 分段等待非负毫秒数，零毫秒也检查停止状态。 */
    public void waitFor(long ms) throws InterruptedException {
        if(ms<0)throw new IllegalArgumentException("等待时间不能为负");
        check();
        if(ms==0)return;
        Timer timer=timer(ms);
        for(long left=ms;left>0;left=timer.remainingMs()){
            Thread.sleep(Math.min(left,POLL_MS));
            check();
        }
    }

    /** 立即检查一次，未满足时按毫秒间隔复查。条件计算也占用预算，耗时操作需自行响应取消。 */
    public void waitUntil(long timeoutMs,long intervalMs,Condition condition) throws Exception {
        if(intervalMs<=0)throw new IllegalArgumentException("轮询间隔须大于零");
        Timer timer=timer(timeoutMs);
        for(;;){
            check();
            timer.remaining();
            boolean ready=condition.ready();
            check();
            long left=timer.remaining();
            if(ready)return;
            waitFor(Math.min(intervalMs,left));
        }
    }

    /** 子任务不能在同一有限线程池中继续派生或等待任务，防止相互占用线程。 */
    void requireOwner(){
        if(Thread.currentThread()!=owner)throw new IllegalStateException("请在流程工作线程管理子任务");
    }

    /** 单个异步结果。可在等待前继续执行主流程，提前退出时用 try-with-resources 清理。 */
    public final class Task<T> implements AutoCloseable {
        private final FutureTask<T> future;
        private final CountDownLatch exited=new CountDownLatch(1);
        private final Runnable work;

        /** Future 被取消时用户代码可能仍在 finally 中，单独记录代码真正退出的时刻。 */
        private Task(Callable<T> operation,BlockingQueue<Task<T>> completed){
            Objects.requireNonNull(operation);
            future=new FutureTask<>(()->{
                check();
                T result=operation.call();
                check();
                return result;
            });
            work=()->{
                try{future.run();}
                finally{
                    exited.countDown();
                    if(completed!=null)completed.add(this);
                }
            };
        }

        /** 结果已经就绪或任务已经退出时返回 true，不阻塞。 */
        public boolean isDone(){return exited.getCount()==0;}

        /** 最多等待给定毫秒数，异常保留原始类型。超时或停止时先中断并回收任务。 */
        public T await(long timeoutMs)throws Exception{
            requireOwner();
            try{
                Timer timer=timer(timeoutMs);
                while(!isDone()){
                    check();
                    exited.await(Math.min(POLL_MS,timer.remaining()),TimeUnit.MILLISECONDS);
                }
                check();
                timer.remaining();
                return result();
            }finally{close();}
        }

        /** 只在退出信号后调用。保留原异常，便于流程分别处理超时、取消和业务错误。 */
        private T result()throws Exception{
            try{return future.get();}
            catch(ExecutionException e){
                Throwable cause=e.getCause();
                if(cause instanceof Exception)throw (Exception)cause;
                if(cause instanceof Error)throw (Error)cause;
                throw new IllegalStateException(cause);
            }
        }

        /** 发出非阻塞取消。排队任务直接移除，已经启动的任务由执行线程通知退出。 */
        private void interrupt(){
            future.cancel(true);
            if(pool.remove(work))exited.countDown();
        }

        /** 主流程主动取消并等到用户代码退出，之后可以安全回收其读取的位图。 */
        public void cancel(){close();}

        /** 可重复关闭。即使流程已被中断也要等子任务交还资源，随后恢复中断标记。 */
        @Override public void close(){
            requireOwner();
            interrupt();
            boolean interrupted=false;
            while(!isDone()){
                try{exited.await();}
                catch(InterruptedException e){interrupted=true;}
            }
            synchronized(pending){pending.remove(this);}
            if(interrupted)Thread.currentThread().interrupt();
        }
    }

    /** 提交独立计算，最多两个同时运行。异步结果要由流程工作线程 await 或关闭。 */
    public <T> Task<T> async(Callable<T> operation)throws InterruptedException{
        return submit(operation,null);
    }

    /** 与外部停止互斥登记，关闭后不再接纳任务。限制未回收结果数，避免队列积压截图。 */
    private <T> Task<T> submit(Callable<T> operation,BlockingQueue<Task<T>> completed)throws InterruptedException{
        requireOwner();
        check();
        synchronized(pending){
            if(stopped)throw new InterruptedException("流程已停止");
            if(pending.size()>=LIMIT)throw new IllegalStateException("请先收取已有的异步结果");
            Task<T> task=new Task<>(operation,completed);
            pool.execute(task.work);
            pending.add(task);
            return task;
        }
    }

    /** 同组共享一个超时预算。按完成顺序检查异常，按提交顺序返回结果，失败时取消其余分支。 */
    @SafeVarargs
    public final <T> List<T> parallel(long timeoutMs,Callable<T>... operations)throws Exception{
        requireOwner();
        Timer timer=timer(timeoutMs);
        if(operations.length<1||operations.length>LIMIT)throw new IllegalArgumentException("并行任务数须为 1 至 16");
        BlockingQueue<Task<T>> completed=new ArrayBlockingQueue<>(operations.length);
        List<Task<T>> tasks=new ArrayList<>(operations.length);
        try{
            for(Callable<T> operation:operations)tasks.add(submit(operation,completed));
            int left=tasks.size();
            while(left>0){
                check();
                Task<T> done=completed.poll(Math.min(timer.remaining(),POLL_MS),TimeUnit.MILLISECONDS);
                if(done!=null){done.result();left--;}
            }
            check();
            timer.remaining();
            List<T> results=new ArrayList<>(tasks.size());
            for(Task<T> task:tasks)results.add(task.result());
            return results;
        }finally{
            // 先向整组发出停止，再逐个等待，避免被前面的慢任务阻塞撤销。
            for(Task<T> task:tasks)task.interrupt();
            for(Task<T> task:tasks)task.close();
        }
    }

    /**
     * 在模块工作线程启动本地工具，立即返回句柄。程序路径及参数由本机 Java 模块确定，
     * 适用于直接运行并自行退出的工具，不启动会自行脱离或派生后台服务的程序。
     */
    public WorkflowProcess startProcess(String... command)throws java.io.IOException,InterruptedException{
        requireOwner();
        check();
        if(processes.size()>=LIMIT)throw new IllegalStateException("请先回收已有的子进程");
        // 进程创建不占用停止锁。若此时恰好被停止，立即回收，不把失效的句柄交给模块。
        WorkflowProcess child=new WorkflowProcess(this,command);
        try{
            synchronized(pending){
                if(stopped)throw new InterruptedException("流程已停止");
                processes.add(child);
            }
            check();
            return child;
        }catch(InterruptedException|RuntimeException e){
            child.close();
            throw e;
        }
    }

    /** 只在确认进程退出后才解除所属运行实例的登记。 */
    void release(WorkflowProcess process){
        synchronized(pending){processes.remove(process);}
    }

    /** 外部停止或看门狗调用，不在调度线程上等待用户代码。 */
    public void stop(){
        synchronized(pending){
            stopped=true;
            for(WorkflowProcess child:processes)child.terminate();
            for(Task<?> task:pending)task.interrupt();
        }
    }

    /** 由流程工作线程在屏幕源释放、报告终态之前统一清理，包括模块遗忘收取的任务。 */
    @Override public void close(){
        requireOwner();
        stop();
        pool.shutdown();
        for(WorkflowProcess child:new ArrayList<>(processes))child.close();
        for(Task<?> task:new ArrayList<>(pending))task.close();
        // 退出信号表示用户代码已返回，线程池终止后才把运行实例交还给调度器。
        boolean interrupted=false;
        while(!pool.isTerminated()){
            try{pool.awaitTermination(1,TimeUnit.SECONDS);}
            catch(InterruptedException e){interrupted=true;}
        }
        if(interrupted)Thread.currentThread().interrupt();
    }
}
