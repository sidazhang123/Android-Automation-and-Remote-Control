package dev.lowlatency.remote.device;

import java.io.BufferedReader;
import java.io.StringReader;

public final class ScreenStandbyTest {
    private static void equal(long actual, long expected) {
        if (actual != expected) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
    private static long read(String dump) throws Exception {
        return ScreenStandby.lastUserActivity(new BufferedReader(new StringReader(dump)));
    }
    public static void main(String[] args) throws Exception {
        equal(ScreenStandby.remaining(1000,1000),300000);
        equal(ScreenStandby.remaining(1000,1500),299500);
        equal(ScreenStandby.remaining(1000,31000),270000);
        equal(ScreenStandby.remaining(1000,301000),0);
        equal(ScreenStandby.remaining(1000,400000),0);
        equal(ScreenStandby.CHECK_MS,600000);
        equal(ScreenStandby.MEDIA_LOSS_MS,30000);
        if(ScreenStandby.currentAlarm(0,0)||ScreenStandby.currentAlarm(100,90)
            ||ScreenStandby.currentAlarm(-100,100)||!ScreenStandby.currentAlarm(-100,-100)
            ||!ScreenStandby.currentAlarm(11739546,11739546))
            throw new AssertionError("ignore stale callbacks and accept the MIUI-coalesced current alarm");

        String redmi = " mLastUserActivityTime(excludingAttention)=31706187\n"
            + "Display Group User Activity:\n  displayGroupId=0\n"
            + "  lastUserActivityTime=31693864 (566637 ms ago)\n"
            + "  lastUserActivityTimeNoChangeLights=31706187 (554314 ms ago)\n";
        equal(read(redmi),31706187);
        equal(read(redmi + "  displayGroupId=2\n  lastUserActivityTime=40000000\n"),31706187);
        equal(read("mLastUserActivityTime=100 (25 ms ago)\n  mLastUserActivityTimeNoChangeLights=101\n"
            + " mUserId=10 mLastUserActivityTime=199\n"),101);
        equal(read("displayGroupId=3\n  lastUserActivityTime=40000000\n"),-1);
        equal(read("Permission Denial: can't dump PowerManager\n"),-1);
        System.out.println("Screen standby timing and power-state parsing passed");
    }
}
