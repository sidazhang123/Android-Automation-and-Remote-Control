"""Verify TURN over system TLS with ephemeral certificates and loopback listeners."""
from pathlib import Path
import subprocess
import tempfile

here = Path(__file__).resolve().parent
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    stores = [work / name for name in ("trusted.p12", "untrusted.p12")]
    for store in stores:
        subprocess.run(["keytool", "-genkeypair", "-keyalg", "EC", "-groupname", "secp256r1",
                        "-alias", "relay", "-keystore", str(store), "-storetype", "PKCS12",
                        "-storepass", "testpass", "-dname", "CN=localhost",
                        "-ext", "SAN=DNS:localhost", "-validity", "1", "-noprompt"], check=True)
    source = here.parents[1] / "app/src/main/java/dev/lowlatency/remote/control/SystemTlsTurn.java"
    subprocess.run(["javac", "-encoding", "UTF-8", "-d", tmp, str(source), str(here / "SystemTlsTurnTest.java")], check=True)
    subprocess.run(["java", "-cp", tmp, "-Djavax.net.ssl.trustStore="+str(stores[0]),
                    "-Djavax.net.ssl.trustStorePassword=testpass", "dev.lowlatency.remote.control.SystemTlsTurnTest",
                    *map(str, stores)], check=True)
