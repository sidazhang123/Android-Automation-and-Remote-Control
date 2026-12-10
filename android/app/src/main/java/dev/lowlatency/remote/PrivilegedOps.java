package dev.lowlatency.remote;

import android.app.ActivityManager;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.IBinder;
import android.view.Display;
import android.view.Surface;
import com.topjohnwu.superuser.ipc.RootService;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Local, caller-checked Binder. There is no network listener or shell command dispatcher. */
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
        if (token != null) try { compositor("destroyDisplay", new Class<?>[]{IBinder.class}, token); }
        catch (ReflectiveOperationException ignored) {} catch (Exception ignored) {}
    }
    private final IPrivilegedOps.Stub api = new IPrivilegedOps.Stub() {
        @Override public boolean showWakeActivity() {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try {
                Process p = new ProcessBuilder("/system/bin/am","start","--user",
                    Integer.toString(getApplicationInfo().uid / 100000),"-n",
                    getPackageName()+"/"+WakeActivity.class.getName()).redirectErrorStream(true).start();
                try { return p.waitFor(3,TimeUnit.SECONDS) && p.exitValue()==0; }
                finally { p.destroy(); }
            } catch (Exception ex) { return false; }
            finally { Binder.restoreCallingIdentity(calling); }
        }
        @Override public synchronized boolean mirror(Surface destination, int width, int height) {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try {
                if (destination == null || !destination.isValid() || width < 2 || height < 2 || width > 4096 || height > 4096) return false;
                touch.reset();
                closeDisplay();
                Point size = dimensions();
                int layer = (int)Display.class.getMethod("getLayerStack").invoke(display());
                displayToken = (IBinder)compositor("createDisplay", new Class<?>[]{String.class, boolean.class}, "Remote Control", false);
                if (displayToken == null) return false;
                compositor("openTransaction", NO_ARGS);
                try {
                    compositor("setDisplaySurface", new Class<?>[]{IBinder.class,Surface.class}, displayToken,destination);
                    compositor("setDisplayProjection", new Class<?>[]{IBinder.class,int.class,Rect.class,Rect.class},
                        displayToken,0,new Rect(0,0,size.x,size.y),new Rect(0,0,width,height));
                    compositor("setDisplayLayerStack", new Class<?>[]{IBinder.class,int.class},displayToken,layer);
                } finally { compositor("closeTransaction", NO_ARGS); }
                return true;
            } catch (Exception ex) {
                closeDisplay();
                return false;
            } finally {
                if (destination != null) destination.release();
                Binder.restoreCallingIdentity(calling);
            }
        }
        @Override public synchronized void stopMirror() {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try { closeDisplay(); } finally { Binder.restoreCallingIdentity(calling); }
        }
        @Override public synchronized void resetInput() {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            try { touch.reset(); } finally { Binder.restoreCallingIdentity(calling); }
        }
        @Override public synchronized String perform(String json) {
            verifyCaller();
            long calling = Binder.clearCallingIdentity();
            JSONObject response = new JSONObject();
            try {
                if (json == null || json.length() > 16384) throw new IllegalArgumentException("Invalid command length");
                JSONObject request = new JSONObject(json);
                response.put("type","result").put("id",request.optString("id"));
                switch (request.getString("type")) {
                    case "touch": touch.update(request, dimensions()); break;
                    case "key": touch.key(request.getString("key")); break;
                    case "text": touch.text(request.getString("text")); break;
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
