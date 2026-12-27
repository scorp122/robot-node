# Earlier Python tools

These came before the Android app and still work on their own.

- `pixel_node.py`: the same camera + YOLO pipeline as a Python script for Termux or Pydroid 3 (no
  flight controller link). It streams to `ground_station.py` and takes the same camera commands.
- `ground_station.py`: PC receiver and remote control for `pixel_node.py` (OpenCV window per phone).

With the Android app, the ground station is the web page the phone serves, so you don't need these.
`ground_station.py send PHONE_IP COMMAND` and `ground_station.py status PHONE_IP` also work with the
app; its `listen` mode only receives from `pixel_node.py`.

Usage is documented at the top of each file. Requirements: Python 3.8+, `numpy` and `opencv-python`
(plus `onnxruntime` for the node if available).
