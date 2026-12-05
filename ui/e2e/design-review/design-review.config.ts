// SPDX-License-Identifier: Apache-2.0
//
// Playwright configuration of the design review capture (ADR-0010 C-283 (2), README.md in this
// folder). One Chromium, one worker, no retries. By default it serves the design review build
// (`vite build --mode design-review --outDir build/design-review-dist`, made by the
// `design-review` script) with `vite preview`; DESIGN_REVIEW_SERVER=dev serves the sources with the
// Vite dev server instead (no build, for quick looks while editing styles). The example API is
// answered inside the page (mock/router.ts), so no Argos server or database runs.
import { defineConfig } from '@playwright/test';

const PORT = Number.parseInt(process.env.DESIGN_REVIEW_PORT ?? '4329', 10);
const BASE = `http://127.0.0.1:${String(PORT)}`;
const DEV = process.env.DESIGN_REVIEW_SERVER === 'dev';
export const DESIGN_REVIEW_DIST = 'build/design-review-dist';

export default defineConfig({
  testDir: '.',
  testMatch: 'capture.spec.ts',
  outputDir: '../../test-results/design-review',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 60_000,
  reporter: [['list']],
  use: {
    baseURL: BASE,
    browserName: 'chromium',
    channel: 'chromium',
    deviceScaleFactor: 1,
    trace: 'off',
    screenshot: 'off',
    video: 'off',
  },
  webServer: {
    command: DEV
      ? `node node_modules/vite/bin/vite.js --host 127.0.0.1 --port ${String(PORT)} --strictPort`
      : `node node_modules/vite/bin/vite.js preview --host 127.0.0.1 --port ${String(PORT)} --strictPort --outDir ${DESIGN_REVIEW_DIST}`,
    cwd: '../..',
    url: `${BASE}/`,
    reuseExistingServer: false,
    timeout: 90_000,
    stdout: 'ignore',
    stderr: 'pipe',
  },
});
