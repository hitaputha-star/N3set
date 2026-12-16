// Copies Leaflet (installed by npm) into www/leaflet so the map works inside the app.
const fs = require('fs'), path = require('path');
const src = path.join(__dirname, 'node_modules', 'leaflet', 'dist');
const dst = path.join(__dirname, 'www', 'leaflet');
function copy(a, b){
  fs.mkdirSync(b, {recursive:true});
  for(const f of fs.readdirSync(a)){
    const p = path.join(a,f), q = path.join(b,f);
    fs.statSync(p).isDirectory() ? copy(p,q) : fs.copyFileSync(p,q);
  }
}
if(!fs.existsSync(src)){ console.error('Run "npm install" first.'); process.exit(1); }
copy(src, dst);
console.log('Leaflet copied to www/leaflet');
