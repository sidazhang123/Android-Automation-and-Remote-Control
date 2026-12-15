package dev.lowlatency.remote.control;

import android.content.Context;
import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.common.EventLog;
import dev.lowlatency.remote.device.HotspotControl;
import dev.lowlatency.remote.device.RootBridge;
import java.util.function.BooleanSupplier;

/** 开机时单独执行，避免等待 Root 和系统网络组件阻塞远控连接或本机计划。 */
final class BootHotspot {
    /** 停止服务或取消选项后，尚未发出的开启请求一并取消。 */
    static void run(Context context,BooleanSupplier running){
        BooleanSupplier allowed=()->running.getAsBoolean()&&AgentService.allowed(context)
            &&ServicePreferences.auto(context)&&ServicePreferences.hotspotOnBoot(context);
        if(!allowed.getAsBoolean()||!ServicePreferences.claimBootHotspot(context))return;
        RootBridge.Lease lease=RootBridge.retain(false);
        try{
            for(int attempt=0;attempt<3;attempt++){
                if(attempt>0)Thread.sleep(3000);
                if(!allowed.getAsBoolean())return;
                int result;
                try{
                    IPrivilegedOps ops=RootBridge.get(context,10_000);
                    if(!allowed.getAsBoolean())return;
                    result=ops.ensureHotspot();
                }catch(InterruptedException cancelled){
                    throw cancelled;
                }catch(Exception failure){
                    if(RootBridge.failureEvent(failure)==EventLog.Event.ROOT_UNAVAILABLE)break;
                    continue;
                }
                if(result==HotspotControl.RETRY)continue;
                if(result==HotspotControl.READY||result==HotspotControl.STARTED){
                    EventLog.record(context,result==HotspotControl.READY?EventLog.Event.HOTSPOT_READY:EventLog.Event.HOTSPOT_STARTED);
                    return;
                }
                break;
            }
            if(allowed.getAsBoolean())EventLog.record(context,EventLog.Event.HOTSPOT_FAILED);
        }catch(InterruptedException cancelled){
            Thread.currentThread().interrupt();
        }finally{
            lease.release(false);
        }
    }

    private BootHotspot(){}
}
