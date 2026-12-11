"""Build and verify both APKs with JDK 17, Python 3.8+ and the installed Android SDK.

No device install, remote operation, SDK installation or global configuration is performed.
Build caches and local development signing keys live in the explicitly chosen work directory.
"""
import argparse
import hashlib
import io
import os
from pathlib import Path
import shutil
import subprocess
import urllib.request
import urllib.parse
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parent
ARTIFACTS = {
    "webrtc-mirror.aar": ("io/github/webrtc-sdk/android/144.7559.15/android-144.7559.15.aar", "fc7c8d027eb33860ccbb7847988f7f942d44a92d1f575348bba6c0250cde4071"),
    "websocket.jar": ("org/java-websocket/Java-WebSocket/1.6.0/Java-WebSocket-1.6.0.jar", "eae29213e4f16515639c28957200f011b3967fffcada1962cf0255d24919c22f"),
    "slf4j.jar": ("org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar", "a12578dde1ba00bd9b816d388a0b879928d00bab3c83c240f7013bf4196c579a"),
    "core.aar": ("https://jitpack.io/com/github/topjohnwu/libsu/core/6.0.0/core-6.0.0.aar", "a1ca5a8adb9ab11c42b71fc2d2a61b5a95cb4cdd06df0eb8c204c06813c2bb5b"),
    "service.aar": ("https://jitpack.io/com/github/topjohnwu/libsu/service/6.0.0/service-6.0.0.aar", "528bbcc3f057e8b5ea6f69a2deea1e0ff536880602e99e98763d7b74cf1d0659"),
}
NS = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", NS)

def run(*argv):
    subprocess.run([str(x) for x in argv], check=True)

def fetch(deps):
    deps.mkdir(parents=True, exist_ok=True)
    for name, (locator, expected) in ARTIFACTS.items():
        file = deps / name
        if file.is_file() and hashlib.sha256(file.read_bytes()).hexdigest() == expected:
            continue
        urls = [locator] if locator.startswith("https:") else [
            "https://repo.maven.apache.org/maven2/" + locator,
            "https://maven.aliyun.com/repository/central/" + locator,
        ]
        for url in urls:
            try:
                with urllib.request.urlopen(url, timeout=45) as stream, file.with_suffix(".download").open("wb") as dest:
                    shutil.copyfileobj(stream, dest)
                if hashlib.sha256(file.with_suffix(".download").read_bytes()).hexdigest() != expected:
                    raise ValueError("SHA-256 mismatch: " + name)
                file.with_suffix(".download").replace(file)
                break
            except Exception as error:
                if url == urls[-1]:
                    raise
                print("Retrying verified artifact via mirror:", name, type(error).__name__)

def build(module, args):
    tmp = args.work / module
    tmp.mkdir(parents=True, exist_ok=True)
    # Unique run directory keeps interrupted or overlapping builds independent.
    from tempfile import mkdtemp
    scratch = Path(mkdtemp(prefix="build-", dir=tmp))
    classes, gen, dex, assets, res = [scratch / n for n in ("classes", "gen", "dex", "assets", "res")]
    for folder in (classes, gen, dex, assets, res):
        folder.mkdir()
    src = ROOT / module / "src/main"
    buildtools = args.sdk / "build-tools" / args.build_tools
    platform = args.sdk / "platforms" / args.platform
    android = platform / "android.jar"
    def exe(n):
        ext = (".bat" if n in ("apksigner", "d8") else ".exe") if os.name == "nt" else ""
        return buildtools / (n + ext)
    jars = []
    native = {}
    if module == "app":
        for name in ARTIFACTS:
            artifact = args.deps / name
            if name.endswith(".jar"):
                jars.append(artifact)
                continue
            with zipfile.ZipFile(artifact) as aar:
                jar = scratch / (Path(name).stem + ".jar")
                jar.write_bytes(aar.read("classes.jar"))
                jars.append(jar)
                for member in aar.namelist():
                    if member.startswith("jni/") and member.endswith(".so") and (args.abi == "all" or member.split("/")[1] == args.abi):
                        native["lib/" + member[4:]] = aar.read(member)
                    if member.startswith("assets/") and not member.endswith("/"):
                        target = assets / member[7:]
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(aar.read(member))
    if (src / "res").exists():
        shutil.copytree(src / "res", res, dirs_exist_ok=True)
    manifest = ET.parse(src / "AndroidManifest.xml")
    if module == "app":
        for meta in manifest.getroot().find("application").findall("meta-data"):
            key = meta.get("{%s}name" % NS)
            if key == "dev.lowlatency.remote.SIGNAL_ORIGIN":
                meta.set("{%s}value" % NS, args.signal_origin or "self-hosted")
            elif key == "dev.lowlatency.remote.LOCAL_ONLY":
                meta.set("{%s}value" % NS, "true" if args.debug_ca else "false")
    if args.debug_ca and module == "app":
        (res / "raw").mkdir(exist_ok=True)
        (res / "xml").mkdir(exist_ok=True)
        shutil.copyfile(args.debug_ca, res / "raw" / "local_test_ca.pem")
        (res / "xml" / "local_test_network.xml").write_text(
            '<network-security-config><base-config cleartextTrafficPermitted="false"><trust-anchors><certificates src="system"/></trust-anchors></base-config>'
            '<domain-config cleartextTrafficPermitted="false"><domain includeSubdomains="false">localhost</domain>'
            '<domain includeSubdomains="false">127.0.0.1</domain><trust-anchors><certificates src="@raw/local_test_ca"/></trust-anchors></domain-config></network-security-config>',
            encoding="utf-8")
        manifest.getroot().find("application").set("{%s}networkSecurityConfig" % NS, "@xml/local_test_network")
    manifest_path = scratch / "AndroidManifest.xml"
    manifest.write(manifest_path, encoding="utf-8", xml_declaration=True)
    resources = []
    if any(res.rglob("*.*")):
        compiled = scratch / "res.zip"
        run(exe("aapt2"), "compile", "--dir", res, "-o", compiled)
        resources = ["-R", compiled, "--auto-add-overlay"]
    base = scratch / "unsigned.apk"
    run(exe("aapt2"), "link", "-I", android, "-A", assets, "--manifest", manifest_path, "--java", gen,
        "--version-code", "19" if module == "app" else "2", "--version-name", "0.3.16" if module == "app" else "0.2.0", "-o", base, *resources)
    for aidl in (src / "aidl").rglob("*.aidl"):
        run(exe("aidl"), "--omit_invocation", "-I" + str(src / "aidl"), "-p" + str(platform / "framework.aidl"), "-o" + str(gen), aidl)
    source_files = list((src / "java").rglob("*.java")) + list(gen.rglob("*.java"))
    # javac argument files accept quoted forward-slash paths on Windows.
    sources = scratch / "sources.txt"
    sources.write_text("\n".join('"' + x.as_posix() + '"' for x in source_files), encoding="utf-8")
    run("javac", "-J-Dfile.encoding=UTF-8", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options", "-classpath",
        os.pathsep.join(str(x) for x in [android] + jars), "-d", classes, "@" + str(sources))
    appjar = scratch / "main.jar"
    run("jar", "cf", appjar, "-C", classes, ".")
    run(exe("d8"), "--min-api", "29", "--lib", android, "--output", dex, appjar, *jars)
    with zipfile.ZipFile(base, "a", zipfile.ZIP_DEFLATED) as apk:
        for file in dex.glob("*.dex"):
            apk.write(file, file.name)
        for path, data in native.items():
            apk.writestr(path, data)
    aligned = scratch / "aligned.apk"
    run(exe("zipalign"), "-f", "4", base, aligned)
    key = tmp / "local-debug.keystore"
    if not key.exists():
        run("keytool", "-genkeypair", "-keystore", key, "-storepass", "android", "-keypass", "android", "-alias", "debug",
            "-dname", "CN=Isolated local Android debug " + module, "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650", "-noprompt")
    output = args.output / (module + ("-localhost" if module == "app" and args.debug_ca else "") + "-debug.apk")
    run(exe("apksigner"), "sign", "--v4-signing-enabled", "false", "--ks", key, "--ks-key-alias", "debug", "--ks-pass", "pass:android", "--key-pass", "pass:android", "--out", output, aligned)
    run(exe("apksigner"), "verify", "--verbose", output)
    print(module, output, hashlib.sha256(output.read_bytes()).hexdigest())

if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or str(Path(os.environ.get("LOCALAPPDATA",".")) / "Android/Sdk")
    cli.add_argument("--sdk", type=Path, default=Path(sdk))
    cli.add_argument("--platform", default="android-36.1")
    cli.add_argument("--build-tools", default="36.1.0")
    cli.add_argument("--work", type=Path, required=True)
    cli.add_argument("--deps", type=Path)
    cli.add_argument("--output", type=Path, default=ROOT / "dist")
    cli.add_argument("--debug-ca", type=Path, help="Optional local-only TLS public test CA; never use a private key.")
    cli.add_argument("--signal-origin", default="", help="Product HTTPS coordination origin; omit for first-use self-hosted setup.")
    cli.add_argument("--abi", choices=["arm64-v8a","armeabi-v7a","x86_64","x86","all"], default="arm64-v8a")
    cli.add_argument("--module", choices=["app","sample","all"], default="all")
    args = cli.parse_args()
    if args.signal_origin:
        parsed=urllib.parse.urlsplit(args.signal_origin)
        if not (parsed.scheme == "https" and parsed.hostname and parsed.port != 0 and
                parsed.username is None and parsed.password is None and parsed.path in ("","/") and
                "?" not in args.signal_origin and "#" not in args.signal_origin):
            cli.error("--signal-origin requires an HTTPS origin without credentials, path, query or fragment")
        if args.debug_ca and parsed.hostname not in ("localhost","127.0.0.1"):
            cli.error("--debug-ca restricts the signal origin to localhost or 127.0.0.1")
        args.signal_origin="https://"+parsed.netloc
    args.work=args.work.resolve()
    args.deps=(args.deps or args.work / "dependencies").resolve()
    args.output.mkdir(parents=True, exist_ok=True)
    if args.module != "sample":
        fetch(args.deps)
    for module in (["sample","app"] if args.module == "all" else [args.module]):
        build(module,args)
