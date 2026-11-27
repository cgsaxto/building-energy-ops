import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

// The console talks to core-api on its own origin: in development Vite proxies /api, in Compose nginx does
// (web/nginx.conf.template). core-api therefore needs no CORS.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: { "/api": process.env.CORE_API_URL ?? "http://localhost:8080" },
  },
  test: {
    environment: "jsdom",
    globals: true,
    setupFiles: ["src/test-setup.ts"],
  },
});
