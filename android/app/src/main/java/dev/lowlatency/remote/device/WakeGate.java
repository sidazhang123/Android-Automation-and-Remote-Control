package dev.lowlatency.remote.device;

import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.common.Json;
import dev.lowlatency.remote.common.Store;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 仅由已授权远控及已启用的本机自动化调用。两者共享一次串行的唤屏准备。 */
public final class WakeGate {
    private WakeGate() {}
    private static final AtomicInteger counter = new AtomicInteger();
    static final class Request {
        final Context app;
        final boolean automation;
        final boolean diagnostic;
        final int attempt = counter.incrementAndGet();
        final long deadline = SystemClock.elapsedRealtime() + 18_000;
        final CountDownLatch closed = new CountDownLatch(1);
        volatile boolean visible;
        volatile boolean dismissRequested;
        volatile String callback = "none";
        volatile String result = "wake_timeout";
        Request(Context context,boolean automation) {
            this.automation=automation;
            app=context.getApplicationContext();
            diagnostic=Store.diagnosticsEnabled(app);
        }
        void trace(String event, String outcome) {
            if(!diagnostic)return;
            KeyguardManager lock=app.getSystemService(KeyguardManager.class);
            Log.i("RemoteWake",Json.of("event",event,"attempt",attempt,
                "interactive",app.getSystemService(PowerManager.class).isInteractive(),
                "keyguardLocked",lock.isKeyguardLocked(),"deviceSecure",lock.isDeviceSecure(),
                "dismissRequested",dismissRequested,"callback",callback,"outcome",outcome).toString());
        }
        synchronized void finish(String value) {
            if (closed.getCount() == 0) return;
            result = value;
            closed.countDown();
        }
        long remaining() { return Math.max(0, deadline-SystemClock.elapsedRealtime()); }
    }
    static volatile Request pending;
    public static void cancel() { Request r = pending; if (r != null&&!r.automation) r.finish("wake_failed"); }
    private static final java.util.concurrent.locks.ReentrantLock prepareLock=new java.util.concurrent.locks.ReentrantLock();
    /** 远控准备可由当前信令的结束消息取消。 */
    public static void prepare(Context c)throws Exception { prepare(c,false); }
    /** 自动化准备由本次工作线程的中断取消，不受无关的网络断线影响。 */
    public static void prepareAutomation(Context c)throws Exception { prepare(c,true); }
    /** 唤屏动作短暂互斥，准备之后两类使用者可以同时操作。 */
    private static void prepare(Context c,boolean automation)throws Exception {
        prepareLock.lockInterruptibly();
        try { prepareLocked(c,automation); }
        finally { prepareLock.unlock(); }
    }
    @SuppressWarnings("deprecation")
    private static void prepareLocked(Context context,boolean automation) throws Exception {
        Context app = context.getApplicationContext();
        PowerManager power = app.getSystemService(PowerManager.class);
        KeyguardManager lock = app.getSystemService(KeyguardManager.class);
        Request r = new Request(app,automation);
        r.trace("start","pending");
        if (power.isInteractive() && !lock.isKeyguardLocked()) {r.trace("verify","already_interactive_unlocked");return;}
        if (Looper.myLooper() == Looper.getMainLooper()) {r.trace("verify","wake_failed");throw new IllegalStateException("wake_failed");}
        synchronized (WakeGate.class) {
            if (pending != null) {r.trace("verify","wake_failed");throw new IllegalStateException("wake_failed");}
            pending = r;
        }
        PowerManager.WakeLock light = power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "remote-control:session-start");
        try {
            light.acquire(20000);
            if (power.isInteractive() && !lock.isKeyguardLocked()) {r.trace("verify","woke_without_dismiss");return;}
            if (lock.isKeyguardLocked() && lock.isDeviceSecure()) throw new IllegalStateException("local_unlock_required");
            Intent activity = new Intent(app, WakeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            try { app.startActivity(activity); } catch (RuntimeException ignored) {}
            if (!r.closed.await(900,TimeUnit.MILLISECONDS) && !r.visible) {
                // Background Activity launches may be deferred. Reuse the local owner-approved
                // helper for this single fixed component. Credential policy stays with Android.
                try {
                    // The fixed-component launch is itself bounded to three seconds.
                    IPrivilegedOps ops=RootBridge.get(app,Math.max(1,r.remaining()-3000));
                    if (r.closed.getCount()!=0 && !r.visible && !ops.showWakeActivity()) r.finish("wake_failed");
                }
                catch (java.util.concurrent.TimeoutException timeout) { r.finish("wake_timeout"); }
                catch (Exception ex) { r.finish("wake_failed"); }
            }
            if (!r.closed.await(r.remaining(),TimeUnit.MILLISECONDS)) throw new IllegalStateException("wake_timeout");
            if (!"ok".equals(r.result)) throw new IllegalStateException(r.result);
            if (!power.isInteractive() || lock.isKeyguardLocked()) throw new IllegalStateException("wake_timeout");
            r.trace("verify",r.dismissRequested?"unlocked_after_dismiss":"woke_without_dismiss");
        } catch(Exception e) {
            String code=e.getMessage();
            r.trace("verify","local_unlock_required".equals(code)||"wake_timeout".equals(code)?code:"wake_failed");
            throw e;
        } finally {
            r.finish("wake_failed");
            synchronized (WakeGate.class) { if (pending == r) pending = null; }
            if (light.isHeld()) light.release();
        }
    }
}
