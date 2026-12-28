'use client'

import { useState, useEffect } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { BiSave, BiSearch } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import AnalysisContent from '@/app/zhilian/analysis/AnalysisContent'
import PageHeader from '@/app/components/PageHeader'
import { API_BASE } from '@/lib/api'
import LoginCard from '@/app/components/platform/LoginCard'
import DeliveryControlCard from '@/app/components/platform/DeliveryControlCard'
import StatsStrip from '@/app/components/platform/StatsStrip'

interface ZhilianConfig {
  id?: number
  keywords?: string
  cityCode?: string
  salary?: string
}

interface Option { name: string; code: string }
interface ZhilianOptions { city: Option[] }

export default function ZhilianPage() {
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)
  const [saveMessage, setSaveMessage] = useState<{ success: boolean; message: string } | null>(null)

  const [config, setConfig] = useState<ZhilianConfig>({ keywords: '', cityCode: '', salary: '' })
  const [options, setOptions] = useState<ZhilianOptions>({ city: [] })
  const [loadingConfig, setLoadingConfig] = useState(true)
  const [fetchError, setFetchError] = useState<string | null>(null)

  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return

    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              setIsLoggedIn(data.zhilianLoggedIn || false)
            } catch {}
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              if (data.platform === 'zhilian') setIsLoggedIn(data.isLoggedIn)
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => client.close()
  }, [])

  const parseKeywordsFromDb = (raw?: string): string => {
    if (!raw) return ''
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr)) return arr.filter(Boolean).join(', ')
      } catch (e) {
        console.warn('[智联] 解析关键词JSON失败，使用原值:', e)
      }
    }
    return t.replace(/，/g, ',')
  }

  const serializeKeywordsForDb = (display?: string): string => {
    const raw = (display || '').trim()
    if (!raw) return '[]'
    const norm = raw.replace(/，/g, ',')
    const tokens = norm
      .split(',')
      .map((s) => s.trim())
      .filter((s) => s.length > 0)
    return JSON.stringify(tokens)
  }

  const fetchAllData = async () => {
    try {
      setFetchError(null)
      const res = await fetch(`${API_BASE}/api/zhilian/config`)
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (data.config) {
        const normalized = { ...data.config }
        normalized.keywords = parseKeywordsFromDb(data.config.keywords)
        setConfig(normalized)
      }
      if (data.options) setOptions(data.options)
    } catch (e) {
      console.error('[智联] 获取配置失败:', e)
      setFetchError(e instanceof Error ? e.message : '网络异常')
    } finally {
      setLoadingConfig(false)
    }
  }

  useEffect(() => { fetchAllData() }, [])

  const handleSaveConfig = async () => {
    try {
      const payload = { ...config, keywords: serializeKeywordsForDb(config.keywords) }
      const response = await fetch(`${API_BASE}/api/zhilian/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (response.ok) {
        try { await fetch(`${API_BASE}/api/cookie/save?platform=zhilian`, { method: 'POST' }) } catch {}
        await fetchAllData()
        setSaveMessage({ success: true, message: '保存成功，下次投递生效。' })
      } else {
        setSaveMessage({ success: false, message: '保存失败：后端返回异常状态。' })
      }
    } catch (error) {
      console.error('[智联] 保存配置失败:', error)
      setSaveMessage({ success: false, message: '保存失败：网络或服务异常。' })
    }
  }

  return (
    <div className="space-y-4">
      {fetchError && (
        <div className="flex flex-wrap items-center gap-2 rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700 dark:border-red-900 dark:bg-red-950/30 dark:text-red-300">
          <span>配置加载失败：{fetchError}</span>
          <button
            type="button"
            className="underline hover:no-underline"
            onClick={() => { setLoadingConfig(true); fetchAllData() }}
          >
            重试
          </button>
          <span className="text-xs opacity-80">（后端地址 {API_BASE}）</span>
        </div>
      )}
      <PageHeader
        title="智联招聘"
        subtitle="配置求职参数、扫码登录后启动自动投递"
        actions={
          <Button onClick={handleSaveConfig} size="sm">
            <BiSave className="mr-1" /> 保存配置
          </Button>
        }
      />

      <StatsStrip platform="zhilian" running={isDelivering} onRunningChange={setIsDelivering} />

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
        <LoginCard platform="zhilian" label="智联招聘" isLoggedIn={isLoggedIn} onStatusChange={setIsLoggedIn} />
        <DeliveryControlCard
          platform="zhilian"
          label="智联招聘"
          isLoggedIn={isLoggedIn}
          running={isDelivering}
          onRunningChange={setIsDelivering}
        />
      </div>

      {saveMessage && (
        <p className={`text-xs ${saveMessage.success ? 'text-green-700' : 'text-red-600'}`}>{saveMessage.message}</p>
      )}

      <Tabs defaultValue="config" className="w-full">
        <TabsList className="grid w-full grid-cols-2">
          <TabsTrigger value="config">平台配置</TabsTrigger>
          <TabsTrigger value="analytics">投递分析</TabsTrigger>
        </TabsList>

        <TabsContent value="config" className="space-y-4 mt-4">
          <Card>
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiSearch className="text-primary" />
                搜索配置
              </CardTitle>
              <CardDescription>智联招聘由平台直接投递简历，无需配置打招呼语。</CardDescription>
            </CardHeader>
            <CardContent>
              {loadingConfig ? (
                <p className="text-sm text-muted-foreground">配置加载中...</p>
              ) : (
                <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                  <div className="space-y-2">
                    <Label>搜索关键词（逗号分隔）</Label>
                    <Input
                      placeholder="如：Java, 后端, Spring"
                      value={config.keywords || ''}
                      onChange={(e) => setConfig((c) => ({ ...c, keywords: e.target.value }))}
                    />
                  </div>
                  <div className="space-y-2">
                    <Label>城市</Label>
                    <Select
                      value={config.cityCode || ''}
                      onChange={(e) => setConfig((c) => ({ ...c, cityCode: e.target.value }))}
                      placeholder="请选择城市"
                    >
                      <option value="">请选择城市</option>
                      {options.city.map((o) => (
                        <option key={o.code} value={o.code}>{o.name}</option>
                      ))}
                    </Select>
                  </div>
                  <div className="space-y-2">
                    <Label>薪资范围（最低和最高工资，用逗号分割）</Label>
                    <Input
                      placeholder="如：12000, 20000 或 不限"
                      value={config.salary || ''}
                      onChange={(e) => setConfig((c) => ({ ...c, salary: e.target.value }))}
                    />
                  </div>
                </div>
              )}
            </CardContent>
          </Card>
        </TabsContent>

        <TabsContent value="analytics" className="space-y-4 mt-4">
          <AnalysisContent />
        </TabsContent>
      </Tabs>
    </div>
  )
}
