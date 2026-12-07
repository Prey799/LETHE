"""Root-only adapter for positively identified LETHE-owned server configurations."""
import base64
import copy
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import time

from access_core import ACCESS_ID

AUTH_IMPORT = "/etc/lethe-access/friends.caddy"
ROUTE_IMPORT = "/etc/lethe-access/route.caddy"


class AdapterError(Exception):
    pass


def command(args):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=45)
    if result.returncode:
        raise AdapterError("Server command failed: " + Path(args[0]).name)
    return result.stdout


def safe_regular(path, must_exist=True, max_size=4 * 1024 * 1024):
    path = Path(path)
    if any(p.is_symlink() for p in (path, *path.parents)):
        raise AdapterError("Symlink in managed configuration path")
    if path.exists() and not path.is_file():
        raise AdapterError("Configuration is not a regular file")
    if must_exist and (not path.is_file() or (max_size is not None and path.stat().st_size > max_size)):
        raise AdapterError("Configuration is missing or too large")
    return path


def atomic_write(path, data, mode=0o640, uid=0, gid=0):
    path = Path(path)
    safe_regular(path, False)
    temporary = path.with_name(path.name + ".lethe-" + secrets.token_hex(8))
    try:
        fd = os.open(temporary, os.O_CREAT | os.O_EXCL | os.O_WRONLY, mode)
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, mode)
        if hasattr(os, "chown"):
            os.chown(temporary, uid, gid)
        os.replace(temporary, path)
    finally:
        if temporary.exists():
            temporary.unlink()


def walk_dicts(value):
    if isinstance(value, dict):
        yield value
        for child in value.values():
            yield from walk_dicts(child)
    elif isinstance(value, list):
        for child in value:
            yield from walk_dicts(child)


def caddy_auth(config):
    handlers = [node for node in walk_dicts(config) if node.get("handler") == "forward_proxy"]
    if len(handlers) != 1 or not isinstance(handlers[0].get("auth_credentials"), list) or not handlers[0]["auth_credentials"]:
        raise AdapterError("Expected one authenticated forward_proxy handler")
    return handlers[0]["auth_credentials"]


def encode_auth(name, password):
    return base64.b64encode(base64.b64encode((name + ":" + password).encode())).decode()


def auth_username(value):
    try:
        return base64.b64decode(base64.b64decode(value, validate=True), validate=True).decode().split(":", 1)[0]
    except Exception:
        raise AdapterError("Unrecognized existing proxy credential encoding")


def add_json_user(config, account_id, password):
    result = copy.deepcopy(config)
    credentials = caddy_auth(result)
    name = "friend_" + account_id
    if any(auth_username(value) == name for value in credentials):
        raise AdapterError("Account already exists in TCP configuration")
    credentials.append(encode_auth(name, password))
    return result


def remove_json_user(config, account_id):
    result = copy.deepcopy(config)
    credentials = caddy_auth(result)
    name = "friend_" + account_id
    credentials[:] = [value for value in credentials if auth_username(value) != name]
    if not credentials:
        raise AdapterError("Refusing to remove the last proxy credential")
    return result


def inject_imports(text):
    auth_count, route_count = text.count("import " + AUTH_IMPORT), text.count("import " + ROUTE_IMPORT)
    if auth_count == route_count == 1:
        return text
    if auth_count or route_count:
        raise AdapterError("Partial or duplicate activation imports require review")
    matches = list(re.finditer(r"(?m)^([ \t]*)forward_proxy[ \t]*\{[ \t]*$", text))
    if len(matches) != 1:
        raise AdapterError("Expected one plain forward_proxy block")
    match = matches[0]
    indent = match.group(1)
    replacement = indent + "# LETHE-ACCESS-v1\n" + indent + "import " + ROUTE_IMPORT + "\n" + match.group(0) + "\n" + indent + "    import " + AUTH_IMPORT
    return text[:match.start()] + replacement + text[match.end():]


def route_text():
    return """# Managed by LETHE Access v1; no administrative API is exposed.
handle /lethe-access/v1/* {
    reverse_proxy 127.0.0.1:9284 {
        header_up X-Lethe-Client-IP {http.request.remote.host}
        header_up X-Lethe-Proto https
        header_up -X-Forwarded-For
    }
}
"""


def route_json(domain):
    return {"@id": "lethe-access-v1", "match": [{"host": [domain], "path": ["/lethe-access/v1/*"]}],
            "handle": [{"handler": "reverse_proxy", "upstreams": [{"dial": "127.0.0.1:9284"}],
                        "headers": {"request": {"set": {"X-Lethe-Client-IP": ["{http.request.remote.host}"],
                                                          "X-Lethe-Proto": ["https"]}, "delete": ["X-Forwarded-For"]}}}], "terminal": True}


def inject_json_route(config, domain):
    result = copy.deepcopy(config)
    candidates = [server for server in result.get("apps", {}).get("http", {}).get("servers", {}).values()
                  if any(node.get("handler") == "forward_proxy" for node in walk_dicts(server))]
    if len(candidates) != 1:
        raise AdapterError("Expected one owned proxy listener")
    routes = candidates[0].setdefault("routes", [])
    existing = [r for r in routes if r.get("@id") == "lethe-access-v1"]
    if existing and existing != [route_json(domain)]:
        raise AdapterError("Activation route was modified")
    if not existing:
        routes.insert(0, route_json(domain))
    verify_route_order(result)
    return result


def verify_route_order(config):
    """Caddy's directive sorting must put activation before probe_resistance."""
    matches = []
    for server in config.get("apps", {}).get("http", {}).get("servers", {}).values():
        sequence = []
        def visit(value, activation=False):
            if isinstance(value, dict):
                activation = activation or any("/lethe-access/v1/*" in match.get("path", []) for match in value.get("match", []) if isinstance(match, dict))
                if value.get("handler") == "forward_proxy":
                    sequence.append("proxy")
                if activation and value.get("handler") == "reverse_proxy" and any(u.get("dial") == "127.0.0.1:9284" for u in value.get("upstreams", [])):
                    sequence.append("activation")
                for key in ("routes", "handle"):
                    if key in value:
                        visit(value[key], activation)
            elif isinstance(value, list):
                for child in value:
                    visit(child, activation)
        visit(server)
        if "activation" in sequence:
            matches.append(sequence)
    if len(matches) != 1 or matches[0].count("activation") != 1 or "proxy" not in matches[0] or matches[0].index("activation") > matches[0].index("proxy"):
        raise AdapterError("Activation route does not precede the proxy handler")


def udp_users(config):
    inbounds = [entry for entry in config.get("inbounds", []) if entry.get("type") == "hysteria2" and entry.get("tag") == "lethe-http3"]
    if len(inbounds) != 1 or not isinstance(inbounds[0].get("users"), list) or not inbounds[0]["users"]:
        raise AdapterError("Expected an existing owned Hysteria2 inbound")
    return inbounds[0]["users"]


class Adapter:
    def __init__(self, layout, run=command, backups=Path("/var/backups/lethe-access")):
        self.layout, self.run, self.backups = layout, run, Path(backups)
        safe_regular(layout['caddyConfig'])
        safe_regular(layout['caddyBinary'], max_size=None)
        if layout.get("udpConfig"):
            safe_regular(layout["udpConfig"])
            safe_regular(layout["udpBinary"], max_size=None)
        self.caddy = Path(layout["caddyConfig"])
        self.auth = Path(layout.get("friendsFile", AUTH_IMPORT))
        self.route = Path(layout.get("routeFile", ROUTE_IMPORT))

    def _json(self, path):
        return json.loads(safe_regular(path).read_text())

    def install_route(self, domain):
        if self.layout["format"] == "caddyfile":
            main = inject_imports(self.caddy.read_text())
            changes = {self.route: route_text().encode()}
            if not self.auth.exists():
                changes[self.auth] = b"# LETHE Access accounts. Original owner credentials remain in the main Caddyfile.\n"
            changes[self.caddy] = main.encode()
        else:
            changes = {self.caddy: json.dumps(inject_json_route(self._json(self.caddy), domain), indent=2).encode()}
        self.apply(changes, [self.layout["caddyUnit"]], check_route=True)

    def add(self, account_id, tcp_password, udp_password=None):
        self._check_id(account_id)
        if not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", tcp_password):
            raise AdapterError("Invalid generated password")
        if self.layout["format"] == "caddyfile":
            content = safe_regular(self.auth).read_text()
            if re.search(r"(?m)^\s*basic_auth friend_" + account_id + r"\s", content):
                raise AdapterError("Account already exists")
            changes = {self.auth: (content.rstrip() + "\nbasic_auth friend_" + account_id + " " + tcp_password + "\n").encode()}
        else:
            changes = {self.caddy: json.dumps(add_json_user(self._json(self.caddy), account_id, tcp_password), indent=2).encode()}
        units = [self.layout["caddyUnit"]]
        if udp_password:
            if not self.layout.get("udpConfig") or not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", udp_password):
                raise AdapterError("Invalid UDP configuration/password")
            udp = self._json(self.layout["udpConfig"])
            users = udp_users(udp)
            if any(user.get("name") == "friend_" + account_id for user in users):
                raise AdapterError("UDP account already exists")
            users.append({"name": "friend_" + account_id, "password": udp_password})
            changes[Path(self.layout["udpConfig"])] = json.dumps(udp, indent=2).encode()
            units.append(self.layout["udpUnit"])
        self.apply(changes, units)

    def remove(self, account_id):
        self._check_id(account_id)
        if self.layout["format"] == "caddyfile":
            content = safe_regular(self.auth).read_text()
            pattern = r"(?m)^[ \t]*basic_auth friend_" + account_id + r" [A-Za-z0-9_-]{32,128}\r?\n?"
            changes = {self.auth: re.sub(pattern, "", content).encode()}
        else:
            changes = {self.caddy: json.dumps(remove_json_user(self._json(self.caddy), account_id), indent=2).encode()}
        units = [self.layout["caddyUnit"]]
        if self.layout.get("udpConfig"):
            udp = self._json(self.layout["udpConfig"])
            users = udp_users(udp)
            users[:] = [user for user in users if user.get("name") != "friend_" + account_id]
            if not users:
                raise AdapterError("Refusing to remove last UDP user")
            changes[Path(self.layout["udpConfig"])] = json.dumps(udp, indent=2).encode()
            units.append(self.layout["udpUnit"])
        self.apply(changes, units)

    @staticmethod
    def _check_id(value):
        if not isinstance(value, str) or not ACCESS_ID.fullmatch(value):
            raise AdapterError("Invalid friend account ID")

    def apply(self, changes, units, check_route=False):
        before, staged = {}, {}
        caddy_gid = self.layout.get("caddyGid", self.caddy.stat().st_gid)
        try:
            for path, data in changes.items():
                path = safe_regular(path, False)
                previous = path.stat() if path.exists() else None
                before[path] = (path.read_bytes(), previous.st_mode & 0o777, previous.st_uid, previous.st_gid) if previous else None
                temp = path.with_name(path.name + ".validate-" + secrets.token_hex(8))
                atomic_write(temp, data, previous.st_mode & 0o777 if previous else 0o640, previous.st_uid if previous else 0, previous.st_gid if previous else caddy_gid)
                staged[path] = temp
            if self.layout["format"] == "caddyfile":
                content = changes.get(self.caddy, self.caddy.read_bytes()).decode()
                for original, temporary in staged.items():
                    if original != self.caddy:
                        content = content.replace(str(original), str(temporary))
                if self.caddy not in staged:
                    staged[self.caddy] = self.caddy.with_name(self.caddy.name + ".validate-" + secrets.token_hex(8))
                atomic_write(staged[self.caddy], content.encode(), 0o640, 0, caddy_gid)
                adapted = self.run([self.layout["caddyBinary"], "adapt", "--config", str(staged[self.caddy]), "--adapter", "caddyfile"])
                verify_route_order(json.loads(adapted))
                self.run([self.layout["caddyBinary"], "validate", "--config", str(staged[self.caddy]), "--adapter", "caddyfile"])
            else:
                candidate = staged.get(self.caddy, self.caddy)
                verify_route_order(json.loads(candidate.read_text()))
                self.run([self.layout["caddyBinary"], "validate", "--config", str(candidate)])
            udp = Path(self.layout["udpConfig"]) if self.layout.get("udpConfig") else None
            if udp in staged:
                self.run([self.layout["udpBinary"], "check", "-c", str(staged[udp])])
            # All candidates are valid before any live file is replaced.
            if self.backups.is_symlink():
                raise AdapterError("Backup directory is a symlink")
            self.backups.mkdir(parents=True, exist_ok=True, mode=0o700)
            backup = self.backups / (str(int(time.time())) + "-" + secrets.token_hex(6))
            backup.mkdir(mode=0o700)
            manifest = []
            for index, (path, previous) in enumerate(before.items()):
                manifest.append({"path": str(path), "existed": previous is not None,
                                 "backup": str(index) + ".original" if previous else None,
                                 "mode": previous[1] if previous else None,
                                 "uid": previous[2] if previous else None,
                                 "gid": previous[3] if previous else None})
                if previous:
                    atomic_write(backup / (str(index) + ".original"), previous[0], 0o600)
            atomic_write(backup / "manifest.json", json.dumps(manifest, indent=2).encode(), 0o600)
            committed = []
            try:
                # imports before main file, so no momentarily dangling include exists.
                ordered = sorted(changes, key=lambda p: p == self.caddy)
                for path in ordered:
                    previous = before[path]
                    atomic_write(path, changes[path], *(previous[1:] if previous else (0o640, 0, caddy_gid)))
                    committed.append(path)
                for unit in units:
                    self.run(["systemctl", "restart", unit])
                    self.run(["systemctl", "is-active", "--quiet", unit])
            except Exception as failure:
                rollback_ok = True
                for path in reversed(committed):
                    try:
                        previous = before[path]
                        if previous:
                            atomic_write(path, *previous)
                        else:
                            path.unlink()
                    except Exception:
                        rollback_ok = False
                for unit in units:
                    try:
                        self.run(["systemctl", "restart", unit])
                        self.run(["systemctl", "is-active", "--quiet", unit])
                    except Exception:
                        rollback_ok = False
                raise AdapterError("Server update failed; " + ("original configuration restored" if rollback_ok else "manual recovery required; backups retained")) from failure
        finally:
            for temporary in staged.values():
                if temporary.exists():
                    temporary.unlink()
