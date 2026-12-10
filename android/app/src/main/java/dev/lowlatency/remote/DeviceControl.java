package dev.lowlatency.remote;

import android.content.Context;
import org.json.JSONObject;

public final class DeviceControl {
    private final Context app;
    public DeviceControl(Context context) { app = context.getApplicationContext(); }

    public JSONObject command(JSONObject message, int width, int height, int generation) throws Exception {
        String kind = message.getString("type");
        if ("touch".equals(kind) && (width <= 0 || height <= 0 || message.getInt("generation") != generation))
            throw new IllegalArgumentException("Display changed; retry gesture");
        if ("text".equals(kind) && RemoteIme.commit(message.getString("text")))
            return new JSONObject().put("type", "result").put("id", message.optString("id")).put("ok", true);
        return new JSONObject(RootBridge.get(app).perform(message.toString()));
    }
    public void release() {
        IPrivilegedOps ops = RootBridge.connected();
        if (ops != null) try { ops.resetInput(); } catch (android.os.RemoteException ignored) {}
    }
}
