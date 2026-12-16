ThadiNaNaGSC - APK build steps  (Windows: use Command Prompt inside this folder)

NEEDED: Node.js LTS (nodejs.org), Android Studio (installs Android SDK + JDK). Internet for the first build.

1.  npm install
2.  npm run prep              (copies the Leaflet map library into the app)
2b. npm run bundle            (bundles the native Bluetooth / USB bridge)
3.  npx cap add android
4.  npm run patch             (allows HTTP to ESP32, landscape, fullscreen, keep screen on)
5.  npm run icons             (creates the app icon from the assets folder)
6.  npx cap sync
7.  npx cap open android      (Android Studio opens; wait for Gradle sync to finish)
8.  Android Studio: Build > Build Bundle(s) / APK(s) > Build APK(s)
9.  Click "locate" in the popup -> app-debug.apk. Copy it to the phone and install
    (allow "install unknown apps" for your file manager).

If you change www/index.html later:  npx cap sync   then rebuild the APK.
Phone must be connected to the ESP32 WiFi (192.168.4.1) when using the app.
Map tiles need internet; everything else works offline.
Web Serial / Bluetooth modes do not work inside an APK (WiFi mode only).

--- Build in the cloud (no Android Studio needed) ---
1. Create a GitHub repository and upload ALL files of this folder (including the hidden .github folder).
2. Open the Actions tab -> "Build ThadiNaNaGSC APK" -> Run workflow (it also starts on every push).
3. When it finishes (~5-10 min) open the run and download "ThadiNaNaGSC-apk" under Artifacts.

--- Native Bluetooth + USB in the APK ---
The app contains a native BLE client (@capacitor-community/bluetooth-le) and a small USB serial plugin
(native/UsbSerialPlugin.java, usb-serial-for-android). Inside the APK the dashboard uses them instead of
Web Bluetooth / Web Serial. Allow "Nearby devices" (and Location on older Android) when asked.
USB: plug the TX with an OTG cable, press USB, accept the Android USB permission popup.

--- DJI goggles N3 / O4 Air Unit video (VOC) ---
native/voc/ = DJI-Unchained-VOC classes (USB accessory + N3 protocol + H.264 decoder), copied by "npm run patch".
VocPlugin decodes the video and serves it as MJPEG on http://127.0.0.1:8081 inside the phone.
Dashboard: FLY page -> SET -> "N3 GOGGLES: START" (sets the camera address automatically).
The TX must be connected by WiFi/BLE (the phone USB port is used by the N3).

--- Tracking + AI detection on the N3 video ---
native/voc/TrackEngine.java, Tracker.java, Detector.java (same logic as the camera app).
Same dashboard controls: TRACK -> tap a detected box (or drag a box). SET -> AI detection on/off + rate.
First build downloads the detection model (needs internet); the app still works without it.

--- YOLO11n (optional, better detection) ---
See native/voc/assets/README.txt  (export yolo11n.tflite once, drop it in that folder, commit).
Dashboard status shows the model in use ("model":"yolo11n" or "efficientdet" in /status).

NanoTrack (optional, SET > Tracker)
- Uses OpenCV 4.9.0 (Maven) TrackerNano with nanotrack_backbone_sim.onnx + nanotrack_head_sim.onnx.
- The build tries to download both files (SiamTrackers/NanoTrack/models/nanotrackv2). If that fails, put the two files
  in native/voc/assets/ yourself. Without them (or without OpenCV) the app automatically uses the built-in tracker.
- Status line shows "T:nano" or "T:zncc"; a NanoTrack error message is appended to the status if it could not start.
