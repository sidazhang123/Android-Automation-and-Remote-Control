"""Minimal OS and HTTPS fixtures used to exercise the production StandbyAlarm receiver."""
ALARM_FIXTURES = {
    "android/R.java": """package android; public final class R { public static class drawable {
        public static final int stat_sys_upload=1; }}""",
    "android/os/Build.java": """package android.os; public class Build {
        public static class VERSION { public static int SDK_INT=33; }}""",
    "android/os/SystemClock.java": """package android.os; public class SystemClock {
        public static long now=1000; public static long elapsedRealtime(){return now;}
        public static void sleep(long millis){now+=millis;} }""",
    "android/os/PowerManager.java": """package android.os; public class PowerManager {
        public static final int PARTIAL_WAKE_LOCK=1;
        public WakeLock newWakeLock(int flag,String name){return new WakeLock();}
        public static class WakeLock {
            public static volatile int held;
            public void setReferenceCounted(boolean value){}
            public void acquire(long deadline){if(deadline<=0)throw new AssertionError();held++;}
            public boolean isHeld(){return held>0;} public void release(){held--;}
        }}""",
    "android/util/Log.java": """package android.util; public class Log {
        public static int i(String t,String m){return 0;} public static int w(String t,String m){return 0;} }""",
    "android/content/Intent.java": """package android.content; import java.util.*;
        public class Intent {
            private String action; private Map<String,Object> extras=new HashMap<>();
            public Intent(Context c,Class<?> type){} public Intent setAction(String s){action=s;return this;}
            public String getAction(){return action;}
            public Intent putExtra(String k,long v){extras.put(k,v);return this;}
            public Intent putExtra(String k,String v){extras.put(k,v);return this;}
            public String getStringExtra(String k){return (String)extras.get(k);}
            public long getLongExtra(String k,long d){return (long)extras.getOrDefault(k,d);}
        }""",
    "android/content/BroadcastReceiver.java": """package android.content; import java.util.concurrent.*;
        public abstract class BroadcastReceiver {
            public abstract void onReceive(Context c,Intent intent);
            public static PendingResult lastResult;
            public final PendingResult goAsync(){return lastResult=new PendingResult();}
            public static class PendingResult {
                public final CountDownLatch done=new CountDownLatch(1);
                public void finish(){done.countDown();}
            }
        }""",
    "android/app/PendingIntent.java": """package android.app; import android.content.*;
        public class PendingIntent {
            public static final int FLAG_IMMUTABLE=1,FLAG_CANCEL_CURRENT=2,FLAG_NO_CREATE=4;
            public final Intent intent; private PendingIntent(Intent i){intent=i;}
            public static PendingIntent getBroadcast(Context c,int n,Intent i,int f){return new PendingIntent(i);}
            public static PendingIntent getActivity(Context c,int n,Intent i,int f){return new PendingIntent(i);}
            public void cancel(){}
        }""",
    "android/app/AlarmManager.java": """package android.app; public class AlarmManager {
        public static final int ELAPSED_REALTIME_WAKEUP=2;
        public static long due; public static int registers; public static PendingIntent alarm;
        public boolean canScheduleExactAlarms(){return true;}
        public void setExactAndAllowWhileIdle(int flag,long time,PendingIntent p){due=time;registers++;alarm=p;}
        public void setAndAllowWhileIdle(int flag,long time,PendingIntent p){setExactAndAllowWhileIdle(flag,time,p);}
        public void cancel(PendingIntent p){alarm=null;}
    }""",
    "android/app/NotificationManager.java": """package android.app; public class NotificationManager {
        public void cancel(int id){} public void notify(int id,Notification n){} }""",
    "android/app/Notification.java": """package android.app; import android.content.*;
        public class Notification { public static class Builder {
            public Builder(Context c,String id){} public Builder setSmallIcon(int v){return this;}
            public Builder setContentTitle(CharSequence v){return this;}
            public Builder setContentText(CharSequence v){return this;}
            public Builder setContentIntent(PendingIntent v){return this;}
            public Builder setOngoing(boolean v){return this;}
            public Builder addAction(int v,String s,PendingIntent p){return this;}
            public Notification build(){return new Notification();}
        }}""",
    "dev/lowlatency/remote/MainActivity.java": """package dev.lowlatency.remote; public class MainActivity {}""",
    "dev/lowlatency/remote/control/AgentService.java": """package dev.lowlatency.remote.control; import android.content.*;
        class AgentService {
            static final String CHANNEL="remote"; static int wakes,automations; static boolean ready;
            static boolean localTaskReady(Context c){return ready;}
            static int flushes;
            static void retryReports(Context c){
                if(android.os.PowerManager.WakeLock.held<=0)throw new AssertionError("flush without CPU lock");
                flushes++;
            }
            static void startPendingAutomation(Context c,long t,long r,boolean pull){if(ServicePreferences.standbyRevision(c)==r&&allowed(c))automations++;}
            static boolean allowed(Context c){return c.device.getBoolean("enabled",false);}
            static void disable(Context c){ServicePreferences.runtime(c,false); StandbyAlarm.cancel(c); StandbyAlarm.reportStop(c);}
            static void fastWindowExpired(Context c,long ticket){throw new AssertionError();}
            static void startPendingWake(Context c,long t,long r){if(ServicePreferences.standbyRevision(c)==r&&allowed(c))wakes++;}
        }""",
    "dev/lowlatency/remote/common/Enrollment.java": """package dev.lowlatency.remote.common; import android.content.*; import java.io.*;
        public class Enrollment {
            public static String last; public static long revision; public static int calls; public static boolean pending,offline;
            public static boolean automation; public static int standbyEvent(Context c,String event,long rev)throws IOException{
                last=event;revision=rev;calls++;if(offline)throw new IOException();return (pending?1:0)|(automation?2:0);
            }
        }""",
}
