// Bundled by esbuild into www/native-bridge.js (see "npm run bundle").
// Exposes native BLE, USB serial and text-to-speech to the dashboard page.
import { registerPlugin, Capacitor } from '@capacitor/core';
import { BleClient } from '@capacitor-community/bluetooth-le';
import { TextToSpeech } from '@capacitor-community/text-to-speech';

window.BleClient = BleClient;
window.UsbSerial = registerPlugin('UsbSerial');
window.Voc = registerPlugin('Voc');

// Android WebView has no speechSynthesis -> emulate the small part the dashboard uses.
if (Capacitor.isNativePlatform() && !('speechSynthesis' in window)) {
  let femaleIdx = null;
  const pickFemale = async () => {
    if (femaleIdx !== null) return femaleIdx;
    femaleIdx = -1;
    try {
      const { voices } = await TextToSpeech.getSupportedVoices();
      const en = voices.map((v, i) => ({ v, i })).filter(o => (o.v.lang || '').toLowerCase().startsWith('en'));
      const f = en.find(o => /female/i.test(o.v.name)) || en.find(o => /-x-(tpf|sfg|iob|iog|tpc)/i.test(o.v.name));
      if (f) femaleIdx = f.i;
    } catch (e) {}
    return femaleIdx;
  };
  window.SpeechSynthesisUtterance = function (t) { this.text = t; this.volume = 1; this.rate = 1; this.pitch = 1; };
  window.speechSynthesis = {
    onvoiceschanged: null,
    getVoices() { return []; },
    cancel() { try { TextToSpeech.stop(); } catch (e) {} },
    async speak(u) {
      try {
        const opt = { text: u.text, lang: 'en-US', rate: u.rate || 1, pitch: Math.max(u.pitch || 1, 1.1), volume: u.volume || 1, category: 'ambient' };
        const vi = await pickFemale();
        if (vi >= 0) opt.voice = vi;
        await TextToSpeech.speak(opt);
      } catch (e) {}
      if (u.onend) u.onend();
    }
  };
  window.__nativeTTS = true;
}
