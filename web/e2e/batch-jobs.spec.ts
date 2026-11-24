import { expect, test } from '@playwright/test'

test('여러 Scene 범위·합계 검증과 입력 순서의 생성 결과를 표시한다', async ({ page }, testInfo) => {
  let finish!: () => void
  const gate = new Promise<void>(resolve => { finish = resolve })
  let creates = 0
  await page.route('**/api/v1/**', async route => {
    const url = new URL(route.request().url())
    if (url.pathname === '/api/v1/projects') await route.fulfill({ status: 201, json: { id: 1, name: 'batch.zip', blendFiles: ['main.blend'] } })
    else if (url.pathname.endsWith('/analyses')) await route.fulfill({ status: 202, json: { id: 1, status: 'READY', result: { scenes: [{ name: 'Scene A', startFrame: 1, endFrame: 2 }, { name: 'Scene B', startFrame: 5, endFrame: 7 }], diagnostics: [] } } })
    else if (url.pathname === '/api/v1/jobs/batch') {
      creates++
      expect(route.request().postDataJSON()).toEqual({ projectId: 1, blendFile: 'main.blend', scenes: [
        { sceneName: 'Scene B', startFrame: 5, endFrame: 7, outputPrefix: 'EJD_001' }, { sceneName: 'Scene A', startFrame: 1, endFrame: 2 },
      ] })
      await gate
      await route.fulfill({ status: 201, json: { jobs: [{ sceneName: 'Scene B', jobId: 12, status: 'PENDING', totalTasks: 3 }, { sceneName: 'Scene A', jobId: 13, status: 'PENDING', totalTasks: 2 }], totalTasks: 5 } })
    } else throw new Error(`예상하지 못한 경로: ${url.pathname}`)
  })
  await page.goto('/')
  await page.getByLabel('프로젝트 ZIP', { exact: true }).setInputFiles({ name: 'batch.zip', mimeType: 'application/zip', buffer: Buffer.from('fixture') })
  await page.getByRole('button', { name: '프로젝트 업로드', exact: true }).click()
  await page.getByRole('button', { name: 'Scene 분석', exact: true }).click()
  await page.getByRole('checkbox', { name: 'Scene B', exact: true }).check()
  await page.getByRole('checkbox', { name: 'Scene A', exact: true }).check()
  await page.getByLabel('Scene B 출력 접두사 (선택)').fill('NUL')
  await expect(page.getByRole('button', { name: 'Job 생성', exact: true })).toBeDisabled()
  await page.getByLabel('Scene B 출력 접두사 (선택)').fill('EJD_001')
  await page.getByLabel('Scene A 종료 프레임').fill('9999')
  await expect(page.getByRole('button', { name: 'Job 생성', exact: true })).toBeDisabled()
  await expect(page.getByText('한 요청의 전체 Task는 최대 10,000개까지 생성할 수 있습니다.')).toBeVisible()
  await page.getByLabel('Scene A 종료 프레임').fill('2')
  await expect(page.getByText('2개 Scene · 총 5 Task')).toBeVisible()
  await page.getByRole('button', { name: 'Job 생성', exact: true }).dblclick()
  await expect(page.getByRole('button', { name: 'Job 생성 중…' })).toBeDisabled()
  finish()
  await expect(page.getByText('Job 2개 생성 완료')).toBeVisible()
  await expect(page.getByRole('region', { name: '생성 결과' }).getByRole('button', { name: /Job #\d+ 보기/ })).toHaveText(['Job #12 보기', 'Job #13 보기'])
  await expect(page.getByRole('button', { name: 'Job 생성', exact: true })).toBeDisabled()
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.screenshot({ path: testInfo.outputPath('batch-created.png'), fullPage: true })
  expect(creates).toBe(1)
})
