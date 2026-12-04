/// <reference types="vitest/config" />
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Server the dev proxy forwards /api to. Override to point the panel at the VPS:
//   CRONIOT_SERVER_URL=https://141.94.95.84:8443 npm run dev
const serverUrl = process.env.CRONIOT_SERVER_URL ?? "https://192.168.50.163:8443";

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      "/api": {
        target: serverUrl,
        changeOrigin: true,
        secure: false, // self-signed cert in dev
      },
    },
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
  },
});
