"""在临时目录编译真实调度器，替换 Android 时钟、偏好、模块目录与上报出口，无需真机或服务。"""
from runner_test import run as run_runner_test
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import urllib.request

HERE = Path(__file__).resolve().parent
SOURCE = HERE.parents[1] / "app/src/main/java/dev/lowlatency/remote"
JSON_SHA = "518080049ba83181914419d11a25d9bc9833a2d729b6a6e7469fa52851356da8"
JSON_JAR = "json-20180813.jar"
FIXTURES = {
    "android/os/SystemClock.java": """package android.os;
        public final class SystemClock {
            public static long elapsed;
            public static long elapsedRealtime() { return elapsed; }
        }""",
    "android/content/Context.java": """package android.content;
        public class Context {
            public static final int MODE_PRIVATE = 0;
            public final SharedPreferences service = new SharedPreferences();
            public final SharedPreferences journal = new SharedPreferences();
            public Context getApplicationContext() { return this; }
            public Context createDeviceProtectedStorageContext() { return this; }
            public SharedPreferences getSharedPreferences(String key, int mode) { return journal; }
        }""",
    "android/content/SharedPreferences.java": """package android.content;
        public class SharedPreferences {
            public boolean enabled = true;
            public String data;
            public String getString(String key, String other) { return data == null ? other : data; }
            private final java.util.Map<String,Boolean> values=new java.util.HashMap<>();
            public boolean getBoolean(String key, boolean other) {
                return "enabled".equals(key) ? enabled : values.getOrDefault(key,other);
            }
            public boolean contains(String key) { return "sealed".equals(key) || values.containsKey(key); }
            public SharedPreferences putBoolean(String key,boolean value) { values.put(key,value);return this; }
            public SharedPreferences remove(String key) { values.remove(key);return this; }
            public void apply() {}
            public SharedPreferences edit() { return this; }
            public SharedPreferences putString(String key, String value) { data = value; return this; }
            public boolean commit() { return true; }
        }""",
    "android/util/Log.java": """package android.util;
        public class Log { public static int i(String tag,String value){return 0;} public static int w(String tag, String value) { return 0; } }""",
    "Store.java": """package dev.lowlatency.remote.common;
        import android.content.Context;
        import android.content.SharedPreferences;
        public final class Store { public static SharedPreferences prefs(Context c) { return c.service; } }""",
    "ServicePreferences.java": """package dev.lowlatency.remote.control;
        import android.content.Context;
        public final class ServicePreferences {
            public static int count;
            public static int boot(Context c) { return count; }
        }""",
    "AutomationModule.java": """package dev.lowlatency.remote.engine;
        public final class AutomationModule {
            final String value;
            public AutomationModule(String id) { value = id; }
            public String id() { return value; }
            public String name() { return value; }
            public String description() { return value; }
        }""",
    "AutomationRegistry.java": """package dev.lowlatency.remote.automation;
        import dev.lowlatency.remote.engine.AutomationModule;
        import java.util.*;
        final class AutomationRegistry {
            static List<AutomationModule> all() {
                return Arrays.asList(new AutomationModule("a"), new AutomationModule("b"), new AutomationModule("c"));
            }
            static AutomationModule find(String id) {
                for (AutomationModule module : all()) if (module.id().equals(id)) return module;
                return null;
            }
        }
        """,
    "AutomationSync.java": """package dev.lowlatency.remote.automation;
        import android.content.Context;
        import java.util.*;
        final class AutomationSync {
            static final List<String> events = new ArrayList<>();
            static final List<byte[]> images = new ArrayList<>();
            static void event(Context c, String run, String module, String source, String state, String text, int percent, byte[] jpeg) {
                if (c.journal.data == null) throw new AssertionError("事件先于持久化");
                if (jpeg != null) {
                    if (!"success".equals(state) || percent != 100 || !c.journal.data.contains(text))
                        throw new AssertionError("图片应与已持久化的成功终态一起上报");
                    images.add(jpeg);
                }
                events.add(run + ":" + state);
            }
        }"""
}


def json_jar(work):
    """优先使用 Gradle 已缓存的 org.json，无缓存时仅在临时目录下载并核对固定摘要。"""
    gradle = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    cache = gradle / "caches/modules-2/files-2.1/org.json/json/20180813"
    for jar in cache.glob("*/" + JSON_JAR):
        if hashlib.sha256(jar.read_bytes()).hexdigest() == JSON_SHA:
            return jar
    url = "https://repo.maven.apache.org/maven2/org/json/json/20180813/" + JSON_JAR
    with urllib.request.urlopen(url, timeout=30) as reply:
        content = reply.read()
    if hashlib.sha256(content).hexdigest() != JSON_SHA:
        raise ValueError("org.json 摘要不符")
    jar = work / JSON_JAR
    jar.write_bytes(content)
    return jar


def run_case(test):
    """每次使用独立临时目录，编译失败或断言失败直接以非零状态退出。"""
    with tempfile.TemporaryDirectory(prefix="automation-test-") as folder:
        work = Path(folder)
        jar = json_jar(work)
        files = [HERE / (test + ".java")]
        if test == "AutomationSyncTest":
            files.extend((HERE / "sync").glob("*.java"))
        for name, text in FIXTURES.items():
            if test == "AutomationSyncTest" and name == "AutomationSync.java":
                files.append(SOURCE / "automation" / name)
                continue
            path = work / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
            files.append(path)
        files.extend([SOURCE / "common/Json.java", SOURCE / "control/BootPolicy.java"])
        for name in ("AutomationPlan", "AutomationJournal", "AutomationScheduler", "AutomationView"):
            files.append(SOURCE / "automation" / (name + ".java"))
        subprocess.run(["javac", "-encoding", "UTF-8", "--release", "8", "-cp", str(jar),
                        "-d", str(work), *map(str, files)], check=True)
        subprocess.run(["java", "-ea", "-cp", os.pathsep.join((str(work), str(jar))),
                        "dev.lowlatency.remote.automation." + test], check=True)


if __name__ == "__main__":
    run_case("AutomationSchedulerTest")
    run_case("AutomationSyncTest")
    run_runner_test()
