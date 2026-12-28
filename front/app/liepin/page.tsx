'use client'

import { useState, useEffect } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { BiSave, BiSearch, BiMoney, BiFilter } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import AnalysisContent from '@/app/liepin/analysis/AnalysisContent'
import PageHeader from '@/app/components/PageHeader'
import { API_BASE } from '@/lib/api'
import LoginCard from '@/app/components/platform/LoginCard'
import DeliveryControlCard from '@/app/components/platform/DeliveryControlCard'
import StatsStrip from '@/app/components/platform/StatsStrip'

interface LiepinConfig {
  id?: number
  keywords?: string
  city?: string
  salaryCode?: string
  /** 薪资上限（K）：岗位薪资下限达到该值就不投递；0 表示不限制 */
  maxSalaryK?: number
  /** 是否跳过硕士及以上学历要求的岗位：1 跳过，0 正常投递 */
  skipMasterDegree?: number
}

interface LiepinOption {
  id: number
  type: string
  name: string
  code: string
}

interface LiepinOptions {
  city: LiepinOption[]
}

export default function LiepinPage() {
  const [config, setConfig] = useState<LiepinConfig>({
    keywords: '',
    city: '',
    salaryCode: '',
    maxSalaryK: 25,
    skipMasterDegree: 1,
  })
  const [options, setOptions] = useState<LiepinOptions>({
    city: [],
  })
  const [loading, setLoading] = useState(true)
  const [fetchError, setFetchError] = useState<string | null>(null)
  const [saveMessage, setSaveMessage] = useState<{ success: boolean; message: string } | null>(null)
  const [isCustomCity, setIsCustomCity] = useState(false) // 是否手动输入城市
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)

  useEffect(() => {
    fetchAllData()

    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return

    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              setIsLoggedIn(data.liepinLoggedIn || false)
            } catch {}
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              if (data.platform === 'liepin') setIsLoggedIn(data.isLoggedIn)
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => {
      client.close()
    }
  }, [])

  // 将数据库中的 JSON 数组字符串转换为逗号分隔的可读字符串
  const parseKeywordsFromDb = (raw?: string): string => {
    if (!raw) return ''
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr)) return arr.filter(Boolean).join(', ')
      } catch (e) {
        console.warn('解析关键词JSON失败，使用原值:', e)
      }
    }
    return t.replace(/，/g, ',')
  }

  // 将输入的逗号分隔字符串转换为 JSON 数组字符串保存到数据库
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
      const response = await fetch(`${API_BASE}/api/liepin/config`)
      if (!response.ok) throw new Error(`HTTP ${response.status}`)
      const data = await response.json()

      if (data.config) {
        const normalized = { ...data.config }
        normalized.keywords = parseKeywordsFromDb(data.config.keywords)
        setConfig(normalized)
        // 检查当前城市是否在选项列表中
        if (data.options?.city && data.config.city) {
          const cityExists = data.options.city.some((c: LiepinOption) => c.name === data.config.city || c.code === data.config.city)
          setIsCustomCity(!cityExists)
        }
      }
      if (data.options) {
        setOptions(data.options)
      }
    } catch (error) {
      console.error('Failed to fetch liepin data:', error)
      setFetchError(error instanceof Error ? error.message : '网络异常')
    } finally {
      setLoading(false)
    }
  }

  const handleSave = async () => {
    try {
      const payload = {
        ...config,
        keywords: serializeKeywordsForDb(config.keywords),
        // 输入框清空时传 0，避免后端选择性更新时保留旧值
        maxSalaryK: config.maxSalaryK ?? 0,
        skipMasterDegree: config.skipMasterDegree ?? 1,
      }
      const response = await fetch(`${API_BASE}/api/liepin/config`, {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(payload),
      })

      if (response.ok) {
        try {
          await fetch(`${API_BASE}/api/cookie/save?platform=liepin`, { method: 'POST' })
        } catch (e) {
          console.warn('保存 Cookie 失败（Liepin）:', e)
        }
        fetchAllData()
        setSaveMessage({ success: true, message: '保存成功，下次投递生效。' })
      } else {
        setSaveMessage({ success: false, message: '保存失败：后端返回异常状态。' })
      }
    } catch (error) {
      console.error('Failed to save config:', error)
      setSaveMessage({ success: false, message: '保存失败：网络或服务异常。' })
    }
  }

  if (loading) {
    return <div className="flex items-center justify-center h-screen text-sm text-muted-foreground">加载中...</div>
  }

  return (
    <div className="space-y-4">
      {fetchError && (
        <div className="flex flex-wrap items-center gap-2 rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700 dark:border-red-900 dark:bg-red-950/30 dark:text-red-300">
          <span>配置加载失败：{fetchError}</span>
          <button
            type="button"
            className="underline hover:no-underline"
            onClick={() => { setLoading(true); fetchAllData() }}
          >
            重试
          </button>
          <span className="text-xs opacity-80">（后端地址 {API_BASE}）</span>
        </div>
      )}
      <PageHeader
        title="猎聘"
        subtitle="配置求职参数、扫码登录后启动自动投递"
        actions={
          <Button onClick={handleSave} size="sm">
            <BiSave className="mr-1" /> 保存配置
          </Button>
        }
      />

      <StatsStrip platform="liepin" running={isDelivering} onRunningChange={setIsDelivering} />

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
        <LoginCard platform="liepin" label="猎聘" isLoggedIn={isLoggedIn} onStatusChange={setIsLoggedIn} />
        <DeliveryControlCard
          platform="liepin"
          label="猎聘"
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
              <CardDescription>设置职位搜索关键词和筛选条件。猎聘打招呼由平台自动发送，无需配置招呼语。</CardDescription>
            </CardHeader>
            <CardContent>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <div className="space-y-2">
                  <Label htmlFor="keywords">搜索关键词（逗号分隔）</Label>
                  <Input
                    id="keywords"
                    value={config.keywords || ''}
                    onChange={(e) => setConfig({ ...config, keywords: e.target.value })}
                    placeholder="例如：大模型, Python, Golang"
                  />
                </div>

                <div className="space-y-2">
                  <div className="flex items-center justify-between">
                    <Label htmlFor="city">工作城市</Label>
                    <button
                      type="button"
                      onClick={() => {
                        setIsCustomCity(!isCustomCity)
                        if (!isCustomCity) {
                          setConfig({ ...config, city: '' })
                        }
                      }}
                      className="text-xs text-primary hover:underline"
                    >
                      {isCustomCity ? '从列表选择' : '手动输入'}
                    </button>
                  </div>
                  {isCustomCity ? (
                    <Input
                      id="city"
                      value={config.city || ''}
                      onChange={(e) => setConfig({ ...config, city: e.target.value })}
                      placeholder="请输入城市码，例如：410"
                    />
                  ) : (
                    <Select
                      id="city"
                      value={config.city || ''}
                      onChange={(e) => setConfig({ ...config, city: e.target.value })}
                    >
                      <option value="">请选择城市</option>
                      {options.city.map((city) => (
                        <option key={city.id} value={city.name}>
                          {city.name}
                        </option>
                      ))}
                    </Select>
                  )}
                  <p className="text-xs text-muted-foreground">
                    {isCustomCity ? '手动输入城市码（例如：410代表北京）' : '从列表选择城市，或点击“手动输入”自定义'}
                  </p>
                </div>
              </div>
            </CardContent>
          </Card>

          <Card>
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiMoney className="text-primary" />
                薪资筛选
              </CardTitle>
              <CardDescription>设置期望薪资范围</CardDescription>
            </CardHeader>
            <CardContent>
              <div className="space-y-2 max-w-sm">
                <Label htmlFor="salaryCode">薪资范围</Label>
                <Input
                  id="salaryCode"
                  value={config.salaryCode || ''}
                  onChange={(e) => setConfig({ ...config, salaryCode: e.target.value })}
                  placeholder="例如：15$30"
                />
                <p className="text-xs text-muted-foreground">薪资范围码（例如：15$30表示15k-30k）</p>
              </div>
            </CardContent>
          </Card>

          <Card>
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiFilter className="text-primary" />
                投递过滤
              </CardTitle>
              <CardDescription>薪资过高或学历要求过高的岗位跳过，不自动打招呼</CardDescription>
            </CardHeader>
            <CardContent>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <div className="space-y-2">
                  <Label htmlFor="maxSalaryK">薪资上限（K）</Label>
                  <Input
                    id="maxSalaryK"
                    type="number"
                    min={0}
                    value={config.maxSalaryK ?? ''}
                    onChange={(e) =>
                      setConfig({
                        ...config,
                        maxSalaryK: e.target.value === '' ? 0 : Number(e.target.value),
                      })
                    }
                    placeholder="例如：25"
                  />
                  <p className="text-xs text-muted-foreground">
                    岗位薪资下限达到该值即跳过（25 表示 25K 起薪的岗位不投）；填 0 表示不限制
                  </p>
                </div>

                <div className="space-y-2">
                  <Label htmlFor="skipMasterDegree">硕士及以上学历要求</Label>
                  <Select
                    id="skipMasterDegree"
                    value={String(config.skipMasterDegree ?? 1)}
                    onChange={(e) => setConfig({ ...config, skipMasterDegree: Number(e.target.value) })}
                  >
                    <option value="1">跳过（不投递）</option>
                    <option value="0">正常投递</option>
                  </Select>
                  <p className="text-xs text-muted-foreground">
                    岗位要求硕士/博士/研究生时不自动打招呼
                  </p>
                </div>
              </div>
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
