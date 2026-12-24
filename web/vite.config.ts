import { readFileSync } from 'node:fs';
import path from 'node:path';
import { defineConfig } from 'vitest/config';
import preact from '@preact/preset-vite';

const pkgPath = path.resolve(__dirname, 'package.json');
const pkg = JSON.parse(readFileSync(pkgPath, 'utf-8')) as { version?: string };
const appVersion = (process.env.GRIDDECK_VERSION || pkg.version || '2.6.0').trim();

export default defineConfig({
  plugins: [preact()],
  base: '/',
  define: {
    __APP_VERSION__: JSON.stringify(appVersion)
  },
  build: {
    outDir: path.resolve(__dirname, '../src/main/resources/assets/griddeck/web'),
    emptyOutDir: true,
    sourcemap: false,
    target: 'es2020'
  },
  test: {
    environment: 'happy-dom',
    include: ['src/**/*.test.ts', 'src/**/*.test.tsx']
  }
});
