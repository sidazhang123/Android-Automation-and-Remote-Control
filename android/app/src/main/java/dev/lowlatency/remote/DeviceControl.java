package dev.lowlatency.remote;

import android.content.Context;
import org.json.JSONObject;
import java.util.function.BooleanSupplier;

public final class DeviceControl {
    private final Context app;
    private final BooleanSupplier allowed;
    DeviceControl(Context context, BooleanSupplier allowed) {
        app = context.getApplicationContext();
        this.allowed = allowed;
    }

    public JSONObject command(JSONObject message, int width, int height, int generation) throws Exception {
        String kind = message.getString("type");
        if ("touch".equals(kind) && (width <= 0 || height <= 0 || message.getInt("generation") != generation))
            throw new IllegalArgumentException("Display changed; retry gesture");
        if ("text".equals(kind) && RemoteIme.commit(message.getString("text"), allowed))
            return new JSONObject().put("type", "result").put("id", message.optString("id"))
                .put("ok", true).put("message", "已向手机输入框提交文字");
        JSONObject result = new JSONObject(RootBridge.get(app).perform(message.toString()));
        if ("text_not_mappable".equals(result.optString("code")))
            result.put("message", RemoteIme.unavailableReason(app));
        return result;
    }
    public void release() {
        IPrivilegedOps ops = RootBridge.connected();
        if (ops != null) try { ops.resetInput(); } catch (android.os.RemoteException ignored) {}
    }
}
