import { act, renderHook } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { usePolling } from './usePolling'

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})
const response = (value: unknown) => new Response(JSON.stringify(value))

it('5초 갱신과 실패 시 마지막 성공 데이터 보존 후 복구를 처리한다', async () => {
  vi.useFakeTimers()
  const fetchMock = vi
    .fn()
    .mockResolvedValueOnce(response({ count: 1 }))
    .mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce(response({ count: 2 }))
  vi.stubGlobal('fetch', fetchMock)
  const { result } = renderHook(() => usePolling<{ count: number }>('/jobs'))
  await act(async () => {})
  expect(result.current.data).toEqual({ count: 1 })
  await act(async () => {
    await vi.advanceTimersByTimeAsync(5000)
  })
  expect(result.current.data).toEqual({ count: 1 })
  expect(result.current.error).toContain('서버에 연결할 수 없습니다')
  await act(async () => {
    result.current.refresh()
  })
  expect(result.current.data).toEqual({ count: 2 })
  expect(result.current.error).toBe('')
})

it('중복 요청을 막고 숨김에서 멈춘 뒤 복귀 시 즉시 조회한다', async () => {
  vi.useFakeTimers()
  let hidden = false
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden)
  let finish!: (response: Response) => void
  const fetchMock = vi
    .fn()
    .mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finish = resolve
        }),
    )
    .mockResolvedValue(response({ count: 2 }))
  vi.stubGlobal('fetch', fetchMock)
  const { result, unmount } = renderHook(() => usePolling<{ count: number }>('/jobs'))
  await act(async () => {
    await vi.advanceTimersByTimeAsync(15000)
  })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  hidden = true
  act(() => document.dispatchEvent(new Event('visibilitychange')))
  expect(fetchMock.mock.calls[0][1].signal.aborted).toBe(true)
  await act(async () => {
    finish(response({ count: 1 }))
    await vi.advanceTimersByTimeAsync(5000)
  })
  expect(result.current.data).toBeUndefined()
  expect(fetchMock).toHaveBeenCalledTimes(1)
  hidden = false
  await act(async () => document.dispatchEvent(new Event('visibilitychange')))
  expect(result.current.data).toEqual({ count: 2 })
  expect(fetchMock).toHaveBeenCalledTimes(2)
  unmount()
  await act(async () => {
    await vi.advanceTimersByTimeAsync(10000)
  })
  expect(fetchMock).toHaveBeenCalledTimes(2)
})

it('경로 변경 후 늦게 도착한 이전 응답을 버린다', async () => {
  let finish!: (response: Response) => void
  vi.stubGlobal(
    'fetch',
    vi
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            finish = resolve
          }),
      )
      .mockResolvedValue(response({ id: 2 })),
  )
  const { result, rerender } = renderHook(({ path }) => usePolling<{ id: number }>(path), {
    initialProps: { path: '/jobs/1' },
  })
  rerender({ path: '/jobs/2' })
  await act(async () => {})
  await act(async () => finish(response({ id: 1 })))
  expect(result.current.data).toEqual({ id: 2 })
})
