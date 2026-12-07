"""Small activation database. Public code imports no provisioning or shell code."""
import hashlib
import contextlib
import hmac
import ipaddress
import json
from pathlib import Path
import re
import secrets
import sqlite3
import time
from urllib.parse import quote

DEVICE = re.compile(r"^[0-9a-f]{64}$")
ACCESS_ID = re.compile(r"^[0-9a-f]{24}$")
CODE = re.compile(r"^[0-9]{8}$")
TOKEN = re.compile(r"^[A-Za-z0-9_-]{43}$")


class AccessError(Exception):
    def __init__(self, status="invalid", http=400):
        self.status, self.http = status, http
        super().__init__(status)


def clean_settings(source):
    """Explicit allow-list: desktop/SSH/administrator fields never enter a profile."""
    result = {key: source[key] for key in ("vpsIp", "vpsDomain", "exitIp")}
    for key in ("vpsIp", "exitIp"):
        result[key] = str(ipaddress.IPv4Address(result[key]))
    domain = str(result["vpsDomain"]).lower()
    if len(domain) > 253 or not re.fullmatch(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", domain):
        raise ValueError("Invalid VPN domain")
    result["vpsDomain"] = domain
    result["tunMtu"] = int(source.get("tunMtu", 1400))
    result["healthFailLimit"] = int(source.get("healthFailLimit", 5))
    result["transportMode"] = source.get("transportMode", "https")
    result["udpPort"] = int(source.get("udpPort", 443))
    if not 1280 <= result["tunMtu"] <= 9000 or not 2 <= result["healthFailLimit"] <= 20:
        raise ValueError("Invalid client settings")
    if result["transportMode"] not in ("https", "udp-h3") or result["udpPort"] not in (443, 8443):
        raise ValueError("Invalid transport")
    return result


def make_profile(settings, account_id, tcp_password, udp_password=None):
    if not ACCESS_ID.fullmatch(account_id):
        raise ValueError("Invalid account ID")
    settings = clean_settings(settings)
    if settings["transportMode"] == "udp-h3" and not udp_password:
        raise ValueError("UDP server is required by the selected client transport")
    name = "friend_" + account_id
    profile = {"schemaVersion": 1, "settings": settings,
               "proxyUrl": "https://%s:%s@%s:443" % (name, quote(tcp_password, safe=""), settings["vpsDomain"])}
    if udp_password:
        profile["udp"] = {"domain": settings["vpsDomain"], "port": settings["udpPort"], "password": udp_password}
    return profile


class Store:
    def __init__(self, database, pepper, clock=time.time):
        self.path = str(database)
        self.pepper = bytes(pepper)
        if len(self.pepper) < 32:
            raise ValueError("Server pepper must contain at least 256 bits")
        self.clock = clock

    @contextlib.contextmanager
    def connect(self):
        connection = sqlite3.connect(self.path, timeout=10, isolation_level=None)
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA busy_timeout=10000")
        connection.execute("PRAGMA foreign_keys=ON")
        try:
            yield connection
        finally:
            connection.close()

    def initialize(self):
        Path(self.path).parent.mkdir(parents=True, exist_ok=True)
        with self.connect() as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript("""
                CREATE TABLE IF NOT EXISTS accounts(
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, code_hash TEXT UNIQUE NOT NULL,
                    state TEXT NOT NULL, created REAL NOT NULL, expires REAL NOT NULL,
                    profile TEXT NOT NULL, device TEXT, activated REAL,
                    token TEXT, token_hash TEXT, revoked REAL
                );
                CREATE TABLE IF NOT EXISTS failures(ip TEXT NOT NULL, endpoint TEXT NOT NULL, at REAL NOT NULL);
                CREATE INDEX IF NOT EXISTS failure_lookup ON failures(endpoint, at, ip);
                CREATE INDEX IF NOT EXISTS account_state ON accounts(state);
            """)

    def code_hash(self, code):
        return hmac.new(self.pepper, ("code:" + code).encode("ascii"), hashlib.sha256).hexdigest()

    def token_hash(self, token):
        return hmac.new(self.pepper, ("token:" + token).encode("ascii"), hashlib.sha256).hexdigest()

    def reserve(self, name, profile, ttl=900, code=None):
        if not isinstance(name, str) or not 1 <= len(name.strip()) <= 80 or any(ord(c) < 32 for c in name):
            raise ValueError("Name must be 1-80 printable characters")
        if not 60 <= ttl <= 86400:
            raise ValueError("Code lifetime must be 60-86400 seconds")
        account_id = profile["proxyUrl"].split("//friend_", 1)[1].split(":", 1)[0]
        if not ACCESS_ID.fullmatch(account_id):
            raise ValueError("Invalid account ID")
        now = self.clock()
        with self.connect() as db:
            for _ in range(20):
                candidate = code if code is not None else f"{secrets.randbelow(100000000):08d}"
                if not CODE.fullmatch(candidate):
                    raise ValueError("Code must be exactly eight digits")
                try:
                    db.execute("INSERT INTO accounts(id,name,code_hash,state,created,expires,profile) VALUES(?,?,?,'provisioning',?,?,?)",
                               (account_id, name.strip(), self.code_hash(candidate), now, now + ttl, json.dumps(profile, separators=(",", ":"))))
                    return candidate
                except sqlite3.IntegrityError:
                    if code is not None or db.execute("SELECT 1 FROM accounts WHERE id=?", (account_id,)).fetchone():
                        raise ValueError("Code or account already exists")
            raise RuntimeError("Could not allocate an activation code")

    def ready(self, account_id):
        with self.connect() as db:
            changed = db.execute("UPDATE accounts SET state='pending' WHERE id=? AND state='provisioning'", (account_id,)).rowcount
            if changed != 1:
                raise ValueError("Account is not awaiting provisioning")

    def account(self, account_id):
        if not ACCESS_ID.fullmatch(account_id):
            raise ValueError("Invalid account ID")
        with self.connect() as db:
            record = db.execute("SELECT * FROM accounts WHERE id=?", (account_id,)).fetchone()
        if record is None:
            raise ValueError("Account does not exist")
        return dict(record)

    def list_accounts(self):
        with self.connect() as db:
            rows = db.execute("SELECT id,name,state,created,expires,activated,revoked FROM accounts ORDER BY created DESC").fetchall()
        now = self.clock()
        return [{**dict(row), "state": "expired" if row["state"] == "pending" and row["expires"] < now else row["state"]} for row in rows]

    def set_state(self, account_id, state):
        if not ACCESS_ID.fullmatch(account_id) or state not in ("provisioning", "pending", "active", "revoking", "revoked", "failed"):
            raise ValueError("Invalid account state")
        with self.connect() as db:
            db.execute("UPDATE accounts SET state=?,revoked=? WHERE id=?", (state, self.clock() if state == "revoked" else None, account_id))

    def _rate(self, db, ip, endpoint, now):
        db.execute("DELETE FROM failures WHERE at < ?", (now - 900,))
        global_count = db.execute("SELECT count(*) FROM failures").fetchone()[0]
        count = db.execute("SELECT count(*) FROM failures WHERE ip=?", (ip,)).fetchone()[0]
        if count >= 5 or global_count >= 100:
            raise AccessError("rate_limited", 429)

    def _fail(self, db, ip, endpoint, now):
        db.execute("INSERT INTO failures(ip,endpoint,at) VALUES(?,?,?)", (ip, endpoint, now))
        db.commit()
        raise AccessError()

    def activate(self, code, device, ip):
        now = self.clock()
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            self._rate(db, ip, "activate", now)
            if not isinstance(code, str) or not CODE.fullmatch(code) or not isinstance(device, str) or not DEVICE.fullmatch(device):
                self._fail(db, ip, "activate", now)
            row = db.execute("SELECT * FROM accounts WHERE code_hash=?", (self.code_hash(code),)).fetchone()
            if row is None:
                self._fail(db, ip, "activate", now)
            if row["state"] == "active":
                if row["device"] != device or now > row["activated"] + 86400:
                    self._fail(db, ip, "activate", now)
                token = row["token"]
            elif row["state"] == "pending" and now <= row["expires"]:
                token = secrets.token_urlsafe(32)
                db.execute("UPDATE accounts SET state='active',device=?,activated=?,token=?,token_hash=? WHERE id=?",
                           (device, now, token, self.token_hash(token), row["id"]))
            else:
                self._fail(db, ip, "activate", now)
            response = {"status": "activated", "profile": json.loads(row["profile"]), "access": {"id": row["id"], "token": token}}
            db.commit()
            return response

    def status(self, account_id, token, device, ip):
        now = self.clock()
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            if not isinstance(account_id, str) or not ACCESS_ID.fullmatch(account_id) or not isinstance(token, str) or not TOKEN.fullmatch(token) or not isinstance(device, str) or not DEVICE.fullmatch(device):
                self._rate(db, ip, "status", now)
                self._fail(db, ip, "status", now)
            row = db.execute("SELECT state,device,token_hash FROM accounts WHERE id=?", (account_id,)).fetchone()
            expected = row["token_hash"] if row is not None and row["token_hash"] else "0" * 64
            matches = hmac.compare_digest(self.token_hash(token), expected)
            if not matches or row is None or row["device"] != device or row["state"] not in ("active", "revoking", "revoked"):
                self._rate(db, ip, "status", now)
                self._fail(db, ip, "status", now)
            db.commit()
            return {"status": "active" if row["state"] == "active" else "revoked"}
