"""编译真实流程执行器和任务域，隔离 Android 服务、镜像和报告端，验证资源回收顺序。"""
from pathlib import Path
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
SRC = HERE.parents[1] / "app/src/main/java/dev/lowlatency/remote"
STUBS = {
    "android/app/KeyguardManager.java": """package android.app;
        public class KeyguardManager {public boolean isKeyguardLocked(){return false;}}""",
    "android/os/SystemClock.java": """package android.os;
        public class SystemClock {
            public static long elapsedRealtime(){return System.nanoTime()/1000000;}
            public static long uptimeMillis(){return elapsedRealtime();}
        }""",
    "android/os/Handler.java": """package android.os;
        public class Handler {public Handler(Looper l){} public void post(Runnable r){r.run();}}""",
    "android/os/Looper.java": """package android.os;
        public class Looper {public static Looper getMainLooper(){return null;}}""",
    "android/os/PowerManager.java": """package android.os;
        public class PowerManager {
            public static final int SCREEN_DIM_WAKE_LOCK=1;
            public boolean isInteractive(){return true;}
            public WakeLock newWakeLock(int flag,String tag){return new WakeLock();}
            public static class WakeLock {
                public static boolean held;
                public void acquire(long timeout){held=true;}
                public boolean isHeld(){return held;}
                public void release(){held=false;}
            }
        }""",
    "android/widget/Toast.java": """package android.widget;
        public class Toast {
            public static final int LENGTH_SHORT=0;
            public static Toast makeText(Object c,String m,int duration){return new Toast();}
            public void show(){}
        }"""
}


def run():
    """通过独立 JVM 启动临时测试进程，测试本身超时须失败退出。"""
    with tempfile.TemporaryDirectory() as folder:
        files = [HERE / "AutomationRunnerTest.java"]
        for name, source in STUBS.items():
            path = Path(folder) / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(source, encoding="utf-8")
            files.append(path)
        files.extend(SRC / (name + ".java") for name in (
            "AutomationRunner", "AutomationModule", "AutomationResult", "WorkflowTasks", "WorkflowProcess"))
        subprocess.run(["javac", "-encoding", "UTF-8", "--release", "8", "-d", folder, *map(str, files)], check=True)
        subprocess.run(["java", "-cp", folder, "dev.lowlatency.remote.AutomationRunnerTest"],
                       timeout=25, check=True)


if __name__ == "__main__":
    run()
