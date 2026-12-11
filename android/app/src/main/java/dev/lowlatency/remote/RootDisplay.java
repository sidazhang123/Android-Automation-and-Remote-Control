package dev.lowlatency.remote;

import android.content.Context;
import android.view.Surface;

public final class RootDisplay {
    private RootDisplay() {}
    public static boolean start(Context context, Surface surface, int width, int height) throws Exception {
        return RootBridge.get(context.getApplicationContext()).mirror(surface, width, height);
    }
    public static void stop(boolean keepBinding) {
        IPrivilegedOps ops = RootBridge.connected();
        if (ops != null) try { ops.stopMirror(); } catch (android.os.RemoteException ignored) {}
        if (!keepBinding) RootBridge.close();
    }
}
