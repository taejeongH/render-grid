import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import App from './App'
import { validateOutputPrefix } from './api'

const fetchMock = vi.fn<typeof fetch>()
const project = { id: 7, name: 'project.zip', blendFiles: ['a.blend', '폴더/b & c.blend'] }
const metadata = { scenes: [{ name: 'First', startFrame: 1, endFrame: 120 }, { name: 'Second', startFrame: -2, endFrame: 8 }], diagnostics: [] }
const response = (body: unknown, status = 200) => {
  const normalized = body && typeof body === 'object' && 'jobId' in body ? { jobs: [{ sceneName: 'Second', jobId: body.jobId, status: 'PENDING', totalTasks: 14 }], totalTasks: 14 } : body
  const payload = normalized && typeof normalized === 'object' && 'scenes' in normalized
    ? { id: 1, status: 'READY', attempts: 1, result: normalized, resultVersion: 'test-v1', errorCode: null, recoveryRequired: false } : normalized
  return new Response(JSON.stringify(payload), { status, headers: { 'Content-Type': 'application/json' } })
}

beforeEach(() => {
  window.history.replaceState(null, '', '/')
  vi.stubGlobal('fetch', fetchMock.mockReset())
  vi.spyOn(window, 'scrollTo').mockImplementation(() => {})
})

async function upload() {
  const user = userEvent.setup()
  await user.upload(screen.getByLabelText('프로젝트 ZIP'), new File(['zip'], 'project.zip'))
  await user.click(screen.getByRole('button', { name: '프로젝트 업로드' }))
  await screen.findByText('업로드 완료: project.zip')
  return user
}

async function analyze() {
  const user = await upload()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), project.blendFiles[1])
  await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  await screen.findByRole('checkbox', { name: 'Second' })
  await user.click(screen.getByRole('checkbox', { name: 'Second' }))
  return user
}

it('다중 파일·Scene 선택, 기본 범위 변경 후 정확한 요청을 보내고 상세 경로로 이동한다', async () => {
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(metadata)).mockResolvedValueOnce(response({ jobId: 42 }, 201))
  render(<App />)
  const user = await analyze()
  expect(screen.getByLabelText(/시작 프레임$/)).toHaveValue(-2)
  expect(screen.getByLabelText(/종료 프레임$/)).toHaveValue(8)
  await user.clear(screen.getByLabelText(/시작 프레임$/))
  await user.type(screen.getByLabelText(/시작 프레임$/), '-5')
  await user.click(screen.getByRole('button', { name: 'Job 생성' }))
  await user.click(await screen.findByRole('button', { name: 'Job #42 보기' }))
  await screen.findByRole('heading', { name: 'Job #42' })
  expect(window.location.pathname).toBe('/jobs/42')
  const formData = fetchMock.mock.calls[0][1]?.body as FormData
  expect((formData.get('file') as File).name).toBe('project.zip')
  expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/projects/7/analyses?blendFile=%ED%8F%B4%EB%8D%94%2Fb+%26+c.blend&refresh=false')
  expect(JSON.parse(fetchMock.mock.calls[2][1]?.body as string)).toEqual({ projectId: 7, blendFile: project.blendFiles[1], scenes: [{ sceneName: 'Second', startFrame: -5, endFrame: 8 }] })
})

it('Scene 변경 시 기본값을 복구하고 파일 변경 시 이전 분석·프레임을 폐기한다', async () => {
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(metadata))
  render(<App />)
  const user = await analyze()
  await user.click(screen.getByRole('checkbox', { name: 'First' }))
  await user.click(screen.getByRole('checkbox', { name: 'Second' }))
  expect(screen.getByLabelText(/시작 프레임$/)).toHaveValue(1)
  expect(screen.getByLabelText(/종료 프레임$/)).toHaveValue(120)
  await user.selectOptions(screen.getByLabelText('Blender 파일'), 'a.blend')
  expect(screen.queryByRole('checkbox', { name: 'First' })).not.toBeInTheDocument()
  expect(screen.queryByLabelText(/시작 프레임$/)).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
})

it('잘못된 파일과 빈 ZIP을 서버에 보내지 않는다', async () => {
  const user = userEvent.setup({ applyAccept: false })
  render(<App />)
  for (const file of [new File(['blend'], 'a.blend'), new File([], 'empty.zip')]) {
    await user.upload(screen.getByLabelText('프로젝트 ZIP'), file)
    await user.click(screen.getByRole('button', { name: '프로젝트 업로드' }))
    expect(screen.getByRole('alert')).toHaveTextContent('내용이 있는 .zip 파일')
  }
  expect(fetchMock).not.toHaveBeenCalled()
})

it('업로드 실패를 안내하고 재시도를 허용한다', async () => {
  fetchMock.mockResolvedValueOnce(response({ code: 'PROJECT_INVALID_ARCHIVE', message: '유효하지 않은 ZIP입니다.' }, 422)).mockResolvedValueOnce(response(project))
  render(<App />)
  const user = userEvent.setup()
  await user.upload(screen.getByLabelText('프로젝트 ZIP'), new File(['zip'], 'project.zip'))
  await user.click(screen.getByRole('button', { name: '프로젝트 업로드' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('유효하지 않은 ZIP입니다. (PROJECT_INVALID_ARCHIVE)')
  await user.click(screen.getByRole('button', { name: '프로젝트 업로드' }))
  await screen.findByText('업로드 완료: project.zip')
  expect(screen.queryByRole('alert')).not.toBeInTheDocument()
})

it('분석 실패 후 재시도하며 에셋 진단은 생성 자체를 막지 않는다', async () => {
  fetchMock.mockResolvedValueOnce(response(project))
    .mockResolvedValueOnce(response({ code: 'METADATA_ANALYSIS_TIMEOUT', message: '분석 시간이 초과되었습니다.' }, 503))
    .mockResolvedValueOnce(response({ ...metadata, diagnostics: [{ code: 'ASSET_MISSING', path: '//missing.png', message: '에셋 파일을 찾을 수 없습니다.' }] }))
  render(<App />)
  const user = await upload()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), 'a.blend')
  await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('METADATA_ANALYSIS_TIMEOUT')
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
  await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  expect(await screen.findByLabelText('에셋 진단')).toHaveTextContent('//missing.png')
  await user.click(screen.getByRole('checkbox', { name: 'First' }))
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
})

it('생성 중 입력과 중복 제출을 막고 실패 시 선택을 보존한다', async () => {
  let resolveCreate!: (response: Response) => void
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(metadata))
    .mockImplementationOnce(() => new Promise(resolve => { resolveCreate = resolve }))
  render(<App />)
  const user = await analyze()
  await user.dblClick(screen.getByRole('button', { name: 'Job 생성' }))
  expect(screen.getByRole('button', { name: 'Job 생성 중…' })).toBeDisabled()
  expect(screen.getByLabelText('Blender 파일')).toBeDisabled()
  expect(screen.getByLabelText(/시작 프레임$/)).toBeDisabled()
  expect(fetchMock).toHaveBeenCalledTimes(3)
  resolveCreate(response({ code: 'JOB_SCENE_NOT_FOUND', message: 'Scene을 찾을 수 없습니다.' }, 422))
  expect(await screen.findByRole('alert')).toHaveTextContent('JOB_SCENE_NOT_FOUND')
  expect(screen.getByRole('checkbox', { name: 'Second' })).toBeChecked()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
})

it('업로드·분석 중 로딩과 입력 잠금을 표시한다', async () => {
  let finish!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  render(<App />)
  const user = userEvent.setup()
  await user.upload(screen.getByLabelText('프로젝트 ZIP'), new File(['zip'], 'project.zip'))
  await user.dblClick(screen.getByRole('button', { name: '프로젝트 업로드' }))
  expect(screen.getByRole('button', { name: '업로드 중…' })).toBeDisabled()
  expect(screen.getByLabelText('프로젝트 ZIP')).toBeDisabled()
  expect(fetchMock).toHaveBeenCalledTimes(1)
  finish(response({ ...project, blendFiles: ['a.blend'] }))
  await screen.findByText('업로드 완료: project.zip')
  expect(screen.getByLabelText('Blender 파일')).toHaveValue('a.blend')
  fetchMock.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  expect(screen.getByRole('button', { name: 'Scene 분석 중…' })).toBeDisabled()
  expect(screen.getByLabelText('Blender 파일')).toBeDisabled()
  finish(response({ ...metadata, scenes: [metadata.scenes[0]] }))
  await waitFor(() => expect(screen.getByRole('checkbox', { name: 'First' })).toBeChecked())
})

it('빈 Scene 목록에서 생성을 허용하지 않는다', async () => {
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response({ scenes: [], diagnostics: [] }))
  render(<App />)
  const user = await upload()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), 'a.blend')
  await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  await screen.findByText(/선택한 파일에 Scene이 없습니다/)
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
})

it('프레임이 비었거나 범위를 벗어나면 생성 버튼을 비활성화한다', async () => {
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(metadata))
  render(<App />)
  const user = await analyze()
  await user.clear(screen.getByLabelText(/시작 프레임$/))
  expect(screen.getByText('시작·종료 프레임을 정수로 입력해 주세요.')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
  await user.type(screen.getByLabelText(/시작 프레임$/), '10')
  expect(screen.getByText('시작 프레임은 종료 프레임 이하여야 합니다.')).toBeInTheDocument()
  expect(fetchMock).toHaveBeenCalledTimes(2)
})

it('브라우저 뒤로가기를 처리하고 상세 경로를 새로 열 수 있다', async () => {
  window.history.replaceState(null, '', '/jobs/99')
  render(<App />)
  expect(screen.getByRole('heading', { name: 'Job #99' })).toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: '새 Job 만들기' }))
  expect(screen.getByRole('heading', { name: '새 렌더링 작업' })).toBeInTheDocument()
  window.history.replaceState(null, '', '/jobs/99')
  window.dispatchEvent(new PopStateEvent('popstate'))
  await screen.findByRole('heading', { name: 'Job #99' })
  expect(fetchMock).toHaveBeenCalledWith('/api/v1/jobs/99', expect.objectContaining({ signal: expect.any(AbortSignal) }))
})

it('접수 후 대기·실행·완료 상태를 조회하며 백그라운드 분석 중 다른 파일을 선택할 수 있다', async () => {
  fetchMock.mockResolvedValueOnce(response(project))
    .mockResolvedValueOnce(response({ id: 11, status: 'PENDING', attempts: 0, result: null, recoveryRequired: false }, 202))
    .mockResolvedValueOnce(response({ id: 11, status: 'ANALYZING', attempts: 1, result: null, recoveryRequired: false }))
    .mockResolvedValueOnce(response({ id: 11, status: 'READY', attempts: 1, result: metadata, resultVersion: 'v1', recoveryRequired: false }))
  render(<App />)
  const user = await upload()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), 'a.blend')
  await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  await screen.findByText('분석 대기 중입니다.')
  expect(screen.getByLabelText('Blender 파일')).toBeEnabled()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
  await user.click(screen.getByRole('button', { name: '분석 상태 새로고침' }))
  await screen.findByText('백그라운드에서 분석 중입니다.')
  await user.click(screen.getByRole('button', { name: '분석 상태 새로고침' }))
  await screen.findByRole('checkbox', { name: 'Second' })
  await user.click(screen.getByRole('checkbox', { name: 'Second' }))
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
  expect(fetchMock.mock.calls[1][1]?.method).toBe('POST')
  expect(fetchMock.mock.calls[2][1]?.method).toBeUndefined()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), project.blendFiles[1])
  expect(screen.queryByRole('button', { name: '분석 상태 새로고침' })).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
})

it('재분석 중·실패에도 이전 성공 결과를 사용하고 명시적으로 다시 시도한다', async () => {
  const stored = { id: 12, status: 'READY', attempts: 1, result: metadata, resultVersion: 'v1', recoveryRequired: false }
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(stored))
    .mockResolvedValueOnce(response({ ...stored, status: 'PENDING' }, 202))
    .mockResolvedValueOnce(response({ ...stored, status: 'FAILED', errorCode: 'METADATA_INVALID_BLEND', errorMessage: '분석할 수 없습니다.' }))
    .mockResolvedValueOnce(response({ ...stored, status: 'PENDING' }, 202))
  render(<App />)
  const user = await analyze()
  await user.click(screen.getByRole('button', { name: '다시 분석' }))
  await screen.findByText('이전 성공 결과로 Job을 만들 수 있습니다.')
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
  await user.click(screen.getByRole('button', { name: '분석 상태 새로고침' }))
  await screen.findByText(/분석 실패:.*METADATA_INVALID_BLEND/)
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
  await user.click(screen.getByRole('button', { name: '분석 다시 시도' }))
  expect(fetchMock.mock.calls[4][0]).toContain('refresh=true')
})

it('종료 미확인 분석의 복구 대기를 안내하고 새 Job 생성을 차단한다', async () => {
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response({ id: 13, status: 'ANALYZING', result: null, recoveryRequired: true }, 202))
  render(<App />)
  const user = await upload()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), 'a.blend')
  await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  await screen.findByText(/이전 분석 프로세스의 종료 확인이 필요합니다/)
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
})

it('여러 Scene의 개별 범위와 선택 순서를 보내고 결과 목록을 보존하며 자동 재전송하지 않는다', async () => {
  let finish!: (response: Response) => void
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(metadata))
    .mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  render(<App />)
  const user = await analyze()
  await user.click(screen.getByRole('checkbox', { name: 'First' }))
  await user.clear(screen.getByLabelText('First 시작 프레임'))
  await user.type(screen.getByLabelText('First 시작 프레임'), '5')
  await user.dblClick(screen.getByRole('button', { name: 'Job 생성' }))
  expect(fetchMock).toHaveBeenCalledTimes(3)
  expect(fetchMock.mock.calls[2][0]).toBe('/api/v1/jobs/batch')
  expect(JSON.parse(fetchMock.mock.calls[2][1]?.body as string)).toEqual({ projectId: 7, blendFile: project.blendFiles[1], scenes: [
    { sceneName: 'Second', startFrame: -2, endFrame: 8 }, { sceneName: 'First', startFrame: 5, endFrame: 120 },
  ] })
  finish(response({ jobs: [{ sceneName: 'Second', jobId: 42, status: 'PENDING', totalTasks: 11 }, { sceneName: 'First', jobId: 43, status: 'PENDING', totalTasks: 116 }], totalTasks: 127 }, 201))
  await screen.findByText('Job 2개 생성 완료')
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
  expect(screen.getAllByRole('button', { name: /Job #\d+ 보기/ }).map(button => button.textContent)).toEqual(['Job #42 보기', 'Job #43 보기'])
  expect(screen.getByText(/같은 입력으로 다시 요청하면 새로운 Job 묶음/)).toBeInTheDocument()
  expect(fetchMock).toHaveBeenCalledTimes(3)
  await user.click(screen.getByRole('button', { name: '같은 선택으로 다시 생성 준비' }))
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
  expect(fetchMock).toHaveBeenCalledTimes(3)
})

it('개별 범위가 유효해도 합계 10001 Task는 막고 10000은 허용한다', async () => {
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(metadata))
  render(<App />)
  const user = await analyze()
  await user.click(screen.getByRole('checkbox', { name: 'First' }))
  for (const name of ['First', 'Second']) {
    await user.clear(screen.getByLabelText(`${name} 시작 프레임`)); await user.type(screen.getByLabelText(`${name} 시작 프레임`), '1')
    await user.clear(screen.getByLabelText(`${name} 종료 프레임`)); await user.type(screen.getByLabelText(`${name} 종료 프레임`), name === 'First' ? '5001' : '5000')
  }
  expect(screen.getByText('한 요청의 전체 Task는 최대 10,000개까지 생성할 수 있습니다.')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
  await user.clear(screen.getByLabelText('First 종료 프레임')); await user.type(screen.getByLabelText('First 종료 프레임'), '5000')
  expect(screen.getByText('2개 Scene · 총 10000 Task')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
  expect(fetchMock).toHaveBeenCalledTimes(2)
})

it('Scene은 10개까지만 선택하고 해제하면 다른 Scene을 선택할 수 있다', async () => {
  const scenes = Array.from({ length: 11 }, (_, i) => ({ name: `Scene-${i}`, startFrame: 1, endFrame: 1 }))
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response({ scenes, diagnostics: [] }))
  render(<App />)
  const user = await upload()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), 'a.blend'); await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  for (let i = 0; i < 10; i++) await user.click(await screen.findByRole('checkbox', { name: `Scene-${i}` }))
  expect(screen.getByRole('checkbox', { name: 'Scene-10' })).toBeDisabled()
  await user.click(screen.getByRole('checkbox', { name: 'Scene-0' }))
  expect(screen.getByRole('checkbox', { name: 'Scene-10' })).toBeEnabled()
})

it('단일 Scene을 해제한 뒤 재분석 상태를 조회해도 다시 자동 선택하지 않는다', async () => {
  const stored = { id: 1, status: 'READY', result: { scenes: [metadata.scenes[0]], diagnostics: [] }, resultVersion: 'v1' }
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(stored))
    .mockResolvedValueOnce(response({ ...stored, status: 'PENDING' }, 202)).mockResolvedValueOnce(response({ ...stored, status: 'ANALYZING' }))
  render(<App />)
  const user = await upload()
  await user.selectOptions(screen.getByLabelText('Blender 파일'), 'a.blend'); await user.click(screen.getByRole('button', { name: 'Scene 분석' }))
  await waitFor(() => expect(screen.getByRole('checkbox', { name: 'First' })).toBeChecked())
  await user.click(screen.getByRole('checkbox', { name: 'First' }))
  await user.click(screen.getByRole('button', { name: '다시 분석' }))
  await user.click(screen.getByRole('button', { name: '분석 상태 새로고침' }))
  expect(screen.getByRole('checkbox', { name: 'First' })).not.toBeChecked()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
})

it('재분석 결과에서 사라진 Scene만 해제하고 남은 Scene의 수동 프레임은 보존한다', async () => {
  const stored = { id: 1, status: 'READY', result: metadata, resultVersion: 'same-script-version' }
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(stored))
    .mockResolvedValueOnce(response({ ...stored, status: 'PENDING' }, 202))
    .mockResolvedValueOnce(response({ ...stored, result: { scenes: [metadata.scenes[1]], diagnostics: [] } }))
  render(<App />)
  const user = await analyze()
  await user.click(screen.getByRole('checkbox', { name: 'First' }))
  await user.clear(screen.getByLabelText('Second 시작 프레임')); await user.type(screen.getByLabelText('Second 시작 프레임'), '-9')
  await user.click(screen.getByRole('button', { name: '다시 분석' }))
  await user.click(screen.getByRole('button', { name: '분석 상태 새로고침' }))
  expect(screen.queryByRole('checkbox', { name: 'First' })).not.toBeInTheDocument()
  expect(screen.getByRole('checkbox', { name: 'Second' })).toBeChecked()
  expect(screen.getByLabelText('Second 시작 프레임')).toHaveValue(-9)
})

it('Scene별 선택 접두사를 검증하고 중복은 안내만 하며 재분석에도 보존한다', async () => {
  const stored = { id: 1, status: 'READY', result: metadata, resultVersion: 'v1' }
  fetchMock.mockResolvedValueOnce(response(project)).mockResolvedValueOnce(response(stored))
    .mockResolvedValueOnce(response({ ...stored, status: 'PENDING' }, 202))
    .mockResolvedValueOnce(response({ jobs: [], totalTasks: 0 }, 201))
  render(<App />)
  const user = await analyze()
  await user.click(screen.getByRole('checkbox', { name: 'First' }))
  await user.type(screen.getByLabelText('Second 출력 접두사 (선택)'), 'CON')
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeDisabled()
  await user.clear(screen.getByLabelText('Second 출력 접두사 (선택)'))
  await user.type(screen.getByLabelText('Second 출력 접두사 (선택)'), 'EJD_001')
  await user.type(screen.getByLabelText('First 출력 접두사 (선택)'), 'EJD_001')
  expect(screen.getByText(/같은 출력 접두사가 있습니다/)).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Job 생성' })).toBeEnabled()
  await user.click(screen.getByRole('button', { name: '다시 분석' }))
  expect(screen.getByLabelText('Second 출력 접두사 (선택)')).toHaveValue('EJD_001')
  await user.click(screen.getByRole('button', { name: 'Job 생성' }))
  await screen.findByText('Job 0개 생성 완료')
  expect(JSON.parse(fetchMock.mock.calls[3][1]?.body as string).scenes.map((scene: { outputPrefix: string }) => scene.outputPrefix)).toEqual(['EJD_001', 'EJD_001'])
})

it('빈 접두사는 기존 이름을 허용하고 공백이나 제어 문자는 그대로 거부한다', () => {
  expect(validateOutputPrefix('')).toBeNull()
  for (const value of [' ', ' ABC', 'ABC ', 'ABC\n', 'ABC\r', '한글', 'a/b', 'a'.repeat(65)]) expect(validateOutputPrefix(value)).not.toBeNull()
  for (const value of ['COM0', 'COM10', 'CON_', 'a'.repeat(64)]) expect(validateOutputPrefix(value)).toBeNull()
})
