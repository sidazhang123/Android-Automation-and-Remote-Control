package dev.lowlatency.remote.device;

import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.common.EventLog;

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
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** 远控和本地自动化共用一条普通 Root 绑定。最后一位使用者退出且重连窗口已结束时才解绑。 */
public final class RootBridge {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Link current;
    private static int users;
    private static boolean reconnect;
    // libsu keeps its launch pending until the child connects. Retain its launch
    // task so a later, authorized attempt can recover after a handshake timeout.
    private static Shell.Task pendingLaunch; // main thread only
    private RootBridge() {}

    /** 由每个屏幕使用者持有，重复释放无效。 */
    public static final class Lease {
        private boolean released;

        /** 远控开始后接管先前的重连窗口，自动化不会改变窗口。 */
        private Lease(boolean remote) {
            users++;
            if (remote) reconnect=false;
        }

        /** 远控可选择继续保留绑定，等服务在息屏检查后显式关闭。 */
        public void release(boolean keep) {
            synchronized (RootBridge.class) {
                if (released) return;
                released=true;
                reconnect |= keep;
                if (--users==0 && !reconnect) disconnect(current);
            }
        }
    }

    /** 只登记使用意图，未请求输入或镜像前不启动 Root。 */
    public static synchronized Lease retain(boolean remote) { return new Lease(remote); }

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

    public static IPrivilegedOps get(Context context) throws Exception {
        return get(context,45_000);
    }
    public static IPrivilegedOps get(Context context,long timeoutMillis) throws Exception {
        return get(context,timeoutMillis,()->true);
    }
    /** 等待共享绑定，定期复核调用者。一个用户取消或超时不能使其他用户的绑定失效。 */
    static IPrivilegedOps get(Context context,long timeoutMillis,BooleanSupplier allowed) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("Root binding requires a worker thread");
        if (!allowed.getAsBoolean()) throw new CancellationException("Root 请求已取消");
        Link link;
        synchronized (RootBridge.class) {
            if (current!=null && current.bound.isCompletedExceptionally()) disconnect(current);
            if (current == null) {
                Link next = new Link();
                current = next;
                Shell.EXECUTOR.execute(() -> launch(context.getApplicationContext(), next));
            }
            link = current;
        }
        long deadline = android.os.SystemClock.elapsedRealtime()+timeoutMillis;
        try {
            while (allowed.getAsBoolean()) {
                long left = deadline-android.os.SystemClock.elapsedRealtime();
                if (left<=0) throw new TimeoutException("Root 绑定超时");
                try { return link.bound.get(Math.min(100,left), TimeUnit.MILLISECONDS); }
                catch (TimeoutException wait) { /* 下一轮先检查取消。 */ }
            }
            throw new CancellationException("Root 请求已取消");
        } catch (Exception ex) {
            synchronized (RootBridge.class) {
                if (link.bound.isCompletedExceptionally() || (users==0 && !reconnect)) disconnect(link);
            }
            throw ex;
        }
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
    public static EventLog.Event failureEvent(Throwable error) {
        for (Throwable cause=error; cause!=null; cause=cause.getCause())
            if (cause instanceof SecurityException && "root_shell_denied".equals(cause.getMessage()))
                return EventLog.Event.ROOT_UNAVAILABLE;
        return EventLog.Event.ROOT_BIND_FAILED;
    }
    public static IPrivilegedOps connected() {
        Link link = current;
        if (link == null || !link.bound.isDone() || link.bound.isCompletedExceptionally()) return null;
        return link.bound.getNow(null);
    }
    /** 停止显式保留。仍有活动会话时，最后一次 release 负责解绑。 */
    public static synchronized void close() {
        reconnect=false;
        if (users==0) disconnect(current);
    }
    private static synchronized void disconnect(Link link) {
        if (link == null || current != link) return;
        current = null;
        link.bound.completeExceptionally(new IllegalStateException("Control session ended"));
        MAIN.post(() -> { try { RootService.unbind(link); } catch (RuntimeException ignored) {} });
    }
}
