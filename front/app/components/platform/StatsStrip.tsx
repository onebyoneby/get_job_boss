'use client'

import { useEffect, useState } from 'react'
import { API_BASE } from '@/lib/api'

/**
 * 平台状态条：轮询 /api/{platform}/status，显示登录/任务运行状态。
 * running 变化时回调同步给外层。
 */
export default function StatsStrip({
  platform,
  running,
  onRunningChange,
}: {
  platform: string
  running: boolean
  onRunningChange: (running: boolean) => void
}) {
  const [backendOk, setBackendOk] = useState(true)
  const [lastUpdate, setLastUpdate] = useState('')

  useEffect(() => {
    let stopped = false
    const poll = async () => {
      try {
        const res = await fetch(`${API_BASE}/api/${platform}/status`)
        if (!res.ok) throw new Error(String(res.status))
        const data = await res.json()
        if (stopped) return
        setBackendOk(true)
        setLastUpdate(new Date().toLocaleTimeString('zh-CN', { hour12: false }))
        if (typeof data.isRunning === 'boolean' && data.isRunning !== running) {
          onRunningChange(data.isRunning)
        }
      } catch {
        if (!stopped) setBackendOk(false)
      }
    }
    poll()
    const interval = setInterval(poll, 5000)
    return () => {
      stopped = true
      clearInterval(interval)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [platform, running])

  return (
    <div className="flex items-center gap-4 text-xs text-muted-foreground mb-4">
      <span className="flex items-center gap-1.5">
        <span className={`dot ${backendOk ? 'dot-ok' : 'dot-error'}`} />
        {backendOk ? '后端正常' : '后端未连接'}
      </span>
      {running && (
        <span className="flex items-center gap-1.5">
          <span className="dot dot-warn" />
          任务运行中
        </span>
      )}
      {lastUpdate && <span>状态更新于 {lastUpdate}</span>}
    </div>
  )
}
