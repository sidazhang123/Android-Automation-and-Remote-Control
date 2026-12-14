package dev.lowlatency.remote;

import android.inputmethodservice.InputMethodService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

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
    static boolean selected(Context context) {
        String id = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        return id != null && new ComponentName(context, RemoteIme.class).equals(ComponentName.unflattenFromString(id));
    }
    private static boolean deliver(String text, BooleanSupplier allowed) {
        if (!allowed.getAsBoolean()) throw new IllegalStateException("当前远控会话已停止接收输入");
        RemoteIme ime = active;
        if (ime != null && ime.getCurrentInputStarted()) {
            EditorInfo editor = ime.getCurrentInputEditorInfo();
            InputConnection input = ime.getCurrentInputConnection();
            if (editor != null && editor.inputType != InputType.TYPE_NULL && input != null) {
                if (!input.commitText(text, 1)) throw new IllegalStateException("当前输入框拒绝了文字，请重新点选输入框");
                return true;
            }
        }
        return Build.VERSION.SDK_INT >= 33 && RemoteTextService.submitToEditor(text);
    }
    public static boolean commit(String text, BooleanSupplier allowed) throws Exception {
        if (text.length() > 4096) throw new IllegalArgumentException("文字最多 4096 个 UTF-16 单元");
        if (active == null && (Build.VERSION.SDK_INT < 33 || !RemoteTextService.isConnected())) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) return deliver(text, allowed);
        FutureTask<Boolean> request = new FutureTask<>(() -> deliver(text, allowed));
        new Handler(Looper.getMainLooper()).post(request);
        try {
            return request.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("文字提交等待超时，请核对手机输入框");
        } finally {
            request.cancel(false);
        }
    }
    public static String unavailableReason(Context context) {
        if ((Build.VERSION.SDK_INT >= 33 && RemoteTextService.isConnected()) || selected(context))
            return "未连接到可编辑的输入框，请在被控画面点选输入框后重试";
        if (Build.VERSION.SDK_INT >= 33)
            return "请在手机 App 的高级设置打开「远控文字输入辅助」，或启用并选择「远控文字输入」键盘";
        return "请在手机 App 的高级设置启用并选择「远控文字输入」键盘";
    }
}
