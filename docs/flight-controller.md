# Connecting the flight controller

The phone talks MAVLink to the flight controller. Pick one connection in the app under
**Flight controller > Connection**.

## 1. USB cable (simplest)

Phone USB-C → OTG adapter or USB-C cable → the flight controller's USB port.

- Works with Pixhawk-style boards (Cube, Holybro, Matek, mRo and others running ArduPilot or PX4).
  They show up as a USB serial port; the baud rate doesn't matter.
- When you plug it in, Android asks whether to open Robot Node for the device: tick **Always** and
  tap OK. Otherwise the app asks for USB permission when it starts.
- The phone powers the board over USB. That is fine with the board also powered from the battery.
- Use a short, good cable and strap it down; a loose cable in flight means a lost link.
- Some Huawei/Honor phones have an **OTG** switch in Settings that must be on.

## 2. USB-serial adapter on a telemetry port

For boards whose USB port you'd rather keep free, or to keep the phone off the board's power.

Adapter (FTDI, CP2102, CH340/CH9102 or PL2303, **3.3 V logic**) → the flight controller's TELEM2 port:

| Adapter | Flight controller |
|---|---|
| TX | RX |
| RX | TX |
| GND | GND |
| 5V / VCC | leave unconnected if the board is battery-powered |

ArduPilot settings for TELEM2 (SERIAL2):

| Parameter | Value |
|---|---|
| `SERIAL2_PROTOCOL` | 2 (MAVLink 2) |
| `SERIAL2_BAUD` | 57 (57600), or 115 / 921; set the same baud in the app |

## 3. Wi-Fi telemetry bridge (UDP)

An ESP8266/ESP32 running a MAVLink bridge (for example mavesp8266 or DroneBridge) on a telemetry
port. Put the phone on the bridge's Wi-Fi (or the bridge on the phone's), choose **Wi-Fi telemetry
(UDP)** and port 14550. The app answers whichever address sends to it.

## 4. TCP

For ArduPilot SITL on a PC (port 5760), or a serial-to-TCP bridge. See [simulator.md](simulator.md).

## Flight controller settings

### ArduPilot

| Parameter | Why |
|---|---|
| `MAV_GCS_SYSID` (4.7+) or `SYSID_MYGCS` (older) = **255** (the default) | The phone identifies as system 255. ArduPilot only takes stick input from this ground-station id. |
| `FS_GCS_ENABLE` = 1 (return home) or as you prefer | The flight controller's own failsafe if the phone stops sending heartbeats (phone crash, cable pulled). |
| `RC_OVERRIDE_TIME` = 3 (default) | How long the last stick values stay active if they stop arriving. The app releases sticks explicitly when it stops using them. |
| Arming checks | Keep them on. Their reasons appear in the page's messages panel ("PreArm: ..."). |

Flying without an RC transmitter is possible (the page's sticks act as one) but not recommended: keep a
transmitter bound as the backup, with a flight-mode switch.

### PX4

| Parameter | Why |
|---|---|
| `COM_RC_IN_MODE` = 2 or 3 (RC and joystick) | Lets the page's sticks work, with RC still available. |
| `NAV_DLL_ACT` | What PX4 does on data-link loss (the phone stopping). |

PX4 support covers arming, modes (Position, Altitude, Hold, Return, Land, Mission), take-off and
sticks; it has been tested less than ArduPilot (see the tests in the README).

## What the buttons do

| Button | ArduPilot copter | ArduPilot rover / boat | ArduPilot plane | PX4 |
|---|---|---|---|---|
| Take off | GUIDED, arm, climb to the chosen height | – | – | arm, take-off command |
| Hold position | BRAKE (ALT_HOLD without GPS) | HOLD (boat: LOITER) | LOITER | Hold |
| Return home | RTL | RTL | RTL | Return |
| Land | LAND | – | QLAND (VTOL) | Land |
| Emergency stop | force disarm (motors stop in the air) | force disarm | force disarm | force disarm |

Sticks work in: copter LOITER, POSHOLD, ALT_HOLD (FLOWHOLD); rover/boat MANUAL, STEERING, ACRO; plane
FBWA, FBWB, CRUISE, QHOVER, QLOITER; sub MANUAL, STABILIZE, ALT_HOLD, POSHOLD; PX4 Position and
Altitude. In other modes the page tells you and offers to switch.

## Troubleshooting

| Symptom | Check |
|---|---|
| "No USB flight controller found" | Cable and OTG adapter; the phone's OTG switch; try another cable. |
| "Waiting for USB permission" | Tap OK on the phone's USB dialog (tick Always). |
| Link open but "No heartbeat" | Wrong baud rate on a TELEM port, TX/RX swapped, or `SERIALx_PROTOCOL` not MAVLink. |
| Arming refused | Read the messages panel: GPS, calibration, battery and safety-switch messages come from the flight controller. |
| Sticks do nothing | Take control, turn on "Fly with sticks", and use a stick mode (the page offers one). Check `MAV_GCS_SYSID`/`SYSID_MYGCS` = 255. |
