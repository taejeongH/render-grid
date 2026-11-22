import { useEffect, useRef, useState } from 'react'
import { request } from './api'
import { usePolling } from './usePolling'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/badge'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Alert, AlertDescription } from '@/components/ui/alert'
import { Spinner } from '@/components/ui/spinner'

interface Page<T> {
  items: T[]
  page: number
  totalPages: number
  totalElements: number
}
interface Job {
  id: number
  projectId: number
  blendFile: string
  sceneName: string
  startFrame: number
  endFrame: number
  status: string
  totalTasks: number
  completedTasks: number
  failedTasks: number
  runningTasks: number
  pendingTasks: number
  cancelledTasks: number
  progressPercent: number
  createdAt: string
  startedAt: string | null
  finishedAt: string | null
}
interface Task {
  id: number
  frameNumber: number
  status: string
  executionRound: number
  retryCount: number
}
interface Attempt {
  id: number
  workerId: number
  attemptNumber: number
  executionRound: number
  status: string
  assignedAt: string
  startedAt: string | null
  finishedAt: string | null
  executionDurationMillis: number | null
  processExitCode: number | null
  failureReason: string | null
  errorMessage: string | null
}
interface Output {
  id: number
  frameNumber: number
  fileFormat: string
  fileSize: number
}
interface Worker {
  id: number
  name: string
  status: string
  availableSlots: number | null
  lastHeartbeatAt: string | null
  activeTasks: { jobId: number; taskId: number; frameNumber: number; attemptId: number }[]
}
const labels: Record<string, string> = {
  PENDING: '대기',
  RUNNING: '실행 중',
  COMPLETED: '완료',
  PARTIALLY_COMPLETED: '부분 완료',
  FAILED: '실패',
  CANCELLING: '취소 중',
  CANCELLED: '취소됨',
  ASSIGNED: '할당됨',
  EXPIRED: '실행 권한 만료',
  IDLE: '대기',
  BUSY: '작업 중',
  OFFLINE: '오프라인',
}
const time = (value: string | null) => (value ? new Date(value).toLocaleString('ko-KR') : '—')
const status = (value: string) => (
  <Badge variant={value === 'FAILED' ? 'destructive' : 'secondary'}>{labels[value] ?? value}</Badge>
)

function QueryState({ query }: { query: { error: string; loading: boolean; refresh: () => void } }) {
  return (
    <div className="my-3 space-y-2" aria-live="polite">
      {query.loading && (
        <p className="flex items-center gap-2 text-sm text-muted-foreground">
          <Spinner />
          조회 중…
        </p>
      )}
      {query.error && (
        <Alert variant="destructive">
          <AlertDescription>
            {query.error} 마지막 성공 데이터가 있으면 유지합니다.
            <Button variant="outline" onClick={query.refresh}>
              다시 시도
            </Button>
          </AlertDescription>
        </Alert>
      )}
    </div>
  )
}
function Pagination({
  page,
  total,
  change,
  label,
}: {
  page: number
  total: number
  change: (page: number) => void
  label: string
}) {
  return (
    <nav aria-label={label} className="mt-4 flex items-center gap-3 text-sm">
      <Button variant="outline" disabled={page === 0} onClick={() => change(page - 1)}>
        이전
      </Button>
      <span>
        {page + 1} / {Math.max(1, total)}
      </span>
      <Button variant="outline" disabled={page + 1 >= total} onClick={() => change(page + 1)}>
        다음
      </Button>
    </nav>
  )
}
function Progress({ job }: { job: Job }) {
  return (
    <div className="space-y-2">
      <div className="flex items-center justify-between gap-3">
        {status(job.status)}
        <span>{job.progressPercent}%</span>
      </div>
      <div
        role="progressbar"
        aria-label={`Job #${job.id} 진행률`}
        aria-valuenow={job.completedTasks}
        aria-valuemin={0}
        aria-valuemax={job.totalTasks || 1}
        className="h-2 w-full overflow-hidden rounded-full bg-muted"
      >
        <div className="h-full bg-primary" style={{ width: `${job.progressPercent}%` }} />
      </div>
      <p className="text-sm text-muted-foreground">
        전체 {job.totalTasks} · 완료 {job.completedTasks} · 실패 {job.failedTasks} · 실행 {job.runningTasks} · 대기{' '}
        {job.pendingTasks} · 취소 {job.cancelledTasks}
      </p>
    </div>
  )
}
export function Dashboard({ navigate }: { navigate: (path: string) => void }) {
  const [page, setPage] = useState(0)
  const jobs = usePolling<Page<Job>>(`/jobs?page=${page}`)
  return (
    <div className="space-y-8">
      <h1 className="text-2xl font-semibold">렌더링 작업</h1>
      <p className="text-sm text-muted-foreground">작업과 Worker 상태를 5초마다 자동으로 갱신합니다.</p>
      <section aria-label="Job 목록">
        <QueryState query={jobs} />
        {jobs.data?.items.length === 0 && <p>등록된 Job이 없습니다.</p>}
        <div className="grid gap-4 sm:grid-cols-2">
          {jobs.data?.items.map((job) => (
            <Card key={job.id}>
              <CardHeader>
                <CardTitle>
                  <Button
                    variant="link"
                    className="h-auto max-w-full whitespace-normal text-left wrap-anywhere"
                    onClick={() => navigate(`/jobs/${job.id}`)}
                  >
                    Job #{job.id} · {job.sceneName}
                  </Button>
                </CardTitle>
              </CardHeader>
              <CardContent className="space-y-3">
                <p className="wrap-anywhere text-sm">
                  {job.blendFile} · {job.startFrame} ~ {job.endFrame}
                </p>
                <Progress job={job} />
                <p className="text-xs text-muted-foreground">생성 {time(job.createdAt)}</p>
              </CardContent>
            </Card>
          ))}
        </div>
        <Pagination label="Job 페이지" page={page} total={jobs.data?.totalPages ?? 0} change={setPage} />
      </section>
      <Workers navigate={navigate} />
    </div>
  )
}
function Workers({ navigate }: { navigate: (path: string) => void }) {
  const workers = usePolling<Worker[]>('/workers')
  return (
    <section aria-label="Worker 현황">
      <h2 className="text-xl font-semibold">Worker 현황</h2>
      <QueryState query={workers} />
      {workers.data?.length === 0 && <p>등록된 Worker가 없습니다.</p>}
      <div className="grid gap-4 sm:grid-cols-2">
        {workers.data?.map((worker) => (
          <Card key={worker.id}>
            <CardHeader>
              <CardTitle className="flex flex-wrap gap-3">
                {worker.name} #{worker.id} {status(worker.status)}
              </CardTitle>
            </CardHeader>
            <CardContent className="space-y-2 text-sm">
              <p>가용 슬롯: {worker.availableSlots ?? '미보고'}</p>
              <p>마지막 Heartbeat: {time(worker.lastHeartbeatAt)}</p>
              {worker.activeTasks.map((task) => (
                <Button key={task.attemptId} variant="link" onClick={() => navigate(`/jobs/${task.jobId}`)}>
                  Job #{task.jobId} · 프레임 {task.frameNumber} · Attempt #{task.attemptId}
                </Button>
              ))}
            </CardContent>
          </Card>
        ))}
      </div>
    </section>
  )
}
export function JobDetail({ jobId, navigate }: { jobId: number; navigate: (path: string) => void }) {
  const job = usePolling<Job>(`/jobs/${jobId}`)
  const [taskPage, setTaskPage] = useState(0)
  const tasks = usePolling<Page<Task>>(`/jobs/${jobId}/tasks?page=${taskPage}`)
  const [selectedTask, setSelectedTask] = useState<Task | null>(null)
  const [action, setAction] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const busyRef = useRef(false)
  const mountedRef = useRef(true)
  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
    }
  }, [])
  const terminal = ['COMPLETED', 'PARTIALLY_COMPLETED', 'FAILED', 'CANCELLED'].includes(job.data?.status ?? '')
  // 확인한 사용자 작업을 한 번만 보내고 성공 후 Job·Task 조회를 각각 갱신한다.
  // 화면의 허용 버튼은 안내이며 상태 경합의 최종 허용 여부는 서버가 판단한다.
  async function execute() {
    if (busyRef.current) return
    busyRef.current = true
    setBusy(true)
    setError('')
    try {
      await request(`/jobs/${jobId}${action === 'delete' ? '' : `/${action}`}`, {
        method: action === 'delete' ? 'DELETE' : 'POST',
      })
      if (!mountedRef.current) return
      if (action === 'delete') navigate('/jobs')
      else {
        job.refresh()
        tasks.refresh()
      }
      setAction('')
    } catch (cause) {
      if (mountedRef.current) setError(cause instanceof Error ? cause.message : '요청에 실패했습니다.')
    } finally {
      busyRef.current = false
      if (mountedRef.current) setBusy(false)
    }
  }
  return (
    <div className="space-y-7">
      <h1 className="text-2xl font-semibold">Job #{jobId}</h1>
      <QueryState query={job} />
      {job.data && (
        <Card>
          <CardHeader>
            <CardTitle className="wrap-anywhere">
              {job.data.sceneName} · {job.data.blendFile}
            </CardTitle>
          </CardHeader>
          <CardContent className="space-y-4">
            <Progress job={job.data} />
            <p className="text-sm">
              프로젝트 #{job.data.projectId} · 프레임 {job.data.startFrame} ~ {job.data.endFrame}
            </p>
            <p className="text-sm">
              생성 {time(job.data.createdAt)}
              <br />
              시작 {time(job.data.startedAt)}
              <br />
              종료 {time(job.data.finishedAt)}
            </p>
            <div className="flex flex-wrap gap-3">
              <Button
                disabled={busy || !['FAILED', 'PARTIALLY_COMPLETED'].includes(job.data.status)}
                onClick={() => setAction('retry')}
              >
                실패 프레임 재실행
              </Button>
              <Button
                variant="outline"
                disabled={busy || !['PENDING', 'RUNNING'].includes(job.data.status)}
                onClick={() => setAction('cancel')}
              >
                Job 취소
              </Button>
              <Button variant="destructive" disabled={busy || !terminal} onClick={() => setAction('delete')}>
                Job 삭제
              </Button>
            </div>
            <p className="text-xs text-muted-foreground">
              재실행은 실패·부분 완료 Job의 최종 실패 프레임만 가능합니다. 대기·실행 중에 취소할 수 있으며, 삭제는 종료
              후 가능합니다.
            </p>
          </CardContent>
        </Card>
      )}
      {action && (
        <Alert>
          <AlertDescription>
            <p>
              {action === 'delete'
                ? '이 Job과 결과물을 삭제하시겠습니까? 원본 프로젝트는 보관되며 다시 사용할 수 있습니다.'
                : action === 'retry'
                  ? '최종 실패 프레임을 재실행하시겠습니까? 성공 결과와 기존 이력은 유지됩니다.'
                  : 'Job을 취소하시겠습니까? 성공 결과는 유지됩니다.'}
            </p>
            <div className="flex gap-3">
              <Button disabled={busy} onClick={() => void execute()}>
                {busy ? '처리 중…' : '확인'}
              </Button>
              <Button
                variant="outline"
                disabled={busy}
                onClick={() => {
                  setAction('')
                  setError('')
                }}
              >
                돌아가기
              </Button>
            </div>
          </AlertDescription>
        </Alert>
      )}
      {error && (
        <Alert variant="destructive">
          <AlertDescription>{error}</AlertDescription>
        </Alert>
      )}
      <section aria-label="프레임 상태">
        <h2 className="text-xl font-semibold">프레임 상태</h2>
        <QueryState query={tasks} />
        {tasks.data?.items.length === 0 && <p>프레임이 없습니다.</p>}
        <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
          {tasks.data?.items.map((task) => (
            <Button
              variant="outline"
              className="h-auto flex-wrap justify-between py-3"
              key={task.id}
              onClick={() => setSelectedTask(task)}
            >
              <span>프레임 {task.frameNumber}</span>
              {status(task.status)}
              <span className="w-full text-xs text-muted-foreground">
                실행 주기 {task.executionRound} · 자동 재시도 {task.retryCount}/3 · 이력 보기
              </span>
            </Button>
          ))}
        </div>
        <Pagination
          label="프레임 페이지"
          page={taskPage}
          total={tasks.data?.totalPages ?? 0}
          change={(page) => {
            setTaskPage(page)
            setSelectedTask(null)
          }}
        />
      </section>
      {selectedTask && (
        <Attempts key={selectedTask.id} jobId={jobId} task={selectedTask} close={() => setSelectedTask(null)} />
      )}
      <Outputs jobId={jobId} />
    </div>
  )
}
function Attempts({ jobId, task, close }: { jobId: number; task: Task; close: () => void }) {
  const [page, setPage] = useState(0)
  const base = `/jobs/${jobId}/tasks/${task.id}/attempts`
  const attempts = usePolling<Page<Attempt>>(`${base}?page=${page}`)
  const [logId, setLogId] = useState<number | null>(null)
  return (
    <section aria-label="실행 이력" className="space-y-4 rounded-xl border p-5">
      <div className="flex items-center justify-between">
        <h2 className="text-xl font-semibold">프레임 {task.frameNumber} 실행 이력</h2>
        <Button variant="ghost" onClick={close}>
          닫기
        </Button>
      </div>
      <QueryState query={attempts} />
      {attempts.data?.items.length === 0 && <p>아직 실행 이력이 없습니다.</p>}
      {attempts.data?.items.map((attempt) => (
        <Card key={attempt.id}>
          <CardContent className="space-y-3 pt-5 text-sm">
            <p>
              누적 시도 {attempt.attemptNumber} · 실행 주기 {attempt.executionRound} · Worker #{attempt.workerId}{' '}
              {status(attempt.status)}
            </p>
            <p>
              할당 {time(attempt.assignedAt)}
              <br />
              시작 {time(attempt.startedAt)}
              <br />
              종료 {time(attempt.finishedAt)}
            </p>
            <p>
              실행시간 {attempt.executionDurationMillis === null ? '미보고' : `${attempt.executionDurationMillis} ms`} ·
              종료 코드 {attempt.processExitCode ?? '미보고'}
            </p>
            {attempt.failureReason && (
              <p className="wrap-anywhere text-destructive">
                {attempt.failureReason}: {attempt.errorMessage}
              </p>
            )}
            <Button variant="outline" onClick={() => setLogId(attempt.id)}>
              Attempt #{attempt.id} 로그 보기
            </Button>
          </CardContent>
        </Card>
      ))}
      <Pagination label="Attempt 페이지" page={page} total={attempts.data?.totalPages ?? 0} change={setPage} />
      {logId !== null && <Log key={logId} path={`${base}/${logId}/log`} />}
    </section>
  )
}
function Log({ path }: { path: string }) {
  const log = usePolling<{ text: string; truncated: boolean }>(path)
  return (
    <div>
      <h3 className="font-medium">실행 로그</h3>
      <QueryState query={log} />
      {log.data && (
        <>
          {log.data.truncated && (
            <p className="text-sm text-muted-foreground">로그가 잘렸습니다. 최근 최대 64 KiB만 표시합니다.</p>
          )}
          <pre className="max-h-96 overflow-auto whitespace-pre-wrap rounded-lg bg-muted p-4 text-xs wrap-anywhere">
            {log.data.text || '로그가 비어 있습니다.'}
          </pre>
        </>
      )}
    </div>
  )
}
// Job 전체 상태와 별개로 확정된 성공 프레임만 표시해 부분 완료·취소 뒤에도 다운로드를 제공한다.
function Outputs({ jobId }: { jobId: number }) {
  const outputs = usePolling<Output[]>(`/jobs/${jobId}/outputs`)
  const [frame, setFrame] = useState<number | null>(null)
  const [previewError, setPreviewError] = useState(false)
  const [previewVersion, setPreviewVersion] = useState(0)
  const base = `/api/v1/jobs/${jobId}/outputs`
  return (
    <section aria-label="성공 결과물" className="space-y-4">
      <h2 className="text-xl font-semibold">성공 결과물</h2>
      <p className="text-sm text-muted-foreground">
        부분 완료·취소 후에도 성공 결과를 사용할 수 있습니다. EXR 미리보기는 RGB 표시용이며 원본 AOV는 다운로드에서
        보존합니다.
      </p>
      <QueryState query={outputs} />
      {outputs.data?.length === 0 && <p>확정된 결과물이 없습니다.</p>}
      {!!outputs.data?.length && (
        <a className="text-sm underline" href={`${base}/download`}>
          성공 프레임 ZIP 다운로드
        </a>
      )}
      <div className="grid gap-3 sm:grid-cols-2">
        {outputs.data?.map((output) => (
          <div key={output.id} className="flex flex-wrap items-center gap-3 rounded-lg border p-3 text-sm">
            <span>
              프레임 {output.frameNumber} · {output.fileFormat} · {output.fileSize.toLocaleString()} B
            </span>
            <Button
              variant="outline"
              onClick={() => {
                setFrame(output.frameNumber)
                setPreviewError(false)
                setPreviewVersion((value) => value + 1)
              }}
            >
              미리보기
            </Button>
            <a className="underline" href={`${base}/${output.frameNumber}/download`}>
              원본 다운로드
            </a>
          </div>
        ))}
      </div>
      {frame !== null && (
        <figure className="space-y-3">
          <figcaption>프레임 {frame} 미리보기</figcaption>
          <Button variant="outline" onClick={() => setFrame(null)}>
            미리보기 닫기
          </Button>
          {previewError ? (
            <Alert variant="destructive">
              <AlertDescription>
                미리보기를 불러오지 못했습니다. 원본을 다운로드하거나 다시 시도해 주세요.
                <Button
                  onClick={() => {
                    setPreviewError(false)
                    setPreviewVersion((value) => value + 1)
                  }}
                >
                  미리보기 다시 시도
                </Button>
              </AlertDescription>
            </Alert>
          ) : (
            <img
              key={`${frame}-${previewVersion}`}
              className="max-h-[600px] max-w-full rounded-lg object-contain"
              src={`${base}/${frame}/preview`}
              alt={`프레임 ${frame} 렌더링 결과`}
              onError={() => setPreviewError(true)}
            />
          )}
        </figure>
      )}
    </section>
  )
}
