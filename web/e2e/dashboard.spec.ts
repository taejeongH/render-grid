import { expect, test } from '@playwright/test'

test('대시보드·실행 이력·로그·결과·재실행·취소·삭제를 연결한다', async ({ page }, testInfo) => {
  let state = 'PARTIALLY_COMPLETED'
  let failJobs = false
  let failPreview = true
  const job = () => ({
    id: 1,
    projectId: 2,
    sceneName: 'Lighting',
    blendFile: 'scene/긴 파일 이름.blend',
    startFrame: -1,
    endFrame: 1,
    status: state,
    totalTasks: 3,
    completedTasks: 2,
    failedTasks: state === 'PARTIALLY_COMPLETED' ? 1 : 0,
    runningTasks: 0,
    pendingTasks: state === 'PENDING' ? 1 : 0,
    cancelledTasks: state === 'CANCELLED' ? 1 : 0,
    progressPercent: 66.67,
    createdAt: '2026-11-03T00:00:00Z',
    startedAt: null,
    finishedAt: null,
  })
  const paged = (items: unknown[]) => ({ items, page: 0, totalPages: 1, totalElements: items.length })
  const errors: string[] = []
  page.on('pageerror', (error) => errors.push(error.message))
  await page.route('**/api/v1/**', async (route) => {
    const url = new URL(route.request().url())
    const path = url.pathname.replace('/api/v1', '')
    const method = route.request().method()
    if (method === 'POST') {
      state = path.endsWith('/retry') ? 'PENDING' : 'CANCELLED'
      await route.fulfill({ status: 202 })
    } else if (method === 'DELETE') {
      await route.fulfill({ status: 204 })
    } else if (path.endsWith('/preview')) {
      await route.fulfill(
        failPreview
          ? {
              status: 503,
              json: { code: 'OUTPUT_PREVIEW_UNAVAILABLE', message: '미리보기를 생성할 수 없습니다.' },
            }
          : {
              contentType: 'image/png',
              body: Buffer.from(
                'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aX1sAAAAASUVORK5CYII=',
                'base64',
              ),
            },
      )
    } else if (path.endsWith('/download')) {
      const zip = path === '/jobs/1/outputs/download'
      await route.fulfill({
        contentType: zip ? 'application/zip' : 'image/x-exr',
        headers: { 'Content-Disposition': `attachment; filename="${zip ? 'job-1.zip' : 'frame--1.exr'}"` },
        body: '다운로드 연결 검증용 데이터',
      })
    } else if (path.endsWith('/log')) {
      await route.fulfill({
        json: { text: '<script>위험한 HTML이 아닌 텍스트 로그</script>\nRENDER_FAILED', truncated: true },
      })
    } else if (path.includes('/attempts')) {
      await route.fulfill({
        json: paged([
          {
            id: 5,
            workerId: 4,
            attemptNumber: 4,
            executionRound: 1,
            status: 'FAILED',
            assignedAt: '2026-11-03T00:00:00Z',
            startedAt: null,
            finishedAt: null,
            executionDurationMillis: 120,
            processExitCode: 1,
            failureReason: 'RENDER_FAILED',
            errorMessage: '렌더링 실패',
          },
        ]),
      })
    } else if (path.endsWith('/tasks')) {
      await route.fulfill({
        json: paged([
          {
            id: 3,
            frameNumber: 1,
            status: state === 'PARTIALLY_COMPLETED' ? 'FAILED' : state === 'CANCELLED' ? 'CANCELLED' : 'PENDING',
            executionRound: 1,
            retryCount: 3,
          },
        ]),
      })
    } else if (path.endsWith('/outputs')) {
      await route.fulfill({ json: [{ id: 7, frameNumber: -1, fileFormat: 'EXR', fileSize: 100 }] })
    } else if (path === '/jobs/1') {
      await route.fulfill({ json: job() })
    } else if (path === '/jobs') {
      await route.fulfill(
        failJobs
          ? { status: 503, json: { code: 'INTERNAL_SERVER_ERROR', message: '서버 오류입니다.' } }
          : { json: paged([job()]) },
      )
    } else if (path === '/workers') {
      await route.fulfill({
        json: [
          {
            id: 4,
            name: 'Worker A',
            status: 'BUSY',
            availableSlots: 0,
            lastHeartbeatAt: '2026-11-03T00:00:00Z',
            activeTasks: [{ jobId: 1, taskId: 3, attemptId: 5, frameNumber: 1 }],
          },
        ],
      })
    }
  })
  async function screenshot(name: string) {
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth),
    ).toBe(true)
    await page.screenshot({ path: testInfo.outputPath(`${name}.png`), fullPage: true, animations: 'disabled' })
  }
  await page.goto('/jobs')
  await expect(page.getByText('Worker A #4')).toBeVisible()
  await screenshot('dashboard')
  failJobs = true
  await expect(page.getByRole('alert')).toContainText('서버 오류입니다.', { timeout: 10000 })
  await expect(page.getByRole('button', { name: 'Job #1 · Lighting' })).toBeVisible()
  failJobs = false
  await page.getByRole('button', { name: '다시 시도', exact: true }).click()
  await expect(page.getByRole('alert')).toHaveCount(0)
  await page.getByRole('button', { name: 'Job #1 · Lighting' }).click()
  await page.getByRole('button', { name: /프레임 1.*실패/ }).click()
  await expect(page.getByText('RENDER_FAILED: 렌더링 실패')).toBeVisible()
  await page.getByRole('button', { name: 'Attempt #5 로그 보기' }).click()
  await expect(page.locator('pre')).toContainText('<script>위험한 HTML이 아닌 텍스트 로그</script>')
  await expect(page.getByRole('link', { name: '원본 다운로드' })).toHaveAttribute(
    'href',
    '/api/v1/jobs/1/outputs/-1/download',
  )
  await page.getByRole('button', { name: '미리보기', exact: true }).click()
  await expect(page.getByText(/미리보기를 불러오지 못했습니다/)).toBeVisible()
  await screenshot('detail')
  failPreview = false
  await page.getByRole('button', { name: '미리보기 다시 시도' }).click()
  await expect(page.getByRole('img', { name: '프레임 -1 렌더링 결과' })).toBeVisible()
  await expect.poll(() => page.getByRole('img').evaluate((image: HTMLImageElement) => image.naturalWidth)).toBe(1)
  for (const [label, filename] of [
    ['원본 다운로드', 'frame--1.exr'],
    ['성공 프레임 ZIP 다운로드', 'job-1.zip'],
  ]) {
    const downloaded = page.waitForEvent('download')
    await page.getByRole('link', { name: label }).click()
    expect((await downloaded).suggestedFilename()).toBe(filename)
  }
  await page.getByRole('button', { name: '실패 프레임 재실행' }).click()
  await page.getByRole('button', { name: '확인', exact: true }).click()
  await expect(page.getByRole('button', { name: 'Job 취소' })).toBeEnabled()
  await page.getByRole('button', { name: 'Job 취소' }).click()
  await page.getByRole('button', { name: '확인', exact: true }).click()
  await expect(page.getByRole('button', { name: 'Job 삭제' })).toBeEnabled()
  await expect(page.getByRole('link', { name: '원본 다운로드' })).toBeVisible()
  await page.getByRole('button', { name: 'Job 삭제' }).click()
  await page.getByRole('button', { name: '확인', exact: true }).click()
  await expect(page).toHaveURL(/\/jobs$/)
  expect(errors).toEqual([])
})
