import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import { Dashboard, JobDetail } from './Dashboard'

const job = {
  id: 1,
  projectId: 2,
  sceneName: 'Scene',
  blendFile: 'a.blend',
  startFrame: -1,
  endFrame: 1,
  status: 'PARTIALLY_COMPLETED',
  totalTasks: 3,
  completedTasks: 2,
  failedTasks: 1,
  runningTasks: 0,
  pendingTasks: 0,
  cancelledTasks: 0,
  progressPercent: 66.67,
  createdAt: '2026-11-03T00:00:00Z',
  startedAt: null,
  finishedAt: null,
}
const page = (items: unknown[]) => ({ items, page: 0, totalPages: 1, totalElements: items.length })
const fetchMock = vi.fn<typeof fetch>()
beforeEach(() => {
  vi.stubGlobal(
    'fetch',
    fetchMock.mockReset().mockImplementation(async (url, init) => {
      const path = String(url)
      let body: unknown = []
      if (init?.method === 'POST') return new Response(null, { status: 202 })
      if (init?.method === 'DELETE') return new Response(null, { status: 204 })
      if (path.endsWith('/log')) body = { text: '<script>실행 오류</script>', truncated: true }
      else if (path.includes('/attempts'))
        body = page([
          {
            id: 5,
            workerId: 4,
            attemptNumber: 4,
            executionRound: 1,
            status: 'FAILED',
            assignedAt: job.createdAt,
            startedAt: null,
            finishedAt: null,
            executionDurationMillis: 120,
            processExitCode: 1,
            failureReason: 'RENDER_FAILED',
            errorMessage: '렌더링 실패',
          },
        ])
      else if (path.includes('/tasks'))
        body = page([{ id: 3, frameNumber: 1, status: 'FAILED', executionRound: 1, retryCount: 3 }])
      else if (path.includes('/outputs')) body = [{ id: 7, frameNumber: -1, fileFormat: 'EXR', fileSize: 100 }]
      else if (path === '/api/v1/jobs/1') body = job
      else if (path.includes('/jobs?')) body = page([job])
      return new Response(JSON.stringify(body))
    }),
  )
})

it('목록과 Worker 빈 상태를 보여 주고 상세로 이동한다', async () => {
  const navigate = vi.fn()
  render(<Dashboard navigate={navigate} />)
  await screen.findByText('등록된 Worker가 없습니다.')
  expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '2')
  await userEvent.click(screen.getByRole('button', { name: 'Job #1 · Scene' }))
  expect(navigate).toHaveBeenCalledWith('/jobs/1')
})

it('최초 로딩·빈 Job 목록·페이지 이동을 표시한다', async () => {
  let finish!: (response: Response) => void
  const original = fetchMock.getMockImplementation()!
  fetchMock.mockImplementation((url, init) => String(url).includes('/jobs?') ? new Promise(resolve => { finish = resolve }) : original(url, init))
  render(<Dashboard navigate={vi.fn()} />)
  expect(screen.getAllByText('조회 중…').length).toBeGreaterThan(0)
  finish(new Response(JSON.stringify({ ...page([]), totalPages: 2 })))
  await screen.findByText('등록된 Job이 없습니다.')
  const navigation = screen.getByRole('navigation', { name: 'Job 페이지' })
  await userEvent.click(navigation.querySelectorAll('button')[1])
  expect(fetchMock).toHaveBeenCalledWith('/api/v1/jobs?page=1', expect.anything())
})

it('실패 이력·텍스트 로그와 성공 결과 링크를 표시한다', async () => {
  const { container } = render(<JobDetail jobId={1} navigate={vi.fn()} />)
  await userEvent.click(await screen.findByRole('button', { name: /프레임 1.*실패/ }))
  expect(await screen.findByText('RENDER_FAILED: 렌더링 실패')).toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: 'Attempt #5 로그 보기' }))
  expect(await screen.findByText('<script>실행 오류</script>')).toBeInTheDocument()
  expect(container.querySelector('script')).toBeNull()
  expect(screen.getByText(/로그가 잘렸습니다/)).toBeInTheDocument()
  expect(screen.getByRole('link', { name: '원본 다운로드' })).toHaveAttribute(
    'href',
    '/api/v1/jobs/1/outputs/-1/download',
  )
  expect(screen.getByRole('link', { name: '성공 프레임 ZIP 다운로드' })).toHaveAttribute(
    'href',
    '/api/v1/jobs/1/outputs/download',
  )
  expect(screen.getByRole('button', { name: 'Job 취소' })).toBeDisabled()
})

it('재실행 중복 제출을 막고 서버 충돌을 표시한다', async () => {
  let finish!: (response: Response) => void
  const original = fetchMock.getMockImplementation()!
  fetchMock.mockImplementation((url, init) =>
    init?.method === 'POST'
      ? new Promise((resolve) => {
          finish = resolve
        })
      : original(url, init),
  )
  render(<JobDetail jobId={1} navigate={vi.fn()} />)
  await userEvent.click(await screen.findByRole('button', { name: '실패 프레임 재실행' }))
  await userEvent.dblClick(screen.getByRole('button', { name: '확인' }))
  expect(fetchMock.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1)
  finish(
    new Response(JSON.stringify({ code: 'JOB_RETRY_NOT_ALLOWED', message: '재실행할 수 없습니다.' }), { status: 409 }),
  )
  expect(await screen.findByText(/재실행할 수 없습니다/)).toBeInTheDocument()
})

it('취소 완료 Job의 삭제를 확인한 뒤 목록으로 이동한다', async () => {
  const original = fetchMock.getMockImplementation()!
  fetchMock.mockImplementation((url, init) =>
    String(url) === '/api/v1/jobs/1' && !init?.method
      ? Promise.resolve(new Response(JSON.stringify({ ...job, status: 'CANCELLED' })))
      : original(url, init),
  )
  const navigate = vi.fn()
  render(<JobDetail jobId={1} navigate={navigate} />)
  await userEvent.click(await screen.findByRole('button', { name: 'Job 삭제' }))
  expect(screen.getByText(/마지막으로 참조한 프로젝트/)).toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: '확인' }))
  await waitFor(() => expect(navigate).toHaveBeenCalledWith('/jobs'))
})

it('OFFLINE Worker의 마지막 Heartbeat와 활성 실행을 함께 표시한다', async () => {
  const original = fetchMock.getMockImplementation()!
  fetchMock.mockImplementation((url, init) => String(url) === '/api/v1/workers'
    ? Promise.resolve(new Response(JSON.stringify([{
        id: 4, name: 'worker', status: 'OFFLINE', availableSlots: 0,
        lastHeartbeatAt: job.createdAt,
        activeTasks: [{ jobId: 1, taskId: 3, attemptId: 5, frameNumber: 1 }],
      }]))) : original(url, init))
  render(<Dashboard navigate={vi.fn()} />)
  expect(await screen.findByText('오프라인')).toBeInTheDocument()
  expect(screen.getByText('가용 슬롯: 0')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Job #1 · 프레임 1 · Attempt #5' })).toBeInTheDocument()
})

it('EXPIRED 이력을 실제 중단 확인과 구분해서 표시한다', async () => {
  const original = fetchMock.getMockImplementation()!
  fetchMock.mockImplementation(async (url, init) => {
    const response = await original(url, init)
    if (!String(url).includes('/attempts') || String(url).endsWith('/log')) return response
    const body = await response.json()
    body.items[0].status = 'EXPIRED'
    return new Response(JSON.stringify(body))
  })
  render(<JobDetail jobId={1} navigate={vi.fn()} />)
  await userEvent.click(await screen.findByRole('button', { name: /프레임 1.*실패/ }))
  expect(await screen.findByText('실행 권한 만료')).toBeInTheDocument()
})
