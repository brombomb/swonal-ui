import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'path';

export default defineConfig({
  plugins: [react()],
  root: path.resolve(__dirname, 'src/client'),
  build: {
    rollupOptions: {
      input: {
        main: path.resolve(__dirname, 'src/client/index.html'),
        readiness: path.resolve(__dirname, 'src/client/readiness.html'),
      },
    },
    target: ['es2018', 'firefox68', 'chrome70'],
    outDir: path.resolve(__dirname, 'dist/client'),
    emptyOutDir: true,
  },
  server: {
    port: 5173,
    proxy: {
      '/api': 'http://localhost:3000',
      '/mcp': 'http://localhost:3000',
      '/ws': {
        target: 'ws://localhost:3000',
        ws: true,
      },
    },
  },
});
