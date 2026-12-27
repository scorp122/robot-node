#!/usr/bin/env python3
"""
ground_station.py - receiver and remote control for pixel_node.py (runs on the central computer)
=================================================================================================

    python ground_station.py                              # same as "listen" (e.g. VS Code's Run button)
    python ground_station.py listen                       # TCP on :5600, one window per phone
    python ground_station.py listen --token SECRET        # if the phone app has a token set
    python ground_station.py listen --http                # accept HTTP POSTs on :5600/ingest
    python ground_station.py listen --headless --save-dir frames --jsonl telemetry.jsonl
    python ground_station.py send 192.168.1.50 SWITCH_CAM_1 [PAUSE_DETECTION ...]
    python ground_station.py status 192.168.1.50

Window keys: 0-9 switch camera (Android app: 0 main, 1 front, 2 ultrawide, 3 telephoto),
             [ / ] zoom out / in, n next camera, p pause/resume detection, + / - FPS,
             s save snapshot, TAB select next phone, q or Esc quit.
Any mode: type a command (e.g. SWITCH_CAM_1) on stdin and press Enter.

Commands go to the phone that sent the stream (its IP plus the command port it announced),
or to --phone HOST[:PORT] if given. Use the same --token as the phone.

Requires Python 3.8+ with numpy and opencv-python (pip install numpy opencv-python).
"""
from __future__ import annotations

import argparse
import collections
import hmac
import json
import logging
import os
import re
import signal
import socket
import struct
import sys
import threading
import time
import urllib.error
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np

# Wire protocol (keep in sync with pixel_node.py)
MAGIC = b"PXN1"
PROTO_VERSION = 1
HEADER = struct.Struct("!4sBBHII")  # magic, version, flags, reserved, json_len, jpeg_len
FLAG_JSON_ZLIB = 0x01
MAX_JSON = 4 * 1024 * 1024
MAX_JPEG = 32 * 1024 * 1024
DEFAULT_CMD_PORT = 8765

log = logging.getLogger("ground_station")
# LAN traffic must not go through a corporate/system HTTP proxy
_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class ProtocolError(Exception):
    pass


# =============================================================================================
# Protocol + phone API
# =============================================================================================
def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray(n)
    view = memoryview(buf)
    pos = 0
    while pos < n:
        k = sock.recv_into(view[pos:], n - pos)
        if k == 0:
            raise ConnectionError("phone closed the connection")
        pos += k
    return bytes(buf)


def read_message(sock: socket.socket) -> Tuple[Dict[str, Any], bytes]:
    magic, version, flags, _, json_len, jpeg_len = HEADER.unpack(recv_exact(sock, HEADER.size))
    if magic != MAGIC:
        raise ProtocolError("bad magic %r (not a pixel_node stream?)" % magic)
    if version != PROTO_VERSION:
        raise ProtocolError("unsupported protocol version %d" % version)
    if json_len > MAX_JSON or jpeg_len > MAX_JPEG:
        raise ProtocolError("message too large (%d + %d bytes)" % (json_len, jpeg_len))
    body = recv_exact(sock, json_len)
    if flags & FLAG_JSON_ZLIB:
        body = zlib.decompress(body)
    meta = json.loads(body.decode("utf-8"))
    jpeg = recv_exact(sock, jpeg_len) if jpeg_len else b""
    return meta, jpeg


def parse_multipart(body: bytes, content_type: str) -> Dict[str, bytes]:
    m = re.search(r'boundary="?([^";]+)"?', content_type or "")
    if not m:
        raise ProtocolError("multipart body without boundary")
    delimiter = b"--" + m.group(1).encode("ascii")
    parts: Dict[str, bytes] = {}
    for chunk in body.split(delimiter)[1:]:
        if chunk.startswith(b"--"):
            break
        if chunk.startswith(b"\r\n"):
            chunk = chunk[2:]
        head, sep, data = chunk.partition(b"\r\n\r\n")
        if not sep:
            continue
        if data.endswith(b"\r\n"):
            data = data[:-2]
        name = re.search(rb'name="([^"]*)"', head)
        if name:
            parts[name.group(1).decode("utf-8", "replace")] = data
    return parts


def phone_request(host: str, port: int, path: str, token: str, data: Optional[bytes] = None,
                  timeout: float = 25.0) -> Dict[str, Any]:
    req = urllib.request.Request("http://%s:%d%s" % (host, port, path), data=data,
                                 method="POST" if data is not None else "GET")
    req.add_header("Content-Type", "text/plain; charset=utf-8")
    if token:
        req.add_header("X-Auth-Token", token)
    try:
        with _opener.open(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        try:
            return json.loads(exc.read().decode("utf-8"))
        except ValueError:
            return {"ok": False, "error": "HTTP %d %s" % (exc.code, exc.reason)}
    except (urllib.error.URLError, OSError, ValueError) as exc:
        return {"ok": False, "error": "cannot reach %s:%d (%s)" % (host, port, getattr(exc, "reason", exc))}


def send_command(host: str, port: int, cmd: str, token: str) -> Dict[str, Any]:
    return phone_request(host, port, "/cmd", token, data=cmd.encode("utf-8"))


def describe_result(cmd: str, res: Dict[str, Any]) -> str:
    if res.get("ok"):
        return "-> %s: ok - %s" % (cmd, res.get("message", ""))
    return "-> %s: FAILED - %s" % (cmd, res.get("message") or res.get("error") or res)


# =============================================================================================
# State
# =============================================================================================
class RateMeter:
    def __init__(self, window: float = 3.0) -> None:
        self.window = window
        self._events: collections.deque = collections.deque()
        self._total = 0.0
        self._start = time.monotonic()
        self._lock = threading.Lock()

    def tick(self, amount: float = 1.0) -> None:
        now = time.monotonic()
        with self._lock:
            self._events.append((now, amount))
            self._total += amount
            self._prune(now)

    def _prune(self, now: float) -> None:
        while self._events and self._events[0][0] < now - self.window:
            self._total -= self._events.popleft()[1]

    def rate(self) -> float:
        now = time.monotonic()
        with self._lock:
            self._prune(now)
            elapsed = min(self.window, now - self._start)
            return self._total / elapsed if elapsed > 0.05 else 0.0


class NodeState:
    """Latest frame and telemetry from one phone."""

    def __init__(self, node_id: str, peer_ip: str) -> None:
        self.node_id = node_id
        self.peer_ip = peer_ip
        self.cmd_port = DEFAULT_CMD_PORT
        self.cameras: Dict[str, str] = {}
        self.connected = False
        self.lock = threading.Lock()
        self.jpeg = b""
        self.meta: Dict[str, Any] = {}
        self.frames = 0
        self.lost = 0
        self.last_rx = 0.0
        self.rx = RateMeter()
        self.bytes = RateMeter()
        self._last_seq: Optional[int] = None

    def update(self, meta: Dict[str, Any], jpeg: bytes) -> None:
        with self.lock:
            seq = meta.get("seq")
            if isinstance(seq, int) and self._last_seq is not None and seq > self._last_seq + 1:
                self.lost += seq - self._last_seq - 1   # dropped by the phone's latest-only sender
            if isinstance(seq, int):
                self._last_seq = seq
            self.meta, self.jpeg = meta, jpeg
            self.frames += 1
            self.last_rx = time.time()
        self.rx.tick()
        self.bytes.tick(len(jpeg))

    def latest(self) -> Tuple[int, bytes, Dict[str, Any]]:
        with self.lock:
            return self.frames, self.jpeg, self.meta

    def summary(self) -> str:
        frames, jpeg, m = self.latest()
        if not frames:
            return "[%s] connected, waiting for frames" % self.node_id
        age = time.time() - self.last_rx
        dets = m.get("detections") or []
        det_txt = ", ".join("%s %.2f" % (d.get("label"), d.get("conf", 0)) for d in dets[:5])
        if len(dets) > 5:
            det_txt += ", +%d" % (len(dets) - 5)
        cam = "[%s] cam %s (%s" % (self.node_id, m.get("camera_index"), m.get("camera_name"))
        if isinstance(m.get("zoom"), (int, float)) and m.get("camera_name") != "front":
            cam += " %gx" % m["zoom"]
        if m.get("lens") and not str(m.get("lens")).startswith(str(m.get("camera_name"))):
            cam += ", lens: %s" % m["lens"]   # the physical lens the phone's camera actually picked
        parts = [cam + ")", "%.1f fps %.2f Mbit/s" % (self.rx.rate(), self.bytes.rate() * 8 / 1e6)]
        if m.get("detection_enabled"):
            ms = m.get("inference_ms")
            parts.append(("det %.0f ms: " % ms if isinstance(ms, (int, float)) else "det: ")
                         + "%d%s" % (len(dets), (" (" + det_txt + ")") if dets else ""))
        else:
            parts.append("detection paused")
        if isinstance(m.get("pipeline_ms"), (int, float)):
            parts.append("pipe %.0f ms" % m["pipeline_ms"])
        if isinstance(m.get("ts"), (int, float)):
            parts.append("e2e ~%.0f ms" % ((self.last_rx - m["ts"]) * 1000.0))   # needs synced clocks
        if m.get("temp_c") is not None:
            parts.append("%.1fC" % m["temp_c"])
        if self.lost:
            parts.append("skipped %d" % self.lost)
        if age > 3.0:
            parts.append("STALE %.0fs" % age)
        return " | ".join(parts)


class Station:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.token = args.token
        self.stop = threading.Event()
        self.nodes: Dict[str, NodeState] = {}
        self.selected: Optional[str] = None
        self._lock = threading.Lock()
        self._log_times: Dict[str, float] = {}
        self._jsonl = open(args.jsonl, "a", encoding="utf-8") if args.jsonl else None
        self._jsonl_lock = threading.Lock()
        if args.phone:
            host, _, port = args.phone.rpartition(":")
            self.phone_override = (host, int(port)) if host and port.isdigit() else (args.phone, DEFAULT_CMD_PORT)
        else:
            self.phone_override = None

    def log_once(self, key: str, interval: float) -> bool:
        """True at most once per `interval` seconds for `key` (keeps repeated warnings short)."""
        now = time.monotonic()
        with self._lock:
            if now - self._log_times.get(key, -1e9) < interval:
                return False
            self._log_times[key] = now
            return True

    def node_for(self, node_id: str, peer_ip: str) -> NodeState:
        with self._lock:
            node = self.nodes.get(node_id)
            if node is None:
                node = self.nodes[node_id] = NodeState(node_id, peer_ip)
            node.peer_ip = peer_ip
            self.selected = node_id if self.selected is None else self.selected
            return node

    def all_nodes(self) -> List[NodeState]:
        with self._lock:
            return list(self.nodes.values())

    def selected_node(self) -> Optional[NodeState]:
        with self._lock:
            return self.nodes.get(self.selected) if self.selected else None

    def select_next(self) -> Optional[str]:
        with self._lock:
            ids = sorted(self.nodes)
            if ids:
                i = ids.index(self.selected) + 1 if self.selected in ids else 0
                self.selected = ids[i % len(ids)]
            return self.selected

    def on_frame(self, node: NodeState, meta: Dict[str, Any], jpeg: bytes) -> None:
        node.update(meta, jpeg)
        if self._jsonl is not None:
            rec = dict(meta)
            rec["rx_ts"] = round(time.time(), 4)
            with self._jsonl_lock:
                self._jsonl.write(json.dumps(rec, separators=(",", ":")) + "\n")
                self._jsonl.flush()

    def command(self, node: Optional[NodeState], cmd: str) -> Dict[str, Any]:
        if self.phone_override:
            host, port = self.phone_override
        elif node is not None:
            host, port = node.peer_ip, node.cmd_port
        else:
            return {"ok": False, "error": "no phone connected yet (or pass --phone HOST[:PORT])"}
        return send_command(host, port, cmd, self.token)

    def command_async(self, node: Optional[NodeState], cmd: str) -> None:
        def run() -> None:
            print(describe_result(cmd, self.command(node, cmd)), flush=True)
        threading.Thread(target=run, name="cmd", daemon=True).start()

    def close(self) -> None:
        if self._jsonl is not None:
            self._jsonl.close()


# =============================================================================================
# Receivers
# =============================================================================================
def serve_tcp(station: Station, srv: socket.socket) -> None:
    srv.settimeout(0.5)
    try:
        while not station.stop.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            threading.Thread(target=handle_tcp_client, args=(station, conn, addr), name="rx-%s" % addr[0],
                             daemon=True).start()
    finally:
        srv.close()


def handle_tcp_client(station: Station, conn: socket.socket, addr: Tuple[str, int]) -> None:
    conn.settimeout(15.0)   # the phone sends several frames a second; silence means it's gone
    conn.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 512 * 1024)
    node: Optional[NodeState] = None
    try:
        hello, _ = read_message(conn)
        if hello.get("type") != "hello":
            raise ProtocolError("expected a hello message first")
        if station.token and not hmac.compare_digest(str(hello.get("token") or ""), station.token):
            if station.log_once("reject-" + addr[0], 30):
                log.warning("Rejected %s (%s): wrong or missing token", addr[0], hello.get("node_id"))
            return
        node = station.node_for(str(hello.get("node_id") or addr[0]), addr[0])
        node.cmd_port = int(hello.get("cmd_port") or DEFAULT_CMD_PORT)
        node.cameras = hello.get("cameras") or {}
        node.connected = True
        log.info("Phone %s connected from %s (v%s, commands -> %s:%d, cameras %s)", node.node_id, addr[0],
                 hello.get("version"), addr[0], node.cmd_port, node.cameras)
        while not station.stop.is_set():
            meta, jpeg = read_message(conn)
            if meta.get("type") == "frame":
                station.on_frame(node, meta, jpeg)
    except (ConnectionError, socket.timeout, ProtocolError, OSError, ValueError, zlib.error) as exc:
        if not station.stop.is_set():
            log.warning("Stream from %s ended: %s", addr[0], exc)
    finally:
        conn.close()
        if node is not None:
            node.connected = False


class IngestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 30

    def log_message(self, fmt: str, *args: Any) -> None:
        log.debug("http %s %s", self.address_string(), fmt % args)

    def _reply(self, code: int, obj: Dict[str, Any]) -> None:
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self) -> None:
        station: Station = self.server.station
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = -1
        if length <= 0 or length > MAX_JSON + MAX_JPEG:
            self.close_connection = True
            return self._reply(413, {"ok": False, "error": "bad Content-Length"})
        body = self.rfile.read(length)
        if station.token and not hmac.compare_digest(self.headers.get("X-Auth-Token", ""), station.token):
            return self._reply(401, {"ok": False, "error": "wrong or missing token"})
        try:
            parts = parse_multipart(body, self.headers.get("Content-Type", ""))
            meta = json.loads(parts["telemetry"].decode("utf-8"))
        except (KeyError, ValueError, ProtocolError) as exc:
            return self._reply(400, {"ok": False, "error": "bad upload: %s" % exc})
        ip = self.client_address[0]
        node = station.node_for(str(meta.get("node_id") or ip), ip)
        if not node.connected:
            log.info("Phone %s posting from %s (commands -> %s:%s)", node.node_id, ip, ip, meta.get("cmd_port"))
        if isinstance(meta.get("cmd_port"), int):
            node.cmd_port = meta["cmd_port"]
        node.connected = True
        station.on_frame(node, meta, parts.get("frame", b""))
        self._reply(200, {"ok": True})


class _IngestServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    block_on_close = False


def serve_http(station: Station, bind: str, port: int) -> _IngestServer:
    srv = _IngestServer((bind, port), IngestHandler)
    srv.station = station
    threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.5}, name="http-rx", daemon=True).start()
    log.info("Listening for phones on http://%s:%d/ (any path)", bind or "0.0.0.0", port)
    return srv


# =============================================================================================
# Front ends
# =============================================================================================
def gui_available(args: argparse.Namespace) -> bool:
    if args.headless:
        return False
    if sys.platform.startswith("linux") and not (os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY")):
        return False
    m = re.search(r"GUI:\s*(\S+)", cv2.getBuildInformation())
    return not (m and m.group(1).upper() == "NONE")


def stdin_commands(station: Station) -> None:
    for line in sys.stdin:
        cmd = line.strip()
        if not cmd:
            continue
        if cmd.lower() in ("q", "quit", "exit"):
            station.stop.set()
            return
        if cmd.lower() == "status":
            node = station.selected_node()
            print(node.summary() if node else "no phone connected yet", flush=True)
            continue
        print(describe_result(cmd, station.command(station.selected_node(), cmd)), flush=True)


def save_snapshot(directory: str, node: NodeState, tag: str) -> Optional[str]:
    _, jpeg, meta = node.latest()
    if not jpeg:
        return None
    os.makedirs(directory, exist_ok=True)
    path = os.path.join(directory, "%s_%s.jpg" % (re.sub(r"[^\w.-]", "_", node.node_id), tag))
    with open(path, "wb") as f:
        f.write(jpeg)
    return path


def print_status(station: Station) -> None:
    for node in station.all_nodes():
        mark = "*" if node.node_id == station.selected else " "
        print(mark + node.summary() + ("" if node.connected else " | DISCONNECTED"), flush=True)


def headless_loop(station: Station) -> None:
    args = station.args
    while not station.stop.wait(args.print_interval):
        print_status(station)
        if args.save_dir:
            for node in station.all_nodes():
                save_snapshot(args.save_dir, node, "latest")


def gui_loop(station: Station) -> None:
    args = station.args
    shown: Dict[str, int] = {}
    next_print = time.monotonic() + args.print_interval
    try:
        while not station.stop.is_set():
            for node in station.all_nodes():
                frames, jpeg, meta = node.latest()
                if not jpeg or shown.get(node.node_id) == frames:
                    continue
                img = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_COLOR)
                if img is None:
                    continue
                if not node.connected:
                    cv2.putText(img, "DISCONNECTED", (10, img.shape[0] - 12), cv2.FONT_HERSHEY_SIMPLEX, 0.7,
                                (0, 0, 255), 2, cv2.LINE_AA)
                cv2.imshow("pixel-node %s" % node.node_id, img)
                shown[node.node_id] = frames
            key = cv2.waitKey(15) & 0xFF
            if key != 255:
                handle_key(station, key)
            if time.monotonic() >= next_print:
                next_print = time.monotonic() + args.print_interval
                print_status(station)
    finally:
        cv2.destroyAllWindows()


def handle_key(station: Station, key: int) -> None:
    node = station.selected_node()
    if key in (ord("q"), 27):
        station.stop.set()
    elif key == 9:
        print("selected phone: %s" % station.select_next(), flush=True)
    elif ord("0") <= key <= ord("9"):
        station.command_async(node, "SWITCH_CAM_%d" % (key - ord("0")))
    elif key == ord("n"):
        station.command_async(node, "NEXT_CAM")
    elif key in (ord("["), ord("]")):
        zoom = float((node.latest()[2].get("zoom") if node else None) or 1.0)
        station.command_async(node, "SET_ZOOM_%.2f" % (zoom * (1.25 if key == ord("]") else 0.8)))
    elif key == ord("p"):
        station.command_async(node, "TOGGLE_DETECTION")
    elif key in (ord("+"), ord("="), ord("-"), ord("_")):
        current = float(((node.latest()[2].get("fps") or {}).get("target") if node else None) or 15.0)
        step = 2.0 if key in (ord("+"), ord("=")) else -2.0
        station.command_async(node, "SET_FPS_%g" % max(1.0, current + step))
    elif key == ord("s") and node is not None:
        # default: a folder next to this script, not the current directory (often an IDE's install folder)
        directory = station.args.save_dir or os.path.join(os.path.dirname(os.path.abspath(__file__)), "snapshots")
        path = save_snapshot(directory, node, time.strftime("%Y%m%d-%H%M%S"))
        print("saved %s" % os.path.abspath(path) if path else "no frame from %s yet" % node.node_id, flush=True)


# =============================================================================================
# CLI
# =============================================================================================
def _host_port(value: str) -> Tuple[str, int]:
    host, sep, port = value.rpartition(":")
    if sep and port.isdigit():
        return host.strip("[]"), int(port)
    return value, DEFAULT_CMD_PORT


def local_ipv4s() -> List[str]:
    """This computer's IPv4 addresses, the one on the default route first (what the phone should use)."""
    found: List[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))   # UDP connect sends nothing; it only picks the outgoing interface
            found.append(s.getsockname()[0])
    except OSError:
        pass
    try:
        found += [info[4][0] for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)]
    except OSError:
        pass
    out: List[str] = []
    for ip in found:
        if ip not in out and not ip.startswith(("127.", "169.254.", "0.")):
            out.append(ip)
    return out


def connection_hint(station: Station, port: int) -> None:
    """If no phone shows up within 20 s, say what usually blocks it."""
    if station.stop.wait(20) or station.all_nodes():
        return
    tips = ["the app on the phone is started and its Ground station field is this computer's address with :%d" % port,
            "the phone and this computer are on the same network"]
    if sys.platform == "win32":
        tips.append("Windows Firewall lets Python accept connections: allow it when Windows asks, or in "
                    "Windows Security > Firewall & network protection > Allow an app through firewall "
                    "(tick python.exe for your network type)")
    log.info("No phone has connected yet. Check that:\n  - %s", "\n  - ".join(tips))


def main(argv: Optional[List[str]] = None) -> int:
    p = argparse.ArgumentParser(description="Receiver and remote control for pixel_node.py")
    sub = p.add_subparsers(dest="mode", required=True)
    lp = sub.add_parser("listen", help="receive streams from phones")
    lp.add_argument("--port", type=int, default=5600)
    lp.add_argument("--bind", default="0.0.0.0")
    lp.add_argument("--http", action="store_true", help="accept HTTP POST uploads instead of the TCP stream")
    lp.add_argument("--token", default=os.environ.get("PIXEL_NODE_TOKEN", ""), help="shared secret (same as the phone)")
    lp.add_argument("--phone", default="", metavar="HOST[:PORT]", help="send commands here instead of the sender's IP")
    lp.add_argument("--headless", action="store_true", help="no windows; print status lines")
    lp.add_argument("--save-dir", default="", help="save the latest frame of each phone here")
    lp.add_argument("--jsonl", default="", help="append every telemetry record to this JSON-lines file")
    lp.add_argument("--print-interval", type=float, default=2.0, help="seconds between status lines")
    for name in ("send", "status"):
        sp = sub.add_parser(name, help="send commands to a phone" if name == "send" else "print a phone's status")
        sp.add_argument("phone", metavar="HOST[:PORT]")
        if name == "send":
            sp.add_argument("commands", nargs="+")
        sp.add_argument("--token", default=os.environ.get("PIXEL_NODE_TOKEN", ""))
    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv or (argv[0].startswith("-") and argv[0] not in ("-h", "--help")):
        argv.insert(0, "listen")   # no mode given (e.g. started from an IDE's Run button): listen
    args = p.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)-7s %(message)s", datefmt="%H:%M:%S")

    if args.mode == "send":
        host, port = _host_port(args.phone)
        ok = True
        for cmd in args.commands:
            res = send_command(host, port, cmd, args.token)
            print(describe_result(cmd, res))
            ok &= bool(res.get("ok"))
        return 0 if ok else 1
    if args.mode == "status":
        host, port = _host_port(args.phone)
        res = phone_request(host, port, "/status", args.token)
        print(json.dumps(res, indent=2))
        return 0 if "node_id" in res else 1

    station = Station(args)
    signal.signal(signal.SIGINT, lambda *_: station.stop.set())
    try:
        signal.signal(signal.SIGTERM, lambda *_: station.stop.set())
    except (ValueError, OSError, AttributeError):
        pass
    servers: List[Any] = []
    try:
        if args.http:
            servers.append(serve_http(station, args.bind, args.port))
        else:
            srv = socket.create_server((args.bind, args.port))
            threading.Thread(target=serve_tcp, args=(station, srv), name="tcp-accept", daemon=True).start()
            log.info("Listening for phones on tcp://%s:%d", args.bind or "0.0.0.0", args.port)
    except OSError as exc:
        log.error("Cannot listen on port %d: %s", args.port, exc)
        return 2
    ips = local_ipv4s() if args.bind in ("", "0.0.0.0") else [args.bind]
    if ips:
        log.info("In the phone app, set Ground station to %s", " or ".join("%s:%d" % (ip, args.port) for ip in ips[:3]))
    if not args.token:
        log.info("No token set: if the phone app has one, restart this with --token THE_SAME_TOKEN")
    threading.Thread(target=connection_hint, args=(station, args.port), name="hint", daemon=True).start()
    threading.Thread(target=stdin_commands, args=(station,), name="stdin", daemon=True).start()
    try:
        use_gui = gui_available(args)
        if use_gui:
            try:
                gui_loop(station)
            except cv2.error as exc:   # e.g. a GUI backend that fails at runtime
                log.warning("Display failed (%s); continuing headless", str(exc).strip().splitlines()[-1])
                use_gui = False
        if not use_gui and not station.stop.is_set():
            if not args.headless:
                log.info("No display available: running headless (status lines every %.0fs)", args.print_interval)
            headless_loop(station)
    finally:
        station.stop.set()
        for srv in servers:
            srv.shutdown()
            srv.server_close()
        station.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
