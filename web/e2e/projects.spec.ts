import { expect, test } from '@playwright/test'

test('기존 Project 재사용과 관련 Job 삭제 확인 및 삭제 중 화면을 검증한다', async ({ page }, testInfo) => {
  const project = { id: 4, name: '기존 프로젝트.zip', blendFiles: ['scene.blend'], status: 'ACTIVE', jobCount: 3, activeAnalyses: 1 }
  let deleting = false
  const errors: string[] = []
  page.on('pageerror', error => errors.push(error.message))
  await page.route('**/api/v1/projects**', async route => {
    if (route.request().method() === 'DELETE') {
      deleting = true
      await route.fulfill({ status: 202 })
    } else if (new URL(route.request().url()).pathname.endsWith('/4')) {
      await route.fulfill({ json: project })
    } else {
      await route.fulfill({ json: [{ ...project, status: deleting ? 'DELETING' : 'ACTIVE' }] })
    }
  })
  await page.goto('/')
  await page.getByRole('button', { name: '기존 프로젝트 선택' }).click()
  await page.getByRole('button', { name: '이 프로젝트로 Job 만들기' }).click()
  await expect(page).toHaveURL(/projectId=4/)
  await expect(page.getByLabel('Blender 파일', { exact: true })).toHaveValue('scene.blend')
  await expect(page.getByRole('button', { name: 'Scene 분석', exact: true })).toBeEnabled()
  await page.getByRole('button', { name: '프로젝트', exact: true }).click()
  await page.getByRole('button', { name: '기존 프로젝트.zip 삭제' }).click()
  const confirmation = page.getByRole('alertdialog', { name: '프로젝트 삭제 확인' })
  await expect(confirmation).toContainText('Job 3개')
  await expect(confirmation).toContainText('진행 중인 분석과 렌더링도 중단')
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.screenshot({ path: testInfo.outputPath('project-delete-confirm.png'), fullPage: true })
  await confirmation.getByRole('button', { name: '프로젝트와 Job 모두 삭제' }).click()
  await expect(page.getByText('삭제 중', { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '이 프로젝트로 Job 만들기' })).toBeDisabled()
  expect(errors).toEqual([])
})
