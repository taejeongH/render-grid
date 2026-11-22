import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import { StrictMode } from 'react'
import App from './App'
import { Projects } from './Projects'

const fetchMock = vi.fn<typeof fetch>()
const project = { id: 4, name: '기존 프로젝트.zip', blendFiles: ['scene.blend'], status: 'ACTIVE', jobCount: 3, activeAnalyses: 1 }
const response = (value: unknown, status = 200) => ({ ok: status < 400, status, json: async () => value }) as Response
beforeEach(() => { vi.stubGlobal('fetch', fetchMock); fetchMock.mockReset(); window.history.replaceState(null, '', '/projects') })

it('관련 Job과 원본·결과 삭제 및 실행 중 작업 중단을 확인받은 뒤 접수한다', async () => {
  fetchMock.mockResolvedValueOnce(response([project])).mockResolvedValueOnce(response(null, 202))
    .mockResolvedValue(response([{ ...project, status: 'DELETING', blendFiles: [] }]))
  render(<Projects navigate={vi.fn()} />)
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: '기존 프로젝트.zip 삭제' }))
  const dialog = screen.getByRole('alertdialog', { name: '프로젝트 삭제 확인' })
  expect(within(dialog).getByText(/연결된 Job 3개/)).toBeInTheDocument()
  expect(within(dialog).getByText(/진행 중인 분석과 렌더링도 중단/)).toBeInTheDocument()
  expect(fetchMock.mock.calls.some(([, options]) => options?.method === 'DELETE')).toBe(false)
  await user.click(within(dialog).getByRole('button', { name: '프로젝트와 Job 모두 삭제' }))
  await waitFor(() => expect(fetchMock).toHaveBeenCalledWith('/api/v1/projects/4', { method: 'DELETE' }))
  expect(await screen.findByText('삭제 중')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: '이 프로젝트로 Job 만들기' })).toBeDisabled()
})

it('삭제 확인을 취소하면 삭제 요청을 보내지 않는다', async () => {
  fetchMock.mockResolvedValue(response([project]))
  render(<Projects navigate={vi.fn()} />)
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: '기존 프로젝트.zip 삭제' }))
  await user.click(screen.getByRole('button', { name: '돌아가기' }))
  expect(fetchMock.mock.calls.some(([, options]) => options?.method === 'DELETE')).toBe(false)
})

it('StrictMode에서도 기존 Project를 다시 업로드하지 않고 선택한다', async () => {
  window.history.replaceState(null, '', '/?projectId=4')
  fetchMock.mockResolvedValue(response(project))
  render(<StrictMode><App /></StrictMode>)
  expect(await screen.findByText(/업로드 완료: 기존 프로젝트.zip/)).toBeInTheDocument()
  expect(screen.getByLabelText('Blender 파일')).toHaveValue('scene.blend')
  expect(fetchMock.mock.calls.every(([, options]) => !options?.method || options.method === 'GET')).toBe(true)
})

it('삭제 중인 기존 Project로 Job 생성을 준비하지 않는다', async () => {
  window.history.replaceState(null, '', '/?projectId=4')
  fetchMock.mockResolvedValue(response({ ...project, status: 'DELETING' }))
  render(<App />)
  expect(await screen.findByText('삭제 중인 프로젝트는 사용할 수 없습니다.')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Scene 분석' })).toBeDisabled()
})
