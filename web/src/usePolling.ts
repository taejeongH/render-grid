import { useEffect, useRef, useState } from 'react'
import { request } from './api'

// 같은 조회 경로의 마지막 성공 데이터를 유지하며 보이는 탭에서만 주기 조회한다.
export function usePolling<T>(path: string) {
  const [data, setData] = useState<T>()
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(false)
  const reloadRef = useRef<() => void>(() => {})
  useEffect(() => {
    setData(undefined)
    setError('')
    let disposed = false
    let controller: AbortController | undefined
    let pendingRefresh = false
    async function load() {
      if (disposed || document.hidden) return
      // 진행 중 수동 갱신은 하나로 모아 현재 요청이 끝난 뒤 실행한다.
      if (controller) {
        pendingRefresh = true
        return
      }
      controller = new AbortController()
      setLoading(true)
      try {
        const result = await request<T>(path, { signal: controller.signal })
        // 경로 변경이나 탭 숨김으로 폐기한 응답이 새 화면의 데이터를 덮지 않게 한다.
        if (!disposed && !controller.signal.aborted) {
          setData(result)
          setError('')
        }
      } catch (cause) {
        if (!disposed && !controller.signal.aborted)
          setError(cause instanceof Error ? cause.message : '조회에 실패했습니다.')
      } finally {
        controller = undefined
        if (!disposed) setLoading(false)
        if (pendingRefresh) {
          pendingRefresh = false
          void load()
        }
      }
    }
    // 숨김 시 요청을 중단하고 복귀 시 기존 요청 정리가 끝난 뒤 즉시 새로 조회한다.
    function visibility() {
      if (document.hidden) controller?.abort()
      else {
        pendingRefresh = true
        if (!controller) {
          pendingRefresh = false
          void load()
        }
      }
    }
    reloadRef.current = () => {
      void load()
    }
    void load()
    const timer = window.setInterval(() => {
      if (!controller) void load()
    }, 5000)
    document.addEventListener('visibilitychange', visibility)
    return () => {
      disposed = true
      controller?.abort()
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', visibility)
    }
  }, [path])
  return { data, error, loading, refresh: () => reloadRef.current() }
}
