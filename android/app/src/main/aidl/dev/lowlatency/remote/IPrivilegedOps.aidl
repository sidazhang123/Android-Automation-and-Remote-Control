package dev.lowlatency.remote;
import android.view.Surface;
interface IPrivilegedOps {
    boolean mirror(in Surface destination, int width, int height);
    void stopMirror();
    String perform(int owner, String message);
    void resetInput(int owner);
    boolean showWakeActivity();
    boolean showTestActivity();
    boolean isRootProcess();
    boolean refreshMirrorIfIdle(in Surface destination, int width, int height);
    long lastUserActivity();
    boolean sleepAndLock();
    boolean requestShutdown();
}
