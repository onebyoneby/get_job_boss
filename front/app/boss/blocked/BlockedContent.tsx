"use client"

import { useCallback, useEffect, useState } from "react"
import Link from "next/link"
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card"
import { Button } from "@/components/ui/button"
import PageHeader from "@/app/components/PageHeader"
import { API_BASE } from "@/lib/api"
import { BiBlock, BiArrowBack, BiCheckCircle, BiRefresh } from "react-icons/bi"

type BlockedJob = {
  id: number
  companyName?: string
  jobName?: string
  salary?: string
  location?: string
  experience?: string
  degree?: string
  deliveryStatus?: string
  jobUrl?: string
  blockedAt?: string
  createdAt?: string
}

/** 已拉黑岗位：展示被隐藏的岗位，并支持一键释放恢复正常展示 */
export default function BlockedContent({ showHeader }: { showHeader?: boolean }) {
  const [items, setItems] = useState<BlockedJob[]>([])
  const [loading, setLoading] = useState(true)
  const [listError, setListError] = useState<string | null>(null)
  const [releasingId, setReleasingId] = useState<number | null>(null)

  const loadList = useCallback(async () => {
    setLoading(true)
    setListError(null)
    try {
      const params = new URLSearchParams({
        blocked: "true",
        page: "1",
        size: "500",
        sortBy: "created_desc",
      })
      const res = await fetch(`${API_BASE}/api/boss/list?${params.toString()}`)
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      setItems(data.items || [])
    } catch (e) {
      setListError(e instanceof Error ? e.message : String(e))
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    loadList()
  }, [loadList])

  const releaseJob = async (job: BlockedJob) => {
    if (job.id == null) return
    const label = job.jobName || job.companyName || "该岗位"
    if (!window.confirm(`释放「${label}」？释放后将恢复在岗位列表中的展示。`)) return
    try {
      setReleasingId(job.id)
      const res = await fetch(`${API_BASE}/api/boss/job/unblock?id=${job.id}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || data.success === false) {
        throw new Error(data.message || `释放失败（HTTP ${res.status}）`)
      }
      setItems((prev) => prev.filter((it) => it.id !== job.id))
    } catch (e) {
      window.alert(e instanceof Error ? e.message : String(e))
    } finally {
      setReleasingId(null)
    }
  }

  const formatDateTime = (v?: string) => {
    if (!v) return "-"
    const d = new Date(v)
    if (Number.isNaN(d.getTime())) return v.replace("T", " ").slice(0, 16)
    const p = (n: number) => String(n).padStart(2, "0")
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
  }

  return (
    <div className="space-y-4">
      {showHeader && (
        <PageHeader
          title="已拉黑岗位"
          subtitle="被拉黑的岗位不会出现在岗位列表中，也不会计入统计；释放后立即恢复"
          actions={
            <>
              <Button variant="outline" onClick={loadList}>
                <BiRefresh /> 刷新
              </Button>
              <Link href="/boss/analysis">
                <Button variant="outline">
                  <BiArrowBack /> 返回岗位列表
                </Button>
              </Link>
            </>
          }
        />
      )}

      <Card>
        <CardHeader>
          <CardTitle className="text-base flex items-center gap-2">
            <BiBlock /> 已拉黑岗位（{items.length}）
          </CardTitle>
          <CardDescription>点击「释放」把岗位恢复为正常状态，重新参与列表展示与统计</CardDescription>
        </CardHeader>
        <CardContent>
          {listError && (
            <div className="mb-3 flex flex-wrap items-center gap-2 rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700 dark:border-red-900 dark:bg-red-950/30 dark:text-red-300">
              <span>加载失败：{listError}</span>
              <button type="button" onClick={loadList} className="underline hover:no-underline">
                重试
              </button>
            </div>
          )}

          <div className="overflow-hidden rounded-xl border border-stroke/30 shadow-lg dark:border-strokedark/30">
            <table className="w-full table-fixed bg-white dark:bg-blacksection">
              <thead>
                <tr className="bg-secondary border-b border-border">
                  <th className="w-[22%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200">公司名称</th>
                  <th className="w-[24%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200">岗位名称</th>
                  <th className="w-[12%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200">薪资</th>
                  <th className="hidden w-[10%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 sm:table-cell">地点</th>
                  <th className="hidden w-[12%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 lg:table-cell">经验/学历</th>
                  <th className="hidden w-[12%] px-3 py-3 text-left text-sm font-semibold text-gray-700 dark:text-gray-200 md:table-cell">拉黑时间</th>
                  <th className="w-[14%] px-3 py-3 text-right text-sm font-semibold text-gray-700 dark:text-gray-200">操作</th>
                </tr>
              </thead>
              <tbody>
                {loading ? (
                  <tr>
                    <td colSpan={7} className="px-4 py-12 text-center text-muted-foreground">
                      加载中...
                    </td>
                  </tr>
                ) : items.length === 0 ? (
                  <tr>
                    <td colSpan={7} className="px-4 py-12 text-center text-muted-foreground bg-gray-50 dark:bg-gray-900/20">
                      <div className="flex flex-col items-center gap-3">
                        <BiBlock className="text-4xl text-gray-300 dark:text-gray-600" />
                        <p className="text-sm">还没有拉黑任何岗位</p>
                      </div>
                    </td>
                  </tr>
                ) : (
                  items.map((it, idx) => (
                    <tr
                      key={it.id}
                      className={`transition-colors border-b border-gray-200 last:border-b-0 dark:border-gray-700 ${
                        idx % 2 === 0
                          ? "bg-white hover:bg-blue-50/50 dark:bg-blacksection dark:hover:bg-blue-950/20"
                          : "bg-gray-50/50 hover:bg-blue-50/50 dark:bg-gray-900/20 dark:hover:bg-blue-950/20"
                      }`}
                    >
                      <td className="px-3 py-3 text-sm leading-6 align-top">
                        <div className="truncate" title={it.companyName || "-"}>
                          {it.companyName || "-"}
                        </div>
                      </td>
                      <td className="px-3 py-3 text-sm leading-6 align-top">
                        <div className="truncate font-medium" title={it.jobName || "-"}>
                          {it.jobName || "-"}
                        </div>
                      </td>
                      <td className="px-3 py-3 text-sm leading-6 whitespace-nowrap align-top">
                        <div className="truncate" title={it.salary || "-"}>
                          {it.salary || "-"}
                        </div>
                      </td>
                      <td className="hidden px-3 py-3 text-sm leading-6 whitespace-nowrap align-top sm:table-cell">
                        <div className="truncate" title={it.location || "-"}>
                          {it.location || "-"}
                        </div>
                      </td>
                      <td className="hidden px-3 py-3 text-sm leading-6 align-top lg:table-cell">
                        <div className="truncate" title={`${it.experience || "-"} / ${it.degree || "-"}`}>
                          {it.experience || "-"} / {it.degree || "-"}
                        </div>
                      </td>
                      <td className="hidden px-3 py-3 text-xs leading-6 align-top tabular-nums md:table-cell">
                        <div className="truncate whitespace-nowrap">{formatDateTime(it.blockedAt)}</div>
                      </td>
                      <td className="px-2 py-3 align-top">
                        <div className="flex items-center justify-end">
                          <button
                            type="button"
                            onClick={() => releaseJob(it)}
                            disabled={releasingId === it.id}
                            className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-sm text-primary transition-colors hover:bg-secondary disabled:opacity-40"
                            title="释放该岗位，恢复正常展示"
                          >
                            <BiCheckCircle /> {releasingId === it.id ? "释放中..." : "释放"}
                          </button>
                        </div>
                      </td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </div>
        </CardContent>
      </Card>
    </div>
  )
}
