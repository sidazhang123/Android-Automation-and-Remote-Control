"""验证 Java 包路径、核心依赖方向和已安装应用使用的组件名。"""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


MAIN = Path(__file__).resolve().parents[1] / "app/src/main"
APP = "dev.lowlatency.remote"
JAVA = MAIN / "java"
ROOT = JAVA / APP.replace(".", "/")
ANDROID = "{http://schemas.android.com/apk/res/android}"


class ArchitectureTest(unittest.TestCase):
    def test_packages(self):
        for path in ROOT.rglob("*.java"):
            with self.subTest(source=path.name):
                expected = ".".join(path.parent.relative_to(JAVA).parts)
                self.assertIn("package " + expected + ";", path.read_text(encoding="utf-8").splitlines())

    def test_dependencies(self):
        # 由注册表组装具体流程。引擎、公用工具和设备层不依赖业务流程或会话。
        forbidden = {
            "common": {"automation", "control", "device", "engine", "workflows"},
            "device": {"automation", "control", "engine", "workflows"},
            "engine": {"automation", "control", "workflows"},
            "control": {"workflows"},
            "workflows": {"automation", "control"},
        }
        pattern = re.compile(r"^import (?:static )?" + re.escape(APP) + r"\.(\w+)\.", re.M)
        for group, excluded in forbidden.items():
            sources = list((ROOT / group).rglob("*.java"))
            self.assertTrue(sources, group)
            for path in sources:
                with self.subTest(source=path.name):
                    imports = set(pattern.findall(path.read_text(encoding="utf-8")))
                    self.assertFalse(imports & excluded, imports & excluded)

    def test_components(self):
        manifest = ET.parse(MAIN / "AndroidManifest.xml").getroot()
        self.assertEqual(manifest.get("package"), APP)
        components = set()
        for item in manifest.find("application"):
            if item.tag not in {"activity", "service", "receiver", "provider"}:
                continue
            name = item.get(ANDROID + "name")
            full = APP + name if name.startswith(".") else name
            components.add(full)
            self.assertTrue((JAVA / (full.replace(".", "/") + ".java")).is_file(), full)
        for name in ("MainActivity", "ApiService", "RemoteIme", "RemoteTextService", "AutomationAlarm"):
            self.assertIn(APP + "." + name, components)
        for path in ROOT.glob("*.java"):
            self.assertIn(APP + "." + path.stem, components, "根包仅保留 Android 组件入口")


if __name__ == "__main__":
    unittest.main()
