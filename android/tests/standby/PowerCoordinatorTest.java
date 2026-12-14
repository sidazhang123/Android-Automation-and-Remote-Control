package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.AutomationAlarm;
import dev.lowlatency.remote.control.AgentService;

import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 验证在线窗口、精确任务、自动化及人工会话的组合。使用虚拟开机时钟，不操作真机。 */
public final class PowerCoordinatorTest {
    private static final AgentService service=new AgentService();
    private static final PowerCoordinator power=new PowerCoordinator(service);
    private static int checks;
    /** 失败时打印所在场景说明。 */
    private static void check(boolean result,String message){
        if(!result)throw new AssertionError(message);
        checks++;
    }
    /** 推进时间，等待真实调度线程完成本轮检查。 */
    private static void tick(long now)throws Exception {
        SystemClock.now=now;
        service.evaluated=new CountDownLatch(1);
        power.refresh();
        await();
    }
    /** 使用回调确认调度已完成，避免依赖操作系统线程延时。 */
    private static void await()throws Exception {
        check(service.evaluated.await(2,TimeUnit.SECONDS),"clock did not finish");
    }
    /** 结束当前合成任务，检查是否还需要在线。 */
    private static void finish()throws Exception{
        service.evaluated=new CountDownLatch(1);
        AutomationRunner.complete.run();
        await();
    }
    /** 在同一轮服务内模拟多种交替场景以及停止和过期保护。 */
    public static void main(String[] args)throws Exception{
        try {
            tick(100);
            check(!power.maySleep(false,true)&&power.maySleep(false,false),"ordinary grace");
            check(PowerManager.WakeLock.held==0,"no idle lock");
            AutomationScheduler.on=true;
            AutomationScheduler.boot=577000;
            tick(300000);
            check(!power.maySleep(false,false)&&AutomationAlarm.due==577000,"exact boot after 5m");
            check(PowerManager.WakeLock.held==1,"one cpu lock");
            tick(576999);
            check(!power.executing(),"never execute early");
            AutomationScheduler.ready=true;
            AutomationScheduler.boot=0;
            tick(577000);
            check(power.executing()&&!power.maySleep(false,false),"execute at selected second");
            // 前序已经确认业务成功，后继虽入队，仍需等前序释放镜像和子任务。
            AutomationScheduler.ready=true;
            tick(577001);
            check(power.executing()&&AutomationScheduler.ready,"do not claim until cleanup completes");
            finish();
            check(power.executing()&&!AutomationScheduler.ready,"claim follower once cleanup completes");
            finish();
            check(power.maySleep(false,false),"no new five-minute window");
            AutomationScheduler.ready=true;
            tick(600000);
            finish();
            check(!power.maySleep(false,true),"keep remaining ordinary window");
            AutomationScheduler.boot=1080000;
            AutomationScheduler.ready=true;
            tick(630000);
            finish();
            check(!power.maySleep(false,false)&&AutomationAlarm.due==1080000,"hold until last boot");
            AutomationScheduler.boot=0;AutomationScheduler.ordinary=1300000;
            tick(1100000);
            check(power.maySleep(false,false)&&AutomationAlarm.due==0,"daily and delayed jobs add no wakeup");
            AutomationScheduler.ready=true;
            service.canRun=false;
            tick(1300000);
            check(power.maySleep(false,false)&&!power.executing(),"secure lock defers work");
            service.canRun=true;
            tick(1310000);
            check(power.executing()&&!power.maySleep(true,false),"parallel remote session");
            finish();
            check(!power.maySleep(true,false)&&!power.maySleep(false,true)&&power.maySleep(false,false),"manual and grace remain");
            service.evaluated=new CountDownLatch(1);
            power.pull();
            await();
            check(power.executing(),"web command received");
            service.evaluated=new CountDownLatch(1);
            power.stop("unrelated");
            await();
            check(!AutomationRunner.cancelled,"stale stop must not cancel");
            service.evaluated=new CountDownLatch(1);
            power.stop("current");
            check(AutomationRunner.cancelled,"cancel before command receipt");
            await();
            check(AutomationRunner.cancelled,"stop active job");
            finish();
            check(power.maySleep(false,false)&&PowerManager.WakeLock.held==0,"release after cancellation");
            System.out.println(checks+" automation power checks passed");
        } finally {power.close();}
    }
}
