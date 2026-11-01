import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './style.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <main className="mx-auto max-w-3xl px-6 py-20">
      <p className="text-sm font-semibold tracking-widest text-teal-700">RENDERGRID</p>
      <h1 className="mt-4 text-4xl font-semibold">렌더링 작업 관리</h1>
      <p className="mt-5 text-slate-600">프로젝트 업로드와 작업 대시보드를 준비하고 있습니다.</p>
    </main>
  </StrictMode>,
)
