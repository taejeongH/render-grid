import { defineConfig } from '@playwright/test'

// 전용 Compose의 실제 API를 사용하며 모의 서버를 기동하지 않는다.
export default defineConfig({
  testDir: './e2e',
  testMatch: 'compose.spec.ts',
  timeout: 180_000,
  use: { baseURL: process.env.COMPOSE_WEB_URL, headless: true },
})
