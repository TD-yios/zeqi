'use client'

import { useState } from 'react'
import {
  Activity,
  BarChart3,
  Coins,
  Layers,
  RefreshCw,
  Sparkles,
  Trash2,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { API_BASE } from '@/lib/api'
import { formatCurrencyMap, formatTokenCount, type UsageSummary } from './ai-routing-types'

interface AiUsageLedgerTabProps {
  usage: UsageSummary | null
  loading: boolean
  onRefresh: () => void
}

export default function AiUsageLedgerTab({ usage, loading, onRefresh }: AiUsageLedgerTabProps) {
  const [confirmClearOpen, setConfirmClearOpen] = useState(false)
  const [clearing, setClearing] = useState(false)
  const [notice, setNotice] = useState<string | null>(null)

  const handleClear = async () => {
    setClearing(true)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/usage`, { method: 'DELETE' })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setNotice('已清空本地 AI 用量账本记录')
        onRefresh()
      } else {
        setNotice(data.message || '清空本地记录失败')
      }
    } catch {
      setNotice('无法连接后端服务，清空失败')
    } finally {
      setClearing(false)
      setConfirmClearOpen(false)
    }
  }

  const today = usage?.today
  const d7 = usage?.days7
  const d30 = usage?.days30
  const maxSceneTokens = Math.max(1, ...(usage?.byScene?.map((s) => s.totalTokens) ?? [1]))

  const cacheRate = (total: number, cached: number) => {
    if (!total || total <= 0 || !cached || cached <= 0) return '0%'
    return `${Math.min(100, Math.round((cached / total) * 100))}%`
  }

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
        <span className="inline-flex items-center gap-1.5">
          <Sparkles className="h-3.5 w-3.5 text-primary" />
          仅记录在本机（自动保留最近 180 天，按实际调用次数与 Token 如实统计，人民币与美元分开显示）
        </span>
        <div className="flex items-center gap-2">
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={loading}
            onClick={onRefresh}
            className="h-7 px-2.5 text-xs"
          >
            <RefreshCw className={`mr-1 h-3 w-3 ${loading ? 'animate-spin' : ''}`} />
            刷新
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={clearing || !d30 || d30.calls === 0}
            onClick={() => setConfirmClearOpen(true)}
            className="h-7 px-2.5 text-xs text-rose-600 dark:text-rose-400 border-rose-500/30 hover:bg-rose-500/10"
          >
            <Trash2 className="mr-1 h-3 w-3" />
            清空本地记录
          </Button>
        </div>
      </div>

      {notice && (
        <div className="rounded-xl border border-emerald-500/30 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-800 dark:text-emerald-200">
          {notice}
        </div>
      )}

      {/* 顶部三窗口统计卡 */}
      <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
        <div className="rounded-xl border border-slate-200/90 dark:border-white/10 bg-white dark:bg-white/[0.02] p-3.5 space-y-1">
          <div className="flex items-center justify-between text-xs text-muted-foreground">
            <span>今日消耗</span>
            <Activity className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
          </div>
          <div className="text-lg font-bold tabular-nums text-foreground privacy-mask">
            {formatTokenCount(today?.totalTokens ?? 0)} <span className="text-xs font-normal text-muted-foreground">tokens</span>
          </div>
          <div className="text-[11px] text-muted-foreground tabular-nums privacy-mask">
            {today?.calls ?? 0} 次调用 · 缓存命中 {cacheRate(today?.promptTokens ?? 0, today?.cachedTokens ?? 0)} · {formatCurrencyMap(today?.costByCurrency)}
          </div>
        </div>

        <div className="rounded-xl border border-slate-200/90 dark:border-white/10 bg-white dark:bg-white/[0.02] p-3.5 space-y-1">
          <div className="flex items-center justify-between text-xs text-muted-foreground">
            <span>近 7 天消耗</span>
            <BarChart3 className="h-3.5 w-3.5 text-sky-600 dark:text-sky-400" />
          </div>
          <div className="text-lg font-bold tabular-nums text-foreground privacy-mask">
            {formatTokenCount(d7?.totalTokens ?? 0)} <span className="text-xs font-normal text-muted-foreground">tokens</span>
          </div>
          <div className="text-[11px] text-muted-foreground tabular-nums privacy-mask">
            {d7?.calls ?? 0} 次调用 · 成功率 {Math.round((d7?.successRate ?? 1) * 100)}% · {formatCurrencyMap(d7?.costByCurrency)}
          </div>
        </div>

        <div className="rounded-xl border border-slate-200/90 dark:border-white/10 bg-white dark:bg-white/[0.02] p-3.5 space-y-1">
          <div className="flex items-center justify-between text-xs text-muted-foreground">
            <span>近 30 天消耗</span>
            <Coins className="h-3.5 w-3.5 text-amber-600 dark:text-amber-400" />
          </div>
          <div className="text-lg font-bold tabular-nums text-foreground privacy-mask">
            {formatTokenCount(d30?.totalTokens ?? 0)} <span className="text-xs font-normal text-muted-foreground">tokens</span>
          </div>
          <div className="text-[11px] text-muted-foreground tabular-nums privacy-mask">
            {d30?.calls ?? 0} 次调用 · 兜底 {d30?.fallbackCalls ?? 0} 次 · {formatCurrencyMap(d30?.costByCurrency)}
          </div>
        </div>
      </div>

      {/* 按场景 & 按渠道分布 */}
      {(!usage || (usage.byScene.length === 0 && usage.byProvider.length === 0)) ? (
        <div className="rounded-xl border border-dashed border-slate-300 dark:border-white/15 py-8 text-center text-xs text-muted-foreground">
          近 30 天尚无 AI 调用记录；后续使用深度研判、联网背调、简历优化或沟通草稿后，消耗将自动透明汇总在此。
        </div>
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
          <div className="rounded-xl border border-slate-200/90 dark:border-white/10 bg-white dark:bg-white/[0.02] p-4 space-y-3">
            <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
              <Layers className="h-3.5 w-3.5 text-primary" />
              <span>按场景分布（近 30 天）</span>
            </div>
            <div className="space-y-2.5 text-xs">
              {usage.byScene.map((item) => {
                const pct = Math.max(4, Math.round((item.totalTokens / maxSceneTokens) * 100))
                return (
                  <div key={item.sceneKey} className="space-y-1">
                    <div className="flex items-center justify-between gap-2">
                      <span className="truncate font-medium text-foreground/90">{item.displayName}</span>
                      <span className="shrink-0 text-[11px] text-muted-foreground tabular-nums privacy-mask">
                        {formatTokenCount(item.totalTokens)} ({item.calls}次)
                      </span>
                    </div>
                    <div className="h-1.5 rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                      <div className="h-full rounded-full bg-primary/80 transition-all" style={{ width: `${pct}%` }} />
                    </div>
                  </div>
                )
              })}
            </div>
          </div>

          <div className="rounded-xl border border-slate-200/90 dark:border-white/10 bg-white dark:bg-white/[0.02] p-4 space-y-3">
            <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
              <BarChart3 className="h-3.5 w-3.5 text-primary" />
              <span>按模型渠道分布（近 30 天）</span>
            </div>
            <div className="divide-y divide-slate-100 dark:divide-white/[0.07] text-xs">
              {usage.byProvider.map((item) => (
                <div key={item.providerId} className="py-2 first:pt-0 last:pb-0 flex items-center justify-between gap-3">
                  <div className="min-w-0">
                    <div className="font-medium text-foreground truncate">{item.providerName}</div>
                    <div className="text-[11px] text-muted-foreground tabular-nums">
                      {item.calls} 次调用 · 成功 {item.successCalls} 次{item.fallbackCalls > 0 ? ` · 兜底承接 ${item.fallbackCalls} 次` : ''}
                    </div>
                  </div>
                  <div className="text-right shrink-0 tabular-nums privacy-mask">
                    <div className="font-semibold text-foreground">{formatTokenCount(item.totalTokens)}</div>
                    <div className="text-[11px] text-muted-foreground">{formatCurrencyMap(item.costByCurrency)}</div>
                  </div>
                </div>
              ))}
            </div>
          </div>
        </div>
      )}

      <ConfirmDialog
        open={confirmClearOpen}
        onClose={() => setConfirmClearOpen(false)}
        onConfirm={() => void handleClear()}
        tone="danger"
        title="清空本地 AI 用量记录"
        description="将清空本地 SQLite 中的历史 Token 统计明细，不会影响任何已配置的模型渠道或路由规则。确认继续？"
        confirmLabel={clearing ? '清空中...' : '确认清空'}
      />
    </div>
  )
}
