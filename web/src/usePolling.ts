import { useEffect, useRef, useState } from 'react'
import { request } from './api'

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
      if (controller) {
        pendingRefresh = true
        return
      }
      controller = new AbortController()
      setLoading(true)
      try {
        const result = await request<T>(path, { signal: controller.signal })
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
