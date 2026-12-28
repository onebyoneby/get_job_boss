"use client"

import { useEffect, useMemo, useRef, useState } from "react"
import { createPortal } from "react-dom"
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Select } from "@/components/ui/select"
import { Label } from "@/components/ui/label"
import PageHeader from "@/app/components/PageHeader"
import Link from "next/link"
import { BiRefresh, BiDownload, BiBarChart, BiLineChart, BiPieChart, BiBriefcase, BiShow, BiSend, BiLinkExternal, BiX, BiTime, BiBlock } from "react-icons/bi"

type NameValue = { name: string; value: number }
type BucketValue = { bucket: string; value: number }

type StatsResponse = {
  kpi: {
    total: number
    delivered: number
    pending: number
    filtered: number
    failed: number
    avgMonthlyK?: number | null
  }
  charts: {
    byStatus: NameValue[]
    byCity: NameValue[]
    byIndustry: NameValue[]
    byCompany: NameValue[]
    byExperience: NameValue[]
    byDegree: NameValue[]
    salaryBuckets: BucketValue[]
    dailyTrend: NameValue[]
    hrActivity: NameValue[]
  }
}

type BossJob = {
  id: number
  encryptId?: string
  encryptUserId?: string
  companyName?: string
  jobName?: string
  salary?: string
  location?: string
  experience?: string
  degree?: string
  hrName?: string
  hrPosition?: string
  hrActiveStatus?: string
  deliveryStatus?: string
  jobUrl?: string
  recruitmentStatus?: string
  keyword?: string
  direction?: string | null
  companyAddress?: string
  industry?: string
  introduce?: string
  financingStage?: string
  companyScale?: string
  jobDescription?: string
  createdAt?: string
  updatedAt?: string
}

type PagedResult = {
  items: BossJob[]
  total: number
  page: number
  size: number
}

import { API_BASE } from "@/lib/api"
// 通用分类颜色（用于柱状/饼状图每个分类不同颜色）
const CATEGORY_COLORS = [
  "#3b82f6",
  "#10b981",
  "#f59e0b",
  "#ef4444",
  "#6366f1",
  "#22c55e",
  "#fb7185",
  "#a78bfa",
  "#f97316",
  "#06b6d4",
  "#4ade80",
  "#2dd4bf",
  "#f472b6",
  "#64748b",
]

function ChartCanvas({
  type,
  labels,
  data,
  title,
  color = "#3b82f6",
  colors,
}: {
  type: "pie" | "bar" | "line"
  labels: string[]
  data: number[]
  title?: string
  color?: string
  colors?: string[]
}) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null)
  const chartRef = useRef<any | null>(null)
  // 颜色统一使用纯色（不透明）
  const toSolid = (hex: string) => hex

  async function ensureChart(): Promise<any> {
    if (typeof window !== "undefined" && (window as any).Chart) return (window as any).Chart
    return new Promise((resolve, reject) => {
      const existing = document.querySelector("script[data-chartjs-cdn='true']") as HTMLScriptElement | null
      if (existing) {
        existing.addEventListener("load", () => resolve((window as any).Chart))
        existing.addEventListener("error", () => reject(new Error("Chart.js CDN load error")))
        return
      }
      const script = document.createElement("script")
      script.src = "https://cdn.jsdelivr.net/npm/chart.js@4.4.4/dist/chart.umd.min.js"
      script.async = true
      script.setAttribute("data-chartjs-cdn", "true")
      script.addEventListener("load", () => resolve((window as any).Chart))
      script.addEventListener("error", () => reject(new Error("Chart.js CDN load error")))
      document.head.appendChild(script)
    })
  }

  useEffect(() => {
    const ctx = canvasRef.current?.getContext("2d")
    if (!ctx) return

    // 销毁旧图表
    if (chartRef.current) {
      chartRef.current.destroy()
      chartRef.current = null
    }

    let cancelled = false

    const pieColorsBase = [
      "#3b82f6",
      "#10b981",
      "#f59e0b",
      "#ef4444",
      "#6366f1",
      "#22c55e",
      "#fb7185",
      "#a78bfa",
      "#f97316",
      "#06b6d4",
    ]

    const backgroundColor = (() => {
      if (type === "pie") {
        const arr = (colors && colors.length ? colors : pieColorsBase).slice(0, labels.length)
        return arr
      }
      if (type === "bar" && colors && colors.length) {
        // 柱状图每个分类使用纯色
        return colors.slice(0, data.length).map((c) => toSolid(c))
      }
      // 折线图/默认均使用纯色
      return toSolid(color ?? "#3b82f6")
    })()

    const borderColor = (() => {
      if (type === "pie") {
        // 饼图无需边框或统一边框
        return undefined
      }
      if (type === "bar" && colors && colors.length) {
        return colors.slice(0, data.length)
      }
      return color
    })()

    const dataset: any = {
      label: title || "",
      data,
      backgroundColor,
      borderColor,
    }

    // 线形图不使用区域填充，点与线均为纯色
    if (type === "line") {
      dataset.fill = false
      dataset.pointBackgroundColor = toSolid(color)
      dataset.pointBorderColor = toSolid(color)
    }

    ;(async () => {
      try {
        const Chart = await ensureChart()
        // 检查组件是否已卸载
        if (cancelled) return

        chartRef.current = new Chart(ctx, {
          type,
          data: {
            labels,
            datasets: [dataset],
          },
          options: {
            responsive: true,
            maintainAspectRatio: false,
            plugins: {
              legend: { display: type === "pie" },
              title: { display: !!title, text: title },
            },
            scales: type !== "pie" ? { x: { ticks: { autoSkip: true } }, y: { beginAtZero: true } } : undefined,
          },
        })
      } catch (error) {
        console.error("Failed to create chart:", error)
      }
    })()

    return () => {
      cancelled = true
      if (chartRef.current) {
        chartRef.current.destroy()
        chartRef.current = null
      }
    }
  }, [type, labels, data, title, color, colors])

  return <canvas ref={canvasRef} className="w-full h-64" />
}

export default function AnalysisContent({ showHeader = false }: { showHeader?: boolean }) {
  const [stats, setStats] = useState<StatsResponse | null>(null)
  const [loadingStats, setLoadingStats] = useState(true)

  const [items, setItems] = useState<BossJob[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [size, setSize] = useState(20)
  // 分页输入（页码与每页条数），便于自定义跳转与控制
  const [inputPage, setInputPage] = useState<number | string>(1)
  const [inputSize, setInputSize] = useState<number | string>(20)

  const [statuses, setStatuses] = useState<string[]>([]) // 默认不勾选任何状态
  const [location, setLocation] = useState<string>("")
  const [experience, setExperience] = useState<string>("")
  const [degree, setDegree] = useState<string>("")
  const [minK, setMinK] = useState<string>("")
  const [maxK, setMaxK] = useState<string>("")
  const [keyword, setKeyword] = useState<string>("")
  // 岗位方向筛选：AI应用 / AI开发 / Python及相关技术 / 全栈开发 / 小程序开发 / 未分类
  const [direction, setDirection] = useState<string>("")
  const DIRECTION_OPTIONS = ["AI应用", "AI开发", "Python及相关技术", "全栈开发", "小程序开发", "开发"]
  const [loadingList, setLoadingList] = useState(false)
  const [listError, setListError] = useState<string | null>(null)
  const [reloading, setReloading] = useState(false)
  const [exporting, setExporting] = useState(false)
  const [filterHeadhunter, setFilterHeadhunter] = useState<boolean>(false)
  // 排序：created_desc（默认）/ salary_desc / salary_asc / created_asc
  const [sortBy, setSortBy] = useState<string>("created_desc")
  // 正在拉黑的岗位 id，用于按钮禁用与提示
  const [blockingId, setBlockingId] = useState<number | null>(null)

  // 二级弹窗：岗位详情
  const [detailJob, setDetailJob] = useState<BossJob | null>(null)
  // 打开来源：点公司名时自动滚到“公司信息”区
  const [detailFocus, setDetailFocus] = useState<"job" | "company">("job")
  const companySectionRef = useRef<HTMLElement>(null)
  const scrolledJobRef = useRef<number | null>(null)
  // 投递弹窗
  const [deliverJob, setDeliverJob] = useState<BossJob | null>(null)
  const [delivering, setDelivering] = useState(false)
  const [updatingStatus, setUpdatingStatus] = useState(false)
  const [deliverResult, setDeliverResult] = useState<{ success: boolean; text: string } | null>(null)

  // 抓取新岗位：重新检索 Boss 列表，只插入未存在的岗位
  const [refreshingJobs, setRefreshingJobs] = useState(false)
  const [refreshJobsResult, setRefreshJobsResult] = useState<{ success: boolean; text: string } | null>(null)

  // 查看全文弹窗
  const [showTextDialog, setShowTextDialog] = useState(false)
  const [textDialogTitle, setTextDialogTitle] = useState<string>("")
  const [textDialogContent, setTextDialogContent] = useState<string>("")
  const textAreaRef = useRef<HTMLTextAreaElement | null>(null)

  const openTextDialog = (title: string, content?: string) => {
    setTextDialogTitle(title)
    setTextDialogContent(content || "")
    setShowTextDialog(true)
  }

  const selectDialogText = () => {
    const el = textAreaRef.current
    if (el) el.select()
  }

  const copyDialogText = async () => {
    try {
      await navigator.clipboard.writeText(textDialogContent || "")
      alert("已复制到剪贴板")
    } catch (e) {
      try {
        const ta = document.createElement("textarea")
        ta.value = textDialogContent || ""
        document.body.appendChild(ta)
        ta.select()
        document.execCommand("copy")
        document.body.removeChild(ta)
        alert("已复制到剪贴板")
      } catch (e2) {
        alert("复制失败，请手动选中复制")
      }
    }
  }

  const statusOptions = ["未投递", "已投递", "已过滤", "投递失败"]

  useEffect(() => {
    // 初次加载统计（应用当前筛选条件）
    loadStats()
  }, [])

  // 当实际页码/每页条数变化时，同步到输入框
  useEffect(() => {
    setInputPage(page)
  }, [page])
  useEffect(() => {
    setInputSize(size)
  }, [size])

  // 勾选“过滤猎头岗位”后自动刷新列表（从第1页开始）
  useEffect(() => {
    loadList(1, size)
    loadStats()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [filterHeadhunter])

  // 完整时间（YYYY-MM-DD HH:mm），用于展示创建/更新时间
  const formatDateTime = (s?: string) => {
    if (!s) return "-"
    const d = new Date(s)
    if (isNaN(d.getTime())) return s.slice(0, 16).replace("T", " ")
    const p = (n: number) => String(n).padStart(2, "0")
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
  }

  const loadList = async (toPage = page, toSize = size) => {
    const params = new URLSearchParams()
    if (statuses.length) params.set("statuses", statuses.join(","))
    if (location) params.set("location", location)
    if (experience) params.set("experience", experience)
    if (degree) params.set("degree", degree)
    if (minK) params.set("minK", String(Number(minK)))
    if (maxK) params.set("maxK", String(Number(maxK)))
    if (keyword) params.set("keyword", keyword)
    if (direction) params.set("direction", direction)
    if (filterHeadhunter) params.set("filterHeadhunter", "true")
    params.set("sortBy", sortBy)
    params.set("page", String(toPage))
    params.set("size", String(toSize))

    // 超时保护：请求挂起时不再无限 loading，而是给出明确错误
    const controller = new AbortController()
    const timer = setTimeout(() => controller.abort(), 20000)
    try {
      setLoadingList(true)
      setListError(null)
      const res = await fetch(`${API_BASE}/api/boss/list?${params.toString()}`, { signal: controller.signal })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data: PagedResult = await res.json()
      // 前端兜底过滤猎头（避免后端未更新导致的显示异常）
      const filteredItems = (data.items || []).filter(it => {
        if (!filterHeadhunter) return true
        const hp = (it.hrPosition || "").toLowerCase()
        return !(hp.includes("猎头") || hp.includes("獵頭"))
      })
      setItems(filteredItems)
      setTotal(data.total || 0)
      setPage(data.page || toPage)
      setSize(data.size || toSize)
    } catch (e) {
      const message = e instanceof DOMException && e.name === "AbortError"
        ? "请求超时（20 秒）"
        : e instanceof Error ? e.message : "网络异常"
      console.error("fetch list failed", e)
      setListError(message)
      setItems([])
      setTotal(0)
    } finally {
      clearTimeout(timer)
      setLoadingList(false)
    }
  }

  // 统计图加载：与列表共享相同筛选条件
  const loadStats = async () => {
    const params = new URLSearchParams()
    if (statuses.length) params.set("statuses", statuses.join(","))
    if (location) params.set("location", location)
    if (experience) params.set("experience", experience)
    if (degree) params.set("degree", degree)
    if (minK) params.set("minK", String(Number(minK)))
    if (maxK) params.set("maxK", String(Number(maxK)))
    if (keyword) params.set("keyword", keyword)
    if (filterHeadhunter) params.set("filterHeadhunter", "true")

    try {
      setLoadingStats(true)
      const res = await fetch(`${API_BASE}/api/boss/stats?${params.toString()}`)
      const data: StatsResponse = await res.json()
      setStats(data)
    } catch (e) {
      console.error("fetch stats failed", e)
    } finally {
      setLoadingStats(false)
    }
  }

  useEffect(() => {
    loadList(1, size)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sortBy])

  const onReload = async () => {
    try {
      setReloading(true)
      const res = await fetch(`${API_BASE}/api/boss/reload`)
      const data = await res.json()
      console.log("reload", data)
      await loadList(1, size)
      await loadStats()
    } catch (e) {
      console.error("reload failed", e)
    } finally {
      setReloading(false)
    }
  }

  const exportCSV = async () => {
    try {
      setExporting(true)
      // 组装当前筛选条件
      const baseParams = new URLSearchParams()
      if (statuses.length) baseParams.set("statuses", statuses.join(","))
      if (location) baseParams.set("location", location)
      if (experience) baseParams.set("experience", experience)
      if (degree) baseParams.set("degree", degree)
      if (minK) baseParams.set("minK", String(Number(minK)))
      if (maxK) baseParams.set("maxK", String(Number(maxK)))
      if (direction) baseParams.set("direction", direction)
      if (keyword) baseParams.set("keyword", keyword)
      if (filterHeadhunter) baseParams.set("filterHeadhunter", "true")
      baseParams.set("sortBy", sortBy)

      // 分页抓取，直到获取全部数据
      const pageSize = 1000
      let currentPage = 1
      let all: BossJob[] = []
      let totalCount = 0

      while (true) {
        const params = new URLSearchParams(baseParams)
        params.set("page", String(currentPage))
        params.set("size", String(pageSize))
        const res = await fetch(`${API_BASE}/api/boss/list?${params.toString()}`)
        const data: PagedResult = await res.json()
        let chunk = data.items || []
        // 导出也做兜底过滤，确保CSV不含猎头岗位
        if (filterHeadhunter) {
          chunk = chunk.filter(it => {
            const hp = (it.hrPosition || "").toLowerCase()
            return !(hp.includes("猎头") || hp.includes("獵頭"))
          })
        }
        if (currentPage === 1) totalCount = data.total || chunk.length
        all = all.concat(chunk)
        if (all.length >= totalCount || chunk.length === 0) break
        currentPage += 1
      }

      const header = [
        "公司名称",
        "岗位名称",
        "薪资",
        "工作地点",
        "经验",
        "学历",
        "HR",
        "投递状态",
        "链接",
        "创建时间",
      ]
      const rows = all.map((it) => [
        it.companyName || "",
        it.jobName || "",
        it.salary || "",
        it.location || "",
        it.experience || "",
        it.degree || "",
        it.hrName || "",
        it.deliveryStatus || "",
        it.jobUrl || "",
        it.createdAt ? formatDateTime(it.createdAt) : "",
      ])
      const csv = [header, ...rows]
        .map((r) => r.map(csvCell).join(","))
        .join("\n")
      const blob = new Blob([csv], { type: "text/csv;charset=utf-8;" })
      const url = URL.createObjectURL(blob)
      const a = document.createElement("a")
      a.href = url
      a.download = `boss_jobs_${new Date().toISOString().slice(0, 10)}.csv`
      a.click()
      URL.revokeObjectURL(url)
    } catch (e) {
      console.error("export CSV failed", e)
      alert("导出失败，请稍后重试")
    } finally {
      setExporting(false)
    }
  }

  // 弹窗打开时锁定背景滚动，Esc 关闭最上层弹窗
  useEffect(() => {
    if (!detailJob && !deliverJob) return
    const previousOverflow = document.body.style.overflow
    document.body.style.overflow = "hidden"
    const handleEscape = (event: KeyboardEvent) => {
      if (event.key !== "Escape") return
      // 全文框在最上层，优先关闭，避免一次 Esc 把底层详情弹窗也关掉
      if (showTextDialog) {
        setShowTextDialog(false)
        return
      }
      if (deliverJob) setDeliverJob(null)
      else setDetailJob(null)
    }
    document.addEventListener("keydown", handleEscape)
    return () => {
      document.body.style.overflow = previousOverflow
      document.removeEventListener("keydown", handleEscape)
    }
  }, [detailJob, deliverJob, showTextDialog])

  // 详情弹窗中把 JD 拆成“工作内容 / 岗位要求”两段（Boss 的 JD 通常以“任职要求”分界）
  const detailJdParts = useMemo(
    () => splitJdSections(detailJob?.jobDescription),
    [detailJob]
  )

  const openDetail = (job: BossJob, focus: "job" | "company" = "job") => {
    setDetailFocus(focus)
    scrolledJobRef.current = null
    setDetailJob(job)
  }

  // 点公司名进入时，把弹窗内部滚动定位到「公司信息」
  useEffect(() => {
    if (!detailJob || detailFocus !== "company") return
    if (scrolledJobRef.current === detailJob.id) return
    scrolledJobRef.current = detailJob.id
    companySectionRef.current?.scrollIntoView({ block: "start", behavior: "smooth" })
  }, [detailJob, detailFocus])

  const openDeliverDialog = (job: BossJob) => {
    setDeliverResult(null)
    setDeliverJob(job)
  }

  // 方式一：打开 Boss 岗位页，由用户在页面上手动投递
  const openJobPage = (job: BossJob) => {
    if (!job.jobUrl) {
      setDeliverResult({ success: false, text: "该岗位没有详情链接，请到 Boss 站内搜索岗位名称后手动投递" })
      return
    }
    window.open(job.jobUrl, "_blank", "noopener,noreferrer")
    setDeliverResult({ success: true, text: "已在新标签页打开岗位页面，完成投递后回到这里点“标记为已投递”" })
  }

  const applyDeliveryStatus = (jobId: number, status: string) => {
    setItems((prev) => prev.map((it) => (it.id === jobId ? { ...it, deliveryStatus: status } : it)))
    setDetailJob((prev) => (prev && prev.id === jobId ? { ...prev, deliveryStatus: status } : prev))
    setDeliverJob((prev) => (prev && prev.id === jobId ? { ...prev, deliveryStatus: status } : prev))
  }

  // 拉黑岗位：从列表与统计中隐藏，可在「已拉黑岗位」页释放恢复
  const blockJob = async (job: BossJob) => {
    if (job.id == null) return
    const label = job.jobName || job.companyName || "该岗位"
    if (!window.confirm(`确定拉黑「${label}」？拉黑后列表不再展示，可在「已拉黑岗位」页释放。`)) return
    try {
      setBlockingId(job.id)
      const res = await fetch(`${API_BASE}/api/boss/job/block?id=${job.id}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || data.success === false) throw new Error(data.message || `拉黑失败（HTTP ${res.status}）`)
      setItems((prev) => prev.filter((it) => it.id !== job.id))
      setTotal((t) => Math.max(0, t - 1))
      loadStats()
    } catch (e) {
      window.alert(e instanceof Error ? e.message : String(e))
    } finally {
      setBlockingId(null)
    }
  }

  // 方式二：手动投递完成后登记状态
  const markDelivered = async (job: BossJob) => {
    try {
      setUpdatingStatus(true)
      const params = new URLSearchParams()
      params.set("status", "已投递")
      if (job.id != null) params.set("id", String(job.id))
      if (job.encryptId) params.set("encryptId", job.encryptId)
      if (job.encryptUserId) params.set("encryptUserId", job.encryptUserId)
      const res = await fetch(`${API_BASE}/api/boss/job/status?${params.toString()}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || data.success === false) throw new Error(data.message || `更新失败（HTTP ${res.status}）`)
      applyDeliveryStatus(job.id, "已投递")
      setDeliverResult({ success: true, text: data.message || "已标记为已投递" })
      loadStats()
    } catch (e) {
      setDeliverResult({ success: false, text: e instanceof Error ? e.message : "网络异常，未能更新状态" })
    } finally {
      setUpdatingStatus(false)
    }
  }

  // 方式三：调用后端 Playwright 单岗位自动投递
  const autoDeliver = async (job: BossJob) => {
    if (!job.jobUrl) {
      setDeliverResult({ success: false, text: "该岗位没有详情链接，无法自动投递" })
      return
    }
    try {
      setDelivering(true)
      const params = new URLSearchParams()
      params.set("jobUrl", job.jobUrl)
      if (job.encryptId) params.set("encryptId", job.encryptId)
      if (job.encryptUserId) params.set("encryptUserId", job.encryptUserId)
      const res = await fetch(`${API_BASE}/api/boss/deliver/one?${params.toString()}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || data.success === false) throw new Error(data.message || `自动投递失败（HTTP ${res.status}）`)
      applyDeliveryStatus(job.id, "已投递")
      setDeliverResult({ success: true, text: data.message || "已向该岗位发出打招呼" })
      await loadList(page, size)
      loadStats()
    } catch (e) {
      setDeliverResult({ success: false, text: e instanceof Error ? e.message : "自动投递失败，请改用手动投递" })
    } finally {
      setDelivering(false)
    }
  }

  // 抓取新岗位：按当前检索配置重新读取 Boss 列表，只插入未存在的岗位；
  // 已有岗位既不更新字段、也不重复新增（后端按 encrypt_id 判重）。
  const refreshNewJobs = async () => {
    if (refreshingJobs) return
    const confirmed = window.confirm(
      "将按当前检索配置重新抓取 Boss 岗位列表：\n" +
      "· 只新增未存在的岗位\n" +
      "· 已有岗位不更新、不重复新增\n\n" +
      "需要 Boss 已登录，抓取期间会自动滚动浏览器页面，可能耗时 1-3 分钟。是否继续？"
    )
    if (!confirmed) return
    try {
      setRefreshingJobs(true)
      setRefreshJobsResult(null)
      const res = await fetch(`${API_BASE}/api/boss/preview`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || data.success === false) {
        throw new Error(data.message || `抓取失败（HTTP ${res.status}）`)
      }
      const saved = Number(data.savedToDb) || 0
      const found = Number(data.rawTotal) || 0
      const skipped = (Number(data.skippedDelivered) || 0) + (Number(data.skippedCrossDuplicate) || 0)
      const filtered = (Number(data.filteredRole) || 0) + (Number(data.filteredSalaryOver25K) || 0) +
        (Number(data.filteredBlacklist) || 0) + (Number(data.filteredMasterDegree) || 0)
      setRefreshJobsResult({
        success: true,
        text: `扫描 ${found} 个岗位，新增 ${saved} 条；已存在/已投递跳过 ${skipped} 条，条件过滤 ${filtered} 条。已有岗位未做任何修改。`,
      })
      await loadList(1, size)
      await loadStats()
    } catch (e) {
      setRefreshJobsResult({
        success: false,
        text: e instanceof Error ? e.message : "抓取失败，请确认 Boss 已登录且浏览器窗口未被关闭",
      })
    } finally {
      setRefreshingJobs(false)
    }
  }

  // 彩色标签样式（用于状态类字段）
  const badgeClass = (kind: "delivery" | "hr" | "recruitment", value?: string) => {
    const base = "px-2 py-1 rounded-full text-xs font-medium whitespace-nowrap"
    const v = (value || "").trim()
    if (kind === "delivery") {
      if (v.includes("已投递")) return `${base} bg-green-100 text-green-700 dark:bg-green-900/30 dark:text-green-300`
      if (v.includes("已过滤")) return `${base} bg-pink-100 text-pink-700 dark:bg-pink-900/30 dark:text-pink-300`
      if (v.includes("失败")) return `${base} bg-red-100 text-red-700 dark:bg-red-900/30 dark:text-red-300`
      return `${base} bg-slate-100 text-slate-700 dark:bg-slate-800/50 dark:text-slate-300`
    }
    if (kind === "hr") {
      if (/刚|在线|今日/.test(v)) return `${base} bg-green-100 text-green-700 dark:bg-green-900/30 dark:text-green-300`
      if (/小时|近/.test(v)) return `${base} bg-amber-100 text-amber-700 dark:bg-amber-900/30 dark:text-amber-300`
      if (/天|周|月|很久/.test(v)) return `${base} bg-slate-100 text-slate-700 dark:bg-slate-800/50 dark:text-slate-300`
      return `${base} bg-slate-100 text-slate-700 dark:bg-slate-800/50 dark:text-slate-300`
    }
    // recruitment
    if (/暂停|关闭|下线|结束/.test(v)) return `${base} bg-gray-200 text-gray-800 dark:bg-gray-700/60 dark:text-gray-200`
    if (/急/.test(v)) return `${base} bg-red-100 text-red-700 dark:bg-red-900/30 dark:text-red-300`
    if (/招|招聘|中/.test(v)) return `${base} bg-blue-100 text-blue-700 dark:bg-blue-900/30 dark:text-blue-300`
    return `${base} bg-gray-100 text-gray-700 dark:bg-gray-700/50 dark:text-gray-200`
  }

  const kpiCards = useMemo(() => {
    const k = stats?.kpi
    return [
      { title: "总岗位数", value: k?.total ?? 0 },
      { title: "已投递", value: k?.delivered ?? 0 },
      { title: "未投递", value: k?.pending ?? 0 },
      { title: "已过滤", value: k?.filtered ?? 0 },
      { title: "投递失败", value: k?.failed ?? 0 },
      { title: "平均月薪(K)", value: k?.avgMonthlyK ?? 0 },
    ]
  }, [stats])

  return (
    <div className="space-y-8">
      {showHeader && (
        <PageHeader
          title="Boss 投递分析"
          subtitle="基于 boss_data 表的统计图与列表分析"
        />
      )}

      {/* KPI 卡片 */}
      <div className="grid grid-cols-2 md:grid-cols-6 gap-4">
        {kpiCards.map((c, idx) => (
          <Card key={idx} className="border">
            <CardHeader>
              <CardTitle className="text-sm">{c.title}</CardTitle>
              <CardDescription className="text-xl font-semibold">{c.value}</CardDescription>
            </CardHeader>
          </Card>
        ))}
      </div>

      {/* 操作栏 */}
      <Card>
        <CardHeader className="space-y-0">
          <div className="flex flex-wrap items-center justify-between gap-4">
            <div>
              <CardTitle className="text-base">筛选与操作</CardTitle>
              <CardDescription>按状态、地区、经验、学历与薪资区间过滤列表</CardDescription>
            </div>
            <div className="flex flex-wrap gap-3 rounded-full px-3 py-2 border border-border bg-background">
              {statusOptions.map((s) => (
                <label
                  key={s}
                  className={`group inline-flex items-center gap-2 text-sm rounded-full px-3 py-1.5 transition-all border backdrop-blur-sm ${
                    statuses.includes(s)
                      ? "border-cyan-300/60 bg-secondary text-foreground"
                      : "border-border bg-background text-foreground/80 hover:bg-secondary"
                  }`}
                >
                  <input
                    type="checkbox"
                    checked={statuses.includes(s)}
                    onChange={(e) => {
                      setStatuses((prev) => {
                        if (e.target.checked) return Array.from(new Set([...prev, s]))
                        return prev.filter((x) => x !== s)
                      })
                    }}
                    className="sr-only peer"
                  />
                  <span className="inline-flex h-4 w-4 items-center justify-center rounded-md border border-input bg-background transition-all peer-checked:bg-cyan-400/60 peer-checked:border-cyan-300/80"></span>
                  {s}
                </label>
              ))}
              <label
                className={`group inline-flex items-center gap-2 text-sm rounded-full px-3 py-1.5 transition-all border backdrop-blur-sm ${
                  filterHeadhunter
                    ? "border-teal-300/60 bg-secondary text-foreground"
                    : "border-border bg-background text-foreground/80 hover:bg-secondary"
                }`}
              >
                <input
                  type="checkbox"
                  checked={filterHeadhunter}
                  onChange={(e) => setFilterHeadhunter(e.target.checked)}
                  className="sr-only peer"
                />
                <span className="inline-flex h-4 w-4 items-center justify-center rounded-md border border-input bg-background transition-all peer-checked:bg-teal-400/60 peer-checked:border-teal-300/80"></span>
                过滤猎头岗位
              </label>
            </div>
          </div>
        </CardHeader>
        <CardContent>
          <div className="grid grid-cols-1 md:grid-cols-7 gap-4">
            <div>
              <Label>城市</Label>
              <Input value={location} onChange={(e) => setLocation(e.target.value)} placeholder="如：深圳" />
            </div>
            <div>
              <Label>经验</Label>
              <Input value={experience} onChange={(e) => setExperience(e.target.value)} placeholder="如：3-5年" />
            </div>
            <div>
              <Label>学历</Label>
              <Input value={degree} onChange={(e) => setDegree(e.target.value)} placeholder="如：本科" />
            </div>
            <div>
              <Label>最低月薪(K)</Label>
              <Input type="number" value={minK} onChange={(e) => setMinK(e.target.value)} placeholder="10" />
            </div>
            <div>
              <Label>最高月薪(K)</Label>
              <Input type="number" value={maxK} onChange={(e) => setMaxK(e.target.value)} placeholder="30" />
            </div>
            <div>
              <Label>关键词</Label>
              <Input value={keyword} onChange={(e) => setKeyword(e.target.value)} placeholder="公司/岗位/HR" />
            </div>
            <div>
              <Label>岗位方向</Label>
              <Select
                value={direction}
                onChange={(e) => setDirection(e.target.value)}
                className="h-9 w-full"
                aria-label="岗位方向筛选"
              >
                <option value="">全部方向</option>
                {DIRECTION_OPTIONS.map((d) => (
                  <option key={d} value={d}>{d}</option>
                ))}
              </Select>
            </div>
          </div>

          <div className="mt-4 flex flex-wrap items-center gap-3">
            <Button
              onClick={async () => {
                await loadList(1, size)
                await loadStats()
              }}
              disabled={loadingList}
            >
              <BiBarChart className="mr-2" /> 应用筛选
            </Button>
            <Button variant="success" onClick={exportCSV} disabled={exporting}>
              <BiDownload className="mr-2" /> {exporting ? "导出中..." : "导出CSV"}
            </Button>
            <Button variant="outline" onClick={onReload} disabled={reloading}>
              <BiRefresh className="mr-2" /> 刷新数据
            </Button>
            <Button
              variant="outline"
              onClick={refreshNewJobs}
              disabled={refreshingJobs}
              title="按当前检索配置重新抓取 Boss 列表，只新增未存在的岗位，已有岗位不更新"
            >
              <BiRefresh className="mr-2" /> {refreshingJobs ? "抓取中..." : "抓取新岗位"}
            </Button>
            <div className="flex items-center gap-2 sm:ml-auto">
              <Label className="whitespace-nowrap text-sm">排序</Label>
              <Select
                value={sortBy}
                onChange={(e) => setSortBy(e.target.value)}
                className="h-9 w-44"
                aria-label="岗位排序方式"
              >
                <option value="created_desc">最新爬取</option>
                <option value="created_asc">最早爬取</option>
                <option value="status_asc">状态（待投递优先）</option>
                <option value="status_desc">状态（已投递优先）</option>
                <option value="salary_desc">薪资从高到低</option>
                <option value="salary_asc">薪资从低到高</option>
              </Select>
            </div>
          </div>

          {refreshingJobs && (
            <p className="mt-3 text-sm text-muted-foreground">
              正在重新抓取岗位列表，请勿手动操作自动打开的浏览器窗口……
            </p>
          )}
          {refreshJobsResult && (
            <p
              className={`mt-3 rounded-md px-3 py-2 text-sm ${
                refreshJobsResult.success
                  ? "bg-green-50 text-green-700 dark:bg-green-950/30 dark:text-green-300"
                  : "bg-red-50 text-red-700 dark:bg-red-950/30 dark:text-red-300"
              }`}
            >
              {refreshJobsResult.text}
            </p>
          )}
        </CardContent>
      </Card>

      {/* 图表区：6个图表（已移除每日趋势与HR活跃度） */}
      <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
        <Card>
          <CardHeader>
            <CardTitle className="text-base flex items-center gap-2"><BiPieChart /> 投递状态分布</CardTitle>
            <CardDescription>已投递/未投递/已过滤/失败等占比</CardDescription>
          </CardHeader>
          <CardContent>
            {stats ? (
              <ChartCanvas
                type="pie"
                labels={stats.charts.byStatus.map((x) => x.name)}
                data={stats.charts.byStatus.map((x) => x.value)}
              />
            ) : (
              <div className="h-64 flex items-center justify-center border-2 border-dashed rounded-lg text-muted-foreground">
                加载中...
              </div>
            )}
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle className="text-base flex items-center gap-2"><BiBarChart /> 行业TOP10</CardTitle>
            <CardDescription>岗位按行业聚合</CardDescription>
          </CardHeader>
          <CardContent>
            {stats ? (
              <ChartCanvas
                type="bar"
                labels={stats.charts.byIndustry.map((x) => x.name)}
                data={stats.charts.byIndustry.map((x) => x.value)}
                colors={CATEGORY_COLORS}
              />
            ) : (
              <div className="h-64 flex items-center justify-center border-2 border-dashed rounded-lg text-muted-foreground">加载中...</div>
            )}
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle className="text-base flex items-center gap-2"><BiBarChart /> 公司岗位数TOP10</CardTitle>
            <CardDescription>按公司名称聚合</CardDescription>
          </CardHeader>
          <CardContent>
            {stats ? (
              <ChartCanvas type="bar" labels={stats.charts.byCompany.map((x) => x.name)} data={stats.charts.byCompany.map((x) => x.value)} colors={CATEGORY_COLORS} />
            ) : (
              <div className="h-64 flex items-center justify-center border-2 border-dashed rounded-lg text-muted-foreground">加载中...</div>
            )}
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle className="text-base flex items-center gap-2"><BiBarChart /> 经验分布</CardTitle>
            <CardDescription>不同经验要求的岗位数</CardDescription>
          </CardHeader>
          <CardContent>
            {stats ? (
              <ChartCanvas type="bar" labels={stats.charts.byExperience.map((x) => x.name)} data={stats.charts.byExperience.map((x) => x.value)} colors={CATEGORY_COLORS} />
            ) : (
              <div className="h-64 flex items-center justify-center border-2 border-dashed rounded-lg text-muted-foreground">加载中...</div>
            )}
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle className="text-base flex items-center gap-2"><BiBarChart /> 学历分布</CardTitle>
            <CardDescription>不同学历要求的岗位数</CardDescription>
          </CardHeader>
          <CardContent>
            {stats ? (
              <ChartCanvas type="bar" labels={stats.charts.byDegree.map((x) => x.name)} data={stats.charts.byDegree.map((x) => x.value)} colors={CATEGORY_COLORS} />
            ) : (
              <div className="h-64 flex items-center justify-center border-2 border-dashed rounded-lg text-muted-foreground">加载中...</div>
            )}
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle className="text-base flex items-center gap-2"><BiLineChart /> 薪资区间分布</CardTitle>
            <CardDescription>基于中位数K的桶聚合</CardDescription>
          </CardHeader>
          <CardContent>
            {stats ? (
              <ChartCanvas type="line" labels={stats.charts.salaryBuckets.map((x) => x.bucket)} data={stats.charts.salaryBuckets.map((x) => x.value)} color="#ef4444" />
            ) : (
              <div className="h-64 flex items-center justify-center border-2 border-dashed rounded-lg text-muted-foreground">加载中...</div>
            )}
          </CardContent>
        </Card>
      </div>

      {/* 列表 */}
      <Card>
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <CardTitle className="text-base flex items-center gap-2"><BiBriefcase /> 岗位数据</CardTitle>
              <CardDescription>支持筛选、导出与刷新</CardDescription>
            </div>
            <Link
              href="/boss/blocked"
              className="inline-flex items-center gap-1 rounded-md border border-border px-3 py-1.5 text-sm text-muted-foreground transition-colors hover:bg-secondary hover:text-foreground"
              title="查看并管理已拉黑的岗位"
            >
              <BiBlock /> 已拉黑岗位
            </Link>
          </div>
        </CardHeader>
        <CardContent>
          {listError && (
            <div className="mb-3 flex flex-wrap items-center gap-2 rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700 dark:border-red-900 dark:bg-red-950/30 dark:text-red-300">
              <span>岗位列表加载失败：{listError}</span>
              <button type="button" onClick={() => loadList(page, size)} className="underline hover:no-underline">
                重试
              </button>
              <span className="text-xs opacity-80">（后端地址 {API_BASE}）</span>
              {listError.includes('超时') && (
                <span className="w-full text-xs opacity-80">
                  提示：同时打开多个页面标签会占满浏览器对同一地址的连接数（上限 6 条），把多余的标签页关掉再点「重试」通常即可恢复。
                </span>
              )}
            </div>
          )}
          <div className="overflow-hidden rounded-xl border border-stroke/30 dark:border-strokedark/30 shadow-lg">
            <table className="w-full table-fixed bg-white dark:bg-blacksection">
              <thead>
                <tr className="bg-secondary border-b border-border">
                  <th className="w-[26%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 sm:w-[22%] md:w-[19%]">公司名称</th>
                  <th className="w-[32%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 sm:w-[24%] md:w-[21%]">岗位名称</th>
                  <th className="w-[14%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 sm:w-[12%]">
                    <button
                      type="button"
                      onClick={() => setSortBy(sortBy === "salary_desc" ? "salary_asc" : "salary_desc")}
                      className="inline-flex items-center gap-1 hover:text-primary"
                      title="点击按薪资排序（面议排最后）"
                    >
                      薪资
                      <span className="text-xs">{sortBy === "salary_desc" ? "↓" : sortBy === "salary_asc" ? "↑" : "⇅"}</span>
                    </button>
                  </th>
                  <th className="hidden w-[8%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 sm:table-cell">地点</th>
                  <th className="hidden w-[11%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 lg:table-cell">经验/学历</th>
                  <th className="w-[12%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 sm:w-[9%]">状态</th>
                  <th className="hidden w-[17%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 md:table-cell">
                    <span className="inline-flex items-center gap-1"><BiTime /> 创建时间</span>
                  </th>
                  <th className="w-[16%] px-3 py-3 text-right text-sm font-semibold text-gray-700 dark:text-gray-200 sm:w-[14%]">操作</th>
                </tr>
              </thead>
              <tbody>
                {items.length === 0 ? (
                  <tr>
                    <td colSpan={8} className="px-4 py-12 text-center text-muted-foreground bg-gray-50 dark:bg-gray-900/20">
                      <div className="flex flex-col items-center gap-3">
                        <BiBriefcase className="text-4xl text-gray-300 dark:text-gray-600" />
                        <p className="text-sm">暂无数据</p>
                      </div>
                    </td>
                  </tr>
                ) : (
                  items.map((it, idx) => (
                    <tr
                      key={it.id}
                      className={`group transition-colors border-b border-gray-200 dark:border-gray-700 last:border-b-0 ${
                        idx % 2 === 0
                          ? 'bg-white dark:bg-blacksection hover:bg-blue-50/50 dark:hover:bg-blue-950/20'
                          : 'bg-gray-50/50 dark:bg-gray-900/20 hover:bg-blue-50/50 dark:hover:bg-blue-950/20'
                      }`}
                    >
                      <td className="px-3 py-3 text-sm leading-6 align-top">
                        <button
                          type="button"
                          onClick={() => openDetail(it, "company")}
                          className="block w-full truncate text-left hover:text-primary hover:underline"
                          title={`${it.companyName || '-'}（点击查看公司信息与岗位描述）`}
                        >
                          {it.companyName || '-'}
                        </button>
                      </td>
                      <td className="px-3 py-3 text-sm leading-6 align-top">
                        <button
                          type="button"
                          onClick={() => openDetail(it)}
                          className="block w-full truncate text-left font-medium text-primary hover:underline"
                          title={`${it.jobName || '-'}（点击查看工作内容与岗位要求）`}
                        >
                          {it.jobName || '-'}
                        </button>
                        <div className="mt-1 flex flex-wrap items-center gap-1">
                          {it.keyword && (
                            <span
                              className="inline-block max-w-full truncate rounded border border-blue-200 bg-blue-50 px-1.5 py-0.5 text-[10px] leading-4 text-blue-600 dark:border-blue-900 dark:bg-blue-950 dark:text-blue-300"
                              title={`命中关键词：${it.keyword}`}
                            >
                              {it.keyword}
                            </span>
                          )}
                          <span
                            className={`inline-block truncate rounded border px-1.5 py-0.5 text-[10px] leading-4 ${
                              !it.direction || it.direction === "开发"
                                ? "border-amber-200 bg-amber-50 text-amber-600 dark:border-amber-900 dark:bg-amber-950 dark:text-amber-300"
                                : "border-emerald-200 bg-emerald-50 text-emerald-600 dark:border-emerald-900 dark:bg-emerald-950 dark:text-emerald-300"
                            }`}
                            title={
                              !it.direction || it.direction === "开发"
                                ? "分类：开发（未匹配到目标方向，不会投递）"
                                : `岗位分类：${it.direction}`
                            }
                          >
                            {it.direction || "开发"}
                          </span>
                        </div>
                      </td>
                      <td className="px-3 py-3 text-sm leading-6 whitespace-nowrap align-top">
                        <div className="truncate" title={it.salary || '-'}>{it.salary || '-'}</div>
                      </td>
                      <td className="hidden px-3 py-3 text-sm leading-6 whitespace-nowrap align-top sm:table-cell">
                        <div className="truncate" title={it.location || '-'}>{it.location || '-'}</div>
                      </td>
                      <td className="hidden px-3 py-3 text-sm leading-6 align-top lg:table-cell">
                        <div className="truncate" title={`${it.experience || '-'} / ${it.degree || '-'}`}>
                          {it.experience || '-'} / {it.degree || '-'}
                        </div>
                      </td>
                      <td className="px-3 py-3 text-sm leading-6 whitespace-nowrap align-top">
                        <span className={badgeClass("delivery", it.deliveryStatus)} title={it.deliveryStatus}>{it.deliveryStatus || "-"}</span>
                      </td>
                      <td className="hidden px-3 py-3 text-xs leading-6 align-top tabular-nums md:table-cell">
                        <div className="truncate whitespace-nowrap" title={`创建时间：${formatDateTime(it.createdAt)}`}>
                          {formatDateTime(it.createdAt)}
                        </div>
                      </td>
                      <td className="px-2 py-3 align-top">
                        <div className="flex items-center justify-end gap-1">
                          <button
                            type="button"
                            onClick={() => openDetail(it)}
                            className="rounded-md p-1.5 text-muted-foreground transition-colors hover:bg-secondary hover:text-primary"
                            title="查看详情（工作内容 / 岗位要求）"
                            aria-label="查看详情"
                          >
                            <BiShow />
                          </button>
                          <button
                            type="button"
                            onClick={() => openDeliverDialog(it)}
                            className="rounded-md p-1.5 text-muted-foreground transition-colors hover:bg-secondary hover:text-green-600"
                            title="投递该岗位"
                            aria-label="投递该岗位"
                          >
                            <BiSend />
                          </button>
                          <button
                            type="button"
                            onClick={() => blockJob(it)}
                            disabled={blockingId === it.id}
                            className="rounded-md p-1.5 text-muted-foreground transition-colors hover:bg-secondary hover:text-red-600 disabled:opacity-40"
                            title="拉黑该岗位（列表中不再展示）"
                            aria-label="拉黑该岗位"
                          >
                            <BiBlock />
                          </button>
                        </div>
                      </td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </div>

          <div className="mt-4 flex flex-wrap items-center gap-3">
            <Button variant="outline" onClick={() => loadList(Math.max(1, page - 1), size)} disabled={loadingList || page <= 1}>上一页</Button>
            <div className="text-sm">第 {page} 页 / 共 {Math.max(1, Math.ceil(total / size))} 页</div>
            <Button variant="outline" onClick={() => loadList(page + 1, size)} disabled={loadingList || page >= Math.ceil(total / size)}>下一页</Button>
            {/* 自定义页码与每页条数 */}
            <div className="flex items-center gap-2 sm:ml-2">
              <Label className="text-sm">页码</Label>
              <Input
                type="number"
                value={inputPage}
                onChange={(e) => setInputPage(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter") {
                    const toPage = Math.max(1, Number(inputPage) || 1)
                    loadList(toPage, size)
                  }
                }}
                className="h-8 w-20"
              />
              <Label className="text-sm">每页</Label>
              <Select
                value={String(inputSize)}
                onChange={(e) => {
                  const v = Number(e.target.value)
                  setInputSize(v)
                  loadList(1, Math.max(1, v))
                }}
                className="h-8 w-28"
              >
                <option value="20">20</option>
                <option value="50">50</option>
                <option value="100">100</option>
                <option value="200">200</option>
              </Select>
              <span className="text-sm text-muted-foreground">条</span>
            </div>
            <div className="ml-auto text-sm text-muted-foreground">共 {total} 条</div>
          </div>
      </CardContent>
      </Card>

      {/* 二级弹窗：岗位详情（工作内容 + 岗位要求） */}
      {detailJob && typeof document !== "undefined" && createPortal(
        <div
          className="fixed inset-0 z-50 flex items-start justify-center overflow-y-auto bg-black/50 p-4 backdrop-blur-sm"
          role="dialog"
          aria-modal="true"
          aria-label="岗位详情"
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) setDetailJob(null)
          }}
        >
          <div className="my-4 w-full max-w-3xl rounded-xl border border-gray-200 bg-white shadow-2xl dark:border-neutral-800 dark:bg-neutral-900">
            <div className="flex items-start justify-between gap-4 border-b border-gray-200 p-4 dark:border-neutral-800">
              <div className="min-w-0">
                <h2 className="truncate text-lg font-semibold">{detailJob.jobName || "未命名岗位"}</h2>
                <div className="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-sm text-muted-foreground">
                  <span className="inline-flex min-w-0 items-center gap-1">
                    <BiBriefcase className="shrink-0" />
                    <span className="truncate">{detailJob.companyName || "-"}</span>
                  </span>
                  <span className="font-medium text-red-500">{detailJob.salary || "面议"}</span>
                  <span>{detailJob.location || "-"}</span>
                  <span className={badgeClass("delivery", detailJob.deliveryStatus)}>{detailJob.deliveryStatus || "-"}</span>
                </div>
              </div>
              <button
                type="button"
                onClick={() => setDetailJob(null)}
                className="shrink-0 rounded-md p-1.5 text-muted-foreground transition-colors hover:bg-secondary hover:text-foreground"
                aria-label="关闭详情"
                title="关闭"
              >
                <BiX className="text-xl" />
              </button>
            </div>

            <div className="max-h-[70vh] space-y-6 overflow-y-auto overscroll-contain p-4">
              <section>
                <h3 className="mb-2 text-sm font-semibold text-foreground">岗位要求</h3>
                <div className="grid grid-cols-2 gap-x-4 gap-y-2 sm:grid-cols-4">
                  <DetailField label="经验" value={detailJob.experience} />
                  <DetailField label="学历" value={detailJob.degree} />
                  <DetailField label="招聘状态" value={detailJob.recruitmentStatus} />
                  <DetailField label="创建时间" value={formatDateTime(detailJob.createdAt)} />
                </div>
              </section>

              <section>
                <div className="mb-2 flex items-center justify-between gap-2">
                  <h3 className="text-sm font-semibold text-foreground">工作内容</h3>
                  <button
                    type="button"
                    onClick={() => openTextDialog("岗位描述", detailJob.jobDescription)}
                    className="text-xs text-primary hover:underline"
                  >
                    查看全文
                  </button>
                </div>
                <div className="max-h-64 overflow-y-auto whitespace-pre-wrap break-words rounded-md border border-gray-200 bg-muted/20 p-3 text-sm leading-6 dark:border-neutral-800">
                  {jdContentText(detailJdParts)}
                </div>
                <p className="mt-1 text-xs text-muted-foreground">
                  说明：JD 来自爬取时保存的岗位详情，若抓取时未拿到会显示为空。
                </p>
              </section>

              {detailJdParts.requirement && (
                <section>
                  <h3 className="mb-2 text-sm font-semibold text-foreground">岗位要求（JD 原文）</h3>
                  <div className="max-h-64 overflow-y-auto whitespace-pre-wrap break-words rounded-md border border-gray-200 bg-muted/20 p-3 text-sm leading-6 dark:border-neutral-800">
                    {detailJdParts.requirement}
                  </div>
                </section>
              )}

              <section ref={companySectionRef}>
                <h3 className="mb-2 text-sm font-semibold text-foreground">公司信息</h3>
                <div className="grid grid-cols-2 gap-x-4 gap-y-2 sm:grid-cols-3">
                  <DetailField label="行业" value={detailJob.industry} />
                  <DetailField label="公司规模" value={detailJob.companyScale} />
                  <DetailField label="融资阶段" value={detailJob.financingStage} />
                  <DetailField label="公司地址" value={detailJob.companyAddress} />
                </div>
                <div className="mt-3">
                  <div className="mb-1 flex items-center justify-between gap-2">
                    <span className="text-xs font-medium text-muted-foreground">公司介绍</span>
                    {detailJob.introduce && (
                      <button
                        type="button"
                        onClick={() => openTextDialog("公司介绍", detailJob.introduce)}
                        className="text-xs text-primary hover:underline"
                      >
                        查看全文
                      </button>
                    )}
                  </div>
                  <div className="max-h-48 overflow-y-auto whitespace-pre-wrap break-words rounded-md border border-gray-200 bg-muted/20 p-3 text-sm leading-6 dark:border-neutral-800">
                    {detailJob.introduce || "暂无公司介绍"}
                  </div>
                </div>
              </section>

              <section>
                <h3 className="mb-2 text-sm font-semibold text-foreground">HR 信息</h3>
                <div className="grid grid-cols-2 gap-x-4 gap-y-2 sm:grid-cols-4">
                  <DetailField label="HR" value={detailJob.hrName} />
                  <DetailField label="HR职位" value={detailJob.hrPosition} />
                  <DetailField label="HR活跃" value={detailJob.hrActiveStatus} />
                  <DetailField label="更新时间" value={formatDateTime(detailJob.updatedAt)} />
                </div>
              </section>
            </div>

            <div className="flex flex-wrap items-center justify-end gap-2 border-t border-gray-200 p-4 dark:border-neutral-800">
              <Button variant="outline" onClick={() => openJobPage(detailJob)}>
                <BiLinkExternal className="mr-1" /> 打开 Boss 页面
              </Button>
              <Button
                variant="success"
                onClick={() => {
                  setDeliverResult(null)
                  setDeliverJob(detailJob)
                }}
              >
                <BiSend className="mr-1" /> 投递该岗位
              </Button>
              <Button onClick={() => setDetailJob(null)}>关闭</Button>
            </div>
          </div>
        </div>,
        document.body
      )}

      {/* 投递弹窗：三种投递方式 */}
      {deliverJob && typeof document !== "undefined" && createPortal(
        <div
          className="fixed inset-0 z-[60] flex items-start justify-center overflow-y-auto bg-black/60 p-4 backdrop-blur-sm"
          role="dialog"
          aria-modal="true"
          aria-label="投递岗位"
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) setDeliverJob(null)
          }}
        >
          <div className="my-4 w-full max-w-xl rounded-xl border border-gray-200 bg-white shadow-2xl dark:border-neutral-800 dark:bg-neutral-900">
            <div className="flex items-start justify-between gap-4 border-b border-gray-200 p-4 dark:border-neutral-800">
              <div className="min-w-0">
                <h2 className="truncate text-lg font-semibold">投递：{deliverJob.jobName || "未命名岗位"}</h2>
                <p className="mt-1 truncate text-sm text-muted-foreground">
                  {deliverJob.companyName || "-"} · {deliverJob.salary || "面议"} · {deliverJob.location || "-"}
                </p>
              </div>
              <button
                type="button"
                onClick={() => setDeliverJob(null)}
                className="shrink-0 rounded-md p-1.5 text-muted-foreground transition-colors hover:bg-secondary hover:text-foreground"
                aria-label="关闭投递弹窗"
                title="关闭"
              >
                <BiX className="text-xl" />
              </button>
            </div>

            <div className="space-y-3 p-4">
              <div className="rounded-lg border border-gray-200 p-3 dark:border-neutral-800">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <p className="text-sm font-semibold">打开岗位页面手动投递（推荐）</p>
                    <p className="mt-1 text-xs text-muted-foreground">
                      在 Boss 真实页面由你确认并发送招呼语，成功率最高，也不依赖平台接口。
                    </p>
                  </div>
                  <Button variant="outline" size="sm" onClick={() => openJobPage(deliverJob)}>
                    <BiLinkExternal className="mr-1" /> 打开岗位页面
                  </Button>
                </div>
              </div>

              <div className="rounded-lg border border-gray-200 p-3 dark:border-neutral-800">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <p className="text-sm font-semibold">自动投递（Playwright 浏览器会话）</p>
                    <p className="mt-1 text-xs text-muted-foreground">
                      复用已登录浏览器打开该岗位并发送招呼语；需要 Boss 已登录，批量投递任务运行中不可用，遇到验证码需人工处理。
                    </p>
                  </div>
                  <Button
                    size="sm"
                    onClick={() => autoDeliver(deliverJob)}
                    disabled={delivering}
                  >
                    <BiSend className="mr-1" /> {delivering ? "投递中..." : "立即自动投递"}
                  </Button>
                </div>
              </div>

              <div className="rounded-lg border border-gray-200 p-3 dark:border-neutral-800">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <p className="text-sm font-semibold">已在页面上完成，标记为已投递</p>
                    <p className="mt-1 text-xs text-muted-foreground">
                      只登记状态，用于避免后续任务重复投递同一岗位。
                    </p>
                  </div>
                  <Button
                    variant="success"
                    size="sm"
                    onClick={() => markDelivered(deliverJob)}
                    disabled={updatingStatus}
                  >
                    {updatingStatus ? "保存中..." : "标记为已投递"}
                  </Button>
                </div>
              </div>

              {deliverResult && (
                <p className={`rounded-md p-2 text-sm ${deliverResult.success ? "bg-green-50 text-green-700 dark:bg-green-950/30 dark:text-green-300" : "bg-red-50 text-red-700 dark:bg-red-950/30 dark:text-red-300"}`}>
                  {deliverResult.text}
                </p>
              )}

              <p className="text-xs text-muted-foreground">
                说明：Boss 未提供公开的投递 API，无法直接通过 HTTP 接口投递；自动投递本质仍是复用登录浏览器进行操作，存在风控与频率限制。
              </p>
            </div>

            <div className="flex items-center justify-end border-t border-gray-200 p-4 dark:border-neutral-800">
              <Button onClick={() => setDeliverJob(null)}>关闭</Button>
            </div>
          </div>
        </div>,
        document.body
      )}

      {/* 查看全文弹框 */}
      {showTextDialog && (
        <div className="fixed inset-0 z-[70] flex items-center justify-center bg-black/60 p-4 backdrop-blur-sm" role="dialog" aria-modal="true">
          <div className="bg-white dark:bg-neutral-900 rounded-md shadow-lg w-[92%] max-w-3xl border border-gray-200 dark:border-neutral-800">
            <Card className="border-0">
              <CardHeader className="pb-2">
                <CardTitle className="text-lg flex items-center gap-2">{textDialogTitle}</CardTitle>
              </CardHeader>
              <CardContent className="pt-0">
                <textarea
                  ref={textAreaRef}
                  readOnly
                  value={textDialogContent || ''}
                  className="w-full h-[50vh] text-sm leading-6 rounded-md border p-2 bg-muted/30 dark:bg-neutral-800"
                />
                <div className="flex justify-end gap-2 mt-4">
                  <Button variant="outline" onClick={selectDialogText} className="rounded-full px-4">全选</Button>
                  <Button variant="success" onClick={copyDialogText} className="rounded-full px-4">复制</Button>
                  <Button onClick={() => setShowTextDialog(false)} className="rounded-full px-4">关闭</Button>
                </div>
              </CardContent>
            </Card>
          </div>
        </div>
      )}
    </div>
  )
}

/** CSV 单元格：转义引号/逗号，并防止以 = + - @ 开头的内容被 Excel 当作公式执行 */
function csvCell(value: unknown): string {
  let text = String(value ?? "")
  if (/^[=+\-@\t\r]/.test(text)) text = "'" + text
  if (/[",\n\r]/.test(text)) text = `"${text.replace(/"/g, '""')}"`
  return text
}

type JdSections = { content: string; requirement: string }

/** 把 JD 按“任职要求/岗位要求”等分界词拆成两段，便于详情弹窗分区展示 */
function splitJdSections(jd?: string): JdSections {
  const text = (jd || "").replace(/\r\n/g, "\n").trim()
  if (!text) return { content: "", requirement: "" }
  const match = text.match(/(任职要求|岗位要求|职位要求|任职资格|任职条件)/)
  if (!match || match.index == null) return { content: text, requirement: "" }
  return {
    content: text.slice(0, match.index).trim(),
    requirement: text.slice(match.index).trim(),
  }
}

function jdContentText(parts: JdSections): string {
  if (parts.content) return parts.content
  if (parts.requirement) return "（JD 未单独提供工作内容，岗位要求见下方）"
  return "暂无岗位描述"
}

/** 详情弹窗中的单行字段 */
function DetailField({ label, value }: { label: string; value?: string }) {
  return (
    <div className="min-w-0">
      <p className="text-xs text-muted-foreground">{label}</p>
      <p className="truncate text-sm" title={value || "-"}>{value || "-"}</p>
    </div>
  )
}