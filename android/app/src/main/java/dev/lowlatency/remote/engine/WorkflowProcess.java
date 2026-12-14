package dev.lowlatency.remote.engine;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 一次流程直接启动的本地工具进程，随运行实例结束。按参数数组执行，不拼接命令行，
 * 不接收网页脚本或获取 Root。只管理持有的进程句柄，不按包名或进程名清理其他进程。
 */
public final class WorkflowProcess implements AutoCloseable {
    private final WorkflowTasks scope;
    private final Process process;

    /** 仅由 WorkflowTasks 启动并登记。丢弃标准流，防止工具等待输入或写满输出管道。 */
    WorkflowProcess(WorkflowTasks scope,String[] command)throws IOException{
        this.scope=scope;
        if(command.length==0 || !new File(command[0]).isAbsolute())
            throw new IllegalArgumentException("需要本地程序的绝对路径");
        File sink=new File(File.separatorChar=='\\'?"NUL":"/dev/null");
        process=new ProcessBuilder(command.clone()).redirectInput(sink).redirectOutput(sink)
            .redirectErrorStream(true).start();
    }

    /** 查询本次直接启动的进程是否仍在执行。 */
    public boolean isAlive(){return process.isAlive();}

    /** 在流程工作线程限时获取退出码，非零退出码由模块解释。超时、中断或撤销都会清理进程。 */
    public int await(long timeoutMs)throws InterruptedException,TimeoutException{
        scope.requireOwner();
        try{
            WorkflowTasks.Timer timer=scope.timer(timeoutMs);
            while(isAlive()){
                scope.check();
                process.waitFor(Math.min(timer.remaining(),100),TimeUnit.MILLISECONDS);
            }
            scope.check();
            timer.remaining();
            return process.exitValue();
        }finally{close();}
    }

    /** 停止请求直接送达目标句柄，调度线程不等待回收。 */
    void terminate(){
        if(process.isAlive())process.destroyForcibly();
    }

    /** 取消后确认子进程已经退出，允许重复调用，保留等待期间的中断。 */
    @Override public void close(){
        scope.requireOwner();
        terminate();
        boolean interrupted=false;
        while(process.isAlive()){
            try{process.waitFor();}
            catch(InterruptedException stop){interrupted=true;}
        }
        scope.release(this);
        if(interrupted)Thread.currentThread().interrupt();
    }
}
