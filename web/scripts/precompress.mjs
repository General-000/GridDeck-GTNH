import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const outDir = path.resolve(__dirname, '../../src/main/resources/assets/griddeck/web');
const exts = new Set(['.html', '.js', '.css', '.svg', '.json']);

function walk(dir) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walk(full);
    } else if (exts.has(path.extname(entry.name))) {
      const raw = fs.readFileSync(full);
      const gz = zlib.gzipSync(raw, { level: 9 });
      fs.writeFileSync(full + '.gz', gz);
    }
  }
}

if (fs.existsSync(outDir)) {
  walk(outDir);
  console.log('[GridDeck] Pre-compressed static web assets in', outDir);
}
