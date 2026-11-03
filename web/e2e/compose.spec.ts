import { expect, test } from '@playwright/test'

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
  await expect(page.getByLabel('Scene', { exact: true })).toBeEnabled({ timeout: 90_000 })
  await page.getByLabel('시작 프레임').fill('1')
  await page.getByLabel('종료 프레임').fill('2')
  await page.getByRole('button', { name: 'Job 생성', exact: true }).click()
  await expect(page).toHaveURL(/\/jobs\/\d+$/, { timeout: 90_000 })
  const jobId = page.url().split('/').at(-1)
  // #16의 대시보드와 독립적으로 기존 공개 API의 완료·결과를 확인한다.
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
  await page.screenshot({ path: testInfo.outputPath('compose-job.png'), fullPage: true })
  expect(errors).toEqual([])
})
