'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { API_BASE } from '@/lib/api'

export interface LogEntry {
  time: string
  platform: string
  message: string
}

const MAX_ENTRIES = 500

/**
 * 订阅平台投递进度 SSE，返回滚动日志。
 * 仅 boss（/api/boss/stream）与 51job（/api/51job/stream）有进度流，其他平台传 null。
 */
export function useDeliveryLog(streamPath: string | null) {
  const [entries, setEntries] = useState<LogEntry[]>([])
  const [connected, setConnected] = useState(false)

  useEffect(() => {
    setEntries([])
    if (!streamPath || typeof window === 'undefined' || typeof EventSource === 'undefined') return

    const client = createSSEWithBackoff(`${API_BASE}${streamPath}`, {
      onOpen: () => setConnected(true),
      onError: () => setConnected(false),
      listeners: [
        {
          name: 'progress',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              setEntries((prev) => {
                const next = [
                  ...prev,
                  {
                    time: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
                    platform: data.platform || '',
                    message: data.message || '',
                  },
                ]
                return next.length > MAX_ENTRIES ? next.slice(next.length - MAX_ENTRIES) : next
              })
            } catch {}
          },
        },
        { name: 'connected', handler: () => setConnected(true) },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => {
      setConnected(false)
      client.close()
    }
  }, [streamPath])

  const append = useCallback((message: string) => {
    setEntries((prev) => {
      const next = [
        ...prev,
        { time: new Date().toLocaleTimeString('zh-CN', { hour12: false }), platform: '', message },
      ]
      return next.length > MAX_ENTRIES ? next.slice(next.length - MAX_ENTRIES) : next
    })
  }, [])

  const clear = useCallback(() => setEntries([]), [])

  return { entries, connected, append, clear }
}
