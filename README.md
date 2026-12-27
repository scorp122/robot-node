# Robot Node

Robot Node turns an Android phone into the onboard computer of a robot. The phone:

- streams its camera with live object detection (YOLOv8n, on the phone's CPU),
- talks to the flight controller over MAVLink (ArduPilot or PX4), so it works with drones, rovers,
  boats, planes and subs,
- serves a **ground station web page**: open the phone's address in any browser (computer, tablet or
  another phone) to watch the video and flight data, and to arm, take off, fly with on-screen sticks,
  hold, return home and land.

Nothing to install on the ground side, and no internet needed: the page comes from the phone.

![Ground station in a desktop browser](docs/images/ground-station-desktop.jpg)

Held sideways, a phone becomes a transmitter-style controller:

![Ground station on a phone held sideways](docs/images/ground-station-phone.jpg)

## What you need

- An Android phone with **Android 10 or newer** (64-bit ARM). Developed for a Pixel 7 Pro and an
  Honor 20 Pro; see [docs/phones.md](docs/phones.md).
- A flight controller running **ArduPilot** (Copter, Plane, Rover, Sub) or **PX4**, connected by a USB
  OTG cable, a USB-serial adapter on a telemetry port, or a Wi-Fi telemetry bridge.
  See [docs/flight-controller.md](docs/flight-controller.md).
- A browser on the device you control from, on the same Wi-Fi as the robot phone (or connected to
  the robot phone's hotspot).

No hardware yet? Fly ArduPilot's simulator from the app or from your PC: [docs/simulator.md](docs/simulator.md).

## Quick start

1. Install `RobotNode.apk` on the robot phone (build it, or take it from this repository's Actions
   artifacts). Allow "Install unknown apps" when Android asks.
2. Connect the flight controller to the phone (USB OTG cable is the simplest). If Android asks whether
   to open Robot Node for the device, tick "Always" and tap OK.
3. Open **Robot Node**, tap **Start the node**, and allow camera and notifications.
4. The app shows the ground station address, for example `http://192.168.1.23:8765`. Open it in a
   browser on your computer, tablet or other phone.
5. On the page, tap **Take control** and read the messages panel for anything the flight controller
   reports. To fly a copter, press and hold **Take off** until the button fills: it arms and climbs to
   the height chosen next to it. A rover or boat: hold **Arm**, then drive with the sticks.

## The ground station page

| Area | What it shows and does |
|---|---|
| Top bar | Status lights for the phone link, flight controller, GPS and battery. **Emergency stop** stops the motors immediately (hold, then confirm). |
| Video | Live camera with detected objects, plus flight instruments: horizon, speed, altitude, heading, mode, battery, and an arrow pointing home. |
| Flight panel | **Take control** (one station at a time), flight mode, **Arm/Disarm**, **Take off** (pick a height), **Hold position**, **Return home**, **Land**. Buttons that change flight state need a press-and-hold. |
| Sticks | Turn on "Fly with sticks". Left stick: up/down and turn; right stick: move. Rovers and boats get one drive-and-steer stick. Keyboard (W A S D, Q E, R F) and gamepads work too. |
| Messages | What the flight controller says, for example why arming was refused, and the result of every command. |
| Camera | Lens buttons (ultrawide, main, telephoto, front), zoom, object detection on/off, frame rate, save a photo. |

**Settings** (top bar) choose what the robot does if it stops hearing from the page (return home, land
or hold) and after how many seconds, and turn the flight instruments on or off. Day and night palettes
follow the browser, or switch with the button in the top bar.

Scripts can send the same commands over HTTP: see [docs/web-api.md](docs/web-api.md).

## Safety

- **The flight controller flies the vehicle; the phone only sends commands.** Keep an RC transmitter
  bound, with a flight-mode switch, as your manual backup.
- **Link-loss failsafe:** while you have control and the vehicle is armed, the page sends a heartbeat
  10 times a second. If the phone hears nothing for 5 seconds (adjustable), it makes the vehicle return
  home; a copter without GPS lands, and rovers and boats hold. The sticks go neutral after 0.6 s.
- Also enable the flight controller's own failsafe for the case the phone itself fails, for example
  ArduPilot `FS_GCS_ENABLE`.
- The sticks only work in modes where centred sticks keep the vehicle in place (LOITER, POSHOLD,
  ALT_HOLD on copters; MANUAL, STEERING, ACRO on rovers and boats), never in raw-throttle modes such as
  STABILIZE.
- **Emergency stop cuts the motors at once. A flying drone falls.** Use it only to prevent harm.
- Try everything in the simulator first, then with the propellers off. Follow your local drone rules.

## Range

The page reaches the phone over Wi-Fi: a shared network, or the robot phone's own hotspot. For longer
range over mobile data, put both devices on a VPN such as Tailscale and open the phone's VPN address.
Expect more delay over mobile data; the failsafe still applies.

## Building the app

On Ubuntu or Debian (no Android Studio or Gradle needed):

```
sudo apt install openjdk-17-jdk-headless aapt dalvik-exchange zipalign apksigner python3 curl unzip
cd android && ./build.sh
```

`build.sh` downloads its inputs (Android platform jars, the OpenCV Android SDK, the C++ runtime) into
`android/.deps/`, checks that the code only uses APIs available on Android 10 and that every native
library and JNI method is in the APK, and writes `android/RobotNode.apk`. Details are at the top of
`build.sh`.

The first build creates a signing key, `android/robotnode-debug.jks`. Keep it: Android only installs
an update over the app if it is signed with the same key. An APK signed with a different key (for
example one built by GitHub Actions, which makes a new key each run) needs the installed app removed
first, which resets its settings.

Pushing to GitHub also builds the APK and runs the core tests with the workflow in
`.github/workflows/build.yml`; the APK is attached to each run as an artifact.

## Tests

```
pip install pymavlink
tests/run_tests.sh                                   # core + MAVLink, about a minute
tests/run_tests.sh --sitl ~/ardupilot                # + flight tests against ArduPilot SITL
tests/run_tests.sh --sitl ~/ardupilot --browser      # + the web page flown in a headless browser
```

- The YOLO decoding is checked against Ultralytics' own results on recorded model outputs.
- The MAVLink messages and flight-mode tables are checked against pymavlink.
- The flight tests run the real ArduPilot code in its simulator: take-off, stick flying, hold, return
  home, land, failsafe and emergency stop on a copter, and driving on a rover.

The app's camera, OpenCV and service code can only run on a phone.

## Repository layout

```
android/                 the app
  src/com/robotnode/core   plain Java: MAVLink, flight safety layer, HTTP server, YOLO decoding
  src/com/robotnode/app    Android: camera, detector, service, phone screen, USB serial link
  assets/web               the ground station page (HTML, CSS, JavaScript, fonts)
  assets/yolov8n_320.onnx  detection model
  vendor/                  USB serial drivers (usb-serial-for-android, MIT)
  tools/                   build checks (API level, native libraries)
docs/                    setup guides and HTTP API
tests/                   automated tests and fixtures
extras/python/           the earlier Termux script and PC receiver (pixel_node.py, ground_station.py)
```

## Licence

[AGPL-3.0](LICENSE), because the bundled YOLOv8n weights (Ultralytics) are AGPL-3.0. Other third-party
parts keep their own licences; see [THIRD_PARTY.md](THIRD_PARTY.md).

Built with [Claude](https://claude.com/claude-code).
