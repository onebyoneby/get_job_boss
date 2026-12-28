'use client'

import Link from 'next/link'
import { usePathname } from 'next/navigation'
import { useEffect, useState } from 'react'
import { API_BASE } from '@/lib/api'
import { useLoginStatus } from '@/lib/useLoginStatus'
import { isPlatformOpen } from '@/lib/platformGate'

type NavItem = { href: string; label: string; platform?: 'boss' | 'liepin' | '51job' | 'zhilian' }

const GROUPS: { title: string; items: NavItem[] }[] = [
  {
    title: '总览',
    items: [{ href: '/', label: '首页' }],
  },
  {
    title: '平台',
    items: [
      { href: '/boss', label: 'Boss直聘', platform: 'boss' },
      { href: '/liepin', label: '猎聘', platform: 'liepin' },
      { href: '/zhilian', label: '智联招聘', platform: 'zhilian' },
      { href: '/51job', label: '51job', platform: '51job' },
    ],
  },
  {
    title: '系统',
    items: [
      { href: '/env-config', label: '环境配置' },
      { href: '/ai-config', label: 'AI 配置' },
    ],
  },
]

function LoginDot({ loggedIn }: { loggedIn: boolean }) {
  return <span className={`dot ml-auto ${loggedIn ? 'dot-ok' : 'dot-unknown'}`} title={loggedIn ? '已登录' : '未登录'} />
}

export default function Sidebar() {
  const pathname = usePathname()
  const loginStatus = useLoginStatus()

  // 后端健康状态
  const [health, setHealth] = useState<'up' | 'down'>('down')

  useEffect(() => {
    let stopped = false
    const check = async () => {
      const controller = new AbortController()
      const timeout = setTimeout(() => controller.abort(), 3000)
      try {
        let res = await fetch(`${API_BASE}/api/health`, { signal: controller.signal })
        if (res.status === 404) res = await fetch(`${API_BASE}/actuator/health`, { signal: controller.signal })
        if (!stopped) setHealth(res.ok ? 'up' : 'down')
      } catch {
        if (!stopped) setHealth('down')
      } finally {
        clearTimeout(timeout)
      }
    }
    check()
    const interval = setInterval(check, 30000)
    return () => {
      stopped = true
      clearInterval(interval)
    }
  }, [])

  return (
    <aside className="fixed left-0 top-0 h-full w-52 bg-white border-r border-border z-50 flex flex-col">
      <div className="px-4 h-14 flex items-center border-b border-border shrink-0">
        <span className="text-sm font-semibold">Get Jobs</span>
        <span className="text-xs text-muted-foreground ml-2">自动投递</span>
      </div>

      <nav className="flex-1 overflow-y-auto py-3">
        {GROUPS.map((group) => (
          <div key={group.title} className="mb-4">
            <div className="px-4 py-1 text-xs text-muted-foreground">{group.title}</div>
            <div>
              {group.items.map((item) => {
                const isActive = pathname === item.href
                if (!isPlatformOpen(item.platform)) {
                  return (
                    <div
                      key={item.href}
                      title="该平台暂未开放"
                      className="flex cursor-not-allowed select-none items-center gap-2 border-l-2 border-transparent px-4 py-1.5 text-sm text-muted-foreground opacity-60"
                    >
                      <span>{item.label}</span>
                      <span className="ml-auto rounded border border-border bg-secondary px-1.5 py-0.5 text-[10px] leading-none">
                        暂未开放
                      </span>
                    </div>
                  )
                }
                return (
                  <Link
                    key={item.href}
                    href={item.href}
                    className={`flex items-center gap-2 px-4 py-1.5 text-sm border-l-2 ${
                      isActive
                        ? 'border-primary text-foreground bg-secondary font-medium'
                        : 'border-transparent text-muted-foreground hover:text-foreground hover:bg-secondary'
                    }`}
                  >
                    <span>{item.label}</span>
                    {item.platform && <LoginDot loggedIn={loginStatus[item.platform]} />}
                  </Link>
                )
              })}
            </div>
          </div>
        ))}
      </nav>

      <div className="px-4 h-10 flex items-center gap-2 border-t border-border text-xs text-muted-foreground shrink-0">
        <span className={`dot ${health === 'up' ? 'dot-ok' : 'dot-error'}`} />
        {health === 'up' ? '后端运行中' : '后端未连接'}
      </div>
    </aside>
  )
}
