'use client'

import { useEffect, useState } from 'react'
import { History, MessageSquare, Plus, Trash2, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { API_BASE } from '@/lib/api'
import { AUTH_CSRF_HEADER, AUTH_CSRF_VALUE } from '@/lib/auth'
import { type SessionSummary } from './advisor-types'
import { date, iconAction, input } from './career'

const csrfHeaders = { 'Content-Type': 'application/json', [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE }

export function AdvisorHistoryDrawer({
  open, onClose, sessions, activeSessionId, agentEnabled, dailyBudget, todayTokens,
  onSelectSession, onNewChat, onDeleteSession, onBudgetUpdated, onAgentEnabledUpdated,
}: {
  open: boolean
  onClose: () => void
  sessions: SessionSummary[]
  activeSessionId: string | null
  agentEnabled: boolean
  dailyBudget: number
  todayTokens: number
  onSelectSession: (id: string) => void
  onNewChat: () => void
  onDeleteSession: (id: string) => Promise<void>
  onBudgetUpdated: (next: number) => void
  onAgentEnabledUpdated: (next: boolean) => void
}) {
  const [budgetDraft, setBudgetDraft] = useState(String(dailyBudget))
  const [savingBudget, setSavingBudget] = useState(false)
  const [togglingAgent, setTogglingAgent] = useState(false)
  const [savedHint, setSavedHint] = useState(false)

  useEffect(() => {
    setBudgetDraft(String(dailyBudget))
  }, [dailyBudget])

  useEffect(() => {
    if (!open) return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !e.defaultPrevented) onClose()
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [open, onClose])

  if (!open) return null

  async function toggleAgentEnabled() {
    if (togglingAgent) return
    setTogglingAgent(true)
    try {
      const next = !agentEnabled
      const res = await fetch(`${API_BASE}/api/agent/settings`, {
        method: 'PUT',
        headers: csrfHeaders,
        body: JSON.stringify({ agentEnabled: next }),
      })
      if (res.ok) {
        const d = await res.json()
        onAgentEnabledUpdated(Boolean(d.agentEnabled ?? next))
      }
    } finally {
      setTogglingAgent(false)
    }
  }

  async function saveBudget() {
    setSavingBudget(true); setSavedHint(false)
    try {
      const parsed = Math.max(0, Number(budgetDraft) || 0)
      const res = await fetch(`${API_BASE}/api/agent/settings`, {
        method: 'PUT',
        headers: csrfHeaders,
        body: JSON.stringify({ dailyTokenBudget: parsed }),
      })
      if (res.ok) {
        const d = await res.json()
        onBudgetUpdated(Number(d.dailyTokenBudget ?? parsed))
        setSavedHint(true)
        setTimeout(() => setSavedHint(false), 2000)
      }
    } finally {
      setSavingBudget(false)
    }
  }

  return (
    <div className="fixed inset-0 z-50 flex justify-end bg-foreground/25 backdrop-blur-[1px]" onClick={e => { if (e.target === e.currentTarget) onClose() }}>
      <aside aria-label="历史对话" className="flex h-full w-[min(92vw,380px)] flex-col border-l border-border bg-card shadow-2xl">
        <header className="flex items-center justify-between border-b border-border px-5 py-4">
          <div className="flex items-center gap-2 text-sm font-semibold text-foreground">
            <History size={16} className="text-primary" />
            历史对话
          </div>
          <div className="flex items-center gap-1.5">
            <Button size="sm" variant="ghost" className="h-7 px-2.5 text-xs text-primary" onClick={() => { onNewChat(); onClose() }}>
              <Plus size={13} />新对话
            </Button>
            <button type="button" className={iconAction} aria-label="关闭历史对话" onClick={onClose}>
              <X size={16} />
            </button>
          </div>
        </header>

        <div className="flex-1 overflow-y-auto p-3">
          {sessions.length > 0 ? (
            <div className="space-y-1">
              {sessions.map(s => (
                <div
                  key={s.id}
                  className={
                    'group flex items-center justify-between gap-2 rounded-xl px-3 py-2.5 transition-colors ' +
                    (activeSessionId === s.id ? 'bg-primary/10 text-primary' : 'hover:bg-muted/70 text-foreground')
                  }
                >
                  <button
                    type="button"
                    className="min-w-0 flex-1 text-left"
                    onClick={() => { onSelectSession(s.id); onClose() }}
                  >
                    <div className="privacy-mask truncate text-sm font-medium">{s.title}</div>
                    <div className="mt-0.5 text-[11px] tabular-nums text-muted-foreground">
                      {date(s.updatedAt)} · {s.messageCount} 条消息
                    </div>
                  </button>
                  <button
                    type="button"
                    aria-label="删除对话"
                    className={iconAction + ' h-7 w-7 opacity-60 hover:text-rose-600 hover:opacity-100'}
                    onClick={() => void onDeleteSession(s.id)}
                  >
                    <Trash2 size={13} />
                  </button>
                </div>
              ))}
            </div>
          ) : (
            <div className="flex flex-col items-center justify-center gap-2 py-16 text-center text-xs text-muted-foreground">
              <MessageSquare size={22} className="opacity-40" />
              <span>暂无历史对话记录</span>
            </div>
          )}
        </div>

        <footer className="space-y-3 border-t border-border bg-muted/25 px-5 py-4">
          <div className="flex items-center justify-between gap-2 text-xs">
            <div>
              <div className="font-medium text-foreground">参谋 AI 对话开关</div>
              <div className="text-[11px] text-muted-foreground">关闭后绝不外发模型请求，本机资料仍可用</div>
            </div>
            <Button
              type="button"
              size="sm"
              variant={agentEnabled ? 'outline' : 'default'}
              className="h-7 shrink-0 px-2.5 text-xs"
              disabled={togglingAgent}
              onClick={() => void toggleAgentEnabled()}
            >
              {agentEnabled ? '已启用' : '启用对话'}
            </Button>
          </div>
          <div className="space-y-2 border-t border-border/70 pt-3">
            <div className="flex items-center justify-between text-xs">
              <span className="font-medium text-foreground">参谋每日 Token 上限</span>
              <span className="tabular-nums text-muted-foreground">今日已用 {todayTokens.toLocaleString()}</span>
            </div>
            <div className="flex items-center gap-2">
              <input
                type="number"
                min={0}
                step={10000}
                aria-label="参谋每日 Token 上限"
                className={input + ' h-8 py-1 text-xs tabular-nums'}
                value={budgetDraft}
                onChange={e => setBudgetDraft(e.target.value)}
              />
              <Button type="button" size="sm" variant="outline" className="h-8 shrink-0 text-xs" disabled={savingBudget} onClick={() => void saveBudget()}>
                {savedHint ? '已保存' : '保存'}
              </Button>
            </div>
            <p className="text-[11px] text-muted-foreground">填 0 表示关闭硬预算限制，默认 200,000。</p>
          </div>
        </footer>
      </aside>
    </div>
  )
}
