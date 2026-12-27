# Trying it without hardware

ArduPilot's simulator (SITL) runs the real autopilot code on a PC with simulated physics. Fly it from
the phone app, or run the whole ground station on the PC.

## Build ArduPilot SITL (Linux, or WSL on Windows)

```
git clone --depth 1 https://github.com/ArduPilot/ardupilot.git
cd ardupilot
git submodule update --init --depth 1 modules/mavlink modules/waf modules/DroneCAN/DSDL \
  modules/DroneCAN/dronecan_dsdlc modules/DroneCAN/libcanard modules/DroneCAN/pydronecan modules/lwip modules/littlefs
python3 -m venv ~/apenv && ~/apenv/bin/pip install empy==3.3.4 pexpect future setuptools ptyprocess
PATH=~/apenv/bin:$PATH ./waf configure --board sitl && PATH=~/apenv/bin:$PATH ./waf copter rover
```

(ArduPilot's own `Tools/environment_install` scripts set up the same and more.)

Start a simulated quadcopter (listens for a ground station on TCP port 5760):

```
build/sitl/bin/arducopter --model + --defaults Tools/autotest/default_params/copter.parm -w
```

A rover: `build/sitl/bin/ardurover --model rover --defaults Tools/autotest/default_params/rover.parm -w`.

## Option A: fly the simulator from the phone

1. In Robot Node: **Flight controller > Connection: TCP**, host = your PC's address, port 5760.
   Save, then Stop and Start the node.
2. Open the ground station page as usual. The camera is the phone's; the vehicle is simulated.

The simulator needs about 20-30 seconds after start for GPS and the EKF to settle; until then the
messages panel shows why arming is refused.

## Option B: the ground station on the PC, no phone

The dev server runs the same web page and MAVLink code on a PC, with recorded camera frames:

```
cd robot-node
mkdir -p /tmp/rn && javac -source 8 -target 8 -d /tmp/rn \
  $(find android/src/com/robotnode/core -name '*.java') $(find tests/jvm -name '*.java')
java -cp /tmp/rn com.robotnode.dev.DevServer --assets android/assets --fc tcp:127.0.0.1:5760 \
  --frames tests/fixtures/frames
```

Open http://127.0.0.1:8765/. Everything except the camera controls talks to the simulator for real.

## Automated flight tests

`tests/run_tests.sh --sitl /path/to/ardupilot` runs the scripted copter and rover flights (take-off,
sticks, hold, return home, land, failsafe, emergency stop). Add `--browser` to also fly the copter
through the web page in a headless browser (needs node and `npm i playwright`).
