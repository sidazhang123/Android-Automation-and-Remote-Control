"""Run host-only policy tests with a JDK. No Android device, APK, root or server is used."""
import argparse
from pathlib import Path
import subprocess
import tempfile

HERE=Path(__file__).resolve().parent
SRC=HERE.parents[1]/"app/src/main/java/dev/lowlatency/remote"
FIXTURES={
    "dev/lowlatency/remote/IPrivilegedOps.java": """package dev.lowlatency.remote;
        public interface IPrivilegedOps {int ensureHotspot();}""",
    "dev/lowlatency/remote/common/EventLog.java": """package dev.lowlatency.remote.common;
        public class EventLog {
            public enum Event {HOTSPOT_STARTED,HOTSPOT_READY,HOTSPOT_FAILED,ROOT_UNAVAILABLE}
            public static Event last;
            public static void record(android.content.Context c,Event event){last=event;}
        }""",
    "dev/lowlatency/remote/device/RootBridge.java": """package dev.lowlatency.remote.device;
        import dev.lowlatency.remote.IPrivilegedOps;
        import dev.lowlatency.remote.common.EventLog;
        public class RootBridge {
            public static int leases,calls,bindings,result;
            public static Runnable onBind=()->{};
            public static class Lease {
                public void release(boolean keep){if(keep)throw new AssertionError();leases--;}
            }
            public static Lease retain(boolean remote){if(remote)throw new AssertionError();leases++;return new Lease();}
            public static IPrivilegedOps get(android.content.Context c,long timeout)throws Exception{
                bindings++;
                onBind.run();
                return ()->{calls++;return result;};
            }
            public static EventLog.Event failureEvent(Throwable t){return EventLog.Event.ROOT_UNAVAILABLE;}
        }""",
    "android/net/wifi/WifiManager.java": """package android.net.wifi;
        public class WifiManager {
            public static int state,enabledAfter;
            public int getWifiApState(){
                if(enabledAfter>0&&--enabledAfter==0)state=13;
                return state;
            }
        }""",
    "android/net/TetheringManager.java": """package android.net;
        import java.util.concurrent.Executor;
        public class TetheringManager {
            public static final int TETHERING_WIFI=0;
            public static int requests;
            public static boolean reject;
            public static class TetheringRequest {
                public static class Builder {
                    public Builder(int kind){if(kind!=TETHERING_WIFI)throw new AssertionError();}
                    public TetheringRequest build(){return new TetheringRequest();}
                }
            }
            public interface StartTetheringCallback {void onTetheringFailed(int code);}
            public void startTethering(TetheringRequest req,Executor executor,StartTetheringCallback cb){
                requests++;
                if(reject)executor.execute(()->cb.onTetheringFailed(1));
            }
        }""",
    "android/os/BatteryManager.java": """package android.os;
        public class BatteryManager {
            public static final int BATTERY_PROPERTY_CAPACITY=4;
            public static int value,reads;
            public int getIntProperty(int key){
                if(key!=BATTERY_PROPERTY_CAPACITY)throw new AssertionError();
                reads++;
                return value;
            }
        }""",
    "android/content/Context.java": """package android.content;
        public class Context {
            public final SharedPreferences device=new SharedPreferences();
            public Object getContentResolver(){return this;}
            public Context getApplicationContext(){return this;}
            public Intent lastBroadcast;
            public void sendBroadcast(Intent intent){lastBroadcast=intent;}
            public <T> T getSystemService(Class<T> kind){
                try{return kind.getConstructor().newInstance();}catch(Exception e){throw new AssertionError(e);}
            }
        }""",
    "android/content/SharedPreferences.java": """package android.content;
        import java.util.*;
        public class SharedPreferences {
            private final Map<String,Object> entries=new HashMap<>();
            public boolean contains(String k){return entries.containsKey(k);}
            public boolean getBoolean(String k,boolean d){return (boolean)entries.getOrDefault(k,d);}
            public int getInt(String k,int d){return (int)entries.getOrDefault(k,d);}
            public long getLong(String k,long d){return (long)entries.getOrDefault(k,d);}
            public Editor edit(){return new Editor();}
            public final class Editor {
                private final Map<String,Object> writes=new HashMap<>();
                public Editor putBoolean(String k,boolean v){writes.put(k,v);return this;}
                public Editor putInt(String k,int v){writes.put(k,v);return this;}
                public Editor putLong(String k,long v){writes.put(k,v);return this;}
                public Editor remove(String k){entries.remove(k);return this;}
                public void apply(){commit();}
                public boolean commit(){entries.putAll(writes);return true;}
            }
        }""",
    "android/provider/Settings.java": """package android.provider;
        public final class Settings { public static final class Global {
            public static final String BOOT_COUNT="boot_count"; public static int count;
            public static int getInt(Object resolver,String key,int fallback){return count;}
        }}""",
    "dev/lowlatency/remote/common/Store.java": """package dev.lowlatency.remote.common;
        import android.content.*;
        public final class Store { public static SharedPreferences prefs(Context c){return c.device;} }""",
}
from alarm_fixtures import ALARM_FIXTURES

def main():
    cli=argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--work",type=Path)
    args=cli.parse_args()
    if args.work:
        args.work.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.work) as folder:
        scratch=Path(folder)
        fixture_files=[]
        for relative,source in (FIXTURES | ALARM_FIXTURES).items():
            f=scratch/relative
            f.parent.mkdir(parents=True,exist_ok=True)
            f.write_text(source,encoding="utf-8")
            fixture_files.append(f)
        subprocess.run(["javac","-encoding","UTF-8","-d",str(scratch), *map(str, fixture_files),
                        str(SRC/"common/StandbyBattery.java"),str(HERE/"StandbyBatteryTest.java"),
                        str(SRC/"control/BootPolicy.java"),str(SRC/"control/ServicePreferences.java"),str(HERE/"StandbyPolicyTest.java"),
                        str(SRC/"device/HotspotControl.java"),str(HERE/"HotspotControlTest.java"),
                        str(SRC/"control/BootHotspot.java"),str(HERE/"BootHotspotTest.java"),
                        str(SRC/"device/ScreenStandby.java"),str(HERE/"ScreenStandbyTest.java"),
                        str(SRC/"control/StandbyAlarm.java"),str(HERE/"StandbyAlarmTest.java"),
                        str(SRC/"control/ShutdownRequest.java"),str(HERE/"ShutdownRequestTest.java")],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.common.StandbyBatteryTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.control.StandbyPolicyTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.device.HotspotControlTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.control.BootHotspotTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.device.ScreenStandbyTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.control.StandbyAlarmTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.control.ShutdownRequestTest"],check=True)

if __name__=="__main__":
    main()
