package dev.lowlatency.sample;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import dev.lowlatency.remote.IRemoteControl;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

/** One request from a running Activity or Service. Never launches an Activity. */
public final class RemoteStarter implements ServiceConnection {
    public enum Outcome {
        READY, BUSY, BIND_REJECTED, AIDL_ERROR, START_REJECTED, STOPPED, TIMEOUT, CANCELLED
    }

    public interface Callback {
        /** Delivered once on the main thread. READY and BUSY include the original status JSON. */
        void onResult(Outcome outcome, String detail);
    }

    private static final ComponentName API =
        new ComponentName("dev.lowlatency.remote", "dev.lowlatency.remote.ApiService");
    private final Context app;
    private final long timeoutMs;
    private final long startedAt = SystemClock.elapsedRealtime();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Callback callback;
    private boolean bindAttempted, connected;
    private volatile boolean finished, cancelled;

    private RemoteStarter(Context context, long timeoutMs, Callback callback) {
        if (timeoutMs <= 0) throw new IllegalArgumentException("timeoutMs must be positive");
        this.app = context.getApplicationContext();
        this.timeoutMs = timeoutMs;
        this.callback = Objects.requireNonNull(callback);
    }

    public static RemoteStarter startAndAwaitReady(Context context, long timeoutMs, Callback callback) {
        RemoteStarter request = new RemoteStarter(context, timeoutMs, callback);
        request.main.post(request::bind);
        return request;
    }

    static Intent intent() {
        return new Intent().setComponent(API);
    }

    /** Cancels this wait. A start already delivered to Android may still complete. */
    public void cancel() {
        cancelled = true;
        if (Looper.myLooper() == Looper.getMainLooper()) finish(Outcome.CANCELLED, "");
        else main.post(() -> finish(Outcome.CANCELLED, ""));
    }

    private long remainingMs() {
        return timeoutMs - (SystemClock.elapsedRealtime() - startedAt);
    }

    private void bind() {
        if (finished) return;
        long remaining = remainingMs();
        if (cancelled || remaining <= 0) {
            finish(cancelled ? Outcome.CANCELLED : Outcome.TIMEOUT, "");
            return;
        }
        main.postDelayed(() -> finish(Outcome.TIMEOUT, "等待绑定或服务就绪超时"), remaining);
        bindAttempted = true;
        try {
            if (!app.bindService(intent(), this, Context.BIND_AUTO_CREATE)) {
                finish(Outcome.BIND_REJECTED, "系统返回 bindService=false");
            }
        } catch (RuntimeException e) {
            finish(Outcome.BIND_REJECTED, e.toString());
        }
    }

    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
        if (connected || finished || cancelled) return;
        connected = true;
        IRemoteControl api = IRemoteControl.Stub.asInterface(binder);
        io.execute(() -> awaitReady(api));
    }

    private void awaitReady(IRemoteControl api) {
        boolean requested = false;
        try {
            while (!finished && !cancelled && remainingMs() > 0) {
                String raw = api.getStatus();
                JSONObject state = new JSONObject(raw);
                if (state.getBoolean("sessionActive")) {
                    complete(Outcome.BUSY, raw);
                    return;
                }
                if (state.getBoolean("readyForConnection")) {
                    complete(Outcome.READY, raw);
                    return;
                }
                if (!requested) {
                    if (finished || cancelled || remainingMs() <= 0) break;
                    try {
                        api.start();
                    } catch (RuntimeException e) {
                        complete(Outcome.START_REJECTED, e.toString());
                        return;
                    }
                    requested = true;
                } else if (!state.getBoolean("enabled")) {
                    complete(Outcome.STOPPED, raw);
                    return;
                }
                Thread.sleep(Math.min(500, Math.max(1, remainingMs())));
            }
            complete(Outcome.TIMEOUT, "等待服务就绪超时");
        } catch (InterruptedException end) {
            Thread.currentThread().interrupt();
        } catch (RemoteException | JSONException | RuntimeException e) {
            complete(Outcome.AIDL_ERROR, e.toString());
        }
    }

    private void complete(Outcome outcome, String detail) {
        main.post(() -> finish(outcome, detail));
    }

    @Override public void onServiceDisconnected(ComponentName name) {
        finish(Outcome.AIDL_ERROR, "Binder 连接已断开");
    }
    @Override public void onBindingDied(ComponentName name) {
        finish(Outcome.AIDL_ERROR, "Binder 绑定已失效");
    }
    @Override public void onNullBinding(ComponentName name) {
        finish(Outcome.AIDL_ERROR, "目标服务未提供 Binder");
    }

    private void finish(Outcome outcome, String detail) {
        if (finished) return;
        finished = true;
        main.removeCallbacksAndMessages(null);
        if (bindAttempted) {
            // Android also requires release after a false return or a SecurityException.
            try { app.unbindService(this); } catch (IllegalArgumentException notRegistered) { }
        }
        io.shutdownNow();
        Callback notify = callback;
        callback = null;
        if (cancelled) notify.onResult(Outcome.CANCELLED, "");
        else if (remainingMs() <= 0 && outcome != Outcome.TIMEOUT)
            notify.onResult(Outcome.TIMEOUT, "等待绑定或服务就绪超时");
        else notify.onResult(outcome, detail);
    }
}
