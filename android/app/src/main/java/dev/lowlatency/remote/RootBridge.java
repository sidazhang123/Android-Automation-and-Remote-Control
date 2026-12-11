package dev.lowlatency.remote;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import com.topjohnwu.superuser.Shell;
import com.topjohnwu.superuser.ipc.RootService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** One ordinary, non-daemon binding for the visible control session. */
final class RootBridge {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Link current;
    // libsu keeps its launch pending until the child connects. Retain its launch
    // task so a later, authorized attempt can recover after a handshake timeout.
    private static Shell.Task pendingLaunch; // main thread only
    private RootBridge() {}

    private static final class Link implements ServiceConnection {
        final CompletableFuture<IPrivilegedOps> bound = new CompletableFuture<>();
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            pendingLaunch = null;
            if (current != this) { RootService.unbind(this); return; }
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
        return get(context,45_000);
    }
    static IPrivilegedOps get(Context context,long timeoutMillis) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("Root binding requires a worker thread");
        Link link;
        synchronized (RootBridge.class) {
            if (current == null) {
                Link next = new Link();
                current = next;
                Shell.EXECUTOR.execute(() -> launch(context.getApplicationContext(), next));
            }
            link = current;
        }
        try { return link.bound.get(timeoutMillis, TimeUnit.MILLISECONDS); }
        catch (Exception ex) { disconnect(link); throw ex; }
    }
    private static void launch(Context context, Link link) {
        try (Shell shell = Shell.Builder.create().setContext(context).setTimeout(30).build()) {
            if (!shell.isRoot()) throw new SecurityException("root_shell_denied");
            android.util.Log.i("RemoteCapture", "root_shell_granted");
            CompletableFuture<Shell.Task> task = new CompletableFuture<>();
            MAIN.post(() -> {
                if (current != link) { task.complete(null); return; }
                try {
                    Shell.Task fresh = RootService.bindOrTask(new Intent(context, PrivilegedOps.class), MAIN::post, link);
                    if (fresh != null) pendingLaunch = fresh;
                    task.complete(pendingLaunch);
                } catch (RuntimeException ex) { task.completeExceptionally(ex); }
            });
            Shell.Task start = task.get(5, TimeUnit.SECONDS);
            if (start != null && current == link) shell.execTask(start);
            link.bound.get(10, TimeUnit.SECONDS);
            android.util.Log.i("RemoteCapture", "root_helper_connected");
        } catch (Exception failure) {
            link.bound.completeExceptionally(failure);
        }
    }
    static EventLog.Event failureEvent(Throwable error) {
        for (Throwable cause=error; cause!=null; cause=cause.getCause())
            if (cause instanceof SecurityException && "root_shell_denied".equals(cause.getMessage()))
                return EventLog.Event.ROOT_UNAVAILABLE;
        return EventLog.Event.ROOT_BIND_FAILED;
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
