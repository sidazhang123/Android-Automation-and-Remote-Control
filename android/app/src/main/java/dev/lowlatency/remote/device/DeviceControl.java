package dev.lowlatency.remote.device;

import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.RemoteIme;

import android.content.Context;
import org.json.JSONObject;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicInteger;

/** 统一的输入通道。每个远控会话或流程使用独立身份，浏览器无法选择该身份。 */
public final class DeviceControl {
    private static final AtomicInteger NEXT = new AtomicInteger();
    private final int owner = NEXT.incrementAndGet();
    private final Context app;
    private final BooleanSupplier allowed;
    /** allowed 由使用者提供，在主线程提交文字前及每次助手调用前复核。 */
    public DeviceControl(Context context, BooleanSupplier allowed) {
        app = context.getApplicationContext();
        this.allowed = allowed;
    }

    /** 接收当前屏幕几何和操作，拒绝旧代次及已取消的会话。 */
    public JSONObject command(JSONObject message, int width, int height, int rotation, int generation) throws Exception {
        check();
        String kind = message.getString("type");
        if ("touch".equals(kind) && (width <= 0 || height <= 0 || message.getInt("generation") != generation))
            throw new IllegalArgumentException("Display changed; retry gesture");
        if ("text".equals(kind) && RemoteIme.commit(message.getString("text"), allowed))
            return new JSONObject().put("type", "result").put("id", message.optString("id"))
                .put("ok", true).put("message", "已向手机输入框提交文字");
        if ("touch".equals(kind))
            message.put("screenWidth",width).put("screenHeight",height).put("screenRotation",rotation);
        IPrivilegedOps ops = RootBridge.get(app, 45_000, allowed);
        check();
        JSONObject result = new JSONObject(ops.perform(owner, message.toString()));
        if ("text_not_mappable".equals(result.optString("code")))
            result.put("message", RemoteIme.unavailableReason(app));
        return result;
    }
    /** 中止后不得向系统发起新输入。 */
    private void check() {
        if (!allowed.getAsBoolean()) throw new java.util.concurrent.CancellationException("操作已结束");
    }
    /** 即使会话已失效也要释放自身的触点，不重新绑定已断开的助手。 */
    public void release() {
        IPrivilegedOps ops = RootBridge.connected();
        if (ops != null) try { ops.resetInput(owner); } catch (android.os.RemoteException ignored) {}
    }
}
