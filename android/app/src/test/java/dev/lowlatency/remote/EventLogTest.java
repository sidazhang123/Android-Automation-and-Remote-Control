package dev.lowlatency.remote;

import java.time.Instant;
import java.time.ZoneId;

/** Run with a JDK and the Android SDK's android.jar on the classpath. */
public final class EventLogTest {
    private static void require(boolean value) {
        if (!value) throw new AssertionError();
    }

    public static void main(String[] args) {
        long at = Instant.parse("2025-01-02T00:00:00Z").toEpochMilli();
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        String journal = EventLog.append("", EventLog.Event.SERVICE_STARTED, at);
        journal = EventLog.append(journal, EventLog.Event.NETWORK_RETRY, at + 1_000);
        journal = EventLog.append(journal, EventLog.Event.COORDINATOR_ONLINE, at + 2_000);
        require(journal.equals(EventLog.append(journal, EventLog.Event.NETWORK_RETRY, at + 30_000)));
        require(!journal.equals(EventLog.append(journal, EventLog.Event.NETWORK_RETRY, at + 301_000)));
        require(!journal.equals(EventLog.append(journal, EventLog.Event.NETWORK_RETRY, at - 1_000)));
        String visible = EventLog.display(journal, zone);
        require(visible.startsWith("2025-01-02 08:00:02  已连接协调服务"));
        require(visible.endsWith("2025-01-02 08:00:00  远控服务已启动"));
        String blocked = EventLog.append(journal, EventLog.Event.BACKGROUND_START_REJECTED, at + 3_000);
        require(EventLog.display(blocked, zone).contains("Android 拒绝从后台启动前台服务"));
        require(blocked.equals(EventLog.append(blocked, EventLog.Event.BACKGROUND_START_REJECTED, at + 4_000)));
        String corrupt = "private body\n123|something-private\n-1|ROOT_OK\n" + journal;
        require(visible.equals(EventLog.display(corrupt, zone)));
        require(EventLog.append(corrupt, EventLog.Event.ROOT_OK, at + 3_000).indexOf("private") < 0);
        for (int i = 0; i < 200; i++) {
            journal = EventLog.append(journal, EventLog.Event.SESSION_ENDED, at + i * 1_000L);
        }
        require(journal.split("\n").length == EventLog.LIMIT);
        require(journal.length() < 8192);
        require(!EventLog.display(journal, zone).contains("远控服务已启动"));
        require(EventLog.display(journal, zone).split("\n").length == EventLog.LIMIT);
        System.out.println("EventLog timestamp, bounded retention, redaction and retry coalescing passed");
    }
    private EventLogTest() {}
}
