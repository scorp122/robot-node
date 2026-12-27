#!/usr/bin/env python3
"""
pixel_node.py - standalone edge-vision node for an Android phone (built for a Pixel 7 Pro)
==========================================================================================

    camera --> YOLO detection --> annotated JPEG + JSON telemetry --> ground station (TCP/HTTP)
      ^                                                                    |
      +------- HTTP command listener (SWITCH_CAM_2, PAUSE_DETECTION...) <--+

Threads (one process):
  capture   Owns cv2.VideoCapture. Grabs continuously so frames are never stale, but only
            decodes a frame when the processing thread asks for one. It also performs camera
            switches itself, so no other thread ever touches the capture object.
  process   FPS governor + YOLO inference + drawing. Publishes only the newest result.
  sender    JPEG-encodes results and pushes them to the ground station (TCP or HTTP POST).
            Stale frames are dropped, never queued, so latency cannot build up.
  commands  HTTP server: /cmd, /status, /snapshot.jpg, /stream.mjpg and a control page at /.
  thermal   Polls a temperature source and lowers the FPS target as the phone heats up.

Why threads rather than multiprocessing: the heavy work (camera decode, ONNX Runtime or OpenCV
DNN inference, JPEG encoding, socket I/O) runs in C code that releases the GIL, so threads
already spread it over separate cores. Processes would add a copy of every frame between them,
more RAM and more heat, and Android apps (Pydroid 3 especially) handle fork() poorly.

SETUP
-----
1. Model (once, on a PC). The phone cannot run .pt weights without PyTorch, so export ONNX:
       pip install ultralytics
       yolo export model=yolov8n.pt format=onnx imgsz=320 opset=12 simplify=True
   Copy yolov8n.onnx next to this script. imgsz=320 needs about 4x less compute than 640
   (2.2 vs 8.7 GFLOPs), the right trade-off for 15-20 FPS on a phone CPU. Input size, class
   names and output layout are read from the model file, so 640 or YOLO11 exports also work.

2a. Pydroid 3 (can open the phone cameras directly):
       - Pip menu: install numpy and opencv-python (accept the "Pydroid repository plugin").
       - Optional: onnxruntime, if Pydroid's repository offers it (usually faster than OpenCV DNN).
       - Allow the Camera permission when asked.
       - No terminal? Put your options in DEFAULT_ARGS below and press Run.

2b. Termux (install Termux from F-Droid or GitHub, not the Play Store):
       pkg update && pkg install x11-repo
       pkg install python opencv-python python-onnxruntime termux-api
   Termux's OpenCV is built without Android camera support and the Termux app has no camera
   permission, so cv2.VideoCapture(0) cannot open the phone camera there. Run an IP-camera app
   on the phone (e.g. "IP Webcam") and read its MJPEG stream locally:
       python pixel_node.py --cam 0:main=http://127.0.0.1:8080/video --model yolov8n.onnx ...
   The script holds termux-wake-lock while it runs. If Android 12+ kills Termux
   ("[Process completed (signal 9)]"), lift the phantom-process limit: Developer options >
   "Disable child process restrictions", or from a PC:
       adb shell settings put global settings_enable_monitor_phantom_procs false

3. Ground station (PC): python ground_station.py listen --port 5600

CAMERA INDEXES ON A PIXEL 7 PRO
    Android lists one logical back camera and one front camera to apps. The ultrawide and the 5x
    telephoto sit behind the logical back camera rather than having their own index, so expect
    0 (back) and 1 (front) to open and 2/3 to fail. A failed switch rolls back to the previous
    camera and the node keeps running. --probe shows what your phone actually exposes, and
    --cam maps any index to another source (device index, stream URL or video file).

RUN
---
    python pixel_node.py --probe                       # which camera indexes open?
    python pixel_node.py --bench 50                    # inference speed, backend, threads
    python pixel_node.py --model yolov8n.onnx --server 192.168.1.10:5600 --token s3cret
    ... --rotate 90                                    # phone mounted in portrait
    ... --rotate 0=90 --rotate 1=270                   # back and front sensors differ

    Open http://PHONE_IP:8765/?token=s3cret in a browser for a live view with buttons.

COMMANDS (HTTP on --cmd-port, default 8765)
    curl "http://PHONE_IP:8765/cmd?c=SWITCH_CAM_2&token=s3cret"
    curl -H "X-Auth-Token: s3cret" -d PAUSE_DETECTION http://PHONE_IP:8765/cmd

    SWITCH_CAM_<n>  NEXT_CAM  PAUSE_DETECTION  RESUME_DETECTION  TOGGLE_DETECTION
    SET_FPS_<n>  SET_QUALITY_<10-100>  SET_CONF_<0.05-0.95>  STATUS  PING
    SHUTDOWN (only with --allow-remote-shutdown)
    The reply is JSON: {"ok": true/false, "message": "...", "status": {...}}.

WIRE PROTOCOL (TCP, phone connects to the ground station)
    Each message: 16-byte header  struct "!4sBBHII" = magic b"PXN1", version 1, flags,
    reserved, json_len, jpeg_len   then json_len bytes of JSON (zlib-compressed when
    flags & 1) and jpeg_len bytes of JPEG. The first message after connecting is
    {"type": "hello", ...} with no JPEG; every other one is {"type": "frame", ...}.
    HTTP mode POSTs multipart/form-data with a "telemetry" (JSON) part and a "frame"
    (image/jpeg) part, which Flask/FastAPI/Node can read directly.
"""
from __future__ import annotations

import argparse
import ast
import collections
import contextlib
import glob
import hmac
import http.client
import json
import logging
import os
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
import uuid
import zlib
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import parse_qs, urlparse

try:
    import cv2
    import numpy as np
except ImportError as _exc:  # pragma: no cover - depends on the device
    sys.exit("Missing dependency: %s. See the SETUP notes at the top of pixel_node.py." % _exc)

__version__ = "1.0.0"

# Pydroid 3 tip: when the script is started with the Run button there is no command line;
# these arguments are used instead whenever none are given.
DEFAULT_ARGS: List[str] = [
    # "--model", "yolov8n.onnx",
    # "--server", "192.168.1.10:5600",
    # "--token", "s3cret",
]

DEFAULT_CAMERA_NAMES = {0: "main", 1: "front", 2: "ultrawide", 3: "telephoto"}

COCO80 = (
    "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
    "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog",
    "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella",
    "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite",
    "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle",
    "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich",
    "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
    "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote",
    "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book",
    "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush",
)

# Wire protocol (keep in sync with ground_station.py)
MAGIC = b"PXN1"
PROTO_VERSION = 1
HEADER = struct.Struct("!4sBBHII")  # magic, version, flags, reserved, json_len, jpeg_len
FLAG_JSON_ZLIB = 0x01

log = logging.getLogger("pixel_node")


# =============================================================================================
# Small concurrency helpers
# =============================================================================================
class Throttle:
    """Rate-limits repetitive log lines (e.g. 'connection refused' on every retry)."""

    def __init__(self) -> None:
        self._last: Dict[str, float] = {}
        self._lock = threading.Lock()

    def ready(self, key: str, interval: float) -> bool:
        now = time.monotonic()
        with self._lock:
            if now - self._last.get(key, -1e9) >= interval:
                self._last[key] = now
                return True
            return False


throttle = Throttle()


class RateMeter:
    """Events (or bytes) per second over a sliding window. Thread-safe."""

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
        cutoff = now - self.window
        while self._events and self._events[0][0] < cutoff:
            self._total -= self._events.popleft()[1]

    def rate(self) -> float:
        now = time.monotonic()
        with self._lock:
            self._prune(now)
            elapsed = min(self.window, now - self._start)
            return self._total / elapsed if elapsed > 0.05 else 0.0


class LatestSlot:
    """Single-item mailbox: writers overwrite, readers wait for something newer than what they
    already have. Old items are dropped instead of queued, so a slow consumer never works on
    stale data and memory stays flat."""

    def __init__(self) -> None:
        self._cond = threading.Condition()
        self._item: Any = None
        self._seq = 0

    def put(self, item: Any) -> None:
        with self._cond:
            self._item = item
            self._seq += 1
            self._cond.notify_all()

    def get_newer(self, last_seq: int, timeout: float) -> Tuple[int, Any]:
        """Return (seq, item) newer than last_seq, or (last_seq, None) after timeout."""
        with self._cond:
            if self._seq <= last_seq:
                self._cond.wait_for(lambda: self._seq > last_seq, timeout)
            if self._seq > last_seq:
                return self._seq, self._item
            return last_seq, None

    def peek(self) -> Tuple[int, Any]:
        with self._cond:
            return self._seq, self._item


# =============================================================================================
# Camera
# =============================================================================================
@contextlib.contextmanager
def _quiet_opencv():
    """Temporarily silence OpenCV's own logging (unless this node runs with DEBUG logging).
    OpenCV >= 4.9 exposes cv2.utils.logging; older 4.x builds have cv2.set/getLogLevel."""
    mod = getattr(getattr(cv2, "utils", None), "logging", None)
    if mod is not None and hasattr(mod, "setLogLevel"):
        get_level, set_level = mod.getLogLevel, mod.setLogLevel
    elif hasattr(cv2, "setLogLevel") and hasattr(cv2, "getLogLevel"):
        get_level, set_level = cv2.getLogLevel, cv2.setLogLevel
    else:
        get_level = set_level = None
    if set_level is None or log.isEnabledFor(logging.DEBUG):
        yield
        return
    old = get_level()
    set_level(0)   # LOG_LEVEL_SILENT
    try:
        yield
    finally:
        set_level(old)


@dataclass
class CameraSpec:
    index: int
    name: str
    source: Any  # int device index, or str URL / file path

    @property
    def kind(self) -> str:
        if isinstance(self.source, int):
            return "device"
        s = str(self.source).lower()
        if s.startswith(("http://", "https://", "rtsp://", "rtsps://", "rtmp://", "udp://", "tcp://")):
            return "stream"
        return "file"


@dataclass
class Frame:
    seq: int
    image: np.ndarray
    camera_index: int
    wall_ts: float  # time.time() at capture, for cross-device correlation
    mono_ts: float  # time.monotonic() at capture, for latency measurement


class _SwitchRequest:
    def __init__(self, candidates: List[int]) -> None:
        self.candidates = candidates   # tried in order; the first one that opens wins
        self.done = threading.Event()
        self.ok = False
        self.message = ""

    def finish(self, ok: bool, message: str) -> None:
        self.ok, self.message = ok, message
        self.done.set()


class CameraManager(threading.Thread):
    """Owns the cv2.VideoCapture. Only this thread opens, reads, switches or releases it, so a
    camera swap can never race with a read. Other threads talk to it through request_frame()
    and switch(), which are thread-safe."""

    OPEN_TIMEOUT_S = 4.0     # the first frame must arrive within this time after opening
    STALL_TIMEOUT_S = 3.0    # no frame for this long -> release and reopen the camera

    def __init__(self, specs: Dict[int, CameraSpec], initial: int, width: int, height: int,
                 fps: int, stop: threading.Event, capture_mode: str = "auto") -> None:
        super().__init__(name="capture", daemon=True)
        self.specs = specs
        self._initial = initial
        self._req_w, self._req_h, self._req_fps = width, height, fps
        self._halt = stop
        self._mode_pref = capture_mode
        self._cap: Any = None
        self._spec: Optional[CameraSpec] = None
        self._desired: int = initial          # camera we should be running (reopen target)
        self._use_grab = True
        self._file_period = 0.0
        self._next_file_t = 0.0
        self._eof_rewinds = 0
        self._last_ok = time.monotonic()
        self._pending: Optional[_SwitchRequest] = None
        self._lock = threading.Lock()
        self._want = threading.Event()
        self._seq = 0
        self.frames = LatestSlot()
        self.grab_rate = RateMeter()          # frames pulled from the camera
        self.decode_rate = RateMeter()        # frames actually decoded and handed on
        self.info: Dict[str, Any] = {}
        self.heartbeat = time.monotonic()

    # ---- thread-safe API ---------------------------------------------------------------------
    @property
    def active_index(self) -> Optional[int]:
        spec = self._spec
        return spec.index if spec is not None else None

    @property
    def target_index(self) -> int:
        return self._desired

    def request_frame(self) -> None:
        """Ask for a fresh decoded frame; it shows up in self.frames."""
        self._want.set()

    def switch(self, index: int, timeout: float = 15.0) -> Tuple[bool, str]:
        """Switch to camera `index`. Blocks until done; on failure the previous camera is
        restored. Safe to call from any thread, any number of times."""
        return self.switch_any([index], timeout)

    def switch_any(self, candidates: List[int], timeout: float = 30.0) -> Tuple[bool, str]:
        """Open the first camera in `candidates` that works (one atomic operation in the
        capture thread, so dead cameras are skipped without reopening the current one)."""
        req = _SwitchRequest(list(candidates))
        with self._lock:
            old, self._pending = self._pending, req
        if old is not None:
            old.finish(False, "superseded by a newer switch request")
        if not self.is_alive():
            return False, "capture thread is not running"
        if not req.done.wait(timeout):
            return False, "switch still in progress after %.0fs" % timeout
        return req.ok, req.message

    # ---- capture thread ----------------------------------------------------------------------
    def run(self) -> None:
        try:
            ok, msg = self._open(self._initial)
            if ok:
                log.info("Camera ready: %s", msg)
            else:
                log.error("Initial camera failed: %s (retrying; SWITCH_CAM_n picks another)", msg)
            backoff, next_retry = 1.0, 0.0
            while not self._halt.is_set():
                self.heartbeat = time.monotonic()
                self._service_switch()
                if self._cap is None:
                    if time.monotonic() < next_retry:
                        self._halt.wait(0.1)
                        continue
                    ok, msg = self._open(self._desired)
                    if ok:
                        log.info("Camera reopened: %s", msg)
                        backoff = 1.0
                    else:
                        if throttle.ready("reopen", 10):
                            log.warning("Camera %d unavailable: %s", self._desired, msg)
                        next_retry = time.monotonic() + backoff
                        backoff = min(backoff * 2, 10.0)
                    continue
                if self._read_once():
                    continue
                if time.monotonic() - self._last_ok > self.STALL_TIMEOUT_S:
                    log.warning("Camera %s stopped delivering frames; reopening", self.active_index)
                    self._release()
                else:
                    self._halt.wait(0.02)
        except Exception:
            log.exception("Capture thread crashed")
            raise
        finally:
            self._release()
            with self._lock:
                req, self._pending = self._pending, None
            if req is not None:
                req.finish(False, "capture stopped")

    def _read_once(self) -> bool:
        cap = self._cap
        if self._file_period:  # play video files at their native frame rate
            delay = self._next_file_t - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            self._next_file_t = max(self._next_file_t + self._file_period, time.monotonic() - self._file_period)
        if self._use_grab:
            if not cap.grab():
                return self._end_of_file()
            self.grab_rate.tick()
            self._eof_rewinds, self._last_ok = 0, time.monotonic()
            if not self._want.is_set():
                return True   # nobody needs this frame: skip the YUV->BGR conversion
            ok, img = cap.retrieve()
        else:
            ok, img = cap.read()
            if not ok:
                return self._end_of_file()
            self.grab_rate.tick()
            self._eof_rewinds, self._last_ok = 0, time.monotonic()
            if not self._want.is_set():
                return True
        if not ok or img is None or img.size == 0:
            return False
        self._publish(img)
        return True

    def _end_of_file(self) -> bool:
        """Loop video files (handy for testing); report a failure for live sources."""
        if self._spec is None or self._spec.kind != "file" or self._eof_rewinds >= 3:
            return False
        self._eof_rewinds += 1
        self._cap.set(cv2.CAP_PROP_POS_FRAMES, 0)
        return True

    def _publish(self, img: np.ndarray) -> None:
        self._want.clear()   # clear before put(), or a request made right after could be lost
        self._seq += 1
        self.frames.put(Frame(self._seq, img, self._spec.index, time.time(), time.monotonic()))
        self.decode_rate.tick()

    def _service_switch(self) -> None:
        with self._lock:
            req, self._pending = self._pending, None
        if req is None:
            return
        cands = req.candidates
        if len(cands) == 1 and cands[0] == self.active_index and self._cap is not None:
            req.finish(True, "camera %d (%s) already active" % (cands[0], self._spec.name))
            return
        missing = [c for c in cands if c not in self.specs]
        cands = [c for c in cands if c in self.specs]
        if not cands:
            req.finish(False, "camera %s is not configured (configured: %s)"
                       % ("/".join(map(str, missing)), sorted(self.specs)))
            return
        previous = self._desired
        self._release()
        errors: List[str] = []
        for idx in cands:
            ok, msg = self._open(idx)
            if ok:
                log.info("Switched to %s", msg)
                req.finish(True, msg + (" (skipped: %s)" % "; ".join(errors) if errors else ""))
                return
            log.warning("Switch failed: %s", msg)
            errors.append(msg)
        msg = "; ".join(errors)
        if previous in cands:
            req.finish(False, msg)
            return
        ok2, msg2 = self._open(previous)
        if ok2:
            log.info("Rolled back to %s", msg2)
            req.finish(False, "%s; rolled back to camera %d" % (msg, previous))
        else:
            req.finish(False, "%s; rollback to camera %d failed too (%s), retrying" % (msg, previous, msg2))

    def _create_capture(self, spec: CameraSpec) -> Any:
        # Probing an index that doesn't exist (2/3 on a Pixel) makes OpenCV print several lines
        # of backend errors; this node logs one clear line instead.
        with _quiet_opencv():
            return self._create_capture_inner(spec)

    @staticmethod
    def _create_capture_inner(spec: CameraSpec) -> Any:
        src = spec.source
        if spec.kind == "stream":
            # Bounded timeouts so a dead URL cannot hang a camera switch for 30+ seconds.
            params: List[int] = []
            for name in ("CAP_PROP_OPEN_TIMEOUT_MSEC", "CAP_PROP_READ_TIMEOUT_MSEC"):
                if hasattr(cv2, name):
                    params += [getattr(cv2, name), 5000]
            if params and hasattr(cv2, "CAP_FFMPEG"):
                try:
                    cap = cv2.VideoCapture(src, cv2.CAP_FFMPEG, params)
                    if cap.isOpened():
                        return cap
                    cap.release()
                except (cv2.error, TypeError):
                    pass
        return cv2.VideoCapture(src)

    def _open(self, index: int) -> Tuple[bool, str]:
        spec = self.specs.get(index)
        if spec is None:
            return False, "camera %d is not configured (configured: %s)" % (index, sorted(self.specs))
        attempts = 2 if spec.kind == "device" else 1   # Android may need a moment after release()
        cap, err = None, ""
        for attempt in range(attempts):
            if self._halt.is_set():
                return False, "stopping"
            try:
                cap = self._create_capture(spec)
            except cv2.error as exc:
                cap, err = None, str(exc).strip().splitlines()[-1]
            if cap is not None and cap.isOpened():
                break
            if cap is not None:
                cap.release()
            cap = None
            if attempt + 1 < attempts:
                time.sleep(0.3)
        if cap is None:
            return False, "camera %d (%s) could not be opened from %r%s" % (
                index, spec.name, spec.source, (": " + err) if err else "")
        if spec.kind == "device":
            if self._req_w and self._req_h:
                cap.set(cv2.CAP_PROP_FRAME_WIDTH, self._req_w)
                cap.set(cv2.CAP_PROP_FRAME_HEIGHT, self._req_h)
            if self._req_fps:
                cap.set(cv2.CAP_PROP_FPS, self._req_fps)
            cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        # Wait for a real frame (sensors need a moment to warm up) and work out whether this
        # backend supports grab()/retrieve(); some Android builds only implement read().
        use_grab = self._mode_pref != "read"
        img = None
        deadline = time.monotonic() + self.OPEN_TIMEOUT_S
        while time.monotonic() < deadline and not self._halt.is_set():
            ok = False
            if use_grab:
                if cap.grab():
                    ok, img = cap.retrieve()
                elif self._mode_pref == "auto":
                    ok, img = cap.read()
                    use_grab = not ok
            else:
                ok, img = cap.read()
            if ok and img is not None and img.size:
                break
            img = None
            time.sleep(0.05)
        if img is None:
            cap.release()
            return False, "camera %d (%s) opened but delivered no frames within %.0fs" % (
                index, spec.name, self.OPEN_TIMEOUT_S)
        self._cap, self._spec, self._desired, self._use_grab = cap, spec, index, use_grab
        self._eof_rewinds, self._last_ok = 0, time.monotonic()
        reported_fps = float(cap.get(cv2.CAP_PROP_FPS) or 0.0)
        if spec.kind == "file":
            self._file_period = 1.0 / (reported_fps if 1.0 <= reported_fps <= 240.0 else 30.0)
            self._next_file_t = time.monotonic()
        else:
            self._file_period = 0.0
        try:
            backend = cap.getBackendName()
        except (cv2.error, AttributeError):
            backend = "?"
        h, w = img.shape[:2]
        self.info = {
            "index": index, "name": spec.name, "source": str(spec.source), "kind": spec.kind,
            "backend": backend, "resolution": [w, h], "reported_fps": round(reported_fps, 1),
            "read_mode": "grab/retrieve" if use_grab else "read",
        }
        if self._want.is_set():
            self._publish(img)
        return True, "camera %d (%s) %dx%d via %s" % (index, spec.name, w, h, backend)

    def _release(self) -> None:
        cap, self._cap, self._spec = self._cap, None, None
        if cap is not None:
            try:
                cap.release()
            except cv2.error as exc:
                log.debug("release() failed: %s", exc)


def probe_cameras(max_index: int, width: int, height: int) -> None:
    """Try each device index and report what opens. Run this once on the phone."""
    print("%-5s %-7s %-12s %-12s %s" % ("index", "opened", "frame", "backend", "note"))
    for i in range(max_index + 1):
        t0 = time.monotonic()
        with _quiet_opencv():
            cap = cv2.VideoCapture(i)
        opened = cap.isOpened()
        frame, backend, note = "-", "-", ""
        if opened:
            if width and height:
                cap.set(cv2.CAP_PROP_FRAME_WIDTH, width)
                cap.set(cv2.CAP_PROP_FRAME_HEIGHT, height)
            try:
                backend = cap.getBackendName()
            except (cv2.error, AttributeError):
                pass
            img, deadline = None, time.monotonic() + 4.0
            while time.monotonic() < deadline:
                ok, img = cap.read()
                if ok and img is not None:
                    break
                img = None
                time.sleep(0.05)
            frame = "%dx%d" % (img.shape[1], img.shape[0]) if img is not None else "no frames"
            note = "%.1fs" % (time.monotonic() - t0)
        cap.release()
        print("%-5d %-7s %-12s %-12s %s" % (i, "yes" if opened else "no", frame, backend, note))
        time.sleep(0.3)   # give the Android camera service a moment between opens


# =============================================================================================
# Thermal governor
# =============================================================================================
def _read_temp_file(path: str, divisor: Optional[float]) -> float:
    with open(path) as f:
        value = float(f.read().strip())
    if divisor is None:   # user-supplied file: millidegrees, decidegrees or degrees
        divisor = 1000.0 if abs(value) >= 1000 else (10.0 if abs(value) >= 150 else 1.0)
    return value / divisor


class ThermalMonitor(threading.Thread):
    """Polls a temperature and turns it into an FPS scale factor.

    Below `soft` the pipeline runs at full rate; between `soft` and `hard` the FPS target is
    scaled down linearly to `min_scale`; at `critical` detection pauses until the reading drops
    back below `hard`. Sources, in order: --thermal-file, battery sysfs, thermal zones, and
    Termux:API's termux-battery-status. Pixels usually block sysfs for apps, so in Termux the
    battery temperature via termux-api is the realistic source; without any source the fixed
    FPS cap and duty-cycle limit still apply."""

    def __init__(self, stop: threading.Event, soft: float, hard: float, critical: float,
                 min_scale: float, interval: float, files: List[str]) -> None:
        super().__init__(name="thermal", daemon=True)
        self._halt = stop
        self.soft, self.hard, self.critical_c = soft, hard, critical
        self.min_scale, self.interval, self._files = min_scale, interval, files
        self.temp_c: Optional[float] = None
        self.source = "none"
        self.scale = 1.0
        self.critical = False
        self.heartbeat = time.monotonic()

    def _candidates(self):
        for f in self._files:
            yield "file " + f, (lambda f=f: _read_temp_file(f, None))
        bat = "/sys/class/power_supply/battery/temp"   # tenths of a degree
        yield "battery sysfs", (lambda: _read_temp_file(bat, 10.0))
        for zone in sorted(glob.glob("/sys/class/thermal/thermal_zone*")):
            try:
                with open(os.path.join(zone, "type")) as f:
                    ztype = f.read().strip()
            except OSError:
                continue
            if re.search(r"skin|batt|soc|cpu|big|tsens", ztype, re.I):
                path = os.path.join(zone, "temp")
                yield "%s (%s)" % (os.path.basename(zone), ztype), (lambda p=path: _read_temp_file(p, 1000.0))
        if shutil.which("termux-battery-status"):
            yield "termux-battery-status", self._termux_battery

    @staticmethod
    def _termux_battery() -> float:
        out = subprocess.run(["termux-battery-status"], capture_output=True, text=True, timeout=8)
        return float(json.loads(out.stdout)["temperature"])

    def run(self) -> None:
        reader = None
        for name, fn in self._candidates():
            try:
                t = fn()
            except Exception:
                continue
            if -20.0 < t < 150.0:
                reader, self.source = fn, name
                break
        if reader is None:
            log.info("Thermal: no readable temperature source; fixed FPS cap and duty limit only")
            return
        log.info("Thermal: using %s (soft %.0fC, hard %.0fC, critical %.0fC)",
                 self.source, self.soft, self.hard, self.critical_c)
        failures = 0
        while not self._halt.is_set():
            self.heartbeat = time.monotonic()
            try:
                t = reader()
                failures = 0
                self.temp_c = t if self.temp_c is None else 0.5 * self.temp_c + 0.5 * t
                self._update()
            except Exception as exc:
                failures += 1
                if failures >= 5:
                    log.warning("Thermal: %s stopped working (%s); governor disabled", self.source, exc)
                    self.temp_c, self.scale, self.critical, self.source = None, 1.0, False, "none"
                    return
            self._halt.wait(self.interval)

    def _update(self) -> None:
        t = self.temp_c
        if t is None:
            return
        if t <= self.soft:
            scale = 1.0
        elif t >= self.hard:
            scale = self.min_scale
        else:
            scale = 1.0 - (1.0 - self.min_scale) * (t - self.soft) / (self.hard - self.soft)
        was_critical = self.critical
        if t >= self.critical_c:
            self.critical = True
        elif t < self.hard:
            self.critical = False
        if self.critical != was_critical:
            log.warning("Thermal: %.1fC, detection %s", t, "PAUSED" if self.critical else "resumed")
        if abs(scale - self.scale) >= 0.05:
            log.info("Thermal: %.1fC, FPS scale %.2f -> %.2f", t, self.scale, scale)
        self.scale = scale


# =============================================================================================
# YOLO detector (ONNX via ONNX Runtime or OpenCV DNN)
# =============================================================================================
def _pb_varint(buf: bytes, pos: int) -> Tuple[int, int]:
    result = shift = 0
    while True:
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if b < 0x80:
            return result, pos
        shift += 7
        if shift > 70:
            raise ValueError("malformed varint")


def _pb_fields(buf: bytes, start: int, end: int):
    """Yield (field_number, wire_type, value) for one protobuf message. Varints yield an int,
    length-delimited fields a (start, end) span; fixed-width fields are skipped."""
    pos = start
    while pos < end:
        key, pos = _pb_varint(buf, pos)
        num, wire = key >> 3, key & 7
        if wire == 0:
            val, pos = _pb_varint(buf, pos)
            yield num, wire, val
        elif wire == 2:
            length, pos = _pb_varint(buf, pos)
            if pos + length > end:
                raise ValueError("truncated field")
            yield num, wire, (pos, pos + length)
            pos += length
        elif wire == 1:
            pos += 8
        elif wire == 5:
            pos += 4
        else:
            raise ValueError("unsupported wire type %d" % wire)


def _pb_first(buf: bytes, span: Tuple[int, int], field: int) -> Optional[Tuple[int, int]]:
    for num, wire, val in _pb_fields(buf, *span):
        if num == field and wire == 2:
            return val
    return None


def read_onnx_info(path: str) -> Tuple[Dict[str, str], Optional[List[Optional[int]]]]:
    """(metadata_props, first input shape) of an .onnx file, without needing the onnx package.
    Ultralytics stores names/imgsz/task there. Dynamic dimensions come back as None."""
    meta: Dict[str, str] = {}
    shape: Optional[List[Optional[int]]] = None
    try:
        with open(path, "rb") as f:
            buf = f.read()
        for num, wire, val in _pb_fields(buf, 0, len(buf)):
            if wire != 2:
                continue
            if num == 14:      # ModelProto.metadata_props: StringStringEntryProto {key=1, value=2}
                kv = {}
                for n2, w2, v2 in _pb_fields(buf, *val):
                    if w2 == 2:
                        kv[n2] = buf[v2[0]:v2[1]].decode("utf-8", "replace")
                if kv.get(1):
                    meta[kv[1]] = kv.get(2, "")
            elif num == 7 and shape is None:   # ModelProto.graph -> GraphProto.input (11)
                vi = _pb_first(buf, val, 11)
                t = vi and _pb_first(buf, vi, 2)        # ValueInfoProto.type
                t = t and _pb_first(buf, t, 1)          # TypeProto.tensor_type
                s = t and _pb_first(buf, t, 2)          # TypeProto.Tensor.shape
                if s:
                    shape = []
                    for n2, w2, v2 in _pb_fields(buf, *s):
                        if n2 == 1 and w2 == 2:         # TensorShapeProto.dim
                            dim = None
                            for n3, w3, v3 in _pb_fields(buf, *v2):
                                if n3 == 1 and w3 == 0 and v3 > 0:   # dim_value (dim_param -> None)
                                    dim = v3
                            shape.append(dim)
    except (OSError, ValueError, IndexError) as exc:
        log.debug("Could not parse ONNX header of %s: %s", path, exc)
    return meta, shape


def letterbox(img: np.ndarray, new_hw: Tuple[int, int], color=(114, 114, 114)):
    """Aspect-preserving resize + centered padding, identical to Ultralytics' LetterBox."""
    h, w = img.shape[:2]
    nh, nw = new_hw
    r = min(nh / h, nw / w)
    rw, rh = int(round(w * r)), int(round(h * r))
    if (rw, rh) != (w, h):
        img = cv2.resize(img, (rw, rh), interpolation=cv2.INTER_LINEAR)
    dw, dh = (nw - rw) / 2.0, (nh - rh) / 2.0
    top, bottom = int(round(dh - 0.1)), int(round(dh + 0.1))
    left, right = int(round(dw - 0.1)), int(round(dw + 0.1))
    if top or bottom or left or right:
        img = cv2.copyMakeBorder(img, top, bottom, left, right, cv2.BORDER_CONSTANT, value=color)
    return img, r, left, top


def nms(boxes: np.ndarray, scores: np.ndarray, iou_thres: float) -> np.ndarray:
    """Greedy NMS on xyxy boxes (same semantics as torchvision.ops.nms). Plain numpy, so the
    results do not depend on which OpenCV version the phone has."""
    x1, y1, x2, y2 = boxes[:, 0], boxes[:, 1], boxes[:, 2], boxes[:, 3]
    areas = np.clip(x2 - x1, 0, None) * np.clip(y2 - y1, 0, None)
    order = np.argsort(-scores, kind="stable")
    keep = []
    while order.size:
        i = order[0]
        keep.append(i)
        rest = order[1:]
        if not rest.size:
            break
        iw = np.clip(np.minimum(x2[i], x2[rest]) - np.maximum(x1[i], x1[rest]), 0, None)
        ih = np.clip(np.minimum(y2[i], y2[rest]) - np.maximum(y1[i], y1[rest]), 0, None)
        inter = iw * ih
        iou = inter / (areas[i] + areas[rest] - inter + 1e-9)
        order = rest[iou <= iou_thres]
    return np.asarray(keep, dtype=np.int64)


@dataclass
class Detection:
    cls: int
    label: str
    conf: float
    box: Tuple[float, float, float, float]   # x1, y1, x2, y2 in source-frame pixels


class YoloDetector:
    """YOLOv8/YOLO11 (and NMS-free YOLOv10/YOLO26) ONNX models.

    backend "ort": ONNX Runtime (Termux: pkg install python-onnxruntime). Uses the XNNPACK
                   provider (ARM-optimised) when available; NNAPI is opt-in via --ort-providers.
    backend "cv2": OpenCV DNN. No extra dependency; works in Pydroid 3 and Termux.
    backend "auto": ort if importable, else cv2."""

    MAX_WH = 7680.0   # class offset for class-aware NMS (as in Ultralytics)

    def __init__(self, model_path: str, backend: str = "auto", imgsz: int = 0, conf: float = 0.35,
                 iou: float = 0.45, max_det: int = 50, threads: int = 4,
                 ort_providers: str = "auto", opencl: bool = False) -> None:
        ext = os.path.splitext(model_path)[1].lower()
        if ext == ".pt":
            raise ValueError("PyTorch .pt weights need PyTorch, which these Android setups lack. On a PC run:\n"
                             "  yolo export model=%s format=onnx imgsz=320 opset=12 simplify=True\n"
                             "and pass the resulting .onnx file." % os.path.basename(model_path))
        if ext == ".tflite":
            raise ValueError("There is no maintained TFLite runtime for Termux/Pydroid Python. "
                             "Export ONNX instead (yolo export ... format=onnx).")
        if not os.path.isfile(model_path):
            raise FileNotFoundError("model not found: %s (export one as described at the top of this "
                                    "file, or pass --model \"\" to stream video without detection)" % model_path)
        self.model_path = model_path
        self.model_name = os.path.basename(model_path)
        self.conf_thres, self.iou_thres, self.max_det = conf, iou, max_det
        self.class_filter: Optional[np.ndarray] = None
        meta, file_shape = read_onnx_info(model_path)
        self.names = self._parse_names(meta)
        self.end2end = meta.get("end2end", "").strip().lower() == "true"
        self._sess = self._net = None

        backend = backend.lower()
        if backend == "auto":
            try:
                __import__("onnxruntime")
                backend = "ort"
            except ImportError:
                backend = "cv2"
        if backend == "ort":
            shape = self._init_ort(threads, ort_providers)
            cv2.setNumThreads(min(2, threads))   # OpenCV only does resize/convert work here
        elif backend == "cv2":
            shape = file_shape
            self._init_cv2(threads, opencl)
        else:
            raise ValueError("unknown backend %r (use auto, ort or cv2)" % backend)
        self.backend = backend

        h = w = None
        if shape and len(shape) == 4 and isinstance(shape[2], int) and isinstance(shape[3], int):
            h, w = shape[2], shape[3]
            if imgsz and (imgsz, imgsz) != (h, w):
                log.warning("--imgsz %d ignored: the model has a fixed %dx%d input", imgsz, w, h)
        else:
            size = imgsz
            if not size and meta.get("imgsz"):
                try:
                    v = ast.literal_eval(meta["imgsz"])
                    size = int(v[0] if isinstance(v, (list, tuple)) else v)
                except (ValueError, SyntaxError, TypeError, IndexError):
                    size = 0
            size = int(-(-(size or 640) // 32) * 32)   # round up to a multiple of the stride
            h = w = size
        self.input_hw = (int(h), int(w))

    @staticmethod
    def _parse_names(meta: Dict[str, str]) -> List[str]:
        raw = meta.get("names")
        if raw:
            try:
                obj = ast.literal_eval(raw)
                if isinstance(obj, dict):
                    return [str(obj[k]) for k in sorted(obj)]
                if isinstance(obj, (list, tuple)):
                    return [str(x) for x in obj]
            except (ValueError, SyntaxError):
                pass
        return list(COCO80)

    def _init_ort(self, threads: int, providers_spec: str):
        import onnxruntime as ort
        so = ort.SessionOptions()
        so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        so.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        so.inter_op_num_threads = 1
        # ORT worker threads spin-wait between runs by default. At 15 FPS that keeps cores busy
        # doing nothing, which on a phone just turns into heat.
        so.add_session_config_entry("session.intra_op.allow_spinning", "0")
        so.add_session_config_entry("session.inter_op.allow_spinning", "0")
        available = ort.get_available_providers()
        aliases = {"xnnpack": "XnnpackExecutionProvider", "nnapi": "NnapiExecutionProvider",
                   "nnapi-fp16": "NnapiExecutionProvider", "cpu": "CPUExecutionProvider"}
        wanted = ["xnnpack", "cpu"] if providers_spec in ("", "auto") else \
            [p.strip().lower() for p in providers_spec.split(",") if p.strip()]
        chosen: List[Tuple[str, Dict[str, str]]] = []
        for token in wanted:
            name = aliases.get(token, token)
            if name not in available:
                if providers_spec not in ("", "auto"):
                    log.warning("ONNX Runtime provider %s not available here (have: %s)", name, ", ".join(available))
                continue
            if any(n == name for n, _ in chosen):
                continue
            opts: Dict[str, str] = {}
            if name == "XnnpackExecutionProvider":
                opts = {"intra_op_num_threads": str(threads)}
            elif token == "nnapi-fp16":
                opts = {"flags": "NNAPI_FLAG_USE_FP16"}
            chosen.append((name, opts))
        if not any(n == "CPUExecutionProvider" for n, _ in chosen):
            chosen.append(("CPUExecutionProvider", {}))
        # With XNNPACK, ORT's own pool should be 1 thread and XNNPACK gets the cores.
        so.intra_op_num_threads = 1 if chosen[0][0] == "XnnpackExecutionProvider" else threads
        try:
            self._sess = ort.InferenceSession(self.model_path, sess_options=so,
                                              providers=[n for n, _ in chosen],
                                              provider_options=[o for _, o in chosen])
        except Exception as exc:
            if [n for n, _ in chosen] == ["CPUExecutionProvider"]:
                raise
            log.warning("ONNX Runtime with %s failed (%s); falling back to CPU", [n for n, _ in chosen], exc)
            so.intra_op_num_threads = threads
            self._sess = ort.InferenceSession(self.model_path, sess_options=so, providers=["CPUExecutionProvider"])
        inp = self._sess.get_inputs()[0]
        self._in_name = inp.name
        provs = ",".join(p.replace("ExecutionProvider", "") for p in self._sess.get_providers())
        self.backend_desc = "onnxruntime %s [%s]" % (ort.__version__, provs)
        return [d if isinstance(d, int) else None for d in inp.shape]

    def _init_cv2(self, threads: int, opencl: bool) -> None:
        cv2.setNumThreads(threads)
        try:
            self._net = cv2.dnn.readNetFromONNX(self.model_path)
        except cv2.error as exc:
            hint = "NMS-free (end2end) exports need ONNX Runtime or a newer OpenCV. " if self.end2end else ""
            raise ValueError("OpenCV %s DNN could not load %s. %sUse --backend ort (onnxruntime), or re-export: "
                             "yolo export model=yolov8n.pt format=onnx imgsz=320 opset=12"
                             % (cv2.__version__, self.model_name, hint)) from exc
        target = "CPU"   # the default target; not set explicitly (OpenCV 5's engine warns if you do)
        if opencl:
            if cv2.ocl.haveOpenCL():
                cv2.ocl.setUseOpenCL(True)
                self._net.setPreferableBackend(cv2.dnn.DNN_BACKEND_OPENCV)
                self._net.setPreferableTarget(cv2.dnn.DNN_TARGET_OPENCL_FP16)
                target = "OpenCL FP16"
            else:
                log.warning("OpenCL requested but not available; using the CPU")
        self.backend_desc = "opencv-dnn %s [%s]" % (cv2.__version__, target)

    def set_class_filter(self, classes: List[str]) -> None:
        ids = []
        for c in classes:
            c = c.strip()
            if not c:
                continue
            if c.isdigit():
                ids.append(int(c))
            elif c in self.names:
                ids.append(self.names.index(c))
            else:
                raise ValueError("unknown class %r (model classes: %s ...)" % (c, ", ".join(self.names[:12])))
        self.class_filter = np.asarray(sorted(set(ids)), dtype=np.int64) if ids else None

    def label(self, cls: int) -> str:
        return self.names[cls] if 0 <= cls < len(self.names) else "class%d" % cls

    def warmup(self, runs: int = 3) -> float:
        """Run a few inferences (the first ones allocate buffers) and return the median ms."""
        dummy = np.full((self.input_hw[0], self.input_hw[1], 3), 114, np.uint8)
        times = sorted(self.detect(dummy)[1] for _ in range(max(1, runs)))
        return times[len(times) // 2]

    def detect(self, image: np.ndarray) -> Tuple[List[Detection], float]:
        t0 = time.perf_counter()
        h0, w0 = image.shape[:2]
        img, r, padx, pady = letterbox(image, self.input_hw)
        blob = cv2.dnn.blobFromImage(img, scalefactor=1.0 / 255.0, swapRB=True)  # NCHW float32 RGB
        if self._sess is not None:
            out = self._sess.run(None, {self._in_name: blob})[0]
        else:
            self._net.setInput(blob)
            out = self._net.forward()
        dets = self._postprocess(np.asarray(out), r, padx, pady, w0, h0)
        return dets, (time.perf_counter() - t0) * 1000.0

    def _postprocess(self, out: np.ndarray, r: float, padx: int, pady: int, w0: int, h0: int) -> List[Detection]:
        p = out
        while p.ndim > 2:
            p = p[0]
        if p.ndim != 2 or p.size == 0:
            return []
        conf_thres = self.conf_thres
        if self.end2end or (p.shape[1] == 6 and p.shape[0] > 6):
            # NMS-free head (YOLOv10 / YOLO26): rows of x1, y1, x2, y2, score, class
            rows = p[p[:, 4] >= conf_thres]
            boxes = rows[:, :4].astype(np.float32)
            scores = rows[:, 4].astype(np.float32)
            cls = rows[:, 5].astype(np.int64)
            need_nms = False
        else:
            if p.shape[0] > p.shape[1]:       # (N, 4+nc) -> (4+nc, N)
                p = p.T
            class_scores = p[4:]
            if class_scores.shape[0] == 0:
                return []
            cls = class_scores.argmax(0)
            scores = class_scores[cls, np.arange(class_scores.shape[1])]
            keep = scores >= conf_thres
            if self.class_filter is not None:
                keep &= np.isin(cls, self.class_filter)
            if not keep.any():
                return []
            cls, scores = cls[keep], scores[keep].astype(np.float32)
            cx, cy, bw, bh = p[0, keep], p[1, keep], p[2, keep], p[3, keep]
            boxes = np.stack([cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2], axis=1).astype(np.float32)
            need_nms = True
        if self.class_filter is not None and not need_nms:
            m = np.isin(cls, self.class_filter)
            boxes, scores, cls = boxes[m], scores[m], cls[m]
        if not len(scores):
            return []
        if need_nms:
            if len(scores) > 3000:
                top = np.argsort(-scores)[:3000]
                boxes, scores, cls = boxes[top], scores[top], cls[top]
            keep_idx = nms(boxes + (cls[:, None] * self.MAX_WH), scores, self.iou_thres)
            boxes, scores, cls = boxes[keep_idx], scores[keep_idx], cls[keep_idx]
        else:
            order = np.argsort(-scores, kind="stable")
            boxes, scores, cls = boxes[order], scores[order], cls[order]
        boxes, scores, cls = boxes[:self.max_det], scores[:self.max_det], cls[:self.max_det]
        # undo the letterbox: input pixels -> source-frame pixels
        boxes[:, [0, 2]] = np.clip((boxes[:, [0, 2]] - padx) / r, 0, w0)
        boxes[:, [1, 3]] = np.clip((boxes[:, [1, 3]] - pady) / r, 0, h0)
        return [Detection(int(c), self.label(int(c)), float(s), (float(b[0]), float(b[1]), float(b[2]), float(b[3])))
                for b, s, c in zip(boxes, scores, cls)]


# =============================================================================================
# Drawing
# =============================================================================================
_PALETTE = [(56, 56, 255), (151, 157, 255), (31, 112, 255), (29, 178, 255), (49, 210, 207),
            (10, 249, 72), (23, 204, 146), (134, 219, 61), (52, 147, 26), (187, 212, 0),
            (168, 153, 44), (255, 194, 0), (147, 69, 52), (255, 115, 100), (236, 24, 0),
            (255, 56, 132), (133, 0, 82), (255, 56, 203), (200, 149, 255), (199, 55, 255)]  # BGR


def fit_width(img: np.ndarray, width: int) -> np.ndarray:
    h, w = img.shape[:2]
    if width <= 0 or w <= width:
        return img
    return cv2.resize(img, (width, max(1, int(round(h * width / w)))), interpolation=cv2.INTER_AREA)


def draw_detections(img: np.ndarray, dets: List[Detection], scale: float) -> None:
    h, w = img.shape[:2]
    fs = min(1.0, max(0.4, w / 1280.0))
    tk = 1 if w < 900 else 2
    for d in dets:
        x1, y1, x2, y2 = (int(round(v * scale)) for v in d.box)
        color = _PALETTE[d.cls % len(_PALETTE)]
        cv2.rectangle(img, (x1, y1), (x2, y2), color, 2)
        text = "%s %.2f" % (d.label, d.conf)
        (tw, th), base = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, fs, tk)
        bh = th + base + 4
        top = y1 - bh if y1 - bh >= 0 else y1
        cv2.rectangle(img, (x1, top), (min(x1 + tw + 4, w - 1), top + bh), color, -1)
        ink = (0, 0, 0) if 0.114 * color[0] + 0.587 * color[1] + 0.299 * color[2] > 150 else (255, 255, 255)
        cv2.putText(img, text, (x1 + 2, top + th + 2), cv2.FONT_HERSHEY_SIMPLEX, fs, ink, tk, cv2.LINE_AA)


def draw_hud(img: np.ndarray, text: str) -> None:
    """Status line in the bottom-left corner (box labels sit above boxes, so the top is busier)."""
    h = img.shape[0]
    fs = min(0.8, max(0.4, img.shape[1] / 1280.0))
    (tw, th), base = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, fs, 1)
    cv2.rectangle(img, (0, h - th - base - 8), (tw + 10, h), (0, 0, 0), -1)
    cv2.putText(img, text, (5, h - base - 4), cv2.FONT_HERSHEY_SIMPLEX, fs, (255, 255, 255), 1, cv2.LINE_AA)


# =============================================================================================
# Processing (governor + inference)
# =============================================================================================
_ROTATIONS = {90: cv2.ROTATE_90_CLOCKWISE, 180: cv2.ROTATE_180, 270: cv2.ROTATE_90_COUNTERCLOCKWISE}


@dataclass
class Packet:
    seq: int
    image: np.ndarray               # annotated frame, already scaled to --stream-width
    telemetry: Dict[str, Any]
    capture_mono: float


class ProcessingWorker(threading.Thread):
    """Pulls the newest frame, runs detection, draws, publishes a Packet. Rate-limited by an
    FPS target (scaled by the thermal governor) and a duty-cycle cap that forces idle time
    even when inference alone exceeds the frame budget (e.g. once the SoC throttles)."""

    def __init__(self, node: "EdgeNode") -> None:
        super().__init__(name="process", daemon=True)
        self.node = node
        self.rate = RateMeter()
        self.infer_ms: Optional[float] = None
        self.last_det_count = 0
        self.heartbeat = time.monotonic()
        self._pkt_seq = 0

    def run(self) -> None:
        n = self.node
        idle_ratio = (1.0 - n.cfg.max_duty) / n.cfg.max_duty
        last_seq, next_due = 0, time.monotonic()
        while not n.stop_event.is_set():
            self.heartbeat = time.monotonic()
            period = 1.0 / max(0.2, n.target_fps * n.thermal.scale)
            # A requested frame arrives with the camera's *next* frame, so ask one camera
            # interval early; otherwise 20 FPS from a 30 FPS sensor would land at ~17.
            cam_rate = n.camera.grab_rate.rate()
            lead = min(period, 1.0 / cam_rate) if cam_rate > 0.5 else 0.0
            delay = next_due - lead - time.monotonic()
            if delay > 0 and n.stop_event.wait(delay):
                break
            n.camera.request_frame()
            seq, frame = n.camera.frames.get_newer(last_seq, timeout=1.0)
            if frame is None:              # camera switching or down: just ask again
                next_due = time.monotonic()
                continue
            last_seq = seq
            t0 = time.monotonic()
            try:
                self._process(frame)
            except Exception:
                if throttle.ready("process", 10):
                    log.exception("Frame processing failed (continuing)")
            busy = time.monotonic() - t0
            # Duty-cycle cap: guaranteed idle time after every frame. When the SoC throttles and
            # inference slows down, this keeps the CPU from running flat out.
            if idle_ratio > 0 and n.stop_event.wait(busy * idle_ratio):
                break
            next_due = max(next_due + period, time.monotonic())   # keep the cadence, no catch-up bursts

    def _process(self, frame: Frame) -> None:
        n = self.node
        img = frame.image
        rotation = n.rotation_for(frame.camera_index)
        if rotation:
            img = cv2.rotate(img, _ROTATIONS[rotation])
        h0, w0 = img.shape[:2]
        dets: List[Detection] = []
        infer_ms = None
        detecting = n.detection_active()
        if detecting:
            try:
                dets, infer_ms = n.detector.detect(img)
                self.infer_ms = infer_ms if self.infer_ms is None else 0.8 * self.infer_ms + 0.2 * infer_ms
            except Exception:   # keep streaming video even if the model misbehaves
                if throttle.ready("detect", 10):
                    log.exception("Detection failed on a %dx%d frame (video keeps streaming)", w0, h0)
        self.last_det_count = len(dets)
        out = fit_width(img, n.cfg.stream_width)
        scale = out.shape[1] / float(w0)
        draw_detections(out, dets, scale)
        spec = n.camera.specs.get(frame.camera_index)
        cam_name = spec.name if spec else str(frame.camera_index)
        eff_fps = n.target_fps * n.thermal.scale
        if n.cfg.hud:
            parts = ["CAM %d %s" % (frame.camera_index, cam_name), "%.1f fps" % self.rate.rate()]
            if detecting and infer_ms is not None:
                parts.append("%.0f ms" % infer_ms)
            elif n.detector is not None:
                parts.append("DETECTION PAUSED" + (" (HOT)" if n.thermal.critical else ""))
            if n.thermal.temp_c is not None:
                parts.append("%.1fC" % n.thermal.temp_c)
            draw_hud(out, " | ".join(parts))
        self._pkt_seq += 1
        telemetry = {
            "type": "frame",
            "node_id": n.cfg.node_id,
            "seq": self._pkt_seq,
            "frame_id": frame.seq,
            "ts": round(frame.wall_ts, 4),
            "camera_index": frame.camera_index,
            "camera_name": cam_name,
            "rotation": rotation,
            "detection_enabled": detecting,
            "inference_ms": round(infer_ms, 1) if infer_ms is not None else None,
            "frame_size": [int(out.shape[1]), int(out.shape[0])],
            "source_size": [int(w0), int(h0)],
            "fps": {"capture": round(n.camera.grab_rate.rate(), 1), "process": round(self.rate.rate(), 1),
                    "target": round(eff_fps, 1)},
            "temp_c": round(n.thermal.temp_c, 1) if n.thermal.temp_c is not None else None,
            "cmd_port": n.cfg.cmd_port,
            "detections": [
                {"cls": d.cls, "label": d.label, "conf": round(d.conf, 3),
                 "bbox": [int(round(v)) for v in d.box],
                 "bbox_norm": [round(d.box[0] / w0, 4), round(d.box[1] / h0, 4),
                               round(d.box[2] / w0, 4), round(d.box[3] / h0, 4)]}
                for d in dets
            ],
        }
        n.packets.put(Packet(self._pkt_seq, out, telemetry, frame.mono_ts))
        self.rate.tick()


# =============================================================================================
# Streaming to the ground station
# =============================================================================================
class JpegEncoder:
    """Encodes each packet at most once, however many consumers (sender, browser viewers)."""

    def __init__(self, quality: int) -> None:
        self.quality = quality
        self._lock = threading.Lock()
        self._seq = -1
        self._data = b""

    def encode(self, pkt: Packet) -> bytes:
        with self._lock:
            if pkt.seq != self._seq:
                ok, buf = cv2.imencode(".jpg", pkt.image, [int(cv2.IMWRITE_JPEG_QUALITY), int(self.quality)])
                if not ok:
                    raise RuntimeError("JPEG encoding failed")
                self._seq, self._data = pkt.seq, buf.tobytes()
            return self._data


def pack_message(meta: Dict[str, Any], jpeg: bytes = b"") -> bytes:
    body = json.dumps(meta, separators=(",", ":")).encode("utf-8")
    flags = 0
    if len(body) > 512:
        packed = zlib.compress(body, 3)
        if len(packed) < len(body):
            body, flags = packed, FLAG_JSON_ZLIB
    return HEADER.pack(MAGIC, PROTO_VERSION, flags, 0, len(body), len(jpeg)) + body + jpeg


def build_multipart(meta: Dict[str, Any], jpeg: bytes, boundary: str) -> bytes:
    b = boundary.encode("ascii")
    return b"".join([
        b"--" + b + b'\r\nContent-Disposition: form-data; name="telemetry"\r\n'
        b"Content-Type: application/json\r\n\r\n" + json.dumps(meta, separators=(",", ":")).encode("utf-8") + b"\r\n",
        b"--" + b + b'\r\nContent-Disposition: form-data; name="frame"; filename="frame.jpg"\r\n'
        b"Content-Type: image/jpeg\r\n\r\n" + jpeg + b"\r\n",
        b"--" + b + b"--\r\n",
    ])


class StreamSender(threading.Thread):
    """Pushes the newest packet to the ground station; reconnects with backoff. A small socket
    send buffer keeps at most a few frames in flight, so a weak Wi-Fi link shows up as a
    lower frame rate rather than as seconds of lag."""

    def __init__(self, node: "EdgeNode") -> None:
        super().__init__(name="sender", daemon=True)
        self.node = node
        cfg = node.cfg
        self.host, self.port = cfg.server_host, cfg.server_port
        self.transport = cfg.transport
        self.connected = False
        self.last_error = ""
        self.sent_rate = RateMeter()
        self.byte_rate = RateMeter()
        self.heartbeat = time.monotonic()
        self._sock: Optional[socket.socket] = None
        self._http: Optional[http.client.HTTPConnection] = None
        self._boundary = uuid.uuid4().hex
        self._connected_at = 0.0
        self._flaps = 0   # consecutive connections that died within seconds (e.g. token mismatch)

    @property
    def target(self) -> str:
        return "%s:%d" % (self.host, self.port)

    def run(self) -> None:
        n = self.node
        last_seq, fails = 0, 0
        while not n.stop_event.is_set():
            self.heartbeat = time.monotonic()
            if not self.connected:
                retries = fails + self._flaps
                if retries and n.stop_event.wait(min(0.5 * 2 ** (retries - 1), 10.0)):
                    break
                if not self._connect():
                    fails += 1
                    continue
                fails = 0
            seq, pkt = n.packets.get_newer(last_seq, timeout=0.5)
            if pkt is None:
                continue
            last_seq = seq
            try:
                jpeg = n.encoder.encode(pkt)
            except (RuntimeError, cv2.error) as exc:
                if throttle.ready("encode", 10):
                    log.error("JPEG encoding failed: %s", exc)
                continue
            try:
                nbytes = self._send(pkt, jpeg)
                self.sent_rate.tick()
                self.byte_rate.tick(nbytes)
            except (OSError, http.client.HTTPException) as exc:
                self._disconnect("send failed: %s" % (str(exc) or exc.__class__.__name__))
        self._disconnect(None)

    def _connect(self) -> bool:
        cfg = self.node.cfg
        try:
            if self.transport == "tcp":
                sock = socket.create_connection((self.host, self.port), timeout=3.0)
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, cfg.sndbuf_kb * 1024)
                sock.settimeout(5.0)
                hello = {"type": "hello", "node_id": cfg.node_id, "version": __version__,
                         "cmd_port": cfg.cmd_port, "token": cfg.token or None,
                         "cameras": {str(i): s.name for i, s in sorted(self.node.camera.specs.items())}}
                sock.sendall(pack_message(hello))
                self._sock = sock
            else:
                conn = http.client.HTTPConnection(self.host, self.port, timeout=5.0)
                conn.connect()
                conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                self._http = conn
        except OSError as exc:
            self.last_error = "connect to %s failed: %s" % (self.target, exc)
            if throttle.ready("connect", 15):
                log.warning("Stream: %s (retrying)", self.last_error)
            return False
        self.connected = True
        self._connected_at = time.monotonic()
        if not self._flaps or throttle.ready("stream-connected", 30):
            log.info("Stream: connected to %s (%s)", self.target, self.transport)
        return True

    def _disconnect(self, reason: Optional[str]) -> None:
        if self.connected and reason:
            short_lived = time.monotonic() - self._connected_at < 3.0
            self._flaps = self._flaps + 1 if short_lived else 0
            if short_lived:
                reason += " right after connecting (does --token match the ground station's?)"
            self.last_error = reason
            if self._flaps <= 1 or throttle.ready("stream-drop", 30):
                log.warning("Stream: %s; reconnecting", reason)
        self.connected = False
        for closer in (self._sock, self._http):
            if closer is not None:
                try:
                    closer.close()
                except OSError:
                    pass
        self._sock = self._http = None

    def _send(self, pkt: Packet, jpeg: bytes) -> int:
        meta = dict(pkt.telemetry)
        meta["sent_ts"] = round(time.time(), 4)
        meta["pipeline_ms"] = round((time.monotonic() - pkt.capture_mono) * 1000.0, 1)
        meta["jpeg_bytes"] = len(jpeg)
        if self.transport == "tcp":
            data = pack_message(meta, jpeg)
            self._sock.sendall(data)
            return len(data)
        cfg = self.node.cfg
        body = build_multipart(meta, jpeg, self._boundary)
        headers = {"Content-Type": "multipart/form-data; boundary=" + self._boundary,
                   "Content-Length": str(len(body)), "X-Node-Id": cfg.node_id}
        if cfg.token:
            headers["X-Auth-Token"] = cfg.token
        self._http.request("POST", cfg.http_path, body=body, headers=headers)
        resp = self._http.getresponse()
        resp.read()
        if resp.status >= 400:
            # keep the connection: the server is up, it just rejected this frame
            if throttle.ready("http-status", 15):
                log.warning("Stream: server answered HTTP %d %s", resp.status, resp.reason)
            self.last_error = "HTTP %d %s" % (resp.status, resp.reason)
            if resp.status in (401, 403):
                self.node.stop_event.wait(2.0)   # wrong token: don't hammer the server
        return len(body)


# =============================================================================================
# Command server
# =============================================================================================
def parse_command(raw: str) -> Tuple[Optional[str], Any]:
    """Normalise a command string. Returns (action, argument) or (None, normalised_text)."""
    c = re.sub(r"[\s\-:=]+", "_", str(raw).strip()).upper().strip("_")
    m = re.fullmatch(r"(?:SWITCH_?)?CAM(?:ERA)?_?(\d{1,2})", c)
    if m:
        return "switch", int(m.group(1))
    if c in ("NEXT_CAM", "NEXT_CAMERA", "CYCLE_CAM"):
        return "next", None
    if c in ("PAUSE_DETECTION", "PAUSE", "DETECTION_OFF", "STOP_DETECTION"):
        return "detect", False
    if c in ("RESUME_DETECTION", "RESUME", "DETECTION_ON", "START_DETECTION"):
        return "detect", True
    if c in ("TOGGLE_DETECTION", "TOGGLE"):
        return "toggle", None
    m = re.fullmatch(r"SET_FPS_?(\d+(?:\.\d+)?)", c)
    if m:
        return "fps", float(m.group(1))
    m = re.fullmatch(r"SET_(?:JPEG_)?QUALITY_?(\d{1,3})", c)
    if m:
        return "quality", int(m.group(1))
    m = re.fullmatch(r"SET_CONF(?:IDENCE)?_?(\d*\.?\d+)", c)
    if m:
        v = float(m.group(1))
        return "conf", v / 100.0 if v > 1.0 else v
    if c in ("STATUS", "PING"):
        return c.lower(), None
    if c in ("SHUTDOWN", "STOP_NODE", "QUIT"):
        return "shutdown", None
    return None, c


class _CommandHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    block_on_close = False   # don't wait for idle keep-alive clients on shutdown

    def __init__(self, addr, handler, node: "EdgeNode") -> None:
        self.node = node
        super().__init__(addr, handler)


CONTROL_PAGE = """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Pixel Node</title>
<style>
:root{color-scheme:dark}
body{margin:0;font:14px/1.4 system-ui,sans-serif;background:#0d0f12;color:#e6e6e6}
main{max-width:960px;margin:0 auto;padding:12px 16px}
h1{font-size:16px;margin:4px 0 10px}
img{display:block;width:100%;min-height:120px;background:#000;border-radius:8px}
.row{display:flex;flex-wrap:wrap;gap:6px;margin:10px 0}
button{font:inherit;padding:8px 12px;border:1px solid #2b3240;border-radius:8px;background:#1a1f29;color:#e6e6e6}
button.on{background:#2557d6;border-color:#2557d6}
pre{background:#000;padding:10px;border-radius:8px;overflow:auto;font-size:12px;max-height:45vh}
</style></head><body><main>
<h1>Pixel Node <span id="nid"></span></h1>
<img id="live" alt="live stream">
<div class="row" id="cams"></div>
<div class="row">
<button data-c="PAUSE_DETECTION">Pause detection</button><button data-c="RESUME_DETECTION">Resume detection</button>
<button data-c="SET_FPS_10">10 FPS</button><button data-c="SET_FPS_15">15 FPS</button><button data-c="SET_FPS_20">20 FPS</button>
</div>
<pre id="out">loading...</pre>
</main><script>
const tok=new URLSearchParams(location.search).get("token")||"";
const q=u=>u+(tok?(u.includes("?")?"&":"?")+"token="+encodeURIComponent(tok):"");
const out=document.getElementById("out"),box=document.getElementById("cams");
document.getElementById("live").src=q("/stream.mjpg");
for(const [i,name] of __CAMS__){const b=document.createElement("button");b.textContent=i+" "+name;b.dataset.c="SWITCH_CAM_"+i;b.dataset.cam=i;box.appendChild(b);}
async function send(c){out.textContent=c+" ...";try{const r=await fetch(q("/cmd?c="+encodeURIComponent(c)));out.textContent=JSON.stringify(await r.json(),null,1);}catch(e){out.textContent=String(e);}}
document.addEventListener("click",e=>{const c=e.target.dataset&&e.target.dataset.c;if(c)send(c);});
async function poll(){try{const s=await(await fetch(q("/status"))).json();document.getElementById("nid").textContent=s.node_id;
for(const b of box.children)b.classList.toggle("on",String(s.camera.active)===b.dataset.cam);}catch(e){}}
setInterval(poll,2000);poll();
</script></body></html>"""


class CommandHandler(BaseHTTPRequestHandler):
    server_version = "PixelNode/" + __version__
    protocol_version = "HTTP/1.1"
    timeout = 15   # per-connection socket timeout: slow or idle clients cannot pin a thread

    def handle(self) -> None:
        threading.current_thread().name = "http"
        super().handle()

    def log_message(self, fmt: str, *args: Any) -> None:
        log.debug("http %s %s", self.address_string(), fmt % args)

    def _send(self, code: int, body: bytes, ctype: str) -> None:
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json(self, code: int, obj: Any) -> None:
        self._send(code, json.dumps(obj).encode("utf-8"), "application/json")

    def _authorized(self, query: Dict[str, List[str]]) -> bool:
        token = self.server.node.cfg.token
        if not token:
            return True
        given = self.headers.get("X-Auth-Token") or (query.get("token") or [""])[0]
        auth = self.headers.get("Authorization", "")
        if not given and auth.lower().startswith("bearer "):
            given = auth[7:].strip()
        return hmac.compare_digest(given.encode("utf-8"), token.encode("utf-8"))

    def do_GET(self) -> None:
        self._dispatch(None)

    def do_HEAD(self) -> None:
        self._dispatch(None)

    def do_POST(self) -> None:
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = -1
        if length < 0 or length > 64 * 1024:
            self.close_connection = True
            return self._json(413, {"ok": False, "error": "body too large"})
        self._dispatch(self.rfile.read(length) if length else b"")

    def _dispatch(self, body: Optional[bytes]) -> None:
        node = self.server.node
        url = urlparse(self.path)
        query = parse_qs(url.query)
        path = url.path.rstrip("/") or "/"
        if path == "/health":
            return self._json(200, {"ok": True, "node_id": node.cfg.node_id})
        if not self._authorized(query):
            return self._json(401, {"ok": False, "error": "missing or wrong token"})
        if path == "/status":
            return self._json(200, node.status())
        if path == "/cmd":
            if self.command == "HEAD":   # HEAD must not have side effects
                return self._json(405, {"ok": False, "error": "use GET or POST"})
            cmd = (query.get("c") or query.get("cmd") or [""])[0]
            if not cmd and body:
                text = body.decode("utf-8", "replace").strip()
                if text.startswith("{"):
                    try:
                        cmd = str(json.loads(text).get("cmd", ""))
                    except (ValueError, AttributeError):
                        cmd = ""
                else:
                    cmd = text
            if not cmd:
                return self._json(400, {"ok": False, "error": "no command; use ?c=SWITCH_CAM_1 or a POST body"})
            result = node.execute(cmd)
            code = 200 if result["ok"] else (400 if result.get("error") == "unknown command" else 409)
            return self._json(code, result)
        if path in ("/snapshot.jpg", "/snapshot"):
            _, pkt = node.packets.peek()
            if pkt is None:
                return self._json(503, {"ok": False, "error": "no frame yet"})
            return self._send(200, node.encoder.encode(pkt), "image/jpeg")
        if path in ("/stream.mjpg", "/stream"):
            return self._mjpeg()
        if path == "/":
            cams = json.dumps([[i, s.name] for i, s in sorted(node.camera.specs.items())]).replace("<", "\\u003c")
            return self._send(200, CONTROL_PAGE.replace("__CAMS__", cams).encode("utf-8"), "text/html; charset=utf-8")
        return self._json(404, {"ok": False, "error": "not found",
                                "endpoints": ["/", "/cmd", "/status", "/snapshot.jpg", "/stream.mjpg", "/health"]})

    def _mjpeg(self) -> None:
        node = self.server.node
        if not node.viewer_enter():
            return self._json(503, {"ok": False, "error": "too many viewers"})
        self.close_connection = True
        try:
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=pxnframe")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            if self.command == "HEAD":
                return
            last = 0
            while not node.stop_event.is_set():
                seq, pkt = node.packets.get_newer(last, timeout=1.0)
                if pkt is None:
                    continue
                last = seq
                jpg = node.encoder.encode(pkt)
                self.wfile.write(b"--pxnframe\r\nContent-Type: image/jpeg\r\nContent-Length: "
                                 + str(len(jpg)).encode("ascii") + b"\r\n\r\n" + jpg + b"\r\n")
        except (OSError, RuntimeError):
            pass   # viewer went away
        finally:
            node.viewer_exit()


# =============================================================================================
# Node
# =============================================================================================
class EdgeNode:
    def __init__(self, cfg: argparse.Namespace) -> None:
        self.cfg = cfg
        self.stop_event = threading.Event()
        self.started_at = time.time()
        self.exit_code = 0
        self.detection_enabled = not cfg.start_paused
        self.target_fps = float(cfg.fps)
        self._viewers = 0
        self._viewer_lock = threading.Lock()

        self.detector: Optional[YoloDetector] = None
        if cfg.model:
            self.detector = YoloDetector(cfg.model, backend=cfg.backend, imgsz=cfg.imgsz, conf=cfg.conf,
                                         iou=cfg.iou, max_det=cfg.max_det, threads=cfg.threads,
                                         ort_providers=cfg.ort_providers, opencl=cfg.opencl)
            if cfg.classes:
                self.detector.set_class_filter(cfg.classes.split(","))
            ms = self.detector.warmup()
            log.info("Model %s: %s, input %dx%d, %d classes, %.1f ms/inference",
                     self.detector.model_name, self.detector.backend_desc, self.detector.input_hw[1],
                     self.detector.input_hw[0], len(self.detector.names), ms)
        else:
            cv2.setNumThreads(min(2, cfg.threads))
            log.warning("No --model given: streaming video without detection")

        self.camera = CameraManager(cfg.cameras, cfg.camera, cfg.width, cfg.height, cfg.camera_fps,
                                    self.stop_event, cfg.capture_mode)
        self.thermal = ThermalMonitor(self.stop_event, cfg.temp_soft, cfg.temp_hard, cfg.temp_critical,
                                      cfg.min_fps_scale, cfg.thermal_interval, cfg.thermal_file or [])
        self.packets = LatestSlot()
        self.encoder = JpegEncoder(cfg.jpeg_quality)
        self.processor = ProcessingWorker(self)
        self.sender = StreamSender(self) if cfg.server_host else None
        self.http: Optional[_CommandHTTPServer] = None
        self._http_thread: Optional[threading.Thread] = None

    # ---- lifecycle ---------------------------------------------------------------------------
    def start(self) -> None:
        # Bind first so a busy port fails fast, before the camera is opened.
        self.http = _CommandHTTPServer((self.cfg.cmd_host, self.cfg.cmd_port), CommandHandler, self)
        self._http_thread = threading.Thread(target=self.http.serve_forever, kwargs={"poll_interval": 0.5},
                                             name="commands", daemon=True)
        self.camera.start()
        self.thermal.start()
        self.processor.start()
        if self.sender:
            self.sender.start()
        self._http_thread.start()
        log.info("Commands: http://%s:%d/ (%s)", _local_ip() if self.cfg.cmd_host in ("0.0.0.0", "") else self.cfg.cmd_host,
                 self.cfg.cmd_port, "token required" if self.cfg.token else "NO TOKEN - anyone on the network can control this node")
        if self.sender:
            log.info("Stream: %s to %s", self.cfg.transport.upper(), self.sender.target)

    def run(self) -> int:
        core = [self.camera, self.processor] + ([self.sender] if self.sender else []) + [self._http_thread]
        next_stats = time.monotonic() + self.cfg.stats_interval
        while not self.stop_event.wait(0.5):
            for t in core:
                if not t.is_alive():
                    log.critical("Thread '%s' died; exiting so a supervisor can restart the node", t.name)
                    self.exit_code = 1
                    self.stop_event.set()
                    break
            if self.cfg.stats_interval > 0 and time.monotonic() >= next_stats:
                next_stats = time.monotonic() + self.cfg.stats_interval
                log.info(self.stats_line())
        return self.exit_code

    def shutdown(self) -> None:
        self.stop_event.set()
        if self.http is not None:
            if self._http_thread is not None and self._http_thread.is_alive():
                self.http.shutdown()   # only valid while serve_forever() runs, else it blocks forever
            self.http.server_close()
        for t in (self.processor, self.sender, self.camera, self.thermal):
            if t is not None and t.is_alive():
                t.join(timeout=6.0)
                if t.is_alive():
                    log.warning("Thread '%s' did not stop in time", t.name)
        log.info("Stopped")

    # ---- state -------------------------------------------------------------------------------
    def rotation_for(self, camera_index: int) -> int:
        default, per_camera = self.cfg.rotation
        return per_camera.get(camera_index, default)

    def detection_active(self) -> bool:
        return self.detector is not None and self.detection_enabled and not self.thermal.critical

    def viewer_enter(self) -> bool:
        with self._viewer_lock:
            if self._viewers >= self.cfg.max_viewers:
                return False
            self._viewers += 1
            return True

    def viewer_exit(self) -> None:
        with self._viewer_lock:
            self._viewers -= 1

    def execute(self, raw: str) -> Dict[str, Any]:
        action, arg = parse_command(raw)
        ok, msg, extra = True, "", {}
        if action is None:
            return {"ok": False, "error": "unknown command", "command": raw,
                    "help": "SWITCH_CAM_<n> NEXT_CAM PAUSE_DETECTION RESUME_DETECTION TOGGLE_DETECTION "
                            "SET_FPS_<n> SET_QUALITY_<n> SET_CONF_<x> STATUS PING SHUTDOWN"}
        log.info("Command: %s", raw.strip())
        if action == "switch":
            ok, msg = self.camera.switch(arg)
        elif action == "next":
            ok, msg = self._next_camera()
        elif action in ("detect", "toggle"):
            if self.detector is None:
                ok, msg = False, "no model loaded (start with --model)"
            else:
                self.detection_enabled = (not self.detection_enabled) if action == "toggle" else arg
                msg = "detection %s" % ("enabled" if self.detection_enabled else "paused")
        elif action == "fps":
            self.target_fps = min(60.0, max(0.5, arg))
            msg = "target FPS %.1f" % self.target_fps
        elif action == "quality":
            self.encoder.quality = min(100, max(10, arg))
            msg = "JPEG quality %d" % self.encoder.quality
        elif action == "conf":
            if self.detector is None:
                ok, msg = False, "no model loaded"
            else:
                self.detector.conf_thres = min(0.95, max(0.05, arg))
                msg = "confidence threshold %.2f" % self.detector.conf_thres
        elif action in ("status", "ping"):
            msg = "pong" if action == "ping" else "ok"
        elif action == "shutdown":
            if self.cfg.allow_remote_shutdown:
                msg = "shutting down"
                threading.Timer(0.5, self.stop_event.set).start()
            else:
                ok, msg = False, "remote shutdown disabled (start with --allow-remote-shutdown)"
        result = {"ok": ok, "command": raw.strip(), "message": msg, "status": self.status()}
        result.update(extra)
        if not ok:
            log.warning("Command %s failed: %s", raw.strip(), msg)
        return result

    def _next_camera(self) -> Tuple[bool, str]:
        order = sorted(self.camera.specs)
        current = self.camera.active_index
        start = order.index(current) if current in order else -1
        candidates = [order[(start + k) % len(order)] for k in range(1, len(order) + 1)]
        candidates = [c for c in candidates if c != current]
        if not candidates:
            return False, "only one camera is configured"
        return self.camera.switch_any(candidates)

    def status(self) -> Dict[str, Any]:
        cam, det, th, snd = self.camera, self.detector, self.thermal, self.sender
        return {
            "node_id": self.cfg.node_id,
            "version": __version__,
            "uptime_s": round(time.time() - self.started_at, 1),
            "camera": {
                "active": cam.active_index, "target": cam.target_index,
                "info": cam.info if cam.active_index is not None else None,
                "grab_fps": round(cam.grab_rate.rate(), 1), "decode_fps": round(cam.decode_rate.rate(), 1),
                "configured": {str(i): {"name": s.name, "source": str(s.source)} for i, s in sorted(cam.specs.items())},
            },
            "detection": {
                "enabled": self.detection_enabled, "active": self.detection_active(),
                "thermal_paused": th.critical,
                "backend": det.backend_desc if det else None, "model": det.model_name if det else None,
                "input_size": [det.input_hw[1], det.input_hw[0]] if det else None,
                "conf": det.conf_thres if det else None,
                "inference_ms": round(self.processor.infer_ms, 1) if self.processor.infer_ms is not None else None,
                "last_count": self.processor.last_det_count,
            },
            "pipeline": {
                "target_fps": self.target_fps, "effective_fps_target": round(self.target_fps * th.scale, 2),
                "process_fps": round(self.processor.rate.rate(), 1), "max_duty": self.cfg.max_duty,
            },
            "stream": None if snd is None else {
                "transport": snd.transport, "server": snd.target, "connected": snd.connected,
                "sent_fps": round(snd.sent_rate.rate(), 1),
                "mbit_s": round(snd.byte_rate.rate() * 8 / 1e6, 2), "last_error": snd.last_error or None,
            },
            "jpeg": {"quality": self.encoder.quality, "stream_width": self.cfg.stream_width},
            "thermal": {"temp_c": round(th.temp_c, 1) if th.temp_c is not None else None,
                        "source": th.source, "fps_scale": round(th.scale, 2), "critical": th.critical},
            "viewers": self._viewers,
        }

    def stats_line(self) -> str:
        cam, info = self.camera, self.camera.info
        parts = []
        if cam.active_index is None:
            parts.append("cam %d DOWN" % cam.target_index)
        else:
            res = info.get("resolution", [0, 0])
            parts.append("cam %d (%s) %dx%d grab %.0f/s" % (cam.active_index, info.get("name"), res[0], res[1],
                                                           cam.grab_rate.rate()))
        parts.append("proc %.1f/s (target %.1f)" % (self.processor.rate.rate(), self.target_fps * self.thermal.scale))
        if self.detection_active():
            if self.processor.infer_ms is not None:
                parts.append("infer %.0f ms, %d dets" % (self.processor.infer_ms, self.processor.last_det_count))
        elif self.detector is not None:
            parts.append("detection paused" + (" (thermal)" if self.thermal.critical else ""))
        if self.sender:
            parts.append("tx %.1f/s %.2f Mbit/s %s" % (self.sender.sent_rate.rate(), self.sender.byte_rate.rate() * 8 / 1e6,
                                                     "ok" if self.sender.connected else "DISCONNECTED"))
        if self.thermal.temp_c is not None:
            parts.append("%.1fC x%.2f" % (self.thermal.temp_c, self.thermal.scale))
        return " | ".join(parts)


# =============================================================================================
# CLI
# =============================================================================================
def _local_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("10.255.255.255", 1))   # no packet is sent; just picks the LAN interface
            return s.getsockname()[0]
        finally:
            s.close()
    except OSError:
        return "127.0.0.1"


def _parse_server(value: str) -> Tuple[str, int]:
    host, sep, port = value.rpartition(":")
    if not sep or not port.isdigit():
        host, port = value, "5600"
    return host.strip("[]"), int(port)


def _parse_cameras(values: Optional[List[str]]) -> Dict[int, CameraSpec]:
    if not values:
        return {i: CameraSpec(i, name, i) for i, name in DEFAULT_CAMERA_NAMES.items()}
    specs: Dict[int, CameraSpec] = {}
    for v in values:
        left, sep, src = v.partition("=")
        idx_s, _, name = left.partition(":")
        if not sep or not idx_s.strip().isdigit() or not src.strip():
            raise SystemExit("--cam expects INDEX[:NAME]=SOURCE, e.g. 0:main=0 or 2:wide=http://127.0.0.1:8080/video (got %r)" % v)
        idx, src = int(idx_s), src.strip()
        source: Any = int(src) if src.isdigit() else src
        specs[idx] = CameraSpec(idx, name.strip() or DEFAULT_CAMERA_NAMES.get(idx, "cam%d" % idx), source)
    return specs


def _parse_rotation(values: Optional[List[str]]) -> Tuple[int, Dict[int, int]]:
    default, per_camera = 0, {}
    for v in values or []:
        idx, sep, deg = v.partition("=")
        if not sep:
            idx, deg = "", idx
        try:
            d = int(deg) % 360
        except ValueError:
            d = -1
        if d not in (0, 90, 180, 270) or (idx and not idx.strip().isdigit()):
            raise SystemExit("--rotate expects 0/90/180/270 or INDEX=DEG, e.g. --rotate 1=270 (got %r)" % v)
        if idx:
            per_camera[int(idx)] = d
        else:
            default = d
    return default, per_camera


def _resolve(path: str) -> str:
    """Relative paths are tried against the working directory, then the script's directory
    (Pydroid 3 often starts scripts with an unexpected working directory)."""
    if not path or os.path.isabs(path) or os.path.exists(path):
        return path
    alt = os.path.join(os.path.dirname(os.path.abspath(__file__)), path)
    return alt if os.path.exists(alt) else path


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Edge vision node for Android phones (camera + YOLO + streaming + remote commands).",
                                formatter_class=argparse.ArgumentDefaultsHelpFormatter)
    g = p.add_argument_group("camera")
    g.add_argument("--cam", action="append", metavar="INDEX[:NAME]=SOURCE",
                   help="map a camera index to a source: device index, stream URL or video file. Repeatable. "
                        "Default: 0:main=0 1:front=1 2:ultrawide=2 3:telephoto=3")
    g.add_argument("--camera", type=int, default=0, help="camera index to start with")
    g.add_argument("--width", type=int, default=1280, help="requested capture width (device cameras)")
    g.add_argument("--height", type=int, default=720, help="requested capture height (device cameras)")
    g.add_argument("--camera-fps", type=int, default=30, help="requested sensor frame rate (device cameras)")
    g.add_argument("--capture-mode", choices=["auto", "grab", "read"], default="auto",
                   help="auto: grab every frame, decode only when needed (falls back to read)")
    g.add_argument("--rotate", action="append", metavar="DEG|INDEX=DEG",
                   help="rotate frames clockwise by 90/180/270 before detection, for all cameras or one "
                        "(e.g. --rotate 90 --rotate 1=270). Phones mounted in portrait usually need this.")
    g.add_argument("--probe", type=int, nargs="?", const=5, default=None, metavar="MAX_INDEX",
                   help="list which device indexes open, then exit")

    g = p.add_argument_group("detection")
    g.add_argument("--model", default="yolov8n.onnx", help="YOLO ONNX model; empty string streams video only")
    g.add_argument("--backend", choices=["auto", "ort", "cv2"], default="auto", help="inference engine")
    g.add_argument("--ort-providers", default="auto",
                   help="ONNX Runtime providers in order, e.g. xnnpack,cpu or nnapi,xnnpack,cpu (nnapi-fp16 for FP16)")
    g.add_argument("--opencl", action="store_true", help="try OpenCV DNN on the GPU via OpenCL (cv2 backend)")
    g.add_argument("--imgsz", type=int, default=0, help="input size for dynamic-shape models (0 = from the model)")
    g.add_argument("--conf", type=float, default=0.35, help="confidence threshold")
    g.add_argument("--iou", type=float, default=0.45, help="NMS IoU threshold")
    g.add_argument("--max-det", type=int, default=50, help="maximum detections per frame")
    g.add_argument("--classes", default="", help="only report these classes, e.g. person,car or 0,2")
    g.add_argument("--threads", type=int, default=4, help="inference threads (Tensor G2: try 2 and 4)")
    g.add_argument("--start-paused", action="store_true", help="start with detection paused")
    g.add_argument("--bench", type=int, default=0, metavar="N", help="time N inferences, print stats and exit")

    g = p.add_argument_group("pipeline and thermals")
    g.add_argument("--fps", type=float, default=15.0, help="target processing/stream frame rate")
    g.add_argument("--max-duty", type=float, default=0.8,
                   help="max fraction of time the processing thread may be busy (forces idle time when hot)")
    g.add_argument("--temp-soft", type=float, default=40.0, help="start lowering FPS at this temperature (C)")
    g.add_argument("--temp-hard", type=float, default=46.0, help="FPS reaches --min-fps-scale at this temperature")
    g.add_argument("--temp-critical", type=float, default=50.0, help="pause detection at this temperature")
    g.add_argument("--min-fps-scale", type=float, default=0.4, help="lowest FPS scale applied by the governor")
    g.add_argument("--thermal-file", action="append", metavar="PATH", help="temperature file to read (repeatable)")
    g.add_argument("--thermal-interval", type=float, default=10.0, help="seconds between temperature reads")

    g = p.add_argument_group("network")
    g.add_argument("--server", default="", metavar="HOST[:PORT]", help="ground station to stream to (default port 5600)")
    g.add_argument("--transport", choices=["tcp", "http"], default="tcp", help="stream protocol")
    g.add_argument("--http-path", default="/ingest", help="URL path for --transport http")
    g.add_argument("--stream-width", type=int, default=640, help="width of streamed frames (0 = full size)")
    g.add_argument("--jpeg-quality", type=int, default=70, help="JPEG quality 10-100")
    g.add_argument("--sndbuf-kb", type=int, default=256, help="socket send buffer; small = low latency on weak Wi-Fi")
    g.add_argument("--cmd-host", default="0.0.0.0", help="address for the command/viewer HTTP server")
    g.add_argument("--cmd-port", type=int, default=8765, help="port for the command/viewer HTTP server")
    g.add_argument("--token", default=os.environ.get("PIXEL_NODE_TOKEN", ""),
                   help="shared secret for commands, viewer and stream (env PIXEL_NODE_TOKEN)")
    g.add_argument("--max-viewers", type=int, default=2, help="max simultaneous browser MJPEG viewers")
    g.add_argument("--allow-remote-shutdown", action="store_true", help="accept the SHUTDOWN command")

    g = p.add_argument_group("misc")
    g.add_argument("--node-id", default="pixel7pro", help="name reported in telemetry")
    g.add_argument("--no-hud", dest="hud", action="store_false", help="don't draw the status line on frames")
    g.add_argument("--stats-interval", type=float, default=10.0, help="seconds between status log lines (0 = off)")
    g.add_argument("--no-wake-lock", dest="wake_lock", action="store_false", help="don't call termux-wake-lock")
    g.add_argument("--log-level", default="INFO", choices=["DEBUG", "INFO", "WARNING", "ERROR"])
    return p


def run_benchmark(det: YoloDetector, n: int, width: int, height: int) -> None:
    rng = np.random.default_rng(0)
    img = rng.integers(0, 255, (height, width, 3), dtype=np.uint8)
    times = sorted(det.detect(img)[1] for _ in range(n))
    print("%s | input %dx%d | frame %dx%d | %d runs: mean %.1f ms, p50 %.1f ms, p90 %.1f ms, min %.1f ms -> %.1f FPS max"
          % (det.backend_desc, det.input_hw[1], det.input_hw[0], width, height, n, sum(times) / n,
             times[n // 2], times[min(n - 1, int(n * 0.9))], times[0], 1000.0 / (sum(times) / n)))


def main(argv: Optional[List[str]] = None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv and DEFAULT_ARGS:
        argv = list(DEFAULT_ARGS)
    cfg = build_parser().parse_args(argv)
    logging.basicConfig(level=getattr(logging, cfg.log_level), datefmt="%H:%M:%S",
                        format="%(asctime)s %(levelname)-7s %(threadName)-9s %(message)s")

    if cfg.probe is not None:
        probe_cameras(cfg.probe, cfg.width, cfg.height)
        return 0
    if not 0.05 <= cfg.max_duty <= 1.0:
        raise SystemExit("--max-duty must be between 0.05 and 1.0")
    if cfg.fps <= 0 or cfg.threads < 1:
        raise SystemExit("--fps must be > 0 and --threads >= 1")
    cfg.fps = min(60.0, max(0.5, cfg.fps))
    if cfg.temp_soft >= cfg.temp_hard:
        raise SystemExit("--temp-soft must be below --temp-hard")
    cfg.cameras = _parse_cameras(cfg.cam)
    cfg.rotation = _parse_rotation(cfg.rotate)
    if cfg.camera not in cfg.cameras:
        raise SystemExit("--camera %d is not one of the configured cameras %s" % (cfg.camera, sorted(cfg.cameras)))
    cfg.model = _resolve(cfg.model)
    cfg.server_host, cfg.server_port = _parse_server(cfg.server) if cfg.server else ("", 0)
    cfg.jpeg_quality = min(100, max(10, cfg.jpeg_quality))
    if not cfg.http_path.startswith("/"):
        cfg.http_path = "/" + cfg.http_path

    try:
        if cfg.bench:
            det = YoloDetector(cfg.model, backend=cfg.backend, imgsz=cfg.imgsz, conf=cfg.conf, iou=cfg.iou,
                               max_det=cfg.max_det, threads=cfg.threads, ort_providers=cfg.ort_providers,
                               opencl=cfg.opencl)
            det.warmup()
            run_benchmark(det, cfg.bench, cfg.width, cfg.height)
            return 0
        node = EdgeNode(cfg)
    except Exception as exc:   # bad model path/format, missing onnxruntime, unknown class...
        log.error("Startup failed: %s", exc)
        log.debug("Startup traceback", exc_info=True)
        return 2

    signals = {"n": 0}

    def on_signal(signum: int, _frame: Any) -> None:
        signals["n"] += 1
        if signals["n"] > 1:
            os._exit(130)   # second Ctrl-C: don't wait for a stuck camera driver
        log.info("Signal %d received, stopping (press again to force)", signum)
        node.stop_event.set()

    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            signal.signal(sig, on_signal)
        except (ValueError, OSError):   # not in the main thread / unsupported here
            pass

    try:
        node.start()
    except OSError as exc:
        log.error("Cannot start command server on %s:%d: %s", cfg.cmd_host, cfg.cmd_port, exc)
        return 2
    in_termux = "com.termux" in os.environ.get("PREFIX", "")
    wake = cfg.wake_lock and in_termux and shutil.which("termux-wake-lock") is not None
    if wake:
        _termux("termux-wake-lock")   # keep the CPU running with the screen off
    code = 0
    try:
        code = node.run()
    finally:
        node.shutdown()
        if wake:
            _termux("termux-wake-unlock")
    return code


def _termux(command: str) -> None:
    try:
        subprocess.run([command], timeout=15, check=False)
    except (OSError, subprocess.SubprocessError) as exc:
        log.warning("%s failed: %s", command, exc)


if __name__ == "__main__":
    sys.exit(main())
