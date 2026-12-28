'use client'

import { useState, useEffect } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { BiSave, BiFilter } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import PageHeader from '@/app/components/PageHeader'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import AnalysisContent from '@/app/51job/analysis/AnalysisContent'
import { API_BASE } from '@/lib/api'
import LoginCard from '@/app/components/platform/LoginCard'
import DeliveryControlCard from '@/app/components/platform/DeliveryControlCard'
import LogCard from '@/app/components/platform/LogCard'
import StatsStrip from '@/app/components/platform/StatsStrip'
import { useDeliveryLog } from '@/lib/useDeliveryLog'

interface Job51Config {
  id?: number
  keywords?: string
  jobArea?: string
  salary?: string // 存储JSON数组字符串，如 ["03","04","05"]
  /** 薪资上限（K）：岗位薪资下限达到该值就不投递；0 表示不限制 */
  maxSalaryK?: number
  /** 是否跳过硕士及以上学历要求的岗位：1 跳过，0 正常投递 */
  skipMasterDegree?: number
}

interface Job51Option { name: string; code: string }
interface Job51Options { jobArea: Job51Option[]; salary: Job51Option[] }

// 薪资选择状态（用于多选）
const MAX_SALARY_SELECTIONS = 5

export default function Job51Page() {
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)
  const [saveMessage, setSaveMessage] = useState<{ success: boolean; message: string } | null>(null)

  const [config, setConfig] = useState<Job51Config>({
    keywords: '',
    jobArea: '',
    salary: '',
    maxSalaryK: 25,
    skipMasterDegree: 1,
  })
  const [options, setOptions] = useState<Job51Options>({ jobArea: [], salary: [] })
  const [loadingConfig, setLoadingConfig] = useState(true)
  const [fetchError, setFetchError] = useState<string | null>(null)
  const [isCustomArea, setIsCustomArea] = useState(false)
  // 薪资多选状态：存储选中的code数组
  const [selectedSalaries, setSelectedSalaries] = useState<string[]>([])
  // 薪资下拉面板开关状态
  const [salaryDropdownOpen, setSalaryDropdownOpen] = useState(false)
  const deliveryLog = useDeliveryLog('/api/51job/stream')

  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return

    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              setIsLoggedIn(data.job51LoggedIn || false)
            } catch {}
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              if (data.platform === '51job') setIsLoggedIn(data.isLoggedIn)
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => client.close()
  }, [])

  // 点击外部关闭薪资下拉面板
  useEffect(() => {
    const handleClickOutside = (event: MouseEvent) => {
      const target = event.target as HTMLElement
      if (!target.closest('.salary-dropdown-container')) {
        setSalaryDropdownOpen(false)
      }
    }

    if (salaryDropdownOpen) {
      document.addEventListener('mousedown', handleClickOutside)
    }

    return () => {
      document.removeEventListener('mousedown', handleClickOutside)
    }
  }, [salaryDropdownOpen])

  // 解析/序列化关键词
  const parseKeywordsFromDb = (raw?: string): string => {
    if (!raw) return ''
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr)) return arr.filter(Boolean).join(', ')
      } catch (e) {
        console.warn('[51job] 解析关键词JSON失败，使用原值:', e)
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

  // 解析后端存储的列表字符串，返回第一个元素（用于单选）
  const parseSingleTokenFromDb = (raw?: string): string => {
    if (!raw) return ''
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr) && arr.length > 0) {
          return String(arr[0] ?? '').trim()
        }
      } catch (_) {
        // ignore, fall through
      }
    }
    const parts = t.replace(/，/g, ',').split(',').map((s) => s.trim()).filter(Boolean)
    return parts[0] || ''
  }

  // 解析后端存储的薪资列表（多选）
  const parseMultiTokensFromDb = (raw?: string): string[] => {
    if (!raw) return []
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr)) {
          return arr.map(v => String(v ?? '').trim()).filter(Boolean)
        }
      } catch (_) {
        // ignore, fall through
      }
    }
    return t.replace(/，/g, ',').split(',').map((s) => s.trim()).filter(Boolean)
  }

  const fetchAllData = async () => {
    try {
      setFetchError(null)
      const res = await fetch(`${API_BASE}/api/51job/config`)
      if (!res.ok) {
        console.warn(`[51job] 获取配置失败: ${res.status}`)
        setFetchError(`HTTP ${res.status}`)
        setConfig({ keywords: '', jobArea: '', salary: '' })
        setOptions({ jobArea: [], salary: [] })
        return
      }
      const data = await res.json()
      if (data.config || data.options) {
        const opts: Job51Options = data.options || { jobArea: [], salary: [] }
        const conf: Job51Config = data.config || { keywords: '', jobArea: '', salary: '' }

        const normalizedKeywords = parseKeywordsFromDb(conf.keywords)
        const rawArea = parseSingleTokenFromDb(conf.jobArea)
        const rawSalaries = parseMultiTokensFromDb(conf.salary)

        const areaList = opts.jobArea || []
        const salaryList = opts.salary || []

        const matchArea = areaList.find((o) => o.code === rawArea || o.name === rawArea)

        const salaryCodes = rawSalaries
          .map(raw => {
            const match = salaryList.find(o => o.code === raw || o.name === raw)
            return match?.code || raw
          })
          .filter(Boolean)
          .slice(0, MAX_SALARY_SELECTIONS)

        const areaCode = matchArea?.code || (areaList.find((o) => o.name === '不限')?.code || areaList.find((o) => o.code === '0')?.code || '')

        setOptions(opts)
        setConfig({ ...conf, keywords: normalizedKeywords, jobArea: areaCode, salary: JSON.stringify(salaryCodes) })
        setSelectedSalaries(salaryCodes)
        setIsCustomArea(false)
      }
    } catch (e) {
      console.warn('[51job] 获取配置异常（可能后端未启动）:', e)
      setFetchError(e instanceof Error ? e.message : '网络异常')
    } finally {
      setLoadingConfig(false)
    }
  }

  useEffect(() => {
    fetchAllData()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const handleSaveConfig = async () => {
    try {
      // 将 jobArea / salary 统一为“中文名”的括号列表字符串，满足后端保存中文的要求
      const toBracketListString = (v?: string, type?: 'jobArea' | 'salary') => {
        const t = (v || '').trim()
        if (!t) return '[]'
        if (type === 'jobArea') {
          const match = (options.jobArea || []).find((o) => o.code === t || o.name === t)
          const name = match?.name || t
          return `["${name.replace(/"/g, '\\"')}"]`
        }
        if (type === 'salary') {
          const names = selectedSalaries
            .map(code => {
              const match = (options.salary || []).find(o => o.code === code)
              return match?.name || ''
            })
            .filter(Boolean)
          return names.length > 0 ? JSON.stringify(names) : '[]'
        }
        return `["${t.replace(/"/g, '\\"')}"]`
      }
      const payload = {
        ...config,
        keywords: serializeKeywordsForDb(config.keywords),
        jobArea: toBracketListString(config.jobArea, 'jobArea'),
        salary: toBracketListString(config.salary, 'salary'),
        // 输入框清空时传 0，避免后端选择性更新时保留旧值
        maxSalaryK: config.maxSalaryK ?? 0,
        skipMasterDegree: config.skipMasterDegree ?? 1,
      }
      const response = await fetch(`${API_BASE}/api/51job/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (response.ok) {
        try {
          await fetch(`${API_BASE}/api/cookie/save?platform=51job`, { method: 'POST' })
        } catch (e) {
          console.warn('[51job] 保存 Cookie 失败:', e)
        }
        await fetchAllData()
        setSaveMessage({ success: true, message: '保存成功，下次投递生效。' })
      } else {
        setSaveMessage({ success: false, message: '保存失败：后端返回异常状态。' })
      }
    } catch (error) {
      console.error('[51job] 保存配置失败:', error)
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
        title="51job"
        subtitle="配置求职参数、扫码登录后启动自动投递"
        actions={
          <Button onClick={handleSaveConfig} size="sm">
            <BiSave className="mr-1" /> 保存配置
          </Button>
        }
      />

      <StatsStrip platform="51job" running={isDelivering} onRunningChange={setIsDelivering} />

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
        <LoginCard platform="51job" label="51job" isLoggedIn={isLoggedIn} onStatusChange={setIsLoggedIn} />
        <DeliveryControlCard
          platform="51job"
          label="51job"
          isLoggedIn={isLoggedIn}
          running={isDelivering}
          onRunningChange={setIsDelivering}
        />
      </div>

      <LogCard entries={deliveryLog.entries} connected={deliveryLog.connected} onClear={deliveryLog.clear} />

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
              <CardTitle>配置参数</CardTitle>
              <CardDescription>51job 由平台直接投递简历，无需配置打招呼语。</CardDescription>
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
                    <div className="flex items-center justify-between">
                      <Label>城市区域</Label>
                      <button
                        type="button"
                        onClick={() => {
                          setIsCustomArea(!isCustomArea)
                          if (!isCustomArea) setConfig((c) => ({ ...c, jobArea: '' }))
                        }}
                        className="text-xs text-primary hover:underline"
                      >
                        {isCustomArea ? '从列表选择' : '手动输入'}
                      </button>
                    </div>
                    {isCustomArea ? (
                      <Input
                        placeholder="请输入城市码，例如：410"
                        value={config.jobArea || ''}
                        onChange={(e) => setConfig((c) => ({ ...c, jobArea: e.target.value }))}
                      />
                    ) : (
                      <Select
                        value={config.jobArea || ''}
                        onChange={(e) => setConfig((c) => ({ ...c, jobArea: e.target.value }))}
                        placeholder="请选择城市"
                      >
                        <option value="">请选择城市</option>
                        {options.jobArea.map((o) => (
                          <option key={o.code} value={o.code}>{o.name}</option>
                        ))}
                      </Select>
                    )}
                    <p className="text-xs text-muted-foreground">
                      {isCustomArea ? '手动输入城市码（例如：410代表北京）' : '从列表选择城市，或点击“手动输入”自定义'}
                    </p>
                  </div>
                  <div className="space-y-2">
                    <Label>薪资范围（最多选择5个）</Label>
                    <div className="relative salary-dropdown-container">
                      <div
                        className="flex h-9 w-full rounded-md px-3 py-2 text-sm border border-input bg-background cursor-pointer hover:bg-secondary"
                        onClick={() => setSalaryDropdownOpen(!salaryDropdownOpen)}
                      >
                        <span className="truncate text-sm">
                          {selectedSalaries.length > 0
                            ? selectedSalaries
                                .map((code) => options.salary.find((o) => o.code === code)?.name)
                                .filter(Boolean)
                                .join(', ')
                            : '请选择薪资范围'}
                        </span>
                      </div>
                      {salaryDropdownOpen && (
                        <div className="dropdown-panel" style={{ position: 'absolute', marginTop: '4px', width: '100%' }}>
                          <ul className="py-1">
                            {options.salary.map((o) => {
                              const isSelected = selectedSalaries.includes(o.code)
                              const canSelect = selectedSalaries.length < MAX_SALARY_SELECTIONS || isSelected
                              return (
                                <li
                                  key={o.code}
                                  className={`flex items-center gap-3 px-3 py-1.5 cursor-pointer text-sm ${
                                    !canSelect ? 'opacity-50 cursor-not-allowed' : 'hover:bg-secondary'
                                  } ${isSelected ? 'bg-secondary' : ''}`}
                                  onClick={() => {
                                    if (!canSelect) return
                                    let newSalaries: string[]
                                    if (isSelected) {
                                      newSalaries = selectedSalaries.filter((code) => code !== o.code)
                                    } else {
                                      if (selectedSalaries.length < MAX_SALARY_SELECTIONS) {
                                        newSalaries = [...selectedSalaries, o.code]
                                      } else {
                                        return
                                      }
                                    }
                                    setSelectedSalaries(newSalaries)
                                    setConfig((c) => ({ ...c, salary: JSON.stringify(newSalaries) }))
                                  }}
                                >
                                  <span
                                    className={`inline-flex h-4 w-4 items-center justify-center rounded border border-input ${
                                      isSelected ? 'bg-primary border-primary' : 'bg-background'
                                    }`}
                                  >
                                    {isSelected && (
                                      <svg className="w-3 h-3 text-white" fill="none" viewBox="0 0 24 24" stroke="currentColor">
                                        <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={3} d="M5 13l4 4L19 7" />
                                      </svg>
                                    )}
                                  </span>
                                  <span className="truncate">{o.name}</span>
                                </li>
                              )
                            })}
                          </ul>
                        </div>
                      )}
                    </div>
                    <p className="text-xs text-muted-foreground">
                      已选择 {selectedSalaries.length}/{MAX_SALARY_SELECTIONS} 个薪资范围
                    </p>
                  </div>
                </div>
              )}
            </CardContent>
          </Card>

          <Card>
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiFilter className="text-primary" />
                投递过滤
              </CardTitle>
              <CardDescription>薪资过高或学历要求过高的岗位跳过，不自动投递</CardDescription>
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
                      setConfig((c) => ({
                        ...c,
                        maxSalaryK: e.target.value === '' ? 0 : Number(e.target.value),
                      }))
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
                    onChange={(e) =>
                      setConfig((c) => ({ ...c, skipMasterDegree: Number(e.target.value) }))
                    }
                  >
                    <option value="1">跳过（不投递）</option>
                    <option value="0">正常投递</option>
                  </Select>
                  <p className="text-xs text-muted-foreground">
                    岗位要求硕士/博士/研究生时不自动投递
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
