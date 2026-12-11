import { defineConfig } from 'vite';
import preact from '@preact/preset-vite';
import path from 'node:path';

export default defineConfig({
  plugins: [preact()],
  base: '/',
  build: {
    outDir: path.resolve(__dirname, '../src/main/resources/assets/griddeck/web'),
    emptyOutDir: true,
    sourcemap: false,
    target: 'es2020'
  }
});
