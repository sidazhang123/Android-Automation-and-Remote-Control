package dev.lowlatency.remote.device;

import android.content.Context;
import android.net.TetheringManager;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

/** 用可控的热点状态和单调时钟覆盖开启、并发开启、拒绝及超时。 */
public final class HotspotControlTest {
    private static void check(int state,int enabledAfter,int expected,int requests){
        WifiManager.state=state;
        WifiManager.enabledAfter=enabledAfter;
        TetheringManager.requests=0;
        int result=HotspotControl.ensure(new Context());
        if(result!=expected||TetheringManager.requests!=requests)
            throw new AssertionError("state="+state+" result="+result+" requests="+TetheringManager.requests);
    }
    public static void main(String[] args){
        check(13,0,HotspotControl.READY,0);
        check(12,5,HotspotControl.READY,0);
        check(11,6,HotspotControl.STARTED,1);
        check(14,4,HotspotControl.STARTED,1);
        check(10,0,HotspotControl.RETRY,0);
        long start=SystemClock.elapsedRealtime();
        check(11,0,HotspotControl.FAILED,1);
        if(SystemClock.elapsedRealtime()-start!=10_000)throw new AssertionError("confirmation deadline");
        TetheringManager.reject=true;
        check(11,0,HotspotControl.RETRY,1);
        System.out.println("Hotspot control tests passed");
    }
}
