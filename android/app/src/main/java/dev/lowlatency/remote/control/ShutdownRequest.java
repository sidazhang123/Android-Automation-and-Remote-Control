package dev.lowlatency.remote.control;

/** One instance per authenticated control session, called on the service's serial executor. */
final class ShutdownRequest {
    interface Action { boolean request() throws Exception; }
    private boolean dispatched;

    void submit(Object id, boolean activeControl, Action action) throws Exception {
        if (!(id instanceof String) || !((String) id).matches("[A-Za-z0-9_-]{1,96}"))
            throw new IllegalArgumentException("关机请求标识无效");
        if (!activeControl) throw new IllegalStateException("控制连接已失效");
        if (dispatched) throw new IllegalStateException("本次连接已提交过关机请求");
        if (action == null) throw new IllegalStateException("Root 助手尚未连接");
        // A Binder failure can arrive after Android has already accepted the request.
        dispatched = true;
        if (!action.request()) throw new IllegalStateException("Android 未接受关机请求");
    }
}
