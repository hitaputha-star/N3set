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
console.log('Android project patched.');
