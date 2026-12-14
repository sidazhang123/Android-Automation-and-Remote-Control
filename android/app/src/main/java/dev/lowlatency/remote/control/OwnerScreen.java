package dev.lowlatency.remote.control;

import dev.lowlatency.remote.MainActivity;
import dev.lowlatency.remote.common.Store;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Ownership prompts stay local. A paired session can connect from any ordinary app page. */
public final class OwnerScreen {
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static MainActivity visible;
    private static WeakReference<MainActivity> sleepingPage = new WeakReference<>(null);
    private static CountDownLatch handoff;
    private static boolean permissionPrompt, rotating;

    public static synchronized void enter(MainActivity page) {
        sleepingPage.clear();
        visible = page;
        rotating = false;
        // Older versions persisted the advanced drawer as an authorization barrier.
        SharedPreferences prefs = Store.prefs(page);
        if (prefs.contains("ownerEditing")) prefs.edit().remove("ownerEditing").apply();
        AgentService.configurationOpen = protectedOwner(page);
    }

    public static synchronized void permission(Context context, boolean value) {
        permissionPrompt = value;
        if (value) AgentService.localConfiguration();
        else AgentService.configurationOpen = protectedOwner(context);
    }

    public static synchronized void setExternalPrompt(Context context, boolean value) {
        SharedPreferences prefs = Store.prefs(context);
        if (!value && !prefs.contains("ownerPromptBoot")) return;
        SharedPreferences.Editor edit = prefs.edit();
        if (value) {
            AgentService.localConfiguration();
            edit.putInt("ownerPromptBoot", ServicePreferences.boot(context));
        } else edit.remove("ownerPromptBoot");
        if (!edit.commit()) throw new IllegalStateException("无法保存本机授权界面状态");
        AgentService.configurationOpen = protectedOwner(context);
    }

    static synchronized boolean protectedOwner(Context context) {
        SharedPreferences prefs = Store.prefs(context);
        boolean external = false;
        if (prefs.contains("ownerPromptBoot")) {
            int recorded = prefs.getInt("ownerPromptBoot", BootPolicy.UNKNOWN);
            int current = ServicePreferences.boot(context);
            external = current == BootPolicy.UNKNOWN || recorded == BootPolicy.UNKNOWN || recorded == current;
        }
        return BootPolicy.protectsOwner(permissionPrompt, external, rotating);
    }

    public static synchronized void left(MainActivity page, boolean changingConfiguration) {
        if (visible != page) return;
        rotating = changingConfiguration;
        boolean asleep = !rotating && !permissionPrompt && !page.isLeaving()
            && !page.getSystemService(PowerManager.class).isInteractive();
        sleepingPage = new WeakReference<>(asleep ? page : null);
        visible = null;
        AgentService.configurationOpen = protectedOwner(page);
        if (handoff != null) handoff.countDown();
    }

    public static boolean prepare(Context context) throws InterruptedException {
        final MainActivity page;
        final CountDownLatch wait;
        synchronized (OwnerScreen.class) {
            if (protectedOwner(context)) return false;
            page = visible != null ? visible : sleepingPage.get();
            if (page == null) return !AgentService.configurationOpen;
            wait = new CountDownLatch(1);
            handoff = wait;
        }
        main.post(() -> {
            synchronized (OwnerScreen.class) {
                if (handoff != wait) return;
                if (protectedOwner(context) || page.isBrowsablePage()) {
                    wait.countDown();
                    return;
                }
                if (visible == page) {
                    page.hideForPairedSession(); // onStop acknowledges the secure pairing card is gone.
                } else {
                    if (visible == null && sleepingPage.get() == page) {
                        sleepingPage.clear();
                        page.hideForPairedSession();
                    }
                    wait.countDown();
                }
            }
        });
        try {
            if (!wait.await(2500, TimeUnit.MILLISECONDS)) return false;
            synchronized (OwnerScreen.class) {
                return (visible == null || visible.isBrowsablePage())
                    && !protectedOwner(context) && !AgentService.configurationOpen;
            }
        } finally {
            synchronized (OwnerScreen.class) { if (handoff == wait) handoff = null; }
        }
    }

    private OwnerScreen() {}
}
