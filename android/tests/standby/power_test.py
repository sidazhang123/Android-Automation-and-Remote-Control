"""在临时目录运行生产电源协调器，网络、执行器和 Android 系统由最小替身提供。"""
from pathlib import Path
import tempfile
import subprocess

HERE = Path(__file__).resolve().parent
SRC = HERE.parents[1] / "app/src/main/java/dev/lowlatency/remote"
FIXTURES = {
    "android/os/SystemClock.java": """package android.os;
        public class SystemClock {
            public static long now;
            public static long elapsedRealtime(){return now;}
        }""",
    "android/util/Log.java": """package android.util;
        public class Log {public static int e(String t,String m){throw new AssertionError(m);}}""",
    "android/os/PowerManager.java": """package android.os;
        public class PowerManager {
            public static final int PARTIAL_WAKE_LOCK=1;
            public WakeLock newWakeLock(int flag,String name){return new WakeLock();}
            public static class WakeLock {
                public static volatile int held;
                public void setReferenceCounted(boolean value){if(value)throw new AssertionError();}
                public void acquire(long timeout){if(timeout<=0)throw new AssertionError();held=1;}
                public boolean isHeld(){return held==1;}
                public void release(){held=0;}
            }
        }""",
    "AgentService.java": """package dev.lowlatency.remote.control;
        import java.util.concurrent.CountDownLatch;
        public class AgentService {
            public volatile CountDownLatch evaluated; public boolean canRun=true;
            public static boolean allowed(AgentService s){return true;}
            public boolean automationAllowed(){return canRun;}
            public void automationEvaluated(){evaluated.countDown();}
            public android.os.PowerManager getSystemService(Class<?> type){return new android.os.PowerManager();}
        }""",
    "AutomationAlarm.java": """package dev.lowlatency.remote;
        import dev.lowlatency.remote.control.AgentService;
        public class AutomationAlarm {
            public static long due;
            public static void schedule(AgentService s,long at,boolean force){due=at;}
        }""",
    "Fixtures.java": """package dev.lowlatency.remote.automation;
        import dev.lowlatency.remote.control.AgentService;
        class AutomationRunner {
            static Runnable complete;
            static boolean cancelled;
            AutomationRunner(AgentService s,AutomationScheduler.Job job,Runnable done){complete=done;cancelled=false;}
            boolean cancel(String run){return cancelled=run==null||run.equals("current");}
            void start(java.util.concurrent.ScheduledExecutorService clock){}
        }
        class AutomationScheduler {
            static class Job {}
            static long boot,ordinary;
            static volatile boolean on,ready;
            static void check(AgentService s){}
            static boolean enabled(AgentService s){return on;}
            static long nextBoot(AgentService s){return boot;}
            static long nextCheck(AgentService s){return ordinary;}
            static boolean hasReady(AgentService s){return ready;}
            static void cancelQueued(AgentService s,String id){}
            static Job claim(AgentService s){ready=false;return new Job();}
        }
        class AutomationSync {
            static void pull(AgentService s){
                if(android.os.PowerManager.WakeLock.held!=1)throw new AssertionError("pull without CPU lock");
                AutomationScheduler.ready=true;
            }
        }"""
}

def main():
    """使用装好的 JDK，编译输出随临时目录清理。"""
    with tempfile.TemporaryDirectory() as folder:
        scratch = Path(folder)
        for name, code in FIXTURES.items():
            path = scratch / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(code, encoding="utf-8")
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", folder, *scratch.rglob("*.java"),
                        SRC/"automation/PowerCoordinator.java", HERE/"PowerCoordinatorTest.java"], check=True)
        subprocess.run(["java", "-cp", folder, "dev.lowlatency.remote.automation.PowerCoordinatorTest"], check=True)

if __name__ == "__main__":
    main()
