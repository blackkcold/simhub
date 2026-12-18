#!/usr/bin/env python3
"""SIM Hub personal relay server with Argon2id and WebAuthn dependencies."""
from __future__ import annotations

import peer_relay
import peer_signaling
import peer_turn
import base64
import hashlib
import hmac
import ipaddress
import json
import logging
import os
import re
import secrets
import socket
import sqlite3
import struct
import threading
import time
import urllib.parse
import urllib.request
import uuid
from http.cookies import SimpleCookie
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import passkeys
import controller_auth
import global_vault
import vault_settings
import operations
from argon2 import PasswordHasher, exceptions as argon2_errors
import shared_pool
import update_bridge
import notification_outbox
from typing import Any

APP_VERSION = "0.19.0"
# The image version is immutable in source; a signed Dev manifest may provide its exact pre-release identity.
APP_VERSION = os.getenv("SIMHUB_RELEASE_VERSION", "").strip() or APP_VERSION
RELEASE_CHANNEL = os.getenv("SIMHUB_CHANNEL", "stable").strip()
if RELEASE_CHANNEL not in ("stable", "dev"):
    raise RuntimeError("Invalid SIMHUB_CHANNEL; expected stable or dev")
SERVER_STARTED_AT = int(time.time())
DEPLOYED_AT = os.getenv("SIMHUB_DEPLOYED_AT", "").strip()
BIND = os.getenv("SIMHUB_BIND", "0.0.0.0")
PORT = int(os.getenv("SIMHUB_PORT", "8787"))
DB_PATH = Path(os.getenv("SIMHUB_DB", "/data/simhub.db"))
WEB_ROOT = Path(os.getenv("SIMHUB_WEB_ROOT", str(Path(__file__).resolve().parents[1] / "web")))
# Only files inventoried inside the immutable Web root may be served. Untrusted
# request strings are dictionary keys, never components of filesystem paths.
# The Web root is deployed with the Relay; restart after replacing its assets.
_WEB_BASE = WEB_ROOT.resolve()
WEB_STATIC_ASSETS = {
    item.relative_to(_WEB_BASE).as_posix(): resolved
    for item in _WEB_BASE.rglob("*")
    if item.is_file() and (resolved := item.resolve()).is_relative_to(_WEB_BASE)
}
WEB_MIME_TYPES = {
    ".html": "text/html", ".css": "text/css", ".js": "application/javascript",
    ".mjs": "application/javascript", ".svg": "image/svg+xml",
    ".webmanifest": "application/manifest+json", ".json": "application/json",
    ".txt": "text/plain", ".png": "image/png", ".ico": "image/x-icon",
    ".woff": "font/woff", ".woff2": "font/woff2"
}
SCHEMA_PATH = Path(__file__).with_name("schema.sql")
PUBLIC_BASE_URL = os.getenv("SIMHUB_PUBLIC_BASE_URL", "").rstrip("/")
ADMIN_TOKEN = os.getenv("SIMHUB_ADMIN_TOKEN", "")
ADMIN_USERNAME = os.getenv("SIMHUB_ADMIN_USERNAME", "admin").strip()
# Public, non-secret certificate fingerprints for Android Credential Manager.
_CERT_PATTERN = re.compile(r"^(?:[0-9A-F]{2}:){31}[0-9A-F]{2}$")
ANDROID_CERT_SHA256 = tuple(dict.fromkeys(
    value for raw in os.getenv("SIMHUB_ANDROID_CERT_SHA256",
        "63:3F:60:0F:7E:C0:AC:5C:DC:DC:FF:B5:36:AD:E4:BE:EC:83:12:CC:08:34:87:A2:25:C8:C3:08:77:1F:D8:D3").split(",")
    if (value := raw.strip().upper()) and _CERT_PATTERN.fullmatch(value)
))

ADMIN_PASSWORD_HASH = os.getenv("SIMHUB_ADMIN_PASSWORD_HASH", "").strip()
_password_hasher = PasswordHasher(time_cost=3,memory_cost=65536,parallelism=2,hash_len=32,salt_len=16)
# HTTP slots also serve inexpensive polling. Bound Argon2 separately so a login
# burst cannot multiply its 64 MiB working set by the HTTP connection limit.
MAX_KDF_CONCURRENCY = max(1, min(int(os.getenv("SIMHUB_MAX_KDF_CONCURRENCY", "2")), 8))
_password_slots = threading.BoundedSemaphore(MAX_KDF_CONCURRENCY)
TOTP_SECRET = os.getenv("SIMHUB_TOTP_SECRET", "").strip().replace(" ", "")
ENROLL_TTL = int(os.getenv("SIMHUB_ENROLL_TTL", "600"))
COMMAND_TTL = int(os.getenv("SIMHUB_COMMAND_TTL", "120"))
OFFLINE_AFTER = int(os.getenv("SIMHUB_OFFLINE_AFTER", "180"))
EVENT_RETENTION_DAYS = max(0, int(os.getenv("SIMHUB_EVENT_RETENTION_DAYS", "0")))
AUDIT_RETENTION_DAYS = max(0, int(os.getenv("SIMHUB_AUDIT_RETENTION_DAYS", "180")))
COMMAND_RETENTION_DAYS = max(1, int(os.getenv("SIMHUB_COMMAND_RETENTION_DAYS", "30")))
OPERATION_RETENTION_DAYS = max(1, int(os.getenv("SIMHUB_OPERATION_RETENTION_DAYS", "30")))
MAINTENANCE_INTERVAL = max(300, min(int(os.getenv("SIMHUB_MAINTENANCE_INTERVAL", "3600")), 86400))
REQUIRE_TOTP = os.getenv("SIMHUB_REQUIRE_TOTP", "true").lower() in {"1","true","yes","on"}
TRUSTED_PROXY_CIDRS = tuple(x.strip() for x in os.getenv("SIMHUB_TRUSTED_PROXIES", "127.0.0.1/32,::1/128").split(",") if x.strip())
# The loopback-published Docker port is SNATed by docker-proxy to the exact
# bridge gateway address. Trust that one peer only when explicitly enabled.
TRUST_DOCKER_GATEWAY = os.getenv("SIMHUB_TRUST_DOCKER_GATEWAY", "false").lower() in {"1", "true", "yes", "on"}
def docker_gateway_ip() -> str:
    if not TRUST_DOCKER_GATEWAY:
        return ""
    try:
        with open("/proc/net/route", encoding="ascii") as routes:
            for line in list(routes)[1:]:
                fields = line.split()
                if len(fields) > 3 and fields[1] == "00000000" and int(fields[3], 16) & 2:
                    return socket.inet_ntoa(bytes.fromhex(fields[2])[::-1])
    except (OSError, ValueError, IndexError):
        pass
    return ""
DOCKER_GATEWAY_IP = docker_gateway_ip()
SESSION_TTL = max(900, min(int(os.getenv("SIMHUB_SESSION_TTL", "86400")), 604800))
SESSION_IDLE_TTL = max(60, min(int(os.getenv("SIMHUB_SESSION_IDLE_TTL", "28800")), SESSION_TTL))
STEPUP_TTL = max(30, min(int(os.getenv("SIMHUB_STEPUP_TTL", "120")), 600))
MANAGEMENT_ORIGIN = os.getenv("SIMHUB_MANAGEMENT_ORIGIN", PUBLIC_BASE_URL).rstrip("/")
SEPARATE_SURFACES = os.getenv("SIMHUB_SEPARATE_SURFACES", "false").lower() in {"1","true","yes","on"}
MAX_HTTP_CONNECTIONS = max(8, min(int(os.getenv("SIMHUB_MAX_HTTP_CONNECTIONS", "64")), 512))
HTTP_READ_TIMEOUT = max(5, min(int(os.getenv("SIMHUB_HTTP_TIMEOUT", "15")), 120))
MAX_SSE_PER_SESSION = max(1, min(int(os.getenv("SIMHUB_MAX_SSE_PER_SESSION", "3")), 10))
NOTIFY_WEBHOOK = os.getenv("SIMHUB_NOTIFY_WEBHOOK_URL", "").strip()
NOTIFY_BARK_URL = os.getenv("SIMHUB_NOTIFY_BARK_URL", "").strip()
NOTIFY_NTFY_URL = os.getenv("SIMHUB_NOTIFY_NTFY_URL", "").strip()
NOTIFY_NTFY_TOKEN = os.getenv("SIMHUB_NOTIFY_NTFY_TOKEN", "").strip()
NOTIFY_BEARER = os.getenv("SIMHUB_NOTIFY_WEBHOOK_BEARER", "").strip()
NOTIFY_OTP_ONLY = os.getenv("SIMHUB_NOTIFY_OTP_ONLY", "false").lower() in {"1","true","yes","on"}
NOTIFY_MAX_AGE = max(30, min(int(os.getenv("SIMHUB_NOTIFY_MAX_AGE", "300")), 3600))
NOTIFY_DEVICE_IDS = {x.strip() for x in os.getenv("SIMHUB_NOTIFY_DEVICE_IDS", "").split(",") if x.strip()}
PUSH_TICKLE_URL = os.getenv("SIMHUB_PUSH_TICKLE_URL", "").strip()
PUSH_TICKLE_BEARER = os.getenv("SIMHUB_PUSH_TICKLE_BEARER", "").strip()
OTA_FILE = Path(os.getenv("SIMHUB_OTA_FILE", "/data/ota.json"))
MAX_JSON_BODY = 1_048_576
ALLOWED_COMMANDS = {
    "peer.rpc",
    "sms.send",
    "sms.sync_history",
    "sms.sync_recent",
    "sms.sync_older",
    "sms.restore_history",
    "device.network_policy",
    "device.refresh_state",
    "device.location_once",
    "subscription.refresh",
    "diagnostics.request",
    "ota.check",
    "ota.install",
    "ota.cancel",
    "node.rotate_key",
}
def remote_ota_capable(app_version: str, state: dict) -> bool:
    """Fail closed for missing or older Android Agent state. A developer override is explicit."""
    try:
        # Dev packages use the same capability contract but carry a prerelease
        # suffix. Accept only the two release formats the updater recognizes.
        match = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)(?:-dev\.([1-9]\d*))?", str(app_version))
        if not match:
            return False
        version = tuple(int(match.group(i)) for i in range(1, 4))
        sdk = state.get("sdk")
        return (version >= (0, 13, 3)
                and type(sdk) is int and sdk >= 29
                and (sdk >= 36 or state.get("remoteOtaDeveloperOverride") is True)
                and state.get("remoteOtaSupported") is True
                and state.get("remoteOtaAuthorized") is True
                and state.get("remoteOtaInstallPermission") is True)
    except (TypeError, ValueError):
        return False


PHONE_COMMAND_PREFIXES = ("call.", "dialer.", "phone.")
TOKEN_RE = re.compile(r"^[A-Za-z0-9_\-\.~]{20,512}$")
BOOTSTRAP_PROOF_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")
SESSION_COOKIE = "simhub_session"
log = logging.getLogger("simhub")
logging.basicConfig(level=os.getenv("SIMHUB_LOG_LEVEL", "INFO"), format="%(asctime)s %(levelname)s %(message)s")

_stream_condition = threading.Condition()
_stream_epoch = 0
_auth_lock = threading.Lock()
_auth_failures: dict[str, list[int]] = {}
_auth_gc_at = 0
_rate_entries: dict[tuple[str,str], list[int]] = {}
_verification_attempts: dict[tuple[str,str,str], list[int]] = {}
_rate_gc_at = 0
_sse_lock = threading.Lock()
_sse_clients: dict[str,int] = {}
_db_busy_lock = threading.Lock()
_db_busy_errors = 0
# Responses requested inside an open_db transaction are buffered and written
# only after commit/rollback and close, so slow clients or broken pipes can
# never hold SQLite's write lock or trigger a rollback after a response.
_http_defer = threading.local()


def _db_scope_enter() -> bool:
    queue = getattr(_http_defer, "queue", None)
    if queue is None:
        _http_defer.queue = []
        _http_defer.depth = 1
        return True
    _http_defer.depth = getattr(_http_defer, "depth", 1) + 1
    return False


def _db_scope_leave(outer: bool, committed: bool) -> None:
    if not outer:
        _http_defer.depth = getattr(_http_defer, "depth", 2) - 1
        return
    pending = getattr(_http_defer, "queue", [])
    for attr in ("queue", "depth"):
        try:
            delattr(_http_defer, attr)
        except AttributeError:
            pass
    if committed:
        for callback in pending:
            try:
                callback()
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass

def rate_allowed(bucket: str, key: str, max_requests: int, window: int = 60) -> bool:
    """Bounded memory limiter; deny new keys when saturated."""
    global _rate_gc_at
    ts = now()
    with _auth_lock:
        if ts - _rate_gc_at >= 30:
            for k, values in list(_rate_entries.items()):
                fresh = [v for v in values if ts - v < window]
                if fresh: _rate_entries[k] = fresh
                else: _rate_entries.pop(k, None)
            _rate_gc_at = ts
        k = (bucket, key[:160])
        if k not in _rate_entries and len(_rate_entries) >= 4096:
            return False
        values = [v for v in _rate_entries.get(k, []) if ts - v < window]
        if len(values) >= max_requests:
            _rate_entries[k] = values
            return False
        values.append(ts)
        _rate_entries[k] = values
        return True


def verification_allowed(purpose: str, ip: str, session: str = "") -> bool:
    """Reserve attempts before verification, atomically across IP and session.

    Session authentication, login and step-up are independent purposes. Polling
    with an existing cookie must never replenish the second-factor budget.
    Counting in-flight attempts closes the check-then-fail concurrency gap.
    """
    ts = now()
    keys = [(purpose, "ip", ip[:160])]
    if session:
        keys.append((purpose, "session", sha256_text(session)))
    with _auth_lock:
        for key, values in list(_verification_attempts.items()):
            fresh = [value for value in values if ts-value < 60]
            if fresh:
                _verification_attempts[key] = fresh
            else:
                _verification_attempts.pop(key, None)
        if len(_verification_attempts) + sum(key not in _verification_attempts for key in keys) > 4096:
            return False
        if any(len(_verification_attempts.get(key, [])) >= 5 for key in keys):
            return False
        for key in keys:
            _verification_attempts.setdefault(key, []).append(ts)
    return True


def verification_success(purpose: str, ip: str, session: str = "") -> None:
    """Only verified possession of this factor may clear its own budget."""
    with _auth_lock:
        _verification_attempts.pop((purpose, "ip", ip[:160]), None)
        if session:
            _verification_attempts.pop((purpose, "session", sha256_text(session)), None)


class AuthenticationBusy(Exception):
    """The bounded password work pool is occupied; retry without a failure mark."""


@contextmanager
def password_work():
    if not _password_slots.acquire(blocking=False):
        raise AuthenticationBusy()
    try:
        yield
    finally:
        _password_slots.release()

class BoundedHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    def __init__(self, address, handler):
        self._slots = threading.BoundedSemaphore(MAX_HTTP_CONNECTIONS)
        self._stats_lock = threading.Lock()
        self.active_connections = 0
        self.rejected_connections = 0
        super().__init__(address, handler)
    def get_request(self):
        sock, addr = super().get_request()
        sock.settimeout(HTTP_READ_TIMEOUT)
        return sock, addr
    def process_request(self, request, client_address):
        if not self._slots.acquire(blocking=False):
            with self._stats_lock:
                self.rejected_connections += 1
            request.close()
            return
        with self._stats_lock:
            self.active_connections += 1
        try:
            super().process_request(request, client_address)
        except Exception:
            with self._stats_lock:
                self.active_connections -= 1
            self._slots.release()
            raise
    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            with self._stats_lock:
                self.active_connections -= 1
            self._slots.release()


class BoundedExecutor:
    def __init__(self,max_workers:int,max_pending:int,name:str) -> None:
        self._pool=ThreadPoolExecutor(max_workers=max_workers,thread_name_prefix=name)
        self._slots=threading.BoundedSemaphore(max_pending)
    def submit(self,fn) -> bool:
        if not self._slots.acquire(blocking=False):
            return False
        try:
            future=self._pool.submit(fn)
        except Exception:
            self._slots.release()
            raise
        future.add_done_callback(lambda _:self._slots.release())
        return True

_outbound_executor=BoundedExecutor(4,64,"simhub-outbound")


def now() -> int:
    return int(time.time())


def sha256_text(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def new_token(nbytes: int = 36) -> str:
    return secrets.token_urlsafe(nbytes)


def trusted_proxy(peer: str) -> bool:
    try:
        addr=ipaddress.ip_address(peer)
        return (bool(DOCKER_GATEWAY_IP and peer == DOCKER_GATEWAY_IP) or any(addr in ipaddress.ip_network(cidr,strict=False) for cidr in TRUSTED_PROXY_CIDRS))
    except ValueError:
        return False


def forwarded_client_ip(peer: str, headers) -> str:
    if not trusted_proxy(peer):
        return peer
    raw=headers.get("X-Forwarded-For","")
    candidate=raw.split(",",1)[0].strip() if raw else ""
    try:
        return str(ipaddress.ip_address(candidate)) if candidate else peer
    except ValueError:
        return peer


def safe_json_loads(value: str | None, default: Any) -> Any:
    if value is None:
        return default
    try:
        return json.loads(value)
    except Exception:
        return default


@contextmanager
def open_db():
    con = sqlite3.connect(DB_PATH, timeout=10)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA foreign_keys=ON")
    con.execute("PRAGMA busy_timeout=5000")
    outer = _db_scope_enter()
    committed = False
    try:
        yield con
        con.commit()
        committed = True
    except Exception as exc:
        if isinstance(exc,sqlite3.OperationalError) and (
                "locked" in str(exc).lower() or "busy" in str(exc).lower()):
            global _db_busy_errors
            with _db_busy_lock:
                _db_busy_errors += 1
        con.rollback()
        raise
    finally:
        con.close()
        _db_scope_leave(outer, committed)


@contextmanager
def signal_db():
    """Signaling store connection for the peer-signaling routes.

    A rejected request still commits: single-use challenge consumption and
    expired-frame pruning must survive, so a forged or replayed attempt can
    never reuse a challenge. Unexpected failures roll back like open_db().
    """
    con = sqlite3.connect(DB_PATH, timeout=10)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA foreign_keys=ON")
    con.execute("PRAGMA busy_timeout=5000")
    try:
        yield con
        con.commit()
    except peer_signaling.SignalingRejected:
        con.commit()
        raise
    except Exception:
        con.rollback()
        raise
    finally:
        con.close()


def _table_sql(con: sqlite3.Connection, name: str) -> str:
    row = con.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone()
    return row["sql"] if row and row["sql"] else ""


def _migrate_v2(con: sqlite3.Connection) -> None:
    events_sql = _table_sql(con, "events")
    if "id TEXT NOT NULL UNIQUE" in events_sql:
        con.execute("ALTER TABLE events RENAME TO events_legacy_v1")
        con.executescript("""
        CREATE TABLE events(
          seq INTEGER PRIMARY KEY AUTOINCREMENT,
          id TEXT NOT NULL,
          device_id TEXT NOT NULL,
          kind TEXT NOT NULL,
          occurred_at INTEGER NOT NULL,
          received_at INTEGER NOT NULL,
          subscription_id TEXT NOT NULL DEFAULT '',
          has_otp INTEGER NOT NULL DEFAULT 0,
          metadata_json TEXT NOT NULL DEFAULT '{}',
          ciphertext_json TEXT NOT NULL,
          FOREIGN KEY(device_id) REFERENCES devices(id),
          UNIQUE(device_id,id)
        );
        INSERT INTO events(seq,id,device_id,kind,occurred_at,received_at,subscription_id,has_otp,metadata_json,ciphertext_json)
        SELECT seq,id,device_id,kind,occurred_at,received_at,subscription_id,has_otp,metadata_json,ciphertext_json FROM events_legacy_v1;
        DROP TABLE events_legacy_v1;
        CREATE INDEX IF NOT EXISTS idx_events_device_seq ON events(device_id,seq);
        CREATE INDEX IF NOT EXISTS idx_events_kind_seq ON events(kind,seq);
        """)
    commands_sql = _table_sql(con, "commands")
    if "idempotency_key TEXT NOT NULL UNIQUE" in commands_sql:
        con.execute("ALTER TABLE commands RENAME TO commands_legacy_v1")
        con.executescript("""
        CREATE TABLE commands(
          seq INTEGER PRIMARY KEY AUTOINCREMENT,
          id TEXT NOT NULL UNIQUE,
          device_id TEXT NOT NULL,
          type TEXT NOT NULL,
          created_at INTEGER NOT NULL,
          expires_at INTEGER NOT NULL,
          idempotency_key TEXT NOT NULL,
          ciphertext_json TEXT NOT NULL,
          state TEXT NOT NULL DEFAULT 'queued',
          ack_at INTEGER,
          result_json TEXT NOT NULL DEFAULT '{}',
          FOREIGN KEY(device_id) REFERENCES devices(id),
          UNIQUE(device_id,idempotency_key)
        );
        INSERT INTO commands(seq,id,device_id,type,created_at,expires_at,idempotency_key,ciphertext_json,state,ack_at,result_json)
        SELECT seq,id,device_id,type,created_at,expires_at,idempotency_key,ciphertext_json,state,ack_at,result_json FROM commands_legacy_v1;
        DROP TABLE commands_legacy_v1;
        CREATE INDEX IF NOT EXISTS idx_commands_device_state ON commands(device_id,state,seq);
        """)


def _columns(con: sqlite3.Connection, name: str) -> set[str]:
    return {str(r["name"]) for r in con.execute(f"PRAGMA table_info({name})").fetchall()}


def _add_column(con: sqlite3.Connection, table: str, name: str, ddl: str) -> None:
    if name not in _columns(con, table):
        con.execute(f"ALTER TABLE {table} ADD COLUMN {name} {ddl}")


def _migrate_v3(con: sqlite3.Connection) -> None:
    for name,ddl in (
        ("node_type","TEXT NOT NULL DEFAULT 'android'"),
        ("capabilities_json","TEXT NOT NULL DEFAULT '[]'"),
        ("key_id","TEXT NOT NULL DEFAULT ''"),
        ("wrapped_key_json","TEXT NOT NULL DEFAULT '{}'"),
    ):
        _add_column(con,"enrollment_tokens",name,ddl)
    for name,ddl in (
        ("node_type","TEXT NOT NULL DEFAULT 'android'"),
        ("capabilities_json","TEXT NOT NULL DEFAULT '[]'"),
        ("key_id","TEXT NOT NULL DEFAULT ''"),
        ("wrapped_key_json","TEXT NOT NULL DEFAULT '{}'"),
        ("pending_key_id","TEXT NOT NULL DEFAULT ''"),
        ("pending_wrapped_key_json","TEXT NOT NULL DEFAULT '{}'"),
    ):
        _add_column(con,"devices",name,ddl)


def _migrate_v4(con: sqlite3.Connection) -> None:
    for name,ddl in (
        ("token_issued_at","INTEGER NOT NULL DEFAULT 0"),
        ("pending_token_hash","TEXT NOT NULL DEFAULT ''"),
        ("pending_token_expires_at","INTEGER NOT NULL DEFAULT 0"),
    ):
        _add_column(con,"devices",name,ddl)
    con.execute("UPDATE devices SET token_issued_at=created_at WHERE token_issued_at<=0")


def _migrate_v5(con: sqlite3.Connection) -> None:
    _add_column(con,"enrollment_tokens","bootstrap_envelope_json","TEXT NOT NULL DEFAULT '{}'")


def _migrate_v6(con: sqlite3.Connection) -> None:
    _add_column(con,"enrollment_tokens","bootstrap_hash","TEXT NOT NULL DEFAULT ''")


def _migrate_v7(con: sqlite3.Connection) -> None:
    _add_column(con, "admin_sessions", "admin_fingerprint", "TEXT NOT NULL DEFAULT ''")
    _add_column(con, "admin_sessions", "elevated_until", "INTEGER NOT NULL DEFAULT 0")
    con.execute("DELETE FROM admin_sessions WHERE admin_fingerprint=''")

def _migrate_v8(con: sqlite3.Connection) -> None:
    for name, ddl in (
        ("sms_purged_before", "INTEGER NOT NULL DEFAULT 0"),
        ("sms_epoch", "INTEGER NOT NULL DEFAULT 0"),
        ("reset_requested_at", "INTEGER NOT NULL DEFAULT 0"),
        ("reset_source", "TEXT NOT NULL DEFAULT ''"),
    ):
        _add_column(con, "devices", name, ddl)


def purge_device_record(con: sqlite3.Connection, device_id: str, ts: int) -> bool:
    """Delete all business data while retaining only an expiring opaque reset receipt."""
    row = con.execute("SELECT token_hash,pending_token_hash FROM devices WHERE id=?", (device_id,)).fetchone()
    if row is None:
        return False
    for token_hash in (row["token_hash"], row["pending_token_hash"]):
        if token_hash:
            con.execute(
                "INSERT OR IGNORE INTO device_reset_tombstones(device_id,token_hash,created_at,expires_at) VALUES(?,?,?,?)",
                (device_id, token_hash, ts, ts + 90 * 86400),
            )
    shared_pool.member_departure(con,device_id)
    peer_signaling.forget_device(con,device_id)
    for table in ("events", "commands", "command_tombstones", "device_state", "subscriptions", "channels", "device_key_history", "location_purge"):
        con.execute(f"DELETE FROM {table} WHERE device_id=?", (device_id,))
    con.execute("DELETE FROM devices WHERE id=?", (device_id,))
    return True


def init_db() -> None:
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    with open_db() as con:
        con.executescript(SCHEMA_PATH.read_text("utf-8"))
        _migrate_v2(con)
        _migrate_v3(con)
        _migrate_v4(con)
        _migrate_v5(con)
        _migrate_v6(con)
        _migrate_v7(con)
        _migrate_v8(con)
        con.executescript(SCHEMA_PATH.read_text("utf-8"))
        shared_pool.init(con)
        controller_auth.init(con)
        notification_outbox.init(con)
        peer_signaling.init(con)
        global_vault.init(con)
        vault_settings.init(con)
        _add_column(con,"admin_sessions","controller_id","TEXT NOT NULL DEFAULT ''")
        _add_column(con,"location_purge","active_epoch","TEXT NOT NULL DEFAULT ''")
        con.execute("PRAGMA user_version=14")
    run_maintenance()


def run_maintenance() -> dict[str,int]:
    ts=now(); result={"events":0,"audit":0,"commands":0,"commandTombstones":0,"operations":0,"expiredOperations":0,"sessions":0,"enrollments":0,"pendingTokens":0,"resetTombstones":0}
    with open_db() as con:
        # Maintenance must advance expired commands without a controller read.
        con.execute("BEGIN IMMEDIATE")
        result["expiredCommands"]=expire_commands(con,ts)
        result["expiredOperations"]=expire_operations(con,ts)
        if EVENT_RETENTION_DAYS>0:
            result["events"]=con.execute("DELETE FROM events WHERE received_at<?",(ts-EVENT_RETENTION_DAYS*86400,)).rowcount
        if AUDIT_RETENTION_DAYS>0:
            result["audit"]=con.execute("DELETE FROM audit WHERE occurred_at<?",(ts-AUDIT_RETENTION_DAYS*86400,)).rowcount
        con.execute("DELETE FROM peer_rpc_responses WHERE expires_at<?",(ts,))
        result["commands"]=con.execute("DELETE FROM commands WHERE created_at<? AND state NOT IN ('queued','dispatched')",(ts-COMMAND_RETENTION_DAYS*86400,)).rowcount
        result["commandTombstones"]=con.execute("DELETE FROM command_tombstones WHERE retain_until<=?",(ts,)).rowcount
        result["operations"]=con.execute("DELETE FROM operations WHERE retain_until>0 AND retain_until<=? AND state NOT IN ('queued','dispatched','submitted')",(ts,)).rowcount
        result["notificationTombstones"]=notification_outbox.maintenance(con,ts)
        result["sessions"]=con.execute("DELETE FROM admin_sessions WHERE expires_at<=? OR last_seen_at<=? OR admin_fingerprint!=?",(ts,ts-SESSION_IDLE_TTL,session_fingerprint())).rowcount
        con.execute("DELETE FROM admin_login_challenges WHERE expires_at<=?",(ts,))
        controller_auth.maintenance(con,ts)
        result["enrollments"]=con.execute("DELETE FROM enrollment_tokens WHERE expires_at<?",(ts-86400,)).rowcount
        con.execute("DELETE FROM pairing_requests WHERE expires_at<?",(ts-86400,))
        expiring_tokens=[r["id"] for r in con.execute(
            "SELECT id FROM devices WHERE pending_token_expires_at>0 AND pending_token_expires_at<?",
            (ts,)).fetchall()]
        result["pendingTokens"]=con.execute("UPDATE devices SET pending_token_hash='',pending_token_expires_at=0 WHERE pending_token_expires_at>0 AND pending_token_expires_at<?",(ts,)).rowcount
        for device_id in expiring_tokens:
            resolve_active_operations(con, device_id, ts, "expired",
                                      {"reason": "pending_token_expired"},
                                      types={"device.token.rotate"})
        result["resetTombstones"]=con.execute("DELETE FROM device_reset_tombstones WHERE expires_at<?",(ts,)).rowcount
        result["peerSignals"]=peer_signaling.maintenance(con,ts)
    return result


def maintenance_loop() -> None:
    while True:
        time.sleep(MAINTENANCE_INTERVAL)
        try:
            removed=run_maintenance()
            if any(removed.values()): log.info("maintenance removed=%s",removed)
        except Exception:
            log.exception("maintenance_failed")


def audit(action: str, target: str, result: str, ip: str) -> None:
    try:
        with open_db() as con:
            con.execute(
                "INSERT INTO audit(occurred_at,action,target,result,ip) VALUES(?,?,?,?,?)",
                (now(), action[:80], target[:120], result[:80], ip[:80]),
            )
    except Exception:
        log.exception("audit_write_failed")


def totp_valid(code: str) -> bool:
    if not TOTP_SECRET:
        return True
    if not (code and code.isdigit() and len(code) == 6):
        return False
    try:
        padded = TOTP_SECRET.upper() + "=" * ((8 - len(TOTP_SECRET) % 8) % 8)
        key = base64.b32decode(padded, casefold=True)
    except Exception:
        log.error("Invalid SIMHUB_TOTP_SECRET")
        return False
    counter = int(time.time() // 30)
    for drift in (-1, 0, 1):
        msg = struct.pack(">Q", counter + drift)
        digest = hmac.new(key, msg, hashlib.sha1).digest()
        offset = digest[-1] & 0x0F
        val = (struct.unpack(">I", digest[offset:offset+4])[0] & 0x7FFFFFFF) % 1_000_000
        if hmac.compare_digest(f"{val:06d}", code):
            return True
    return False


def _cookie_session(headers) -> str:
    raw = headers.get("Cookie", "")
    if not raw:
        return ""
    try:
        c = SimpleCookie()
        c.load(raw)
        return c[SESSION_COOKIE].value if SESSION_COOKIE in c else ""
    except Exception:
        return ""


def session_fingerprint() -> str:
    return sha256_text("simhub-session-v2|" + ADMIN_TOKEN + "|" + ADMIN_PASSWORD_HASH)

def admin_password_hash() -> str:
    # Deployment can bootstrap from an environment hash. A password set through
    # the authenticated UI takes precedence, without rewriting Docker secrets.
    with open_db() as con:
        row=con.execute("SELECT password_hash FROM admin_credentials WHERE username=?",
            (ADMIN_USERNAME,)).fetchone()
    return str(row["password_hash"]) if row else ADMIN_PASSWORD_HASH

def verify_admin_password(presented: str) -> bool:
    """A separately hashed operator password. The emergency token remains supported."""
    if not presented or len(presented)>1024:
        return False
    phc=admin_password_hash()
    if phc:
        try:
            with password_work():
                return bool(_password_hasher.verify(phc,presented))
        except (argon2_errors.VerificationError,argon2_errors.InvalidHashError):
            return False
    return False

def verify_first_factor(username: str, presented: str) -> bool:
    valid_name=hmac.compare_digest(username, ADMIN_USERNAME)
    token_match=bool(ADMIN_TOKEN and hmac.compare_digest(presented,ADMIN_TOKEN))
    return valid_name and (token_match or verify_admin_password(presented))


def csrf_for_session(token: str) -> str:
    return hmac.new(ADMIN_TOKEN.encode(), ("simhub-csrf-v1|" + token).encode(), hashlib.sha256).hexdigest()

def session_valid(headers) -> bool:
    token = _cookie_session(headers)
    if not token or not TOKEN_RE.match(token):
        return False
    ts = now()
    digest = sha256_text(token)
    with open_db() as con:
        # Controller sessions must remain coupled to the live grant. Deleting
        # sessions during revoke alone cannot close a concurrent login window.
        row = con.execute(
            """SELECT s.expires_at,s.last_seen_at,s.admin_fingerprint,s.controller_id,
                      c.id AS live_controller
               FROM admin_sessions s LEFT JOIN controllers c
                 ON c.id=s.controller_id AND c.revoked_at IS NULL
                AND c.admin_fingerprint=s.admin_fingerprint
               WHERE s.token_hash=?""", (digest,)).fetchone()
        if (not row or row["expires_at"] <= ts
                or ts-row["last_seen_at"] >= SESSION_IDLE_TTL
                or not hmac.compare_digest(row["admin_fingerprint"], session_fingerprint())
                or (row["controller_id"] and not row["live_controller"])):
            if row:
                con.execute("DELETE FROM admin_sessions WHERE token_hash=?", (digest,))
            return False
        if headers.get("X-SimHub-Activity") == "1" and ts - row["last_seen_at"] >= 60:
            con.execute("UPDATE admin_sessions SET last_seen_at=? WHERE token_hash=?", (ts,digest))
    return True


def direct_admin_auth(headers) -> bool:
    auth = headers.get("Authorization", "")
    if not auth.startswith("Bearer "):
        return False
    presented = auth[7:]
    return bool(ADMIN_TOKEN and hmac.compare_digest(presented, ADMIN_TOKEN) and totp_valid(headers.get("X-SimHub-TOTP", "")))


def admin_auth(headers) -> bool:
    return session_valid(headers) or direct_admin_auth(headers)


def auth_rate_allowed(ip: str) -> bool:
    global _auth_gc_at
    ts = now()
    with _auth_lock:
        if ts - _auth_gc_at >= 30:
            for key in list(_auth_failures):
                valid = [v for v in _auth_failures[key] if ts-v < 60]
                if valid: _auth_failures[key] = valid
                else: _auth_failures.pop(key, None)
            _auth_gc_at = ts
        attempts = [v for v in _auth_failures.get(ip, []) if ts-v < 60]
        return len(attempts) < 5 and (ip in _auth_failures or len(_auth_failures) < 4096)


def auth_rate_fail(ip: str) -> None:
    with _auth_lock:
        if ip in _auth_failures or len(_auth_failures) < 4096:
            _auth_failures.setdefault(ip, []).append(now())


def auth_rate_success(ip: str) -> None:
    with _auth_lock:
        _auth_failures.pop(ip, None)


def create_session(ip: str, controller_id: str = "",
                   con: sqlite3.Connection | None = None) -> tuple[str,int]:
    """Issue a session. Controller callers supply their BEGIN IMMEDIATE login
    transaction so challenge consumption, live grant check and session issuance
    share a single serialization boundary with revocation.
    """
    token = new_token(48)
    ts = now()
    exp = ts + SESSION_TTL
    def insert(db: sqlite3.Connection) -> None:
        db.execute("DELETE FROM admin_sessions WHERE expires_at<=?", (ts,))
        if controller_id:
            live = db.execute(
                "SELECT 1 FROM controllers WHERE id=? AND revoked_at IS NULL AND admin_fingerprint=?",
                (controller_id,session_fingerprint())).fetchone()
            if not live:
                raise ValueError("Controller authorization was revoked")
        db.execute(
            "INSERT INTO admin_sessions(token_hash,created_at,expires_at,last_seen_at,ip,admin_fingerprint,controller_id) VALUES(?,?,?,?,?,?,?)",
            (sha256_text(token),ts,exp,ts,ip[:80],session_fingerprint(),controller_id),
        )
    if con is None:
        with open_db() as db:
            if controller_id:
                db.execute("BEGIN IMMEDIATE")
            insert(db)
    else:
        insert(con)
    return token, exp


def delete_session(headers) -> None:
    token = _cookie_session(headers)
    if token:
        with open_db() as con:
            con.execute("DELETE FROM admin_sessions WHERE token_hash=?", (sha256_text(token),))


def device_for_token(device_id: str, token: str, allow_pending: bool=False) -> sqlite3.Row | None:
    if not token or not TOKEN_RE.match(token):
        return None
    digest=sha256_text(token); ts=now()
    with open_db() as con:
        row = con.execute("SELECT * FROM devices WHERE id=?", (device_id,)).fetchone()
    if not row or row["revoked_at"] is not None:
        return None
    if hmac.compare_digest(row["token_hash"], digest):
        return row
    if allow_pending and row["pending_token_hash"] and row["pending_token_expires_at"]>=ts and hmac.compare_digest(row["pending_token_hash"],digest):
        return row
    return None


def device_credential_matches(row: sqlite3.Row | None, digest: str, allow_pending: bool = False) -> bool:
    """Credential identity only; callers enforce the endpoint's lifecycle rights."""
    return bool(row and (hmac.compare_digest(row["token_hash"], digest) or
        (allow_pending and row["pending_token_hash"] and row["pending_token_expires_at"] >= now()
         and hmac.compare_digest(row["pending_token_hash"], digest))))


def validate_cipher(obj: Any) -> bool:
    if not isinstance(obj, dict) or obj.get("alg") != "A256GCM":
        return False
    if obj.get("v") not in {1,2}:
        return False
    if not isinstance(obj.get("iv"), str) or not (8 <= len(obj["iv"]) <= 64):
        return False
    if not isinstance(obj.get("ct"), str) or not (16 <= len(obj["ct"]) <= 500_000):
        return False
    if obj.get("v") == 2 and (not isinstance(obj.get("kid"), str) or not (8 <= len(obj["kid"]) <= 80)):
        return False
    return True


def event_receipt(event_id: str, sequence: int, disposition: str) -> dict[str,Any]:
    """An accepted receipt may retire a queue item without claiming publication."""
    return {"accepted":True,"eventId":event_id,"serverSequence":sequence,
            "receiptState":disposition,"duplicate":disposition=="duplicate",
            "suppressed":disposition=="suppressed"}


def sanitize_metadata(kind: str, value: Any) -> dict[str,Any]:
    if not isinstance(value, dict):
        return {}
    allowed_by_kind = {
        "sms.received": {"parts","source"},
        "device.location": {"locationEpoch"},
        "sms.history": {"providerType","history"},
        "sms.sent": {"stage"},
        "sms.failed": {"stage","resultCode"},
        "sms.delivered": {"delivery"},
        "mms.history": {"metadataOnly"},
        "mms.received_pending": {"metadataOnly"},
    }
    allowed = allowed_by_kind.get(kind, set())
    out: dict[str,Any] = {}
    for key in allowed:
        if key not in value:
            continue
        v = value[key]
        if kind=="device.location":
            if key=="locationEpoch" and isinstance(v,str) and re.fullmatch(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",v):
                out[key]=v
            continue
        if isinstance(v, (str,int,float,bool)) or v is None:
            out[key] = v
    return out


def sanitize_telemetry(body: Any) -> dict[str,Any]:
    """Bounded numeric and boolean device health; never receives Wi-Fi identifiers."""
    if not isinstance(body,dict):return {}
    out:dict[str,Any]={}
    sample=body.get("sampledAt")
    if type(sample) is not int or not 0<sample<=now()+300:return {}
    out["sampledAt"]=sample
    pct=body.get("batteryPct")
    if type(pct) is int and 0<=pct<=100:out["batteryPct"]=pct
    for key in ("charging","wifiConnected","cellularConnected","internetValidated"):
        if type(body.get(key)) is bool:out[key]=body[key]
    level=body.get("wifiSignalLevel")
    if type(level) is int and 0<=level<=4:out["wifiSignalLevel"]=level
    rssi=body.get("wifiRssiDbm")
    if type(rssi) is int and -126<=rssi<=0:out["wifiRssiDbm"]=rssi
    channels=[]
    raw_signals=body.get("signals")
    if isinstance(raw_signals,list):
        for row in raw_signals[:8]:
            if not isinstance(row,dict):continue
            cid=row.get("channelId");rev=row.get("channelRevision")
            level=row.get("signalLevel")
            if not isinstance(cid,str) or not re.fullmatch(r"[A-Za-z0-9._:-]{1,160}",cid):continue
            if type(rev) is not int or not 0<rev<2**31:continue
            if level is not None and (type(level) is not int or not 0<=level<=4):continue
            channels.append({"channelId":cid,"channelRevision":rev,"signalLevel":level})
    if channels:out["signals"]=channels
    return out


def sanitize_state(body: Any) -> dict[str,Any]:
    if not isinstance(body, dict):
        return {}
    scalar = {"p2pPairedControllers","p2pIdentityId","peerRpcVersion","androidVersion","sdk","model","appVersion","network","pendingEvents","batteryPct","charging","sampledAt","manualRequestId","queueFailures","lastQueueFailureAt","nodeType","cryptoKeyId","cryptoKeyMode","appVersionCode","smsRoleHeld","smsMode","smsReadPermission","smsReceivePermission","smsSendPermission","smsSendAllowed","smsReceiveOperational","smsSendOperational","smsOperational","pendingCommandAcks","uploadedEventReceipts","lastEventUploadAt","lastEventUploadCount","uploadedEventTotal","lastUploadAttemptAt","lastUploadError","lastEventQueueError","lastSmsProviderChangeAt","lastSmsBroadcastAt","lastReconcileAt","lastReconcileCount","lastSmsReceivedAt","lastSmsSentAt","lastSyncSuccessAt","lastSyncError","smsProviderError","stateCollectionError","nextSyncAllowedAt","syncBackoffFailures","dataFallbackEnabled","dataFallbackChannelId","dataFallbackStatus","internetValidated","wifiConnected","cellularConnected","energyMode","effectiveEnergyMode","foregroundRelay","foregroundRelayRequested","lastCommandFetchAt","lastCommandFetchCount","lastCommandFetchError","smsChangeGeneration","smsScannedGeneration","locationSharingEnabled","locationPermissionGranted","locationRemoteAllowed","locationForegroundEligible","remoteOtaSupported","remoteOtaNativeSupported","remoteOtaDeveloperOverride","remoteOtaAuthorized","remoteOtaInstallPermission","remoteOtaStage","remoteOtaTarget","remoteOtaTargetCode","remoteOtaError","remoteOtaUpdatedAt"}
    out: dict[str,Any] = {}
    for k in scalar:
        v=body.get(k)
        if isinstance(v,(str,int,float,bool)) or v is None:
            out[k]=v
    # Recovery metadata is bounded and never contains a token, task ID or SMS.
    for key in ("oldestPendingEventAt", "oldestPendingAckAt", "nextRetryAt", "tokenRotationExpiresAt"):
        value=body.get(key)
        maximum=now()+300 if key.startswith("oldest") else now()+366*86400
        if type(value) is int and 0<=value<=maximum:
            out[key]=value
    if type(body.get("pendingTokenRotation")) is bool:
        out["pendingTokenRotation"]=body["pendingTokenRotation"]
    sampled=out.get("sampledAt")
    if type(sampled) is not int or sampled<=0 or sampled>now()+300:
        out.pop("sampledAt",None)
    request_id=out.get("manualRequestId")
    if not isinstance(request_id,str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,160}",request_id):
        out.pop("manualRequestId",None)
    telemetry=sanitize_telemetry(body)
    if telemetry:
        for key in ("sampledAt","batteryPct","charging","wifiConnected","cellularConnected","internetValidated","wifiSignalLevel","wifiRssiDbm"):
            out.pop(key,None)
        out.update(telemetry)
    else:
        # Older clients have no sample time: retain legacy scalar compatibility.
        out.pop("wifiSignalLevel",None)
        out.pop("wifiRssiDbm",None)
    # Energy diagnostics only allow numeric counters and the selected profile;
    # never accept arbitrary nested JSON as a relay-visible state field.
    stats=body.get("energyStats")
    if isinstance(stats,dict):
        energy={}
        for key in ("commandPolls","commandPollErrors","maintenanceRuns","reconciliationRuns","nextProviderFollowup"):
            value=stats.get(key)
            if type(value) is int and 0<=value<=10**13:
                energy[key]=value
        for key in ("mode","effectiveMode"):
            if stats.get(key) in ("eco","balanced","realtime"):
                energy[key]=stats[key]
        out["energyStats"]=energy
    # Queue visibility is metadata-only; never accept task IDs, numbers or bodies.
    tasks=[]
    for item in body.get("pendingEventTasks",[]) if isinstance(body.get("pendingEventTasks"),list) else []:
        if not isinstance(item,dict):
            continue
        kind=item.get("kind"); queued=item.get("queuedAt")
        if isinstance(kind,str) and re.fullmatch(r"[a-z0-9._-]{1,64}",kind) and type(queued) is int and 0<=queued<=now()+300:
            tasks.append({"kind":kind,"queuedAt":queued})
        if len(tasks)>=10:
            break
    out["pendingEventTasks"]=tasks
    capabilities=[]
    for cap in body.get("capabilities",[]) if isinstance(body.get("capabilities"),list) else []:
        if isinstance(cap,str) and re.fullmatch(r"[a-z0-9._-]{1,64}",cap):
            capabilities.append(cap)
    out["capabilities"]=capabilities[:64]

    subs=[]
    for item in body.get("subscriptions",[]) if isinstance(body.get("subscriptions"),list) else []:
        if not isinstance(item,dict):
            continue
        x={}
        for k in {"subscriptionId","channelId","channelRevision","slotIndex","carrierName","displayName","isEmbedded","opportunistic","signalLevel","signalDbm","signalRssi","signalRsrp","signalRsrq","signalSinr","serviceState","roaming","networkType"}:
            v=item.get(k)
            if isinstance(v,(str,int,float,bool)) or v is None:
                x[k]=v
        if "subscriptionId" in x:
            subs.append(x)
    out["subscriptions"]=subs[:32]

    channels=[]
    for item in body.get("channels",[]) if isinstance(body.get("channels"),list) else []:
        if not isinstance(item,dict):
            continue
        x={}
        for k in {"id","localId","kind","revision","slotIndex","carrierName","displayName","isEmbedded","opportunistic","signalLevel","signalRsrp","signalRsrq","signalSinr","serviceState","roaming","networkType"}:
            v=item.get(k)
            if isinstance(v,(str,int,float,bool)) or v is None:
                x[k]=v
        if isinstance(x.get("id"),str) and x["id"]:
            channels.append(x)
    out["channels"]=channels[:64]
    item=body.get("encryptedSimNumbers")
    if isinstance(item,dict) and isinstance(item.get("eventId"),str) and isinstance(item.get("occurredAt"),int) and validate_cipher(item.get("ciphertext")):
        out["encryptedSimNumbers"]={"eventId":item["eventId"][:128],"occurredAt":item["occurredAt"],"ciphertext":item["ciphertext"]}
    return out

def normalize_node_type(value: Any) -> str:
    v=str(value or "android").lower()
    return v if v in {"android","modem","gateway"} else "android"


def normalize_capabilities(value: Any) -> list[str]:
    out=[]
    for cap in value if isinstance(value,list) else []:
        if isinstance(cap,str) and re.fullmatch(r"[a-z0-9._-]{1,64}",cap):
            out.append(cap)
    return out[:64]


def normalize_wrapped_key(key_id: Any, wrapped: Any) -> tuple[str,dict[str,Any]]:
    kid=str(key_id or "")
    if not kid:
        return "",{}
    if len(kid)>80 or not re.fullmatch(r"[A-Za-z0-9_-]{8,80}",kid):
        raise ValueError("Invalid keyId")
    if not validate_cipher(wrapped):
        raise ValueError("Invalid wrapped key envelope")
    return kid,wrapped


def sync_node_key_operation(con: sqlite3.Connection, command_id: str, state: str, ts: int,
                            reason: str = "") -> None:
    """Mirror a command-backed node-key rotation into its operation receipt."""
    if not command_id or state not in operations.CANONICAL_STATE_SET:
        return
    try:
        rows = con.execute(
            "SELECT id FROM operations WHERE command_id=? AND type='node_key.rotate'",
            (command_id,)).fetchall()
    except sqlite3.OperationalError:
        return  # minimal legacy-schema test fixtures have no operations table
    if not rows:
        return
    evidence: dict[str, Any] = {"commandId": command_id}
    if reason:
        evidence["reason"] = reason[:120]
    retain = (ts + OPERATION_RETENTION_DAYS * 86400
              if state in {"succeeded", "failed", "rejected", "expired", "outcome_unknown"} else 0)
    for row in rows:
        operations.transition_operation(con, row[0], state=state, evidence=evidence,
                                        now_ts=ts, retain_until=retain)


def resolve_active_operations(con: sqlite3.Connection, device_id: str, ts: int, state: str,
                              evidence: dict[str, Any], *, types: set[str] | None = None) -> int:
    """Resolve active operation rows for a device, choosing a legal terminal state."""
    clauses = ["subject_kind='device'", "subject_id=?",
               "state IN ('queued','dispatched','submitted')"]
    args: list[Any] = [device_id]
    if types:
        type_list = sorted(types)
        clauses.append("type IN (" + ",".join("?" for _ in type_list) + ")")
        args.extend(type_list)
    rows = con.execute("SELECT id,state FROM operations WHERE " + " AND ".join(clauses),
                       args).fetchall()
    for row in rows:
        target = state
        if operations.transition_disposition(row["state"], target) == "ignored":
            target = "outcome_unknown"
            if operations.transition_disposition(row["state"], target) == "ignored":
                target = "failed"
                if operations.transition_disposition(row["state"], target) == "ignored":
                    continue
        operations.transition_operation(con, row["id"], state=target, evidence=evidence,
                                        now_ts=ts, retain_until=ts+OPERATION_RETENTION_DAYS*86400)
    return len(rows)


def expire_operations(con: sqlite3.Connection, ts: int) -> int:
    """Move stale active operations to a terminal state before retention pruning."""
    rows = con.execute(
        "SELECT id,state,expires_at,retain_until FROM operations "
        "WHERE state IN ('queued','dispatched','submitted') "
        "AND ((expires_at>0 AND expires_at<=?) OR (retain_until>0 AND retain_until<=?))",
        (ts, ts)).fetchall()
    for row in rows:
        target = "expired"
        if operations.transition_disposition(row["state"], target) == "ignored":
            target = "outcome_unknown"
        past_retention = row["retain_until"] > 0 and row["retain_until"] <= ts
        operations.transition_operation(
            con, row["id"], state=target, evidence={"reason": "operation_expired"},
            now_ts=ts, retain_until=0 if past_retention else ts+OPERATION_RETENTION_DAYS*86400)
    return len(rows)


def complete_token_rotation_operations(con: sqlite3.Connection, device_id: str, ts: int, issued: int,
                                       op_id: str | None, request_digest: str,
                                       actor_kind: str, actor_id_safe: str) -> str:
    """Close every pending token-rotation operation and record an explicit commit op."""
    active = con.execute(
        "SELECT id FROM operations WHERE type='device.token.rotate' AND subject_kind='device' "
        "AND subject_id=? AND state IN ('queued','dispatched','submitted') ORDER BY updated_at ASC",
        (device_id,)).fetchall()
    for row in active:
        operations.transition_operation(con, row[0], state="succeeded",
                                        evidence={"tokenIssuedAt": issued}, now_ts=ts,
                                        retain_until=ts+OPERATION_RETENTION_DAYS*86400)
    if op_id:
        operations.create_operation(
            con, operation_id=op_id, operation_type="device.token.rotate",
            subject_kind="device", subject_id=device_id, actor_kind=actor_kind,
            actor_id_safe=actor_id_safe, request_digest=request_digest, state="succeeded",
            evidence={"tokenIssuedAt": issued}, now_ts=ts,
            retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        return op_id
    if active:
        return active[0][0]
    new_id = operations.new_operation_id()
    operations.create_operation(
        con, operation_id=new_id, operation_type="device.token.rotate",
        subject_kind="device", subject_id=device_id, actor_kind=actor_kind,
        actor_id_safe=actor_id_safe, request_digest=request_digest, state="succeeded",
        evidence={"tokenIssuedAt": issued}, now_ts=ts,
        retain_until=ts+OPERATION_RETENTION_DAYS*86400)
    return new_id


def expire_commands(con: sqlite3.Connection, ts: int, device_id: str | None = None) -> int:
    """Stop delivery at expiry without asserting that a dispatched command did not run."""
    scope = " AND device_id=?" if device_id is not None else ""
    lookup_args = (ts, device_id) if device_id is not None else (ts,)
    queued_ids = [r[0] for r in con.execute(
        "SELECT id FROM commands WHERE state='queued' AND expires_at<=?" + scope,
        lookup_args).fetchall()]
    dispatched_ids = [r[0] for r in con.execute(
        "SELECT id FROM commands WHERE state='dispatched' AND expires_at<=?" + scope,
        lookup_args).fetchall()]
    args = (ts, ts, device_id) if device_id is not None else (ts, ts)
    queued=con.execute("UPDATE commands SET state='expired',ack_at=? "
                "WHERE state='queued' AND expires_at<=?" + scope, args).rowcount
    uncertain=con.execute("UPDATE commands SET state='outcome_unknown',ack_at=? "
                "WHERE state='dispatched' AND expires_at<=?" + scope, args).rowcount
    for command_id in queued_ids:
        sync_node_key_operation(con, command_id, "expired", ts, "command_expired")
    for command_id in dispatched_ids:
        sync_node_key_operation(con, command_id, "outcome_unknown", ts,
                                "command_dispatch_outcome_unknown")
    return queued+uncertain


def signal_stream() -> None:
    global _stream_epoch
    with _stream_condition:
        _stream_epoch += 1
        _stream_condition.notify_all()


def queue_sms_notification(con: sqlite3.Connection, event_id: str, device_id: str,
                           device_name: str, has_otp: bool, occurred_at: int) -> None:
    """Enqueue delivery in the SAME transaction that accepts a new SMS event."""
    providers=[channel for channel,configured in (
        ("webhook",NOTIFY_WEBHOOK),("bark",NOTIFY_BARK_URL),("ntfy",NOTIFY_NTFY_URL))
        if configured]
    if not providers or abs(now()-occurred_at)>NOTIFY_MAX_AGE:
        return
    if NOTIFY_OTP_ONLY and not has_otp:
        return
    if NOTIFY_DEVICE_IDS and device_id not in NOTIFY_DEVICE_IDS:
        return
    meta={"device":device_name,"hasOtp":has_otp,"occurredAt":occurred_at}
    ts=now()
    for channel in providers:
        if not notification_outbox.enqueue(con,device_id,event_id,channel,
                                           meta,ts,occurred_at+NOTIFY_MAX_AGE):
            log.warning("notification_outbox_not_enqueued channel=%s",channel)


def deliver_notification(entry: dict[str,Any]) -> None:
    """Perform one provider request; caller persists success/retry separately."""
    channel=entry["channel"];payload=entry["payload"]
    message=payload["message"]
    if channel=="webhook" and NOTIFY_WEBHOOK:
        headers={"Content-Type":"application/json",
                 "X-SimHub-Delivery-Id":str(entry["id"])}
        if NOTIFY_BEARER:
            headers["Authorization"]="Bearer "+NOTIFY_BEARER
        request=urllib.request.Request(NOTIFY_WEBHOOK,
            data=json.dumps({k:v for k,v in payload.items() if k!="hasOtp"}).encode("utf-8"),
            headers=headers,method="POST")
    elif channel=="bark" and NOTIFY_BARK_URL:
        request=urllib.request.Request(NOTIFY_BARK_URL,
            data=json.dumps({"title":"SIM Hub","body":message,"group":"SIM Hub"}).encode("utf-8"),
            headers={"Content-Type":"application/json"},method="POST")
    elif channel=="ntfy" and NOTIFY_NTFY_URL:
        headers={"Title":"SIM Hub","Priority":"4" if payload.get("hasOtp") else "3",
                 "Content-Type":"text/plain; charset=utf-8"}
        if NOTIFY_NTFY_TOKEN:
            headers["Authorization"]="Bearer "+NOTIFY_NTFY_TOKEN
        request=urllib.request.Request(NOTIFY_NTFY_URL,data=message.encode("utf-8"),
                                       headers=headers,method="POST")
    else:
        raise ValueError("notification_provider_not_configured")
    with urllib.request.urlopen(request,timeout=5) as response:
        response.read(1024)


def notification_loop() -> None:
    """Durable provider acceptance with bounded retry and crash recovery.

    An external provider may receive the same event twice if the process exits
    after HTTP success but before the local ACK. Never claim exactly-once.
    """
    while True:
        due=[]
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                due=notification_outbox.claim(con,now(),limit=8)
            for entry in due:
                error=""
                try:
                    deliver_notification(entry)
                    success=True
                except Exception as exc:
                    success=False
                    error=type(exc).__name__
                    log.warning("notification_delivery_retry channel=%s reason=%s",
                                entry["channel"],error)
                with open_db() as con:
                    # Pair the lease attempt check and final state update in
                    # one writer transaction, even with multiple relay workers.
                    con.execute("BEGIN IMMEDIATE")
                    notification_outbox.finish(con,entry["id"],success,now(),error,
                                               expected_attempt=entry["attempts"])
        except Exception:
            log.exception("notification_outbox_worker_failed")
        time.sleep(5 if due else 15)


def push_tickle_async(device_id: str, reason: str) -> None:
    if not PUSH_TICKLE_URL:
        return
    payload={"source":"simhub","deviceId":device_id,"reason":reason,"occurredAt":now()}
    def send() -> None:
        try:
            req=urllib.request.Request(
                PUSH_TICKLE_URL,
                data=json.dumps(payload).encode(),
                headers={"Content-Type":"application/json", **({"Authorization":f"Bearer {PUSH_TICKLE_BEARER}"} if PUSH_TICKLE_BEARER else {})},
                method="POST",
            )
            urllib.request.urlopen(req,timeout=5).read(1024)
        except Exception as exc:
            log.warning("push_tickle_failed %s",type(exc).__name__)
    if not _outbound_executor.submit(send):
        log.warning("push_tickle_dropped queue_full")


def http_log_field(value: Any, limit: int) -> str:
    """Keep each untrusted field bounded and unable to create lines or terminal controls."""
    text=str(value)[:limit]
    text=text.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")
    return "".join(char if char.isprintable() else f"\\u{ord(char):04x}" for char in text)


def operation_actor(handler: Any) -> tuple[str, str]:
    """Return a safe actor identity for real HTTP handlers and test fixtures."""
    headers = handler.headers
    if direct_admin_auth(headers):
        return "admin", "direct"
    token = _cookie_session(headers)
    if token:
        with open_db() as con:
            row = con.execute("SELECT controller_id FROM admin_sessions WHERE token_hash=?",
                              (sha256_text(token),)).fetchone()
        if row and row["controller_id"]:
            return "controller", str(row["controller_id"])[:128]
        if row:
            return "admin", "session"
    if headers.get("Authorization", "").startswith("Device "):
        return "device", str(headers.get("X-SimHub-Device-Id", ""))[:128]
    return "admin", "session"


def operation_id_from_request(handler: Any, body: dict[str, Any] | None = None) -> tuple[bool, str | None]:
    raw = handler.headers.get("X-SimHub-Operation-Id", "").strip()
    if not raw and isinstance(body, dict):
        raw = str(body.get("operationId") or "").strip()
    if not raw:
        return True, None
    if not re.fullmatch(r"[A-Za-z0-9_.:-]{8,160}", raw):
        handler.send_error_json(400, "invalid_operation_id", "operationId must be 8-160 safe characters")
        return False, None
    return True, raw


def operation_replay_response(existing: dict[str, Any], base: dict[str, Any]) -> dict[str, Any]:
    out = dict(base)
    out["operationId"] = existing["operationId"]
    out["duplicate"] = True
    return out


class SimHubHandler(BaseHTTPRequestHandler):
    server_version = "SimHubRelay/0.6.0"
    sys_version = ""

    def log_message(self, fmt: str, *args) -> None:
        try:
            path=urllib.parse.urlsplit(getattr(self,"path","")).path
        except ValueError:
            path="<invalid-target>"
        # BaseHTTPRequestHandler uses different argument orders for access and
        # error logs. Keep only the numeric status, never a raw request error.
        raw_status=args[1] if fmt=='"%s" %s %s' and len(args)>1 else args[0] if args else None
        try: status=int(raw_status)
        except (TypeError,ValueError): status=0
        if not 100<=status<=599: status=0
        log.info("http %s %s -> %s", http_log_field(getattr(self,"command",""),32),
                 http_log_field(path,2048),status)

    @property
    def ip(self) -> str:
        return forwarded_client_ip(self.client_address[0],self.headers)

    def security_headers(self) -> None:
        self.send_header("X-Content-Type-Options","nosniff")
        self.send_header("X-Frame-Options","DENY")
        self.send_header("Referrer-Policy","no-referrer")
        self.send_header("Cache-Control","no-store")
        self.send_header("Permissions-Policy","camera=(), microphone=(), geolocation=()")
        self.send_header("Cross-Origin-Opener-Policy","same-origin")
        self.send_header("Cross-Origin-Resource-Policy","same-origin")
        self.send_header("X-Permitted-Cross-Domain-Policies","none")
        self.send_header("Content-Security-Policy","default-src 'self'; connect-src 'self'; img-src 'self' data:; frame-src https://www.openstreetmap.org; style-src 'self'; script-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'; manifest-src 'self'")

    def send_json(self,status:int,obj:Any,extra_headers:dict[str,str]|None=None) -> None:
        queue = getattr(_http_defer, "queue", None)
        if queue is not None:
            queue.append(lambda: self._send_json_now(status, obj, extra_headers))
            return
        self._send_json_now(status, obj, extra_headers)

    def _send_json_now(self,status:int,obj:Any,extra_headers:dict[str,str]|None=None) -> None:
        data=json.dumps(obj,ensure_ascii=False,separators=(",",":")).encode()
        self.send_response(status)
        self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Content-Length",str(len(data)))
        # This handler uses HTTP/1.0 and closes after each response. Make that
        # explicit so clients never reuse an already-closing TLS connection.
        self.send_header("Connection","close")
        self.close_connection=True
        if extra_headers:
            for k,v in extra_headers.items():
                self.send_header(k,v)
        self.security_headers()
        self.end_headers()
        self.wfile.write(data)

    def send_error_json(self,status:int,code:str,message:str) -> None:
        self.send_json(status,{"error":code,"message":message},{"Retry-After":"60"} if status==429 else None)

    def read_json(self) -> dict[str,Any] | None:
        path=self.route()[0]
        max_body = MAX_JSON_BODY if re.search(r"/(?:events|commands|state|events/batch|pool/messages|peer-response|peer-signaling/sessions/[^/]+/signal)$",path) else 65536
        try:
            length=int(self.headers.get("Content-Length","0"))
        except ValueError:
            self.send_error_json(411,"length_required","Invalid Content-Length"); return None
        if length<=0 or length>max_body:
            self.send_error_json(413 if length>max_body else 400,"invalid_body","JSON body size exceeds route limit"); return None
        try:
            data=json.loads(self.rfile.read(length))
            if not isinstance(data,dict): raise ValueError()
            return data
        except Exception:
            self.send_error_json(400,"invalid_json","Body must be a JSON object"); return None

    def require_admin(self) -> bool:
        if not auth_rate_allowed(self.ip):
            self.send_error_json(429,"rate_limited","Too many authentication failures"); return False
        if admin_auth(self.headers):
            if not self.csrf_valid():
                audit("auth.csrf","","denied",self.ip)
                self.send_error_json(403,"invalid_csrf","CSRF token required"); return False
            if not rate_allowed("admin", _cookie_session(self.headers) or self.ip, 120):
                self.send_error_json(429,"rate_limited","Admin request rate exceeded"); return False
            # A valid session is not proof of a freshly supplied first or second
            # factor and cannot erase either factor's failed-attempt history.
            return True
        auth_rate_fail(self.ip)
        audit("auth.admin","","denied",self.ip)
        self.send_error_json(401,"unauthorized","Authenticated admin session required"); return False

    def require_device(self,device_id:str) -> sqlite3.Row | None:
        if not rate_allowed("device", device_id+":"+self.ip, 180):
            self.send_error_json(429,"rate_limited","Device request rate exceeded"); return None
        auth=self.headers.get("Authorization","")
        if not auth.startswith("Device "):
            self.send_error_json(401,"unauthorized","Device token required"); return None
        row=device_for_token(device_id,auth[7:])
        if not row:
            # A deleted node can safely acknowledge its own reset once more, but
            # only with the exact revoked token retained in a bounded tombstone.
            # Other endpoints and unknown tokens remain unauthorized.
            if self.path.split("?",1)[0].endswith("/reset") and TOKEN_RE.fullmatch(auth[7:]):
                with open_db() as con:
                    receipt=con.execute(
                        "SELECT 1 FROM device_reset_tombstones WHERE device_id=? AND token_hash=? AND expires_at>?",
                        (device_id,sha256_text(auth[7:]),now())
                    ).fetchone()
                if receipt:
                    self.send_json(410,{"resetRequired":True,"status":"deleted"}); return None
            audit("auth.device",device_id,"denied",self.ip)
            self.send_error_json(401,"unauthorized","Invalid or revoked device token"); return None
        if row["reset_requested_at"] and not self.path.split("?",1)[0].endswith("/reset"):
            self.send_error_json(409,"device_reset_pending","Only a reset acknowledgement is allowed"); return None
        return row

    def device_auth_from_headers(self) -> bool:
        device_id=self.headers.get("X-SimHub-Device-Id","")
        auth=self.headers.get("Authorization","")
        return bool(device_id and auth.startswith("Device ") and device_for_token(device_id,auth[7:]))

    def operation_actor(self) -> tuple[str, str]:
        """Return a safe actor identity; never store tokens or session hashes."""
        if direct_admin_auth(self.headers):
            return "admin", "direct"
        token = _cookie_session(self.headers)
        if token:
            with open_db() as con:
                row = con.execute("SELECT controller_id FROM admin_sessions WHERE token_hash=?",
                                  (sha256_text(token),)).fetchone()
            if row and row["controller_id"]:
                return "controller", str(row["controller_id"])[:128]
            if row:
                return "admin", "session"
        if self.headers.get("Authorization", "").startswith("Device "):
            return "device", str(self.headers.get("X-SimHub-Device-Id", ""))[:128]
        return "admin", "session"

    def operation_id_from_request(self, body: dict[str, Any] | None = None) -> tuple[bool, str | None]:
        raw = self.headers.get("X-SimHub-Operation-Id", "").strip()
        if not raw and isinstance(body, dict):
            raw = str(body.get("operationId") or "").strip()
        if not raw:
            return True, None
        if not re.fullmatch(r"[A-Za-z0-9_.:-]{8,160}", raw):
            self.send_error_json(400, "invalid_operation_id", "operationId must be 8-160 safe characters")
            return False, None
        return True, raw

    def operation_replay_response(self, existing: dict[str, Any], base: dict[str, Any]) -> dict[str, Any]:
        out = dict(base)
        out["operationId"] = existing["operationId"]
        out["duplicate"] = True
        return out

    def get_operation(self, operation_id: str) -> None:
        ts = now()
        with open_db() as con:
            expire_commands(con, ts)
            row = con.execute(
                "SELECT id,device_id,type,created_at,expires_at,ack_at,state,result_json FROM commands WHERE id=?",
                (operation_id,)).fetchone()
            if row is not None:
                self.send_json(200, operations.command_operation(row)); return
            row = con.execute(
                "SELECT id,device_id,type,created_at,expires_at,ack_at,state,purged_at FROM command_tombstones WHERE id=?",
                (operation_id,)).fetchone()
            if row is not None:
                self.send_json(200, operations.command_operation(row, purged=True)); return
            result = operations.lookup_operation(con, operation_id)
        if result is None:
            self.send_error_json(404, "operation_not_found", "Operation not found"); return
        self.send_json(200, result)

    def get_operations(self, q: dict[str, list[str]]) -> None:
        subject_kind = q.get("subject_kind", [""])[0][:40]
        subject_id = q.get("subject_id", [""])[0][:160]
        operation_type = q.get("type", [""])[0][:80]
        state = q.get("state", [""])[0][:40]
        if state and state not in operations.CANONICAL_STATE_SET:
            self.send_error_json(400, "invalid_state", "Unknown operation state"); return
        try:
            limit = max(1, min(int(q.get("limit", ["20"])[0]), 100))
        except ValueError:
            limit = 20
        with open_db() as con:
            expire_commands(con, now())
            items = operations.list_operations(con, subject_kind=subject_kind, subject_id=subject_id,
                                               operation_type=operation_type, state=state, limit=limit)
            if subject_kind in ("", "device"):
                clauses = []
                values: list[Any] = []
                if subject_id:
                    clauses.append("device_id=?"); values.append(subject_id)
                if operation_type:
                    clauses.append("type=?"); values.append(operation_type)
                if state:
                    clauses.append("state=?"); values.append(state)
                where = (" WHERE " + " AND ".join(clauses)) if clauses else ""
                for table, purged in (("commands", False), ("command_tombstones", True)):
                    extra_cols = ",purged_at" if purged else ",result_json"
                    rows = con.execute(
                        f"SELECT id,device_id,type,created_at,expires_at,ack_at,state{extra_cols} FROM {table}{where} ORDER BY created_at DESC LIMIT ?",
                        (*values, limit)).fetchall()
                    items.extend(operations.command_operation(row, purged=purged) for row in rows)
            items.sort(key=lambda item: (item.get("updatedAt") or 0, item.get("createdAt") or 0), reverse=True)
        self.send_json(200, {"operations": items[:limit]})

    def route(self) -> tuple[str,list[str],dict[str,list[str]]]:
        parsed=urllib.parse.urlsplit(self.path)
        return parsed.path,[urllib.parse.unquote(p) for p in parsed.path.split("/") if p],urllib.parse.parse_qs(parsed.query)

    def is_device_route(self, method: str, path: str) -> bool:
        if method == "POST" and path == "/api/v1/enroll": return True
        if method == "POST" and path == "/api/v1/pairings/start": return True
        if re.fullmatch(r"/api/v1/pairings/[^/]+/status",path): return method=="GET"
        if re.fullmatch(r"/api/v1/pairings/[^/]+/complete",path): return method=="POST"
        if method == "GET" and path == "/api/v1/ota": return True
        if re.fullmatch(r"/api/v1/devices/[^/]+/lifecycle", path): return method == "GET"
        if re.fullmatch(r"/api/v1/devices/[^/]+/reset", path): return method == "POST"
        if re.fullmatch(r"/api/v1/devices/[^/]+/location/(?:activate|purge)",path): return method=="POST"
        if re.fullmatch(r"/api/v1/devices/[^/]+/commands/pending", path):
            return method == "GET"
        if re.fullmatch(r"/api/v1/devices/[^/]+/(?:events(?:/batch)?|state|heartbeat|token/(?:prepare|commit))", path):
            return method == "POST"
        if re.fullmatch(r"/api/v1/devices/[^/]+/pool(?:/(?:request|messages))?",path): return method in {"GET","POST"}
        if re.fullmatch(r"/api/v1/devices/[^/]+/commands/[^/]+/peer-response",path):return method == "POST"
        if re.fullmatch(r"/api/v1/devices/[^/]+/commands/[^/]+/ack", path):
            return method == "POST"
        if re.fullmatch(r"/api/v1/devices/[^/]+/peer-signaling/(?:challenge|binding)", path):
            return method == "POST"
        if re.fullmatch(r"/api/v1/devices/[^/]+/peer-signaling/(?:bindings|sessions)", path):
            return method == "GET"
        if re.fullmatch(r"/api/v1/devices/[^/]+/peer-signaling/sessions/[^/]+/(?:join|signal|ack|close)", path):
            return method == "POST"
        if re.fullmatch(r"/api/v1/devices/[^/]+/peer-signaling/sessions/[^/]+/poll", path):
            return method == "GET"
        return False

    def preflight(self, method: str, path: str) -> bool:
        if method == "GET" and path in {"/healthz", "/readyz"}:
            if ipaddress.ip_address(self.client_address[0]).is_loopback or (DOCKER_GATEWAY_IP and self.client_address[0] == DOCKER_GATEWAY_IP): return True
            self.send_error_json(404,"not_found","Endpoint not available publicly"); return False
        # Distinct budgets prevent static shell reloads / multiple enrolled devices
        # behind one NAT from exhausting the authentication request budget.
        bucket = "auth" if path.startswith("/api/v1/auth/") else ("api" if path.startswith("/api/") else "static")
        budget = 180 if bucket == "auth" else (600 if bucket == "api" else 500)
        if not rate_allowed("ip:"+bucket, self.ip, budget):
            self.send_error_json(429, "rate_limited", "Request rate exceeded"); return False
        origin = self.headers.get("Origin", "").rstrip("/")
        if origin:
            allowed = {MANAGEMENT_ORIGIN, PUBLIC_BASE_URL}
            if origin not in allowed or self.headers.get("Sec-Fetch-Site", "") == "cross-site":
                self.send_error_json(403, "bad_origin", "Untrusted origin"); return False
        if SEPARATE_SURFACES:
            admin_host = urllib.parse.urlsplit(MANAGEMENT_ORIGIN).netloc.lower()
            device_host = urllib.parse.urlsplit(PUBLIC_BASE_URL).netloc.lower()
            request_host = self.headers.get("Host", "").lower()
            if request_host not in {admin_host, device_host}:
                self.send_error_json(421, "host_mismatch", "Unrecognized hostname"); return False
            if request_host == device_host and not self.is_device_route(method, path):
                self.send_error_json(404, "not_found", "Endpoint is not available on the device origin"); return False
            if request_host == admin_host and self.is_device_route(method, path) and path != "/api/v1/ota":
                self.send_error_json(404, "not_found", "Endpoint is not available on the management origin"); return False
        if method in {"POST","PATCH","PUT"}:
            if self.headers.get("Content-Type", "").split(";",1)[0].strip().lower() != "application/json":
                self.send_error_json(415, "unsupported_media_type", "JSON Content-Type required"); return False
        return True

    def csrf_valid(self) -> bool:
        if self.command in {"GET", "HEAD", "OPTIONS"}: return True
        if direct_admin_auth(self.headers): return True
        raw = _cookie_session(self.headers)
        token = self.headers.get("X-SimHub-CSRF", "")
        return bool(raw and token and hmac.compare_digest(token, csrf_for_session(raw)))

    def require_stepup(self) -> bool:
        if not self.require_admin(): return False
        if direct_admin_auth(self.headers): return True
        token = _cookie_session(self.headers)
        if token:
            with open_db() as con:
                row = con.execute("SELECT elevated_until FROM admin_sessions WHERE token_hash=?", (sha256_text(token),)).fetchone()
                if row and row["elevated_until"] >= now(): return True
        self.send_error_json(403, "stepup_required", "Recent second-factor verification required")
        return False

    def _signal_after(self, q: dict[str, list[str]]) -> int:
        try:
            after = int(q.get("after", ["0"])[0])
        except (TypeError, ValueError) as error:
            raise peer_signaling.SignalingRejected("invalid_request", 400) from error
        if after < 0:
            raise peer_signaling.SignalingRejected("invalid_request", 400)
        return after

    def peer_signaling_device(self, device_id: str, p: list[str], q: dict[str, list[str]]) -> None:
        """Node surface: Device token only. Opaque frames never touch commands or PeerRpc."""
        if not self.require_device(device_id): return
        tail = p[5:]
        try:
            if self.command == "GET":
                if tail == ["bindings"]:
                    with signal_db() as con: result = peer_signaling.list_bindings(con, device_id, now())
                    self.send_json(200, result); return
                if tail == ["sessions"]:
                    with signal_db() as con: result = peer_signaling.list_sessions(con, device_id, now())
                    self.send_json(200, result); return
                if len(tail) == 3 and tail[0] == "sessions" and tail[2] == "poll":
                    after = self._signal_after(q)
                    with signal_db() as con:
                        result = peer_signaling.poll(con, tail[1], "node", after, now(), device_id=device_id)
                    self.send_json(200, result); return
                raise peer_signaling.SignalingRejected("not_found", 404)
            body = self.read_json()
            if body is None: return
            if tail == ["challenge"]:
                with signal_db() as con: result = peer_signaling.challenge(con, "node", device_id, now())
                self.send_json(200, result); return
            if tail == ["binding"]:
                with signal_db() as con: result = peer_signaling.bind(con, device_id, body, now())
                audit("peer-signaling.binding", device_id, "ok" if result["created"] else "updated", self.ip)
                self.send_json(201 if result["created"] else 200, result); return
            if len(tail) == 3 and tail[0] == "sessions":
                action = tail[2]
                if action == "join":
                    with signal_db() as con:
                        result = peer_signaling.join_session(con, device_id, tail[1], body, now())
                    # The node is authenticated and its signed pair binding was verified.
                    # Optional TURN credentials are independent of the encrypted signaling frames.
                    result["iceServers"] = peer_turn.configured_ice(now())
                    audit("peer-signaling.join", device_id, "ok", self.ip)
                elif action == "signal":
                    with signal_db() as con:
                        result = peer_signaling.send_frame(con, tail[1], "node", body.get("frame"), now(),
                                                           device_id=device_id)
                elif action == "ack":
                    with signal_db() as con:
                        result = peer_signaling.ack(con, tail[1], "node", body.get("seq"), now(),
                                                    device_id=device_id)
                elif action == "close":
                    with signal_db() as con:
                        result = peer_signaling.close_session(con, tail[1], now(), device_id=device_id)
                else:
                    raise peer_signaling.SignalingRejected("not_found", 404)
                self.send_json(201 if action == "signal" else 200, result); return
            raise peer_signaling.SignalingRejected("not_found", 404)
        except peer_signaling.SignalingRejected as error:
            audit("peer-signaling.device", device_id, "denied", self.ip)
            self.send_json(error.status, {"error": error.code})

    def peer_signaling_controller(self, p: list[str], q: dict[str, list[str]]) -> None:
        """Controller surface: admin session + CSRF; the one-time session token
        scopes frame operations to the session this controller created."""
        if not self.require_admin(): return
        tail = p[3:]
        token = self.headers.get("X-SimHub-Signal-Token", "")
        try:
            if self.command == "GET":
                if len(tail) == 4 and tail[1] == "sessions" and tail[3] == "poll":
                    after = self._signal_after(q)
                    with signal_db() as con:
                        result = peer_signaling.poll(con, tail[2], "controller", after, now(), token)
                    self.send_json(200, result); return
                raise peer_signaling.SignalingRejected("not_found", 404)
            body = self.read_json()
            if body is None: return
            if tail == ["peer-signaling", "challenge"]:
                with signal_db() as con:
                    result = peer_signaling.controller_challenge(con, str(body.get("bindingId", "")), now())
                self.send_json(200, result); return
            if tail == ["peer-signaling", "sessions"]:
                with signal_db() as con: result = peer_signaling.create_session(con, body, now())
                result["iceServers"] = peer_turn.configured_ice(now())
                audit("peer-signaling.session", result["sessionId"], "ok", self.ip)
                self.send_json(201, result); return
            if len(tail) == 4 and tail[1] == "sessions":
                action = tail[3]
                if action == "signal":
                    with signal_db() as con:
                        result = peer_signaling.send_frame(con, tail[2], "controller", body.get("frame"),
                                                           now(), token)
                elif action == "ack":
                    with signal_db() as con:
                        result = peer_signaling.ack(con, tail[2], "controller", body.get("seq"), now(), token)
                elif action == "close":
                    with signal_db() as con: result = peer_signaling.close_session(con, tail[2], now(), token)
                else:
                    raise peer_signaling.SignalingRejected("not_found", 404)
                self.send_json(201 if action == "signal" else 200, result); return
            raise peer_signaling.SignalingRejected("not_found", 404)
        except peer_signaling.SignalingRejected as error:
            audit("peer-signaling.controller", tail[1] if len(tail) > 1 else "", "denied", self.ip)
            self.send_json(error.status, {"error": error.code})

    def do_OPTIONS(self) -> None:
        self.send_response(204); self.security_headers(); self.end_headers()

    def do_GET(self) -> None:
        path,p,q=self.route()
        if not self.preflight("GET", path): return
        if path=="/api/v1/branding":
            # Public display-only data; no deployment secrets or authentication state.
            self.send_json(200,{"channel":RELEASE_CHANNEL},{"Cache-Control":"no-store"}); return
        if path=="/healthz":
            self.send_json(200,{"ok":True,"version":APP_VERSION,"channel":RELEASE_CHANNEL,"time":now()}); return
        if path=="/readyz":
            try:
                with open_db() as con:
                    version=con.execute("PRAGMA user_version").fetchone()[0]
                    con.execute("SELECT 1").fetchone()
                if version<14:
                    self.send_error_json(503,"schema_not_ready","Database schema is not current"); return
                self.send_json(200,{"ok":True,"version":APP_VERSION,"channel":RELEASE_CHANNEL,"schemaVersion":version,"time":now()}); return
            except Exception:
                self.send_error_json(503,"database_not_ready","Database is not ready"); return
        if path=="/.well-known/assetlinks.json":
            if not ANDROID_CERT_SHA256:
                self.send_error_json(404,"assetlinks_not_configured",
                    "Android signing certificate fingerprint is not configured");return
            self.send_json(200,[{
                "relation":["delegate_permission/common.get_login_creds"],
                "target":{"namespace":"android_app",
                    "package_name":"com.blackkcold.simhub",
                    "sha256_cert_fingerprints":list(ANDROID_CERT_SHA256)}
            }]);return
        if path=="/api/v1/auth/check":
            # Passive browser session probes are not password guesses. Never
            # increase the authentication-failure bucket for an absent or expired
            # cookie; retain the independent per-IP preflight budget.
            if not admin_auth(self.headers):
                if self.headers.get("Authorization"):
                    if not auth_rate_allowed(self.ip):
                        self.send_error_json(429,"rate_limited","Too many authentication failures"); return
                    auth_rate_fail(self.ip)
                self.send_error_json(401,"unauthorized","No active administrator session"); return
            with open_db() as con:
                num_keys=con.execute("SELECT COUNT(*) FROM admin_passkeys").fetchone()[0]
            self.send_json(200,{"ok":True,"username":ADMIN_USERNAME,"passkeyCount":num_keys,"totpRequired":bool(TOTP_SECRET),"sessionTtlSeconds":SESSION_TTL,"sessionIdleTtlSeconds":SESSION_IDLE_TTL,"csrfToken":csrf_for_session(_cookie_session(self.headers)) if session_valid(self.headers) else None,
                "passwordConfigured":bool(admin_password_hash())}); return
        if path=="/api/v1/vault":
            if not self.require_admin():return
            with open_db() as con: result=global_vault.get(con)
            self.send_json(200,result);return
        if path=="/api/v1/vault/status":
            if not self.require_admin():return
            with open_db() as con: result=global_vault.status(con)
            self.send_json(200,result);return
        if path=="/api/v1/vault/settings":
            if not self.require_admin():return
            try:
                with open_db() as con: result=vault_settings.get(con)
                self.send_json(200,result)
            except vault_settings.SettingsConflict as error:
                self.send_error_json(409,"settings_conflict",str(error))
            return
        if path=="/api/v1/controllers/pending":
            if not self.require_admin():return
            with open_db() as con: result=controller_auth.pending(con,now())
            self.send_json(200,{"pending":result});return
        if path=="/api/v1/controllers":
            if not self.require_admin():return
            with open_db() as con: result=controller_auth.list_controllers(con)
            self.send_json(200,{"controllers":result});return
        if len(p)==5 and p[:3]==["api","v1","controllers"] and p[3]=="pair":
            try:
                with open_db() as con:
                    result=controller_auth.poll(con,p[4],self.ip,now(),self.headers.get("X-SimHub-Pair-Token",""))
                self.send_json(200,result)
            except ValueError as exc:self.send_error_json(404,"pairing_unavailable",str(exc))
            return
        if path=="/api/v1/auth/passkeys":
            if not self.require_admin(): return
            with open_db() as con:
                keys=passkeys.list_keys(con)
            self.send_json(200,{"username":ADMIN_USERNAME,"passkeys":keys}); return
        if path=="/api/v1/version":
            if not self.require_admin(): return
            self.send_json(200,{"version":APP_VERSION,"channel":RELEASE_CHANNEL,"startedAt":SERVER_STARTED_AT,"deployedAt":DEPLOYED_AT or None,"nodeBaseUrl":PUBLIC_BASE_URL or (MANAGEMENT_ORIGIN if not SEPARATE_SURFACES else None),"separateSurfaces":bool(SEPARATE_SURFACES)}); return
        if path=="/api/v1/notifications/outbox":
            if not self.require_admin(): return
            with open_db() as con:
                result=notification_outbox.summary(con)
            # Aggregate provider acceptance only: no SMS content, event IDs,
            # endpoints, secrets or per-device identifiers are exposed.
            self.send_json(200,{"providers":"webhook,bark,ntfy","counts":result});return
        if path=="/api/v1/update":
            if not self.require_admin(): return
            # Explicit administrator checks bypass the normal background cache.
            # Only known refresh flags are accepted; never take a user URL.
            refresh=q.get("refresh", ["0"])[0]=="1"
            result={"installed": APP_VERSION, "channel":RELEASE_CHANNEL, "ignored":update_bridge.ignored(),
                    "agent":False, "available":False, "canInstall":False}
            try:
                status=update_bridge.host("status")
                if status.get("ok") is True and status.get("mode")=="rootless-verified":
                    result.update({k:v for k,v in status.items() if k!="installed"})
                    result["updaterInstalled"]=status.get("installed")
                    result["agent"]=True
                else:
                    result["agentError"]=str(status.get("error") or
                                             "Verified rootless updater is not ready")[:180]
            except (OSError,ValueError) as err:
                result["agentError"]=str(err)[:180]
            try:
                remote=update_bridge.release(force=refresh)
                result["latest"]=remote["version"]
                result["latestPublishedAt"]=remote["publishedAt"]
                result["latestCheckedAt"]=remote["checkedAt"]
                result["latestFromCache"]=remote["fromCache"]
                result["cacheAgeSeconds"]=remote["cacheAgeSeconds"]
                result["available"]=(update_bridge.version_tuple(remote["version"])>
                                     update_bridge.version_tuple(APP_VERSION))
                result["ignoredLatest"]=result["ignored"]==remote["version"]
                result["canInstall"]=bool(result["agent"] and result["available"]
                                          and not result["ignoredLatest"])
            except (OSError,ValueError,KeyError,TypeError) as err:
                result["releaseError"]=str(err)[:180]
            self.send_json(200,result);return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="lifecycle":
            self.get_device_lifecycle(p[3]); return
        if path=="/api/v1/pairings/lookup":
            if not self.require_admin(): return
            self.lookup_pairing(q); return
        if len(p)==5 and p[:3]==["api","v1","pairings"] and p[4]=="status":
            self.pairing_status(p[3]); return
        if path=="/api/v1/pool":
            if not self.require_admin():return
            with open_db() as con: result=shared_pool.admin_status(con)
            self.send_json(200,result);return
        if len(p) in (5,6) and p[:3]==["api","v1","devices"] and p[4]=="pool":
            if not self.require_device(p[3]):return
            with open_db() as con:
                try:
                    result=shared_pool.node_status(con,p[3]) if len(p)==5 else shared_pool.get_messages(con,p[3],q)
                except (ValueError,PermissionError) as err:
                    self.send_error_json(403 if isinstance(err,PermissionError) else 400,"pool_access",str(err));return
            self.send_json(200,result);return
        if path=="/api/v1/devices":
            if not self.require_admin(): return
            self.get_devices(); return
        if path=="/api/v1/events":
            if not self.require_admin(): return
            self.get_events(q); return
        if path=="/api/v1/audit":
            if not self.require_admin(): return
            self.get_audit(q); return
        if path=="/api/v1/operations":
            if not self.require_admin(): return
            self.get_operations(q); return
        if len(p)==4 and p[:3]==["api","v1","operations"]:
            if not self.require_admin(): return
            self.get_operation(p[3]); return
        if len(p)==7 and p[:3]==["api","v1","devices"] and p[4]=="commands" and p[6]=="peer-response":
            if not self.require_admin():return
            with open_db() as con:frame=peer_relay.response(con,p[3],p[5],now())
            if frame is None:self.send_error_json(404,"peer_response_pending","P2P response unavailable");return
            self.send_json(200,{"frame":frame});return
        if path=="/api/v1/commands/recent":
            if not self.require_admin(): return
            self.get_recent_commands(q); return
        if path=="/api/v1/metrics":
            if not self.require_admin(): return
            self.get_metrics(); return
        if path=="/api/v1/stream":
            if not self.require_admin(): return
            self.stream_events(); return
        if len(p)>=5 and p[:3]==["api","v1","controllers"] and p[3]=="peer-signaling":
            self.peer_signaling_controller(p,q); return
        if path=="/api/v1/ota":
            if self.headers.get("Authorization","").startswith("Device "):
                device_id=self.headers.get("X-SimHub-Device-Id","")
                if not device_id or not self.require_device(device_id): return
                self.get_ota(); return
            if not self.require_admin(): return
            self.get_ota(); return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="location":
            if not self.require_admin():return
            self.get_latest_location(p[3]);return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="state":
            if not self.require_admin(): return
            self.get_device_state(p[3]); return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["commands","pending"]:
            if not self.require_device(p[3]): return
            self.get_pending_commands(p[3],q); return
        if len(p)>=6 and p[:3]==["api","v1","devices"] and p[4]=="peer-signaling":
            self.peer_signaling_device(p[3],p,q); return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4]=="commands":
            if not self.require_admin(): return
            self.get_command_status(p[3],p[5]); return
        if path.startswith("/api/"):
            self.send_error_json(404,"not_found","API endpoint not found"); return
        self.serve_static(path)

    def do_POST(self) -> None:
        path,p,q=self.route()
        if not self.preflight("POST", path): return
        if path=="/api/v1/vault/settings":
            if not self.require_admin():return
            body=self.read_json()
            if body is None:return
            try:
                with open_db() as con:
                    con.execute("BEGIN IMMEDIATE")
                    result=vault_settings.put(con,body)
                audit("vault.settings.update",result["vaultId"],"ok",self.ip)
                self.send_json(200,result)
            except vault_settings.SettingsConflict as error:
                self.send_error_json(409,"settings_conflict",str(error))
            except ValueError as error:
                self.send_error_json(400,"invalid_settings",str(error))
            return
        if path in {"/api/v1/vault/initialize","/api/v1/vault/rewrap"}:
            if not self.require_stepup():return
            body=self.read_json()
            if body is None:return
            try:
                with open_db() as con:
                    result=(global_vault.initialize(con,body) if path.endswith("/initialize")
                            else global_vault.rewrap(con,body))
                audit("vault."+path.rsplit("/",1)[-1],result["vaultId"],"ok",self.ip)
                self.send_json(201 if path.endswith("/initialize") else 200,result)
            except ValueError as err:
                self.send_error_json(409 if ("already" in str(err) or "concurrent" in str(err) or "changed" in str(err)) else 400,
                                     "vault_rejected",str(err))
            return
        if path in {"/api/v1/controllers/pair","/api/v1/controllers/approve",
                    "/api/v1/controllers/revoke","/api/v1/controllers/login/challenge",
                    "/api/v1/controllers/login/verify"}:
            privileged=path in {"/api/v1/controllers/approve","/api/v1/controllers/revoke"}
            if privileged and not self.require_stepup():return
            if not privileged and not auth_rate_allowed(self.ip):
                self.send_error_json(429,"rate_limited","Too many controller authentication requests");return
            body=self.read_json()
            if body is None:return
            try:
                session = exp = None
                with open_db() as con:
                    if path.endswith("/pair"):
                        result=controller_auth.start(con,body,self.ip,now())
                    elif path.endswith("/approve"):
                        result=controller_auth.approve(con,body,now(),session_fingerprint())
                    elif path.endswith("/revoke"):
                        result={"ok":controller_auth.revoke(con,str(body.get("controllerId","")),now())}
                    elif path.endswith("/challenge"):
                        result=controller_auth.challenge(con,str(body.get("controllerId","")),now(),session_fingerprint())
                    else:
                        # Serialize challenge consumption AND session issuance with
                        # revoke. A rejected signature also consumes its nonce.
                        con.execute("BEGIN IMMEDIATE")
                        try:
                            controller_id=controller_auth.verify_login(con,body,now(),session_fingerprint())
                        except (ValueError,TypeError):
                            con.commit()  # persist the one-use nonce deletion
                            raise
                        session,exp=create_session(self.ip,controller_id,con=con)
                        result={"_controller_id":controller_id}
                if "_controller_id" in result:
                    auth_rate_success(self.ip)
                    audit("auth.controller.login",result["_controller_id"],"ok",self.ip)
                    cookie=f"{SESSION_COOKIE}={session}; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age={SESSION_TTL}"
                    self.send_json(201,{"ok":True,"expiresAt":exp,"csrfToken":csrf_for_session(session)},
                                   {"Set-Cookie":cookie})
                else:
                    audit("auth.controller."+path.rsplit("/",1)[-1],
                          str(result.get("controllerId",""))[:40],"ok",self.ip)
                    self.send_json(201 if path.endswith("/pair") else 200,result)
            except (ValueError,TypeError) as exc:
                if not privileged:auth_rate_fail(self.ip)
                audit("auth.controller",path.rsplit("/",1)[-1],"denied",self.ip)
                self.send_error_json(400 if privileged else 401,"controller_rejected",str(exc))
            return
        if len(p)>=5 and p[:3]==["api","v1","controllers"] and p[3]=="peer-signaling":
            self.peer_signaling_controller(p,q); return
        if path.startswith("/api/v1/auth/passkeys/"):
            body=self.read_json()
            if body is None: return
            self.passkey_action(path,body); return
        if path=="/api/v1/auth/start":
            body=self.read_json()
            if body is None:return
            self.start_admin_login(body);return
        if path=="/api/v1/auth/session":
            body=self.read_json()
            if body is None:return
            self.create_admin_session(body); return
        if path=="/api/v1/auth/password":
            if not self.require_stepup(): return
            body=self.read_json()
            if body is None:return
            value=str(body.get("newPassword",""))
            if len(value)<12 or len(value)>1024:
                self.send_error_json(400,"weak_password","Administrator password must be 12-1024 characters");return
            try:
                with password_work():
                    phc=_password_hasher.hash(value)
            except AuthenticationBusy:
                self.send_error_json(429,"authentication_busy","Password verification capacity is busy; retry later");return
            with open_db() as con:
                con.execute("INSERT INTO admin_credentials(username,password_hash,changed_at) VALUES(?,?,?) "
                    "ON CONFLICT(username) DO UPDATE SET password_hash=excluded.password_hash,changed_at=excluded.changed_at",
                    (ADMIN_USERNAME,phc,now()))
                con.execute("DELETE FROM admin_sessions")
                con.execute("DELETE FROM admin_login_challenges")
            audit("auth.password.rotate","","ok",self.ip)
            self.send_json(200,{"ok":True,"sessionsRevoked":True},
                {"Set-Cookie":f"{SESSION_COOKIE}=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0"});return
        if path=="/api/v1/auth/logout":
            if not self.require_admin(): return
            delete_session(self.headers)
            self.send_json(200,{"ok":True},{"Set-Cookie":f"{SESSION_COOKIE}=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0"}); return
        if path=="/api/v1/auth/elevate":
            if not self.require_admin(): return
            body=self.read_json()
            if body is None: return
            session = _cookie_session(self.headers)
            if not session or not session_valid(self.headers):
                self.send_error_json(401,"unauthorized","Session required for step-up"); return
            if not verification_allowed("stepup", self.ip, session):
                self.send_error_json(429,"rate_limited","Too many authentication attempts"); return
            try:
                correct = totp_valid(str(body.get("totp",""))) if TOTP_SECRET else verify_first_factor(ADMIN_USERNAME,str(body.get("adminToken","")))
            except AuthenticationBusy:
                self.send_error_json(429,"authentication_busy","Password verification capacity is busy; retry later");return
            if not correct:
                audit("auth.stepup","","denied",self.ip)
                self.send_error_json(401,"invalid_second_factor","Invalid second factor"); return
            expiry = now()+STEPUP_TTL
            with open_db() as con:
                con.execute("UPDATE admin_sessions SET elevated_until=? WHERE token_hash=?", (expiry,sha256_text(session)))
            verification_success("stepup", self.ip, session)
            audit("auth.stepup","","ok",self.ip)
            self.send_json(200,{"ok":True,"elevatedUntil":expiry}); return
        if path in {"/api/v1/update/apply","/api/v1/update/ignore"}:
            if not self.require_stepup(): return
            body=self.read_json()
            if body is None:return
            version=body.get("version")
            if not isinstance(version,str) and version is not None:
                self.send_error_json(400,"invalid_version","Version must be a string");return
            op_ok,op_id=operation_id_from_request(self,body)
            if not op_ok:return
            actor_kind,actor_id_safe=operation_actor(self)
            ts=now();action="apply" if path.endswith("/apply") else "ignore"
            op_type="server.update."+action
            request_digest=operations.request_hash({"action":"update."+action,"body":body})
            duplicate_op=None; created_op=None; op_record_id=op_id or operations.new_operation_id()
            try:
                with open_db() as con:
                    con.execute("BEGIN IMMEDIATE")
                    duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                        operation_type=op_type,subject_kind="server",subject_id="update",
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                    if duplicate_op is None:
                        if action=="apply" and (not version or not update_bridge.CHANNEL_VERSION.fullmatch(version)):
                            self.send_error_json(400,"invalid_version","Specify a valid version");return
                        created_op=operations.create_operation(con,operation_id=op_record_id,
                            operation_type=op_type,subject_kind="server",subject_id="update",
                            actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                            state="dispatched",evidence={"requestedVersion":str(version or "")[:64]},now_ts=ts,
                            retain_until=ts+OPERATION_RETENTION_DAYS*86400)
            except operations.OperationConflict:
                self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
            if duplicate_op is not None:
                ev=duplicate_op["evidence"]
                if duplicate_op["state"] in {"failed","rejected","expired"}:
                    self.send_json(503,operation_replay_response(duplicate_op,
                        {"error":"update_failed","message":ev.get("error") or "Update failed"}));return
                if duplicate_op["state"] not in {"succeeded"}:
                    self.send_json(409,operation_replay_response(duplicate_op,
                        {"error":"update_in_progress","message":"Update operation is still in progress"}));return
                self.send_json(200,operation_replay_response(duplicate_op,
                    {"ok":True,"version":ev.get("requestedVersion"),"ignored":ev.get("requestedVersion") if action=="ignore" else None}));return
            try:
                if action=="apply":
                    result=update_bridge.host("apply",version)
                    if not result.get("ok"):
                        raise RuntimeError(result.get("error","Update agent refused the request"))
                    evidence={"requestedVersion":version,"updaterPhase":str(result.get("phase") or result.get("status") or "accepted")[:120],"appliedVersion":version}
                else:
                    update_bridge.set_ignored(version)
                    result={"ok":True,"ignored":version}
                    evidence={"requestedVersion":version or "","stage":"ignored"}
                with open_db() as con:
                    con.execute("BEGIN IMMEDIATE")
                    operations.transition_operation(con,op_record_id,state="succeeded",evidence=evidence,
                        now_ts=now(),retain_until=now()+OPERATION_RETENTION_DAYS*86400)
                audit("system.update."+action,str(version or ""),"ok",self.ip)
                self.send_json(200,{"operationId":op_record_id,**result})
            except (ValueError,OSError,RuntimeError) as err:
                try:
                    with open_db() as con:
                        con.execute("BEGIN IMMEDIATE")
                        operations.transition_operation(con,op_record_id,state="failed",
                            evidence={"requestedVersion":str(version or "")[:64],"error":str(err)[:200]},
                            now_ts=now(),retain_until=now()+OPERATION_RETENTION_DAYS*86400)
                except Exception:
                    pass
                audit("system.update."+action,str(version or ""),"failed",self.ip)
                self.send_error_json(503,"update_failed",str(err)[:250])
            return
        if path=="/api/v1/auth/revoke-all":
            if not self.require_stepup(): return
            with open_db() as con:
                con.execute("DELETE FROM admin_sessions")
            audit("auth.revoke_all","","ok",self.ip)
            self.send_json(200,{"ok":True},{"Set-Cookie":f"{SESSION_COOKIE}=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0"}); return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="reset-request":
            if not self.require_stepup(): return
            self.admin_request_reset(p[3]); return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="node-key-rotation":
            if not self.require_stepup(): return
            body=self.read_json()
            if body is None:return
            self.begin_node_key_rotation(p[3],body); return
        if len(p)==7 and p[:3]==["api","v1","devices"] and p[4]=="node-key-rotation" and p[6]=="cancel":
            if not self.require_stepup(): return
            self.cancel_node_key_rotation(p[3],p[5]); return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="reset":
            # Cleanup has its own credential/lifecycle gate inside the write
            # transaction. Revocation must not restore ordinary device rights.
            self.complete_device_reset(p[3]); return
        if path in {"/api/v1/pool/authorize","/api/v1/pool/revoke","/api/v1/pool/rotate"}:
            if not self.require_stepup():return
            body=self.read_json()
            if body is None:return
            op_ok,op_id=operation_id_from_request(self,body)
            if not op_ok:return
            actor_kind,actor_id_safe=operation_actor(self)
            ts=now()
            action=path.rsplit("/",1)[-1]
            op_type={"authorize":"pool.authorize","revoke":"pool.revoke","rotate":"pool.rotate"}[action]
            subject_kind="pool" if action=="rotate" else "device"
            subject_id="default" if action=="rotate" else str(body.get("deviceId",""))[:120]
            request_digest=operations.request_hash({"action":"pool."+action,"body":body})
            duplicate_op=None; created_op=None; result=None
            try:
                with open_db() as con:
                    con.execute("BEGIN IMMEDIATE")  # serialize membership and key epoch
                    duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                        operation_type=op_type,subject_kind=subject_kind,subject_id=subject_id,
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                    if duplicate_op is None:
                        if action=="rotate" and op_id and "expectedEpoch" not in body:
                            self.send_error_json(400,"invalid_pool_operation","expectedEpoch is required for idempotent rotation");return
                        if action=="authorize": result=shared_pool.provision(con,body)
                        elif action=="revoke": result=shared_pool.revoke(con,str(body.get("deviceId","")))
                        else: result=shared_pool.rotate(con,body)
                        evidence={}
                        for key in ("epoch","epochBefore","epochAfter","rotationRequired","deletedCount","approved"):
                            if key in result: evidence[key]=result[key]
                        if action=="rotate": evidence["epochAfter"]=result.get("epoch")
                        new_op_id=op_id or operations.new_operation_id()
                        created_op=operations.create_operation(con,operation_id=new_op_id,
                            operation_type=op_type,subject_kind=subject_kind,subject_id=subject_id,
                            actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                            state="succeeded",evidence=evidence,now_ts=ts,
                            retain_until=ts+OPERATION_RETENTION_DAYS*86400)
            except operations.OperationConflict:
                self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
            except (ValueError,sqlite3.IntegrityError) as err:self.send_error_json(400,"invalid_pool_operation",str(err));return
            if duplicate_op is not None:
                ev=duplicate_op["evidence"]
                base={"ok":True,"deviceId":subject_id,"epoch":ev.get("epochAfter",ev.get("epoch",0))}
                if "rotationRequired" in ev:base["rotationRequired"]=ev["rotationRequired"]
                self.send_json(200,operation_replay_response(duplicate_op,base));return
            audit("pool."+action,str(body.get("deviceId","")), "ok",self.ip)
            signal_stream();result={"operationId":created_op["operationId"],**result};self.send_json(200,result)
            return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["pool","request"]:
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            if type(body.get("enabled")) is not bool:
                self.send_error_json(400,"invalid_request","enabled must be boolean");return
            op_ok,op_id=operation_id_from_request(self,body)
            if not op_ok:return
            actor_kind,actor_id_safe=operation_actor(self)
            ts=now();request_digest=operations.request_hash({"action":"pool.request","deviceId":p[3],"body":body})
            duplicate_op=None; created_op=None; result=None
            try:
                with open_db() as con:
                    con.execute("BEGIN IMMEDIATE")
                    duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                        operation_type="pool.request",subject_kind="device",subject_id=p[3],
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                    if duplicate_op is None:
                        result=shared_pool.request(con,p[3],body["enabled"])
                        evidence={"rotationRequired":shared_pool.rotation_required(con),
                                  "requested":bool(body["enabled"]), "approved":bool(result.get("approved",False)),
                                  "reason":"pool_opt_in" if body["enabled"] else "pool_opt_out"}
                        new_op_id=op_id or operations.new_operation_id()
                        created_op=operations.create_operation(con,operation_id=new_op_id,
                            operation_type="pool.request",subject_kind="device",subject_id=p[3],
                            actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                            state="succeeded",evidence=evidence,now_ts=ts,
                            retain_until=ts+OPERATION_RETENTION_DAYS*86400)
            except operations.OperationConflict:
                self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
            if duplicate_op is not None:
                ev=duplicate_op["evidence"]
                self.send_json(200,operation_replay_response(duplicate_op,{"ok":True,
                    "requested":bool(ev.get("requested",body["enabled"])),
                    "approved":bool(ev.get("approved",False)),
                    "rotationRequired":bool(ev.get("rotationRequired",False))}));return
            signal_stream();self.send_json(200,{"operationId":created_op["operationId"],**result});return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["pool","messages"]:
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            try:
                with open_db() as con:
                    # Purge and upload must share one write reservation before inspection.
                    con.execute("BEGIN IMMEDIATE")
                    result=shared_pool.put_messages(con,p[3],body)
                if result["inserted"]:signal_stream()
                self.send_json(200,result)
            except (ValueError,PermissionError) as err:
                self.send_error_json(403 if isinstance(err,PermissionError) else 400,"pool_upload_failed",str(err))
            return
        if path=="/api/v1/enrollments":
            if not self.require_stepup():return
            body=self.read_json()
            if body is None:return
            self.create_enrollment(body); return
        if path=="/api/v1/enroll":
            body=self.read_json()
            if body is None:return
            self.enroll_device(body); return
        if path=="/api/v1/pairings/start":
            body=self.read_json()
            if body is None:return
            self.start_pairing(body); return
        if len(p)==5 and p[:3]==["api","v1","pairings"] and p[4]=="approve":
            if not self.require_stepup():return
            body=self.read_json()
            if body is None:return
            self.approve_pairing(p[3],body); return
        if len(p)==5 and p[:3]==["api","v1","pairings"] and p[4]=="complete":
            body=self.read_json()
            if body is None:return
            self.complete_pairing(p[3],body); return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["events","batch"]:
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            self.ingest_events_batch(p[3],body); return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="events":
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            self.ingest_event(p[3],body); return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="state":
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            self.put_device_state(p[3],body); return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="heartbeat":
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            self.heartbeat(p[3],body); return
        if len(p)>=6 and p[:3]==["api","v1","devices"] and p[4]=="peer-signaling":
            self.peer_signaling_device(p[3],p,q); return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["token","prepare"]:
            if not self.require_device(p[3]):return
            self.prepare_device_token(p[3]); return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["token","commit"]:
            auth=self.headers.get("Authorization","")
            if not rate_allowed("device", p[3]+":"+self.ip, 180):
                self.send_error_json(429,"rate_limited","Device request rate exceeded");return
            if not auth.startswith("Device ") or not TOKEN_RE.fullmatch(auth[7:]):
                self.send_error_json(401,"unauthorized","Current or pending device token required"); return
            self.commit_device_token(p[3],auth[7:]); return
        # HttpURLConnection does not support PATCH. Restrict this Android POST
        # bridge to the existing authenticated device mutations.
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="manage":
            if not self.require_admin():return
            body=self.read_json()
            if body is None:return
            operation=body.get("action")
            if operation=="rename":
                name=body.get("name")
                if not isinstance(name,str) or not name.strip() or len(name)>80:
                    self.send_error_json(400,"invalid_name","Device name must contain 1-80 characters");return
                payload={"name":name.strip()}
                if isinstance(body.get("operationId"),str) and body["operationId"].strip():
                    payload["operationId"]=body["operationId"].strip()
                self.patch_device(p[3],payload);return
            if operation=="revoke":
                if not self.require_stepup():return
                payload={"revoke":True}
                if isinstance(body.get("operationId"),str) and body["operationId"].strip():
                    payload["operationId"]=body["operationId"].strip()
                self.patch_device(p[3],payload);return
            self.send_error_json(400,"unsupported_action","Unsupported native management action");return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="commands":
            if not self.require_admin():return
            body=self.read_json()
            if body is None:return
            if str(body.get("type","")) in {"sms.send","sms.restore_history","node.rotate_key","device.network_policy","ota.install","ota.cancel"} and not self.require_stepup():return
            self.create_command(p[3],body); return
        if len(p)==7 and p[:3]==["api","v1","devices"] and p[4]=="commands" and p[6]=="peer-response":
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            try:
                with open_db() as con:peer_relay.store_response(con,p[3],p[5],body.get("frame"),now())
            except (ValueError,TypeError,KeyError) as error:
                self.send_error_json(400,"invalid_peer_response",str(error));return
            signal_stream();self.send_json(200,{"ok":True});return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["location","activate"]:
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            self.activate_location(p[3],body);return
        if len(p)==6 and p[:3]==["api","v1","devices"] and p[4:6]==["location","purge"]:
            if not self.require_device(p[3]):return
            self.purge_latest_location(p[3]);return
        if len(p)==7 and p[:3]==["api","v1","devices"] and p[4]=="commands" and p[6]=="ack":
            if not self.require_device(p[3]):return
            body=self.read_json()
            if body is None:return
            self.ack_command(p[3],p[5],body); return
        self.send_error_json(404,"not_found","API endpoint not found")

    def do_DELETE(self) -> None:
        path,p,q=self.route()
        if not self.preflight("DELETE", path): return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="location":
            if not self.require_stepup():return
            self.purge_latest_location(p[3]);return
        if len(p)==5 and p[:3]==["api","v1","devices"] and p[4]=="sms":
            if not self.require_stepup():return
            self.purge_device_sms(p[3]); return
        if len(p)==4 and p[:3]==["api","v1","devices"]:
            if not self.require_stepup():return
            self.force_delete_device(p[3]); return
        if path=="/api/v1/events":
            if not self.require_stepup():return
            try: before=int(q.get("before",["0"])[0])
            except ValueError:
                self.send_error_json(400,"invalid_query","before must be a Unix timestamp");return
            if before<=0 or before>now():
                self.send_error_json(400,"invalid_query","before must be a valid past Unix timestamp");return
            op_ok,op_id=operation_id_from_request(self)
            if not op_ok:return
            actor_kind,actor_id_safe=operation_actor(self)
            ts=now(); request_digest=operations.request_hash({"action":"events.purge","before":before})
            duplicate_op=None; created_op=None; deleted=0
            try:
                with open_db() as con:
                    con.execute("BEGIN IMMEDIATE")
                    duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                        operation_type="privacy.events_purge",subject_kind="server",subject_id="events",
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                    if duplicate_op is None:
                        cur=con.execute("DELETE FROM events WHERE occurred_at<=?",(before,))
                        deleted=cur.rowcount
                        con.execute("INSERT INTO event_purge_fence(id,purged_before,updated_at) VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET purged_before=MAX(purged_before,excluded.purged_before),updated_at=excluded.updated_at",(before,ts))
                        new_op_id=op_id or operations.new_operation_id()
                        created_op=operations.create_operation(con,operation_id=new_op_id,
                            operation_type="privacy.events_purge",subject_kind="server",subject_id="events",
                            actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                            state="succeeded",evidence={"eventCutoff":before,"deletedCount":deleted},
                            now_ts=ts,retain_until=ts+OPERATION_RETENTION_DAYS*86400)
            except operations.OperationConflict:
                self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
            if duplicate_op is not None:
                ev=duplicate_op["evidence"]
                self.send_json(200,operation_replay_response(duplicate_op,
                    {"ok":True,"deleted":ev.get("deletedCount",0),"before":ev.get("eventCutoff",before)}));return
            audit("events.purge",str(before),"ok",self.ip);signal_stream()
            self.send_json(200,{"ok":True,"deleted":deleted,"before":before,"operationId":created_op["operationId"]});return
        self.send_error_json(404,"not_found","API endpoint not found")

    def do_PATCH(self) -> None:
        path,p,q=self.route()
        if not self.preflight("PATCH", path): return
        if len(p)==4 and p[:3]==["api","v1","devices"]:
            if not self.require_admin():return
            body=self.read_json()
            if body is None:return
            if (body.get("revoke") is True or "pendingKeyId" in body or "pendingWrappedKey" in body) and not self.require_stepup():return
            self.patch_device(p[3],body); return
        self.send_error_json(404,"not_found","API endpoint not found")

    def start_admin_login(self, body:dict[str,Any]) -> None:
        """Verify the first factor without creating an authenticated session."""
        if not auth_rate_allowed(self.ip) or not verification_allowed("login", self.ip):
            self.send_error_json(429,"rate_limited","Too many authentication failures"); return
        username=str(body.get("username",""))
        password=str(body.get("password",""))
        try:
            valid=verify_first_factor(username,password)
        except AuthenticationBusy:
            self.send_error_json(429,"authentication_busy","Password verification capacity is busy; retry later");return
        if not valid:
            auth_rate_fail(self.ip);audit("auth.first_factor","","denied",self.ip)
            self.send_error_json(401,"unauthorized","Invalid administrator credentials");return
        if not TOTP_SECRET:
            auth_rate_success(self.ip)
            verification_success("login", self.ip)
            session,exp=create_session(self.ip)
            cookie=f"{SESSION_COOKIE}={session}; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age={SESSION_TTL}"
            self.send_json(201,{"ok":True,"username":ADMIN_USERNAME,"expiresAt":exp,"totpRequired":False,
                "sessionIdleTtlSeconds":SESSION_IDLE_TTL,"csrfToken":csrf_for_session(session)},{"Set-Cookie":cookie})
            return
        challenge=secrets.token_urlsafe(32)
        ts=now()
        with open_db() as con:
            con.execute("DELETE FROM admin_login_challenges WHERE expires_at<=?",(ts,))
            con.execute("INSERT INTO admin_login_challenges(token_hash,ip,created_at,expires_at,auth_fingerprint) VALUES(?,?,?,?,?)",
                (sha256_text(challenge),self.ip,ts,ts+120,session_fingerprint()))
        self.send_json(202,{"ok":True,"requiresTotp":True,"challengeId":challenge,"expiresIn":120})

    def create_admin_session(self,body:dict[str,Any]) -> None:
        if not auth_rate_allowed(self.ip) or not verification_allowed("login", self.ip):
            self.send_error_json(429,"rate_limited","Too many authentication failures"); return
        token=str(body.get("adminToken",""))
        challenge=str(body.get("challengeId",""))
        username=str(body.get("username",ADMIN_USERNAME))
        totp=str(body.get("totp",""))
        if challenge:
            if len(challenge)>128 or not totp_valid(totp):
                auth_rate_fail(self.ip);audit("auth.session","","denied",self.ip)
                self.send_error_json(401,"unauthorized","Invalid or expired verification");return
            with open_db() as con:
                deleted=con.execute(
                    "DELETE FROM admin_login_challenges WHERE token_hash=? AND ip=? AND expires_at>? AND auth_fingerprint=?",
                    (sha256_text(challenge),self.ip,now(),session_fingerprint())).rowcount
            valid=deleted==1
        else:
            # Legacy token+OTP clients remain supported during the migration.
            try:
                valid=verify_first_factor(username,token) and totp_valid(totp)
            except AuthenticationBusy:
                self.send_error_json(429,"authentication_busy","Password verification capacity is busy; retry later");return
        if not valid:
            auth_rate_fail(self.ip);audit("auth.session","","denied",self.ip)
            self.send_error_json(401,"unauthorized","Invalid or expired verification");return
        auth_rate_success(self.ip)
        verification_success("login", self.ip)
        session,exp=create_session(self.ip)
        audit("auth.session","","ok",self.ip)
        cookie=f"{SESSION_COOKIE}={session}; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age={SESSION_TTL}"
        self.send_json(201,{"ok":True,"username":ADMIN_USERNAME,"expiresAt":exp,"totpRequired":bool(TOTP_SECRET),"sessionIdleTtlSeconds":SESSION_IDLE_TTL,"csrfToken":csrf_for_session(session)},{"Set-Cookie":cookie})

    def passkey_action(self,path:str,body:dict[str,Any]) -> None:
        """Keep registration and step-up session-bound; login never receives Vault keys."""
        username=str(body.get("username",ADMIN_USERNAME))[:80]
        login_path=path in {"/api/v1/auth/passkeys/login/options","/api/v1/auth/passkeys/login/verify"}
        if login_path:
            if not auth_rate_allowed(self.ip):
                self.send_error_json(429,"rate_limited","Too many authentication attempts");return
        else:
            if not self.require_admin():return
            if path.startswith("/api/v1/auth/passkeys/register/") or path=="/api/v1/auth/passkeys/remove":
                if not self.require_stepup():return
            username=ADMIN_USERNAME
        session=_cookie_session(self.headers) if not login_path else ""
        fingerprint=sha256_text(session) if session else ""
        verification_purpose = "login" if login_path else "stepup"
        verifying = path in {"/api/v1/auth/passkeys/login/verify", "/api/v1/auth/passkeys/elevate/verify"}
        if verifying and not verification_allowed(verification_purpose, self.ip, session):
            self.send_error_json(429,"rate_limited","Too many authentication attempts");return
        audit_action = ""
        audit_target = ""
        try:
            with open_db() as con:
                if path=="/api/v1/auth/passkeys/login/options":
                    data=passkeys.authentication_options(con,MANAGEMENT_ORIGIN,username,"","login")
                elif path=="/api/v1/auth/passkeys/login/verify":
                    if not hmac.compare_digest(username,ADMIN_USERNAME):
                        raise ValueError("Invalid administrator")
                    result=passkeys.authenticate(con,MANAGEMENT_ORIGIN,username,"","login",
                        str(body.get("challengeId","")),body.get("credential",{}))
                    data={"authenticated":True}
                elif path=="/api/v1/auth/passkeys/register/options":
                    if not fingerprint:raise ValueError("Browser session required")
                    data=passkeys.registration_options(con,MANAGEMENT_ORIGIN,username,fingerprint)
                elif path=="/api/v1/auth/passkeys/register/verify":
                    if not fingerprint:raise ValueError("Browser session required")
                    data=passkeys.register(con,MANAGEMENT_ORIGIN,username,fingerprint,
                        str(body.get("challengeId","")),body.get("credential",{}),
                        str(body.get("label","My passkey")).strip())
                    audit_action, audit_target = "auth.passkey.register", data["id"][:28]
                elif path=="/api/v1/auth/passkeys/elevate/options":
                    if not fingerprint:raise ValueError("Browser session required")
                    data=passkeys.authentication_options(con,MANAGEMENT_ORIGIN,username,fingerprint,"elevate")
                elif path=="/api/v1/auth/passkeys/elevate/verify":
                    if not fingerprint:raise ValueError("Browser session required")
                    data=passkeys.authenticate(con,MANAGEMENT_ORIGIN,username,fingerprint,"elevate",
                        str(body.get("challengeId","")),body.get("credential",{}))
                    expiry=now()+STEPUP_TTL
                    con.execute("UPDATE admin_sessions SET elevated_until=? WHERE token_hash=?",(expiry,fingerprint))
                    data={"ok":True,"elevatedUntil":expiry}
                    audit_action = "auth.passkey.elevate"
                elif path=="/api/v1/auth/passkeys/remove":
                    cid=str(body.get("id",""))
                    n=con.execute("DELETE FROM admin_passkeys WHERE credential_id=?",(cid,)).rowcount
                    if not n:raise ValueError("Passkey not found")
                    data={"ok":True}
                    audit_action, audit_target = "auth.passkey.remove", cid[:28]
                else:
                    self.send_error_json(404,"not_found","Passkey route not found");return
            if audit_action:
                audit(audit_action,audit_target,"ok",self.ip)
            if verifying:
                verification_success(verification_purpose, self.ip, session)
            if path=="/api/v1/auth/passkeys/login/verify":
                auth_rate_success(self.ip)
                session,exp=create_session(self.ip)
                cookie=f"{SESSION_COOKIE}={session}; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age={SESSION_TTL}"
                audit("auth.passkey.login","","ok",self.ip)
                self.send_json(201,{"ok":True,"username":ADMIN_USERNAME,"expiresAt":exp,
                    "totpRequired":bool(TOTP_SECRET),"sessionIdleTtlSeconds":SESSION_IDLE_TTL,"csrfToken":csrf_for_session(session)},{"Set-Cookie":cookie})
            else:
                self.send_json(200,data)
        except (ValueError,TypeError,KeyError) as exc:
            if login_path:
                auth_rate_fail(self.ip)
                audit("auth.passkey.login","","denied",self.ip)
            self.send_error_json(401 if login_path else 400,"invalid_passkey",str(exc)[:180])
        except Exception:
            if login_path:
                auth_rate_fail(self.ip)
                audit("auth.passkey.login","","denied",self.ip)
            log.exception("passkey_operation_failed")
            self.send_error_json(400,"invalid_passkey","WebAuthn verification failed")


    def pairing_authorized(self, pair_id:str) -> sqlite3.Row | None:
        if not rate_allowed("pair_poll",pair_id+":"+self.ip,120):
            self.send_error_json(429,"rate_limited","Pairing poll limit exceeded"); return None
        auth=self.headers.get("Authorization","")
        if not auth.startswith("Pair ") or len(auth)<32:
            self.send_error_json(401,"unauthorized","Pairing bearer required"); return None
        with open_db() as con:
            r=con.execute("SELECT * FROM pairing_requests WHERE id=?",(pair_id,)).fetchone()
        if not r or not hmac.compare_digest(r["poll_token_hash"],sha256_text(auth[5:])):
            self.send_error_json(401,"unauthorized","Pairing token invalid"); return None
        return r

    def start_pairing(self,body:dict[str,Any]) -> None:
        if not rate_allowed("pair_start",self.ip,10):
            self.send_error_json(429,"rate_limited","Pairing request limit exceeded");return
        pub=str(body.get("publicKey",""))
        if not re.fullmatch(r"[A-Za-z0-9_-]{90,240}",pub):
            self.send_error_json(400,"invalid_public_key","Valid P-256 SPKI public key required");return
        try:
            decoded=base64.urlsafe_b64decode(pub+"="*((4-len(pub)%4)%4))
            # ASN.1 SubjectPublicKeyInfo P-256 prefix; never accept arbitrary curves.
            if len(decoded)!=91 or not decoded.startswith(bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")):
                raise ValueError()
        except Exception:
            self.send_error_json(400,"invalid_public_key","Expected P-256 public key");return
        request_id=str(uuid.uuid4()); token=new_token(32); ts=now()
        name=str(body.get("name") or "Android SIM Node")[:80]
        model=str(body.get("model") or "Android")[:120]
        os_version=str(body.get("osVersion") or "")[:40]
        app_version=str(body.get("appVersion") or "")[:40]
        with open_db() as con:
            for _ in range(16):
                code=f"{secrets.randbelow(100000000):08d}"
                try:
                    con.execute(
                        """INSERT INTO pairing_requests(id,code_hash,poll_token_hash,name,model,os_version,app_version,device_public_key,created_at,expires_at,device_id)
                           VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                        (request_id,sha256_text(code),sha256_text(token),name,model,os_version,app_version,pub,ts,ts+300,str(uuid.uuid4())))
                    break
                except sqlite3.IntegrityError:
                    continue
            else:
                self.send_error_json(503,"pairing_unavailable","Unable to allocate pairing code");return
        self.send_json(201,{"requestId":request_id,"pollToken":token,"code":code,"expiresAt":ts+300})

    def lookup_pairing(self,q:dict[str,list[str]]) -> None:
        if not rate_allowed("pair_lookup",self.ip,12):
            self.send_error_json(429,"rate_limited","Pairing lookup limit exceeded");return
        code=str(q.get("code",[""])[0])
        if not re.fullmatch(r"\d{8}",code):
            self.send_error_json(400,"invalid_code","Eight digits required");return
        with open_db() as con:
            r=con.execute("SELECT id,name,model,device_public_key,expires_at,state FROM pairing_requests WHERE code_hash=?",(sha256_text(code),)).fetchone()
        if not r or r["expires_at"]<=now() or r["state"]!="pending":
            self.send_error_json(404,"pairing_not_found","Code invalid, expired or used");return
        self.send_json(200,{"requestId":r["id"],"name":r["name"],"model":r["model"],"publicKey":r["device_public_key"],"expiresAt":r["expires_at"]})

    def pairing_status(self,pair_id:str) -> None:
        r=self.pairing_authorized(pair_id)
        if r is None:return
        if r["expires_at"]<=now():
            self.send_error_json(410,"pairing_expired","Pairing request expired");return
        out={"status":r["state"]}
        if r["state"] in {"approved","completed"}:
            out.update({"deviceId":r["device_id"],"keyId":r["key_id"],"envelope":safe_json_loads(r["envelope_json"],{})})
        self.send_json(200,out)

    def approve_pairing(self,pair_id:str,body:dict[str,Any]) -> None:
        code=str(body.get("code",""))
        if not re.fullmatch(r"\d{8}",code):
            self.send_error_json(400,"invalid_code","Eight-digit code required");return
        try: key_id, wrapped=normalize_wrapped_key(body.get("keyId",""),body.get("wrappedKey",{}))
        except ValueError:
            self.send_error_json(400,"invalid_wrapped_key","Valid wrapped Node Key required");return
        envelope=body.get("envelope",{})
        public_key=str(envelope.get("publicKey","")) if isinstance(envelope,dict) else ""
        token_hash=str(body.get("deviceTokenHash",""))
        proof_hash=str(body.get("completeProofHash",""))
        if not key_id or not validate_cipher(envelope) or not re.fullmatch(r"[A-Za-z0-9_-]{90,240}",public_key) or not all(re.fullmatch(r"[0-9a-f]{64}",v) for v in (token_hash,proof_hash)):
            self.send_error_json(400,"invalid_pairing","Encrypted pairing or proof is invalid");return
        ts=now()
        with open_db() as con:
            con.execute("BEGIN IMMEDIATE")
            row=con.execute("SELECT * FROM pairing_requests WHERE id=?",(pair_id,)).fetchone()
            if not row or row["state"]!="pending" or row["expires_at"]<=ts or not hmac.compare_digest(row["code_hash"],sha256_text(code)):
                self.send_error_json(409,"pairing_unavailable","Pairing code invalid or already used");return
            con.execute("""UPDATE pairing_requests SET state='approved',key_id=?,wrapped_key_json=?,envelope_json=?,device_token_hash=?,complete_proof_hash=? WHERE id=? AND state='pending'""",
                        (key_id,json.dumps(wrapped,separators=(",",":")),json.dumps(envelope,separators=(",",":")),token_hash,proof_hash,pair_id))
        audit("pairing.approve",pair_id,"ok",self.ip)
        self.send_json(200,{"ok":True,"deviceId":row["device_id"]})

    def complete_pairing(self,pair_id:str,body:dict[str,Any]) -> None:
        row=self.pairing_authorized(pair_id)
        if row is None:return
        if row["expires_at"]<=now():
            self.send_error_json(410,"pairing_expired","Pairing request expired");return
        proof=str(body.get("proof",""))
        if not re.fullmatch(r"[0-9a-f]{64}",proof) or not hmac.compare_digest(row["complete_proof_hash"],proof):
            self.send_error_json(403,"invalid_proof","Pairing completion proof incorrect");return
        ts=now()
        with open_db() as con:
            con.execute("BEGIN IMMEDIATE")
            current=con.execute("SELECT * FROM pairing_requests WHERE id=?",(pair_id,)).fetchone()
            if not current or current["state"] not in {"approved","completed"} or current["expires_at"]<=ts:
                self.send_error_json(409,"pairing_unavailable","Pairing expired or not approved");return
            if current["state"]=="approved":
                con.execute("""INSERT INTO devices(id,token_hash,name,group_name,model,os_version,app_version,created_at,last_seen_at,node_type,capabilities_json,key_id,wrapped_key_json,token_issued_at)
                               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                            (current["device_id"],current["device_token_hash"],current["name"],"",current["model"],current["os_version"],current["app_version"],ts,ts,"android",
                             json.dumps(["sms.receive","sms.send","sms.history","signal.basic","dual-sim"]),current["key_id"],current["wrapped_key_json"],ts))
                con.execute("UPDATE pairing_requests SET state='completed' WHERE id=?",(pair_id,))
        audit("pairing.complete",pair_id,"ok",self.ip);signal_stream()
        self.send_json(200,{"ok":True,"deviceId":row["device_id"]})

    def create_enrollment(self,body:dict[str,Any]) -> None:
        eid=str(uuid.uuid4()); token=new_token(); ts=now()
        ttl=max(60,min(int(body.get("ttlSeconds",ENROLL_TTL)),3600))
        node_type=normalize_node_type(body.get("nodeType","android"))
        capabilities=normalize_capabilities(body.get("capabilities",[]))
        try:
            key_id,wrapped=normalize_wrapped_key(body.get("keyId",""),body.get("wrappedKey",{}))
        except ValueError as exc:
            self.send_error_json(400,"invalid_key",str(exc)); return
        bootstrap=body.get("bootstrapEnvelope",{})
        bootstrap_hash=str(body.get("bootstrapHash",""))
        if key_id and not validate_cipher(bootstrap):
            self.send_error_json(400,"invalid_bootstrap","A valid one-time bootstrap envelope is required for independent Node Key enrollment"); return
        if key_id and not BOOTSTRAP_PROOF_RE.fullmatch(bootstrap_hash):
            self.send_error_json(400,"invalid_bootstrap","A valid SHA-256 bootstrap proof is required"); return
        if not key_id:
            bootstrap={}; bootstrap_hash=""
        with open_db() as con:
            con.execute(
                "INSERT INTO enrollment_tokens(id,token_hash,created_at,expires_at,node_type,capabilities_json,key_id,wrapped_key_json,bootstrap_envelope_json,bootstrap_hash) VALUES(?,?,?,?,?,?,?,?,?,?)",
                (eid,sha256_text(token),ts,ts+ttl,node_type,json.dumps(capabilities,separators=(",",":")),key_id,json.dumps(wrapped,separators=(",",":")),json.dumps(bootstrap,separators=(",",":")),bootstrap_hash),
            )
        audit("enrollment.create",eid,"ok",self.ip)
        self.send_json(201,{"id":eid,"token":token,"expiresAt":ts+ttl,"server":PUBLIC_BASE_URL or None,"nodeType":node_type,"keyId":key_id or None})

    def enroll_device(self,body:dict[str,Any]) -> None:
        token=str(body.get("token",""))
        if not TOKEN_RE.match(token):
            self.send_error_json(400,"invalid_token","Enrollment token malformed"); return
        token_hash=sha256_text(token); ts=now()
        with open_db() as con:
            # Serialize enrollment claims at read time; avoids SQLite lock-upgrade
            # deadlocks between two concurrent consumers of the same token.
            con.execute("BEGIN IMMEDIATE")
            row=con.execute("SELECT * FROM enrollment_tokens WHERE token_hash=?",(token_hash,)).fetchone()
            if not row or row["used_at"] is not None or row["expires_at"]<ts:
                log.warning("Enrollment token rejected for %s",self.ip)
                self.send_error_json(401,"invalid_enrollment","Enrollment token invalid, expired, or already used"); return
            if row["key_id"]:
                proof=str(body.get("bootstrapProof",""))
                expected=str(row["bootstrap_hash"] or "")
                if not expected or not BOOTSTRAP_PROOF_RE.fullmatch(proof) or not hmac.compare_digest(expected,proof):
                    log.warning("Enrollment bootstrap proof rejected")
                    self.send_error_json(401,"invalid_bootstrap_proof","Bootstrap secret proof is invalid"); return
            # Atomic single-use claim: another request may have read the same row before us.
            # UPDATE obtains SQLite's writer lock; only one claimant can match used_at IS NULL.
            claimed=con.execute(
                "UPDATE enrollment_tokens SET used_at=?,bootstrap_envelope_json='{}',bootstrap_hash='' "
                "WHERE id=? AND used_at IS NULL AND expires_at>=?",
                (ts,row["id"],ts),
            )
            if claimed.rowcount!=1:
                self.send_error_json(401,"invalid_enrollment","Enrollment token already consumed"); return
            device_id=str(uuid.uuid4()); device_token=new_token(48)
            node_type=normalize_node_type(row["node_type"] or body.get("nodeType","android"))
            capabilities=normalize_capabilities(safe_json_loads(row["capabilities_json"],[]) or body.get("capabilities",[]))
            default_name="Android SIM Node" if node_type=="android" else "Modem SIM Node"
            name=str(body.get("name") or body.get("model") or default_name)[:80]
            con.execute(
                """INSERT INTO devices(id,token_hash,name,group_name,model,os_version,app_version,created_at,last_seen_at,node_type,capabilities_json,key_id,wrapped_key_json,token_issued_at)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (device_id,sha256_text(device_token),name,str(body.get("group",""))[:80],str(body.get("model",""))[:120],str(body.get("osVersion",""))[:40],str(body.get("appVersion",""))[:40],ts,ts,node_type,json.dumps(capabilities,separators=(",",":")),str(row["key_id"] or "")[:80],str(row["wrapped_key_json"] or "{}"),ts),
            )
            bootstrap=safe_json_loads(row["bootstrap_envelope_json"],{})

        audit("enrollment.consume",device_id,"ok",self.ip); signal_stream()
        self.send_json(201,{"deviceId":device_id,"deviceToken":device_token,"tokenIssuedAt":ts,"serverTime":ts,"nodeType":node_type,"keyId":str(row["key_id"] or "") or None,"bootstrapEnvelope":bootstrap or None})

    @staticmethod
    def device_offline_threshold(state:dict[str,Any],node_type:str='android') -> int:
        # Presence follows the *declared* transport cadence, not every 20 s.
        # Presence remains a last-contact heuristic, never a guarantee of push reachability.
        if node_type!="android":
            return OFFLINE_AFTER
        if not state.get("foregroundRelay",False):
            return max(OFFLINE_AFTER,1800)
        mode=state.get("effectiveEnergyMode",state.get("energyMode","balanced"))
        if mode=="eco":
            return max(OFFLINE_AFTER,1800)
        if mode=="balanced":
            return max(OFFLINE_AFTER,360)
        return OFFLINE_AFTER

    def get_devices(self) -> None:
        ts=now()
        with open_db() as con:
            rows=con.execute("SELECT d.*,s.state_json,s.updated_at AS state_updated_at FROM devices d LEFT JOIN device_state s ON s.device_id=d.id ORDER BY d.created_at DESC").fetchall()
        # No plaintext keys or key material are stored server-side. Read-only
        # Vault-wrapped envelopes permit offline decryption of pre-rotation SMS.
        history_by_device:dict[str,list[sqlite3.Row]]={}
        with open_db() as con:
            location_by_device={r["device_id"]:r for r in con.execute("SELECT device_id,purged_at,active_epoch FROM location_purge")}
            history=con.execute("SELECT device_id,key_id,wrapped_key_json FROM device_key_history ORDER BY archived_at DESC").fetchall()
            sms_counts={r["device_id"]:r["total"] for r in con.execute("SELECT device_id,COUNT(*) AS total FROM events WHERE kind LIKE 'sms.%' GROUP BY device_id")}
        for key in history:
            old=history_by_device.setdefault(key["device_id"],[])
            if len(old)<64: old.append(key)
        out=[]
        for r in rows:
            last=r["last_seen_at"] or 0
            reported_state=safe_json_loads(r["state_json"],{}) if r["state_json"] else {}
            offline_after=self.device_offline_threshold(reported_state,r["node_type"])
            out.append({
                "id":r["id"],"name":r["name"],"group":r["group_name"],"model":r["model"],"osVersion":r["os_version"],"appVersion":r["app_version"],
                "appVersionCode":reported_state.get("appVersionCode"),"stateUpdatedAt":r["state_updated_at"],
                "connectionPolicy":"RELAY_WITH_P2P_BACKUP" if type(reported_state.get("p2pPairedControllers")) is int and reported_state["p2pPairedControllers"]>0 else "RELAY_ONLY","authorizationDomain":"LEGACY_RELAY",
                "nodeType":r["node_type"],"capabilities":safe_json_loads(r["capabilities_json"],[]),"keyId":r["key_id"] or None,"tokenIssuedAt":r["token_issued_at"],
                "wrappedKey":safe_json_loads(r["wrapped_key_json"],{}) if r["key_id"] else None,
                "pendingKeyId":r["pending_key_id"] or None,"pendingWrappedKey":safe_json_loads(r["pending_wrapped_key_json"],{}) if r["pending_key_id"] else None,
                "createdAt":r["created_at"],"lastSeenAt":r["last_seen_at"],"offlineAfterSeconds":offline_after,"online":bool(not r["revoked_at"] and not r["reset_requested_at"] and ts-last<=offline_after),"revoked":bool(r["revoked_at"]),
                "resetRequestedAt":r["reset_requested_at"] or None,"resetSource":r["reset_source"],
                "lifecycleStatus":"reset_pending" if r["reset_requested_at"] else ("revoked" if r["revoked_at"] else "active"),
                "pendingTokenRotation":bool(r["pending_token_hash"]),
                "tokenRotationExpiresAt":r["pending_token_expires_at"] if r["pending_token_hash"] else None,
                "smsCount":sms_counts.get(r["id"],0),"smsPurgeAt":r["sms_purged_before"],"smsEpoch":r["sms_epoch"],
                "locationPurgeAt":location_by_device[r["id"]]["purged_at"] if r["id"] in location_by_device else 0,
                "locationActiveEpoch":(location_by_device[r["id"]]["active_epoch"] or None) if r["id"] in location_by_device else None,
                "state":safe_json_loads(r["state_json"],{}) if r["state_json"] else None,
                "historicalWrappedKeys": [
                    {"keyId": k["key_id"], "wrappedKey": safe_json_loads(k["wrapped_key_json"], {})}
                    for k in history_by_device.get(r["id"], [])
                ],
            })
        self.send_json(200,{"devices":out,"offlineAfterSeconds":OFFLINE_AFTER})

    def patch_device(self,device_id:str,body:dict[str,Any]) -> None:
        op_ok,op_id=operation_id_from_request(self, body)
        if not op_ok:return
        actor_kind,actor_id_safe=operation_actor(self)
        op_ts=now()
        request_digest=operations.request_hash({"action":"patch_device","deviceId":device_id,"body":body})
        sets=[]; vals=[]
        if "name" in body: sets.append("name=?"); vals.append(str(body["name"])[:80])
        if "group" in body: sets.append("group_name=?"); vals.append(str(body["group"])[:80])
        if "pendingKeyId" in body or "pendingWrappedKey" in body:
            try:
                kid,wrapped=normalize_wrapped_key(body.get("pendingKeyId",""),body.get("pendingWrappedKey",{}))
            except ValueError as exc:
                self.send_error_json(400,"invalid_key",str(exc)); return
            if not kid:
                self.send_error_json(400,"invalid_key","pendingKeyId and pendingWrappedKey are required"); return
            # Only validate the envelope here. The pending rotation comparison
            # must run inside the subsequent BEGIN IMMEDIATE transaction.
            sets.extend(["pending_key_id=?","pending_wrapped_key_json=?"])
            vals.extend([kid,json.dumps(wrapped,separators=(",",":"))])
        if body.get("revoke") is True: sets.append("revoked_at=?"); vals.append(op_ts)
        if body.get("restore") is True:
            self.send_error_json(400,"reenroll_required","Revoked devices must be re-enrolled"); return
        if not sets:
            self.send_error_json(400,"no_changes","No supported fields supplied"); return
        vals.append(device_id)
        class RotationPrecondition(Exception): pass
        duplicate_op=None
        created_operation=None
        cur=None
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type=("device.revoke" if body.get("revoke") is True else
                        ("node_key.rotate" if ("pendingKeyId" in body or "pendingWrappedKey" in body) else "device.rename")),
                    subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,
                    request_digest=request_digest)
                if duplicate_op is None:
                    if "pendingKeyId" in body or "pendingWrappedKey" in body:
                        current=con.execute(
                            "SELECT pending_key_id,pending_wrapped_key_json,revoked_at,reset_requested_at FROM devices WHERE id=?",
                            (device_id,)).fetchone()
                        if not current:
                            raise RotationPrecondition(404,"device_not_found","Device not found")
                        if current["revoked_at"] is not None or current["reset_requested_at"]:
                            raise RotationPrecondition(409,"device_not_active","Device is not active")
                        # A different envelope under the same key ID is also a
                        # conflicting rotation; only an identical retry is idempotent.
                        if current["pending_key_id"] and (
                                current["pending_key_id"]!=kid or
                                current["pending_wrapped_key_json"]!=json.dumps(wrapped,separators=(",",":"))):
                            raise RotationPrecondition(409,"key_rotation_in_progress",
                                                       "A different node-key rotation is already pending")
                    cur=con.execute(f"UPDATE devices SET {','.join(sets)} WHERE id=?",vals)
                    if cur.rowcount and body.get("revoke") is True:
                        shared_pool.member_departure(con,device_id)
                        peer_signaling.forget_device(con,device_id)
                        # A command already handed out may have reached the radio.
                        # Only commands never dispatched can be called rejected.
                        revoked_commands=con.execute("SELECT id,state FROM commands WHERE device_id=? AND state IN ('queued','dispatched')",(device_id,)).fetchall()
                        con.execute("UPDATE commands SET state='rejected',ack_at=?,result_json=? WHERE device_id=? AND state='queued'",
                            (op_ts,json.dumps({"reason":"device_revoked"}),device_id))
                        con.execute("UPDATE commands SET state='outcome_unknown',ack_at=?,result_json=? WHERE device_id=? AND state='dispatched'",
                            (op_ts,json.dumps({"reason":"device_revoked_after_dispatch"}),device_id))
                        for revoked in revoked_commands:
                            sync_node_key_operation(con,revoked["id"],
                                "rejected" if revoked["state"]=="queued" else "outcome_unknown",
                                op_ts,"device_revoked")
                        resolve_active_operations(con,device_id,op_ts,"rejected",
                            {"reason":"device_revoked"},
                            types={"device.reset","device.token.rotate","node_key.rotate"})
                    if cur.rowcount:
                        if body.get("revoke") is True:
                            op_type,op_state="device.revoke","succeeded"
                            evidence={"lifecycleStatus":"revoked","revokedAt":op_ts}
                            rotation=con.execute("SELECT rotation_required FROM sms_pool_security WHERE pool_id='default'").fetchone()
                            if rotation is not None and rotation[0]: evidence["rotationRequired"]=True
                        elif "pendingKeyId" in body or "pendingWrappedKey" in body:
                            op_type,op_state="node_key.rotate","queued"
                            evidence={"pendingKeyId":kid}
                        else:
                            op_type,op_state="device.rename","succeeded"
                            evidence={"renamed":True}
                        new_op_id=op_id or operations.new_operation_id()
                        retain=op_ts+OPERATION_RETENTION_DAYS*86400
                        created_operation=operations.create_operation(con,
                            operation_id=new_op_id,operation_type=op_type,subject_kind="device",subject_id=device_id,
                            actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                            state=op_state,evidence=evidence,now_ts=op_ts,retain_until=retain)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        except RotationPrecondition as error:
            # Do not perform HTTP I/O while holding BEGIN IMMEDIATE.
            self.send_error_json(*error.args);return
        if duplicate_op is not None:
            self.send_json(200,operation_replay_response(duplicate_op,{"ok":True}));return
        if cur is None or not cur.rowcount:
            self.send_error_json(404,"device_not_found","Device not found"); return
        audit("device.patch",device_id,"ok",self.ip); signal_stream()
        self.send_json(200,{"ok":True,"operationId":created_operation["operationId"]})

    def begin_node_key_rotation(self,device_id:str,body:dict[str,Any]) -> None:
        op_ok,provided_op=operation_id_from_request(self,body)
        if not op_ok:return
        command=body.get("command") if isinstance(body.get("command"),dict) else body
        try:
            kid,wrapped=normalize_wrapped_key(body.get("pendingKeyId",""),body.get("pendingWrappedKey",{}))
        except ValueError as exc:
            self.send_error_json(400,"invalid_key",str(exc));return
        if not kid:
            self.send_error_json(400,"invalid_key","pendingKeyId and pendingWrappedKey are required");return
        cipher=command.get("ciphertext")
        if not validate_cipher(cipher):
            self.send_error_json(400,"invalid_ciphertext","Valid AES-GCM ciphertext envelope required");return
        ctype=str(command.get("type") or "node.rotate_key")
        if ctype!="node.rotate_key":
            self.send_error_json(400,"command_not_allowed","Command must be node.rotate_key");return
        cid=str(command.get("commandId") or command.get("id") or uuid.uuid4())
        idem=str(command.get("idempotencyKey") or cid)
        if len(cid)>160 or len(idem)>160:
            self.send_error_json(400,"invalid_id","Command IDs too long");return
        ts=now()
        try: created=int(command.get("createdAt",ts)); exp=int(command.get("expiresAt") or (ts+COMMAND_TTL))
        except Exception:
            self.send_error_json(400,"invalid_time","createdAt/expiresAt must be integers");return
        if abs(created-ts)>300:
            self.send_error_json(400,"invalid_created_at","Command createdAt must be close to server time");return
        if exp<=ts or exp>ts+86400:
            self.send_error_json(400,"invalid_expiry","Command expiry must be in the next 24h");return
        op_id=provided_op or operations.new_operation_id()
        if op_id==cid:
            self.send_error_json(409,"operation_conflict","node-key rotation operationId must differ from commandId");return
        actor_kind,actor_id_safe=operation_actor(self)
        request_digest=operations.request_hash({"action":"node-key-rotation","deviceId":device_id,
            "pendingKeyId":kid,"pendingWrappedKey":wrapped,
            "commandId":cid,"type":ctype,"createdAt":created,"expiresAt":exp,
            "ciphertext":cipher})
        duplicate_op=None; created_op=None; seq=None
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="node_key.rotate",subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                if duplicate_op is None:
                    current=con.execute("SELECT pending_key_id,pending_wrapped_key_json,revoked_at,reset_requested_at,key_id FROM devices WHERE id=?",(device_id,)).fetchone()
                    if not current:
                        self.send_error_json(404,"device_not_found","Device not found");return
                    if current["revoked_at"] is not None or current["reset_requested_at"]:
                        self.send_error_json(409,"device_not_active","Device is not active");return
                    wrapped_json=json.dumps(wrapped,separators=(",",":"))
                    if current["pending_key_id"] and (current["pending_key_id"]!=kid or current["pending_wrapped_key_json"]!=wrapped_json):
                        self.send_error_json(409,"key_rotation_in_progress","A different node-key rotation is already pending");return
                    active=con.execute("SELECT id FROM commands WHERE device_id=? AND type='node.rotate_key' AND state IN ('queued','dispatched','submitted') ORDER BY seq DESC LIMIT 1",(device_id,)).fetchone()
                    if active:
                        self.send_error_json(409,"key_rotation_in_progress","A node-key rotation command is already active");return
                    active_op=con.execute("SELECT id FROM operations WHERE type='node_key.rotate' AND subject_kind='device' AND subject_id=? AND state IN ('queued','dispatched','submitted') ORDER BY updated_at DESC LIMIT 1",(device_id,)).fetchone()
                    if active_op:
                        self.send_error_json(409,"key_rotation_in_progress","A node-key rotation operation is already active");return
                    erased=con.execute("SELECT id FROM command_tombstones WHERE id=? OR (device_id=? AND idempotency_key=?)",(cid,device_id,idem)).fetchone()
                    if erased:
                        self.send_error_json(409,"command_conflict","Command identity already purged");return
                    if con.execute("SELECT 1 FROM operations WHERE id=?",(op_id,)).fetchone():
                        self.send_error_json(409,"operation_conflict","operationId is already used");return
                    existing_cmd=con.execute("SELECT id FROM commands WHERE id=?",(cid,)).fetchone()
                    if existing_cmd:
                        self.send_error_json(409,"command_conflict","Command identity already exists");return
                    try:
                        cur=con.execute("INSERT INTO commands(id,device_id,type,created_at,expires_at,idempotency_key,ciphertext_json) VALUES(?,?,?,?,?,?,?)",
                            (cid,device_id,ctype,created,exp,idem,json.dumps(cipher,separators=(",",":"))))
                        seq=cur.lastrowid
                    except sqlite3.IntegrityError:
                        self.send_error_json(409,"command_conflict","Command identity conflict");return
                    con.execute("UPDATE devices SET pending_key_id=?,pending_wrapped_key_json=? WHERE id=?",(kid,wrapped_json,device_id))
                    created_op=operations.create_operation(con,operation_id=op_id,
                        operation_type="node_key.rotate",subject_kind="device",subject_id=device_id,
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                        state="queued",evidence={"pendingKeyId":kid,"commandId":cid},now_ts=ts,
                        command_id=cid,retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        if duplicate_op is not None:
            ev=duplicate_op["evidence"]
            self.send_json(200,operation_replay_response(duplicate_op,{"ok":True,"commandId":ev.get("commandId",cid),
                "pendingKeyId":ev.get("pendingKeyId",kid),"state":duplicate_op["state"]}));return
        audit("command.create",f"{device_id}:{ctype}","ok",self.ip)
        push_tickle_async(device_id,"command_available");signal_stream()
        self.send_json(201,{"ok":True,"operationId":created_op["operationId"],"commandId":cid,
            "pendingKeyId":kid,"serverSequence":seq,"state":"queued"})

    def cancel_node_key_rotation(self,device_id:str,op_id:str) -> None:
        ts=now()
        with open_db() as con:
            con.execute("BEGIN IMMEDIATE")
            op=operations.lookup_operation(con,op_id)
            if op is None or op["type"]!="node_key.rotate" or op["subject"]["id"]!=device_id:
                self.send_error_json(404,"operation_not_found","Operation not found");return
            if op["state"] not in {"queued","dispatched","submitted"}:
                self.send_error_json(409,"rotation_already_resolved","Operation is already resolved");return
            kid=str(op["evidence"].get("pendingKeyId",""))
            cmd_id=str(op.get("commandId") or op["evidence"].get("commandId") or "")
            device=con.execute("SELECT key_id,pending_key_id FROM devices WHERE id=?",(device_id,)).fetchone()
            if not device:
                self.send_error_json(404,"device_not_found","Device not found");return
            if kid and device["key_id"]==kid:
                self.send_error_json(409,"rotation_may_be_active","Node already activated the pending key");return
            command=None
            if cmd_id:
                command=con.execute("SELECT state FROM commands WHERE id=? AND device_id=?",(cmd_id,device_id)).fetchone()
            # Cancel is safe only while the command has never been delivered to
            # the radio; a succeeded/unknown claim may already have rotated the key
            # before the next state upload advertises cryptoKeyId. A PATCH-created
            # rotation has no command; it is safe to reject only while the pending
            # key state still matches the operation evidence.
            if command is None:
                if cmd_id or not kid or device["pending_key_id"]!=kid:
                    self.send_error_json(409,"rotation_may_be_active","Rotation command may already have been delivered");return
            elif command["state"] not in {"queued","rejected","failed","expired"}:
                self.send_error_json(409,"rotation_may_be_active","Rotation command may already have been delivered");return
            if command is not None and command["state"]=="queued":
                con.execute("UPDATE commands SET state='rejected',ack_at=?,result_json=? WHERE id=? AND state='queued'",
                    (ts,json.dumps({"reason":"rotation_cancelled"}),cmd_id))
            con.execute("UPDATE devices SET pending_key_id='',pending_wrapped_key_json='{}' WHERE id=? AND pending_key_id=?",
                (device_id,kid))
            operations.transition_operation(con,op_id,state="rejected",evidence={"reason":"rotation_cancelled"},
                now_ts=ts,retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        audit("device.key_rotation.cancel",device_id,"ok",self.ip);signal_stream()
        self.send_json(200,{"ok":True,"operationId":op_id,"status":"rejected"})

    def purge_device_sms(self, device_id: str) -> None:
        op_ok,op_id=operation_id_from_request(self, )
        if not op_ok:return
        actor_kind,actor_id_safe=operation_actor(self)
        q=urllib.parse.parse_qs(urllib.parse.urlsplit(getattr(self,"path","")).query)
        expected=None
        if "expectedSmsEpoch" in q:
            try: expected=int(q["expectedSmsEpoch"][0])
            except (ValueError,IndexError):
                self.send_error_json(400,"invalid_query","expectedSmsEpoch must be an integer");return
        ts=now()
        request_digest=operations.request_hash({"action":"sms.purge","deviceId":device_id,"expectedSmsEpoch":expected})
        duplicate_op=None; created_op=None; legacy=None
        try:
            with open_db() as con:
                # Linearize deletion with enqueue, dispatch and acknowledgement.
                # The content deletion and replay fence must commit together.
                con.execute("BEGIN IMMEDIATE")
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="privacy.sms_purge",subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                if duplicate_op is None:
                    row=con.execute("SELECT sms_purged_before,sms_epoch,reset_requested_at FROM devices WHERE id=?",(device_id,)).fetchone()
                    if not row:
                        self.send_error_json(404,"device_not_found","Device not found"); return
                    if row["reset_requested_at"]:
                        self.send_error_json(409,"device_reset_pending","Device reset in progress"); return
                    epoch_before=row["sms_epoch"]
                    if expected is not None and epoch_before!=expected:
                        self.send_error_json(409,"sms_epoch_conflict","SMS history changed; refresh before purging"); return
                    deleted=con.execute("DELETE FROM events WHERE device_id=? AND kind LIKE 'sms.%'",(device_id,)).rowcount
                    shared_deleted=con.execute("DELETE FROM sms_pool_messages WHERE device_id=?",(device_id,)).rowcount
                    con.execute("DELETE FROM notification_outbox WHERE device_id=?",(device_id,))
                    tomb_count=con.execute("""INSERT INTO command_tombstones
                        (id,device_id,command_seq,type,created_at,expires_at,idempotency_key,state,ack_at,purged_at,retain_until)
                        SELECT id,device_id,seq,type,created_at,expires_at,idempotency_key,
                            CASE WHEN state='queued' THEN 'rejected'
                                 WHEN state IN ('dispatched','submitted') THEN 'outcome_unknown'
                                 ELSE state END,
                            ack_at,?,MAX(expires_at,?)+?
                        FROM commands WHERE device_id=? AND type LIKE 'sms.%'""",
                        (ts,ts,max(1,COMMAND_RETENTION_DAYS)*86400,device_id)).rowcount
                    cancelled=con.execute("DELETE FROM commands WHERE device_id=? AND type LIKE 'sms.%'",(device_id,)).rowcount
                    con.execute("UPDATE devices SET sms_purged_before=MAX(sms_purged_before,?),sms_epoch=sms_epoch+1 WHERE id=?",(ts,device_id))
                    epoch_after=epoch_before+1
                    legacy={"deleted":deleted,"sharedDeleted":shared_deleted,"cancelledCommands":cancelled,"purgedBefore":ts,"smsEpoch":epoch_after}
                    new_op_id=op_id or operations.new_operation_id()
                    created_op=operations.create_operation(con,operation_id=new_op_id,
                        operation_type="privacy.sms_purge",subject_kind="device",subject_id=device_id,
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                        state="succeeded",evidence={"smsEpochBefore":epoch_before,"smsEpochAfter":epoch_after,
                            "deletedCount":deleted,"sharedDeleted":shared_deleted,"cancelledCommands":cancelled,
                            "commandTombstones":tomb_count,"purgedAt":ts},now_ts=ts,
                        retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        if duplicate_op is not None:
            ev=duplicate_op["evidence"]
            self.send_json(200,operation_replay_response(duplicate_op,{"ok":True,
                "deleted":ev.get("deletedCount",0),"sharedDeleted":ev.get("sharedDeleted",0),
                "cancelledCommands":ev.get("cancelledCommands",0),"purgedBefore":ev.get("purgedAt",0),
                "smsEpoch":ev.get("smsEpochAfter",0)}));return
        audit("device.sms.purge",device_id,"ok",self.ip);signal_stream()
        self.send_json(200,{"ok":True,"operationId":created_op["operationId"],**legacy})

    def admin_request_reset(self, device_id: str) -> None:
        op_ok,op_id=operation_id_from_request(self, )
        if not op_ok:return
        actor_kind,actor_id_safe=operation_actor(self)
        ts=now()
        request_digest=operations.request_hash({"action":"reset-request","deviceId":device_id})
        duplicate_op=None; created_op=None
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="device.reset",subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                if duplicate_op is None:
                    d=con.execute("SELECT reset_requested_at FROM devices WHERE id=?",(device_id,)).fetchone()
                    if not d:
                        self.send_error_json(404,"device_not_found","Device not found");return
                    effective_ts=ts
                    if not d["reset_requested_at"]:
                        shared_pool.member_departure(con,device_id)
                        con.execute("UPDATE devices SET reset_requested_at=?,reset_source='admin' WHERE id=?",(ts,device_id))
                        reset_commands=con.execute("SELECT id,state FROM commands WHERE device_id=? AND state IN ('queued','dispatched')",(device_id,)).fetchall()
                        con.execute("UPDATE commands SET state=CASE WHEN state='queued' THEN 'rejected' ELSE 'outcome_unknown' END,ack_at=? WHERE device_id=? AND state IN ('queued','dispatched')",(ts,device_id))
                        for reset_command in reset_commands:
                            sync_node_key_operation(con,reset_command["id"],
                                "rejected" if reset_command["state"]=="queued" else "outcome_unknown",
                                ts,"device_reset_requested")
                        resolve_active_operations(con,device_id,ts,"rejected",
                            {"reason":"device_reset_requested"},
                            types={"device.token.rotate","node_key.rotate"})
                    else:
                        effective_ts=d["reset_requested_at"]
                    resolve_active_operations(con,device_id,ts,"expired",
                        {"reason":"reset_request_superseded"},types={"device.reset"})
                    new_op_id=op_id or operations.new_operation_id()
                    created_op=operations.create_operation(con,operation_id=new_op_id,
                        operation_type="device.reset",subject_kind="device",subject_id=device_id,
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                        state="queued",evidence={"lifecycleStatus":"reset_pending","resetRequestedAt":effective_ts},now_ts=ts,
                        retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        if duplicate_op is not None:
            self.send_json(202,operation_replay_response(duplicate_op,{"ok":True,"status":"reset_pending"}));return
        audit("device.reset.request",device_id,"ok",self.ip);signal_stream()
        push_tickle_async(device_id,"reset_requested")
        self.send_json(202,{"ok":True,"status":"reset_pending","operationId":created_op["operationId"]})

    def get_device_lifecycle(self, device_id: str) -> None:
        if not rate_allowed("device", device_id+":"+self.ip, 180):
            self.send_error_json(429,"rate_limited","Device request rate exceeded");return
        bearer=self.headers.get("Authorization","")
        if not bearer.startswith("Device ") or not TOKEN_RE.fullmatch(bearer[7:]):
            self.send_error_json(401,"unauthorized","Device token required");return
        digest=sha256_text(bearer[7:])
        with open_db() as con:
            row=con.execute("SELECT token_hash,pending_token_hash,pending_token_expires_at,reset_requested_at,revoked_at FROM devices WHERE id=?",(device_id,)).fetchone()
            dead=con.execute("SELECT 1 FROM device_reset_tombstones WHERE device_id=? AND token_hash=? AND expires_at>?",(device_id,digest,now())).fetchone()
        if dead:
            self.send_json(410,{"resetRequired":True,"status":"deleted"});return
        if device_credential_matches(row,digest,allow_pending=True):
            pending=bool(row["reset_requested_at"] or row["revoked_at"])
            status="reset_pending" if row["reset_requested_at"] else ("revoked" if row["revoked_at"] else "active")
            self.send_json(200,{"resetRequired":pending,"status":status});return
        self.send_error_json(401,"unauthorized","Device credentials not recognized")

    def complete_device_reset(self, device_id: str) -> None:
        if not rate_allowed("device", device_id+":"+self.ip, 180):
            self.send_error_json(429,"rate_limited","Device request rate exceeded");return
        bearer=self.headers.get("Authorization","")
        if not bearer.startswith("Device ") or not TOKEN_RE.fullmatch(bearer[7:]):
            self.send_error_json(401,"unauthorized","Device token required");return
        op_ok,op_id=operation_id_from_request(self)
        if not op_ok:return
        op_record_id=op_id or operations.new_operation_id()
        request_digest=operations.request_hash({"action":"reset.complete","deviceId":device_id})
        digest=sha256_text(bearer[7:])
        ts=now()
        duplicate_op=None
        revoked_only=False
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                old=con.execute("SELECT token_hash,pending_token_hash,pending_token_expires_at,revoked_at,reset_requested_at,reset_source FROM devices WHERE id=?",(device_id,)).fetchone()
                dead=con.execute("SELECT 1 FROM device_reset_tombstones WHERE device_id=? AND token_hash=? AND expires_at>?",(device_id,digest,ts)).fetchone()
                if dead:
                    duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                        operation_type="device.reset_complete",subject_kind="device",subject_id=device_id,
                        actor_kind="device",actor_id_safe=device_id,request_digest=request_digest)
                    if duplicate_op is not None:
                        ev=duplicate_op["evidence"]
                        base={"ok":True,"status":ev.get("lifecycleStatus","deleted"),
                              "operationId":duplicate_op["operationId"]}
                        if base["status"]=="revoked": base["resetRequired"]=True
                        self.send_json(200,operation_replay_response(duplicate_op,base));return
                    self.send_json(410,{"resetRequired":True,"status":"deleted"});return
                cleanup_requested=bool(old and (old["revoked_at"] or old["reset_requested_at"]))
                if not device_credential_matches(old,digest,allow_pending=cleanup_requested):
                    self.send_error_json(401,"unauthorized","Device credentials not recognized");return
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="device.reset_complete",subject_kind="device",subject_id=device_id,
                    actor_kind="device",actor_id_safe=device_id,request_digest=request_digest)
                if duplicate_op is None:
                    revoked_only=bool(old["revoked_at"] and not old["reset_requested_at"])
                    # Revocation's local cleanup receipt does not authorize deleting
                    # retained administrator history. Explicit reset/delete still does.
                    if not revoked_only:
                        purge_device_record(con,device_id,ts)
                    reset_evidence={"lifecycleStatus":"revoked" if revoked_only else "deleted","resetCompletedAt":ts}
                    resolve_active_operations(con,device_id,ts,"succeeded",reset_evidence,types={"device.reset"})
                    resolve_active_operations(con,device_id,ts,"rejected",{"reason":"reset_completed"})
                    operations.create_operation(con,operation_id=op_record_id,
                        operation_type="device.reset_complete",subject_kind="device",subject_id=device_id,
                        actor_kind="device",actor_id_safe=device_id,request_digest=request_digest,
                        state="succeeded",evidence={"lifecycleStatus":"revoked" if revoked_only else "deleted","resetCompletedAt":ts},
                        now_ts=ts,retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        if duplicate_op is not None:
            ev=duplicate_op["evidence"]
            base={"ok":True,"status":ev.get("lifecycleStatus","deleted"),"operationId":duplicate_op["operationId"]}
            if base["status"]=="revoked": base["resetRequired"]=True
            self.send_json(200,operation_replay_response(duplicate_op,base));return
        if revoked_only:
            audit("device.revoke.cleanup",device_id,"ok",self.ip)
            self.send_json(200,{"ok":True,"status":"revoked","resetRequired":True,"operationId":op_record_id});return
        origin="admin" if old and old["reset_source"]=="admin" else "device"
        audit("device.reset.complete."+origin,device_id,"ok",self.ip);signal_stream()
        self.send_json(200,{"ok":True,"status":"deleted","operationId":op_record_id})

    def force_delete_device(self, device_id: str) -> None:
        op_ok,op_id=operation_id_from_request(self, )
        if not op_ok:return
        actor_kind,actor_id_safe=operation_actor(self)
        ts=now()
        request_digest=operations.request_hash({"action":"device.delete","deviceId":device_id})
        duplicate_op=None; created_op=None
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="device.delete",subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                if duplicate_op is None:
                    if not purge_device_record(con,device_id,ts):
                        self.send_error_json(404,"device_not_found","Device not found");return
                    resolve_active_operations(con,device_id,ts,"rejected",{"reason":"device_deleted"})
                    new_op_id=op_id or operations.new_operation_id()
                    created_op=operations.create_operation(con,operation_id=new_op_id,
                        operation_type="device.delete",subject_kind="device",subject_id=device_id,
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                        state="succeeded",evidence={"lifecycleStatus":"deleted","deviceMayBeOffline":True,"purgedAt":ts},
                        now_ts=ts,retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        if duplicate_op is not None:
            self.send_json(200,operation_replay_response(duplicate_op,
                {"ok":True,"status":"deleted","deviceMayBeOffline":True}));return
        audit("device.reset.force",device_id,"ok",self.ip);signal_stream()
        self.send_json(200,{"ok":True,"status":"deleted","deviceMayBeOffline":True,"operationId":created_op["operationId"]})

    def prepare_device_token(self,device_id:str) -> None:
        ts=now();expires=ts+3600
        op_ok,op_id=operation_id_from_request(self)
        if not op_ok:return
        request_digest=operations.request_hash({"action":"token.prepare","deviceId":device_id})
        actor_kind,actor_id_safe="device",device_id
        duplicate_op=None; op_record_id=op_id or operations.new_operation_id()
        token=None
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="device.token.rotate",subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                if duplicate_op is None:
                    token=new_token(48)
                    cur=con.execute("UPDATE devices SET pending_token_hash=?,pending_token_expires_at=? WHERE id=? AND revoked_at IS NULL AND reset_requested_at=0 AND token_hash=?",
                        (sha256_text(token),expires,device_id,sha256_text(self.headers.get("Authorization","")[7:])))
                    if not cur.rowcount:
                        self.send_error_json(404,"device_not_found","Active device not found"); return
                    resolve_active_operations(con, device_id, ts, "expired",
                                              {"reason": "superseded_token_prepare"},
                                              types={"device.token.rotate"})
                    operations.create_operation(con,operation_id=op_record_id,
                        operation_type="device.token.rotate",subject_kind="device",subject_id=device_id,
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                        state="queued",evidence={"pendingTokenRotation":True,"pendingTokenExpiresAt":expires},
                        now_ts=ts,expires_at=expires,
                        retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        if duplicate_op is not None:
            # A prepared token is a one-time secret that is never stored in
            # plaintext, so a replay cannot return it. Do not rotate the
            # pending token as a side effect of the duplicate request.
            self.send_json(409,{"error":"operation_replay_secret_unavailable",
                "message":"Token preparation returns a one-time secret; retry with a fresh operationId",
                "operationId":duplicate_op["operationId"],"duplicate":True,
                "pendingTokenExpiresAt":duplicate_op["evidence"].get("pendingTokenExpiresAt",0)});return
        audit("device.token.prepare",device_id,"ok",self.ip)
        self.send_json(201,{"deviceToken":token,"expiresAt":expires,"operationId":op_record_id})

    def commit_device_token(self,device_id:str,token:str) -> None:
        digest=sha256_text(token);ts=now()
        op_ok,op_id=operation_id_from_request(self)
        if not op_ok:return
        request_digest=operations.request_hash({"action":"token.commit","deviceId":device_id})
        actor_kind,actor_id_safe="device",device_id
        op_record_id=op_id or operations.new_operation_id()
        duplicate_op=None
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                row=con.execute("SELECT token_hash,token_issued_at,pending_token_hash,pending_token_expires_at,revoked_at,reset_requested_at FROM devices WHERE id=?",(device_id,)).fetchone()
                if not device_credential_matches(row,digest,allow_pending=True):
                    self.send_error_json(401,"invalid_pending_token","Pending token is invalid or expired"); return
                if row["revoked_at"] or row["reset_requested_at"]:
                    self.send_error_json(409,"device_reset_pending","Only a reset acknowledgement is allowed"); return
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="device.token.rotate",subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                if duplicate_op is not None:
                    issued=duplicate_op["evidence"].get("tokenIssuedAt",row["token_issued_at"])
                    self.send_json(200,operation_replay_response(duplicate_op,
                        {"ok":True,"alreadyCommitted":True,"tokenIssuedAt":issued}));return
                if hmac.compare_digest(row["token_hash"],digest):
                    # Idempotent duplicate of an already committed token still
                    # leaves a queryable success receipt and closes every pending
                    # prepare operation instead of leaking queued rows.
                    op_record_id=complete_token_rotation_operations(con,device_id,ts,row["token_issued_at"],
                        op_id,request_digest,actor_kind,actor_id_safe)
                    self.send_json(200,{"ok":True,"alreadyCommitted":True,"tokenIssuedAt":row["token_issued_at"],
                        "operationId":op_record_id}); return
                con.execute("UPDATE devices SET token_hash=?,token_issued_at=?,pending_token_hash='',pending_token_expires_at=0 WHERE id=?",(digest,ts,device_id))
                op_record_id=complete_token_rotation_operations(con,device_id,ts,ts,
                    op_id,request_digest,actor_kind,actor_id_safe)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        audit("device.token.commit",device_id,"ok",self.ip);signal_stream()
        self.send_json(200,{"ok":True,"tokenIssuedAt":ts,"operationId":op_record_id})

    def heartbeat(self,device_id:str,body:dict[str,Any]) -> None:
        ts=now()
        version=str(body.get("appVersion") or "")[:40]
        os_version=str(body.get("osVersion") or "")[:40]
        code=body.get("appVersionCode")
        if type(code) is not int or not (0<code<2**31): code=None
        changed=False
        with open_db() as con:
            row=con.execute("SELECT app_version FROM devices WHERE id=?",(device_id,)).fetchone()
            previous=row["app_version"] if row else ""
            con.execute("UPDATE devices SET last_seen_at=?,app_version=COALESCE(NULLIF(?,''),app_version),os_version=COALESCE(NULLIF(?,''),os_version) WHERE id=?",(ts,version,os_version,device_id))
            state_row=con.execute("SELECT state_json FROM device_state WHERE device_id=?",(device_id,)).fetchone()
            state=safe_json_loads(state_row["state_json"],{}) if state_row else {}
            if not isinstance(state,dict): state={}
            if version and state.get("appVersion")!=version:
                state["appVersion"]=version;changed=True
            if code is not None and state.get("appVersionCode")!=code:
                state["appVersionCode"]=code;changed=True
            telemetry=sanitize_telemetry(body.get("telemetry"))
            # Full inventory is never replaced by a lightweight heartbeat.
            if telemetry and telemetry["sampledAt"]>(state.get("sampledAt") if type(state.get("sampledAt")) is int else 0):
                for key in ("wifiSignalLevel","wifiRssiDbm"):
                    if key not in telemetry:state.pop(key,None)
                signals=telemetry.pop("signals",[])
                state.update(telemetry)
                # Only update signals of the same channel identity and revision.
                for bucket in ("subscriptions","channels"):
                    rows=state.get(bucket)
                    if not isinstance(rows,list):continue
                    for row in rows:
                        if not isinstance(row,dict):continue
                        cid=row.get("channelId") or row.get("id")
                        rev=row.get("channelRevision") or row.get("revision")
                        for signal in signals:
                            if cid==signal["channelId"] and type(rev) is int and rev==signal["channelRevision"]:
                                if signal["signalLevel"] is None:row.pop("signalLevel",None)
                                else:row["signalLevel"]=signal["signalLevel"]
                                break
                changed=True
            if changed:
                if version or code is not None:state["versionReportedAt"]=ts
                if state_row:
                    con.execute("UPDATE device_state SET state_json=? WHERE device_id=?",
                                (json.dumps(state,ensure_ascii=False,separators=(",",":")),device_id))
                else:
                    con.execute("INSERT INTO device_state(device_id,state_json,updated_at) VALUES(?,?,?)",
                                (device_id,json.dumps(state,separators=(",",":")),ts))
            changed=changed or bool(version and version!=previous)
        if changed:signal_stream()
        self.send_json(200,{"ok":True,"serverTime":ts})

    def get_latest_location(self,device_id:str) -> None:
        # Only an opaque E2EE envelope is ever returned to an authenticated controller.
        with open_db() as con:
            row=con.execute("SELECT id,occurred_at,received_at,subscription_id,has_otp,ciphertext_json FROM events WHERE device_id=? AND kind='device.location' ORDER BY occurred_at DESC,seq DESC LIMIT 1",(device_id,)).fetchone()
        if row is None:
            self.send_json(200,{"location":None});return
        self.send_json(200,{"location":{"deviceId":device_id,"eventId":row["id"],"kind":"device.location",
            "occurredAt":row["occurred_at"],"receivedAt":row["received_at"],
            "subscriptionId":row["subscription_id"],"hasOtp":bool(row["has_otp"]),
            "ciphertext":safe_json_loads(row["ciphertext_json"],{})}})

    def activate_location(self,device_id:str,body:dict[str,Any]) -> None:
        epoch=body.get("epoch")
        if not isinstance(epoch,str) or not re.fullmatch(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",epoch):
            self.send_error_json(400,"invalid_location_epoch","Invalid consent revision");return
        with open_db() as con:
            con.execute("INSERT INTO location_purge(device_id,purged_at,active_epoch) VALUES(?,?,?) ON CONFLICT(device_id) DO UPDATE SET active_epoch=excluded.active_epoch",
                (device_id,now(),epoch))
        self.send_json(200,{"ok":True})

    def purge_latest_location(self,device_id:str) -> None:
        op_ok,op_id=operation_id_from_request(self)
        if not op_ok:return
        actor_kind,actor_id_safe=operation_actor(self)
        ts=now()
        q=urllib.parse.parse_qs(urllib.parse.urlsplit(getattr(self,"path","")).query)
        expected_epoch=None
        if "expectedActiveEpoch" in q:
            expected_epoch=q["expectedActiveEpoch"][0][:128]
        request_digest=operations.request_hash({"action":"location.purge","deviceId":device_id,"expectedActiveEpoch":expected_epoch})
        duplicate_op=None; created_op=None; deleted=0
        try:
            with open_db() as con:
                con.execute("BEGIN IMMEDIATE")
                duplicate_op=operations.validate_operation_replay(con,operation_id=op_id,
                    operation_type="privacy.location_purge",subject_kind="device",subject_id=device_id,
                    actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest)
                if duplicate_op is None:
                    row=con.execute("SELECT active_epoch FROM location_purge WHERE device_id=?",(device_id,)).fetchone()
                    current_epoch=row["active_epoch"] if row else ""
                    if expected_epoch is not None and current_epoch!=expected_epoch:
                        self.send_error_json(409,"location_epoch_conflict","Location consent changed; refresh before purging");return
                    row=con.execute("SELECT id FROM devices WHERE id=?",(device_id,)).fetchone()
                    if not row:
                        self.send_error_json(404,"device_not_found","Device unavailable");return
                    # Commit a revocation fence atomically with deletion. Late offline uploads cannot restore it.
                    con.execute("INSERT INTO location_purge(device_id,purged_at,active_epoch) VALUES(?,?,'') ON CONFLICT(device_id) DO UPDATE SET purged_at=MAX(purged_at,excluded.purged_at),active_epoch=''",(device_id,ts))
                    deleted=con.execute("DELETE FROM events WHERE device_id=? AND kind='device.location'",(device_id,)).rowcount
                    new_op_id=op_id or operations.new_operation_id()
                    created_op=operations.create_operation(con,operation_id=new_op_id,
                        operation_type="privacy.location_purge",subject_kind="device",subject_id=device_id,
                        actor_kind=actor_kind,actor_id_safe=actor_id_safe,request_digest=request_digest,
                        state="succeeded",evidence={"purgedAt":ts,"activeEpoch":"","deletedCount":deleted},
                        now_ts=ts,retain_until=ts+OPERATION_RETENTION_DAYS*86400)
        except operations.OperationConflict:
            self.send_error_json(409,"operation_conflict","operationId was reused with a different request");return
        if duplicate_op is not None:
            ev=duplicate_op["evidence"]
            self.send_json(200,operation_replay_response(duplicate_op,
                {"ok":True,"deleted":ev.get("deletedCount",0)}));return
        audit("location.purge",device_id,"ok",self.ip)
        signal_stream()
        self.send_json(200,{"ok":True,"deleted":deleted,"operationId":created_op["operationId"]})

    def ingest_event(self,device_id:str,body:dict[str,Any]) -> None:
        event_id=str(body.get("eventId","")); kind=str(body.get("kind",""))[:80]; cipher=body.get("ciphertext")
        if not event_id or len(event_id)>160 or not kind or not validate_cipher(cipher):
            self.send_error_json(400,"invalid_event","eventId, kind and valid ciphertext are required"); return
        try: occurred=int(body.get("occurredAt",now()))
        except Exception: occurred=now()
        if occurred>now()+300:
            self.send_error_json(400,"invalid_time","Event occurredAt is too far in the future"); return
        has_otp=bool(body.get("hasOtp",False)); sub=str(body.get("subscriptionId",""))[:80]
        metadata=sanitize_metadata(kind,body.get("metadata",{})); received=now()
        try:
            with open_db() as con:
                # Serialize the privacy fence and duplicate decision with storage.
                con.execute("BEGIN IMMEDIATE")
                device=con.execute("SELECT * FROM devices WHERE id=?",(device_id,)).fetchone()
                auth=self.headers.get("Authorization","")
                if (not auth.startswith("Device ") or not device_credential_matches(device,sha256_text(auth[7:]))
                        or device["revoked_at"] or device["reset_requested_at"]):
                    self.send_error_json(409,"device_unavailable","Device lifecycle changed; reconcile before upload");return
                existing=con.execute("SELECT seq FROM events WHERE device_id=? AND id=?",(device_id,event_id)).fetchone()
                if existing:
                    self.send_json(200,event_receipt(event_id,existing["seq"],"duplicate"));return
                threshold=device["sms_purged_before"]
                event_fence=con.execute("SELECT purged_before FROM event_purge_fence WHERE id=1").fetchone()
                if event_fence and occurred<=event_fence["purged_before"]:
                    self.send_json(200,event_receipt(event_id,0,"suppressed"));return
                if kind.startswith("sms.") and occurred<=threshold:
                    self.send_json(200,event_receipt(event_id,0,"suppressed"));return
                if kind=="device.location":
                    fence=con.execute("SELECT purged_at,active_epoch FROM location_purge WHERE device_id=?",(device_id,)).fetchone()
                    if not fence or not fence["active_epoch"] or not hmac.compare_digest(metadata.get("locationEpoch",""),fence["active_epoch"]) or occurred<=fence["purged_at"]:
                        self.send_json(200,event_receipt(event_id,0,"suppressed"));return
                    latest=con.execute("SELECT MAX(occurred_at) AS at FROM events WHERE device_id=? AND kind='device.location'",(device_id,)).fetchone()["at"]
                    if latest is not None and occurred<=latest:
                        self.send_json(200,event_receipt(event_id,0,"suppressed"));return
                cur=con.execute(
                    "INSERT INTO events(id,device_id,kind,occurred_at,received_at,subscription_id,has_otp,metadata_json,ciphertext_json) VALUES(?,?,?,?,?,?,?,?,?)",
                    (event_id,device_id,kind,occurred,received,sub,1 if has_otp else 0,json.dumps(metadata,separators=(",",":")),json.dumps(cipher,separators=(",",":"))),
                )
                seq=cur.lastrowid
                if kind=="device.location":con.execute("DELETE FROM events WHERE device_id=? AND kind='device.location' AND seq<>?",(device_id,seq))
                con.execute("UPDATE devices SET last_seen_at=? WHERE id=?",(received,device_id))
                d=con.execute("SELECT name FROM devices WHERE id=?",(device_id,)).fetchone()
                if kind=="sms.received":
                    queue_sms_notification(con,event_id,device_id,
                        d["name"] if d else "SIM Node",has_otp,occurred)
        except sqlite3.IntegrityError:
            with open_db() as con:
                row=con.execute("SELECT seq FROM events WHERE id=? AND device_id=?",(event_id,device_id)).fetchone()
            if row:
                self.send_json(200,event_receipt(event_id,row["seq"],"duplicate")); return
            self.send_error_json(409,"event_conflict","Event identity conflicts with existing data"); return
        signal_stream()
        self.send_json(201,event_receipt(event_id,seq,"stored"))

    def ingest_events_batch(self, device_id: str, body: dict[str, Any]) -> None:
        """Authenticated, atomic, idempotent ingestion of up to 20 encrypted events."""
        items = body.get("events")
        if not isinstance(items,list) or not 1 <= len(items) <= 20:
            self.send_error_json(400,"invalid_batch","Batch must contain 1 to 20 events");return
        received=now(); prepared=[]; seen=set()
        for item in items:
            if not isinstance(item,dict):
                self.send_error_json(400,"invalid_event","Each event must be an object");return
            eid=item.get("eventId");kind=item.get("kind");cipher=item.get("ciphertext")
            if not isinstance(eid,str) or not 1<=len(eid)<=160 or not isinstance(kind,str) or not 1<=len(kind)<=80 or not validate_cipher(cipher) or eid in seen:
                self.send_error_json(400,"invalid_event","Invalid or duplicate event identity/ciphertext");return
            seen.add(eid)
            try: occurred=int(item.get("occurredAt",received))
            except (TypeError,ValueError):
                self.send_error_json(400,"invalid_time","Invalid occurredAt");return
            if occurred>received+300:
                self.send_error_json(400,"invalid_time","Event occurredAt is too far in the future");return
            sub=str(item.get("subscriptionId",""))[:80]
            meta=sanitize_metadata(kind,item.get("metadata",{}))
            prepared.append((eid,device_id,kind,occurred,received,sub,int(bool(item.get("hasOtp",False))),json.dumps(meta,separators=(",",":")),json.dumps(cipher,separators=(",",":"))))
        results=[];notifications=[]
        with open_db() as con:
            con.execute("BEGIN IMMEDIATE")
            d=con.execute("SELECT * FROM devices WHERE id=?",(device_id,)).fetchone()
            auth=self.headers.get("Authorization","")
            if (not auth.startswith("Device ") or not device_credential_matches(d,sha256_text(auth[7:]))
                    or d["revoked_at"] or d["reset_requested_at"]):
                self.send_error_json(409,"device_unavailable","Device lifecycle changed; reconcile before upload");return
            event_fence=con.execute("SELECT purged_before FROM event_purge_fence WHERE id=1").fetchone()
            for row in prepared:
                existing=con.execute("SELECT seq FROM events WHERE device_id=? AND id=?",(device_id,row[0])).fetchone()
                if existing:
                    results.append(event_receipt(row[0],existing["seq"],"duplicate"))
                    continue
                if event_fence and row[3]<=event_fence["purged_before"]:
                    results.append(event_receipt(row[0],0,"suppressed"))
                    continue
                if row[2].startswith("sms.") and row[3]<=d["sms_purged_before"]:
                    results.append(event_receipt(row[0],0,"suppressed"))
                    continue
                if row[2]=="device.location":
                    fence=con.execute("SELECT purged_at,active_epoch FROM location_purge WHERE device_id=?",(device_id,)).fetchone()
                    epoch=safe_json_loads(row[7],{}).get("locationEpoch","")
                    if not fence or not fence["active_epoch"] or not isinstance(epoch,str) or not hmac.compare_digest(epoch,fence["active_epoch"]) or row[3]<=fence["purged_at"]:
                        results.append(event_receipt(row[0],0,"suppressed"))
                        continue
                    recent=con.execute("SELECT MAX(occurred_at) AS at FROM events WHERE device_id=? AND kind='device.location'",(device_id,)).fetchone()["at"]
                    if recent is not None and row[3]<=recent:
                        results.append(event_receipt(row[0],0,"suppressed"))
                        continue
                cur=con.execute("INSERT OR IGNORE INTO events(id,device_id,kind,occurred_at,received_at,subscription_id,has_otp,metadata_json,ciphertext_json) VALUES(?,?,?,?,?,?,?,?,?)",row)
                duplicate=cur.rowcount==0
                seq=con.execute("SELECT seq FROM events WHERE device_id=? AND id=?",(device_id,row[0])).fetchone()["seq"]
                if row[2]=="device.location" and not duplicate:
                    con.execute("DELETE FROM events WHERE device_id=? AND kind='device.location' AND seq<>?",(device_id,seq))
                results.append(event_receipt(row[0],seq,"duplicate" if duplicate else "stored"))
                if not duplicate and row[2]=="sms.received":
                    notifications.append((row[0],bool(row[6]),row[3]))
            for event_id,has_otp,occurred in notifications:
                queue_sms_notification(con,event_id,device_id,
                    d["name"] if d else "SIM Node",has_otp,occurred)
            con.execute("UPDATE devices SET last_seen_at=? WHERE id=?",(received,device_id))
        if any(not x.get("duplicate") and not x.get("suppressed") for x in results):signal_stream()
        self.send_json(200,{"accepted":True,"results":results})

    def get_events_by_time(self,q:dict[str,list[str]],limit:int,device:str,kind:str) -> None:
        try:
            bt=int(q.get("beforeTime",["0"])[0]);bs=int(q.get("beforeSeq",["0"])[0])
            if bt<0 or bs<0 or bool(bt)!=bool(bs):raise ValueError()
        except (ValueError,TypeError):
            self.send_error_json(400,"invalid_query","Invalid time pagination cursor");return
        where=["1=1"];args:list[Any]=[]
        if bt:
            where.append("(occurred_at<? OR (occurred_at=? AND seq<?))");args.extend([bt,bt,bs])
        if device:where.append("device_id=?");args.append(device)
        if kind:where.append("kind=?");args.append(kind)
        if q.get("scope",[""])[0]=="sms":where.append("kind LIKE ?");args.append("sms.%")
        args.append(limit+1)
        with open_db() as con:
            rows=con.execute(f"SELECT * FROM events WHERE {' AND '.join(where)} ORDER BY occurred_at DESC, seq DESC LIMIT ?",args).fetchall()
        has_more=len(rows)>limit;rows=rows[:limit]
        events=[{"seq":r["seq"],"eventId":r["id"],"deviceId":r["device_id"],"kind":r["kind"],"occurredAt":r["occurred_at"],"receivedAt":r["received_at"],"subscriptionId":r["subscription_id"],"hasOtp":bool(r["has_otp"]),"metadata":safe_json_loads(r["metadata_json"],{}),"ciphertext":safe_json_loads(r["ciphertext_json"],{})} for r in rows]
        last=rows[-1] if rows else None
        self.send_json(200,{"events":events,"hasMore":has_more,"nextBeforeTime":last["occurred_at"] if last else None,"nextBeforeSeq":last["seq"] if last else None})

    def get_events(self,q:dict[str,list[str]]) -> None:
        if q.get("scope",[""])[0] not in {"","sms"}:
            self.send_error_json(400,"invalid_scope","Unsupported event scope"); return
        try:
            since=max(0,int(q.get("since",["0"])[0])); limit=max(1,min(int(q.get("limit",["200"])[0]),1000))
        except ValueError:
            self.send_error_json(400,"invalid_query","since/limit must be integers"); return
        device=q.get("device",[""])[0]; kind=q.get("kind",[""])[0]
        if q.get("order",[""])[0]=="occurred":
            self.get_events_by_time(q,limit,device,kind);return
        latest=q.get("latest",["0"])[0]=="1"
        try: before=max(0,int(q.get("before",["0"])[0]))
        except ValueError:
            self.send_error_json(400,"invalid_query","before must be a sequence number");return
        if latest and before:
            self.send_error_json(400,"invalid_query","latest and before cannot both be set");return
        where=["seq<?" if before else "seq>?" ]; args:list[Any]=[before if before else since]
        if device: where.append("device_id=?"); args.append(device)
        if kind: where.append("kind=?"); args.append(kind)
        if q.get("scope",[""])[0]=="sms":where.append("kind LIKE ?");args.append("sms.%")
        args.append(limit)
        with open_db() as con:
            rows=con.execute(f"SELECT * FROM events WHERE {' AND '.join(where)} ORDER BY seq {'DESC' if latest or before else 'ASC'} LIMIT ?",args).fetchall()
        if latest or before:
            rows=list(reversed(rows))
        events=[{"seq":r["seq"],"eventId":r["id"],"deviceId":r["device_id"],"kind":r["kind"],"occurredAt":r["occurred_at"],"receivedAt":r["received_at"],"subscriptionId":r["subscription_id"],"hasOtp":bool(r["has_otp"]),"metadata":safe_json_loads(r["metadata_json"],{}),"ciphertext":safe_json_loads(r["ciphertext_json"],{})} for r in rows]
        self.send_json(200,{"events":events,"nextSince":events[-1]["seq"] if events else since})

    def put_device_state(self,device_id:str,body:dict[str,Any]) -> None:
        state=sanitize_state(body)
        code=state.get("appVersionCode")
        if type(code) is not int or not (0<code<2**31):
            state.pop("appVersionCode",None)
        version=str(state.get("appVersion") or "")[:40]
        ts=now()
        if version:state["versionReportedAt"]=ts
        raw=json.dumps(state,ensure_ascii=False,separators=(",",":"))
        if len(raw)>200_000:
            self.send_error_json(413,"state_too_large","State exceeds 200 KB"); return
        node_type=normalize_node_type(state.get("nodeType","android"))
        capabilities=normalize_capabilities(state.get("capabilities",[]))
        active_key=str(state.get("cryptoKeyId") or "")[:80]
        with open_db() as con:
            con.execute("INSERT INTO device_state(device_id,state_json,updated_at) VALUES(?,?,?) ON CONFLICT(device_id) DO UPDATE SET state_json=excluded.state_json,updated_at=excluded.updated_at",(device_id,raw,ts))
            # Inventory and the version shown in the device list are committed atomically.
            if version:
                con.execute("UPDATE devices SET app_version=?,os_version=COALESCE(NULLIF(?,''),os_version) WHERE id=?",
                            (version,str(state.get("androidVersion") or "")[:40],device_id))
            row=con.execute("SELECT pending_key_id,pending_wrapped_key_json FROM devices WHERE id=?",(device_id,)).fetchone()
            if row and active_key and row["pending_key_id"]==active_key:
                try:
                    pending_ops=con.execute("SELECT id FROM operations WHERE type='node_key.rotate' AND subject_kind='device' AND subject_id=? AND state IN ('queued','dispatched','submitted') ORDER BY updated_at DESC LIMIT 1",(device_id,)).fetchall()
                    for pending_op in pending_ops:
                        operations.transition_operation(con,pending_op["id"],state="succeeded",
                            evidence={"keyId":active_key},now_ts=ts,
                            retain_until=ts+OPERATION_RETENTION_DAYS*86400)
                except (sqlite3.OperationalError,KeyError):
                    pass
                current=con.execute("SELECT key_id,wrapped_key_json FROM devices WHERE id=?",(device_id,)).fetchone()
                if current and current["key_id"] and current["key_id"]!=active_key and validate_cipher(safe_json_loads(current["wrapped_key_json"],{})):
                    con.execute("INSERT OR IGNORE INTO device_key_history(device_id,key_id,wrapped_key_json,archived_at) VALUES(?,?,?,?)",
                                (device_id,current["key_id"],current["wrapped_key_json"],ts))
                con.execute(
                    "UPDATE devices SET last_seen_at=?,node_type=?,capabilities_json=?,key_id=pending_key_id,wrapped_key_json=pending_wrapped_key_json,pending_key_id='',pending_wrapped_key_json='{}' WHERE id=?",
                    (ts,node_type,json.dumps(capabilities,separators=(",",":")),device_id),
                )
            else:
                con.execute("UPDATE devices SET last_seen_at=?,node_type=?,capabilities_json=? WHERE id=?",(ts,node_type,json.dumps(capabilities,separators=(",",":")),device_id))

            for item in state.get("subscriptions",[]):
                sub_id=str(item.get("subscriptionId",""))
                if not sub_id: continue
                sid=str(uuid.uuid5(uuid.NAMESPACE_URL,f"simhub:{device_id}:{sub_id}"))
                con.execute(
                    """INSERT INTO subscriptions(id,device_id,android_sub_id,slot_index,carrier_name,display_name,is_embedded,state_json,first_seen_at,last_seen_at)
                       VALUES(?,?,?,?,?,?,?,?,?,?)
                       ON CONFLICT(device_id,android_sub_id) DO UPDATE SET slot_index=excluded.slot_index,carrier_name=excluded.carrier_name,display_name=excluded.display_name,is_embedded=excluded.is_embedded,state_json=excluded.state_json,last_seen_at=excluded.last_seen_at""",
                    (sid,device_id,sub_id,int(item.get("slotIndex",-1)),str(item.get("carrierName",""))[:120],str(item.get("displayName",""))[:120],1 if item.get("isEmbedded") else 0,json.dumps(item,separators=(",",":")),ts,ts),
                )

            channels=state.get("channels",[])
            if not channels and state.get("subscriptions"):
                channels=[{
                    "id":str(x.get("channelId") or uuid.uuid5(uuid.NAMESPACE_URL,f"simhub:{device_id}:{x.get('subscriptionId','')}")),
                    "localId":str(x.get("subscriptionId","")),
                    "kind":"android-sim",
                    "revision":int(x.get("channelRevision",1) or 1),
                    **x,
                } for x in state["subscriptions"]]
            for item in channels:
                cid=str(item.get("id",""))[:160]
                if not cid: continue
                con.execute(
                    """INSERT INTO channels(id,device_id,local_id,kind,revision,slot_index,carrier_name,display_name,state_json,first_seen_at,last_seen_at)
                       VALUES(?,?,?,?,?,?,?,?,?,?,?)
                       ON CONFLICT(device_id,id) DO UPDATE SET local_id=excluded.local_id,kind=excluded.kind,revision=excluded.revision,slot_index=excluded.slot_index,carrier_name=excluded.carrier_name,display_name=excluded.display_name,state_json=excluded.state_json,last_seen_at=excluded.last_seen_at""",
                    (cid,device_id,str(item.get("localId",""))[:120],str(item.get("kind","sim"))[:40],max(1,int(item.get("revision",1) or 1)),int(item.get("slotIndex") if item.get("slotIndex") is not None else -1),str(item.get("carrierName",""))[:120],str(item.get("displayName",""))[:120],json.dumps(item,separators=(",",":")),ts,ts),
                )
        signal_stream()
        self.send_json(200,{"ok":True,"updatedAt":ts})

    def get_device_state(self,device_id:str) -> None:
        with open_db() as con:
            r=con.execute("SELECT state_json,updated_at FROM device_state WHERE device_id=?",(device_id,)).fetchone()
        self.send_json(200,{"state":safe_json_loads(r["state_json"],{}) if r else None,"updatedAt":r["updated_at"] if r else None})

    def create_command(self,device_id:str,body:dict[str,Any]) -> None:
        ctype=str(body.get("type",""))
        if ctype.startswith(PHONE_COMMAND_PREFIXES) or ctype not in ALLOWED_COMMANDS:
            self.send_error_json(400,"command_not_allowed","Only SIM/SMS/device commands are supported; phone/call commands are intentionally disabled"); return
        if ctype == "ota.install":
            with open_db() as con:
                row=con.execute("""SELECT d.app_version,s.state_json FROM devices d
                    LEFT JOIN device_state s ON s.device_id=d.id WHERE d.id=?""",
                    (device_id,)).fetchone()
            state=safe_json_loads(row["state_json"],{}) if row and row["state_json"] else {}
            if not row or not remote_ota_capable(row["app_version"],state):
                self.send_error_json(409,"ota_not_enabled",
                    "Device has not reported Android 16+ eligibility and local remote OTA consent"); return
        cipher=body.get("ciphertext")
        if not validate_cipher(cipher):
            self.send_error_json(400,"invalid_ciphertext","Valid AES-GCM ciphertext envelope required"); return
        cid=str(body.get("commandId") or uuid.uuid4()); idem=str(body.get("idempotencyKey") or cid)
        op_ok,requested_op=operation_id_from_request(self, body)
        if not op_ok:return
        if requested_op and requested_op!=cid:
            self.send_error_json(409,"operation_conflict","operationId must equal commandId for command-backed operations");return
        if len(cid)>160 or len(idem)>160:
            self.send_error_json(400,"invalid_id","Command IDs too long"); return
        ts=now()
        try: created=int(body.get("createdAt",ts)); exp=int(body.get("expiresAt") or (ts+COMMAND_TTL))
        except Exception:
            self.send_error_json(400,"invalid_time","createdAt/expiresAt must be integers"); return
        if abs(created-ts)>300:
            self.send_error_json(400,"invalid_created_at","Command createdAt must be close to server time"); return
        if exp<=ts or exp>ts+86400:
            self.send_error_json(400,"invalid_expiry","Command expiry must be in the next 24h"); return
        with open_db() as con:
            con.execute("BEGIN IMMEDIATE")
            d=con.execute("SELECT id,revoked_at,reset_requested_at FROM devices WHERE id=?",(device_id,)).fetchone()
            if not d or d["revoked_at"] or d["reset_requested_at"]:
                self.send_error_json(404,"device_not_found","Active device not found"); return
            if ctype=="ota.install":
                state_row=con.execute("SELECT d.app_version,s.state_json FROM devices d LEFT JOIN device_state s ON s.device_id=d.id WHERE d.id=?",(device_id,)).fetchone()
                ota_state=safe_json_loads(state_row["state_json"],{}) if state_row and state_row["state_json"] else {}
                if not state_row or not remote_ota_capable(state_row["app_version"],ota_state):
                    self.send_error_json(409,"ota_not_enabled","Device has not reported Android 16+ eligibility and local remote OTA consent"); return
                existing_identity=con.execute("SELECT 1 FROM commands WHERE device_id=? AND (id=? OR idempotency_key=?)",(device_id,cid,idem)).fetchone() or con.execute("SELECT 1 FROM command_tombstones WHERE device_id=? AND (id=? OR idempotency_key=?)",(device_id,cid,idem)).fetchone()
                if not existing_identity:
                    active=con.execute("SELECT id FROM commands WHERE device_id=? AND type='ota.install' AND state IN ('queued','dispatched','submitted') ORDER BY seq DESC LIMIT 1",(device_id,)).fetchone()
                    if active:
                        self.send_error_json(409,"ota_install_active","An OTA install command is already active"); return
            if ctype=="ota.cancel":
                existing_identity=con.execute("SELECT 1 FROM commands WHERE device_id=? AND (id=? OR idempotency_key=?)",(device_id,cid,idem)).fetchone() or con.execute("SELECT 1 FROM command_tombstones WHERE device_id=? AND (id=? OR idempotency_key=?)",(device_id,cid,idem)).fetchone()
                if not existing_identity:
                    active=con.execute("SELECT id FROM commands WHERE device_id=? AND type='ota.install' AND state IN ('queued','dispatched','submitted') ORDER BY seq DESC LIMIT 1",(device_id,)).fetchone()
                    if not active:
                        self.send_error_json(409,"no_active_ota","No active OTA install to cancel"); return
            if con.execute("SELECT 1 FROM operations WHERE id=?",(cid,)).fetchone():
                self.send_error_json(409,"operation_conflict","command identity conflicts with an operationId");return
            erased=con.execute("""SELECT id,device_id,command_seq,state,purged_at
                FROM command_tombstones WHERE id=? OR (device_id=? AND idempotency_key=?)""",
                (cid,device_id,idem)).fetchall()
            if erased:
                if len(erased)!=1 or erased[0]["device_id"]!=device_id:
                    self.send_error_json(409,"command_conflict","Command identity conflict");return
                r=erased[0]
                # accepted refers to the original acceptance, as for any
                # duplicate. No new command or content is written here.
                self.send_json(200,{"accepted":True,"duplicate":True,"purged":True,"enqueued":False,
                    "commandId":r["id"],"serverSequence":r["command_seq"],"state":r["state"],
                    "purgedAt":r["purged_at"]});return
            try:
                cur=con.execute("INSERT INTO commands(id,device_id,type,created_at,expires_at,idempotency_key,ciphertext_json) VALUES(?,?,?,?,?,?,?)",(cid,device_id,ctype,created,exp,idem,json.dumps(cipher,separators=(",",":"))))
                seq=cur.lastrowid
            except sqlite3.IntegrityError:
                r=con.execute("SELECT seq,id,state FROM commands WHERE device_id=? AND idempotency_key=?",(device_id,idem)).fetchone()
                if not r:
                    self.send_error_json(409,"command_conflict","Command identity conflict"); return
                self.send_json(200,{"accepted":True,"duplicate":True,"commandId":r["id"],"serverSequence":r["seq"],"state":r["state"]}); return
        audit("command.create",f"{device_id}:{ctype}","ok",self.ip)
        push_tickle_async(device_id,"command_available"); signal_stream()
        self.send_json(201,{"accepted":True,"commandId":cid,"serverSequence":seq,"state":"queued"})

    def get_pending_commands(self,device_id:str,q:dict[str,list[str]]) -> None:
        # A bounded long-poll lets an active foreground Android relay wake on
        # new commands without 5-second HTTP polling or a permanent WebSocket.
        try: wait=max(0,min(int(q.get("wait",["0"])[0]),15))
        except ValueError: wait=0
        if wait:
            # Snapshot the event generation BEFORE querying the durable queue.
            # A change between query and wait is observed and never loses a wakeup.
            with _stream_condition:
                initial=_stream_epoch
            with open_db() as con:
                pending=con.execute("SELECT 1 FROM commands WHERE device_id=? AND state IN ('queued','dispatched') AND expires_at>? LIMIT 1",(device_id,now())).fetchone()
            if not pending:
                with _stream_condition:
                    _stream_condition.wait_for(lambda:_stream_epoch!=initial,timeout=wait)
        ts=now()
        try: limit=max(1,min(int(q.get("limit",["50"])[0]),200))
        except ValueError: limit=50
        with open_db() as con:
            # Linearize credential/lifecycle validation with dequeue. A revoke,
            # reset or token commit during the wait cannot leak a new command.
            con.execute("BEGIN IMMEDIATE")
            lifecycle=con.execute("SELECT token_hash,reset_requested_at,revoked_at FROM devices WHERE id=?",(device_id,)).fetchone()
            auth=self.headers.get("Authorization","")
            if (not auth.startswith("Device ") or not TOKEN_RE.fullmatch(auth[7:]) or
                    not device_credential_matches(lifecycle,sha256_text(auth[7:]))):
                self.send_error_json(401,"unauthorized","Device credentials not recognized");return
            if lifecycle["reset_requested_at"] or lifecycle["revoked_at"]:
                self.send_error_json(409,"device_reset_pending","Only a reset acknowledgement is allowed");return
            expire_commands(con,ts,device_id)
            rows=con.execute("SELECT * FROM commands WHERE device_id=? AND state IN ('queued','dispatched') AND expires_at>? ORDER BY seq ASC LIMIT ?",(device_id,ts,limit)).fetchall()
            ids=[r["id"] for r in rows]
            if ids:
                con.executemany("UPDATE commands SET state='dispatched' WHERE id=? AND state='queued'",[(i,) for i in ids])
            con.execute("UPDATE devices SET last_seen_at=? WHERE id=?",(ts,device_id))
        out=[{"seq":r["seq"],"commandId":r["id"],"type":r["type"],"createdAt":r["created_at"],"expiresAt":r["expires_at"],"idempotencyKey":r["idempotency_key"],"ciphertext":safe_json_loads(r["ciphertext_json"],{})} for r in rows]
        self.send_json(200,{"commands":out,"serverTime":ts})

    def ack_command(self,device_id:str,command_id:str,body:dict[str,Any]) -> None:
        state=str(body.get("state",""))
        allowed={"submitted","sent","delivered","succeeded","failed","rejected","expired","outcome_unknown"}
        if state not in allowed:
            self.send_error_json(400,"invalid_state","Invalid command state"); return
        result=body.get("result",{})
        if not isinstance(result,dict): result={}
        # Positive allowlist: a compromised node must not smuggle SMS text into
        # command status/audit metadata via arbitrary result keys.
        safe_result_keys={"reason","queued","scanned","submitted","subscriptionId","status","enabled","refreshed","rotated","keyId","checked","duplicate","targetVersion","uploaded","encrypted","sampledAt","requestId"}
        result={k:(v[:120] if isinstance(v,str) else v) for k,v in result.items()
                if k in safe_result_keys and isinstance(v,(str,int,float,bool,type(None)))}
        # An authenticated late ACK can resolve an uncertain dispatch, including
        # records marked expired by older Relays. Other terminal ACKs remain immutable.
        successors={
            "queued":{"submitted","sent","delivered","succeeded","failed","rejected","expired","outcome_unknown"},
            "dispatched":{"submitted","sent","delivered","succeeded","failed","rejected","expired","outcome_unknown"},
            "outcome_unknown":{"submitted","sent","delivered","succeeded","failed","rejected","expired"},
            "expired":{"submitted","sent","delivered","succeeded","failed","rejected"},
            "submitted":{"sent","delivered","succeeded","failed","outcome_unknown"},
            "sent":{"delivered","failed"},
        }
        with open_db() as con:
            # Acquire the SQLite write lock before reading the predecessor. A
            # concurrent later ACK can then advance the committed state instead
            # of losing its CAS while still being reported as successful.
            con.execute("BEGIN IMMEDIATE")
            row=con.execute("SELECT state,ack_at FROM commands WHERE id=? AND device_id=?",(command_id,device_id)).fetchone()
            purged=False
            if not row:
                row=con.execute("SELECT state,ack_at FROM command_tombstones WHERE id=? AND device_id=?",(command_id,device_id)).fetchone()
                purged=row is not None
            if not row:
                self.send_error_json(404,"command_not_found","Command not found"); return
            current=row["state"]
            next_states=successors.get(current,set())
            if purged and current=="expired":
                # Preserve an already final purged disposition. Unlike live
                # legacy records, no deleted history can establish otherwise.
                next_states=set()
            if state==current:
                receipt={"ok":True,"duplicate":True,"currentState":current,"ackAt":row["ack_at"]}
                updated=0
            elif state not in next_states:
                receipt={"ok":True,"ignored":True,"currentState":current,"ackAt":row["ack_at"]}
                updated=0
            else:
                stamp=now()
                if purged:
                    # Retire an authenticated late receipt without recreating
                    # SMS history or persisting even allowlisted result text.
                    updated=con.execute("UPDATE command_tombstones SET state=?,ack_at=? WHERE id=? AND device_id=? AND state=?",
                        (state,stamp,command_id,device_id,current)).rowcount
                else:
                    updated=con.execute(
                        "UPDATE commands SET state=?,ack_at=?,result_json=? WHERE id=? AND device_id=? AND state=?",
                        (state,stamp,json.dumps(result,separators=(",",":")),command_id,device_id,current)).rowcount
                if updated!=1:
                    raise RuntimeError("Command acknowledgement was not persisted")
                sync_node_key_operation(con, command_id, state, stamp,
                                        str(result.get("reason") or ""))
                receipt={"ok":True,"currentState":state,"ackAt":stamp}
            if purged:receipt["purged"]=True
        if updated:signal_stream()
        self.send_json(200,receipt)

    def get_command_status(self,device_id:str,command_id:str) -> None:
        """Exact-ID reconciliation; never return ciphertext or require an active node."""
        with open_db() as con:
            expire_commands(con,now(),device_id)
            row=con.execute("SELECT id,device_id,type,created_at,expires_at,ack_at,state,result_json FROM commands WHERE device_id=? AND id=?",(device_id,command_id)).fetchone()
            purged=False
            if row is None:
                row=con.execute("SELECT id,device_id,type,created_at,expires_at,ack_at,state,purged_at FROM command_tombstones WHERE device_id=? AND id=?",(device_id,command_id)).fetchone()
                purged=row is not None
        if row is None:
            self.send_error_json(404,"command_not_found","Command not found");return
        command={"commandId":row["id"],"deviceId":row["device_id"],"type":row["type"],
            "createdAt":row["created_at"],"expiresAt":row["expires_at"],"ackAt":row["ack_at"],
            "state":row["state"],"result":{"reason":"sms_history_purged","purged":True} if purged else safe_json_loads(row["result_json"],{})}
        if purged:command.update({"purged":True,"purgedAt":row["purged_at"]})
        self.send_json(200,{"command":command})

    def get_recent_commands(self,q:dict[str,list[str]]) -> None:
        """Safe controller progress read: state/result metadata, never ciphertext."""
        try: limit=max(1,min(int(q.get("limit",["20"])[0]),50))
        except ValueError: limit=20
        ts=now()
        with open_db() as con:
            # Never call a dispatched command unexecuted: its ACK may be delayed.
            expire_commands(con,ts)
            rows=con.execute("SELECT id,device_id,type,created_at,expires_at,ack_at,state,result_json FROM commands ORDER BY seq DESC LIMIT ?",(limit,)).fetchall()
        self.send_json(200,{"commands":[{"commandId":r["id"],"deviceId":r["device_id"],"type":r["type"],"createdAt":r["created_at"],"expiresAt":r["expires_at"],"ackAt":r["ack_at"],"state":r["state"],"result":safe_json_loads(r["result_json"],{})} for r in rows]})

    def get_audit(self,q:dict[str,list[str]]) -> None:
        try: limit=max(1,min(int(q.get("limit",["200"])[0]),1000))
        except ValueError: limit=200
        with open_db() as con:
            rows=con.execute("SELECT * FROM audit ORDER BY seq DESC LIMIT ?",(limit,)).fetchall()
        self.send_json(200,{"audit":[dict(r) for r in rows]})

    def get_metrics(self) -> None:
        ts=now()
        with open_db() as con:
            devices=con.execute("SELECT COUNT(*) c FROM devices WHERE revoked_at IS NULL").fetchone()["c"]
            presence=con.execute("""SELECT d.last_seen_at,d.node_type,s.state_json FROM devices d
                LEFT JOIN device_state s ON s.device_id=d.id
                WHERE d.revoked_at IS NULL AND d.reset_requested_at=0""").fetchall()
            online=sum(1 for row in presence if row["last_seen_at"] and
                ts-row["last_seen_at"]<=self.device_offline_threshold(
                    safe_json_loads(row["state_json"],{}) if row["state_json"] else {},row["node_type"]))
            pending=con.execute("SELECT COUNT(*) c FROM commands WHERE state IN ('queued','dispatched')").fetchone()["c"]
            events24=con.execute("SELECT COUNT(*) c FROM events WHERE received_at>=?",(ts-86400,)).fetchone()["c"]
            oldest=con.execute("SELECT MIN(created_at) v FROM commands WHERE state IN ('queued','dispatched')").fetchone()["v"]
            pool_rotation_required=shared_pool.rotation_required(con)
        with self.server._stats_lock:
            active=self.server.active_connections
            rejected=self.server.rejected_connections
        with _db_busy_lock:
            busy=_db_busy_errors
        self.send_json(200,{"devices":devices,"onlineDevices":online,"pendingCommands":pending,
            "events24h":events24,"oldestPendingCommandSeconds":(ts-oldest) if oldest else 0,
            "httpConnectionsActive":active,"httpConnectionsLimit":MAX_HTTP_CONNECTIONS,
            "httpConnectionsRejected":rejected,"sqliteBusyErrors":busy,
            "poolRotationRequired":pool_rotation_required})

    def stream_events(self) -> None:
        global _stream_epoch
        session_key=sha256_text(_cookie_session(self.headers) or self.ip)
        with _sse_lock:
            if _sse_clients.get(session_key,0) >= MAX_SSE_PER_SESSION:
                self.send_error_json(429,"sse_limit","Too many live streams"); return
            _sse_clients[session_key]=_sse_clients.get(session_key,0)+1
        self.send_response(200)
        self.send_header("Content-Type","text/event-stream; charset=utf-8")
        self.send_header("Cache-Control","no-cache")
        self.send_header("Connection","keep-alive")
        self.send_header("X-Accel-Buffering","no")
        self.security_headers()
        self.end_headers()
        deadline=time.monotonic()+55
        last=-1
        try:
            while time.monotonic()<deadline:
                with _stream_condition:
                    epoch=_stream_epoch
                    if epoch==last:
                        _stream_condition.wait(timeout=15)
                        epoch=_stream_epoch
                if epoch!=last:
                    payload=json.dumps({"epoch":epoch,"time":now()},separators=(",",":"))
                    self.wfile.write(f"event: change\ndata: {payload}\n\n".encode())
                    last=epoch
                else:
                    self.wfile.write(b": ping\n\n")
                self.wfile.flush()
        except (BrokenPipeError,ConnectionResetError,TimeoutError,OSError):
            return
        finally:
            with _sse_lock:
                remaining = _sse_clients.get(session_key,1)-1
                if remaining: _sse_clients[session_key]=remaining
                else: _sse_clients.pop(session_key,None)

    def get_ota(self) -> None:
        try:
            # Explicit local OTA metadata remains a supported self-hosted override,
            # but it must satisfy the same channel/package/digest contract.
            if OTA_FILE.exists():
                data=json.loads(OTA_FILE.read_text("utf-8"))
                if not isinstance(data,dict): raise ValueError("Invalid OTA metadata")
                allowed={"versionName","versionCode","url","sha256","notes","packageName"}
                required={"versionName","versionCode","url","sha256","packageName"}
                if not required.issubset(data): raise ValueError("Incomplete OTA metadata")
                name=str(data.get("versionName","")); code=data.get("versionCode")
                url=str(data.get("url","")); raw_checksum=str(data.get("sha256",""))
                notes=data.get("notes","")
                if not isinstance(notes,str) or len(notes)>1000: raise ValueError("Invalid OTA notes")
                expected_package="com.blackkcold.simhub.dev" if RELEASE_CHANNEL=="dev" else "com.blackkcold.simhub"
                if data.get("packageName")!=expected_package:
                    raise ValueError("OTA package does not match release channel")
                if (not update_bridge.CHANNEL_VERSION.fullmatch(name)
                        or type(code) is not int or code<=0
                        or not url.startswith("https://")
                        or not re.fullmatch(r"[0-9a-fA-F]{64}",raw_checksum)):
                    raise ValueError("Invalid OTA metadata")
                # Extra legacy metadata fields are ignored rather than returned;
                # only the validated allowlist crosses the API boundary.
                safe={k:data[k] for k in allowed if k in data}
                safe["sha256"]=raw_checksum.lower()
                self.send_json(200,{"available":True,**safe});return
            self.send_json(200,update_bridge.android_ota())
        except Exception as error:
            logging.warning("OTA lookup failed: %s",type(error).__name__)
            self.send_error_json(503,"ota_unavailable","Update metadata temporarily unavailable")

    def serve_static(self,path:str) -> None:
        rel="index.html" if path in ("","/") else path.lstrip("/").split("?",1)[0]
        # Reject any traversal/ambiguous path even though the file inventory also
        # prevents arbitrary access. Never concatenate rel into a filesystem path.
        if not rel or any(part in ("", ".", "..") for part in rel.split("/")):
            self.send_error(404); return
        # The public icon URL stays stable; Dev receives its own inventoried SVG.
        key = "icon-dev.svg" if RELEASE_CHANNEL=="dev" and rel=="icon.svg" else rel
        candidate=WEB_STATIC_ASSETS.get(key)
        if candidate is None:
            if "." in rel.rsplit("/",1)[-1]:
                self.send_error(404); return
            candidate=WEB_STATIC_ASSETS.get("index.html")
        if candidate is None:
            self.send_error(404); return
        try:
            if rel=="manifest.webmanifest" and RELEASE_CHANNEL=="dev":
                manifest=json.loads(candidate.read_text("utf-8"))
                manifest.update({"name":"SIM Hub Dev","short_name":"SIM Hub Dev",
                                 "id":"/simhub-dev","theme_color":"#E87936"})
                data=json.dumps(manifest,ensure_ascii=False,separators=(",",":")).encode("utf-8")
            else:
                data=candidate.read_bytes()
        except OSError:
            self.send_error(404); return
        # Header values are code-owned constants, independent of request bytes.
        ctype=WEB_MIME_TYPES.get(candidate.suffix.lower(),"application/octet-stream")
        self.send_response(200)
        self.send_header("Content-Type",ctype+("; charset=utf-8" if ctype.startswith("text/") or ctype in {"application/javascript","application/json","application/manifest+json"} else ""))
        self.send_header("Content-Length",str(len(data)))
        self.send_header("Cache-Control","no-cache" if rel in {"sw.js","manifest.webmanifest"} else "no-store")
        self.security_headers(); self.end_headers(); self.wfile.write(data)


def load_deployment_timestamp() -> str:
    """Pin the date this relay version first started against the persistent data volume."""
    if DEPLOYED_AT:
        return DEPLOYED_AT
    path=DB_PATH.parent / "deployment.json"
    try:
        if path.exists():
            cached=json.loads(path.read_text("utf-8"))
            if cached.get("version")==APP_VERSION and isinstance(cached.get("deployedAt"),str):
                return cached["deployedAt"]
        value=time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime(SERVER_STARTED_AT))
        temporary=path.with_suffix(".tmp")
        temporary.write_text(json.dumps({"version":APP_VERSION,"deployedAt":value}),encoding="utf-8")
        temporary.replace(path)
        return value
    except (OSError,ValueError,TypeError):
        return time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime(SERVER_STARTED_AT))


def main() -> None:
    if not re.fullmatch(r"[A-Za-z0-9_.-]{2,64}", ADMIN_USERNAME):
        raise SystemExit("SIMHUB_ADMIN_USERNAME must contain 2-64 safe characters")
    if len(ADMIN_TOKEN)<32 or ADMIN_TOKEN.startswith("change-me"):
        raise SystemExit("SIMHUB_ADMIN_TOKEN must be set to a strong >=32 character random token")
    if REQUIRE_TOTP and not TOTP_SECRET:
        raise SystemExit("SIMHUB_REQUIRE_TOTP is enabled but SIMHUB_TOTP_SECRET is empty")
    if not TOTP_SECRET:
        log.warning("TOTP is disabled; enable SIMHUB_REQUIRE_TOTP=true and configure SIMHUB_TOTP_SECRET for internet-facing deployments")
    if TOTP_SECRET:
        try:
            padded=TOTP_SECRET.upper()+"="*((8-len(TOTP_SECRET)%8)%8)
            base64.b32decode(padded,casefold=True)
        except Exception as exc:
            raise SystemExit("SIMHUB_TOTP_SECRET must be valid Base32") from exc
    init_db()
    global DEPLOYED_AT
    DEPLOYED_AT=load_deployment_timestamp()
    threading.Thread(target=maintenance_loop,name="simhub-maintenance",daemon=True).start()
    threading.Thread(target=notification_loop,name="simhub-notification-outbox",daemon=True).start()
    if SEPARATE_SURFACES and (not MANAGEMENT_ORIGIN.startswith("https://") or not PUBLIC_BASE_URL.startswith("https://") or MANAGEMENT_ORIGIN == PUBLIC_BASE_URL):
        raise SystemExit("Separated origins require distinct HTTPS management and node URLs")
    server=BoundedHTTPServer((BIND,PORT),SimHubHandler)
    log.info("SIM Hub relay %s listening on %s:%s, db=%s",APP_VERSION,BIND,PORT,DB_PATH)
    try: server.serve_forever()
    except KeyboardInterrupt: pass
    finally: server.server_close()


if __name__=="__main__":
    main()
