package dev.lowlatency.remote.control;

import dev.lowlatency.remote.common.Store;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

public final class ServicePreferences {
    static final String AUTO="autoStartOnBoot";
    static final String BOOT="serviceBootCount";
    static final String OPEN="resumeOnOpen";
    private static final String HOTSPOT="hotspotOnBoot";
    private static final String HOTSPOT_BOOT="hotspotBootCount";
    private static final String STANDBY_REVISION="standbyRevision";
    private static volatile int cachedBoot=BootPolicy.UNKNOWN;

    static long standbyRevision(Context context){
        return Store.prefs(context).getLong(STANDBY_REVISION,0);
    }
    /** Alarm, owner action and WebSocket transitions share a durable order across process death and reboot. */
    static synchronized long nextStandbyRevision(Context context){
        long next=Math.addExact(standbyRevision(context),1L);
        commit(Store.prefs(context).edit().putLong(STANDBY_REVISION,next));
        return next;
    }

    public static int boot(Context context){
        if(cachedBoot!=BootPolicy.UNKNOWN)return cachedBoot;
        try{cachedBoot=Settings.Global.getInt(context.getContentResolver(),Settings.Global.BOOT_COUNT,BootPolicy.UNKNOWN);}
        catch(RuntimeException unavailable){return BootPolicy.UNKNOWN;}
        return cachedBoot;
    }
    static synchronized boolean auto(Context context){
        SharedPreferences p=Store.prefs(context);
        if(p.contains(AUTO))return p.getBoolean(AUTO,false);
        boolean value=BootPolicy.migratedAutoStart(false,false,p.getBoolean("enabled",false));
        commit(p.edit().putBoolean(AUTO,value));return value;
    }
    static synchronized void setAuto(Context context,boolean selected){
        SharedPreferences p=Store.prefs(context);
        // Freeze the current boot's run intent before changing what the next boot should do.
        reconcile(context,false);
        commit(p.edit().putBoolean(AUTO,selected));
    }
    /** 仅在手机本机设置。关闭开机自启时保留该选项，但不会开启热点。 */
    public static boolean hotspotOnBoot(Context context){
        return Store.prefs(context).getBoolean(HOTSPOT,true);
    }
    public static synchronized void setHotspotOnBoot(Context context,boolean selected){
        commit(Store.prefs(context).edit().putBoolean(HOTSPOT,selected));
    }
    /** 锁屏启动、首次解锁和进程重建共用同一次机会，避免重开主人手动关闭的热点。 */
    static synchronized boolean claimBootHotspot(Context context){
        SharedPreferences p=Store.prefs(context);
        int now=boot(context);
        if(now==BootPolicy.UNKNOWN||p.getInt(BOOT,BootPolicy.UNKNOWN)!=now
            ||p.getInt(HOTSPOT_BOOT,BootPolicy.UNKNOWN)==now||!p.getBoolean("enabled",false)
            ||!auto(context)||!hotspotOnBoot(context))return false;
        commit(p.edit().putInt(HOTSPOT_BOOT,now));
        return true;
    }
    static synchronized boolean resumeOnOpen(Context context){
        SharedPreferences p=Store.prefs(context);
        if(!p.contains(OPEN))commit(p.edit().putBoolean(OPEN,p.getBoolean("enabled",false)));
        return p.getBoolean(OPEN,false);
    }
    static synchronized boolean shouldRestore(Context context,boolean opened){
        return reconcile(context,!opened)||(opened&&resumeOnOpen(context));
    }
    static synchronized boolean reconcile(Context context,boolean broadcast){
        SharedPreferences p=Store.prefs(context);
        int now=boot(context),before=p.getInt(BOOT,BootPolicy.UNKNOWN);
        boolean enabled=p.getBoolean("enabled",false),start=auto(context);
        if(now==BootPolicy.UNKNOWN)return !broadcast&&enabled;
        boolean run=BootPolicy.runAfterBroadcast(enabled,start,before,now);
        if(before!=now){
            // Preserve the previous version's explicit intent before applying this boot's policy.
            resumeOnOpen(context);
            commit(p.edit().putInt(BOOT,now).putBoolean("enabled",run));
        }
        return run;
    }
    static synchronized void runtime(Context context,boolean enabled){
        runtime(context,enabled,enabled);
    }
    static synchronized void runtime(Context context,boolean enabled,boolean resumeOnOpen){
        // Migration must observe the old intent before the first new explicit start/stop.
        auto(context);
        commit(Store.prefs(context).edit().putInt(BOOT,boot(context)).putBoolean("enabled",enabled)
            .putBoolean(OPEN,resumeOnOpen));
    }
    private static void commit(SharedPreferences.Editor edit){
        if(!edit.commit())throw new IllegalStateException("无法保存远控服务设置");
    }
    private ServicePreferences(){}
}
