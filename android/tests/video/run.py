"""使用缓存的 WebRTC 运行画面恢复、触控、图像检查及共享镜像 JVM 测试。"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile
from capture_fixtures import CAPTURE_FIXTURES


HERE = Path(__file__).resolve().parent
SOURCE = HERE.parents[1] / "app/src/main/java/dev/lowlatency/remote"


def main():
    """在临时目录编译测试和依赖，不生成 APK 或接触手机。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--deps", type=Path, required=True,
                        help="The dependency directory used with build_android.py --deps")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as folder:
        scratch = Path(folder)
        with zipfile.ZipFile(args.deps / "webrtc-mirror.aar") as aar:
            classes = aar.extract("classes.jar", scratch)
        subprocess.run([
            "javac", "-encoding", "UTF-8", "-cp", classes, "-d", str(scratch),
            str(SOURCE / "ScreenFrameClock.java"), str(SOURCE / "RefreshEncoderFactory.java"),
            str(SOURCE / "InputFrameWatch.java"), str(SOURCE / "ContactSet.java"),
            str(SOURCE / "PixelPattern.java"), str(SOURCE / "SimilarPattern.java"), str(HERE / "ScreenToolsTest.java"),
            str(SOURCE / "RelayDiagnostics.java"), str(HERE / "VideoRefreshTest.java"), str(HERE / "RelayDiagnosticsTest.java"),
            str(SOURCE / "RelaySetup.java"), str(SOURCE / "SessionEnd.java"), str(HERE / "RelaySetupTest.java"),
        ], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([str(scratch), classes]),
                        "dev.lowlatency.remote.VideoRefreshTest"], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([str(scratch), classes]),
                        "dev.lowlatency.remote.RelayDiagnosticsTest"], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([str(scratch), classes]),
                        "dev.lowlatency.remote.RelaySetupTest"], check=True)
        subprocess.run(["java", "-cp", str(scratch), "dev.lowlatency.remote.ScreenToolsTest"], check=True)
        # 替身与真实 WebRTC 分开编译，防止同名类遮盖上面的原生接口测试。
        fixtures = scratch / "capture"
        files = []
        for name, content in CAPTURE_FIXTURES.items():
            path = fixtures / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
            files.append(str(path))
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(fixtures), *files,
                        str(SOURCE / "RootBridge.java"), str(SOURCE / "RootDisplay.java"),
                        str(SOURCE / "ScreenController.java"), str(SOURCE / "ImageInspector.java"), str(SOURCE / "PixelPattern.java"), str(SOURCE / "SimilarPattern.java"),
                        str(SOURCE / "ScreenCaptureService.java"), str(HERE / "SharedCaptureTest.java"),
                        str(SOURCE / "WorkflowTasks.java"), str(SOURCE / "WorkflowProcess.java"),
                        str(HERE / "WorkflowTasksTest.java")], check=True)
        subprocess.run(["java", "-cp", str(fixtures), "dev.lowlatency.remote.SharedCaptureTest"], check=True)
        subprocess.run(["java", "-cp", str(fixtures), "dev.lowlatency.remote.WorkflowTasksTest"], check=True, timeout=15)


if __name__ == "__main__":
    main()
