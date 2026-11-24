import { useEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { request, validateFrames, validateOutputPrefix } from './api'
import type { Metadata, MetadataAnalysis, Project, BatchCreatedJobs } from './api'
import { ArrowRightIcon, BoxIcon, CheckIcon, CircleAlertIcon, FileArchiveIcon, UploadIcon } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { NativeSelect, NativeSelectOption } from '@/components/ui/native-select'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert'
import { Badge } from '@/components/ui/badge'
import { Spinner } from '@/components/ui/spinner'
import { Dashboard, JobDetail } from './Dashboard'
import { Projects } from './Projects'

export default function App() {
  const [path, setPath] = useState(window.location.pathname + window.location.search)
  useEffect(() => {
    const updatePath = () => setPath(window.location.pathname + window.location.search)
    window.addEventListener('popstate', updatePath)
    return () => window.removeEventListener('popstate', updatePath)
  }, [])

  function navigate(nextPath: string) {
    window.history.pushState(null, '', nextPath)
    setPath(nextPath)
    window.scrollTo(0, 0)
  }

  const jobMatch = /^\/jobs\/([1-9]\d*)\/?$/.exec(path)
  return <>
    <header className="border-b bg-card">
      <div className="mx-auto flex min-h-16 max-w-5xl flex-wrap items-center justify-between gap-3 py-3 px-5 sm:px-8">
        <div className="flex items-center gap-2.5"><BoxIcon className="size-5" aria-hidden="true" /><span className="text-sm font-semibold tracking-tight">RenderGrid</span></div>
        <nav className="flex flex-wrap gap-2"><Button variant="ghost" onClick={() => navigate('/projects')}>프로젝트</Button><Button variant="ghost" onClick={() => navigate('/jobs')}>작업 목록</Button><Button variant="outline" onClick={() => navigate('/')}>새 Job 만들기</Button></nav>
      </div>
    </header>
    <main className="mx-auto max-w-5xl px-5 py-8 sm:px-8 sm:py-12">
      {path === '/projects' ? <Projects navigate={navigate} /> : jobMatch ? <JobDetail key={path} jobId={Number(jobMatch[1])} navigate={navigate} /> : path === '/jobs' ? <Dashboard navigate={navigate} /> : <CreateJob key={path} onChooseProject={() => navigate('/projects')} onCreated={jobId => navigate(`/jobs/${jobId}`)} />}
    </main>
  </>
}

function CreateJob({ onCreated, onChooseProject }: { onCreated: (jobId: number) => void; onChooseProject: () => void }) {
  const existingId = new URLSearchParams(window.location.search).get('projectId')
  const [file, setFile] = useState<File | null>(null)
  const [project, setProject] = useState<Project | null>(null)
  const [blendFile, setBlendFile] = useState('')
  const [analysis, setAnalysis] = useState<MetadataAnalysis | null>(null)
  const [metadata, setMetadata] = useState<Metadata | null>(null)
  const [selectedScenes, setSelectedScenes] = useState<{ sceneName: string; startFrame: string; endFrame: string; outputPrefix?: string }[]>([])
  const [createdJobs, setCreatedJobs] = useState<BatchCreatedJobs | null>(null)
  const [phase, setPhase] = useState<'upload' | 'analysis' | 'create' | null>(null)
  const [error, setError] = useState('')
  const errorRef = useRef<HTMLDivElement>(null)
  useEffect(() => { if (error) errorRef.current?.focus() }, [error])
  const busyRef = useRef(false)
  const mountedRef = useRef(true)
  useEffect(() => {
    mountedRef.current = true
    return () => { mountedRef.current = false }
  }, [])
  useEffect(() => {
    if (!existingId || !/^[1-9]\d*$/.test(existingId)) return
    const controller = new AbortController()
    let disposed = false
    setPhase('upload')
    void request<Project>(`/projects/${existingId}`, { signal: controller.signal }).then(existing => {
      if (disposed) return
      if (existing.status === 'DELETING') throw new Error('삭제 중인 프로젝트는 사용할 수 없습니다.')
      setProject(existing)
      setBlendFile(existing.blendFiles.length === 1 ? existing.blendFiles[0] : '')
      resetSelection()
    }).catch(cause => {
      if (!disposed) setError(cause instanceof Error ? cause.message : '프로젝트 조회에 실패했습니다.')
    }).finally(() => { if (!disposed) setPhase(null) })
    return () => { disposed = true; controller.abort() }
  }, [existingId])
  const busy = phase !== null
  const rangeErrors = selectedScenes.map(item => validateFrames(item.startFrame, item.endFrame))
  const totalTasks = rangeErrors.some(Boolean) ? null : selectedScenes.reduce((sum, item) => sum + Number(item.endFrame) - Number(item.startFrame) + 1, 0)
  const batchError = selectedScenes.length > 10 ? '한 요청에서 Scene은 최대 10개까지 선택할 수 있습니다.'
    : totalTasks !== null && totalTasks > 10000 ? '한 요청의 전체 Task는 최대 10,000개까지 생성할 수 있습니다.' : null
  const prefixErrors = selectedScenes.map(item => validateOutputPrefix(item.outputPrefix ?? ''))
  const prefixes = selectedScenes.map(item => item.outputPrefix?.toLowerCase()).filter(Boolean)
  const duplicatePrefixes = new Set(prefixes).size < prefixes.length
  const invalid = selectedScenes.length === 0 || rangeErrors.some(Boolean) || prefixErrors.some(Boolean) || !!batchError

  // 파일 선택이 바뀌면 이전 분석의 Scene과 프레임을 새 Job 입력으로 재사용하지 않는다.
  function resetSelection() {
    setAnalysis(null)
    setMetadata(null)
    setSelectedScenes([])
    setCreatedJobs(null)
  }

  // React 상태 반영 전의 연속 클릭도 ref로 차단한다. 화면 종료 후에는 상태를 갱신하지 않는다.
  // 등록 요청은 서버에서 끝났을 수 있으므로 통신 실패를 이유로 자동 재전송하지 않는다.
  async function run(nextPhase: NonNullable<typeof phase>, action: () => Promise<void>) {
    if (busyRef.current) return
    busyRef.current = true
    setPhase(nextPhase)
    setError('')
    try {
      await action()
    } catch (cause) {
      if (mountedRef.current) setError(cause instanceof Error ? cause.message : '요청 처리 중 오류가 발생했습니다.')
    } finally {
      busyRef.current = false
      if (mountedRef.current) setPhase(null)
    }
  }

  async function upload(event: FormEvent) {
    event.preventDefault()
    if (!file) { setError('프로젝트 ZIP 파일을 선택해 주세요.'); return }
    if (!/\.zip$/i.test(file.name) || file.size === 0) {
      setError('내용이 있는 .zip 파일을 선택해 주세요.'); return
    }
    await run('upload', async () => {
      const formData = new FormData()
      formData.append('file', file)
      const uploadedProject = await request<Project>('/projects', { method: 'POST', body: formData })
      if (!mountedRef.current) return
      setProject(uploadedProject)
      setBlendFile(uploadedProject.blendFiles.length === 1 ? uploadedProject.blendFiles[0] : '')
      resetSelection()
    })
  }

  // 접수 응답과 완료를 분리한다. 실패한 재분석도 이전 성공 결과를 지우지 않는다.
  function applyAnalysis(next: MetadataAnalysis) {
    setAnalysis(next)
    if (next.result) {
      const result = next.result
      setMetadata(result)
      setSelectedScenes(current => {
        const retained = current.filter(item => result.scenes.some(scene => scene.name === item.sceneName))
        if (metadata || retained.length > 0 || result.scenes.length !== 1) return retained
        const scene = result.scenes[0]
        return [{ sceneName: scene.name, startFrame: String(scene.startFrame), endFrame: String(scene.endFrame) }]
      })
    }
  }

  const analysisPath = project && blendFile ? `/projects/${project.id}/analyses?${new URLSearchParams({ blendFile })}` : null
  useEffect(() => {
    if (!analysisPath || !analysis || !['PENDING', 'ANALYZING'].includes(analysis.status)) return
    let disposed = false
    let controller: AbortController | undefined
    async function load() {
      if (disposed || document.hidden || controller) return
      controller = new AbortController()
      try {
        const next = await request<MetadataAnalysis>(analysisPath!, { signal: controller.signal })
        if (!disposed && !controller.signal.aborted) { applyAnalysis(next); setError('') }
      } catch (cause) {
        if (!disposed && !controller.signal.aborted) setError(cause instanceof Error ? cause.message : '분석 상태 조회에 실패했습니다.')
      } finally { controller = undefined }
    }
    function visibility() { if (document.hidden) controller?.abort(); else void load() }
    const timer = window.setInterval(() => void load(), 5000)
    document.addEventListener('visibilitychange', visibility)
    return () => { disposed = true; controller?.abort(); window.clearInterval(timer); document.removeEventListener('visibilitychange', visibility) }
  }, [analysisPath, analysis?.id, analysis?.status, analysis?.resultVersion])

  async function analyze(refresh = false) {
    if (!analysisPath) return
    await run('analysis', async () => {
      const next = await request<MetadataAnalysis>(analysisPath + `&refresh=${refresh}`, { method: 'POST' })
      if (mountedRef.current) applyAnalysis(next)
    })
  }

  async function refreshAnalysis() {
    if (!analysisPath) return
    await run('analysis', async () => {
      const next = await request<MetadataAnalysis>(analysisPath)
      if (mountedRef.current) applyAnalysis(next)
    })
  }

  function toggleScene(name: string) {
    const scene = metadata?.scenes.find(item => item.name === name)
    if (!scene) return
    setSelectedScenes(current => current.some(item => item.sceneName === name)
      ? current.filter(item => item.sceneName !== name)
      : [...current, { sceneName: name, startFrame: String(scene.startFrame), endFrame: String(scene.endFrame) }])
    setCreatedJobs(null)
    setError('')
  }

  function updateRange(name: string, field: 'startFrame' | 'endFrame' | 'outputPrefix', value: string) {
    setSelectedScenes(current => current.map(item => item.sceneName === name ? { ...item, [field]: value } : item))
    setCreatedJobs(null)
  }

  // 서버는 같은 입력의 재전송도 새 Job으로 만든다. 응답 유실 시 자동 재전송하지 않는다.
  async function create(event: FormEvent) {
    event.preventDefault()
    if (!project || !blendFile || invalid || createdJobs) return
    await run('create', async () => {
      const created = await request<BatchCreatedJobs>('/jobs/batch', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ projectId: project.id, blendFile, scenes: selectedScenes.map(item => ({
          sceneName: item.sceneName, startFrame: Number(item.startFrame), endFrame: Number(item.endFrame),
          ...(item.outputPrefix ? { outputPrefix: item.outputPrefix } : {}),
        })) }),
      })
      if (mountedRef.current) setCreatedJobs(created)
    })
  }

  return <div className="space-y-5">
    <div className="mb-8 space-y-3">
      <p className="text-xs font-medium text-muted-foreground">작업 / 새 작업</p>
      <h1 className="text-2xl font-semibold tracking-tight sm:text-3xl">새 렌더링 작업</h1>
      <p className="text-sm leading-6 text-muted-foreground">프로젝트를 업로드하고 렌더링할 Scene과 프레임 범위를 선택하세요.</p>
    </div>
    {error && <Alert ref={errorRef} tabIndex={-1} variant="destructive" className="border-destructive/25 bg-destructive/5 p-4 outline-none focus-visible:ring-2 focus-visible:ring-destructive/40">
      <CircleAlertIcon aria-hidden="true" /><AlertTitle>요청을 완료하지 못했습니다</AlertTitle>
      <AlertDescription className="min-w-0 space-y-2 wrap-anywhere">
        <p>{error}</p><p>입력과 연결 상태를 확인한 뒤 해당 단계를 다시 시도해 주세요. 업로드·Job 생성 응답을 받지 못한 경우 이미 등록되었을 수 있으며, 다시 요청하면 별도로 생성됩니다.</p>
      </AlertDescription>
    </Alert>}
    <Card role="region" aria-labelledby="upload-title" className="[--card-spacing:--spacing(5)] sm:[--card-spacing:--spacing(6)]">
      <CardHeader className="gap-3">
        <CardTitle><h2 id="upload-title" className="flex items-center gap-3"><span className="step-number">1</span>프로젝트 업로드{project && <Badge variant="secondary" className="ml-auto"><CheckIcon aria-hidden="true" />완료</Badge>}</h2></CardTitle>
        <CardDescription className="leading-6">외부 에셋을 포함한 ZIP 파일을 선택하세요. 에셋은 ZIP 내부의 상대 경로로 참조해야 합니다.</CardDescription>
      </CardHeader>
      <CardContent className="space-y-4">
        <form onSubmit={upload} className="space-y-4">
          <div className="space-y-2"><Label htmlFor="archive">프로젝트 ZIP</Label>
            <Input id="archive" type="file" accept=".zip" className="h-auto min-h-10 py-2 file:mr-3" disabled={busy} onChange={event => {
              setFile(event.target.files?.[0] ?? null)
              setProject(null); setBlendFile(''); resetSelection(); setError('')
            }} />
          </div>
          <Button variant="outline" size="lg" disabled={busy || !file || project !== null}>
            {phase === 'upload' ? <Spinner aria-hidden="true" /> : <UploadIcon aria-hidden="true" />}{phase === 'upload' ? '업로드 중…' : '프로젝트 업로드'}
          </Button>
        </form>
        <Button type="button" variant="ghost" disabled={busy} onClick={onChooseProject}>기존 프로젝트 선택</Button>
        {project && <p className="flex items-start gap-2 text-sm wrap-anywhere"><FileArchiveIcon className="mt-0.5 size-4 shrink-0 text-muted-foreground" aria-hidden="true" /><span>업로드 완료: {project.name}</span></p>}
      </CardContent>
    </Card>
    <Card role="region" aria-labelledby="scene-title" className="[--card-spacing:--spacing(5)] sm:[--card-spacing:--spacing(6)]">
      <CardHeader className="gap-3">
        <CardTitle><h2 id="scene-title" className="flex items-center gap-3"><span className="step-number">2</span>Blender 파일과 Scene</h2></CardTitle>
        <CardDescription className="leading-6">렌더링할 파일을 선택하고 Scene을 분석하세요.</CardDescription>
      </CardHeader>
      <CardContent className="space-y-5">
        <div className="space-y-2"><Label htmlFor="blend">Blender 파일</Label>
          <div className="flex flex-col gap-3 sm:flex-row">
            <NativeSelect id="blend" className="w-full min-w-0 flex-1 [&_select]:h-9 [&_select]:truncate" value={blendFile} disabled={!project || busy} onChange={event => {
              setBlendFile(event.target.value); resetSelection(); setError('')
            }}>
              <NativeSelectOption value="">.blend 파일을 선택하세요</NativeSelectOption>
              {project?.blendFiles.map(path => <NativeSelectOption key={path} value={path}>{path}</NativeSelectOption>)}
            </NativeSelect>
            <Button variant="outline" size="lg" type="button" disabled={!blendFile || busy} onClick={() => void analyze()}>
              {phase === 'analysis' && <Spinner aria-hidden="true" />}{phase === 'analysis' ? 'Scene 분석 중…' : 'Scene 분석'}
            </Button>
          </div>
        </div>
        {analysis && <div className="space-y-3">
          <p role="status">{analysis.recoveryRequired ? '이전 분석 프로세스의 종료 확인이 필요합니다. 확인 전에는 재실행하지 않습니다.' : analysis.status === 'PENDING' ? '분석 대기 중입니다.' : analysis.status === 'ANALYZING' ? '백그라운드에서 분석 중입니다.' : analysis.status === 'FAILED' ? `분석 실패: ${analysis.errorMessage} (${analysis.errorCode})` : '저장된 분석 결과를 사용합니다.'}</p>
          {analysis.result && analysis.status !== 'READY' && <p>이전 성공 결과로 Job을 만들 수 있습니다.</p>}
          <div className="flex flex-wrap gap-3">
            <Button type="button" variant="ghost" disabled={busy} onClick={() => void refreshAnalysis()}>분석 상태 새로고침</Button>
            {['READY', 'FAILED'].includes(analysis.status) && <Button type="button" variant="outline" disabled={busy} onClick={() => void analyze(true)}>{analysis.status === 'FAILED' ? '분석 다시 시도' : '다시 분석'}</Button>}
          </div>
        </div>}
        <fieldset disabled={!metadata || busy} className="space-y-3">
          <legend className="mb-3 text-sm font-medium">Scene 선택 (최대 10개)</legend>
          {metadata?.scenes.map(scene => {
            const checked = selectedScenes.some(item => item.sceneName === scene.name)
            return <label key={scene.name} className="flex min-w-0 items-start gap-3 rounded-lg border p-3 text-sm">
              <input type="checkbox" aria-label={scene.name} className="mt-1 size-4 shrink-0" checked={checked} disabled={!checked && selectedScenes.length >= 10} onChange={() => toggleScene(scene.name)} />
              <span className="min-w-0 wrap-anywhere">{scene.name}<span className="ml-2 text-muted-foreground">기본 {scene.startFrame} ~ {scene.endFrame}</span></span>
            </label>
          })}
          {metadata && metadata.scenes.length > 0 && <p className="text-xs text-muted-foreground">선택 순서대로 Scene별 Job이 생성됩니다. 현재 {selectedScenes.length}/10개 선택.</p>}
        </fieldset>
        {metadata?.scenes.length === 0 && <p role="status" className="text-sm text-muted-foreground">선택한 파일에 Scene이 없습니다. 다른 .blend 파일을 선택해 주세요.</p>}
        {!!metadata?.diagnostics.length && <Alert role="note" aria-label="에셋 진단" className="bg-muted/50 p-4">
          <CircleAlertIcon aria-hidden="true" /><AlertTitle>에셋 확인이 필요합니다</AlertTitle>
          <AlertDescription className="min-w-0 space-y-2 wrap-anywhere"><p>Job을 생성할 수 있지만 렌더링이 실패할 수 있습니다.</p>
            <ul className="list-disc space-y-2 pl-4">{metadata.diagnostics.map((item, index) => <li key={index}>{item.message} <code className="text-xs">{item.path}</code> ({item.code})</li>)}</ul>
          </AlertDescription>
        </Alert>}
      </CardContent>
    </Card>
    <Card role="region" aria-labelledby="frames-title" className="[--card-spacing:--spacing(5)] sm:[--card-spacing:--spacing(6)]">
      <CardHeader className="gap-3">
        <CardTitle><h2 id="frames-title" className="flex items-center gap-3"><span className="step-number">3</span>프레임 범위와 Job 생성</h2></CardTitle>
        <CardDescription className="leading-6">Scene의 기본 범위를 확인하거나 원하는 프레임으로 변경하세요.</CardDescription>
      </CardHeader>
      <CardContent>
        <form onSubmit={create} noValidate className="space-y-4">
          {selectedScenes.map((item, index) => {
            const defaults = metadata?.scenes.find(scene => scene.name === item.sceneName)
            return <fieldset key={item.sceneName} disabled={busy} className="min-w-0 space-y-3 rounded-lg border p-4">
              <legend className="px-2 text-sm font-medium wrap-anywhere">{item.sceneName}</legend>
              <div className="grid min-w-0 gap-4 sm:grid-cols-2">
                <div className="space-y-2"><Label htmlFor={`start-${index}`}>{item.sceneName} 시작 프레임</Label><Input className="h-9" id={`start-${index}`} type="number" step="1" value={item.startFrame} aria-describedby={`frame-${index}`} aria-invalid={!!rangeErrors[index]} onChange={event => updateRange(item.sceneName, 'startFrame', event.target.value)} /></div>
                <div className="space-y-2"><Label htmlFor={`end-${index}`}>{item.sceneName} 종료 프레임</Label><Input className="h-9" id={`end-${index}`} type="number" step="1" value={item.endFrame} aria-describedby={`frame-${index}`} aria-invalid={!!rangeErrors[index]} onChange={event => updateRange(item.sceneName, 'endFrame', event.target.value)} /></div>
              </div>
              <div className="space-y-2"><Label htmlFor={`prefix-${index}`}>{item.sceneName} 출력 접두사 (선택)</Label>
                <Input id={`prefix-${index}`} value={item.outputPrefix ?? ''} aria-invalid={!!prefixErrors[index]} aria-describedby={`prefix-help-${index}`} onChange={event => updateRange(item.sceneName, 'outputPrefix', event.target.value)} />
                <p id={`prefix-help-${index}`} className={`text-xs ${prefixErrors[index] ? 'text-destructive' : 'text-muted-foreground'}`}>{prefixErrors[index] ?? '비워 두면 기존 frame-번호 이름을 사용합니다. 예: EJD_001 → EJD_001.0001.exr'}</p>
              </div>
              <p className="text-xs text-muted-foreground">Scene 기본 범위: {defaults?.startFrame} ~ {defaults?.endFrame}. 기본 범위 밖의 프레임도 허용합니다.</p>
              <p id={`frame-${index}`} className={`text-sm ${rangeErrors[index] ? 'text-destructive' : 'text-muted-foreground'}`}>{rangeErrors[index] ?? `${Number(item.endFrame) - Number(item.startFrame) + 1}프레임`}</p>
            </fieldset>
          })}
          {duplicatePrefixes && <p role="note" className="text-sm text-muted-foreground">같은 출력 접두사가 있습니다. Job별 저장은 독립적이지만 다운로드 파일을 같은 폴더에 모으면 이름이 겹칠 수 있습니다.</p>}
          <p className="text-xs leading-5 text-muted-foreground">Scene별 최대 10,000프레임이며, 선택한 모든 Scene을 합쳐 최대 10,000 Task입니다. 하나라도 생성에 실패하면 전체가 롤백됩니다.</p>
          <div className="flex flex-col gap-4 border-t pt-5 sm:flex-row sm:items-center sm:justify-between">
            <p className={`text-sm ${batchError ? 'text-destructive' : 'text-muted-foreground'}`}>{batchError ?? (selectedScenes.length ? `${selectedScenes.length}개 Scene · 총 ${totalTasks ?? '-'} Task` : 'Scene을 선택하면 기본 프레임 범위가 표시됩니다.')}</p>
            <Button size="lg" disabled={invalid || busy || !!createdJobs}>{phase === 'create' ? <Spinner aria-hidden="true" /> : null}{phase === 'create' ? 'Job 생성 중…' : 'Job 생성'}{phase !== 'create' && <ArrowRightIcon aria-hidden="true" />}</Button>
          </div>
          <p className="text-xs leading-5 text-muted-foreground">응답을 받지 못했어도 이미 전체 Job이 생성됐을 수 있습니다. 작업 목록을 확인한 뒤 다시 요청하세요. 같은 입력으로 다시 요청하면 새로운 Job 묶음이 생성됩니다.</p>
        </form>
      </CardContent>
    </Card>
    {createdJobs && <Card role="region" aria-label="생성 결과">
      <CardHeader><CardTitle>Job {createdJobs.jobs.length}개 생성 완료</CardTitle><CardDescription>총 {createdJobs.totalTasks} Task가 등록됐습니다.</CardDescription></CardHeader>
      <CardContent className="space-y-4">
        <ol className="space-y-3">{createdJobs.jobs.map(job => <li key={job.jobId} className="flex flex-wrap items-center justify-between gap-3"><span className="min-w-0 wrap-anywhere">{job.sceneName} — {job.status}, {job.totalTasks} Task</span><Button type="button" variant="outline" onClick={() => onCreated(job.jobId)}>Job #{job.jobId} 보기</Button></li>)}</ol>
        <Button type="button" variant="ghost" onClick={() => setCreatedJobs(null)}>같은 선택으로 다시 생성 준비</Button>
      </CardContent>
    </Card>}
    <div aria-live="polite" role="status" className="text-sm text-muted-foreground">{phase === 'upload' ? '프로젝트 ZIP을 업로드하고 있습니다.' : phase === 'analysis' ? 'Blender 파일을 분석하고 있습니다.' : phase === 'create' ? '저장된 Scene 정보로 Job을 생성하고 있습니다.' : ''}</div>
  </div>
}
