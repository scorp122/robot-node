"""Checks the app's MAVLink code (Java) against pymavlink.

Usage: python test_mavlink.py CLASSPATH
CLASSPATH must contain the compiled app core and tests/jvm (com.robotnode.core.mavlink.MavlinkCli).
Needs: pip install pymavlink
"""
import json
import math
import os
import random
import subprocess
import sys

from pymavlink import mavutil
from pymavlink.dialects.v10 import ardupilotmega as mav1
from pymavlink.dialects.v20 import ardupilotmega as mav2

CP = sys.argv[1]
ENV = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
results = []


def check(name, cond, detail=""):
    results.append((name, bool(cond)))
    print(("PASS " if cond else "FAIL ") + name + (" -- " + str(detail) if detail and not cond else ""), flush=True)


def java(mode, stdin=None):
    out = subprocess.run(["java", "-cp", CP, "com.robotnode.core.mavlink.MavlinkCli", mode], input=stdin,
                         capture_output=True, text=True, timeout=60, env=ENV)
    if out.returncode != 0:
        print(out.stderr)
    return json.loads(out.stdout)


def round_half_up(v, d):
    # Java's Math.round(v * 10^d) / 10^d
    f = 10 ** d
    return math.floor(v * f + 0.5) / f


# ---------------------------------------------------------------- decode: pymavlink -> Java
def build_stream():
    random.seed(7)
    m2 = mav2.MAVLink(None, srcSystem=1, srcComponent=1)
    m1 = mav1.MAVLink(None, srcSystem=1, srcComponent=1)
    gimbal = mav2.MAVLink(None, srcSystem=1, srcComponent=154)
    gcs = mav2.MAVLink(None, srcSystem=255, srcComponent=190)
    signed = mav2.MAVLink(None, srcSystem=1, srcComponent=1)
    signed.signing.secret_key = bytes(range(32))
    signed.signing.sign_outgoing = True
    signed.signing.link_id = 1
    signed.signing.timestamp = 12345678

    out = bytearray()
    out += bytes(random.randrange(256) for _ in range(17))   # line noise before the first frame
    out += m2.heartbeat_encode(2, 3, 128 | 1, 5, 4, 3).pack(m2)            # copter, ArduPilot, armed, LOITER
    out += gimbal.heartbeat_encode(26, 8, 0, 0, 4, 3).pack(gimbal)         # gimbal: must be ignored
    out += gcs.heartbeat_encode(6, 8, 0, 0, 4, 3).pack(gcs)                # another GCS: ignored
    out += m2.sys_status_encode(0, 0, 0, 500, 12340, -1, 87, 0, 0, 0, 0, 0, 0).pack(m2)
    out += m1.gps_raw_int_encode(0, 3, 0, 0, 0, 120, 0xffff, 0, 0, 11).pack(m1)   # MAVLink 1 frame
    out += m2.attitude_encode(1000, 0.1, -0.2, 1.0, 0, 0, 0).pack(m2)
    bad = bytearray(m2.attitude_encode(1000, 0.5, 0.5, 0.5, 0, 0, 0).pack(m2))
    bad[12] ^= 0xff                                                         # corrupt: CRC must fail
    out += bad
    out += m2.global_position_int_encode(1000, 401234567, 445012345, 1234567, 12345, 0, 0, 0, 9000).pack(m2)
    out += m2.vfr_hud_encode(0.0, 3.21, 91, 55, 1234.5, -0.42).pack(m2)
    out += m2.home_position_encode(401200000, 445000000, 1000000, 0, 0, 0, [1, 0, 0, 0], 0, 0, 0).pack(m2)
    out += m2.extended_sys_state_encode(0, 2).pack(m2)
    out += m2.rc_channels_encode(1000, 8, *([1500] * 18), 200).pack(m2)
    out += m2.scaled_pressure_encode(1000, 1013.0, 0.0, 2000).pack(m2)    # not decoded by the app: skipped
    out += m2.statustext_encode(4, b"PreArm: GPS not healthy").pack(m2)
    out += signed.statustext_encode(6, b"X" * 50).pack(signed)            # signed frame, full 50-char text
    out += m2.command_ack_encode(400, 0).pack(m2)
    out += bytes(random.randrange(256) for _ in range(5))
    return bytes(out)


stream = build_stream()
dec = java("decode", stream.hex())
st = dec["stats"]
snap = dec["snapshot"]
ids = [p["id"] for p in dec["packets"]]
check("decode: all valid frames delivered (incl. v1 and signed)", ids == [0, 0, 0, 1, 24, 30, 33, 74, 242, 245, 65, 253, 253, 77], ids)
check("decode: corrupted frame rejected by CRC", st["crc_errors"] >= 1, st)
check("decode: unknown message skipped", st["unknown"] == 1, st)
check("decode: v1 frame flagged", [p["v2"] for p in dec["packets"] if p["id"] == 24] == [False])
check("heartbeat: copter/ArduPilot/armed/LOITER", snap["kind"] == "copter" and snap["autopilot"] == "ArduPilot"
      and snap["armed"] is True and snap["mode"] == "LOITER" and snap["sysid"] == 1, snap)
check("gimbal and GCS heartbeats ignored", snap["mav_type"] == 2)
check("sys_status battery", snap["battery"]["v"] == 12.34 and snap["battery"]["a"] is None and snap["battery"]["pct"] == 87, snap["battery"])
check("gps_raw_int (v1)", snap["gps"]["fix"] == 3 and snap["gps"]["sats"] == 11 and snap["gps"]["hdop"] == 1.2, snap["gps"])
att = snap["att"]
check("attitude degrees", att["roll"] == round_half_up(math.degrees(0.1), 1) and att["pitch"] == round_half_up(math.degrees(-0.2), 1)
      and att["yaw"] == round_half_up(math.degrees(1.0), 1), att)
pos = snap["pos"]
check("global_position_int", pos["lat"] == 40.1234567 and pos["lon"] == 44.5012345 and pos["alt"] == 12.3 and pos["alt_msl"] == 1234.6, pos)
check("vfr_hud", snap["ground_speed"] == 3.2 and snap["climb"] == -0.4 and snap["heading"] == 91 and snap["throttle"] == 55, snap)


def haversine(a, b, c, d):
    r = 6371000.0
    p1, p2 = math.radians(a), math.radians(c)
    dp, dl = math.radians(c - a), math.radians(d - b)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1, math.sqrt(h)))


home = snap["home"]
want = haversine(40.1234567, 44.5012345, 40.12, 44.5)
check("home position + distance", home["lat"] == 40.12 and home["lon"] == 44.5 and abs(home["dist"] - want) < 0.2, (home, want))
check("extended_sys_state landed", snap["landed"] == "in_air", snap["landed"])
check("rc_channels", snap["rc"]["channels"] == 8 and snap["rc"]["rssi"] == 200, snap["rc"])
texts = [m["text"] for m in snap["messages"] if m["src"] == "fc"]
check("statustext (short and full-length, signed)", texts == ["PreArm: GPS not healthy", "X" * 50], texts)
check("command_ack", dec["ack400"] == 0, dec["ack400"])
check("sticks allowed in LOITER", snap["sticks_ok"] is True)

# ---------------------------------------------------------------- encode: Java -> pymavlink
frames = java("encode")
parser = mav2.MAVLink(None)
parser.robust_parsing = False
decoded = {}
for f in frames:
    raw = bytes.fromhex(f["hex"])
    try:
        msgs = parser.parse_buffer(raw) or []
    except Exception as e:  # noqa: BLE001
        msgs = []
        print("pymavlink error on", f["ver"], f["name"], e)
    ok_ver = (raw[0] == 0xFD) == (f["ver"] == "v2")
    check("encode %s %s: one valid frame" % (f["ver"], f["name"]), len(msgs) == 1 and ok_ver, raw.hex())
    if msgs:
        decoded[(f["ver"], f["name"])] = msgs[0]

for ver in ("v2", "v1"):
    hb = decoded.get((ver, "heartbeat"))
    check(ver + " heartbeat fields", hb and hb.type == 6 and hb.autopilot == 8 and hb.system_status == 4
          and hb.get_srcSystem() == 255 and hb.get_srcComponent() == 190, hb)
    arm = decoded.get((ver, "arm"))
    check(ver + " arm command", arm and arm.command == 400 and arm.param1 == 1 and arm.param2 == 0
          and arm.target_system == 1 and arm.target_component == 1 and arm.confirmation == 0, arm)
    kill = decoded.get((ver, "kill"))
    check(ver + " kill = force disarm", kill and kill.command == 400 and kill.param1 == 0 and kill.param2 == 21196 and kill.confirmation == 2, kill)
    to = decoded.get((ver, "takeoff"))
    check(ver + " takeoff", to and to.command == 22 and to.param7 == 5 and math.isnan(to.param4) and math.isnan(to.param5), to)
    mo = decoded.get((ver, "mode"))
    check(ver + " do_set_mode", mo and mo.command == 176 and mo.param1 == 1 and mo.param2 == 5, mo)
    iv = decoded.get((ver, "interval"))
    check(ver + " set_message_interval", iv and iv.command == 511 and iv.param1 == 30 and iv.param2 == 200000, iv)
    mc = decoded.get((ver, "manual"))
    check(ver + " manual_control", mc and (mc.x, mc.y, mc.z, mc.r, mc.target) == (500, -1000, 750, -3, 1), mc)
    mr = decoded.get((ver, "manual_release"))
    check(ver + " manual_control release (INT16_MAX)", mr and (mr.x, mr.y, mr.z, mr.r) == (32767,) * 4, mr)
    mz = decoded.get((ver, "manual_zero"))
    check(ver + " manual_control all-zero (truncated payload)", mz and (mz.x, mz.y, mz.z, mz.r, mz.target) == (0, 0, 0, 0, 1), mz)
    rs = decoded.get((ver, "streams"))
    check(ver + " request_data_stream", rs and rs.req_stream_id == 0 and rs.req_message_rate == 4 and rs.start_stop == 1, rs)
    sm = decoded.get((ver, "set_mode"))
    check(ver + " set_mode", sm and sm.custom_mode == 6 and sm.base_mode == 1 and sm.target_system == 1, sm)
    pr = decoded.get((ver, "param_read"))
    check(ver + " param_request_read", pr and pr.param_id == "MAV_GCS_SYSID" and pr.param_index == -1, pr)
    ps = decoded.get((ver, "param_set"))
    check(ver + " param_set", ps and ps.param_id == "FS_GCS_ENABLE" and ps.param_value == 1 and ps.param_type == 2, ps)
seqs = [m.get_seq() for (ver, _), m in decoded.items() if ver == "v2"]
check("sequence numbers increment", seqs == list(range(len(seqs))), seqs)

# ---------------------------------------------------------------- mode tables vs pymavlink
modes = java("modes")
ref = {"copter": mavutil.mode_mapping_acm, "plane": mavutil.mode_mapping_apm, "rover": mavutil.mode_mapping_rover,
       "sub": mavutil.mode_mapping_sub}
for kind, table in ref.items():
    byname = {v: k for k, v in table.items()}
    mine = modes[kind]
    wrong = {n: (num, byname[n]) for n, num in mine.items() if n in byname and byname[n] != num}
    newer = sorted(n for n in mine if n not in byname)
    check("modes %s match pymavlink" % kind, not wrong, wrong)
    if newer:
        print("     (not in this pymavlink, checked against ArduPilot source instead: %s)" % ", ".join(newer))
px4_wrong = {}
for name, num in modes["px4"].items():
    short = name.split(".")[-1].replace("FOLLOW_TARGET", "FOLLOWME")
    if short in mavutil.px4_map:
        _, main, sub = mavutil.px4_map[short]
        if num != (main << 16 | sub << 24):
            px4_wrong[name] = (num, main, sub)
check("modes px4 match pymavlink", not px4_wrong, px4_wrong)
kinds = modes["kinds"]
want_kind = {"2": "copter", "13": "copter", "1": "plane", "21": "plane", "10": "rover", "11": "boat", "12": "sub", "6": "vehicle"}
check("vehicle classes", all(kinds[k] == v for k, v in want_kind.items()), {k: kinds[k] for k in want_kind})
s = modes["sticks"]
check("copter sticks: forward = +x, centre throttle = 500", s["copter_fwd"] == [500, 0, 500, 0] and s["copter_neutral"] == [0, 0, 500, 0]
      and s["copter_up"] == [0, 0, 1000, 0], s)
check("rover sticks: throttle on z (-1000..1000), steering on y", s["rover_fwd_right"] == [0, 250, 500, 0] and s["rover_yaw"] == [0, -800, 0, 0], s)

failed = [n for n, ok in results if not ok]
print("RESULT: %d/%d passed%s" % (len(results) - len(failed), len(results), "; FAILED: " + ", ".join(failed) if failed else ""))
sys.exit(1 if failed else 0)
