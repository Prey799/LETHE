#!/usr/bin/env python3
"""Loopback-only, unprivileged activation API. Never executes server commands."""
import argparse
import ipaddress
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import socket
from socketserver import ThreadingMixIn
import threading

from access_core import AccessError, Store


class BoundedServer(ThreadingMixIn, HTTPServer):
    daemon_threads = True
    request_queue_size = 32
    allow_reuse_address = True

    def __init__(self, address, handler, store):
        self.store = store
        self.slots = threading.BoundedSemaphore(16)
        super().__init__(address, handler)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()

    def handle_error(self, request, client_address):
        # Request bodies and profile data must never reach journalctl traceback logs.
        pass


class Handler(BaseHTTPRequestHandler):
    server_version = "LETHE"
    sys_version = ""
    protocol_version = "HTTP/1.0"

    def setup(self):
        self.request.settimeout(8)
        super().setup()

    def log_message(self, format, *args):
        pass

    def send_json(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Connection", "close")
        if status == 429:
            self.send_header("Retry-After", "900")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def do_GET(self):
        if self.path == "/lethe-access/v1/health":
            self.send_json(200, {"status": "ok", "service": "lethe-access", "version": 1})
        else:
            self.send_json(404, {"status": "not_found"})

    def do_POST(self):
        try:
            if self.path not in ("/lethe-access/v1/activate", "/lethe-access/v1/status"):
                raise AccessError("not_found", 404)
            if self.headers.get("Transfer-Encoding") or len(self.headers.get_all("Content-Length", [])) != 1:
                raise AccessError()
            length = int(self.headers.get("Content-Length", "0"))
            if not 1 <= length <= 4096:
                raise AccessError("invalid", 413)
            if self.headers.get_content_type() != "application/json":
                raise AccessError("invalid", 415)
            # These headers are overwritten by the owned Caddy route, never trusted
            # from a direct public client. The listener is hard-bound to loopback.
            if self.headers.get("X-Lethe-Proto") != "https":
                raise AccessError("invalid", 403)
            ip = str(ipaddress.ip_address(self.headers.get("X-Lethe-Client-IP", "")))
            body = self.rfile.read(length)
            if len(body) != length:
                raise AccessError()
            request = json.loads(body.decode("utf-8"))
            if not isinstance(request, dict):
                raise AccessError()
            if self.path.endswith("/activate"):
                if set(request) != {"code", "deviceId"}:
                    raise AccessError()
                response = self.server.store.activate(request["code"], request["deviceId"], ip)
            else:
                if set(request) != {"accessId", "token", "deviceId"}:
                    raise AccessError()
                response = self.server.store.status(request["accessId"], request["token"], request["deviceId"], ip)
            self.send_json(200, response)
        except AccessError as error:
            self.send_json(error.http, {"status": error.status})
        except (ValueError, UnicodeError, json.JSONDecodeError):
            self.send_json(400, {"status": "invalid"})
        except (socket.timeout, TimeoutError):
            self.send_json(408, {"status": "timeout"})
        except Exception:
            self.send_json(503, {"status": "unavailable"})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--state", default="/var/lib/lethe-access/access.sqlite")
    parser.add_argument("--pepper", default="/etc/lethe-access/pepper")
    args = parser.parse_args()
    store = Store(args.state, Path(args.pepper).read_bytes())
    # The root installer creates the DB; do not silently create a new store.
    if not Path(args.state).is_file():
        raise SystemExit("Activation database is missing")
    BoundedServer(("127.0.0.1", 9284), Handler, store).serve_forever()


if __name__ == "__main__":
    main()
