package dev.lowlatency.remote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.InputMethod;
import android.content.Intent;
import android.text.InputType;
import android.view.accessibility.AccessibilityEvent;
import android.view.inputmethod.EditorInfo;

/** Android 13+ text-only accessibility IME, enabled by the device owner in Settings. */
public final class RemoteTextService extends AccessibilityService {
    private static volatile RemoteTextService connected;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        connected = this;
    }
    @Override public boolean onUnbind(Intent intent) {
        if (connected == this) connected = null;
        return super.onUnbind(intent);
    }
    @Override public void onDestroy() {
        if (connected == this) connected = null;
        super.onDestroy();
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}

    static boolean isConnected() { return connected != null; }

    // Called on the main thread after the remote session and local authorization are checked.
    static boolean submitToEditor(String text) {
        RemoteTextService service = connected;
        InputMethod method = service == null ? null : service.getInputMethod();
        if (method == null || !method.getCurrentInputStarted()) return false;
        EditorInfo editor = method.getCurrentInputEditorInfo();
        if (editor == null || editor.inputType == InputType.TYPE_NULL) return false;
        InputMethod.AccessibilityInputConnection input = method.getCurrentInputConnection();
        if (input == null) return false;
        input.commitText(text, 1, null);
        return true;
    }
}
