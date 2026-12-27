# Phones

Any 64-bit ARM phone with Android 10 or newer should work. Notes for the two phones this was built for.

## Honor 20 Pro

- Its last update (Magic UI 4.0) is Android 10, the oldest version the app supports.
- **Battery manager:** Honor/Huawei phones stop background apps. Open Settings > Battery >
  App launch > Robot Node, turn off "Manage automatically" and allow auto-launch, secondary launch and
  run in background. Otherwise the node can stop when the screen turns off.
- **Lenses:** the main 48 MP camera and the front camera work. Phones of this generation often keep
  the ultrawide and the 3x telephoto for the built-in camera app; whatever Android lets other apps open
  appears as a lens button, and the others are greyed out with an explanation. Zoom on the main
  camera is a digital crop.
- **Speed:** the Kirin 980 is older than a Pixel 7 Pro's chip; expect roughly half to two-thirds of
  the detection frame rate. Lower the target FPS or try FP16 in the app settings if it runs hot.
- **USB:** if the flight controller isn't found, look for an OTG switch in Settings.

## Pixel 7 Pro

- Android exposes the back lenses as one camera: the zoom ratio picks the lens, so the 0.5x, 1x and
  5x buttons switch instantly. "Lens in use" under the zoom slider shows which physical lens the phone
  chose. In dim light it may stay on the main lens and crop instead of switching to the telephoto.

## Mounting

- Mount the phone so the camera looks where the vehicle goes, then use **How is the phone mounted?**
  in the app until the preview is upright.
- Keep the phone cool: out of direct sun, with some airflow. The app lowers its frame rate as the phone
  heats up and pauses detection at critical temperature.
- Weight matters on small drones: a phone is 180-210 g.
