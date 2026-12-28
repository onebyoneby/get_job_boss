'use client'

import Link from 'next/link'
import PageHeader from '@/app/components/PageHeader'
import { useLoginStatus, Platform } from '@/lib/useLoginStatus'
import { isPlatformOpen } from '@/lib/platformGate'

const PLATFORMS: { key: Platform; href: string; label: string; desc: string }[] = [
  { key: 'boss', href: '/boss', label: 'Boss直聘', desc: '打招呼语可配置，支持 AI 生成' },
  { key: 'liepin', href: '/liepin', label: '猎聘', desc: '平台自动打招呼' },
  { key: 'zhilian', href: '/zhilian', label: '智联招聘', desc: '直接投递简历' },
  { key: '51job', href: '/51job', label: '51job', desc: '直接投递简历' },
]

export default function Home() {
  const loginStatus = useLoginStatus()

  return (
    <div className="space-y-4">
      <PageHeader title="总览" subtitle="各平台登录状态与入口" />

      <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
        {PLATFORMS.map((p) => {
          if (!isPlatformOpen(p.key)) {
            return (
              <div
                key={p.key}
                title="该平台暂未开放"
                className="panel px-4 py-3 cursor-not-allowed select-none opacity-60"
              >
                <div className="flex items-center gap-2">
                  <span className="text-sm font-medium">{p.label}</span>
                  <span className="ml-auto rounded border border-border bg-secondary px-1.5 py-0.5 text-[10px] leading-none text-muted-foreground">
                    暂未开放
                  </span>
                </div>
                <p className="text-xs text-muted-foreground mt-1.5">{p.desc}</p>
              </div>
            )
          }
          return (
            <Link key={p.key} href={p.href} className="panel px-4 py-3 hover:bg-secondary transition-colors group">
              <div className="flex items-center gap-2">
                <span className={`dot ${loginStatus[p.key] ? 'dot-ok' : 'dot-unknown'}`} />
                <span className="text-sm font-medium">{p.label}</span>
                <span className={`ml-auto rounded-full px-2 py-0.5 text-[11px] leading-none ${loginStatus[p.key] ? 'bg-green-500/15 text-green-500' : 'bg-secondary text-muted-foreground'}`}>
                  {loginStatus[p.key] ? '● 已登录' : '○ 未登录'}
                </span>
              </div>
              <p className="text-xs text-muted-foreground mt-1.5">{p.desc}</p>
              <div className="mt-2.5 flex items-center gap-2">
                <span className="inline-flex items-center gap-1 rounded-md bg-primary px-2.5 py-1 text-xs font-medium text-primary-foreground opacity-90 group-hover:opacity-100">
                  {loginStatus[p.key] ? '开始投递' : '去登录'} →
                </span>
                <span className="text-[11px] text-muted-foreground">点击整卡进入配置页</span>
              </div>
            </Link>
          )
        })}
      </div>

      <div className="panel px-4 py-3">
        <div className="text-xs font-medium mb-2">使用流程</div>
        <ol className="grid grid-cols-1 sm:grid-cols-4 gap-2 text-xs text-muted-foreground">
          {['进入平台页', '扫码登录账号', '配置搜索条件', '开始自动投递'].map((s, i) => (
            <li key={s} className="flex items-center gap-2 rounded-md border border-border bg-secondary/40 px-2.5 py-2">
              <span className="flex h-5 w-5 shrink-0 items-center justify-center rounded-full bg-primary text-[11px] font-semibold text-primary-foreground">{i + 1}</span>
              {s}
            </li>
          ))}
        </ol>
      </div>
    </div>
  )
}
