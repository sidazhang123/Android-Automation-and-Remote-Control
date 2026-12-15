package dev.lowlatency.remote.device;

import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.TestActivity;

import android.app.ActivityManager;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.Surface;
import com.topjohnwu.superuser.ipc.RootService;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.io.BufferedReader;
import java.io.InputStreamReader;

/** 仅允许本机主进程调用。全机共用一个镜像与一组物理触点，调用方按会话编号撤回各自的输入。 */
public final class PrivilegedOps extends RootService {
    private final TouchInput touch = new TouchInput();
    private IBinder displayToken;
    private static final Class<?>[] NO_ARGS = {};
    private Object compositor(String method, Class<?>[] types, Object... args) throws Exception {
        return Class.forName("android.view.SurfaceControl").getMethod(method, types).invoke(null, args);
    }
    private Display display() {
        return ((DisplayManager)getSystemService(DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
    }
    @SuppressWarnings("deprecation")
    private Point dimensions() {
        Point size = new Point();
        display().getRealSize(size);
        return size;
    }
    private void verifyCaller() {
        if (Binder.getCallingUid() != getApplicationInfo().uid)
            throw new SecurityException("Requires the paired local controller process");
    }
    private void closeDisplay() {
        IBinder token = displayToken;
        displayToken = null;
        destroyDisplay(token);
    }
    private void destroyDisplay(IBinder token) {
        if (token != null) try { compositor("destroyDisplay", new Class<?>[]{IBinder.class}, token); }
        catch (ReflectiveOperationException ignored) {} catch (Exception ignored) {}
    }
    private final IPrivilegedOps.Stub api = new IPrivilegedOps.Stub() {
        @Override public boolean isRootProcess() {
            verifyCaller();
            return android.os.Process.myUid() == 0;
        }
        /** 只核对栈顶任务所属包。切换中没有顶部活动或系统查询失败均返回未知，不向调用方泄露其他应用。 */
        @SuppressWarnings("deprecation")
        @Override public int foreground(String packageName) {
            verifyCaller();
            if (packageName == null || packageName.isEmpty()) return -1;
            long calling = Binder.clearCallingIdentity();
            try {
                List<ActivityManager.RunningTaskInfo> tasks = getSystemService(ActivityManager.class).getRunningTasks(1);
                if (tasks == null || tasks.isEmpty()) return -1;
                ActivityManager.RunningTaskInfo top = tasks.get(0);
                if (top == null || !top.isRunning || top.topActivity == null) return -1;
                return packageName.equals(top.topActivity.getPackageName()) ? 1 : 0;
            } catch (RuntimeException unavailable) { return -1; }
            finally { Binder.restoreCallingIdentity(calling); }
        }
        @Override public long lastUserActivity() {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try {
                Process process = new ProcessBuilder("/system/bin/dumpsys", "-t", "2", "power")
                    .redirectErrorStream(true).start();
                try (BufferedReader lines = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    long latest = ScreenStandby.lastUserActivity(lines);
                    return process.waitFor(1, TimeUnit.SECONDS) && process.exitValue() == 0 ? latest : -1;
                } finally { process.destroy(); }
            } catch (Exception unavailable) { return -1; }
            finally { Binder.restoreCallingIdentity(calling); }
        }
        @Override public boolean sleepAndLock() {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try {
                PowerManager power = getSystemService(PowerManager.class);
                // Sleep is idempotent, including when the owner already pressed the power button.
                try {
                    PowerManager.class.getMethod("goToSleep", long.class).invoke(power, SystemClock.uptimeMillis());
                } catch (ReflectiveOperationException unavailable) {
                    Process key = new ProcessBuilder("/system/bin/input", "keyevent", "KEYCODE_SLEEP").start();
                    try { if (!key.waitFor(2, TimeUnit.SECONDS) || key.exitValue() != 0) return false; }
                    finally { key.destroy(); }
                }
                Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
                Class.forName("android.view.IWindowManager").getMethod("lockNow", Bundle.class)
                    .invoke(wm, new Object[]{null});
                return true;
            } catch (Exception unavailable) { return false; }
            finally { Binder.restoreCallingIdentity(calling); }
        }
        /** 仅接受本应用的请求，不接收热点参数或外部命令。 */
        @Override public int ensureHotspot() {
            verifyCaller();
            if (android.os.Process.myUid() != 0) return HotspotControl.FAILED;
            long calling = Binder.clearCallingIdentity();
            try { return HotspotControl.ensure(PrivilegedOps.this); }
            finally { Binder.restoreCallingIdentity(calling); }
        }
        @Override public boolean requestShutdown() {
            verifyCaller();
            if (android.os.Process.myUid() != 0) return false;
            long calling = Binder.clearCallingIdentity();
            try {
                PowerManager power = getSystemService(PowerManager.class);
                // The paired controller confirms before sending. Let Android run its orderly shutdown.
                PowerManager.class.getMethod("shutdown", boolean.class, String.class, boolean.class)
                    .invoke(power, false, "userrequested", false);
                return true;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return false;
            } finally {
                Binder.restoreCallingIdentity(calling);
            }
        }
        /** 唤醒时只允许启动本包唤醒窗口。 */
        @Override public boolean showWakeActivity() { return showLocal(WakeActivity.class); }
        /** 自动化演示只启动本包非导出的测试画面。 */
        @Override public boolean showTestActivity() { return showLocal(TestActivity.class); }
        /** 类名由本机固定调用点提供，超时或系统拒绝时返回 false。 */
        private boolean showLocal(Class<?> activity) {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try {
                Process p = new ProcessBuilder("/system/bin/am","start","--user",
                    Integer.toString(getApplicationInfo().uid / 100000),"-n",
                    getPackageName()+"/"+activity.getName()).redirectErrorStream(true).start();
                try { return p.waitFor(3,TimeUnit.SECONDS) && p.exitValue()==0; }
                finally { p.destroy(); }
            } catch (Exception ex) { return false; }
            finally { Binder.restoreCallingIdentity(calling); }
        }
        @Override public synchronized boolean mirror(Surface destination, int width, int height) {
            verifyCaller();
            return configureMirror(destination,width,height);
        }
        /** 新表面准备成功后才替换镜像。画质或订阅者变化不会中断其他用户的触点。 */
        private boolean configureMirror(Surface destination, int width, int height) {
            long calling = Binder.clearCallingIdentity();
            IBinder next = null;
            try {
                if (destination == null || !destination.isValid() || width < 2 || height < 2 || width > 4096 || height > 4096) return false;
                Point size = dimensions();
                touch.geometry(size, display().getRotation());
                int layer = (int)Display.class.getMethod("getLayerStack").invoke(display());
                next = (IBinder)compositor("createDisplay", new Class<?>[]{String.class, boolean.class}, "Remote Control", false);
                if (next == null) return false;
                compositor("openTransaction", NO_ARGS);
                try {
                    compositor("setDisplaySurface", new Class<?>[]{IBinder.class,Surface.class}, next,destination);
                    compositor("setDisplayProjection", new Class<?>[]{IBinder.class,int.class,Rect.class,Rect.class},
                        next,0,new Rect(0,0,size.x,size.y),new Rect(0,0,width,height));
                    compositor("setDisplayLayerStack", new Class<?>[]{IBinder.class,int.class},next,layer);
                } finally { compositor("closeTransaction", NO_ARGS); }
                destroyDisplay(displayToken);
                displayToken = next;
                return true;
            } catch (Exception ex) {
                destroyDisplay(next);
                return false;
            } finally {
                if (destination != null) destination.release();
                Binder.restoreCallingIdentity(calling);
            }
        }
        @Override public synchronized boolean refreshMirrorIfIdle(Surface destination, int width, int height) {
            verifyCaller();
            if (touch.hasActiveContacts()) {
                if (destination != null) destination.release();
                return false;
            }
            return configureMirror(destination, width, height);
        }
        @Override public synchronized void stopMirror() {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try { closeDisplay(); } finally { Binder.restoreCallingIdentity(calling); }
        }
        /** 只释放指定会话留下的触点。 */
        @Override public synchronized void resetInput(int owner) {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try { touch.cancel(owner); } finally { Binder.restoreCallingIdentity(calling); }
        }
        /** owner 独立于浏览器提供的 JSON 传入，页面无法指定其他会话的触点。 */
        @Override public String perform(int owner, String json) {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            JSONObject response = new JSONObject();
            try {
                if (json == null || json.length() > 16384) throw new IllegalArgumentException("Invalid command length");
                JSONObject request = new JSONObject(json);
                response.put("type","result").put("id",request.optString("id"));
                switch (request.getString("type")) {
                    case "touch":
                        synchronized (this) { touch.update(owner, request, dimensions(), display().getRotation()); }
                        break;
                    case "key": touch.key(request.getString("key")); break;
                    case "text":
                        if (!touch.text(request.getString("text")))
                            return response.put("ok",false).put("code","text_not_mappable").toString();
                        break;
                    case "apps": response.put("type","apps").put("items",apps()); break;
                    case "app": manage(request.getString("action"), request.getString("packageName")); break;
                    default: throw new IllegalArgumentException("Unsupported command");
                }
                response.put("ok",true);
            } catch (Exception ex) {
                try {
                    String detail = ex instanceof IllegalArgumentException || ex instanceof IllegalStateException ? ex.getMessage() : "Android did not permit this operation";
                    response.put("type","result").put("ok",false).put("message",detail);
                } catch (org.json.JSONException ignored) {}
            } finally { Binder.restoreCallingIdentity(calling); }
            return response.toString();
        }
    };
    @Override public IBinder onBind(Intent intent) { return api; }
    @Override public void onDestroy() { synchronized (api) { touch.reset(); closeDisplay(); } super.onDestroy(); }

    private JSONArray apps() throws Exception {
        PackageManager pm = getPackageManager();
        ActivityManager am = (ActivityManager)getSystemService(ACTIVITY_SERVICE);
        Map<String,String> state = new HashMap<>();
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs != null) for (ActivityManager.RunningAppProcessInfo p : procs) {
            if (p.pkgList == null) continue;
            for (String pkg : p.pkgList) {
                if (p.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) state.put(pkg,"foreground");
                else if (!state.containsKey(pkg)) state.put(pkg,"running");
            }
        }
        JSONArray array = new JSONArray();
        for (ApplicationInfo app : pm.getInstalledApplications(0)) {
            array.put(new JSONObject().put("packageName",app.packageName).put("label",String.valueOf(app.loadLabel(pm)))
                .put("state",state.getOrDefault(app.packageName,"unobserved")));
        }
        return array;
    }
    @SuppressWarnings("deprecation")
    private void manage(String action, String pkg) throws Exception {
        if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+") || pkg.equals(getPackageName()))
            throw new IllegalArgumentException("Invalid application target");
        PackageManager pm = getPackageManager();
        ApplicationInfo target = pm.getApplicationInfo(pkg, 0);
        Intent launch = pm.getLaunchIntentForPackage(pkg);
        if (launch == null || launch.getComponent() == null) throw new IllegalArgumentException("Application has no user-launchable task");
        if ("close".equals(action)) {
            ActivityManager am = (ActivityManager)getSystemService(ACTIVITY_SERVICE);
            Object service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            boolean removed = false;
            for (ActivityManager.RunningTaskInfo task : am.getRunningTasks(150)) {
                if (task.baseActivity != null && pkg.equals(task.baseActivity.getPackageName())) {
                    removed |= (boolean)Class.forName("android.app.IActivityTaskManager").getMethod("removeTask",int.class).invoke(service,task.id);
                }
            }
            if (!removed) throw new IllegalArgumentException("No removable task");
            return;
        }
        String user = Integer.toString(target.uid / 100000);
        ProcessBuilder command;
        if ("launch".equals(action)) command = new ProcessBuilder("/system/bin/am","start","--user",user,"-n",launch.getComponent().flattenToString());
        else if ("forceStop".equals(action)) {
            if (target.uid % 100000 < 10000 || (target.flags & ApplicationInfo.FLAG_PERSISTENT) != 0)
                throw new IllegalArgumentException("Protected system component");
            command = new ProcessBuilder("/system/bin/am","force-stop","--user",user,pkg);
        } else throw new IllegalArgumentException("Unknown application action");
        Process child = command.redirectErrorStream(true).start();
        try {
            if (!child.waitFor(5,TimeUnit.SECONDS) || child.exitValue() != 0) throw new IllegalStateException("Application operation failed");
        } finally { child.destroy(); }
    }
}
