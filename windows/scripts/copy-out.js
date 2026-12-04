// After a build: copy this version's installer / Store package from dist\ to the project folder,
// where they're easy to find (older copies there are removed).
const fs = require('fs');
const path = require('path');

const root = path.join(__dirname, '..');
const { version } = require('../package.json');
const want = [`PhoneNAS-Windows-Setup-v${version}.exe`, `PhoneNAS-Windows-Store-v${version}.appx`];

for (const f of fs.readdirSync(root)) {
  if (/^PhoneNAS-Windows-(Setup|Store)-v.*\.(exe|appx)$/.test(f) && !want.includes(f)) fs.unlinkSync(path.join(root, f));
}
for (const f of want) {
  const src = path.join(root, 'dist', f);
  if (fs.existsSync(src)) { fs.copyFileSync(src, path.join(root, f)); console.log('Copied ' + path.join(root, f)); }
}
