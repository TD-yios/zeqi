'use client'

import Link from 'next/link'
import { useCallback, useEffect, useRef, useState } from 'react'
import { motion, useReducedMotion } from 'framer-motion'
import {
  ArrowUp, ArrowUpRight, BookUser, ClipboardCheck, FileText, History,
  Plus, Sparkles, Square, Target, TrendingUp, Wand2, X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { InfoTip } from '@/components/ui/tooltip'
import {
  FLOATING_SECONDARY_BTN_CLASS,
  FloatingTabBar,
  FloatingTopBar,
  floatingTabButtonClass,
} from '@/app/components/FloatingTopBar'
import { API_BASE } from '@/lib/api'
import { AUTH_CSRF_HEADER, AUTH_CSRF_VALUE } from '@/lib/auth'
import { notifyAgentEnabledChanged } from '@/lib/agent-events'
import { isImeSafeEnter } from '@/lib/utils'
import { AdvisorCardList } from './AdvisorCards'
import { AdvisorContextPicker } from './AdvisorContextPicker'
import { AdvisorHistoryDrawer } from './AdvisorHistoryDrawer'
import { AdvisorLiveTicker } from './AdvisorLiveTicker'
import { AdvisorMarkdown } from './AdvisorMarkdown'
import { AdvisorStepTimeline } from './AdvisorStepTimeline'
import { ProfileWorkspace } from './ProfileDrawer'
import {
  type AgentCard, type ChatContextAttachment, type ChatMessageDto,
  type ProposalDto, type SessionDetail, type ToolTrace, type TurnResult, type WorkbenchBrief,
} from './advisor-types'

const csrfHeaders = { 'Content-Type': 'application/json', [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE }

const SKILL_PILLS = [
  {
    label: '帮我挑岗位',
    sceneHint: 'RECOMMEND_JOBS',
    localFree: true,
    icon: Target,
    prompt: '帮我从本地岗位库里挑出最值得优先投递的 3 个岗位，结合我的简历说明原因和需要注意的风险。',
  },
  {
    label: '帮我改简历',
    sceneHint: 'TAILOR_RESUME',
    localFree: false,
    icon: Wand2,
    prompt: '请先阅读我的当前简历，告诉我最值得优化的 3 处重点，或者结合我的高分岗位帮我定改简历方向。',
  },
  {
    label: '准备面试',
    sceneHint: 'INTERVIEW_PREP',
    localFree: false,
    icon: ClipboardCheck,
    prompt: '请结合我的简历、已确认经历和最近的求职进展，帮我梳理最可能被问到的高频面试追问与回答思路。',
  },
  {
    label: '求职复盘',
    sceneHint: 'REVIEW_PROGRESS',
    localFree: false,
    icon: TrendingUp,
    prompt: '帮我看看最近的求职方向、岗位行情和投递进展，指出最值得调整的下一步行动。',
  },
] as const

export default function AdvisorPage() {
  const reducedMotion = useReducedMotion()
  const [brief, setBrief] = useState<WorkbenchBrief | null>(null)
  const [loading, setLoading] = useState(true)
  const [activeTab, setActiveTab] = useState<'chat' | 'profile'>('chat')
  const [historyOpen, setHistoryOpen] = useState(false)

  const [sessionId, setSessionId] = useState<string | null>(null)
  const [messages, setMessages] = useState<ChatMessageDto[]>([])
  const [proposalsById, setProposalsById] = useState<Record<string, ProposalDto>>({})

  const [draft, setDraft] = useState('')
  const [context, setContext] = useState<ChatContextAttachment | null>(null)
  const [enablingAgent, setEnablingAgent] = useState(false)

  const [streaming, setStreaming] = useState(false)
  const [streamText, setStreamText] = useState('')
  const [streamTraces, setStreamTraces] = useState<ToolTrace[]>([])
  const [streamCards, setStreamCards] = useState<AgentCard[]>([])
  const [error, setError] = useState('')

  const activeRunId = useRef<string | null>(null)
  const abortRef = useRef<AbortController | null>(null)
  const bottomRef = useRef<HTMLDivElement>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)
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
      setActiveTab('profile')
    }
    void loadWorkbench()
  }, [loadWorkbench])

  useEffect(() => {
    if (activeTab === 'chat' && (messages.length > 0 || streaming)) {
      const behavior = scrollBehaviorRef.current
      scrollBehaviorRef.current = 'smooth'
      bottomRef.current?.scrollIntoView({ behavior, block: 'end' })
    }
  }, [activeTab, messages.length, streamText, streamCards.length, streaming])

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
      setActiveTab('chat')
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
    setActiveTab('chat')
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

  async function enableAdvisorNow() {
    if (enablingAgent) return
    setEnablingAgent(true)
    try {
      const res = await fetch(`${API_BASE}/api/agent/settings`, {
        method: 'PUT',
        headers: csrfHeaders,
        body: JSON.stringify({ agentEnabled: true }),
      })
      if (res.ok) {
        setBrief(prev => prev ? { ...prev, agentEnabled: true } : prev)
        notifyAgentEnabledChanged(true)
      }
    } finally {
      setEnablingAgent(false)
    }
  }

  async function sendMessage(overrideText?: string, overrideCtx?: ChatContextAttachment | null) {
    const text = (overrideText ?? draft).trim()
    if (!text || streaming) return
    const ctx = overrideCtx !== undefined ? overrideCtx : context
    const clearDraft = overrideText === undefined

    setError('')
    if (clearDraft) {
      setDraft('')
      if (context) setContext(null)
    }
    setActiveTab('chat')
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

  const inConversation = messages.length > 0 || streaming
  const advisorDisabled = Boolean(brief && brief.agentEnabled === false)
  const showZeroKeyPill = Boolean(brief && !brief.aiConfigured)
  const activeSessionTitle = brief?.recentSessions?.find(s => s.id === sessionId)?.title || ''

  const consoleEl = (
    <form
      className={
        'rounded-[22px] border transition-all ' +
        (inConversation
          ? 'border-border bg-background/65 dark:bg-background/70 p-3 shadow-[0_2px_12px_rgba(15,23,42,0.04)] dark:shadow-[0_4px_18px_rgba(0,0,0,0.28)] '
          : 'border-border/90 bg-card p-3.5 sm:p-4 shadow-[0_2px_6px_rgba(15,23,42,0.035),0_16px_38px_-14px_rgba(15,23,42,0.12)] dark:shadow-[0_14px_36px_-10px_rgba(0,0,0,0.45)] ring-1 ring-inset ring-white/70 dark:ring-white/[0.04] ') +
        'focus-within:border-primary/55 focus-within:bg-card focus-within:ring-4 focus-within:ring-primary/[0.09]'
      }
      onSubmit={e => { e.preventDefault(); void sendMessage() }}
    >
      {context && (
        <div className="mb-2 flex items-center gap-1.5 px-1">
          <span className="privacy-mask inline-flex items-center gap-1.5 rounded-full border border-primary/20 bg-primary/10 px-2.5 py-0.5 text-xs font-medium text-primary">
            已关联：{context.label}
            <button type="button" aria-label="移除关联上下文" onClick={() => setContext(null)} className="hover:opacity-70 cursor-pointer">
              <X size={12} />
            </button>
          </span>
        </div>
      )}

      <textarea
        ref={inputRef}
        rows={inConversation ? 2 : 3}
        maxLength={2000}
        aria-label="向择栖参谋提问"
        placeholder="直接交代求职任务，或点下方「关联」带入本地简历与高分岗位…"
        className="privacy-mask max-h-40 min-h-[48px] w-full resize-none bg-transparent px-1.5 py-1 text-[14.5px] leading-6 text-foreground outline-none placeholder:text-muted-foreground/80"
        value={draft}
        onChange={e => setDraft(e.target.value)}
        onKeyDown={e => {
          if (isImeSafeEnter(e) && !e.shiftKey) {
            e.preventDefault()
            void sendMessage()
          }
        }}
      />

      <div className="mt-2 flex flex-wrap items-center justify-between gap-2 border-t border-border/60 pt-2.5">
        <div className="flex flex-wrap items-center gap-2">
          <AdvisorContextPicker
            disabled={streaming}
            onSelect={picked => {
              setContext(picked)
              inputRef.current?.focus()
            }}
          />

          {showZeroKeyPill ? (
            <div className="inline-flex h-8 items-center gap-2 rounded-full border border-border/80 bg-card px-3 text-[11.5px] text-muted-foreground">
              <span className="h-1.5 w-1.5 rounded-full bg-muted-foreground/60" />
              <span>当前为本机 0-Key 模式</span>
              <Link href="/env-config?tab=ai" prefetch={false} className="inline-flex items-center gap-0.5 font-medium text-primary hover:underline">
                配置模型 <ArrowUpRight size={11} />
              </Link>
            </div>
          ) : brief?.aiConfigured ? (
            <Link
              href="/env-config?tab=ai-policy"
              prefetch={false}
              title="前往「设置 → AI 策略」管理参谋总开关与每日 Token 上限"
              className="inline-flex h-8 max-w-[220px] items-center gap-1.5 rounded-full border border-border/80 bg-card px-3 text-[11.5px] text-muted-foreground transition-colors hover:border-primary/35 hover:text-foreground"
            >
              <span className="h-1.5 w-1.5 shrink-0 rounded-full bg-emerald-500" />
              <span className="truncate">{brief.activeModelName || 'AI 模型已就绪'}</span>
            </Link>
          ) : null}
        </div>

        <div className="flex items-center gap-2">
          {streaming ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              className="h-9 rounded-full px-3.5 text-xs gap-1.5"
              onClick={cancelStreaming}
            >
              <Square size={11} />停止
            </Button>
          ) : (
            <Button
              type="submit"
              size="icon"
              aria-label="发送"
              disabled={!draft.trim()}
              className="h-9 w-9 rounded-full shadow-xs transition-transform active:scale-95"
            >
              <ArrowUp size={16} />
            </Button>
          )}
        </div>
      </div>
    </form>
  )

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 全站统一无框通透顶栏 + 悬浮胶囊 Tab（与智联 / 简历中心 / 设置页同源） */}
      <FloatingTopBar
        className="shrink-0"
        left={
          <>
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/12 dark:bg-primary/20 text-primary shadow-xs shrink-0">
              <Sparkles className="h-[18px] w-[18px]" />
            </div>
            <div className="flex items-center gap-1.5 min-w-0">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
                择栖参谋
              </h1>
              <InfoTip
                maxWidth={340}
                content="基于你的本机简历、补充经历与本地岗位库提供挑岗、改简历与面试准备；所有个人资料仅存本机，外发前自动脱敏。如需隐藏本模块或设置每日 Token 预算，可前往「设置 → AI 策略」。"
              />
            </div>
          </>
        }
        center={
          <FloatingTabBar ariaLabel="择栖参谋视图切换">
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'chat'}
              onClick={() => setActiveTab('chat')}
              className={floatingTabButtonClass(activeTab === 'chat', 'primary')}
            >
              <Sparkles className="h-3.5 w-3.5 shrink-0" />
              <span>参谋对话</span>
            </button>

            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'profile'}
              onClick={() => setActiveTab('profile')}
              className={floatingTabButtonClass(activeTab === 'profile', 'primary')}
            >
              <BookUser className="h-3.5 w-3.5 shrink-0" />
              <span>我的资料</span>
              {(brief?.activeMemoryCount ?? 0) > 0 && (
                <span
                  className={`rounded-full px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums ${
                    activeTab === 'profile'
                      ? 'bg-primary/15 text-primary'
                      : 'bg-slate-200/70 dark:bg-white/10 text-muted-foreground'
                  }`}
                >
                  {brief!.activeMemoryCount}
                </span>
              )}
            </button>
          </FloatingTabBar>
        }
        right={
          activeTab === 'chat' ? (
            <>
              {inConversation && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={startNewChat}
                  className={`h-9 px-3 text-xs gap-1.5 ${FLOATING_SECONDARY_BTN_CLASS}`}
                >
                  <Plus className="h-3.5 w-3.5 text-primary" />
                  <span>新对话</span>
                </Button>
              )}
              <Button
                type="button"
                size="sm"
                variant="outline"
                aria-label="历史对话"
                onClick={() => setHistoryOpen(true)}
                className={`h-9 px-3 text-xs gap-1.5 ${FLOATING_SECONDARY_BTN_CLASS}`}
              >
                <History className="h-3.5 w-3.5 text-muted-foreground" />
                <span>历史对话</span>
                {(brief?.recentSessions?.length ?? 0) > 0 && (
                  <span className="text-[11px] tabular-nums text-muted-foreground">{brief!.recentSessions.length}</span>
                )}
              </Button>
            </>
          ) : (
            <span className="hidden xl:block h-9 w-[96px]" aria-hidden="true" />
          )
        }
      />

      {/* ==================== Tab 1：参谋对话（玉瓷氛围画布，100% 实底不透背景） ==================== */}
      {activeTab === 'chat' ? (
        <div className="relative flex min-h-0 flex-1 flex-col overflow-hidden rounded-[22px] border border-border/85 bg-card shadow-[0_2px_12px_rgba(15,23,42,0.035),0_12px_32px_rgba(15,23,42,0.03)] dark:shadow-[0_12px_36px_rgba(0,0,0,0.28)]">
          {/* 欢迎态专属氛围层：微沉降色阶 + 顶部主题色柔光雾 + 边缘渐隐微点阵（入聊自动退隐，专注阅读） */}
          {!inConversation && !advisorDisabled && (
            <>
              <div
                aria-hidden="true"
                className="pointer-events-none absolute inset-0 bg-gradient-to-b from-muted/35 via-muted/20 to-muted/45 dark:from-background/50 dark:via-card dark:to-background/45"
              />
              <div
                aria-hidden="true"
                className="pointer-events-none absolute inset-0"
                style={{
                  backgroundImage:
                    'radial-gradient(66% 48% at 50% 6%, hsl(var(--primary) / 0.115), transparent 72%), ' +
                    'radial-gradient(42% 36% at 50% 56%, hsl(var(--primary) / 0.055), transparent 76%)',
                }}
              />
              <div
                aria-hidden="true"
                className="pointer-events-none absolute inset-0"
                style={{
                  backgroundImage: 'radial-gradient(hsl(var(--foreground) / 0.065) 1px, transparent 1px)',
                  backgroundSize: '24px 24px',
                  maskImage: 'radial-gradient(64% 56% at 50% 42%, black 18%, transparent 78%)',
                  WebkitMaskImage: 'radial-gradient(64% 56% at 50% 42%, black 18%, transparent 78%)',
                }}
              />
            </>
          )}
          {advisorDisabled ? (
            <div className="relative z-10 flex flex-1 flex-col items-center justify-center gap-4 px-6 text-center">
              <div className="flex h-12 w-12 items-center justify-center rounded-2xl border border-border bg-muted/50 text-muted-foreground">
                <Sparkles size={20} />
              </div>
              <div className="max-w-md space-y-1.5">
                <h2 className="text-base font-semibold text-foreground">择栖参谋已在设置中关闭</h2>
                <p className="text-xs leading-6 text-muted-foreground">
                  已从左侧导航栏隐藏且不会外发任何模型请求。你可以随时在此重新开启，或切到上方「我的资料」管理本机职业档案。
                </p>
              </div>
              <div className="flex flex-wrap items-center justify-center gap-2">
                <Button size="sm" disabled={enablingAgent} onClick={() => void enableAdvisorNow()}>
                  {enablingAgent ? '开启中…' : '重新开启择栖参谋'}
                </Button>
                <Button size="sm" variant="outline" onClick={() => setActiveTab('profile')}>
                  查看我的资料
                </Button>
              </div>
            </div>
          ) : !inConversation ? (
            /* 极简 4 层居中主舞台：呼吸问候 → 核心控制台 → 单排轻量技能胶囊 → 不截断短句滚动情报带 */
            <div className="relative z-10 min-h-0 flex-1 overflow-y-auto px-5 sm:px-8">
              {loading && !brief ? (
                <div className="flex h-full items-center justify-center text-sm text-muted-foreground">
                  正在整理你的求职进展…
                </div>
              ) : (
                <div className="mx-auto flex min-h-full max-w-[700px] flex-col justify-center py-8">
                  {/* 层 1：呼吸光晕徽章 + 极简单句问候 */}
                  <motion.div
                    initial={reducedMotion ? false : { opacity: 0, y: 10 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.28, ease: 'easeOut' }}
                    className="mb-7 text-center"
                  >
                    <div className="relative mx-auto mb-3.5 flex h-12 w-12 items-center justify-center">
                      {!reducedMotion && (
                        <motion.span
                          aria-hidden="true"
                          animate={{ scale: [1, 1.2, 1], opacity: [0.22, 0.45, 0.22] }}
                          transition={{ duration: 3.8, repeat: Infinity, ease: 'easeInOut' }}
                          className="absolute inset-0 rounded-2xl bg-primary/20 blur-[8px]"
                        />
                      )}
                      <span className="relative flex h-11 w-11 items-center justify-center rounded-2xl border border-primary/25 bg-gradient-to-br from-primary/15 via-primary/[0.07] to-card text-primary shadow-[0_4px_14px_-4px_hsl(var(--primary)/0.25)] ring-1 ring-inset ring-white/70 dark:ring-white/10">
                        <Sparkles size={20} />
                      </span>
                    </div>
                    <h2 className="text-2xl font-semibold tracking-tight text-foreground sm:text-[26px]">
                      {brief?.greeting || '你好'}，今天想先解决哪件事？
                    </h2>
                  </motion.div>

                  {error && (
                    <div role="alert" className="mb-3 flex items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-amber-500/[0.06] px-4 py-2 text-xs text-amber-800 dark:text-amber-300">
                      <span>{error}</span>
                      <button type="button" onClick={() => setError('')} aria-label="关闭提示"><X size={14} /></button>
                    </div>
                  )}

                  {/* 层 2：核心智能体控制台 */}
                  <motion.div
                    initial={reducedMotion ? false : { opacity: 0, y: 12 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.3, delay: 0.05, ease: 'easeOut' }}
                  >
                    {consoleEl}
                  </motion.div>

                  {/* 层 3：单排轻量技能胶囊 */}
                  <motion.div
                    initial={reducedMotion ? false : { opacity: 0, y: 10 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.3, delay: 0.1, ease: 'easeOut' }}
                    className="mt-4 flex flex-wrap items-center justify-center gap-2"
                  >
                    {SKILL_PILLS.map(skill => {
                      const Icon = skill.icon
                      return (
                        <button
                          key={skill.label}
                          type="button"
                          onClick={() => void sendMessage(skill.prompt, { label: skill.label, sceneHint: skill.sceneHint })}
                          className="inline-flex items-center gap-1.5 rounded-full border border-border/80 bg-card/95 px-3.5 py-1.5 text-[13px] font-medium text-foreground/85 shadow-[0_1px_3px_rgba(15,23,42,0.04)] transition-all duration-200 hover:-translate-y-0.5 hover:border-primary/40 hover:bg-card hover:text-primary hover:shadow-sm cursor-pointer"
                        >
                          <Icon size={13.5} className="shrink-0 text-primary/80" />
                          <span>{skill.label}</span>
                          {skill.localFree && showZeroKeyPill && (
                            <span className="rounded-full bg-primary/10 px-1.5 py-0.2 text-[10px] font-medium text-primary">
                              本机免费
                            </span>
                          )}
                        </button>
                      )
                    })}
                  </motion.div>

                  {/* 层 4：单行短句垂直滚动情报带（永不截断） */}
                  {brief && (
                    <motion.div
                      initial={reducedMotion ? false : { opacity: 0 }}
                      animate={{ opacity: 1 }}
                      transition={{ duration: 0.35, delay: 0.15 }}
                    >
                      <AdvisorLiveTicker
                        brief={brief}
                        onSendPrompt={(text, ctx) => void sendMessage(text, ctx)}
                        onOpenProfile={() => setActiveTab('profile')}
                      />
                    </motion.div>
                  )}
                </div>
              )}
            </div>
          ) : (
            <>
              {activeSessionTitle && (
                <div className="flex shrink-0 items-center justify-between border-b border-border/60 px-5 py-2.5 text-xs text-muted-foreground">
                  <span className="privacy-mask truncate font-medium text-foreground">{activeSessionTitle}</span>
                  <span className="shrink-0 tabular-nums">{messages.length} 条消息</span>
                </div>
              )}

              {/* 全高对话流 */}
              <div className="min-h-0 flex-1 overflow-y-auto px-4 sm:px-8 pt-4 pb-4">
                <div className="mx-auto max-w-3xl space-y-6 pb-8">
                  {messages.map(msg => (
                    <div key={msg.id} className={msg.role === 'user' ? 'flex justify-end' : 'flex items-start gap-3'}>
                      {msg.role === 'user' ? (
                        <div className="privacy-mask max-w-[82%] whitespace-pre-wrap break-words rounded-2xl rounded-tr-sm border border-primary/20 bg-primary/[0.09] px-4 py-2.5 text-[14px] leading-6 text-foreground">
                          {msg.content}
                        </div>
                      ) : (
                        <>
                          <span className="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-xl border border-primary/20 bg-primary/10 text-primary">
                            <Sparkles size={14} />
                          </span>
                          <div className="min-w-0 flex-1 space-y-2.5">
                            <AdvisorStepTimeline traces={msg.traces} />
                            {msg.content && (
                              <div className="rounded-2xl border border-border/80 bg-muted/25 px-5 py-4">
                                <AdvisorMarkdown content={msg.content} />
                              </div>
                            )}
                            <AdvisorCardList
                              cards={msg.cards}
                              proposalsById={proposalsById}
                              onTailorJob={(promptText, ctx) => void sendMessage(promptText, ctx)}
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
                            {msg.modelUsed && (
                              <div className="flex items-center gap-1.5 px-1 text-[10.5px] text-muted-foreground/80">
                                <FileText size={11} />
                                <span>{msg.modelUsed} · 仅依据本机真实资料生成</span>
                              </div>
                            )}
                          </div>
                        </>
                      )}
                    </div>
                  ))}

                  {streaming && (
                    <div className="flex items-start gap-3">
                      <span className="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-xl border border-primary/20 bg-primary/10 text-primary">
                        <Sparkles size={14} />
                      </span>
                      <div className="min-w-0 flex-1 space-y-2.5">
                        <AdvisorStepTimeline traces={streamTraces} streaming hasStreamText={Boolean(streamText)} />
                        {streamText && (
                          <div className="rounded-2xl border border-border/80 bg-muted/25 px-5 py-4">
                            <AdvisorMarkdown content={streamText} />
                          </div>
                        )}
                        <AdvisorCardList
                          cards={streamCards}
                          proposalsById={proposalsById}
                          onTailorJob={(promptText, ctx) => void sendMessage(promptText, ctx)}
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
                    </div>
                  )}
                  <div ref={bottomRef} />
                </div>
              </div>

              {/* 底部悬浮控制台 */}
              <div className="shrink-0 border-t border-border/60 bg-card px-4 sm:px-8 py-3">
                <div className="mx-auto max-w-3xl space-y-2">
                  {error && (
                    <div role="alert" className="flex items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-amber-500/[0.06] px-4 py-2 text-xs text-amber-800 dark:text-amber-300">
                      <span>{error}</span>
                      <button type="button" onClick={() => setError('')} aria-label="关闭提示"><X size={14} /></button>
                    </div>
                  )}
                  {consoleEl}
                </div>
              </div>
            </>
          )}
        </div>
      ) : (
        /* ==================== Tab 2：我的资料（原地切换，不再弹出抽屉） ==================== */
        <ProfileWorkspace onDataMutated={() => void loadWorkbench()} />
      )}

      <AdvisorHistoryDrawer
        open={historyOpen}
        onClose={() => setHistoryOpen(false)}
        sessions={brief?.recentSessions || []}
        activeSessionId={sessionId}
        onSelectSession={id => void openSession(id)}
        onNewChat={startNewChat}
        onDeleteSession={deleteSession}
      />
    </div>
  )
}
