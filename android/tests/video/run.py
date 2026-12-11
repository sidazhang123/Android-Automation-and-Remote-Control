"""Run JVM video refresh tests with the JDK and the project's cached webrtc-mirror.aar."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
SOURCE = HERE.parents[1] / "app/src/main/java/dev/lowlatency/remote"


def main():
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
            str(SOURCE / "InputFrameWatch.java"),
            str(SOURCE / "RelayDiagnostics.java"), str(HERE / "VideoRefreshTest.java"), str(HERE / "RelayDiagnosticsTest.java"),
            str(SOURCE / "RelaySetup.java"), str(SOURCE / "SessionEnd.java"), str(HERE / "RelaySetupTest.java"),
        ], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([str(scratch), classes]),
                        "dev.lowlatency.remote.VideoRefreshTest"], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([str(scratch), classes]),
                        "dev.lowlatency.remote.RelayDiagnosticsTest"], check=True)
        subprocess.run(["java", "-cp", os.pathsep.join([str(scratch), classes]),
                        "dev.lowlatency.remote.RelaySetupTest"], check=True)


if __name__ == "__main__":
    main()
