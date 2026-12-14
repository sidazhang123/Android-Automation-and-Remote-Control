package dev.lowlatency.remote;

import dev.lowlatency.remote.automation.AutomationScheduler;
import dev.lowlatency.remote.common.Store;
import dev.lowlatency.remote.control.AgentService;
import dev.lowlatency.remote.control.ServicePreferences;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/** 开机任务的独立系统兜底，不占用原有五分钟窗口和十分钟待机检查的闹钟标识。 */
public final class AutomationAlarm extends BroadcastReceiver {
    private static final String DUE="automationAlarmAt",BOOT="automationAlarmBoot";

    /** 构建只交给本应用的回调，携带原始代次与开机编号。 */
    private static PendingIntent intent(Context c,long at,int flags){
        return PendingIntent.getBroadcast(c,42,new Intent(c,AutomationAlarm.class)
            .putExtra(DUE,at).putExtra(BOOT,ServicePreferences.boot(c)),flags|PendingIntent.FLAG_IMMUTABLE);
    }
    /** 进程内精确计时为主。系统权限被撤销时仅兜底闹钟降级。 */
    public static synchronized void schedule(Context c,long target,boolean force) {
        long old=Store.prefs(c).getLong(DUE,0);
        if(!force&&old==target&&Store.prefs(c).getInt(BOOT,-1)==ServicePreferences.boot(c))return;
        AlarmManager manager=c.getSystemService(AlarmManager.class);
        if(target<=0) {
            if(old!=0){
                PendingIntent callback=intent(c,0,PendingIntent.FLAG_NO_CREATE);
                if(callback!=null){manager.cancel(callback);callback.cancel();}
                Store.prefs(c).edit().remove(DUE).remove(BOOT).apply();
            }
            return;
        }
        PendingIntent callback=intent(c,target,PendingIntent.FLAG_CANCEL_CURRENT);
        Store.prefs(c).edit().putLong(DUE,target).putInt(BOOT,ServicePreferences.boot(c)).apply();
        try {
            if(Build.VERSION.SDK_INT<31||manager.canScheduleExactAlarms()){
                manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,target,callback);
                return;
            }
        } catch(SecurityException revoked) { /* 用户刚刚修改了权限。 */ }
        manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,target,callback);
    }
    /** 拒绝旧回调，提前投递时保留原始截止时间，进程被回收时重建在线服务。 */
    @Override public void onReceive(Context c,Intent i) {
        long due=i==null?0:i.getLongExtra(DUE,0);
        synchronized(AgentService.class){
            if(due<=0||due!=Store.prefs(c).getLong(DUE,0)||i.getIntExtra(BOOT,-1)!=ServicePreferences.boot(c)
                ||!AgentService.allowed(c)||!AutomationScheduler.enabled(c))return;
            if(SystemClock.elapsedRealtime()<due)schedule(c,due,true);
            AgentService.startAutomation(c,false);
        }
    }
}
