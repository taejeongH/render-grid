import { useEffect, useRef, useState } from 'react'
import { request } from './api'
import type { Project } from './api'
import { usePolling } from './usePolling'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Alert, AlertDescription } from '@/components/ui/alert'
import { Badge } from '@/components/ui/badge'

export function Projects({ navigate }: { navigate: (path: string) => void }) {
  const projects = usePolling<Project[]>('/projects')
  const [selected, setSelected] = useState<Project | null>(null)
  const [busy, setBusy] = useState(false)
  const busyRef = useRef(false)
  const mounted = useRef(true)
  useEffect(() => { mounted.current = true; return () => { mounted.current = false } }, [])
  const [error, setError] = useState('')

  async function remove() {
    if (!selected || busyRef.current) return
    busyRef.current = true
    setBusy(true)
    setError('')
    try {
      await request(`/projects/${selected.id}`, { method: 'DELETE' })
      if (mounted.current) { setSelected(null); projects.refresh() }
    } catch (cause) { if (mounted.current) setError(cause instanceof Error ? cause.message : '삭제 요청에 실패했습니다.') }
    finally { busyRef.current = false; if (mounted.current) setBusy(false) }
  }

  return <section className="space-y-6">
    <div><h1 className="text-2xl font-semibold">프로젝트</h1><p className="mt-2 text-sm text-muted-foreground">업로드한 파일은 Job을 삭제해도 보관됩니다. 기존 프로젝트로 새 Job을 만들 수 있습니다.</p></div>
    {(projects.error || error) && <Alert role="alert"><AlertDescription>{error || projects.error}<Button variant="outline" onClick={projects.refresh}>다시 조회</Button></AlertDescription></Alert>}
    {projects.data?.length === 0 && <p>저장된 프로젝트가 없습니다.</p>}
    {projects.loading && !projects.data && <p role="status">프로젝트를 불러오는 중…</p>}
    {projects.data?.map(project => <Card key={project.id}>
      <CardHeader><CardTitle className="flex flex-wrap justify-between gap-2"><span className="min-w-0 flex-1 wrap-anywhere">{project.name}</span><Badge variant="outline">{project.status === 'DELETING' ? '삭제 중' : `Job ${project.jobCount}개`}</Badge></CardTitle></CardHeader>
      <CardContent className="space-y-4">
        {project.status === 'DELETING' ? <p role="status" className="text-sm">분석과 렌더링의 종료를 확인한 뒤 파일을 정리합니다. 정리에 실패하면 재시도합니다.</p> : <p className="text-sm text-muted-foreground">Blender 파일 {project.blendFiles.length}개 · 분석 중 {project.activeAnalyses}개</p>}
        <div className="flex flex-wrap gap-3"><Button disabled={busy || project.status === 'DELETING'} onClick={() => navigate(`/?projectId=${project.id}`)}>이 프로젝트로 Job 만들기</Button>
          <Button variant="destructive" disabled={busy || project.status === 'DELETING'} onClick={() => { setSelected(project); setError('') }}>{project.name} 삭제</Button></div>
      </CardContent>
    </Card>)}
    {selected && <Alert role="alertdialog" aria-label="프로젝트 삭제 확인"><AlertDescription className="space-y-3">
      <p>{selected.name}과 연결된 Job {selected.jobCount}개를 함께 삭제하시겠습니까?</p>
      <p>원본 파일과 모든 렌더 결과가 삭제되며 복구할 수 없습니다. 진행 중인 분석과 렌더링도 중단됩니다.</p>
      <p>확인 화면 이후 추가된 Job도 같은 프로젝트에 연결돼 있다면 함께 삭제됩니다.</p>
      <div className="flex gap-3"><Button variant="destructive" disabled={busy} onClick={() => void remove()}>{busy ? '접수 중…' : '프로젝트와 Job 모두 삭제'}</Button><Button variant="outline" disabled={busy} onClick={() => setSelected(null)}>돌아가기</Button></div>
    </AlertDescription></Alert>}
  </section>
}
