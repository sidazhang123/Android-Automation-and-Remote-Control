package dev.lowlatency.remote;

import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Optional owner-selected IME. Uses the current editor; never reads its existing text. */
public final class RemoteIme extends InputMethodService {
    private static volatile RemoteIme active;
    @Override public void onCreate() { super.onCreate(); active = this; }
    @Override public void onDestroy() { if (active == this) active = null; super.onDestroy(); }
    @Override public View onCreateInputView() {
        Button change = new Button(this);
        change.setText("远控文字输入 · 切换键盘");
        change.setOnClickListener(v -> ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showInputMethodPicker());
        return change;
    }
    private static boolean deliver(RemoteIme ime, String text) {
        InputConnection input = ime.getCurrentInputConnection();
        return active == ime && input != null && input.commitText(text, 1);
    }
    static boolean commit(String text) throws Exception {
        if (text.length() > 4096) throw new IllegalArgumentException("Text too long");
        RemoteIme ime = active;
        if (ime == null) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) return deliver(ime, text);
        FutureTask<Boolean> request = new FutureTask<>(() -> deliver(ime, text));
        new Handler(Looper.getMainLooper()).post(request);
        try { return request.get(2, TimeUnit.SECONDS); } finally { request.cancel(false); }
    }
}
