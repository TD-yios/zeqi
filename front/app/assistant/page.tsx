'use client'

import Link from 'next/link'
import { useCallback, useEffect, useRef, useState } from 'react'
import {
  ArrowUpRight, BookUser, BriefcaseBusiness, ChevronDown, FileEdit,
  History, Loader2, MessageSquareText, Plus, Send, Settings2, Sparkles, Square, X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Switch } from '@/components/ui/switch'
import { API_BASE } from '@/lib/api'
import { AUTH_CSRF_HEADER, AUTH_CSRF_VALUE } from '@/lib/auth'
import { isImeSafeEnter } from '@/lib/utils'
import { AdvisorCardList } from './AdvisorCards'
import { AdvisorHistoryDrawer } from './AdvisorHistoryDrawer'
import { ProfileDrawer } from './ProfileDrawer'
import {
  type AgentCard, type ChatContextAttachment, type ChatMessageDto,
  type ProposalDto, type SessionDetail, type ToolTrace, type TurnResult, type WorkbenchBrief,
} from './advisor-types'
import { card, input, secondary } from './career'

const csrfHeaders = { 'Content-Type': 'application/json', [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE }

const QUICK_SCENES = [
  {
    label: '帮我挑岗位',
    sceneHint: 'RECOMMEND_JOBS',
    localFree: true,
    prompt: '帮我从本地岗位库里挑出最值得优先投递的 3 个岗位，结合我的简历说明原因和需要注意的风险。',
  },
  {
    label: '帮我改简历',
    sceneHint: 'TAILOR_RESUME',
    localFree: false,
    prompt: '请先阅读我的当前简历，告诉我最值得优化的 3 处重点，或者结合我的高分岗位帮我定改简历方向。',
  },
  {
    label: '准备面试',
    sceneHint: 'INTERVIEW_PREP',
    localFree: false,
    prompt: '请结合我的简历、已确认经历和最近的求职进展，帮我梳理最可能被问到的高频面试追问与回答思路。',
  },
  {
    label: '求职复盘',
    sceneHint: 'REVIEW_PROGRESS',
    localFree: false,
    prompt: '帮我看看最近的求职方向、岗位行情和投递进展，指出最值得调整的下一步行动。',
  },
] as const

type PendingSend = {
  text: string
  ctx: ChatContextAttachment | null
  clearDraft: boolean
}

function ToolTraceRow({ traces }: { traces: ToolTrace[] }) {
  const [open, setOpen] = useState(false)
  if (!traces.length) return null
  return (
    <div className="mb-1.5">
      <button
        type="button"
        onClick={() => setOpen(!open)}
        className="inline-flex items-center gap-1 rounded-full bg-muted/70 px-2.5 py-0.5 text-[11px] text-muted-foreground transition-colors hover:bg-muted hover:text-foreground"
      >
        <Sparkles size={11} className="text-primary" />
        已核对 {traces.length} 项本地资料
        <ChevronDown size={11} className={open ? 'rotate-180' : ''} />
      </button>
      {open && (
        <div className="mt-1.5 flex flex-wrap gap-1.5">
          {traces.map((t, idx) => (
            <span key={`${t.toolName}-${idx}`} className="rounded-md border border-border/70 bg-card px-2 py-0.5 text-[11px] tabular-nums text-muted-foreground">
              {t.label} · {t.ok ? `${t.elapsedMs}ms` : '跳过'}
            </span>
          ))}
        </div>
      )}
    </div>
  )
}

export default function AdvisorPage() {
  const [brief, setBrief] = useState<WorkbenchBrief | null>(null)
  const [loading, setLoading] = useState(true)
  const [profileOpen, setProfileOpen] = useState(false)
  const [historyOpen, setHistoryOpen] = useState(false)
  const [settingsOpen, setSettingsOpen] = useState(false)

  const [sessionId, setSessionId] = useState<string | null>(null)
  const [messages, setMessages] = useState<ChatMessageDto[]>([])
  const [proposalsById, setProposalsById] = useState<Record<string, ProposalDto>>({})

  const [draft, setDraft] = useState('')
  const [context, setContext] = useState<ChatContextAttachment | null>(null)
  const [enablingAgent, setEnablingAgent] = useState(false)
  const [pendingSend, setPendingSend] = useState<PendingSend | null>(null)
  const [budgetDraft, setBudgetDraft] = useState('200000')
  const [savingBudget, setSavingBudget] = useState(false)
  const [budgetSavedHint, setBudgetSavedHint] = useState(false)

  const [streaming, setStreaming] = useState(false)
  const [streamText, setStreamText] = useState('')
  const [streamTraces, setStreamTraces] = useState<ToolTrace[]>([])
  const [streamCards, setStreamCards] = useState<AgentCard[]>([])
  const [error, setError] = useState('')

  const activeRunId = useRef<string | null>(null)
  const abortRef = useRef<AbortController | null>(null)
  const bottomRef = useRef<HTMLDivElement>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)
  const settingsRef = useRef<HTMLDivElement>(null)
  const scrollBehaviorRef = useRef<'smooth' | 'auto'>('smooth')

  const loadWorkbench = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/agent/workbench`, { cache: 'no-store' })
      if (res.ok) {
        const raw = await res.json()
        if (raw && typeof raw.greeting === 'string') {
          setBrief({
            ...raw,
            highlights: Array.isArray(raw.highlights) ? raw.highlights : [],
            recentProgress: Array.isArray(raw.recentProgress) ? raw.recentProgress : [],
            recentSessions: Array.isArray(raw.recentSessions) ? raw.recentSessions : [],
          })
          if (typeof raw.dailyTokenBudget === 'number') {
            setBudgetDraft(String(raw.dailyTokenBudget))
          }
        }
      }
    } catch {
      // 0-Key / 服务启动瞬态错误静默降级，界面不崩
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    const params = new URLSearchParams(window.location.search)
    if (params.get('tab') === 'memory' || params.get('view') === 'profile') {
      setProfileOpen(true)
    }
    void loadWorkbench()
  }, [loadWorkbench])

  useEffect(() => {
    if (!settingsOpen) return
    const onOutside = (e: MouseEvent) => {
      if (settingsRef.current && !settingsRef.current.contains(e.target as Node)) {
        setSettingsOpen(false)
      }
    }
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setSettingsOpen(false)
    }
    document.addEventListener('mousedown', onOutside)
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('mousedown', onOutside)
      document.removeEventListener('keydown', onKey)
    }
  }, [settingsOpen])

  useEffect(() => {
    if (messages.length > 0 || streaming) {
      const behavior = scrollBehaviorRef.current
      scrollBehaviorRef.current = 'smooth'
      bottomRef.current?.scrollIntoView({ behavior, block: 'end' })
    }
  }, [messages.length, streamText, streamCards.length, streaming])

  async function openSession(id: string) {
    setError('')
    try {
      const res = await fetch(`${API_BASE}/api/agent/sessions/${id}`, { cache: 'no-store' })
      if (!res.ok) throw new Error()
      const det: SessionDetail = await res.json()
      scrollBehaviorRef.current = 'auto'
      setSessionId(det.session.id)
      setMessages(det.messages || [])
      const map: Record<string, ProposalDto> = {}
      for (const p of det.proposals || []) map[p.id] = p
      setProposalsById(map)
    } catch {
      setError('未能加载该历史对话，请稍后重试。')
    }
  }

  async function deleteSession(id: string) {
    await fetch(`${API_BASE}/api/agent/sessions/${id}`, { method: 'DELETE', headers: csrfHeaders }).catch(() => {})
    if (sessionId === id) startNewChat()
    await loadWorkbench()
  }

  function startNewChat() {
    cancelStreaming()
    setSessionId(null)
    setMessages([])
    setProposalsById({})
    setContext(null)
    setError('')
  }

  function cancelStreaming() {
    if (activeRunId.current) {
      const rid = activeRunId.current
      activeRunId.current = null
      void fetch(`${API_BASE}/api/agent/chat/${rid}/cancel`, { method: 'POST', headers: csrfHeaders }).catch(() => {})
    }
    abortRef.current?.abort()
    abortRef.current = null
    setStreaming(false)
  }

  async function updateAgentEnabled(next: boolean): Promise<boolean> {
    if (enablingAgent) return false
    setEnablingAgent(true)
    try {
      const res = await fetch(`${API_BASE}/api/agent/settings`, {
        method: 'PUT',
        headers: csrfHeaders,
        body: JSON.stringify({ agentEnabled: next }),
      })
      if (res.ok) {
        const d = await res.json().catch(() => ({}))
        const resolved = Boolean(d.agentEnabled ?? next)
        setBrief(prev => prev ? { ...prev, agentEnabled: resolved } : prev)
        return true
      }
      return false
    } finally {
      setEnablingAgent(false)
    }
  }

  async function saveBudget() {
    if (savingBudget) return
    setSavingBudget(true)
    setBudgetSavedHint(false)
    try {
      const parsed = Math.max(0, Number(budgetDraft) || 0)
      const res = await fetch(`${API_BASE}/api/agent/settings`, {
        method: 'PUT',
        headers: csrfHeaders,
        body: JSON.stringify({ dailyTokenBudget: parsed }),
      })
      if (res.ok) {
        const d = await res.json().catch(() => ({}))
        const resolved = Number(d.dailyTokenBudget ?? parsed)
        setBrief(prev => prev ? { ...prev, dailyTokenBudget: resolved } : prev)
        setBudgetDraft(String(resolved))
        setBudgetSavedHint(true)
        setTimeout(() => setBudgetSavedHint(false), 2000)
      }
    } finally {
      setSavingBudget(false)
    }
  }

  async function executeSendMessage(text: string, ctx: ChatContextAttachment | null, clearDraft: boolean) {
    if (!text || streaming) return

    setError('')
    if (clearDraft) {
      setDraft('')
      if (context) setContext(null)
    }
    setStreaming(true)
    setStreamText('')
    setStreamTraces([])
    setStreamCards([])

    const optimisticUser: ChatMessageDto = {
      id: 'tmp-u-' + Date.now(),
      sessionId: sessionId || '',
      role: 'user',
      content: text,
      traces: [],
      cards: [],
      createdAt: new Date().toISOString(),
    }
    setMessages(prev => [...prev, optimisticUser])

    const controller = new AbortController()
    abortRef.current = controller
    const body = {
      sessionId,
      message: text,
      sceneHint: ctx?.sceneHint || null,
      platform: ctx?.platform || null,
      jobId: ctx?.jobId || null,
      trackId: ctx?.trackId || null,
      resumeId: ctx?.resumeId || null,
      workspaceId: ctx?.workspaceId || null,
      expectedUpdatedAt: ctx?.expectedUpdatedAt || null,
      questionId: ctx?.questionId || null,
    }

    try {
      const res = await fetch(`${API_BASE}/api/agent/chat/stream`, {
        method: 'POST',
        headers: { ...csrfHeaders, Accept: 'text/event-stream' },
        body: JSON.stringify(body),
        signal: controller.signal,
      })
      if (!res.ok) {
        const errObj = await res.json().catch(() => ({}))
        throw new Error(errObj.message || '参谋暂时无法响应，请稍后重试。')
      }
      const reader = res.body?.getReader()
      if (!reader) throw new Error('流式连接中断')

      const decoder = new TextDecoder()
      let buffer = ''
      let doneResult: TurnResult | null = null

      const processBlock = (rawBlock: string) => {
        let evName = 'message'
        const dataLines: string[] = []
        for (const line of rawBlock.split(/\r?\n/)) {
          if (line.startsWith('event:')) evName = line.slice(6).trim()
          else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim())
        }
        const dataStr = dataLines.join('\n')
        if (!dataStr) return
        try {
          const parsed = JSON.parse(dataStr)
          if (evName === 'start' && parsed.runId) {
            activeRunId.current = String(parsed.runId)
          } else if (evName === 'trace') {
            setStreamTraces(prev => [...prev, parsed as ToolTrace])
          } else if (evName === 'card') {
            setStreamCards(prev => [...prev, parsed as AgentCard])
          } else if (evName === 'delta' && parsed.text) {
            setStreamText(prev => prev + String(parsed.text))
          } else if (evName === 'done') {
            doneResult = parsed as TurnResult
          } else if (evName === 'error') {
            setError(parsed.message || '参谋处理失败')
          }
        } catch {}
      }

      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })
        const parts = buffer.split(/\r?\n\r?\n/)
        buffer = parts.pop() || ''
        for (const p of parts) if (p.trim()) processBlock(p)
      }
      if (buffer.trim()) processBlock(buffer)

      if (doneResult) {
        const r = doneResult as TurnResult
        setSessionId(r.sessionId)
        if (!r.cancelled && (r.reply || r.cards.length > 0)) {
          setMessages(prev => [
            ...prev,
            {
              id: r.messageId || ('msg-' + Date.now()),
              sessionId: r.sessionId,
              role: 'assistant',
              content: r.reply,
              traces: r.traces || [],
              cards: r.cards || [],
              tierUsed: r.tierUsed,
              modelUsed: r.modelUsed,
              createdAt: new Date().toISOString(),
            },
          ])
        }
        if (r.warning && !r.cancelled) {
          setError(r.warning)
        }
        void loadWorkbench()
      }
    } catch (e) {
      if ((e as Error)?.name !== 'AbortError') {
        setError((e as Error)?.message || '连接中断，请稍后重试。')
      }
    } finally {
      activeRunId.current = null
      abortRef.current = null
      setStreaming(false)
      setStreamText('')
      setStreamTraces([])
      setStreamCards([])
    }
  }

  function sendMessage(overrideText?: string, overrideCtx?: ChatContextAttachment | null) {
    const text = (overrideText ?? draft).trim()
    if (!text || streaming) return
    const ctx = overrideCtx !== undefined ? overrideCtx : context
    const clearDraft = overrideText === undefined

    // AI 模型已配置但参谋开关处于关闭状态时：本地免费挑岗直接走 0-Token 通道；其余需要模型的操作先弹轻确认，取消零消耗零留痕
    if (brief?.aiConfigured && brief.agentEnabled === false && ctx?.sceneHint !== 'RECOMMEND_JOBS') {
      setPendingSend({ text, ctx, clearDraft })
      return
    }
    void executeSendMessage(text, ctx, clearDraft)
  }

  async function confirmEnableAndSend() {
    if (!pendingSend) return
    const pending = pendingSend
    const ok = await updateAgentEnabled(true)
    setPendingSend(null)
    if (ok) {
      void executeSendMessage(pending.text, pending.ctx, pending.clearDraft)
    } else {
      setError('未能开启参谋对话，请稍后重试。')
    }
  }

  const inConversation = messages.length > 0 || streaming
  const showLocalFreeTag = Boolean(brief && (!brief.aiConfigured || brief.agentEnabled === false))

  const composerForm = (
    <form
      className={card + (inConversation ? ' mt-3 shrink-0 bg-card/95 p-3 shadow-md backdrop-blur-md' : ' bg-card/95 p-3 shadow-sm')}
      onSubmit={e => { e.preventDefault(); sendMessage() }}
    >
      {context && (
        <div className="mb-2 flex items-center gap-1.5">
          <span className="privacy-mask inline-flex items-center gap-1.5 rounded-full bg-primary/10 px-2.5 py-0.5 text-xs text-primary">
            已关联：{context.label}
            <button type="button" aria-label="移除关联上下文" onClick={() => setContext(null)}>
              <X size={12} />
            </button>
          </span>
        </div>
      )}
      <div className="flex items-end gap-2">
        <textarea
          ref={inputRef}
          rows={2}
          maxLength={2000}
          aria-label="向择栖参谋提问"
          placeholder="想解决什么求职问题？可以直接告诉我，例如「帮我挑 3 个最值得投的岗位」或「帮我改简历」…"
          className="privacy-mask max-h-36 min-h-[44px] flex-1 resize-none bg-transparent px-1.5 py-1 text-sm leading-6 text-foreground outline-none placeholder:text-muted-foreground"
          value={draft}
          onChange={e => setDraft(e.target.value)}
          onKeyDown={e => {
            if (isImeSafeEnter(e) && !e.shiftKey) {
              e.preventDefault()
              sendMessage()
            }
          }}
        />
        {streaming ? (
          <Button type="button" size="sm" variant="outline" className="h-9 shrink-0 gap-1.5 text-xs" onClick={cancelStreaming}>
            <Square size={12} />停止
          </Button>
        ) : (
          <Button type="submit" size="sm" className="h-9 shrink-0 gap-1.5 px-4 text-xs" disabled={!draft.trim()}>
            <Send size={13} />发送
          </Button>
        )}
      </div>
    </form>
  )

  return (
    <div
      className={
        inConversation
          ? 'mx-auto flex h-[calc(100vh-3.5rem)] max-w-4xl flex-col overflow-hidden pb-2'
          : 'mx-auto max-w-4xl pb-12'
      }
    >
      {/* 顶栏：极简一排，历史对话、我的资料与参谋设置收在右上角 */}
      <header className="flex shrink-0 flex-wrap items-center justify-between gap-3 pb-4">
        <div className="flex items-center gap-3">
          <span className="flex h-10 w-10 items-center justify-center rounded-xl border border-primary/15 bg-primary/10 text-primary">
            <Sparkles size={19} />
          </span>
          <div>
            <h1 className="text-lg font-semibold tracking-tight text-foreground">择栖参谋</h1>
            <p className="text-xs text-muted-foreground">理解你的目标，帮你挑岗位、改简历、准备面试</p>
          </div>
        </div>
        <div className="flex items-center gap-2">
          {inConversation && (
            <Button type="button" size="sm" variant="ghost" className={secondary + ' h-8 text-xs'} onClick={startNewChat}>
              <Plus size={14} />新对话
            </Button>
          )}
          <Button
            type="button"
            size="sm"
            variant="ghost"
            className={secondary + ' h-8 text-xs'}
            onClick={() => setHistoryOpen(true)}
          >
            <History size={14} />历史对话
            {(brief?.recentSessions?.length ?? 0) > 0 && (
              <span className="text-[11px] tabular-nums text-muted-foreground">{brief!.recentSessions.length}</span>
            )}
          </Button>
          <Button
            type="button"
            size="sm"
            variant="ghost"
            className={secondary + ' h-8 text-xs'}
            onClick={() => setProfileOpen(true)}
          >
            <BookUser size={14} />我的资料
          </Button>

          {/* 独立参谋设置弹层：真 Switch 开关 + 每日预算 */}
          <div ref={settingsRef} className="relative">
            <Button
              type="button"
              size="sm"
              variant="ghost"
              aria-label="参谋设置"
              aria-expanded={settingsOpen}
              title="参谋设置"
              className={secondary + ' h-8 w-8 px-0'}
              onClick={() => setSettingsOpen(v => !v)}
            >
              <Settings2 size={15} />
            </Button>
            {settingsOpen && (
              <div
                role="region"
                aria-label="参谋设置"
                className="absolute right-0 top-10 z-40 w-80 space-y-3.5 rounded-2xl border border-border bg-card p-4 shadow-xl"
              >
                <div className="flex items-start justify-between gap-3 text-xs">
                  <div className="space-y-0.5">
                    <div className="font-medium text-foreground">参谋 AI 对话</div>
                    <p className="text-[11px] leading-4 text-muted-foreground">
                      关闭后绝不外发模型请求，本机资料与挑岗仍可用
                    </p>
                  </div>
                  <Switch
                    size="sm"
                    aria-label="参谋 AI 对话开关"
                    checked={Boolean(brief?.agentEnabled)}
                    disabled={enablingAgent}
                    onCheckedChange={checked => void updateAgentEnabled(checked)}
                  />
                </div>
                <div className="space-y-2 border-t border-border/70 pt-3">
                  <div className="flex items-center justify-between text-xs">
                    <span className="font-medium text-foreground">每日 Token 上限</span>
                    <span className="tabular-nums text-muted-foreground">
                      今日已用 {(brief?.todayAgentTokens ?? 0).toLocaleString()}
                    </span>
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
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      className="h-8 shrink-0 text-xs"
                      disabled={savingBudget}
                      onClick={() => void saveBudget()}
                    >
                      {budgetSavedHint ? '已保存' : '保存'}
                    </Button>
                  </div>
                  <p className="text-[11px] text-muted-foreground">填 0 表示关闭硬预算限制，默认 200,000。</p>
                </div>
              </div>
            )}
          </div>
        </div>
      </header>

      {/* 主体区：未开聊时自然紧凑排布（消灭中部大白洞）；开聊后锁定独立滚动视口 */}
      {!inConversation ? (
        loading && !brief ? (
          <p className="py-20 text-center text-sm text-muted-foreground">正在整理你的求职进展…</p>
        ) : (
          <div className="space-y-5 pt-1">
            <div className="space-y-1">
              <h2 className="text-xl font-semibold tracking-tight text-foreground">
                {brief?.greeting || '你好'}
              </h2>
              <p className="text-sm text-muted-foreground">
                {brief?.headline || '有什么求职问题，直接告诉我即可。'}
              </p>
            </div>

            {brief && !brief.aiConfigured && (
              <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-muted/40 px-4 py-3 text-xs">
                <span className="text-muted-foreground">
                  当前为本机 0-Key 模式：所有本地数据、简历与「我的资料」均正常可用；点「帮我挑岗位」可直接按本机规则筛选。
                </span>
                <Link href="/env-config" prefetch={false} className="inline-flex shrink-0 items-center gap-1 font-medium text-primary hover:underline">
                  前往配置模型 <ArrowUpRight size={13} />
                </Link>
              </div>
            )}

            {brief && brief.aiConfigured && brief.agentEnabled === false && (
              <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-primary/25 bg-primary/[0.04] px-4 py-3 text-xs">
                <span className="text-foreground/90">
                  AI 模型已就绪，参谋对话默认关闭以避免意外消耗额度；开启后即可进行多轮挑岗、挖经历与一岗一策改简历。
                </span>
                <Button type="button" size="sm" className="h-7 shrink-0 px-3 text-xs" disabled={enablingAgent} onClick={() => void updateAgentEnabled(true)}>
                  {enablingAgent ? '启用中…' : '启用参谋对话'}
                </Button>
              </div>
            )}

            {/* 1. 动态今日焦点卡（0 Token 本地确定性生成） */}
            {(brief?.highlights ?? []).map((h, i) => (
              <section key={i} className={card + ' flex flex-col gap-4 border-primary/20 p-5 sm:flex-row sm:items-center sm:justify-between'}>
                <div className="space-y-1">
                  <h3 className="text-base font-semibold text-foreground">{h.title}</h3>
                  <p className="text-sm leading-6 text-muted-foreground">{h.detail}</p>
                </div>
                <div className="shrink-0">
                  {h.actionType === 'CHAT_PROMPT' && h.promptText ? (
                    <Button size="sm" onClick={() => sendMessage(h.promptText!, { label: h.title, sceneHint: 'RECOMMEND_JOBS' })}>
                      {h.actionLabel} <ArrowUpRight size={14} />
                    </Button>
                  ) : (
                    <Button size="sm" asChild>
                      <Link href={h.href || '/explore'} prefetch={false}>
                        {h.actionLabel} <ArrowUpRight size={14} />
                      </Link>
                    </Button>
                  )}
                </div>
              </section>
            ))}

            {error && (
              <div role="alert" className="flex items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-card px-4 py-2 text-xs text-amber-800 dark:text-amber-300">
                <span>{error}</span>
                <button type="button" onClick={() => setError('')} aria-label="关闭提示"><X size={14} /></button>
              </div>
            )}

            {/* 2. 核心提问区 + 4 颗高频自然意图按钮紧跟焦点卡下方 */}
            <div className="space-y-3">
              {composerForm}
              <div className="grid grid-cols-2 gap-2.5 sm:grid-cols-4">
                {QUICK_SCENES.map(scene => (
                  <button
                    key={scene.label}
                    type="button"
                    onClick={() => sendMessage(scene.prompt, { label: scene.label, sceneHint: scene.sceneHint })}
                    className="flex items-center justify-center gap-1.5 rounded-xl border border-border bg-card px-3 py-2.5 text-sm font-medium text-foreground shadow-sm transition-colors hover:border-primary/40 hover:bg-primary/[0.04] hover:text-primary"
                  >
                    <MessageSquareText size={14} className="shrink-0 text-primary/80" />
                    <span>{scene.label}</span>
                    {scene.localFree && showLocalFreeTag && (
                      <span className="rounded-full bg-primary/10 px-1.5 py-0.5 text-[10px] font-medium text-primary">
                        本机免费
                      </span>
                    )}
                  </button>
                ))}
              </div>
            </div>

            {/* 3. 最近的求职进展（面试提醒 / 研判完待改简历 / 投递复盘） */}
            {(brief?.recentProgress?.length ?? 0) > 0 && (
              <section className="space-y-2.5 pt-1">
                <h3 className="px-0.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
                  最近的求职进展
                </h3>
                <div className={card + ' divide-y divide-border/70 overflow-hidden'}>
                  {(brief?.recentProgress ?? []).map((item, idx) => (
                    <div key={idx} className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5">
                      <div className="min-w-0 flex-1 space-y-0.5">
                        <div className="flex items-center gap-2 text-sm font-medium text-foreground">
                          {item.kind === 'TAILOR_PENDING'
                            ? <FileEdit size={14} className="shrink-0 text-primary" />
                            : <BriefcaseBusiness size={14} className="shrink-0 text-primary" />}
                          <span className="privacy-mask truncate">
                            {item.company}{item.title ? ` · ${item.title}` : ''}
                          </span>
                        </div>
                        <p className="privacy-mask text-xs leading-5 text-muted-foreground">{item.summary}</p>
                      </div>
                      <div className="shrink-0">
                        {item.actionType === 'CHAT_PROMPT' && item.promptText ? (
                          <Button
                            size="sm"
                            variant="ghost"
                            className="h-8 text-xs text-primary hover:bg-primary/10"
                            onClick={() => sendMessage(item.promptText!, {
                              label: `${item.company} · ${item.title}`,
                              platform: item.platform || undefined,
                              jobId: item.jobId || undefined,
                              trackId: item.trackId || undefined,
                              sceneHint: item.kind === 'TAILOR_PENDING' ? 'TAILOR_RESUME' : 'INTERVIEW_PREP',
                            })}
                          >
                            {item.actionLabel} <ArrowUpRight size={13} />
                          </Button>
                        ) : (
                          <Link
                            href={item.href || '/resumes'}
                            prefetch={false}
                            className="inline-flex h-8 items-center gap-1 rounded-md px-2.5 text-xs font-medium text-primary hover:bg-primary/10"
                          >
                            {item.actionLabel} <ArrowUpRight size={13} />
                          </Link>
                        )}
                      </div>
                    </div>
                  ))}
                </div>
              </section>
            )}
          </div>
        )
      ) : (
        <>
          <div className="min-h-0 flex-1 overflow-y-auto pr-1 pt-2 pb-4">
            <div className="space-y-5 pb-10">
              {messages.map(msg => (
                <div key={msg.id} className={msg.role === 'user' ? 'flex justify-end' : 'space-y-2'}>
                  {msg.role === 'user' ? (
                    <div className="privacy-mask max-w-[82%] whitespace-pre-wrap break-words rounded-2xl rounded-tr-sm border border-primary/20 bg-primary/[0.09] px-4 py-2.5 text-sm leading-6 text-foreground shadow-2xs">
                      {msg.content}
                    </div>
                  ) : (
                    <div className="space-y-2">
                      <ToolTraceRow traces={msg.traces} />
                      {msg.content && (
                        <div className={card + ' privacy-mask whitespace-pre-wrap break-words px-5 py-4 text-sm leading-7 text-foreground'}>
                          {msg.content}
                        </div>
                      )}
                      <AdvisorCardList
                        cards={msg.cards}
                        proposalsById={proposalsById}
                        onTailorJob={(promptText, ctx) => sendMessage(promptText, ctx)}
                        onReplyPrompt={(prefix, ctx) => {
                          setDraft(prefix)
                          if (ctx) setContext(ctx)
                          inputRef.current?.focus()
                        }}
                        onProposalUpdated={updated => {
                          setProposalsById(prev => ({ ...prev, [updated.id]: updated }))
                          void loadWorkbench()
                        }}
                      />
                    </div>
                  )}
                </div>
              ))}

              {streaming && (
                <div className="space-y-2">
                  <ToolTraceRow traces={streamTraces} />
                  <div className={card + ' px-5 py-4 text-sm leading-7 text-foreground'}>
                    {streamText ? (
                      <div className="privacy-mask whitespace-pre-wrap break-words">{streamText}</div>
                    ) : (
                      <span className="inline-flex items-center gap-2 text-xs text-muted-foreground">
                        <Loader2 size={14} className="animate-spin text-primary" />
                        正在查阅本机资料并思考回复…
                      </span>
                    )}
                  </div>
                  <AdvisorCardList
                    cards={streamCards}
                    proposalsById={proposalsById}
                    onTailorJob={(promptText, ctx) => sendMessage(promptText, ctx)}
                    onReplyPrompt={(prefix, ctx) => {
                      setDraft(prefix)
                      if (ctx) setContext(ctx)
                      inputRef.current?.focus()
                    }}
                    onProposalUpdated={updated => {
                      setProposalsById(prev => ({ ...prev, [updated.id]: updated }))
                      void loadWorkbench()
                    }}
                  />
                </div>
              )}
              <div ref={bottomRef} />
            </div>
          </div>

          {error && (
            <div role="alert" className="mb-3 flex items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-card px-4 py-2 text-xs text-amber-800 dark:text-amber-300">
              <span>{error}</span>
              <button type="button" onClick={() => setError('')} aria-label="关闭提示"><X size={14} /></button>
            </div>
          )}

          {composerForm}
        </>
      )}

      <ProfileDrawer
        open={profileOpen}
        onClose={() => setProfileOpen(false)}
        onDataMutated={() => void loadWorkbench()}
      />

      <AdvisorHistoryDrawer
        open={historyOpen}
        onClose={() => setHistoryOpen(false)}
        sessions={brief?.recentSessions || []}
        activeSessionId={sessionId}
        onSelectSession={id => void openSession(id)}
        onNewChat={startNewChat}
        onDeleteSession={deleteSession}
      />

      <ConfirmDialog
        open={Boolean(pendingSend)}
        title="开启参谋 AI 对话并发送？"
        description="当前参谋对话处于关闭状态。开启后会调用已配置的模型处理本机脱敏资料并发送本次请求，之后随时可在右上角「参谋设置」关闭。"
        confirmLabel="开启并发送"
        cancelLabel="暂不开启"
        loading={enablingAgent}
        loadingLabel="开启中…"
        onClose={() => setPendingSend(null)}
        onConfirm={confirmEnableAndSend}
      />
    </div>
  )
}
