package dev.lowlatency.remote;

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

/** Invoked only after an authenticated control session has been accepted by the device. */
public final class WakeGate {
    private WakeGate() {}
    private static final AtomicInteger counter = new AtomicInteger();
    static final class Request {
        final Context app;
        final boolean diagnostic;
        final int attempt = counter.incrementAndGet();
        final long deadline = SystemClock.elapsedRealtime() + 18_000;
        final CountDownLatch closed = new CountDownLatch(1);
        volatile boolean visible;
        volatile boolean dismissRequested;
        volatile String callback = "none";
        volatile String result = "wake_timeout";
        Request(Context context) {
            app=context.getApplicationContext();
            diagnostic=Store.prefs(app).getBoolean("iceDiagnostics",IceDiagnostics.localTest(app));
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
    static void cancel() { Request r = pending; if (r != null) r.finish("wake_failed"); }
    @SuppressWarnings("deprecation")
    public static void prepare(Context context) throws Exception {
        Context app = context.getApplicationContext();
        PowerManager power = app.getSystemService(PowerManager.class);
        KeyguardManager lock = app.getSystemService(KeyguardManager.class);
        Request r = new Request(app);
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
            synchronized (WakeGate.class) { if (pending == r) pending = null; }
            if (light.isHeld()) light.release();
        }
    }
}
