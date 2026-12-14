"""只在临时目录构建独立真机测试 APK，不修改正式工程、签名、服务器或应用数据。"""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
ANDROID = HERE.parents[1]
OLD = "dev.lowlatency.remote"
LAB = "dev.lowlatency.rclab"
NS = "{http://schemas.android.com/apk/res/android}"


def build():
    """复制生产源码并隔离命名空间，只允许 shell 启动测试页，网络仅指向 USB 回环。"""
    base = Path(os.environ["RC_PHONE_WORK"]).resolve()
    cert = base / "ca.pem"
    assert cert.is_file()
    with tempfile.TemporaryDirectory(prefix="lab-src-", dir=base) as folder:
        stage = Path(folder)
        src = stage / "app/src/main"
        shutil.copytree(ANDROID / "app/src/main", src)
        for kind in ("aidl", "java"):
            pkg = src / kind / "dev/lowlatency"
            (pkg / "remote").rename(pkg / "rclab")
        for java in HERE.rglob("*.java"):
            target = src / "java/dev/lowlatency/rclab" / java.relative_to(HERE)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(java, target)
        for file in src.rglob("*"):
            if file.suffix not in (".java", ".xml", ".aidl"):
                continue
            text = file.read_text(encoding="utf-8").replace(OLD, LAB)
            if file.name == "app_name.xml":
                text = text.replace(">rc<",">RC 真机测试<")
            if file.name == "AutomationRegistry.java":
                text = text.replace("new FrameCheckWorkflow()", "new FrameCheckWorkflow(),new dev.lowlatency.rclab.PhoneLab.Follow()")
            file.write_text(text, encoding="utf-8")
        ET.register_namespace("android", NS[1:-1])
        manifest = ET.parse(src / "AndroidManifest.xml")
        root = manifest.getroot()
        assert root.get("package") == LAB
        app = root.find("application")
        app.set(NS+"debuggable","true")
        ET.SubElement(app, "activity", {
            NS+"name":".PhoneLab", NS+"exported":"true", NS+"permission":"android.permission.DUMP",
            NS+"screenOrientation":"portrait", NS+"theme":"@android:style/Theme.Material.Light.NoActionBar"
        })
        manifest.write(src / "AndroidManifest.xml",encoding="utf-8")
        tool = stage / "build_android.py"
        tool.write_text((ANDROID/"build_android.py").read_text(encoding="utf-8").replace(OLD,LAB),encoding="utf-8")
        subprocess.run([sys.executable, "-B", str(tool), "--module", "app", "--work", str(base/"build"),
                        "--deps", os.environ["RC_LAB_DEPS"], "--output", str(base),
                        "--signal-origin", "https://127.0.0.1:19867", "--debug-ca", str(cert)],check=True)


if __name__ == "__main__":
    build()
