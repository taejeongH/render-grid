import { expect, test } from '@playwright/test'

test('실제 Worker 등록 이력과 현재 상태를 대시보드에 표시한다', async ({ page }, testInfo) => {
  test.skip(!process.env.COMPOSE_WEB_URL, '전용 Compose URL이 필요합니다.')
  const response = await page.request.get('/api/v1/workers')
  expect(response.ok()).toBeTruthy()
  const workers = await response.json() as { id: number; name: string; status: string }[]
  expect(workers.length).toBeGreaterThanOrEqual(2)
  await page.goto('/jobs')
  const section = page.getByRole('region', { name: 'Worker 현황' })
  const labels: Record<string, string> = { IDLE: '대기', BUSY: '작업 중', OFFLINE: '오프라인' }
  for (const worker of workers) {
    await expect(section.getByText(`${worker.name} #${worker.id} ${labels[worker.status]}`, { exact: true })).toBeVisible()
  }
  await page.screenshot({ path: testInfo.outputPath('compose-workers.png'), fullPage: true })
})

test('Compose 실제 업로드·분석·Job 생성과 렌더링을 검증한다', async ({ page }, testInfo) => {
  test.skip(!process.env.COMPOSE_WEB_URL || !process.env.COMPOSE_PROJECT_ZIP, '전용 Compose URL과 검증 ZIP이 필요합니다.')
  const errors: string[] = []
  page.on('pageerror', error => errors.push(error.message))
  await page.goto('/')
  await page.getByLabel('프로젝트 ZIP').setInputFiles(process.env.COMPOSE_PROJECT_ZIP!)
  await page.getByRole('button', { name: '프로젝트 업로드', exact: true }).click()
  await expect(page.getByText(/업로드 완료:/)).toBeVisible({ timeout: 30_000 })
  await page.getByLabel('Blender 파일', { exact: true }).selectOption('png.blend')
  await page.getByRole('button', { name: 'Scene 분석', exact: true }).click()
  await expect(page.getByRole('checkbox', { name: '선택 Scene', exact: true })).toBeEnabled({ timeout: 90_000 })
  await page.getByRole('checkbox', { name: '선택 Scene', exact: true }).check()
  await page.getByLabel('선택 Scene 시작 프레임').fill('1')
  await page.getByLabel('선택 Scene 종료 프레임').fill('2')
  await page.getByRole('button', { name: 'Job 생성', exact: true }).click()
  await page.getByRole('button', { name: /Job #\d+ 보기/ }).click({ timeout: 90_000 })
  await expect(page).toHaveURL(/\/jobs\/\d+$/, { timeout: 90_000 })
  const jobId = page.url().split('/').at(-1)
  // 실제 서버 완료와 대시보드의 Polling 반영을 함께 확인한다.
  await expect.poll(async () => {
    const response = await page.request.get(`/api/v1/jobs/${jobId}`)
    expect(response.ok()).toBeTruthy()
    return (await response.json()).status
  }, { timeout: 90_000 }).toBe('COMPLETED')
  const outputs = await page.request.get(`/api/v1/jobs/${jobId}/outputs`)
  expect(await outputs.json()).toHaveLength(2)
  const download = await page.request.get(`/api/v1/jobs/${jobId}/outputs/1/download`)
  expect(download.ok()).toBeTruthy()
  expect((await download.body()).subarray(0, 8).toString('hex')).toBe('89504e470d0a1a0a')
  await expect(page.getByText('전체 2 · 완료 2', { exact: false })).toBeVisible({ timeout: 15_000 })
  await page.getByRole('button', { name: /프레임 1.*완료/ }).click()
  await page.getByRole('button', { name: /Attempt #\d+ 로그 보기/ }).click()
  await expect(page.locator('pre')).toContainText('Blender')
  await page.getByRole('button', { name: '미리보기', exact: true }).first().click()
  const preview = page.getByRole('img', { name: '프레임 1 렌더링 결과' })
  await expect(preview).toBeVisible()
  await expect.poll(() => preview.evaluate((image: HTMLImageElement) => image.naturalWidth)).toBeGreaterThan(0)
  const downloaded = page.waitForEvent('download')
  await page.getByRole('link', { name: '성공 프레임 ZIP 다운로드' }).click()
  expect((await downloaded).suggestedFilename()).toBe(`job-${jobId}.zip`)
  await page.screenshot({ path: testInfo.outputPath('compose-job.png'), fullPage: true })
  expect(errors).toEqual([])
})

test('실제 실패 재실행과 Blender 취소·Job 삭제를 웹에서 처리한다', async ({ page }, testInfo) => {
  test.skip(!process.env.COMPOSE_WEB_URL || !process.env.COMPOSE_PROJECT_ID, '전용 Compose URL과 프로젝트 ID가 필요합니다.')
  const create = async (blendFile: string) => {
    const response = await page.request.post('/api/v1/jobs', {
      data: { projectId: Number(process.env.COMPOSE_PROJECT_ID), blendFile, sceneName: '선택 Scene', startFrame: 1, endFrame: 1 },
    })
    expect(response.status()).toBe(201)
    return (await response.json()).jobId as number
  }
  const status = async (jobId: number) => (await (await page.request.get(`/api/v1/jobs/${jobId}`)).json()).status
  const failedJob = await create('missing.blend')
  await expect.poll(() => status(failedJob), { timeout: 30_000 }).toBe('FAILED')
  await page.goto(`/jobs/${failedJob}`)
  await page.getByRole('button', { name: '실패 프레임 재실행' }).click()
  await page.getByRole('button', { name: '확인', exact: true }).click()
  await expect.poll(async () => {
    const tasks = await (await page.request.get(`/api/v1/jobs/${failedJob}/tasks`)).json()
    return [tasks.items[0].executionRound, tasks.items[0].status]
  }, { timeout: 30_000 }).toEqual([2, 'FAILED'])
  await page.getByRole('button', { name: /프레임 1.*실패/ }).click()
  await expect(page.getByText(/ASSET_MISSING:/).first()).toBeVisible({ timeout: 15_000 })
  await page.getByRole('button', { name: /Attempt #\d+ 로그 보기/ }).first().click()
  await expect(page.locator('pre')).toContainText('missing.png')
  await page.screenshot({ path: testInfo.outputPath('compose-failure.png'), fullPage: true })

  const slowJob = await create('slow.blend')
  await expect.poll(async () => {
    const tasks = await (await page.request.get(`/api/v1/jobs/${slowJob}/tasks`)).json()
    const attempts = await (await page.request.get(`/api/v1/jobs/${slowJob}/tasks/${tasks.items[0].id}/attempts`)).json()
    return attempts.items[0]?.startedAt
  }, { timeout: 30_000 }).toBeTruthy()
  await page.goto(`/jobs/${slowJob}`)
  await page.getByRole('button', { name: 'Job 취소' }).click()
  await page.getByRole('button', { name: '확인', exact: true }).click()
  await expect.poll(() => status(slowJob), { timeout: 30_000 }).toBe('CANCELLED')
  await expect(page.getByRole('button', { name: 'Job 삭제' })).toBeEnabled({ timeout: 15_000 })
  await page.getByRole('button', { name: 'Job 삭제' }).click()
  await page.getByRole('button', { name: '확인', exact: true }).click()
  await expect(page).toHaveURL(/\/jobs$/)
  expect((await page.request.get(`/api/v1/jobs/${slowJob}`)).status()).toBe(404)
})
