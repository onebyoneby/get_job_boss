'use client'

import { useState } from 'react'
import { Button } from '@/components/ui/button'
import { API_BASE } from '@/lib/api'

/**
 * 登录卡片：状态徽标 + 扫码登录/退出登录。
 * platform 对应后端 /api/{platform}/login、/logout、/login-status。
 */
export default function LoginCard({
  platform,
  label,
  isLoggedIn,
  onStatusChange,
}: {
  platform: string
  label: string
  isLoggedIn: boolean
  onStatusChange?: (loggedIn: boolean) => void
}) {
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState<string | null>(null)

  const triggerLogin = async () => {
    setBusy(true)
    setMessage(null)
    try {
      const res = await fetch(`${API_BASE}/api/${platform}/login`, { method: 'POST' })
      const data = await res.json()
      setMessage(data.message || '已发起扫码登录')
    } catch {
      setMessage('请求失败：后端未连接')
    } finally {
      setBusy(false)
    }
  }

  const logout = async () => {
    setBusy(true)
    setMessage(null)
    try {
      const res = await fetch(`${API_BASE}/api/${platform}/logout`, { method: 'POST' })
      const data = await res.json()
      if (data.success) onStatusChange?.(false)
      setMessage(data.message || '已退出登录')
    } catch {
      setMessage('请求失败：后端未连接')
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="panel">
      <div className="panel-title">账号登录</div>
      <div className="px-4 py-3 flex items-center gap-4 flex-wrap">
        <span className={`dot ${isLoggedIn ? 'dot-ok' : 'dot-unknown'}`} />
        <span className="text-sm">{isLoggedIn ? `${label} 已登录` : `${label} 未登录`}</span>
        <div className="flex items-center gap-2 ml-auto">
          {!isLoggedIn && (
            <Button size="sm" onClick={triggerLogin} disabled={busy}>
              打开扫码登录
            </Button>
          )}
          {isLoggedIn && (
            <Button size="sm" variant="outline" onClick={logout} disabled={busy}>
              退出登录
            </Button>
          )}
        </div>
        {!isLoggedIn && (
          <p className="w-full text-xs text-muted-foreground">点击后在弹出的浏览器窗口中扫码，登录成功后状态自动更新。</p>
        )}
        {message && <p className="w-full text-xs text-muted-foreground">{message}</p>}
      </div>
    </section>
  )
}
