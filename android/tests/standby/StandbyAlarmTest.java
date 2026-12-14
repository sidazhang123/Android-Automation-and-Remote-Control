package dev.lowlatency.remote.control;

import dev.lowlatency.remote.common.Enrollment;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.TimeUnit;

/** Exercises the production receiver, its original system alarm ticket and the OS broadcast handoff. */
public final class StandbyAlarmTest {
    private static final Context device=new Context();
    private static final StandbyAlarm receiver=new StandbyAlarm();
    private static int checks;
    private static void check(boolean condition,String message){
        checks++;
        if(!condition)throw new AssertionError(message);
    }
    private static void deliver(Intent intent)throws Exception{
        BroadcastReceiver.lastResult=null;
        receiver.onReceive(device,intent);
        if(BroadcastReceiver.lastResult!=null){
            check(BroadcastReceiver.lastResult.done.await(2,TimeUnit.SECONDS),"one-shot broadcast must finish");
            check(PowerManager.WakeLock.held==0,"no retained device wake lock");
        }
    }
    public static void main(String[] args)throws Exception{
        ServicePreferences.runtime(device,true);
        device.device.edit().putBoolean("sealed",true).commit();
        StandbyAlarm.enter(device);
        long original=AlarmManager.due;
        check(original==SystemClock.now+600_000 && AlarmManager.registers==1,"schedule next check before enter");
        deliver(device.lastBroadcast);
        check(Enrollment.calls==1 && Enrollment.last.equals("enter") && Enrollment.revision==1,"send one enter");
        check(AgentService.flushes==1,"standby entry flushes within broadcast");
        check(AgentService.wakes==0 && AlarmManager.registers==1,"enter without a request stays asleep");

        SystemClock.now+=5000;
        check(StandbyAlarm.restoreSleeping(device,true),"upgrade can restore an existing deep standby");
        check(AlarmManager.due==original,"upgrade must preserve the original due time");
        deliver(device.lastBroadcast);
        check(Enrollment.calls==2 && Enrollment.last.equals("enter") && Enrollment.revision==2,"announce on in-place upgrade");
        device.lastBroadcast=null;
        check(StandbyAlarm.restoreSleeping(device,false) && device.lastBroadcast==null,"unlock does not repeat enter");

        SystemClock.now=original;
        Intent oldAlarm=AlarmManager.alarm.intent;
        Enrollment.offline=true;
        deliver(oldAlarm);
        check(Enrollment.calls==3 && Enrollment.last.equals("check"),"offline tick only attempts one HTTP");
        check(AlarmManager.due==original+600_000 && AgentService.wakes==0,"offline tick rearms system alarm");
        deliver(oldAlarm);
        check(AgentService.flushes==3,"regular check retries within wake lock");
        check(Enrollment.calls==3,"duplicate alarm cannot consume a new slot");
        Enrollment.offline=false;Enrollment.pending=true;
        SystemClock.now=AlarmManager.due;
        deliver(AlarmManager.alarm.intent);
        check(Enrollment.calls==4 && AgentService.wakes==1,"pending check wakes exactly once");

        StandbyAlarm.enter(device);
        Intent delayedEnter=device.lastBroadcast;
        AgentService.disable(device);
        Intent stop=device.lastBroadcast;
        deliver(delayedEnter);
        check(Enrollment.calls==4,"old enter is discarded after explicit stop");
        deliver(stop);
        check(AgentService.flushes==4,"stop flushes cancellation records");
        check(Enrollment.calls==5 && Enrollment.last.equals("stop") && AgentService.wakes==1,"stop ignores pending");
        check(StandbyAlarm.ticket(device)==0 && AlarmManager.alarm==null,"no alarm after stop");
        ServicePreferences.runtime(device,true);
        long online=ServicePreferences.nextStandbyRevision(device);
        deliver(stop);
        check(AgentService.flushes==4,"stale stop does not flush");
        check(Enrollment.calls==5 && online>Enrollment.revision,"delayed stop cannot replace newer WSS intent");
        // 自动化任务独立于普通远控唤醒。网络失败时本机计划仍到期。
        StandbyAlarm.enter(device);
        Enrollment.offline=true;Enrollment.pending=false;AgentService.ready=true;
        SystemClock.now=AlarmManager.due;
        deliver(AlarmManager.alarm.intent);
        check(AgentService.automations==1&&AgentService.wakes==1,"offline local schedule");
        Enrollment.offline=false;Enrollment.automation=true;AgentService.ready=false;
        SystemClock.now=AlarmManager.due;
        deliver(AlarmManager.alarm.intent);
        check(AgentService.automations==2&&AgentService.wakes==1,"standby automation request without grace");
        Enrollment.pending=true;
        SystemClock.now=AlarmManager.due;
        deliver(AlarmManager.alarm.intent);
        check(AgentService.automations==2&&AgentService.wakes==2,"one foreground wake for simultaneous requests");
        System.out.println(checks+" standby receiver assertions passed");
    }
}
