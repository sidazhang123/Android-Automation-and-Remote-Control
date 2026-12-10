package dev.lowlatency.remote;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A session may dismiss the read-only pairing card. No remote path dismisses owner settings. */
final class OwnerScreen {
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static MainActivity visible;
    private static WeakReference<MainActivity> sleepingHome=new WeakReference<>(null);
    private static CountDownLatch handoff;
    private static boolean permissionPrompt,editing,rotating;
    private static WeakReference<MainActivity> sleepingEditor=new WeakReference<>(null);

    static synchronized void enter(MainActivity page){
        sleepingHome.clear();sleepingEditor.clear();rotating=false;
        visible=page;
        AgentService.localConfiguration();
    }
    static synchronized void permission(boolean value){
        permissionPrompt=value;
        if(value)AgentService.localConfiguration();
        else if(visible==null&&!rotating)AgentService.configurationOpen=false;
    }
    static synchronized void setEditing(Context c,boolean value){
        editing=value;
        if(!value)sleepingEditor.clear();
        if(value)AgentService.localConfiguration();
        // v0.2 stored expansion of the panel as a permanent control blocker.
        if(Store.prefs(c).contains("ownerEditing"))Store.prefs(c).edit().remove("ownerEditing").apply();
    }
    static synchronized void setExternalPrompt(Context c,boolean value){
        if(!value&&!Store.prefs(c).contains("ownerPromptBoot"))return;
        android.content.SharedPreferences.Editor edit=Store.prefs(c).edit();
        if(value){
            AgentService.localConfiguration();
            edit.putInt("ownerPromptBoot",ServicePreferences.boot(c));
        }else edit.remove("ownerPromptBoot");
        if(!edit.commit())throw new IllegalStateException("无法保存本机授权界面状态");
        if(!value&&visible==null&&!rotating)AgentService.configurationOpen=false;
    }
    private static boolean external(Context c){
        android.content.SharedPreferences p=Store.prefs(c);
        if(!p.contains("ownerPromptBoot"))return false;
        int recorded=p.getInt("ownerPromptBoot",BootPolicy.UNKNOWN),current=ServicePreferences.boot(c);
        return current==BootPolicy.UNKNOWN||recorded==BootPolicy.UNKNOWN||recorded==current;
    }
    static synchronized boolean protectedOwner(Context c){
        return BootPolicy.protectsOwner(permissionPrompt||external(c),rotating,visible!=null&&editing,sleepingEditor.get()!=null);
    }
    static synchronized void left(MainActivity page,boolean rotating){
        if(visible!=page)return;
        OwnerScreen.rotating=rotating;
        boolean asleep=!rotating&&!permissionPrompt&&!page.isLeaving()&&!page.getSystemService(PowerManager.class).isInteractive();
        if(asleep){
            if(editing)sleepingEditor=new WeakReference<>(page);
            else sleepingHome=new WeakReference<>(page);
        }else{sleepingHome.clear();sleepingEditor.clear();}
        visible=null;
        // A rotation is followed by a new protected window. Fail closed between activities.
        AgentService.configurationOpen=protectedOwner(page);
        if(handoff!=null){handoff.countDown();handoff=null;}
    }
    static synchronized boolean isEditing(Context context){return editing;}
    static boolean prepare(Context context) throws InterruptedException {
        final MainActivity page;
        final boolean asleep;
        final CountDownLatch wait;
        synchronized(OwnerScreen.class){
            if(protectedOwner(context))return false;
            asleep=visible==null;
            page=asleep?sleepingHome.get():visible;
            if(page==null)return !AgentService.configurationOpen;
            wait=new CountDownLatch(1);handoff=wait;
        }
        main.post(()->{
            synchronized(OwnerScreen.class){
                if(handoff!=wait)return;
                if(protectedOwner(context)){wait.countDown();return;}
                if(asleep&&visible==null&&sleepingHome.get()==page){
                    // The display turned off while the pairing card was on top. Move the already
                    // stopped task behind the launcher before an authorized WakeActivity runs.
                    sleepingHome.clear();page.hideForPairedSession();wait.countDown();return;
                }
                if(visible!=page){wait.countDown();return;}
                page.hideForPairedSession();
            }
        });
        try {
            if(!wait.await(2500,TimeUnit.MILLISECONDS))return false;
            synchronized(OwnerScreen.class){return visible==null&&!protectedOwner(context)&&!AgentService.configurationOpen;}
        } finally { synchronized(OwnerScreen.class){if(handoff==wait)handoff=null;} }
    }
    private OwnerScreen(){}
}
