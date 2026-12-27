# HTTP API

The robot phone serves everything on port 8765 (changeable in the app). The ground station page uses
this API; scripts and `extras/python/ground_station.py` can use it too.

If an access token is set in the app, send it as the `X-Auth-Token` header,
`Authorization: Bearer TOKEN`, or `?token=TOKEN`. The page itself (`/`, scripts, styles, fonts) and
`/health` need no token.

| Method and path | What it does |
|---|---|
| `GET /` | The ground station page. |
| `GET /health` | `{"ok":true,"node_id":...,"version":...,"token_required":...}` |
| `GET /api/status` (also `/status`) | Everything: node, camera, detection, video, phone, flight (link, vehicle, control). |
| `GET /api/events` | The same status as server-sent events, 4 times a second (up to 4 pages at once). |
| `POST /api/cmd` (also `/cmd`) | Body: a text command (below). Flight commands need the control lease in the `X-Lease` header while another station has control. Answer: `{"ok":..., "message":...}`. |
| `POST /api/control` | Form fields: `action=take` (`who`, `force=1` to take over), `action=release` (`lease`), `action=rc` (`lease`, sticks `f` `r` `u` `y` from -1 to 1, `sticks=1`). The page sends `rc` 10 times a second while in control; it is also the heartbeat for the failsafe. |
| `GET /stream.mjpg` | Live video with detections (MJPEG, up to 3 viewers). |
| `GET /snapshot.jpg` | The latest frame. |

## Commands

Case, spaces, `-`, `:` and `=` don't matter: `set zoom 5` is the same as `SET_ZOOM_5`.

**Camera:** `SWITCH_CAM_0` main, `SWITCH_CAM_1` front, `SWITCH_CAM_2` ultrawide, `SWITCH_CAM_3`
telephoto (or `LENS_TELE`, `ULTRAWIDE`, `FRONT`, `MAIN`), `NEXT_CAM`, `SET_ZOOM_<x>`,
`PAUSE_DETECTION`, `RESUME_DETECTION`, `TOGGLE_DETECTION`, `SET_FPS_<n>`, `SET_QUALITY_<10-100>`,
`SET_CONF_<0.05-0.95>`.

**Flight:** `ARM`, `DISARM`, `TAKEOFF_<metres>`, `LAND`, `RTL` (`RETURN_HOME`), `HOLD` (`STOP`),
`MODE_<name>` (for example `MODE_LOITER`, `MODE_AUTO.MISSION` on PX4),
`KILL_CONFIRM` (emergency motor stop; plain `KILL` only asks for confirmation),
`FAILSAFE_<AUTO|RTL|LAND|HOLD|NONE>_<seconds>`, `FC_RECONNECT`.

**Other:** `STATUS`, `PING`, `SHUTDOWN` (only if allowed in the app).

Examples:

```
curl -X POST --data "SWITCH_CAM_3" http://PHONE_IP:8765/api/cmd
curl "http://PHONE_IP:8765/api/status?token=SECRET"
python extras/python/ground_station.py send PHONE_IP MODE_LOITER --token SECRET
```
