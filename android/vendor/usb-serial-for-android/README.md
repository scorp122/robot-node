# usb-serial-for-android (vendored)

USB serial drivers (CDC-ACM, FTDI, CP210x, CH34x, PL2303) from
https://github.com/mik3y/usb-serial-for-android, MIT licence (LICENSE.txt), commit in UPSTREAM_COMMIT.txt.

Changes for this project's Gradle-free build (javac + dx, no lambda desugaring):
- method references replaced by anonymous classes (CommonUsbSerialPort, CdcAcmSerialDriver, ProlificSerialDriver);
- a stand-in BuildConfig class, and the androidx @IntDef annotation removed from UsbSerialPort;
- only driver/ and util/{HexDump,MonotonicClock,UsbUtils} are included.
