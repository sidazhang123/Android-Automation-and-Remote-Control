package dev.lowlatency.remote.control;

import android.content.Context;
import android.provider.Settings;
import dev.lowlatency.remote.common.EventLog;
import dev.lowlatency.remote.device.HotspotControl;
import dev.lowlatency.remote.device.RootBridge;

/** 运行真实开机任务，模拟 Root 绑定时取消、重复广播和服务未就绪。 */
public final class BootHotspotTest {
    private static Context fresh(){
        RootBridge.bindings=RootBridge.calls=0;
        RootBridge.onBind=()->{};
        EventLog.last=null;
        Context c=new Context();
        ServicePreferences.setAuto(c,true);
        ServicePreferences.runtime(c,true);
        return c;
    }
    private static void check(int bindings,int calls,EventLog.Event event){
        if(RootBridge.bindings!=bindings||RootBridge.calls!=calls||RootBridge.leases!=0||EventLog.last!=event)
            throw new AssertionError("bindings="+RootBridge.bindings+" calls="+RootBridge.calls+
                " leases="+RootBridge.leases+" event="+EventLog.last);
    }
    public static void main(String[] args){
        Settings.Global.count=33;
        Context c=fresh();
        BootHotspot.run(c,()->false);
        check(0,0,null);
        RootBridge.result=HotspotControl.STARTED;
        BootHotspot.run(c,()->true);
        BootHotspot.run(c,()->true);
        check(1,1,EventLog.Event.HOTSPOT_STARTED);
        Context stopped=fresh();
        RootBridge.onBind=()->ServicePreferences.runtime(stopped,false);
        BootHotspot.run(stopped,()->true);
        check(1,0,null);
        Context optOut=fresh();
        ServicePreferences.setHotspotOnBoot(optOut,false);
        BootHotspot.run(optOut,()->true);
        check(0,0,null);
        RootBridge.result=HotspotControl.READY;
        BootHotspot.run(fresh(),()->true);
        check(1,1,EventLog.Event.HOTSPOT_READY);
        RootBridge.result=HotspotControl.FAILED;
        BootHotspot.run(fresh(),()->true);
        check(1,1,EventLog.Event.HOTSPOT_FAILED);
        RootBridge.result=HotspotControl.RETRY;
        BootHotspot.run(fresh(),()->true);
        check(3,3,EventLog.Event.HOTSPOT_FAILED);
        System.out.println("Boot hotspot worker tests passed");
    }
}
