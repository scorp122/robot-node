# Third-party components

| Component | Where | Licence |
|---|---|---|
| YOLOv8n weights (Ultralytics), exported to ONNX at 320 px | `android/assets/yolov8n_320.onnx` | AGPL-3.0 |
| usb-serial-for-android (Mike Wakerly, Google; patched, see its README) | `android/vendor/usb-serial-for-android/` | MIT (`LICENSE.txt` there) |
| B612 typeface (Airbus, Intactile Design; subset to Latin, WOFF2) | `android/assets/web/fonts/` | SIL Open Font License 1.1 (`OFL.txt` there) |
| OpenCV 4.14 Android SDK (Java wrappers compiled in, `libopencv_java4.so` packaged) | downloaded by `android/build.sh` | Apache-2.0 |
| LLVM libc++ (`libc++_shared.so` from the Android NDK) | downloaded by `android/build.sh` | Apache-2.0 with LLVM exception |
| Sample photos in test frames (`bus.jpg`, `zidane.jpg` from Ultralytics' assets) | `tests/fixtures/frames/` | AGPL-3.0 (Ultralytics repository) |

The ground station's MAVLink code is written for this project; message layouts and CRCs follow the
MAVLink definitions (MIT) and are checked against pymavlink in the tests.
