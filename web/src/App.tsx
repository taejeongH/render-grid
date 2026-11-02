import { useEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { request, validateFrames } from './api'
import type { Metadata, Project } from './api'

export default function App() {
  const [path, setPath] = useState(window.location.pathname)
  useEffect(() => {
    const updatePath = () => setPath(window.location.pathname)
    window.addEventListener('popstate', updatePath)
    return () => window.removeEventListener('popstate', updatePath)
  }, [])

  function navigate(nextPath: string) {
    window.history.pushState(null, '', nextPath)
    setPath(nextPath)
    window.scrollTo(0, 0)
  }

  const jobMatch = /^\/jobs\/([1-9]\d*)\/?$/.exec(path)
  return <main className="shell">
    <header><p className="brand">RENDERGRID</p><p className="subtitle">분산 렌더링 작업 관리</p></header>
    {jobMatch ? <section className="panel">
      <p className="eyebrow">JOB</p><h1>Job #{jobMatch[1]}</h1>
      <p>등록한 작업의 상세 경로입니다.</p>
      <button onClick={() => navigate('/')}>새 Job 만들기</button>
    </section> : <CreateJob key={path} onCreated={jobId => navigate(`/jobs/${jobId}`)} />}
  </main>
}

function CreateJob({ onCreated }: { onCreated: (jobId: number) => void }) {
  const [file, setFile] = useState<File | null>(null)
  const [project, setProject] = useState<Project | null>(null)
  const [blendFile, setBlendFile] = useState('')
  const [metadata, setMetadata] = useState<Metadata | null>(null)
  const [sceneName, setSceneName] = useState('')
  const [startFrame, setStartFrame] = useState('')
  const [endFrame, setEndFrame] = useState('')
  const [phase, setPhase] = useState<'upload' | 'analysis' | 'create' | null>(null)
  const [error, setError] = useState('')
  const busyRef = useRef(false)
  const mountedRef = useRef(true)
  useEffect(() => {
    mountedRef.current = true
    return () => { mountedRef.current = false }
  }, [])
  const busy = phase !== null
  const scene = metadata?.scenes.find(item => item.name === sceneName)
  const frameError = scene ? validateFrames(startFrame, endFrame) : null

  function resetSelection() {
    setMetadata(null)
    setSceneName('')
    setStartFrame('')
    setEndFrame('')
  }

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

  async function analyze() {
    if (!project || !blendFile) return
    await run('analysis', async () => {
      resetSelection()
      const analyzedMetadata = await request<Metadata>(`/projects/${project.id}/scenes?${new URLSearchParams({ blendFile })}`)
      if (!mountedRef.current) return
      setMetadata(analyzedMetadata)
      if (analyzedMetadata.scenes.length === 1) selectScene(analyzedMetadata.scenes[0].name, analyzedMetadata)
    })
  }

  function selectScene(name: string, selectedMetadata = metadata) {
    const selectedScene = selectedMetadata?.scenes.find(item => item.name === name)
    setSceneName(name)
    setStartFrame(selectedScene ? String(selectedScene.startFrame) : '')
    setEndFrame(selectedScene ? String(selectedScene.endFrame) : '')
    setError('')
  }

  async function create(event: FormEvent) {
    event.preventDefault()
    if (!project || !blendFile || !scene) return
    if (frameError) { setError(frameError); return }
    await run('create', async () => {
      const createdJob = await request<{ jobId: number }>('/jobs', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ projectId: project.id, blendFile, sceneName, startFrame: Number(startFrame), endFrame: Number(endFrame) }),
      })
      if (mountedRef.current) onCreated(createdJob.jobId)
    })
  }

  return <>
    <div className="intro"><p className="eyebrow">NEW RENDER JOB</p><h1>새 렌더링 작업</h1><p>프로젝트를 업로드하고 렌더링할 Scene과 프레임 범위를 선택하세요.</p></div>
    <section className="panel" aria-labelledby="upload-title">
      <h2 id="upload-title">1. 프로젝트 업로드</h2>
      <p>외부 에셋을 포함한 ZIP 파일을 선택하세요. 에셋은 ZIP 내부의 상대 경로로 참조해야 합니다.</p>
      <form onSubmit={upload}>
        <label htmlFor="archive">프로젝트 ZIP</label>
        <input id="archive" type="file" accept=".zip" disabled={busy} onChange={event => {
          setFile(event.target.files?.[0] ?? null)
          setProject(null); setBlendFile(''); resetSelection(); setError('')
        }} />
        <button disabled={busy || !file || project !== null}>{phase === 'upload' ? '업로드 중…' : '프로젝트 업로드'}</button>
      </form>
      {project && <p className="success">업로드 완료: {project.name}</p>}
    </section>
    <section className="panel" aria-labelledby="scene-title">
      <h2 id="scene-title">2. Blender 파일과 Scene</h2>
      <label htmlFor="blend">Blender 파일</label>
      <select id="blend" value={blendFile} disabled={!project || busy} onChange={event => {
        setBlendFile(event.target.value); resetSelection(); setError('')
      }}>
        <option value="">.blend 파일을 선택하세요</option>
        {project?.blendFiles.map(path => <option key={path} value={path}>{path}</option>)}
      </select>
      <button type="button" disabled={!blendFile || busy} onClick={analyze}>{phase === 'analysis' ? 'Scene 분석 중…' : 'Scene 분석'}</button>
      <label htmlFor="scene">Scene</label>
      <select id="scene" value={sceneName} disabled={!metadata || busy} onChange={event => selectScene(event.target.value)}>
        <option value="">Scene을 선택하세요</option>
        {metadata?.scenes.map(item => <option key={item.name} value={item.name}>{item.name}</option>)}
      </select>
      {metadata?.scenes.length === 0 && <p role="status">선택한 파일에 Scene이 없습니다. 다른 .blend 파일을 선택해 주세요.</p>}
      {!!metadata?.diagnostics.length && <aside className="notice" aria-label="에셋 진단">
        <strong>에셋 확인이 필요합니다</strong><p>Job을 생성할 수 있지만 렌더링이 실패할 수 있습니다.</p>
        <ul>{metadata.diagnostics.map((item, index) => <li key={index}>{item.message} <code>{item.path}</code> ({item.code})</li>)}</ul>
      </aside>}
    </section>
    <section className="panel" aria-labelledby="frames-title">
      <h2 id="frames-title">3. 프레임 범위와 Job 생성</h2>
      <form onSubmit={create} noValidate>
        <fieldset disabled={!scene || busy}>
          <div className="frames">
            <div><label htmlFor="start">시작 프레임</label><input id="start" type="number" step="1" value={startFrame} aria-describedby="frame-help frame-validation" aria-invalid={!!frameError} onChange={event => setStartFrame(event.target.value)} /></div>
            <div><label htmlFor="end">종료 프레임</label><input id="end" type="number" step="1" value={endFrame} aria-describedby="frame-help frame-validation" aria-invalid={!!frameError} onChange={event => setEndFrame(event.target.value)} /></div>
          </div>
        </fieldset>
        <p id="frame-help">{scene ? `Scene 기본 범위: ${scene.startFrame} ~ ${scene.endFrame}. ` : ''}양 끝을 포함해 최대 10,000프레임을 요청할 수 있습니다. 기본 범위 밖의 프레임도 허용합니다.</p>
        <p id="frame-validation" className={frameError ? 'validation' : ''}>{frameError ?? (scene ? `총 ${Number(endFrame) - Number(startFrame) + 1}프레임` : 'Scene을 선택하면 기본 프레임 범위가 표시됩니다.')}</p>
        <button disabled={!scene || busy || !!frameError}>{phase === 'create' ? 'Job 생성 중…' : 'Job 생성'}</button>
      </form>
    </section>
    <div aria-live="polite" role="status">{phase === 'upload' ? '프로젝트 ZIP을 업로드하고 있습니다.' : phase === 'analysis' ? 'Blender 파일을 분석하고 있습니다.' : phase === 'create' ? 'Scene을 다시 검증하고 Job을 생성하고 있습니다.' : ''}</div>
    {error && <div className="error" role="alert"><strong>요청을 완료하지 못했습니다</strong><p>{error}</p>{phase === null && <p>입력과 연결 상태를 확인한 뒤 해당 단계를 다시 시도해 주세요. 업로드·Job 생성 응답을 받지 못한 경우 이미 등록되었을 수 있으며, 다시 요청하면 별도로 생성됩니다.</p>}</div>}
  </>
}
