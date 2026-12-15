package dev.lowlatency.remote.device;

import android.content.Context;
import android.net.TetheringManager;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/** 在 Root 助手的 Binder 线程中开启系统 Wi-Fi 网络共享。不会读取或重写热点配置。 */
public final class HotspotControl {
    public static final int READY=1, STARTED=2, RETRY=0, FAILED=-1;
    // WifiManager 的 WIFI_AP_STATE_* 在目标系统上只有系统接口可见。
    private static final int DISABLED=11, ENABLING=12, ENABLED=13, ERROR=14;
    private static final long CONFIRM_MS=10_000;

    /** 系统接受请求时射频可能尚未就绪。以热点实际开启为准，状态不明时不重复提交。 */
    static int ensure(Context context){
        try{
            WifiManager wifi=context.getSystemService(WifiManager.class);
            if(wifi==null)return RETRY;
            Method readState=WifiManager.class.getMethod("getWifiApState");
            int state=(int)readState.invoke(wifi);
            if(state==ENABLED)return READY;
            boolean starting=state==ENABLING;
            AtomicBoolean rejected=new AtomicBoolean();
            if(!starting){
                if(state!=DISABLED&&state!=ERROR)return RETRY;
                TetheringManager manager=context.getSystemService(TetheringManager.class);
                if(manager==null)return RETRY;
                TetheringManager.TetheringRequest request=
                    new TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI).build();
                manager.startTethering(request,Runnable::run,new TetheringManager.StartTetheringCallback(){
                    @Override public void onTetheringFailed(int error){rejected.set(true);}
                });
            }
            long deadline=SystemClock.elapsedRealtime()+CONFIRM_MS;
            do{
                state=(int)readState.invoke(wifi);
                if(state==ENABLED)return starting?READY:STARTED;
                if(!starting&&rejected.get()&&state!=ENABLING)return RETRY;
                SystemClock.sleep(200);
            }while(SystemClock.elapsedRealtime()<deadline);
            return FAILED;
        }catch(ReflectiveOperationException|SecurityException|LinkageError unavailable){
            return FAILED;
        }catch(RuntimeException unavailable){
            return RETRY;
        }
    }

    private HotspotControl(){}
}
