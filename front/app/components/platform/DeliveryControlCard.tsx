'use client'

import { Button } from '@/components/ui/button'
import { API_BASE } from '@/lib/api'

/**
 * 投递控制卡：开始/停止 + 运行状态。
 * platform 对应 /api/{platform}/start、/stop、/status。
 */
export default function DeliveryControlCard({
  platform,
  label,
  isLoggedIn,
  running,
  onRunningChange,
  onMessage,
}: {
  platform: string
  label: string
  isLoggedIn: boolean
  running: boolean
  onRunningChange: (running: boolean) => void
  onMessage?: (msg: string) => void
}) {
  const start = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/${platform}/start`, { method: 'POST' })
      const data = await res.json()
      onMessage?.(data.message || '任务已启动')
      if (data.success) onRunningChange(true)
    } catch {
      onMessage?.('启动失败：后端未连接')
    }
  }

  const stop = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/${platform}/stop`, { method: 'POST' })
      const data = await res.json()
      onMessage?.(data.message || '停止请求已发送')
      if (data.success) onRunningChange(false)
    } catch {
      onMessage?.('停止失败：后端未连接')
    }
  }

  return (
    <section className="panel">
      <div className="panel-title">投递任务</div>
      <div className="px-4 py-3 flex items-center gap-4 flex-wrap">
        <span className={`dot ${running ? 'dot-warn' : 'dot-unknown'}`} />
        <span className="text-sm">{running ? '任务运行中' : '未在运行'}</span>
        <div className="flex items-center gap-2 ml-auto">
          {running ? (
            <Button size="sm" variant="destructive" onClick={stop}>
              停止投递
            </Button>
          ) : (
            <Button size="sm" onClick={start} disabled={!isLoggedIn}>
              开始投递
            </Button>
          )}
        </div>
        {!isLoggedIn && (
          <p className="w-full text-xs text-muted-foreground">请先完成{label}扫码登录，才能启动投递。</p>
        )}
      </div>
    </section>
  )
}
