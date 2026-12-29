import { defineConfig } from '@playwright/test';

export default defineConfig({
  // scripts 下的 Node 测试需要由 node --test 和 tsx 执行。
  testIgnore: '**/scripts/*.test.mjs',
  webServer: {
    command: 'node node_modules/vite/bin/vite.js --mode test --host 127.0.0.1 --strictPort',
    env: { BROWSER: 'none' },
    url: 'http://127.0.0.1:9527',
    reuseExistingServer: true
  }
});
