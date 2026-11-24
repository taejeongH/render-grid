import { expect, test } from '@playwright/test'

test('비동기 분석 접수와 상태 조회 후 저장된 결과로 Job 생성을 준비한다', async ({ page }, testInfo) => {
  let reads = 0
  let requests = 0
  const metadata = { scenes: [{ name: '저장된 Scene', startFrame: 1, endFrame: 3 }], diagnostics: [] }
  await page.route('**/api/v1/**', async route => {
    const url = new URL(route.request().url())
    if (url.pathname === '/api/v1/projects') {
      await route.fulfill({ status: 201, json: { id: 7, name: 'async.zip', blendFiles: ['a.blend'] } })
    } else if (url.pathname.endsWith('/analyses')) {
      if (route.request().method() === 'POST') {
        requests++
        await route.fulfill({ status: 202, json: { id: 11, status: 'PENDING', result: null, recoveryRequired: false } })
      } else {
        reads++
        await route.fulfill({ json: { id: 11, status: reads === 1 ? 'ANALYZING' : 'READY', result: reads === 1 ? null : metadata, resultVersion: 'v1', recoveryRequired: false } })
      }
    } else throw new Error(`예상하지 못한 경로: ${url.pathname}`)
  })
  await page.goto('/')
  await page.getByLabel('프로젝트 ZIP', { exact: true }).setInputFiles({ name: 'async.zip', mimeType: 'application/zip', buffer: Buffer.from('fixture') })
  await page.getByRole('button', { name: '프로젝트 업로드', exact: true }).click()
  await page.getByRole('button', { name: 'Scene 분석', exact: true }).click()
  await expect(page.getByText('분석 대기 중입니다.')).toBeVisible()
  await expect(page.getByLabel('Blender 파일', { exact: true })).toBeEnabled()
  await expect(page.getByRole('button', { name: 'Job 생성', exact: true })).toBeDisabled()
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.screenshot({ path: testInfo.outputPath('metadata-pending.png'), fullPage: true })
  await page.getByRole('button', { name: '분석 상태 새로고침' }).click()
  await expect(page.getByText('백그라운드에서 분석 중입니다.')).toBeVisible()
  await page.getByRole('button', { name: '분석 상태 새로고침' }).click()
  await expect(page.getByRole('checkbox', { name: '저장된 Scene', exact: true })).toBeChecked()
  await expect(page.getByRole('button', { name: 'Job 생성', exact: true })).toBeEnabled()
  expect(requests).toBe(1)
})
