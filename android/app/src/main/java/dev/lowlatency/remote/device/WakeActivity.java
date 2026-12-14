package dev.lowlatency.remote.device;

import android.app.Activity;
import android.app.KeyguardManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.WindowManager;
import android.widget.TextView;

/** Transient owner-visible window for Android's supported dismiss-keyguard API. */
public final class WakeActivity extends Activity {
    private WakeGate.Request request;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long deadline;
    private boolean asked;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        request = WakeGate.pending;
        if (request == null || request.closed.getCount()==0) { finish(); return; }
        request.visible = true;
        setShowWhenLocked(true); setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        TextView message = new TextView(this); message.setGravity(android.view.Gravity.CENTER);
        message.setText(request.automation?"本机自动化正在唤醒屏幕":"已配对的远控会话正在唤醒屏幕"); setContentView(message);
        deadline = request.deadline;
        handler.postDelayed(() -> complete("wake_timeout"),request.remaining());
    }
    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (!focus || asked || request == null || isFinishing()) return;
        if (request.closed.getCount()==0) { finish(); return; }
        asked = true;
        KeyguardManager lock = getSystemService(KeyguardManager.class);
        if (!lock.isKeyguardLocked()) { complete("ok"); return; }
        if (lock.isDeviceSecure()) { complete("local_unlock_required"); return; }
        request.dismissRequested=true;
        request.trace("request_dismiss","pending");
        lock.requestDismissKeyguard(this,new KeyguardManager.KeyguardDismissCallback(){
            @Override public void onDismissSucceeded() { record("succeeded");verifyUnlocked(); }
            @Override public void onDismissCancelled() { record("cancelled");complete("wake_failed"); }
            @Override public void onDismissError() { record("error");complete("wake_failed"); }
            private void record(String value){request.callback=value;request.trace("dismiss_callback",value);}
        });
    }
    private void verifyUnlocked() {
        if (request==null || request.closed.getCount()==0) { finish();return; }
        if (!getSystemService(KeyguardManager.class).isKeyguardLocked()) complete("ok");
        else if (SystemClock.elapsedRealtime()<deadline) handler.postDelayed(this::verifyUnlocked,60);
        else complete("wake_timeout");
    }
    private void complete(String outcome) {
        if (request != null) request.finish(outcome);
        finish();
    }
    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (request != null && !isChangingConfigurations()) request.finish("wake_failed");
        super.onDestroy();
    }
}
