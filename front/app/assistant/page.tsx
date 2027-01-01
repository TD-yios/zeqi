'use client'

import Link from 'next/link'
import { useCallback, useEffect, useRef, useState } from 'react'
import { motion, useReducedMotion } from 'framer-motion'
import {
  ArrowUp, ArrowUpRight, BookUser, ClipboardCheck, FileText, History, Image as ImageIcon,
  ImagePlus, Loader2, Plus, Sparkles, Square, Target, TrendingUp, Upload, Wand2, X,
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
import { AdvisorModelPicker } from './AdvisorModelPicker'
import { AdvisorStepTimeline } from './AdvisorStepTimeline'
import { ProfileWorkspace } from './ProfileDrawer'
import {
  type AgentCard, type ChatContextAttachment, type ChatMessageDto,
  type ProposalDto, type SessionDetail, type ToolTrace, type TurnResult, type WorkbenchBrief,
} from './advisor-types'
import {
  ACCEPTED_CHAT_FILE_TYPES, MAX_CHAT_DOCS, MAX_CHAT_IMAGES,
  classifyChatFile, extractDocumentAttachment, prepareImageAttachment,
  type PendingAttachment,
} from './chat-attachments'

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
  const [attachments, setAttachments] = useState<PendingAttachment[]>([])
  const [uploadingAttachment, setUploadingAttachment] = useState(false)
  const [dragActive, setDragActive] = useState(false)
  const [enablingAgent, setEnablingAgent] = useState(false)
  const [tracks, setTracks] = useState<Array<{ id: number; name: string }>>([])
  const [activeSupportsVision, setActiveSupportsVision] = useState<boolean | null>(null)

  const [streaming, setStreaming] = useState(false)
  const [streamText, setStreamText] = useState('')
  const [streamTraces, setStreamTraces] = useState<ToolTrace[]>([])
  const [streamCards, setStreamCards] = useState<AgentCard[]>([])
  const [error, setError] = useState('')

  const activeRunId = useRef<string | null>(null)
  const abortRef = useRef<AbortController | null>(null)
  const bottomRef = useRef<HTMLDivElement>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const dragDepthRef = useRef(0)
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

  const switchTab = useCallback((next: 'chat' | 'profile') => {
    setActiveTab(next)
    try {
      const url = new URL(window.location.href)
      if (next === 'profile') {
        url.searchParams.set('view', 'profile')
        url.searchParams.delete('tab')
      } else {
        url.searchParams.delete('view')
        url.searchParams.delete('tab')
      }
      window.history.replaceState(null, '', url.pathname + url.search)
    } catch {}
  }, [])

  useEffect(() => {
    const syncFromLocation = () => {
      const params = new URLSearchParams(window.location.search)
      if (params.get('tab') === 'memory' || params.get('view') === 'profile') {
        setActiveTab('profile')
      }
    }
    syncFromLocation()
    window.addEventListener('popstate', syncFromLocation)
    void loadWorkbench()
    void fetch(`${API_BASE}/api/tracks`, { cache: 'no-store' })
      .then(r => r.ok ? r.json() : null)
      .then(data => {
        if (data && Array.isArray(data.tracks)) {
          setTracks((data.tracks as Array<{ id?: number; name?: string }>)
            .filter(t => typeof t.id === 'number' && typeof t.name === 'string')
            .map(t => ({ id: t.id!, name: t.name! })))
        }
      })
      .catch(() => {})
    return () => window.removeEventListener('popstate', syncFromLocation)
  }, [loadWorkbench])

  useEffect(() => {
    if (!brief?.aiConfigured) {
      setActiveSupportsVision(null)
      return
    }
    let cancelled = false
    void fetch(`${API_BASE}/api/agent/models`, { cache: 'no-store' })
      .then(r => r.ok ? r.json() : null)
      .then(data => {
        if (!cancelled && data && typeof data.activeSupportsVision === 'boolean') {
          setActiveSupportsVision(data.activeSupportsVision)
        }
      })
      .catch(() => {})
    return () => { cancelled = true }
  }, [brief?.aiConfigured, brief?.activeModelName])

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
    setAttachments([])
    setError('')
    setActiveTab('chat')
  }

  async function handleIncomingFiles(incoming: File[]) {
    if (!incoming.length || streaming) return
    setError('')
    let imgCount = attachments.filter(a => a.kind === 'IMAGE').length
    let docCount = attachments.filter(a => a.kind === 'DOCUMENT').length
    const added: PendingAttachment[] = []
    const errors: string[] = []
    const needsDocUpload = incoming.some(f => classifyChatFile(f) === 'DOCUMENT')
    if (needsDocUpload) setUploadingAttachment(true)
    try {
      for (const file of incoming) {
        const kind = classifyChatFile(file)
        if (kind === 'LEGACY_DOC') {
          errors.push(`「${file.name}」为旧版 .doc 格式，请在 Word/WPS 中另存为 .docx 或 .pdf 后再拖入`)
          continue
        }
        if (kind === 'UNSUPPORTED') {
          errors.push(`暂不支持「${file.name || '该文件'}」，支持 PNG/JPG/WebP 截图与 PDF/DOCX/TXT/MD 文档`)
          continue
        }
        if (kind === 'IMAGE') {
          if (imgCount >= MAX_CHAT_IMAGES) {
            errors.push(`单次最多附带 ${MAX_CHAT_IMAGES} 张截图`)
            continue
          }
          try {
            const img = await prepareImageAttachment(file)
            added.push(img)
            imgCount++
          } catch (e) {
            errors.push((e as Error)?.message || `图片「${file.name}」处理失败`)
          }
        } else {
          if (docCount >= MAX_CHAT_DOCS) {
            errors.push(`单次最多附带 ${MAX_CHAT_DOCS} 份文档`)
            continue
          }
          try {
            const doc = await extractDocumentAttachment(file)
            added.push(doc)
            docCount++
          } catch (e) {
            errors.push((e as Error)?.message || `文档「${file.name}」读取失败`)
          }
        }
      }
      if (added.length > 0) {
        setAttachments(prev => [...prev, ...added])
        inputRef.current?.focus()
      }
      if (errors.length > 0) {
        setError(errors[0])
      }
    } finally {
      if (needsDocUpload) setUploadingAttachment(false)
    }
  }

  function handlePaste(e: React.ClipboardEvent<HTMLTextAreaElement>) {
    const dt = e.clipboardData
    if (!dt) return
    const files: File[] = []
    if (dt.items && dt.items.length > 0) {
      for (let i = 0; i < dt.items.length; i++) {
        const item = dt.items[i]
        if (item.kind === 'file') {
          const f = item.getAsFile()
          if (f) files.push(f)
        }
      }
    } else if (dt.files && dt.files.length > 0) {
      for (let i = 0; i < dt.files.length; i++) files.push(dt.files[i])
    }
    if (files.length === 0) return
    const plainText = dt.getData('text/plain')
    if (!plainText || !plainText.trim()) {
      e.preventDefault()
    }
    void handleIncomingFiles(files)
  }

  function handleDragEnter(e: React.DragEvent<HTMLDivElement>) {
    if (!e.dataTransfer?.types?.includes('Files')) return
    e.preventDefault()
    dragDepthRef.current += 1
    setDragActive(true)
  }

  function handleDragOver(e: React.DragEvent<HTMLDivElement>) {
    if (!e.dataTransfer?.types?.includes('Files')) return
    e.preventDefault()
    e.dataTransfer.dropEffect = 'copy'
  }

  function handleDragLeave(e: React.DragEvent<HTMLDivElement>) {
    if (!e.dataTransfer?.types?.includes('Files')) return
    e.preventDefault()
    dragDepthRef.current = Math.max(0, dragDepthRef.current - 1)
    if (dragDepthRef.current === 0) setDragActive(false)
  }

  function handleDrop(e: React.DragEvent<HTMLDivElement>) {
    if (!e.dataTransfer?.types?.includes('Files')) return
    e.preventDefault()
    dragDepthRef.current = 0
    setDragActive(false)
    const dropped = Array.from(e.dataTransfer.files || [])
    if (dropped.length > 0) {
      void handleIncomingFiles(dropped)
    }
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
    const rawText = (overrideText ?? draft).trim()
    const clearDraft = overrideText === undefined
    const pendingAtts = clearDraft ? attachments : []
    if ((!rawText && pendingAtts.length === 0) || streaming || uploadingAttachment) return

    const hasImgs = pendingAtts.some(a => a.kind === 'IMAGE')
    const hasDocs = pendingAtts.some(a => a.kind === 'DOCUMENT')
    const text = rawText || (
      hasImgs && hasDocs
        ? '请结合附带的截图与文档内容，以及我的求职情况给出直接建议。'
        : hasImgs
          ? '请帮我分析附带截图中的关键信息，并结合我的求职情况给出建议。'
          : '请帮我解读附带的文档内容，并结合我的简历与求职方向给出实用建议。'
    )
    const ctx: ChatContextAttachment | null = overrideCtx !== undefined
      ? (overrideCtx === null
          ? null
          : {
              // 保留用户通过「关联」显式选中的简历/方向/岗位上下文，绝不因点快捷胶囊而默默丢失
              ...(overrideCtx.jobId
                ? { resumeId: context?.resumeId }
                : (context ?? {})),
              ...overrideCtx,
            })
      : context

    setError('')
    if (clearDraft) {
      setDraft('')
      setAttachments([])
      if (context) setContext(null)
    }
    setActiveTab('chat')
    setStreaming(true)
    setStreamText('')
    setStreamTraces([])
    setStreamCards([])

    const optimisticCards: AgentCard[] = pendingAtts.length > 0
      ? [{
          type: 'USER_ATTACHMENTS',
          payload: {
            items: pendingAtts.map(a => (
              a.kind === 'IMAGE'
                ? { kind: 'IMAGE', name: a.name, previewUrl: a.dataUrl }
                : { kind: 'DOCUMENT', name: a.name, charCount: a.charCount }
            )),
          },
        }]
      : []

    const optimisticUser: ChatMessageDto = {
      id: 'tmp-u-' + Date.now(),
      sessionId: sessionId || '',
      role: 'user',
      content: text,
      traces: [],
      cards: optimisticCards,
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
      attachments: pendingAtts.length > 0
        ? pendingAtts.map(a => (
            a.kind === 'IMAGE'
              ? { kind: 'IMAGE', name: a.name, mimeType: a.mimeType, dataUrl: a.dataUrl }
              : { kind: 'DOCUMENT', name: a.name, text: a.text }
          ))
        : null,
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
      {(context || attachments.length > 0 || uploadingAttachment) && (
        <div className="mb-2.5 space-y-1.5 px-1">
          <div className="flex flex-wrap items-center gap-2">
            {context && (
              <span className="privacy-mask inline-flex items-center gap-1.5 rounded-full border border-primary/20 bg-primary/10 px-2.5 py-0.5 text-xs font-medium text-primary">
                已关联：{context.label}
                <button type="button" aria-label="移除关联上下文" onClick={() => setContext(null)} className="hover:opacity-70 cursor-pointer">
                  <X size={12} />
                </button>
              </span>
            )}
            {attachments.map(att => (
              att.kind === 'IMAGE' ? (
                <div
                  key={att.id}
                  title={att.name}
                  className="group relative flex items-center gap-2 rounded-xl border border-border bg-muted/35 p-1 pr-2.5"
                >
                  <img
                    src={att.dataUrl}
                    alt={att.name}
                    className="privacy-mask h-10 w-10 rounded-lg object-cover border border-border/60"
                  />
                  <div className="min-w-0 max-w-[140px]">
                    <p className="privacy-mask truncate text-[11.5px] font-medium text-foreground">{att.name}</p>
                    <p className="text-[10.5px] text-muted-foreground">待发送截图</p>
                  </div>
                  <button
                    type="button"
                    aria-label={`移除截图 ${att.name}`}
                    onClick={() => setAttachments(prev => prev.filter(x => x.id !== att.id))}
                    className="ml-0.5 flex h-5 w-5 items-center justify-center rounded-full text-muted-foreground transition-colors hover:bg-muted hover:text-foreground cursor-pointer"
                  >
                    <X size={12} />
                  </button>
                </div>
              ) : (
                <span
                  key={att.id}
                  title={att.warnings.length > 0 ? att.warnings.join('；') : `${att.name}（已脱敏 ${att.charCount} 字）`}
                  className="inline-flex items-center gap-1.5 rounded-xl border border-border bg-muted/40 px-2.5 py-1.5 text-xs text-foreground"
                >
                  <FileText size={13.5} className="shrink-0 text-primary" />
                  <span className="privacy-mask max-w-[170px] truncate font-medium">{att.name}</span>
                  <span className="text-[11px] tabular-nums text-muted-foreground">
                    {att.charCount.toLocaleString()} 字 · 已脱敏
                  </span>
                  <button
                    type="button"
                    aria-label={`移除文档 ${att.name}`}
                    onClick={() => setAttachments(prev => prev.filter(x => x.id !== att.id))}
                    className="ml-0.5 rounded-full p-0.5 text-muted-foreground transition-colors hover:bg-muted hover:text-foreground cursor-pointer"
                  >
                    <X size={12} />
                  </button>
                </span>
              )
            ))}
            {uploadingAttachment && (
              <span className="inline-flex items-center gap-1.5 rounded-xl border border-primary/20 bg-primary/[0.06] px-2.5 py-1.5 text-xs text-primary">
                <Loader2 size={13} className="animate-spin" />
                正在本地解析并脱敏文档…
              </span>
            )}
          </div>
          {attachments.some(a => a.kind === 'IMAGE') && (
            activeSupportsVision === false ? (
              <p className="rounded-lg border border-amber-500/30 bg-amber-500/[0.07] px-2.5 py-1.5 text-[11px] text-amber-800 dark:text-amber-300">
                当前所选模型未开启识图能力，发送前请点击下方模型切换器选择带「识图」标的模型（截图仅本次对话使用且无法自动打码，请确认不含手机号、身份证等隐私）。
              </p>
            ) : (
              <p className="text-[11px] text-muted-foreground">
                提示：截图仅用于本次对话（不写入简历库、不保存原图），无法自动打码，发送前请确认不含手机号、身份证等隐私。
              </p>
            )
          )}
          {attachments.some(a => a.kind === 'DOCUMENT') && !attachments.some(a => a.kind === 'IMAGE') && (
            <p className="text-[11px] text-muted-foreground">
              附带文档已本机脱敏，仅作本次对话参考，不会自动写入简历库（长期保存与反复定制请上传至「简历中心」）。
            </p>
          )}
        </div>
      )}

      <textarea
        ref={inputRef}
        rows={inConversation ? 2 : 3}
        maxLength={2000}
        aria-label="向择栖参谋提问"
        placeholder="直接交代求职任务，或粘贴截图 / 拖入 PDF、Word 文档（仅本次对话参考，不写入简历库）…"
        className="privacy-mask max-h-40 min-h-[48px] w-full resize-none bg-transparent px-1.5 py-1 text-[14.5px] leading-6 text-foreground outline-none placeholder:text-muted-foreground/80"
        value={draft}
        onChange={e => setDraft(e.target.value)}
        onPaste={handlePaste}
        onKeyDown={e => {
          if (isImeSafeEnter(e) && !e.shiftKey) {
            e.preventDefault()
            void sendMessage()
          }
        }}
      />

      <input
        ref={fileInputRef}
        type="file"
        multiple
        accept={ACCEPTED_CHAT_FILE_TYPES}
        className="hidden"
        aria-label="选择截图或文档附件"
        onChange={e => {
          const picked = Array.from(e.target.files || [])
          e.target.value = ''
          if (picked.length > 0) void handleIncomingFiles(picked)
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

          <button
            type="button"
            disabled={streaming || uploadingAttachment}
            onClick={() => fileInputRef.current?.click()}
            title="附带截图（Ctrl+V 粘贴或拖拽）或 PDF / Word / TXT 文档，仅本次对话参考，不写入简历库"
            className="inline-flex h-8 items-center gap-1.5 rounded-full border border-border/80 bg-card px-2.5 text-xs text-muted-foreground transition-colors hover:border-primary/40 hover:text-foreground disabled:opacity-50 cursor-pointer"
          >
            <ImagePlus size={13.5} className="shrink-0" />
            <span>传图/文件</span>
          </button>

          {showZeroKeyPill ? (
            <div className="inline-flex h-8 items-center gap-2 rounded-full border border-border/80 bg-card px-3 text-[11.5px] text-muted-foreground">
              <span className="h-1.5 w-1.5 rounded-full bg-muted-foreground/60" />
              <span>当前为本机免费模式</span>
              <Link href="/env-config?tab=ai" prefetch={false} className="inline-flex items-center gap-0.5 font-medium text-primary hover:underline">
                开启 AI 能力 <ArrowUpRight size={11} />
              </Link>
            </div>
          ) : brief?.aiConfigured ? (
            <AdvisorModelPicker
              activeModelName={brief.activeModelName}
              disabled={streaming}
              onModelChanged={nextModel => {
                setBrief(prev => (prev ? { ...prev, activeModelName: nextModel } : prev))
              }}
              onVisionSupportChange={setActiveSupportsVision}
            />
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
              disabled={(!draft.trim() && attachments.length === 0) || uploadingAttachment}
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
                content="基于你的本机简历、补充经历与本地岗位库提供挑岗、改简历与面试准备；所有个人资料仅存本机，外发前自动脱敏。如需隐藏对话入口或调整每日预算阈值，可前往「设置 → AI 策略」。"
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
              onClick={() => switchTab('chat')}
              className={floatingTabButtonClass(activeTab === 'chat', 'primary')}
            >
              <Sparkles className="h-3.5 w-3.5 shrink-0" />
              <span>参谋对话</span>
            </button>

            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'profile'}
              onClick={() => switchTab('profile')}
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
        <div
          onDragEnter={advisorDisabled ? undefined : handleDragEnter}
          onDragOver={advisorDisabled ? undefined : handleDragOver}
          onDragLeave={advisorDisabled ? undefined : handleDragLeave}
          onDrop={advisorDisabled ? undefined : handleDrop}
          className="relative flex min-h-0 flex-1 flex-col overflow-hidden rounded-[22px] border border-border/85 bg-card shadow-[0_2px_12px_rgba(15,23,42,0.035),0_12px_32px_rgba(15,23,42,0.03)] dark:shadow-[0_12px_36px_rgba(0,0,0,0.28)]"
        >
          {dragActive && !advisorDisabled && (
            <div className="pointer-events-none absolute inset-3 z-30 flex flex-col items-center justify-center gap-2.5 rounded-2xl border-2 border-dashed border-primary/60 bg-card/92 backdrop-blur-[2px] text-center shadow-sm">
              <span className="flex h-12 w-12 items-center justify-center rounded-2xl bg-primary/12 text-primary">
                <Upload size={22} />
              </span>
              <p className="text-sm font-semibold text-foreground">松开即可附带截图或文档</p>
              <p className="text-xs text-muted-foreground">
                支持 PNG / JPG / WebP 截图及 PDF / Word (.docx) / TXT 文档（自动本机脱敏，仅本次对话参考，不写入简历库）
              </p>
            </div>
          )}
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
                <Button size="sm" variant="outline" onClick={() => switchTab('profile')}>
                  查看我的资料
                </Button>
              </div>
            </div>
          ) : !inConversation ? (
            /* 极简居中主舞台：问候 → 固定最高优待办（有急事才显） → 核心控制台 → 单排技能胶囊 → 次要滚动情报带 */
            <div className="relative z-10 min-h-0 flex-1 overflow-y-auto px-5 sm:px-8">
              {loading && !brief ? (
                <div className="flex h-full items-center justify-center text-sm text-muted-foreground">
                  正在整理你的求职进展…
                </div>
              ) : (() => {
                const onboardingHl = brief?.highlights?.find(h => h.kind === 'ONBOARDING')
                const exploreHl = brief?.highlights?.find(h => h.kind === 'EXPLORE')
                const interviewProg = brief?.recentProgress?.find(p => p.kind === 'INTERVIEW')
                const draftProg = brief?.recentProgress?.find(p => p.kind === 'DRAFT_PENDING')

                const pinnedAction = onboardingHl
                  ? {
                      tag: '第一步',
                      title: onboardingHl.title,
                      detail: onboardingHl.detail,
                      actionLabel: onboardingHl.actionLabel,
                      href: onboardingHl.href || '/resumes',
                      privacyMask: false,
                      onAction: undefined as (() => void) | undefined,
                    }
                  : interviewProg
                    ? {
                        tag: '即将面试',
                        title: `${interviewProg.company}${interviewProg.title ? ` · ${interviewProg.title}` : ''}`,
                        detail: interviewProg.summary,
                        actionLabel: interviewProg.actionLabel,
                        href: interviewProg.actionType === 'CHAT_PROMPT' ? null : (interviewProg.href || '/offers'),
                        privacyMask: true,
                        onAction: interviewProg.actionType === 'CHAT_PROMPT' && interviewProg.promptText
                          ? () => void sendMessage(interviewProg.promptText!, {
                              label: `${interviewProg.company} · ${interviewProg.title}`,
                              platform: interviewProg.platform || undefined,
                              jobId: interviewProg.jobId || undefined,
                              trackId: interviewProg.trackId || undefined,
                              sceneHint: 'INTERVIEW_PREP',
                            })
                          : undefined,
                      }
                    : draftProg
                      ? {
                          tag: '待采纳草稿',
                          title: `${draftProg.company}${draftProg.title ? ` · ${draftProg.title}` : ''}`,
                          detail: draftProg.summary,
                          actionLabel: draftProg.actionLabel,
                          href: draftProg.href || '/resumes?tab=tailored',
                          privacyMask: true,
                          onAction: undefined as (() => void) | undefined,
                        }
                      : exploreHl
                        ? {
                            tag: '下一步',
                            title: exploreHl.title,
                            detail: exploreHl.detail,
                            actionLabel: exploreHl.actionLabel,
                            href: exploreHl.href || '/preferences',
                            privacyMask: false,
                            onAction: undefined as (() => void) | undefined,
                          }
                        : null

                return (
                <div className="mx-auto flex min-h-full max-w-[700px] flex-col justify-center py-8">
                  {/* 层 1：温润瓷感徽章 + 极简单句问候 */}
                  <motion.div
                    initial={reducedMotion ? false : { opacity: 0, y: 10 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.28, ease: 'easeOut' }}
                    className="mb-6 text-center"
                  >
                    <div className="relative mx-auto mb-3.5 flex h-11 w-11 items-center justify-center">
                      <span className="relative flex h-11 w-11 items-center justify-center rounded-2xl border border-primary/25 bg-primary/10 text-primary shadow-xs">
                        <Sparkles size={20} />
                      </span>
                    </div>
                    <h2 className="text-2xl font-semibold tracking-tight text-foreground sm:text-[26px]">
                      {onboardingHl
                        ? `${brief?.greeting || '你好'}，先上传第一份简历开始吧`
                        : `${brief?.greeting || '你好'}，今天想先解决哪件事？`}
                    </h2>
                  </motion.div>

                  {/* 置顶最高优先级行动提醒（仅在冷启动 / 即将面试 / 待采纳草稿 / 缺方向时固定呈现，避免重要提醒埋进轮播） */}
                  {pinnedAction && (
                    <motion.div
                      initial={reducedMotion ? false : { opacity: 0, y: 8 }}
                      animate={{ opacity: 1, y: 0 }}
                      transition={{ duration: 0.24, ease: 'easeOut' }}
                      aria-label="当前最优先行动"
                      className="mb-4 flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-primary/25 bg-card/95 px-4 py-3 shadow-xs"
                    >
                      <div className="min-w-0 flex-1 space-y-0.5">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="rounded-full bg-primary/12 px-2 py-0.5 text-[11px] font-semibold text-primary">
                            {pinnedAction.tag}
                          </span>
                          <span className={`truncate text-sm font-semibold text-foreground ${pinnedAction.privacyMask ? 'privacy-mask' : ''}`}>
                            {pinnedAction.title}
                          </span>
                        </div>
                        <p className={`text-xs leading-5 text-muted-foreground ${pinnedAction.privacyMask ? 'privacy-mask' : ''}`}>
                          {pinnedAction.detail}
                        </p>
                      </div>
                      {pinnedAction.onAction ? (
                        <Button type="button" size="sm" className="h-8 shrink-0 rounded-full px-3.5 text-xs" onClick={pinnedAction.onAction}>
                          {pinnedAction.actionLabel}
                        </Button>
                      ) : pinnedAction.href ? (
                        <Button size="sm" asChild className="h-8 shrink-0 rounded-full px-3.5 text-xs">
                          <Link href={pinnedAction.href} prefetch={false}>
                            {pinnedAction.actionLabel} <ArrowUpRight size={13} />
                          </Link>
                        </Button>
                      ) : null}
                    </motion.div>
                  )}

                  {error && (
                    <div role="alert" className="privacy-mask mb-3 flex items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-amber-500/[0.06] px-4 py-2 text-xs text-amber-800 dark:text-amber-300">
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
                      const needsAi = showZeroKeyPill && !skill.localFree
                      return (
                        <button
                          key={skill.label}
                          type="button"
                          title={needsAi ? '该功能需在「设置 → AI 模型」开启 AI 能力后使用' : undefined}
                          onClick={() => void sendMessage(skill.prompt, { label: skill.label, sceneHint: skill.sceneHint })}
                          className={`inline-flex items-center gap-1.5 rounded-full border bg-card/95 px-3.5 py-1.5 text-[13px] font-medium shadow-[0_1px_3px_rgba(15,23,42,0.04)] transition-all duration-200 hover:-translate-y-0.5 hover:border-primary/40 hover:bg-card hover:text-primary hover:shadow-sm cursor-pointer ${
                            needsAi
                              ? 'border-border/60 text-muted-foreground'
                              : 'border-border/80 text-foreground/85'
                          }`}
                        >
                          <Icon size={13.5} className={`shrink-0 ${needsAi ? 'text-muted-foreground/75' : 'text-primary/80'}`} />
                          <span>{skill.label}</span>
                          {skill.localFree && showZeroKeyPill && (
                            <span className="rounded-full bg-primary/10 px-1.5 py-0.2 text-[10px] font-medium text-primary">
                              本机免费
                            </span>
                          )}
                          {needsAi && (
                            <span className="rounded-full bg-muted px-1.5 py-0.2 text-[10px] font-normal text-muted-foreground">
                              需开启 AI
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
                        onOpenProfile={() => switchTab('profile')}
                      />
                    </motion.div>
                  )}
                </div>
                )
              })()}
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
                  {messages.map(msg => {
                    const userAttItems = msg.role === 'user'
                      ? (msg.cards || [])
                          .filter(c => c.type === 'USER_ATTACHMENTS')
                          .flatMap(c => Array.isArray(c.payload?.items) ? (c.payload.items as Array<{ kind?: string; name?: string; charCount?: number; previewUrl?: string }>) : [])
                      : []
                    return (
                    <div key={msg.id} className={msg.role === 'user' ? 'flex justify-end' : 'flex items-start gap-3'}>
                      {msg.role === 'user' ? (
                        <div className="max-w-[82%] space-y-2 rounded-2xl rounded-tr-sm border border-primary/20 bg-primary/[0.09] px-4 py-2.5 text-[14px] leading-6 text-foreground">
                          {userAttItems.length > 0 && (
                            <div className="flex flex-wrap items-center gap-2">
                              {userAttItems.map((att, idx) => (
                                att.kind === 'IMAGE' ? (
                                  att.previewUrl ? (
                                    <div key={idx} className="overflow-hidden rounded-xl border border-primary/20 bg-card/90">
                                      <img
                                        src={att.previewUrl}
                                        alt={att.name || '截图'}
                                        className="privacy-mask max-h-32 max-w-[180px] object-cover"
                                      />
                                    </div>
                                  ) : (
                                    <span key={idx} className="inline-flex items-center gap-1.5 rounded-lg border border-primary/20 bg-card/85 px-2.5 py-1 text-xs text-foreground">
                                      <ImageIcon size={13} className="shrink-0 text-primary" />
                                      <span className="privacy-mask max-w-[180px] truncate">{att.name || '截图'}</span>
                                    </span>
                                  )
                                ) : (
                                  <span key={idx} className="inline-flex items-center gap-1.5 rounded-lg border border-primary/20 bg-card/85 px-2.5 py-1 text-xs text-foreground">
                                    <FileText size={13} className="shrink-0 text-primary" />
                                    <span className="privacy-mask max-w-[180px] truncate">{att.name || '文档'}</span>
                                    {att.charCount ? (
                                      <span className="text-[11px] tabular-nums text-muted-foreground">{att.charCount.toLocaleString()} 字</span>
                                    ) : null}
                                  </span>
                                )
                              ))}
                            </div>
                          )}
                          <div className="privacy-mask whitespace-pre-wrap break-words">{msg.content}</div>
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
                              tracks={tracks}
                              zeroKeyMode={msg.tierUsed === 'ZERO_KEY'}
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
                  )})}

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
                          tracks={tracks}
                          zeroKeyMode={showZeroKeyPill}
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
                    <div role="alert" className="privacy-mask flex items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-amber-500/[0.06] px-4 py-2 text-xs text-amber-800 dark:text-amber-300">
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
