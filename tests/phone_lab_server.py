"""真机隔离联测的 HTTPS 和 WSS 入口。只在本机运行真实的 Go 协调器。

设置 RC_TEST_GO 为 Go 可执行文件绝对路径，RC_PHONE_WORK 为本轮临时目录。
运行 py -3 -B tests/phone_lab_server.py，等 ready 出现后将 ca.pem 作为
测试 APK 的 --debug-ca，服务地址为 https://127.0.0.1:19867。
在该目录创建 stop 文件结束。脚本不使用 ADB、不改变系统信任、不加载生产配置。
"""
from datetime import datetime, timedelta, timezone
import http.client
import ipaddress
import os
from pathlib import Path
import ssl
import subprocess
import tempfile
import time

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID


ROOT = Path(__file__).resolve().parents[1]
HOST, PORT = "127.0.0.1", 19867
ORIGIN = f"https://{HOST}:{PORT}"


def build_server(go, folder):
    """按运行机架构编译本仓库协调器，不修改交付的 Linux 文件。"""
    host, arch = subprocess.check_output(
        [go, "env", "GOHOSTOS", "GOHOSTARCH"], cwd=ROOT / "server", text=True
    ).split()
    exe = folder / ("lab.exe" if os.name == "nt" else "lab")
    subprocess.run(
        [go, "build", "-mod=readonly", "-o", exe, "."], check=True, cwd=ROOT / "server",
        env=dict(os.environ, GOOS=host, GOARCH=arch, CGO_ENABLED="0"),
    )
    return exe


def certificates(ca_file, folder):
    """临时 CA 私钥仅留内存。叶证书只适用于回环 IP，服务加载后删除其私钥文件。"""
    now = datetime.now(timezone.utc)
    pem = serialization.Encoding.PEM
    ca_key = ec.generate_private_key(ec.SECP256R1())
    key = ec.generate_private_key(ec.SECP256R1())
    issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Remote phone lab")])

    def profile(name, public, is_ca):
        """为本轮两张证书分配独立序号、用途、密钥标识和短期有效期。"""
        return (x509.CertificateBuilder().issuer_name(issuer).subject_name(name)
                .public_key(public).serial_number(x509.random_serial_number())
                .not_valid_before(now - timedelta(days=1)).not_valid_after(now + timedelta(days=2))
                .add_extension(x509.BasicConstraints(ca=is_ca, path_length=0 if is_ca else None), True)
                .add_extension(x509.SubjectKeyIdentifier.from_public_key(public), False)
                .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), False)
                .add_extension(x509.KeyUsage(digital_signature=True, key_cert_sign=is_ca,
                                             crl_sign=is_ca, content_commitment=False, key_encipherment=False,
                                             data_encipherment=False, key_agreement=False,
                                             encipher_only=False, decipher_only=False), True))

    ca = profile(issuer, ca_key.public_key(), True).sign(ca_key, hashes.SHA256())
    leaf = (profile(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, HOST)]), key.public_key(), False)
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address(HOST))]), False)
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), False)
            .sign(ca_key, hashes.SHA256()))
    cert, secret = folder / "server.pem", folder / "server.key"
    cert.write_bytes(leaf.public_bytes(pem))
    secret.write_bytes(key.private_bytes(pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    with ca_file.open("xb") as out:
        out.write(ca.public_bytes(pem))
    return cert, secret


def wait_for_tls(server, ca_file):
    """只信任本轮 CA。检查真实网页可读，端口占用或进程启动失败均不能误判就绪。"""
    context = ssl.create_default_context(cafile=str(ca_file))
    until = time.monotonic() + 20
    while time.monotonic() < until:
        if server.poll() is not None:
            raise RuntimeError("协调器未启动，请检查端口占用及目录权限")
        conn = http.client.HTTPSConnection(HOST, PORT, timeout=1, context=context)
        try:
            conn.request("GET", "/")
            reply = conn.getresponse()
            if reply.status != 200 or b"automation-panel" not in reply.read():
                raise RuntimeError("协调器未返回预期的控制网页")
            return
        except (ConnectionRefusedError, TimeoutError):
            time.sleep(0.1)
        finally:
            conn.close()
    raise TimeoutError("联测协调器等待超时")


def main():
    """本轮独占信任根和数据库。正常退出或异常时结束子进程并回收临时目录。"""
    go = Path(os.environ["RC_TEST_GO"])
    work = Path(os.environ["RC_PHONE_WORK"])
    if not go.is_absolute() or not go.is_file() or not work.is_absolute():
        raise ValueError("请指定有效的 Go 程序和绝对工作目录")
    work.mkdir(parents=True, exist_ok=True)
    ca, ready, stop = work / "ca.pem", work / "ready", work / "stop"
    if any(p.exists() for p in (ca, ready, stop)):
        raise FileExistsError("请为本轮指定新目录，避免复用旧的临时 CA 或状态文件")
    with tempfile.TemporaryDirectory(prefix="coordinator-", dir=work) as folder:
        scratch = Path(folder)
        exe = build_server(go, scratch)
        cert, key = certificates(ca, scratch)
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith("RC_")}
        env.update(RC_LISTEN=f"{HOST}:{PORT}", RC_ORIGIN=ORIGIN, RC_WEB=str(ROOT / "web"),
                   RC_DATABASE=str(scratch / "lab.sqlite"), RC_TLS_CERT=str(cert), RC_TLS_KEY=str(key))
        server = subprocess.Popen([exe], cwd=scratch, env=env, stdout=subprocess.DEVNULL,
                                  stderr=subprocess.DEVNULL, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        try:
            wait_for_tls(server, ca)
            key.unlink()
            ready.write_text(ORIGIN + "\n", encoding="utf-8")
            print(f"本机联测服务已就绪 {ORIGIN}", flush=True)
            while not stop.exists():
                if server.poll() is not None:
                    raise RuntimeError("联测协调器意外退出")
                time.sleep(0.3)
        finally:
            ready.unlink(missing_ok=True)
            if server.poll() is None:
                server.terminate()
            server.wait(timeout=10)


if __name__ == "__main__":
    main()
