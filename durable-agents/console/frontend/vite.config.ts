import { defineConfig } from 'vite';
import preact from '@preact/preset-vite';

// Builds into the console module's resources; the jar serves index.html at / and the files under assets/.
// `npm run dev` proxies the API to a console running on port 8092.
export default defineConfig({
  plugins: [preact()],
  base: './',
  build: {
    outDir: '../src/main/resources/com/provenmap/durableagents/console/ui',
    emptyOutDir: true,
    sourcemap: false,
  },
  server: { proxy: { '/api': 'http://127.0.0.1:8092' } },
});
