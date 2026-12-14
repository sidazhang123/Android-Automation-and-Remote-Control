"""在指定 Android 测试机离屏执行图检对照。构建临时独立包，不安装应用，不调起服务。"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import uuid

from matching_results import read_records, report

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[2] / "tests"))
from phone_lab_server import certificates


def run_isolated(entry):
    """仅运行两种内置离屏测试，始终清理本次传输的临时文件，返回测试输出字节。"""
    if entry not in ("HardwareMatchingLab", "WorkflowLab"):
        raise ValueError("未知的测试入口")
    serial = os.environ["ANDROID_SERIAL"]
    if not serial.strip():
        raise ValueError("须明确设置 ANDROID_SERIAL")
    adb = ["adb", "-s", serial]
    remote = "/data/local/tmp/rc-matching-" + uuid.uuid4().hex + ".apk"
    with tempfile.TemporaryDirectory(prefix="matching-") as tmp:
        work = Path(tmp)
        # 复用独立包构建流程需要的回环测试证书，不启动服务器。
        with tempfile.TemporaryDirectory(dir=work) as keys:
            certificates(work / "ca.pem", Path(keys))
        subprocess.run([sys.executable, "-B", str(HERE / "build.py")], check=True,
                       env=dict(os.environ, RC_PHONE_WORK=tmp))
        apk = work / "app-localhost-debug.apk"
        digest = hashlib.sha256(apk.read_bytes()).hexdigest()
        subprocess.run([*adb, "push", str(apk), remote], check=True)
        try:
            if subprocess.check_output([*adb, "shell", "sha256sum", remote]).split()[0].decode() != digest:
                raise ValueError("传输校验失败")
            data = subprocess.check_output([*adb, "exec-out", "env", "CLASSPATH=" + remote,
                                            "app_process", "/", "dev.lowlatency.rclab." + entry],
                                           timeout=240)
        finally:
            subprocess.run([*adb, "shell", "rm", remote], check=True)
    return data


def run():
    """用随机文件名传输本次构建，核验 SHA-256，仅读回固定测试入口的统计数据。"""
    dest = Path(os.environ["RC_PHONE_WORK"]).resolve()
    dest.mkdir(parents=True, exist_ok=True)
    output = dest / "matching.jsonl"
    if output.exists():
        raise FileExistsError("请为新试次选择空的 RC_PHONE_WORK 目录")
    data = run_isolated("HardwareMatchingLab")
    records = read_records(data.decode("utf-8").splitlines())
    results = report(records)
    with output.open("x", encoding="utf-8", newline="\n") as handle:
        for record in records:
            print(json.dumps(record, separators=(",", ":")), file=handle)
    for method in ("exact", "robust"):
        print(method, results[method]["all"], "digits", results["digits"][method]["all"])
    print(output)


if __name__ == "__main__":
    run()
