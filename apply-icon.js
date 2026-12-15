// Replaces the launcher icon with icons/ic_launcher_*.png (runs after "capacitor-assets generate").
const fs = require('fs'), path = require('path');
const res = path.join(__dirname, 'android', 'app', 'src', 'main', 'res');
for (const d of ['mdpi', 'hdpi', 'xhdpi', 'xxhdpi', 'xxxhdpi']) {
  const dir = path.join(res, 'mipmap-' + d);
  fs.mkdirSync(dir, { recursive: true });
  fs.copyFileSync(path.join(__dirname, 'icons', `ic_launcher_${d}.png`), path.join(dir, 'ic_launcher.png'));
  fs.copyFileSync(path.join(__dirname, 'icons', `ic_launcher_round_${d}.png`), path.join(dir, 'ic_launcher_round.png'));
  for (const f of ['ic_launcher_foreground.png', 'ic_launcher_background.png']) {
    const p = path.join(dir, f); if (fs.existsSync(p)) fs.unlinkSync(p);
  }
}
// remove adaptive-icon definitions so the PNG above is used on every Android version
const any = path.join(res, 'mipmap-anydpi-v26');
if (fs.existsSync(any)) for (const f of fs.readdirSync(any)) if (f.startsWith('ic_launcher')) fs.unlinkSync(path.join(any, f));
console.log('Custom launcher icon applied.');
