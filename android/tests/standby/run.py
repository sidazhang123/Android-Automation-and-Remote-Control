"""Run host-only policy tests with a JDK. No Android device, APK, root or server is used."""
import argparse
from pathlib import Path
import subprocess
import tempfile

HERE=Path(__file__).resolve().parent
SRC=HERE.parents[1]/"app/src/main/java/dev/lowlatency/remote"
FIXTURES={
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
    "dev/lowlatency/remote/Store.java": """package dev.lowlatency.remote;
        import android.content.*;
        final class Store { static SharedPreferences prefs(Context c){return c.device;} }""",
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
                        str(SRC/"BootPolicy.java"),str(SRC/"ServicePreferences.java"),str(HERE/"StandbyPolicyTest.java"),
                        str(SRC/"ScreenStandby.java"),str(HERE/"ScreenStandbyTest.java"),
                        str(SRC/"StandbyAlarm.java"),str(HERE/"StandbyAlarmTest.java"),
                        str(SRC/"ShutdownRequest.java"),str(HERE/"ShutdownRequestTest.java")],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.StandbyPolicyTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.ScreenStandbyTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.StandbyAlarmTest"],check=True)
        subprocess.run(["java","-cp",str(scratch),"dev.lowlatency.remote.ShutdownRequestTest"],check=True)

if __name__=="__main__":
    main()
