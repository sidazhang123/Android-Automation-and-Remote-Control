package dev.lowlatency.remote.common;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Locale;

/** Private, bounded event history. Callers can only supply a predefined event. */
public final class EventLog {
    public enum Event {
        ENABLE_REQUESTED("已请求启用远控"), STOP_REQUESTED("已请求停止远控"),
        SERVICE_STARTED("远控服务已启动"), SERVICE_STOPPED("远控服务已停止"),
        BOOT_START("因系统启动而启用远控"), BOOT_BLOCKED("系统限制了开机启动"),
        HOTSPOT_READY("开机时个人热点已开启"), HOTSPOT_STARTED("开机后已打开个人热点"),
        HOTSPOT_FAILED("开机时未能确认个人热点已开启，请检查 Root 授权和系统热点设置"),
        APP_OPEN_RESTORE("打开应用时恢复远控服务"), UPDATE_RESTORE("应用更新后恢复远控服务"),
        START_FAILED("系统未能启动远控服务"), BACKGROUND_START_REJECTED("Android 拒绝从后台启动前台服务"),
        COORDINATOR_ONLINE("已连接协调服务"),
        COORDINATOR_OFFLINE("与协调服务的连接已断开"), NETWORK_RETRY("等待重试网络连接"),
        IDENTITY_ERROR("设备身份校验暂未成功"), WAITING_UNLOCK("等待本机解锁"),
        SESSION_STARTED("已接受浏览器的控制会话"), SESSION_ENDED("控制会话已结束"),
        STANDBY_SLEEP("重连等待结束，已请求系统息屏锁屏"),
        STANDBY_LOCAL_USE("等待重连时本机有操作，已取消自动息屏"),
        STANDBY_FAILED("自动息屏锁屏未能完成，已释放亮屏锁，由系统管理待机"),
        WAKE_FAILED("手机未能唤醒屏幕"), WAKE_TIMEOUT("等待唤醒或解除锁屏超时"),
        CAPTURE_PERMISSION_MISSING("屏幕采集缺少 Root 授权或本次系统录屏许可"),
        MEDIA_READY("屏幕采集已就绪，等待浏览器协商传输"),
        SHUTDOWN_REQUESTED("已配对的控制端请求关机"), SHUTDOWN_FAILED("未能向 Android 提交关机"),
        BOOT_OPTION_ON("已开启开机自动启用"), BOOT_OPTION_OFF("已关闭开机自动启用"),
        ROOT_OK("Root 检查通过"), ROOT_UNAVAILABLE("未取得 Root shell 授权"),
        ROOT_BIND_FAILED("Root 采集助手未能建立 Binder 连接"),
        ROOT_MIRROR_FAILED("Root 助手已连接，但系统未能建立屏幕镜像"),
        CALLER_GRANTED("已授权一个外部调用方"), CALLER_REVOKED("已撤销一个外部调用方"),
        BROWSERS_REVOKED("已撤销所有浏览器配对"), SHARED_FOLDER_SET("已更新允许收发的目录");

        public final String label;
        Event(String label) { this.label = label; }

        boolean rateLimited() {
            return this == NETWORK_RETRY || this == IDENTITY_ERROR || this == WAITING_UNLOCK
                || this == START_FAILED || this == BOOT_BLOCKED || this == BACKGROUND_START_REJECTED;
        }
    }

    public static final int LIMIT = 120;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT);

    private static SharedPreferences prefs(Context context) {
        return context.createDeviceProtectedStorageContext()
            .getSharedPreferences("service_events", Context.MODE_PRIVATE);
    }

    public static synchronized void record(Context context, Event event) {
        SharedPreferences prefs = prefs(context);
        String previous = prefs.getString("history", "");
        long now = System.currentTimeMillis();
        String next = append(previous, event, now);
        if (next.equals(previous)) return;
        SharedPreferences.Editor change = prefs.edit().putString("history", next);
        if (event == Event.ROOT_OK || event == Event.ROOT_UNAVAILABLE || event == Event.ROOT_BIND_FAILED)
            change.putString("lastRootCheck", row(now, event));
        change.apply();
    }

    public static String history(Context context) {
        return display(prefs(context).getString("history", ""), ZoneId.systemDefault());
    }
    public static String lastRootCheck(Context context) {
        return display(prefs(context).getString("lastRootCheck", ""), ZoneId.systemDefault());
    }

    private static String row(long now, Event event) { return now + "|" + event.name(); }
    private static final class Entry {
        final long at;
        final Event event;
        Entry(long at, Event event) { this.at = at; this.event = event; }
    }
    private static ArrayDeque<Entry> decode(String value) {
        ArrayDeque<Entry> entries = new ArrayDeque<>();
        for (String line : value.split("\n")) {
            int separator = line.indexOf('|');
            if (separator < 1) continue;
            try {
                long at = Long.parseLong(line.substring(0, separator));
                Event event = Event.valueOf(line.substring(separator + 1));
                if (at < 0) continue;
                if (entries.size() == LIMIT) entries.removeFirst();
                entries.addLast(new Entry(at, event));
            } catch (IllegalArgumentException invalid) { /* Unknown or incomplete old entry. */ }
        }
        return entries;
    }
    public static String append(String previous, Event event, long now) {
        ArrayDeque<Entry> entries = decode(previous);
        if (event.rateLimited()) {
            for (Entry entry : entries) {
                if (entry.event == event && now >= entry.at && now - entry.at < 300_000L)
                    return previous;
            }
        }
        if (entries.size() == LIMIT) entries.removeFirst();
        entries.addLast(new Entry(now, event));
        StringBuilder result = new StringBuilder();
        for (Entry entry : entries) result.append(row(entry.at, entry.event)).append('\n');
        return result.toString();
    }
    static String display(String value, ZoneId zone) {
        StringBuilder result = new StringBuilder();
        for (java.util.Iterator<Entry> it = decode(value).descendingIterator(); it.hasNext();) {
            Entry entry = it.next();
            if (result.length() != 0) result.append('\n');
            result.append(TIME.format(Instant.ofEpochMilli(entry.at).atZone(zone)))
                .append("  ").append(entry.event.label);
        }
        return result.toString();
    }
    private EventLog() {}
}
