// Run AFTER "npx cap add android".
// - allows HTTP to the ESP32, landscape, fullscreen, keep screen on
// - adds the USB serial plugin (Java file + usb-serial-for-android dependency)
const fs = require('fs'), path = require('path');
const root = path.join(__dirname, 'android', 'app', 'src', 'main');

// ---- AndroidManifest
const mf = path.join(root, 'AndroidManifest.xml');
let m = fs.readFileSync(mf, 'utf8');
if (!m.includes('usesCleartextTraffic')) m = m.replace('<application', '<application\n        android:usesCleartextTraffic="true"');
if (!m.includes('screenOrientation')) m = m.replace('<activity', '<activity\n            android:screenOrientation="sensorLandscape"');
if (!m.includes('android.hardware.usb.host'))
  m = m.replace('<application', '<uses-feature android:name="android.hardware.usb.host" android:required="false" />\n    <application');
if (!m.includes('USB_ACCESSORY_ATTACHED'))
  m = m.replace('</activity>', `    <intent-filter>
                <action android:name="android.hardware.usb.action.USB_ACCESSORY_ATTACHED" />
            </intent-filter>
            <meta-data android:name="android.hardware.usb.action.USB_ACCESSORY_ATTACHED" android:resource="@xml/accessory_filter" />
        </activity>`);
if (!m.includes('android.hardware.usb.accessory'))
  m = m.replace('<application', '<uses-feature android:name="android.hardware.usb.accessory" android:required="false" />\n    <application');
fs.writeFileSync(mf, m);

// ---- DJI N3 / VOC video classes (own package, copied unchanged) + accessory filter
function copyDir(src, dst){ fs.mkdirSync(dst, { recursive: true });
  for (const f of fs.readdirSync(src)) { const sp = path.join(src, f);
    if (fs.statSync(sp).isDirectory()) copyDir(sp, path.join(dst, f)); else fs.copyFileSync(sp, path.join(dst, f)); } }
const vocDst = path.join(root, 'java', 'local', 'djiunchained', 'voc');
fs.mkdirSync(vocDst, { recursive: true });
for (const f of fs.readdirSync(path.join(__dirname, 'native', 'voc'))) {
  const sp = path.join(__dirname, 'native', 'voc', f);
  if (f === 'protocol') copyDir(sp, path.join(vocDst, 'protocol'));
  else if (f.endsWith('.java')) fs.copyFileSync(sp, path.join(vocDst, f));
}
fs.mkdirSync(path.join(root, 'res', 'xml'), { recursive: true });
fs.copyFileSync(path.join(__dirname, 'native', 'voc', 'res', 'accessory_filter.xml'), path.join(root, 'res', 'xml', 'accessory_filter.xml'));

// ---- plugin java file + MainActivity
function find(d){ for(const f of fs.readdirSync(d)){ const p = path.join(d,f); if(fs.statSync(p).isDirectory()){ const r = find(p); if(r) return r; } else if(f==='MainActivity.java') return p; } }
const ma = find(path.join(root,'java'));
const pkg = fs.readFileSync(ma,'utf8').match(/package\s+([\w.]+);/)[1];
let plugin = fs.readFileSync(path.join(__dirname,'native','UsbSerialPlugin.java'),'utf8');
plugin = plugin.replace(/^package\s+[\w.]+;/, `package ${pkg};`).replace('com.thadinana.gsc.USB_PERMISSION', pkg + '.USB_PERMISSION');
fs.writeFileSync(path.join(path.dirname(ma), 'UsbSerialPlugin.java'), plugin);
fs.writeFileSync(ma, `package ${pkg};

import android.os.Bundle;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(UsbSerialPlugin.class);
        registerPlugin(local.djiunchained.voc.VocPlugin.class);
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // true edge-to-edge: draw under the notch / camera cutout and system bars
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        getWindow().setStatusBarColor(0xFF07111E);
        getWindow().setNavigationBarColor(0xFF07111E);
        hideBars();
    }
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }
    private void hideBars() {
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsetsCompat.Type.systemBars());
    }
}
`);

// ---- gradle: jitpack repo + usb-serial-for-android
const rootGradle = path.join(__dirname, 'android', 'build.gradle');
let g = fs.readFileSync(rootGradle, 'utf8');
if (!g.includes('jitpack.io')) g = g.replace(/mavenCentral\(\)/g, "mavenCentral()\n        maven { url 'https://jitpack.io' }");
fs.writeFileSync(rootGradle, g);
const appGradle = path.join(__dirname, 'android', 'app', 'build.gradle');
let a = fs.readFileSync(appGradle, 'utf8');
if (!a.includes('usb-serial-for-android'))
  a = a.replace(/dependencies\s*\{/, "dependencies {\n    implementation 'com.github.mik3y:usb-serial-for-android:3.8.1'");
fs.writeFileSync(appGradle, a);
// ---- AI detection (MediaPipe) : dependency, ABI filter, model download at build time, minSdk 24
let a2 = fs.readFileSync(appGradle, 'utf8');
if (!a2.includes('tasks-vision')) {
  a2 = a2.replace(/dependencies\s*\{/, "dependencies {\n    implementation 'com.google.mediapipe:tasks-vision:0.10.14'\n    implementation 'org.tensorflow:tensorflow-lite:2.14.0'\n    implementation 'org.opencv:opencv:4.9.0'");
  a2 = a2.replace(/defaultConfig\s*\{/, "defaultConfig {\n        ndk { abiFilters 'arm64-v8a', 'armeabi-v7a' }");
  a2 += `
// Downloads the detection model (EfficientDet-Lite0, ~4 MB) into assets when building.
// If the download fails the build still works - the app just runs without AI detection.
task downloadDetector {
    def f = file("src/main/assets/detector.tflite")
    outputs.file(f)
    onlyIf { !f.exists() || f.length() < 100000 }
    doLast {
        f.parentFile.mkdirs()
        def url = "https://huggingface.co/litert-community/MediaPipe-ObjectDetector-EfficientDet-Lite0/resolve/main/efficientdet_lite0_int8.tflite"
        def ok = false
        for (int i = 1; i <= 4 && !ok; i++) {
            try {
                def c = new URL(url).openConnection()
                c.setConnectTimeout(30000); c.setReadTimeout(60000)
                c.instanceFollowRedirects = true
                c.getInputStream().withCloseable { ins -> f.withOutputStream { it << ins } }
                ok = f.length() > 100000
            } catch (Exception e) {
                println "detector model download attempt \${i} failed: \${e}"
                Thread.sleep(3000)
            }
        }
        if (!ok) { f.delete(); println "WARNING: detector model not downloaded - AI detection disabled in this build" }
    }
}
preBuild.dependsOn downloadDetector

android {
    packaging { jniLibs { pickFirsts += ['**/libc++_shared.so'] } }
}

// NanoTrack models (small ONNX files). If the download fails the app falls back to the built-in tracker.
task downloadNano {
    def dir = file("src/main/assets")
    onlyIf { !new File(dir, "nanotrack_backbone_sim.onnx").exists() || !new File(dir, "nanotrack_head_sim.onnx").exists() }
    doLast {
        dir.mkdirs()
        def base = "https://github.com/HonglinChu/SiamTrackers/raw/master/NanoTrack/models/nanotrackv2/"
        ["nanotrack_backbone_sim.onnx", "nanotrack_head_sim.onnx"].each { name ->
            def f = new File(dir, name)
            if (f.exists() && f.length() > 50000) return
            def ok = false
            for (int i = 1; i <= 3 && !ok; i++) {
                try {
                    def c = new URL(base + name).openConnection()
                    c.setConnectTimeout(30000); c.setReadTimeout(60000)
                    c.instanceFollowRedirects = true
                    c.getInputStream().withCloseable { ins -> f.withOutputStream { it << ins } }
                    ok = f.length() > 50000
                } catch (Exception e) {
                    println "NanoTrack model download attempt \${i} failed (\${name}): \${e}"
                    Thread.sleep(3000)
                }
            }
            if (!ok) { f.delete(); println "WARNING: \${name} not downloaded - NanoTrack disabled in this build" }
        }
    }
}
preBuild.dependsOn downloadNano
`;
  fs.writeFileSync(appGradle, a2);
}
// optional YOLO model: put yolo11n.tflite into native/voc/assets/
const yoloSrc = path.join(__dirname, 'native', 'voc', 'assets');
if (fs.existsSync(yoloSrc)) {
  const assetsDir = path.join(root, 'assets'); fs.mkdirSync(assetsDir, { recursive: true });
  for (const f of fs.readdirSync(yoloSrc)) if (f.endsWith('.tflite') || f.endsWith('.onnx')) fs.copyFileSync(path.join(yoloSrc, f), path.join(assetsDir, f));
}
const varsFile = path.join(__dirname, 'android', 'variables.gradle');
if (fs.existsSync(varsFile)) {
  let v = fs.readFileSync(varsFile, 'utf8');
  v = v.replace(/minSdkVersion\s*=\s*\d+/, 'minSdkVersion = 26');
  fs.writeFileSync(varsFile, v);
}
console.log('Android project patched.');
