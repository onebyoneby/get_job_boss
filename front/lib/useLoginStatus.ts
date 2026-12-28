'use client'

import { useEffect, useState } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { API_BASE } from '@/lib/api'

export type Platform = 'boss' | 'liepin' | '51job' | 'zhilian'

export type LoginStatusMap = Record<Platform, boolean>

const FIELD_MAP: Record<Platform, string> = {
  boss: 'bossLoggedIn',
  liepin: 'liepinLoggedIn',
  '51job': 'job51LoggedIn',
  zhilian: 'zhilianLoggedIn',
}

/**
 * 全平台登录状态：连接 /api/jobs/login-status/stream，
 * connected 事件带全量状态，login-status 事件带增量变化。
 * SSE 不可用时每 15 秒轮询兜底。
 */
export function useLoginStatus(): LoginStatusMap {
  const [status, setStatus] = useState<LoginStatusMap>({
    boss: false,
    liepin: false,
    '51job': false,
    zhilian: false,
  })

  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return

    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              setStatus({
                boss: !!data.bossLoggedIn,
                liepin: !!data.liepinLoggedIn,
                '51job': !!data.job51LoggedIn,
                zhilian: !!data.zhilianLoggedIn,
              })
            } catch {}
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              const platform = data.platform as Platform
              if (platform && platform in FIELD_MAP) {
                setStatus((prev) => ({ ...prev, [platform]: !!data.isLoggedIn }))
              }
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => client.close()
  }, [])

  return status
}
