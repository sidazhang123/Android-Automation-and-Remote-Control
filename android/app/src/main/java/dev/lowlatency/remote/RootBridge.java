package dev.lowlatency.remote;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import com.topjohnwu.superuser.ipc.RootService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** One ordinary, non-daemon binding for the visible control session. */
final class RootBridge {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Link current;
    private RootBridge() {}

    private static final class Link implements ServiceConnection {
        final CompletableFuture<IPrivilegedOps> bound = new CompletableFuture<>();
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            bound.complete(IPrivilegedOps.Stub.asInterface(binder));
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            synchronized (RootBridge.class) {
                if (current == this) current = null;
            }
            bound.completeExceptionally(new IllegalStateException("Root service disconnected"));
        }
        @Override public void onNullBinding(ComponentName name) { onServiceDisconnected(name); }
    }

    static IPrivilegedOps get(Context context) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("Root binding requires a worker thread");
        Link link;
        synchronized (RootBridge.class) {
            if (current == null) {
                Link next = new Link();
                current = next;
                MAIN.post(() -> {
                    if (current != next) return;
                    try { RootService.bind(new Intent(context, PrivilegedOps.class), next); }
                    catch (RuntimeException ex) { next.bound.completeExceptionally(ex); }
                });
            }
            link = current;
        }
        try { return link.bound.get(12, TimeUnit.SECONDS); }
        catch (Exception ex) { disconnect(link); throw ex; }
    }
    static IPrivilegedOps connected() {
        Link link = current;
        if (link == null || !link.bound.isDone() || link.bound.isCompletedExceptionally()) return null;
        return link.bound.getNow(null);
    }
    static void close() { disconnect(current); }
    private static synchronized void disconnect(Link link) {
        if (link == null || current != link) return;
        current = null;
        link.bound.completeExceptionally(new IllegalStateException("Control session ended"));
        MAIN.post(() -> { try { RootService.unbind(link); } catch (RuntimeException ignored) {} });
    }
}
