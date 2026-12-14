package dev.lowlatency.remote;

import dev.lowlatency.remote.control.AgentService;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action=intent==null?null:intent.getAction();
        if(Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)||Intent.ACTION_BOOT_COMPLETED.equals(action)||Intent.ACTION_USER_UNLOCKED.equals(action))
            AgentService.onBootEvent(context,action);
        else if(Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))
            AgentService.restore(context,false);
    }
}
