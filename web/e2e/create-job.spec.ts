import { expect, test } from '@playwright/test'

test('업로드부터 생성까지 화면·키보드·로딩·오류 상태를 검증한다', async ({ page }, testInfo) => {
  const blendFile = 'project/scenes/긴 프로젝트 이름과 공백이 포함된 렌더링 파일 & lighting.blend'
  let finishUpload!: () => void
  let finishAnalysis!: () => void
  let finishCreate!: () => void
  const uploadGate = new Promise<void>(resolve => { finishUpload = resolve })
  const analysisGate = new Promise<void>(resolve => { finishAnalysis = resolve })
  const createGate = new Promise<void>(resolve => { finishCreate = resolve })
  let createCount = 0
  const errors: string[] = []
  page.on('pageerror', error => errors.push(error.message))
  await page.route('**/api/v1/**', async route => {
    const url = new URL(route.request().url())
    if (url.pathname === '/api/v1/projects') {
      await uploadGate
      await route.fulfill({ json: { id: 7, name: 'render-project.zip', blendFiles: ['another.blend', blendFile] } })
    } else if (url.pathname.endsWith('/analyses')) {
      expect(url.searchParams.get('blendFile')).toBe(blendFile)
      await analysisGate
      await route.fulfill({ status: 202, json: { id: 1, status: 'READY', resultVersion: 'test-v1', result: {
        scenes: [{ name: 'Interior', startFrame: 1, endFrame: 120 }, { name: 'Lighting', startFrame: -2, endFrame: 8 }],
        diagnostics: [{ code: 'ASSET_MISSING', path: '//textures/a-very-long-texture-reference-that-must-wrap-on-narrow-screens.png', message: '참조하는 에셋 파일을 ZIP 내부에서 찾을 수 없습니다.' }],
      } } })
    } else if (url.pathname === '/api/v1/jobs/batch') {
      createCount++
      expect(route.request().postDataJSON()).toEqual({ projectId: 7, blendFile, scenes: [{ sceneName: 'Lighting', startFrame: -5, endFrame: 8 }] })
      await createGate
      await route.fulfill(createCount === 1 ? { status: 503, json: { code: 'METADATA_ANALYSIS_TIMEOUT', message: 'Scene 분석 제한 시간을 초과했습니다.' } } : { status: 201, json: { jobs: [{ sceneName: 'Lighting', jobId: 42, status: 'PENDING', totalTasks: 14 }], totalTasks: 14 } })
    } else if (url.pathname === '/api/v1/jobs/42') {
      await route.fulfill({ json: { id: 42, projectId: 7, blendFile, sceneName: 'Lighting', startFrame: -5, endFrame: 8, status: 'PENDING', totalTasks: 14, completedTasks: 0, failedTasks: 0, runningTasks: 0, pendingTasks: 14, cancelledTasks: 0, progressPercent: 0, createdAt: '2026-11-03T00:00:00Z', startedAt: null, finishedAt: null } })
    } else if (url.pathname.endsWith('/tasks')) {
      await route.fulfill({ json: { items: [], page: 0, totalPages: 0, totalElements: 0 } })
    } else if (url.pathname.endsWith('/outputs')) {
      await route.fulfill({ json: [] })
    } else {
      throw new Error(`예상하지 못한 테스트 API 경로입니다: ${url.pathname}`)
    }
  })

  async function screenshot(name: string) {
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
    await page.screenshot({ path: testInfo.outputPath(`${name}.png`), fullPage: true, animations: 'disabled' })
  }

  await page.goto('/')
  await page.evaluate(() => document.fonts.ready)
  const fontSession = await page.context().newCDPSession(page)
  await fontSession.send('DOM.enable')
  await fontSession.send('CSS.enable')
  const { root } = await fontSession.send('DOM.getDocument')
  const renderedFonts = []
  for (const selector of ['h1', 'header span']) {
    const { nodeId } = await fontSession.send('DOM.querySelector', { nodeId: root.nodeId, selector })
    const { fonts } = await fontSession.send('CSS.getPlatformFontsForNode', { nodeId })
    expect(fonts.length).toBeGreaterThan(0)
    expect(fonts.every(font => font.isCustomFont && font.familyName.includes('Pretendard') && font.glyphCount > 0)).toBe(true)
    renderedFonts.push({ selector, fonts })
  }
  const fontResources = await page.evaluate(() => performance.getEntriesByType('resource')
    .filter(entry => entry.name.includes('Pretendard') && entry.name.includes('.woff2'))
    .map(entry => entry.name))
  expect(fontResources.length).toBeGreaterThan(0)
  expect(fontResources.every(url => new URL(url).origin === 'http://127.0.0.1:5185')).toBe(true)
  await testInfo.attach('pretendard-fonts', { body: JSON.stringify({ renderedFonts, fontResources }, null, 2), contentType: 'application/json' })
  await fontSession.detach()
  await page.keyboard.press('Tab')
  await expect(page.getByRole('button', { name: '프로젝트', exact: true })).toBeFocused()
  await page.keyboard.press('Tab')
  await expect(page.getByRole('button', { name: '작업 목록' })).toBeFocused()
  await page.keyboard.press('Tab')
  await expect(page.getByRole('button', { name: '새 Job 만들기' })).toBeFocused()
  await page.keyboard.press('Tab')
  await expect(page.getByLabel('프로젝트 ZIP')).toBeFocused()
  expect(await page.getByLabel('프로젝트 ZIP').evaluate(element => getComputedStyle(element).boxShadow)).not.toBe('none')
  await screenshot('01-keyboard-focus')
  await page.getByLabel('프로젝트 ZIP').setInputFiles({ name: 'render-project.zip', mimeType: 'application/zip', buffer: Buffer.from('브라우저 테스트 전용 ZIP 입력') })
  await page.keyboard.press('Tab')
  await expect(page.getByRole('button', { name: '프로젝트 업로드' })).toBeFocused()
  await page.keyboard.press('Enter')
  await expect(page.getByRole('button', { name: '업로드 중…' })).toBeDisabled()
  await expect(page.getByLabel('프로젝트 ZIP')).toBeDisabled()
  await screenshot('02-upload-loading')
  finishUpload()
  await expect(page.getByText('업로드 완료: render-project.zip')).toBeVisible()
  await page.getByLabel('Blender 파일', { exact: true }).selectOption(blendFile)
  await page.getByRole('button', { name: 'Scene 분석', exact: true }).click()
  await expect(page.getByRole('button', { name: 'Scene 분석 중…' })).toBeDisabled()
  await expect(page.getByLabel('Blender 파일', { exact: true })).toBeDisabled()
  await screenshot('03-analysis-loading')
  finishAnalysis()
  await page.getByRole('checkbox', { name: 'Lighting', exact: true }).check()
  await expect(page.getByLabel('Lighting 시작 프레임')).toHaveValue('-2')
  await expect(page.getByLabel('Lighting 종료 프레임')).toHaveValue('8')
  await page.getByLabel('Lighting 시작 프레임').fill('-5')
  await expect(page.getByLabel('에셋 진단')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Job 생성', exact: true })).toBeEnabled()
  await screenshot('04-ready')
  const startBox = await page.getByLabel('Lighting 시작 프레임').boundingBox()
  const endBox = await page.getByLabel('Lighting 종료 프레임').boundingBox()
  if (testInfo.project.name === 'narrow') expect(endBox!.y).toBeGreaterThan(startBox!.y)
  else expect(endBox!.x).toBeGreaterThan(startBox!.x)
  await page.getByLabel('Lighting 시작 프레임').fill('9')
  await expect(page.getByLabel('Lighting 시작 프레임')).toHaveAttribute('aria-invalid', 'true')
  await expect(page.getByRole('button', { name: 'Job 생성', exact: true })).toBeDisabled()
  await screenshot('05-validation')
  await page.getByLabel('Lighting 시작 프레임').fill('-5')
  await page.getByRole('button', { name: 'Job 생성', exact: true }).click()
  await expect(page.getByRole('button', { name: 'Job 생성 중…' })).toBeDisabled()
  await expect(page.getByLabel('Lighting 시작 프레임')).toBeDisabled()
  await screenshot('06-create-loading')
  finishCreate()
  await expect(page.getByRole('alert')).toBeFocused()
  await expect(page.getByRole('alert')).toContainText('METADATA_ANALYSIS_TIMEOUT')
  await screenshot('07-api-error')
  await page.getByRole('button', { name: 'Job 생성', exact: true }).click()
  await page.getByRole('button', { name: 'Job #42 보기' }).click()
  await expect(page).toHaveURL('/jobs/42')
  await expect(page.getByRole('heading', { name: 'Job #42' })).toBeVisible()
  await screenshot('08-created')
  expect(createCount).toBe(2)
  expect(errors).toEqual([])
})

