"""编译真实流程执行器和任务域，隔离 Android 服务、镜像和报告端，验证资源回收顺序。"""
from pathlib import Path
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
SRC = HERE.parents[1] / "app/src/main/java/dev/lowlatency/remote"
STUBS = {
    "android/content/Context.java": """package android.content;
        public class Context {
            public Context getApplicationContext(){return this;}
            public Object getResources(){return null;}
        }""",
    "AgentService.java": """package dev.lowlatency.remote.control;
        public final class AgentService extends android.content.Context {
            public boolean automationAllowed(){return true;}
            public boolean automationMaySleep(){return false;}
            public void restoreAutomationScreen(long stamp){}
            public <T> T getSystemService(Class<T> type){
                return type.cast(type==android.os.PowerManager.class?new android.os.PowerManager():new android.app.KeyguardManager());
            }
        }""",
    "OwnerScreen.java": """package dev.lowlatency.remote.control;
        public final class OwnerScreen {public static boolean prepare(AgentService s){return true;}}""",
    "WakeGate.java": """package dev.lowlatency.remote.device;
        import dev.lowlatency.remote.control.AgentService;
        public final class WakeGate {public static void prepareAutomation(AgentService s){}}""",
    "IPrivilegedOps.java": """package dev.lowlatency.remote;
        public interface IPrivilegedOps {int foreground(String name)throws android.os.RemoteException;}""",
    "RootBridge.java": """package dev.lowlatency.remote.device;
        import dev.lowlatency.remote.IPrivilegedOps;
        public final class RootBridge {
            public static IPrivilegedOps ops;
            public static IPrivilegedOps connected(){return ops;}
            public static class Lease {public void release(boolean keep){}}
            public static Lease retain(boolean reconnect){return new Lease();}
        }""",
    "ImageInspector.java": """package dev.lowlatency.remote.device;
        public final class ImageInspector {}""",
    "ScreenController.java": """package dev.lowlatency.remote.device;
        import dev.lowlatency.remote.automation.AutomationRunnerTest;
        public final class ScreenController implements AutoCloseable {
            public ScreenController(android.content.Context service,java.util.function.BooleanSupplier allowed){}
            public void open(){}
            public ImageInspector vision(){return null;}
            public long lastInputAt(){return 0;}
            public void close(){AutomationRunnerTest.onScreenClosed();}
        }""",
    "android/os/RemoteException.java": """package android.os;
        public class RemoteException extends Exception {}""",
    "android/graphics/Bitmap.java": """package android.graphics;
        public class Bitmap {
            public enum CompressFormat { JPEG }
            public int getWidth(){return 1;}
            public int getHeight(){return 1;}
            public static Bitmap createScaledBitmap(Bitmap b,int w,int h,boolean f){return b;}
            public boolean compress(CompressFormat f,int q,java.io.OutputStream out){return true;}
            public void recycle(){}
        }""",
    "android/graphics/BitmapFactory.java": """package android.graphics;
        public class BitmapFactory {
            public static class Options {
                public boolean inScaled,inJustDecodeBounds;
                public int outWidth,outHeight;
                public String outMimeType;
            }
            public static Bitmap decodeResource(Object r,int id,Options o){return new Bitmap();}
            public static Bitmap decodeByteArray(byte[] image,int offset,int size,Options bounds){
                if(!bounds.inJustDecodeBounds)throw new AssertionError("校验图片只需读取尺寸");
                try (javax.imageio.stream.ImageInputStream stream=javax.imageio.ImageIO.createImageInputStream(
                    new java.io.ByteArrayInputStream(image, offset, size))) {
                    java.util.Iterator<javax.imageio.ImageReader> readers=javax.imageio.ImageIO.getImageReaders(stream);
                    if(readers.hasNext()){
                        javax.imageio.ImageReader reader=readers.next();
                        try {
                            reader.setInput(stream);
                            bounds.outMimeType="image/"+reader.getFormatName().toLowerCase(java.util.Locale.ROOT);
                            bounds.outWidth=reader.getWidth(0);
                            bounds.outHeight=reader.getHeight(0);
                        } finally {reader.dispose();}
                    }
                    return null;
                } catch(java.io.IOException error){throw new AssertionError(error);}
            }
        }""",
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
        files.append(SRC / "automation/AutomationRunner.java")
        files.extend(SRC / "engine" / (name + ".java") for name in (
            "AutomationContext", "AutomationModule", "AutomationResult", "WorkflowTasks", "WorkflowProcess"))
        subprocess.run(["javac", "-encoding", "UTF-8", "--release", "8", "-d", folder, *map(str, files)], check=True)
        subprocess.run(["java", "-cp", folder, "dev.lowlatency.remote.automation.AutomationRunnerTest"],
                       timeout=25, check=True)


if __name__ == "__main__":
    run()
