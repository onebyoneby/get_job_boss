'use client'

import { useEffect, useRef, useState } from 'react'
import { Button } from '@/components/ui/button'
import { LogEntry } from '@/lib/useDeliveryLog'

/**
 * 投递日志终端区：等宽字体滚动日志，支持自动滚动/清空。
 */
export default function LogCard({
  entries,
  connected,
  onClear,
}: {
  entries: LogEntry[]
  connected: boolean
  onClear: () => void
}) {
  const [autoScroll, setAutoScroll] = useState(true)
  const boxRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    if (autoScroll && boxRef.current) {
      boxRef.current.scrollTop = boxRef.current.scrollHeight
    }
  }, [entries, autoScroll])

  return (
    <section className="panel">
      <div className="panel-title flex items-center justify-between">
        <span className="flex items-center gap-2">
          运行日志
          <span className={`dot ${connected ? 'dot-ok' : 'dot-unknown'}`} title={connected ? '日志流已连接' : '日志流未连接'} />
        </span>
        <span className="flex items-center gap-3 font-normal">
          <label className="flex items-center gap-1.5 text-xs text-muted-foreground cursor-pointer">
            <input type="checkbox" checked={autoScroll} onChange={(e) => setAutoScroll(e.target.checked)} />
            自动滚动
          </label>
          <Button size="sm" variant="ghost"
            onClick={() => { if (entries.length === 0 || window.confirm('确定清空全部运行日志？此操作不可恢复。')) onClear() }}>
            清空
          </Button>
        </span>
      </div>
      <div ref={boxRef} className="log-terminal mx-3 my-3">
        {entries.length === 0 ? (
          <p className="text-muted-foreground">暂无日志。启动投递后此处实时显示进度。</p>
        ) : (
          entries.map((e, i) => (
            <div key={i}>
              <span className="text-muted-foreground">{e.time} </span>
              {e.message}
            </div>
          ))
        )}
      </div>
    </section>
  )
}
