package dev.lowlatency.remote;
import android.view.Surface;
interface IPrivilegedOps {
    boolean mirror(in Surface destination, int width, int height);
    void stopMirror();
    String perform(String message);
    void resetInput();
    boolean showWakeActivity();
}
