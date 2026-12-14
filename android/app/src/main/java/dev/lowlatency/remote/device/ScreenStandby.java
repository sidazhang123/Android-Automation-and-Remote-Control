package dev.lowlatency.remote.device;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** All times use Android uptime, the clock used by PowerManager for input activity. */
public final class ScreenStandby {
    public static final long GRACE_MS = 5 * 60_000L;
    public static final long CHECK_MS = 10 * 60_000L;
    // 媒体掉线检测独立于快速重连窗口，避免坏会话占用采集和控制通道五分钟。
    public static final long MEDIA_LOSS_MS = 30_000L;
    private static final Pattern GROUP = Pattern.compile("\\b(?:groupId|displayGroupId|Group ID)\\s*[=:]\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTIVITY = Pattern.compile("\\b(?:mLast|last)UserActivityTime(?:NoChangeLights)?=(\\d+)");

    public static long remaining(long endedAt, long now) {
        return Math.max(0, GRACE_MS - Math.max(0, now - endedAt));
    }
    /** 系统可能提前合并唤醒；是否为当前这轮只由注册代次决定。 */
    public static boolean currentAlarm(long current, long delivered) {
        return current != 0 && current == delivered;
    }

    // Android 10/11 report global values. Newer systems report the same times per display group.
    // Ignore the per-profile section, which also has a per-user idle time on some builds.
    static long lastUserActivity(BufferedReader lines) throws IOException {
        long latest = -1;
        boolean primary = true;
        for (String line; (line = lines.readLine()) != null;) {
            Matcher group = GROUP.matcher(line);
            if (group.find()) primary = group.group(1).equals("0");
            if (!primary || line.contains("mUserId=") || line.contains("userId=")) continue;
            Matcher activity = ACTIVITY.matcher(line);
            while (activity.find()) {
                try { latest = Math.max(latest, Long.parseLong(activity.group(1))); }
                catch (NumberFormatException invalid) { return -1; }
            }
        }
        return latest;
    }
    private ScreenStandby() {}
}
