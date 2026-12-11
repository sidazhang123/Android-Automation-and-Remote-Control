"""通过 ./configure.sh 就地配置 Ubuntu 生产服务及其 nginx、systemd 注册项。"""

import argparse
import ctypes
import fcntl
import getpass
import grp
import hashlib
import ipaddress
import os
from pathlib import Path
import pwd
import re
import secrets
import stat
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parent
UNITS = ("new-rc.service", "new-rc-stun.service", "new-rc-renew.service",
         "new-rc-renew.timer", "newrc.slice")
ENABLED = ("new-rc.service", "new-rc-stun.service", "new-rc-renew.timer")
UNIT_DIR = Path("/etc/systemd/system")
NGINX_CONFIG = ROOT / "nginx/new-rc.conf"
LEGACY_SNIPPET = Path("/etc/nginx/snippets/new-rc.conf")
OLD_TMPFILES = Path("/etc/tmpfiles.d/new-rc-device.conf")
# Identify only exact files from the previous packaged deployment (normalized LF and IP).
LEGACY_SHA = {
    "new-rc.service": "3ed6454d9180e3658b48f6687929619b914b2c4ee208a520f4d3976ac1faf2c1",
    "new-rc-stun.service": "625b5cd21985ee84c4291e5723224ea28bf4b7fbbf4b672ee935069ea3b5c4a9",
    "new-rc-renew.service": "4b968d9152273ec3b75dad66eb10b7a17dadc7fd39915c356f484cb85fff8010",
    "new-rc-renew.timer": "d3935099daa36e58c255f2abe7af928e4ab75d02212d5b313e5c048051f1a178",
    "newrc.slice": "c9d05f5d41e700d6da7d03ec59b011a7b23b21e0f792ed40c2b37a9c37192e42",
    "new-rc.conf": "21f377e1b598edf630d0116c0611d540ef195aa9a1bd15a5c7e795d426b85e39",
    "new-rc-device.conf": "ab38f824d6c9361f46b3df04ccf8b0a0264d59b124bf60f5f32482073296e571",
}


def run(*args):
    subprocess.run([str(s) for s in args], check=True)


def atomic(path, data, mode, uid=0, gid=0):
    fd, name = tempfile.mkstemp(prefix="." + path.name + ".", dir=path.parent)
    temp = Path(name)
    try:
        with os.fdopen(fd, "wb") as out:
            out.write(data)
            os.fchown(out.fileno(), uid, gid)
            os.fchmod(out.fileno(), mode)
            out.flush()
            os.fsync(out.fileno())
        temp.replace(path)
    finally:
        temp.unlink(missing_ok=True)


def link(target, path):
    tmp = path.parent / ("." + path.name + "." + secrets.token_hex(8))
    try:
        tmp.symlink_to(target)
        tmp.replace(path)
    finally:
        tmp.unlink(missing_ok=True)


class Changes:
    """Restore files and links if a later nginx/systemd check fails."""

    def __init__(self):
        self.saved = {}

    def remember(self, path):
        if path in self.saved:
            return
        if path.is_symlink():
            old = os.readlink(path)
        elif path.is_file():
            s = path.stat()
            old = (path.read_bytes(), stat.S_IMODE(s.st_mode), s.st_uid, s.st_gid)
        elif not path.exists():
            old = None
        else:
            raise ValueError(f"Expected a file: {path}")
        self.saved[path] = old

    def write(self, path, data, mode=0o644):
        data = data.encode()
        if path.is_symlink():
            raise ValueError(f"Expected an ordinary file: {path}")
        if path.exists() and path.read_bytes() == data and stat.S_IMODE(path.stat().st_mode) == mode:
            return
        self.remember(path)
        atomic(path, data, mode)

    def symlink(self, path, target):
        if path.is_symlink() and os.readlink(path) == str(target):
            return
        self.remember(path)
        link(target, path)

    def restore(self):
        for path, old in reversed(self.saved.items()):
            if old is None:
                path.unlink(missing_ok=True)
            elif isinstance(old, str):
                link(old, path)
            else:
                atomic(path, *old)


def directory(path, mode, uid=0, gid=0):
    if path.is_symlink():
        raise ValueError(f"Expected ordinary directory: {path}")
    path.mkdir(mode=mode, exist_ok=True)
    os.chown(path, uid, gid)
    os.chmod(path, mode)


def traverse(path, groups):
    """Grant search without granting read access to a private home directory."""
    if path.stat().st_mode & 0o001:
        return
    lib = ctypes.CDLL("libacl.so.1", use_errno=True)
    ptr = ctypes.c_void_p
    lib.acl_get_file.argtypes, lib.acl_get_file.restype = [ctypes.c_char_p, ctypes.c_int], ptr
    lib.acl_to_text.argtypes, lib.acl_to_text.restype = [ptr, ptr], ptr
    lib.acl_from_text.argtypes, lib.acl_from_text.restype = [ctypes.c_char_p], ptr
    lib.acl_set_file.argtypes = [ctypes.c_char_p, ctypes.c_int, ptr]
    lib.acl_free.argtypes = [ptr]
    acl_type = 0x8000  # ACL_TYPE_ACCESS on Linux
    fn = os.fsencode(path)

    def checked(result):
        if not result:
            raise OSError(ctypes.get_errno(), "Unable to read/construct traversal ACL", str(path))
        return result

    acl = checked(lib.acl_get_file(fn, acl_type))
    try:
        text = checked(lib.acl_to_text(acl, None))
        try:
            entries = {}
            for line in ctypes.string_at(text).decode().splitlines():
                tag, name, permissions = line.split("#")[0].strip().split(":")
                entries[tag, name] = permissions.strip()
        finally:
            lib.acl_free(text)
    finally:
        lib.acl_free(acl)
    mask = entries.get(("mask", ""), entries["group", ""])
    if all(entries.get(("group", g), "---")[2] == "x" for g in groups) and mask[2] == "x":
        return
    if mask[2] != "x":
        # Increasing the ACL mask must not unmask previously denied execute bits.
        for (tag, name), bits in list(entries.items()):
            if tag == "group" or (tag == "user" and name):
                entries[tag, name] = bits[:2] + "-"
    entries["mask", ""] = mask[:2] + "x"
    owning_group = grp.getgrgid(path.stat().st_gid).gr_name
    for name in groups:
        key = ("group", "" if name == owning_group else name)
        entries[key] = entries.get(key, "---")[:2] + "x"
    content = "\n".join(f"{t}:{n}:{p}" for (t, n), p in entries.items()) + "\n"
    acl = checked(lib.acl_from_text(content.encode()))
    try:
        if lib.acl_set_file(fn, acl_type, acl) != 0:
            raise OSError(ctypes.get_errno(), "Unable to grant traversal", str(path))
    finally:
        lib.acl_free(acl)


def env_value(text, key):
    found = re.findall(rf"^{key}=(.*)$", text, flags=re.M)
    if len(found) > 1:
        raise ValueError(f"Duplicate environment setting: {key}")
    return found[0].strip().strip("\"'") if found else ""


def with_settings(text, values):
    lines = []
    remaining = values.copy()
    for line in text.splitlines():
        key = line.partition("=")[0]
        if key in values:
            if key not in remaining:
                raise ValueError(f"Duplicate environment setting: {key}")
            line = f"{key}={remaining.pop(key)}"
        lines.append(line)
    return "\n".join(lines + [f"{k}={v}" for k, v in remaining.items()]) + "\n"


def read_or_empty(path):
    return path.read_text() if path.exists() else ""


def variables(ip, old):
    values = {
        "RC_LISTEN": "0.0.0.0:3389", "RC_ORIGIN": f"https://{ip}",
        "RC_PORTAL_ORIGIN": f"https://{ip}:3389", "RC_SHARED_TURN_IP": ip,
        "RC_WEB": ROOT / "web", "RC_DATABASE": ROOT / "data/state.sqlite",
        "RC_DEVICE_SOCKET": ROOT / "run/device/device.sock", "RC_TLS_KEY": ROOT / "tls/key.pem",
        "RC_TLS_CERT": ROOT / "tls/fullchain.pem", "RC_PORTAL_PATH": "/new_rc",
    }
    if not old:
        password = os.environ.get("RC_INITIAL_PASSWORD") or getpass.getpass("New portal password: ")
        if not password:
            raise ValueError("A portal password is required for a new installation")
        salt = secrets.token_bytes(16)
        digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000)
        values.update(RC_PORTAL_PASSWORD_HASH=salt.hex() + ":" + digest.hex(),
                      RC_PORTAL_COOKIE_KEY=secrets.token_hex(32), RC_TURN_SECRET=secrets.token_hex(32))
    else:
        for key in ("RC_PORTAL_PASSWORD_HASH", "RC_PORTAL_COOKIE_KEY", "RC_TURN_SECRET"):
            if not env_value(old, key):
                raise ValueError(f"Existing configuration is missing {key}; restore it before continuing")
    previous_ip = env_value(old, "RC_SHARED_TURN_IP")
    stun = env_value(old, "RC_STUN_URLS")
    if not old or not previous_ip:
        values["RC_STUN_URLS"] = f"stun:{ip}:3478"
    elif previous_ip != ip:
        values["RC_STUN_URLS"] = ",".join(f"stun:{ip}:3478" if item.strip() == f"stun:{previous_ip}:3478"
                                          else item for item in stun.split(","))
    return with_settings(old, values)


def nginx_site(path, previous, ip, adopt):
    """保留原站点中的引用位置，核实旧 snippet 后迁移路径；新安装选择唯一的 HTTP 入口。"""
    text = path.read_text()
    directive = f"include {NGINX_CONFIG};"
    paths = {str(NGINX_CONFIG), str(LEGACY_SNIPPET)}
    if previous:
        paths.add(str(Path(previous) / NGINX_CONFIG.relative_to(ROOT)))
    options = "|".join(re.escape(p) for p in paths)
    pattern = rf"""(?m)^[ \t]*include\s+(?P<quote>["']?)(?P<name>{options})(?P=quote)\s*;"""
    matches = list(re.finditer(pattern, text))
    if len(matches) > 1:
        raise ValueError(f"Multiple new-rc includes in {path}; identify the intended entry before configuring.")
    if matches:
        match = matches[0]
        if match["name"] == str(LEGACY_SNIPPET):
            if not LEGACY_SNIPPET.exists() and not LEGACY_SNIPPET.is_symlink():
                raise ValueError(f"Cannot identify missing legacy nginx include: {LEGACY_SNIPPET}")
            identity(LEGACY_SNIPPET, NGINX_CONFIG, previous, ip, adopt)
        start, end = match.span("name")
        return text[:start] + str(NGINX_CONFIG) + text[end:]
    listens = list(re.finditer(r"(?m)^([ \t]*)listen\s+(?:80|[0-9.]+:80)(?:[ \t]+[^;#\n]*)?;[^\n]*$", text))
    defaults = [m for m in listens if "default_server" in m[0].split("#")[0].split(";")[0].split()]
    choices = defaults or listens
    if len(choices) != 1:
        raise ValueError(f"Cannot identify exactly one HTTP server in {path}. Place '{directive}' in the intended server block and rerun.")
    at = choices[0]
    return text[:at.end()] + "\n" + at[1] + directive + text[at.end():]


def identity(path, target, previous, ip, adopt):
    if path.is_symlink():
        linkto = (path.parent / os.readlink(path)).resolve()
        if target is not None and (linkto == target or
                (previous and linkto == Path(previous) / target.relative_to(ROOT))):
            return
    elif not path.exists():
        return
    elif adopt and path.is_file():
        normalized = path.read_text().replace(ip, "__PUBLIC_IP__") if path == LEGACY_SNIPPET else path.read_text()
        if hashlib.sha256(normalized.encode()).hexdigest() == LEGACY_SHA[path.name]:
            return
    raise ValueError(f"Refusing to replace unexpected system entry: {path}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ip", help="Public IPv4; defaults to config/renew.env")
    parser.add_argument("--nginx-site", type=Path, help="Existing business site; remembered on this host")
    parser.add_argument("--adopt-legacy", action="store_true", help="Adopt verified legacy systemd entries and nginx includes")
    parser.add_argument("--no-reload-nginx", action="store_true", help="Validate without reloading nginx during a supervised cutover")
    args = parser.parse_args()
    if os.geteuid() != 0:
        raise ValueError("Run sudo ./configure.sh")
    if not re.fullmatch(r"/[A-Za-z0-9_./-]+", str(ROOT)):
        raise ValueError("The installation path must use letters, digits, _, -, . and /")
    for name in ("bin/signaling", "bin/new-rc-renew", "stun/usr/bin/turnserver"):
        if not os.access(ROOT / name, os.X_OK):
            raise ValueError(f"Missing executable in bundle: {name}")
    if not (ROOT / "web/index.html").is_file():
        raise ValueError("Missing web/index.html")
    directory(ROOT / "config", 0o700)
    config = ROOT / "config/service.env"
    renew = ROOT / "config/renew.env"
    history = ROOT / "config/installed-root"
    site_history = ROOT / "config/installed-nginx-site"
    with (ROOT / "config/.configure.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        old = read_or_empty(config)
        renew_env = read_or_empty(renew)
        ip = str(ipaddress.IPv4Address(args.ip or env_value(renew_env, "RC_PUBLIC_IP")))
        previous = read_or_empty(history).strip()
        links = {UNIT_DIR / u: ROOT / "systemd" / u for u in UNITS}
        old_ip = env_value(renew_env, "RC_PUBLIC_IP") or ip
        for path, target in links.items():
            identity(path, target, previous, old_ip, args.adopt_legacy)
        rendered = {}
        for target in (*links.values(), NGINX_CONFIG):
            t = ROOT / "templates" / target.relative_to(ROOT)
            if target == NGINX_CONFIG:
                t = t.with_suffix(".conf.template")
            rendered[target] = t.read_text().replace("__PROJECT_ROOT__", str(ROOT)).replace("__PUBLIC_IP__", ip)
        if args.adopt_legacy:
            identity(OLD_TMPFILES, None, "", ip, True)
        # Enabling a linked unit by name is not supported by all systemd versions.
        # These are exactly the Wants links requested by the units' [Install] sections.
        wants = {}
        for u in ENABLED:
            boot = "timers.target.wants" if u.endswith(".timer") else "multi-user.target.wants"
            path = UNIT_DIR / boot / u
            if path.exists() or path.is_symlink():
                valid = {(UNIT_DIR / u).resolve(), links[UNIT_DIR / u]}
                if previous:
                    valid.add(Path(previous) / "systemd" / u)
                if not path.is_symlink() or path.resolve() not in valid:
                    raise ValueError(f"Unexpected boot registration: {path}")
            wants[path] = links[UNIT_DIR / u]
        site_name = args.nginx_site or Path(read_or_empty(site_history).strip() or "/etc/nginx/sites-enabled/default")
        if not site_name.is_absolute():
            raise ValueError("--nginx-site must be an absolute path")
        site = site_name.resolve(strict=True)
        new_site = nginx_site(site, previous, old_ip, args.adopt_legacy)
        new_env = variables(ip, old)
        try:
            user = pwd.getpwnam("new-rc")
        except KeyError:
            try:
                grp.getgrnam("new-rc")
            except KeyError:
                run("groupadd", "--system", "new-rc")
            run("useradd", "--system", "--no-create-home", "--gid", "new-rc",
                "--home-dir", "/nonexistent", "--shell", "/usr/sbin/nologin", "new-rc")
            user = pwd.getpwnam("new-rc")
        group = grp.getgrnam("new-rc").gr_gid
        www = grp.getgrnam("www-data").gr_gid
        for ancestor in reversed(ROOT.parents):
            traverse(ancestor, ("new-rc", "www-data"))
        traverse(ROOT, ("new-rc", "www-data"))
        directory(ROOT / "data", 0o700, user.pw_uid, group)
        for suffix in ("", "-wal", "-shm", "-journal"):
            db = ROOT / ("data/state.sqlite" + suffix)
            if db.exists():
                if db.is_symlink() or not db.is_file():
                    raise ValueError(f"Unexpected database path: {db}")
                os.chown(db, user.pw_uid, group)
                os.chmod(db, 0o600)
        directory(ROOT / "run", 0o711)
        directory(ROOT / "run/device", 0o2750, user.pw_uid, www)
        directory(ROOT / "tls", 0o750, 0, group)
        directory(ROOT / "acme", 0o711)
        for d in ("acme/webroot", "acme/webroot/.well-known", "acme/webroot/.well-known/acme-challenge", "nginx", "systemd"):
            directory(ROOT / d, 0o755)
        key = ROOT / "tls/key.pem"
        chain = ROOT / "tls/fullchain.pem"
        account = ROOT / "acme/account.pem"
        for private_file in (key, chain, account):
            if private_file.is_symlink() or (private_file.exists() and not private_file.is_file()):
                raise ValueError(f"Expected a regular file: {private_file}")
        if not key.exists():
            if chain.exists() or old:
                raise ValueError("Existing installation is missing tls/key.pem; restore its private key")
            run("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", key)
        os.chown(key, 0, group)
        os.chmod(key, 0o640)
        if chain.exists():
            os.chown(chain, 0, group)
            os.chmod(chain, 0o640)
        if account.exists():
            os.chown(account, 0, 0)
            os.chmod(account, 0o600)
        cert_ok = chain.exists() and subprocess.run(
            ["openssl", "verify", "-verify_ip", ip, "-purpose", "sslserver", "-untrusted", str(chain), str(chain)],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0
        if args.no_reload_nginx and not cert_ok:
            raise ValueError("Certificate issuance needs an nginx reload; use the normal configure.sh mode")
        changes = Changes()
        try:
            changes.write(config, new_env, 0o600)
            changes.write(renew, with_settings(renew_env, {"RC_PUBLIC_IP": ip}), 0o600)
            for location, content in rendered.items():
                changes.write(location, content)
            for path, dest in links.items():
                changes.symlink(path, dest)
            mode = stat.S_IMODE(site.stat().st_mode)
            changes.write(site, new_site, mode)
            if not cert_ok:
                if not chain.exists():
                    changes.write(NGINX_CONFIG, "location ^~ /.well-known/acme-challenge/ {\n" +
                                  f"    root {ROOT}/acme/webroot;\n    try_files $uri =404;\n}}\n")
                run("nginx", "-t")
                run("systemctl", "reload", "nginx")
                run(ROOT / "bin/new-rc-renew", "--ip", ip, "--state", ROOT / "acme",
                    "--webroot", ROOT / "acme/webroot", "--tls-dir", ROOT / "tls")
                changes.write(NGINX_CONFIG, rendered[NGINX_CONFIG])
            run("nginx", "-t")
            if args.adopt_legacy and OLD_TMPFILES.exists():
                changes.remember(OLD_TMPFILES)
                OLD_TMPFILES.unlink()
            for path, target in wants.items():
                if not path.parent.exists():
                    directory(path.parent, 0o755)
                changes.symlink(path, target)
            run("systemctl", "daemon-reload")
            for unit in ENABLED:
                run("systemctl", "is-enabled", "--quiet", unit)
            if not args.no_reload_nginx:
                run("systemctl", "reload", "nginx")
            changes.write(history, str(ROOT) + "\n", 0o600)
            changes.write(site_history, str(site_name) + "\n", 0o600)
        except BaseException:
            changes.restore()
            subprocess.run(["systemctl", "daemon-reload"])
            if not args.no_reload_nginx and subprocess.run(["nginx", "-t"]).returncode == 0:
                subprocess.run(["systemctl", "reload", "nginx"])
            raise
        print(f"Configured {ROOT}. Run sudo {ROOT}/start.sh to start the services.")


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError, KeyError) as exc:
        sys.exit(str(exc))
