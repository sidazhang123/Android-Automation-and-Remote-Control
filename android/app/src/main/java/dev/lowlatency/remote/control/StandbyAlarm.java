package dev.lowlatency.remote.control;

import dev.lowlatency.remote.MainActivity;
import dev.lowlatency.remote.common.Enrollment;
import dev.lowlatency.remote.common.Store;
import dev.lowlatency.remote.device.ScreenStandby;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;

/** 由 Android 保存单次待机闹钟。深待机不依赖常驻进程、线程、Root 或 WebSocket。 */
public final class StandbyAlarm extends BroadcastReceiver {
    private static final String DEADLINE = "standbyAlarmDeadline";
    private static final String ALARM_BOOT = "standbyAlarmBoot";
    private static final String ALARM = "dev.lowlatency.remote.STANDBY_ALARM";
    private static final String STOP = "dev.lowlatency.remote.STOP_STANDBY";
    private static final String REPORT = "dev.lowlatency.remote.REPORT_STANDBY";
    private static final int NOTICE = 32;

    /** 正数为深待机检查，负数为快速重连到期，零为没有待机任务。 */
    static long ticket(Context context) {
        return Store.prefs(context).getLong(DEADLINE, 0);
    }

    /** 不可变回调只交付给本包；时间戳让已在发送途中的旧回调失效。 */
    private static PendingIntent alarmIntent(Context context, long ticket, int flags) {
        Intent intent = new Intent(context, StandbyAlarm.class).setAction(ALARM).putExtra(DEADLINE, ticket);
        return PendingIntent.getBroadcast(context, 0, intent, flags | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 安排一个基于开机经过时间的系统唤醒点，不受用户修改墙钟影响。 */
    static long schedule(Context context, boolean deep, long delay) {
        long due = SystemClock.elapsedRealtime() + Math.max(1, delay);
        long ticket = deep ? due : -due;
        register(context, ticket, due);
        Store.prefs(context).edit().putLong(DEADLINE, ticket).putInt(ALARM_BOOT, ServicePreferences.boot(context)).apply();
        return ticket;
    }

    private static void register(Context context, long ticket, long due) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        // 保留已投递回调的原始代次，避免新任务的 extras 覆盖正在排队的旧广播。
        PendingIntent callback = alarmIntent(context, ticket, PendingIntent.FLAG_CANCEL_CURRENT);
        // 系统可在检查权限与注册之间撤销精确闹钟权限。
        try {
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, due, callback);
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, due, callback);
            }
        } catch (SecurityException revoked) {
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, due, callback);
        }
    }

    /** 失效化在途结果并撤销系统闹钟和深待机通知。调用者持有 AgentService 的类锁。 */
    static void cancel(Context context) {
        PendingIntent callback = alarmIntent(context, 0, PendingIntent.FLAG_NO_CREATE);
        if (callback != null) {
            context.getSystemService(AlarmManager.class).cancel(callback);
            callback.cancel();
        }
        Store.prefs(context).edit().remove(DEADLINE).remove(ALARM_BOOT).apply();
        context.getSystemService(NotificationManager.class).cancel(NOTICE);
    }

    /** 服务退出后仍显示主人可见、可立即停止的待机通知；通知本身不需要运行线程。 */
    static void showSleeping(Context context) {
        PendingIntent open = PendingIntent.getActivity(context, 1, new Intent(context, MainActivity.class),
            PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getBroadcast(context, 1, new Intent(context, StandbyAlarm.class).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE);
        Notification note = new Notification.Builder(context, AgentService.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("远程协助 · 省电待机")
            .setContentText("目标每 10 分钟检查一次连接请求，系统可能延后")
            .setContentIntent(open).setOngoing(true).addAction(0, "停止", stop).build();
        context.getSystemService(NotificationManager.class).notify(NOTICE, note);
    }

    /** Call with AgentService.class locked. The OS owns both the next alarm and delivery
     * of the one-shot transition, even if the foreground service is already stopping. */
    static void enter(Context context) {
        long ticket = schedule(context, true, ScreenStandby.CHECK_MS);
        reportTransition(context, "enter", ticket);
        showSleeping(context);
    }

    static void reportStop(Context context) {
        reportTransition(context, "stop", 0);
    }

    private static void reportTransition(Context context, String event, long ticket) {
        try {
            long revision = ServicePreferences.nextStandbyRevision(context);
            if (!Store.prefs(context).contains("sealed")) return;
            Intent intent = new Intent(context, StandbyAlarm.class).setAction(REPORT)
                .putExtra("event", event).putExtra("revision", revision).putExtra(DEADLINE, ticket);
            context.sendBroadcast(intent);
        } catch (RuntimeException unavailable) {
            android.util.Log.w("RemoteStandby", "transition could not be queued: "+event);
        }
    }

    /** 同次开机的包升级或重复开机广播重建待机检查，不因此亮屏或建立长连接。 */
    static boolean restoreSleeping(Context context, boolean packageReplaced) {
        long due = ticket(context);
        int boot = ServicePreferences.boot(context);
        if (due <= 0 || boot == BootPolicy.UNKNOWN || Store.prefs(context).getInt(ALARM_BOOT, BootPolicy.UNKNOWN) != boot)
            return false;
        register(context, due, due);
        if (packageReplaced) reportTransition(context, "enter", due);
        showSleeping(context);
        return true;
    }

    /** 到期才启动短工作；先登记下一次，网络失败、超时或进程回收后仍能继续。 */
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (STOP.equals(intent.getAction())) { AgentService.disable(context); return; }
        Context app = context.getApplicationContext();
        long previous = intent.getLongExtra(DEADLINE, 0);
        if (REPORT.equals(intent.getAction())) {
            String event = intent.getStringExtra("event");
            if ("enter".equals(event) || "stop".equals(event))
                submit(app, event, intent.getLongExtra("revision", 0), previous);
            return;
        }
        if (!ALARM.equals(intent.getAction())) return;
        final long next, revision;
        synchronized (AgentService.class) {
            if (!ScreenStandby.currentAlarm(ticket(app), previous) ||
                !ServicePreferences.reconcile(app, false)) return;
            if (previous < 0) {
                if (SystemClock.elapsedRealtime() < -previous) {
                    // MIUI 会把系统投递向前合并。服务内计时仍按原定五分钟结束；
                    // 保留较晚的系统兜底，以防这期间进程被回收。
                    register(app, previous, -previous + ScreenStandby.GRACE_MS);
                    return;
                }
                AgentService.fastWindowExpired(app, previous);
                return;
            }
            next = schedule(app, true, ScreenStandby.CHECK_MS);
            revision = ServicePreferences.nextStandbyRevision(app);
        }
        submit(app, "check", revision, next);
    }

    private void submit(Context app, String event, long revision, long next) {
        if (revision <= 0 || ServicePreferences.standbyRevision(app) != revision) return;
        PowerManager.WakeLock lock = app.getSystemService(PowerManager.class)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "remote-control:standby-check");
        lock.setReferenceCounted(false);
        PendingResult pending = goAsync();
        lock.acquire(25_000L);
        new Thread(() -> {
            try {
                if (ServicePreferences.standbyRevision(app) != revision) return;
                if (!"stop".equals(event) && (ticket(app) != next || !AgentService.allowed(app))) return;
                boolean check="check".equals(event);
                boolean local=check && AgentService.localTaskReady(app);
                int flags=0;
                try {
                    flags=Enrollment.standbyEvent(app,event,revision);
                } finally {
                    // 本机日历和跟随任务与 HTTPS 成败无关，每次只领取当前代次的结果。
                    if(!"stop".equals(event)) {
                        if((flags&1)!=0) AgentService.startPendingWake(app,next,revision);
                        else if(local||(flags&2)!=0) AgentService.startPendingAutomation(app,next,revision,(flags&2)!=0);
                        else AgentService.retryReports(app);
                    } else if(ServicePreferences.standbyRevision(app)==revision&&!AgentService.allowed(app)){
                        AgentService.retryReports(app);
                    }
                }
            } catch (Exception unavailable) {
                // No retry thread. The next planned check repairs missed entry events.
                android.util.Log.i("RemoteStandby", "standby report unavailable: "+event);
            } finally {
                if (lock.isHeld()) lock.release();
                pending.finish();
            }
        }, "rc-standby-"+event).start();
    }
}
