package dev.lowlatency.remote.control;

import android.content.Context;
import dev.lowlatency.remote.automation.AutomationScheduler;
import dev.lowlatency.remote.automation.AutomationSyncTest;

/** 同步测试替身。 */
public final class AgentService {
    public static boolean allowed(Context c){return c.service.enabled;}
    public static void stopAutomation(Context c,String run){
        AutomationScheduler.cancelQueued(c,run);
        AutomationSyncTest.record("stop:"+run);
    }
    public static void automationChanged(Context c){}
}
