'use client'

import Link from 'next/link'
import { useEffect, useState } from 'react'
import {
  AlertTriangle, ArrowUpRight, BookmarkCheck, BriefcaseBusiness, Check,
  FileEdit, PencilLine, RotateCcw, Send, Sparkles, Wand2,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { API_BASE } from '@/lib/api'
import { AUTH_CSRF_HEADER, AUTH_CSRF_VALUE } from '@/lib/auth'
import { type AgentCard, type ChatContextAttachment, type ProposalDto } from './advisor-types'
import { card, input, secondary } from './career'

const csrfHeaders = { 'Content-Type': 'application/json', [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE }

type JobRecItem = {
  platform?: string
  platformLabel?: string
  jobId?: number
  trackId?: number
  title?: string
  company?: string
  salary?: string
  location?: string
  grade?: string
  totalScore?: number
  riskFlags?: string[]
}

type FollowUpQ = {
  id?: string
  question?: string
  reason?: string
  answer?: string
}

type TailorChangeItem = {
  sourceId?: string
  before?: string
  after?: string
  rationale?: string
}

type TrackOption = {
  id: number
  name: string
}

function JobRecommendationsCard({
  payload, onTailorJob, zeroKeyMode = false,
}: {
  payload: Record<string, unknown>
  onTailorJob: (prompt: string, ctx: ChatContextAttachment) => void
  zeroKeyMode?: boolean
}) {
  const items = Array.isArray(payload.items) ? (payload.items as JobRecItem[]) : []
  if (!items.length) return null

  return (
    <div className={card + ' overflow-hidden border-border/90'}>
      <header className="flex items-center justify-between border-b border-border/70 bg-muted/30 px-4 py-2.5">
        <span className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
          <BriefcaseBusiness size={14} className="text-primary" />
          筛选出的本地候选岗位
        </span>
        <Link href="/explore" prefetch={false} className="inline-flex items-center gap-0.5 text-[11px] text-primary hover:underline">
          查看全部岗位 <ArrowUpRight size={12} />
        </Link>
      </header>
      <div className="divide-y divide-border/70">
        {items.map((job, idx) => {
          const platform = job.platform || 'boss'
          const href = job.jobId ? `/${platform}?jobId=${job.jobId}` : `/${platform}`
          const risks = Array.isArray(job.riskFlags) ? job.riskFlags.slice(0, 2) : []
          return (
            <div key={`${platform}-${job.jobId ?? idx}`} className="flex flex-wrap items-center justify-between gap-3 px-4 py-3">
              <div className="min-w-0 flex-1 space-y-1">
                <div className="flex flex-wrap items-center gap-2">
                  {job.grade && (
                    <span className="rounded bg-primary/12 px-1.5 py-0.5 text-[11px] font-semibold text-primary">
                      {job.grade}
                    </span>
                  )}
                  <span className="privacy-mask truncate text-sm font-medium text-foreground">
                    {job.title || '目标岗位'}
                  </span>
                  {job.salary && (
                    <span className="privacy-mask-strong text-xs font-semibold tabular-nums text-primary">
                      {job.salary}
                    </span>
                  )}
                </div>
                <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                  <span className="privacy-mask">{job.company || '未知公司'}</span>
                  {job.location && <span className="privacy-mask">· {job.location}</span>}
                  {job.platformLabel && <span>· {job.platformLabel}</span>}
                </div>
                {risks.length > 0 && (
                  <div className="flex flex-wrap items-center gap-1.5 pt-0.5">
                    {risks.map(r => (
                      <span key={r} className="privacy-mask inline-flex items-center gap-1 rounded bg-amber-500/12 px-1.5 py-0.5 text-[11px] text-amber-700 dark:text-amber-300">
                        <AlertTriangle size={11} />{r}
                      </span>
                    ))}
                  </div>
                )}
              </div>
              <div className="flex shrink-0 items-center gap-1.5">
                {!zeroKeyMode && job.jobId && (
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className={secondary + ' h-7 px-2.5 text-xs'}
                    onClick={() => onTailorJob(
                      `请针对「${job.company || ''} · ${job.title || ''}」帮我生成一份针对性定制简历草稿。`,
                      {
                        label: `${job.company || ''} · ${job.title || ''}`,
                        platform,
                        jobId: job.jobId,
                        trackId: job.trackId,
                        sceneHint: 'TAILOR_RESUME',
                      }
                    )}
                  >
                    <Wand2 size={12} />针对此岗改简历
                  </Button>
                )}
                <Link
                  href={href}
                  prefetch={false}
                  className={
                    zeroKeyMode
                      ? secondary + ' inline-flex h-7 items-center gap-0.5 rounded-md px-2.5 text-xs font-medium'
                      : 'inline-flex h-7 items-center gap-0.5 rounded-md px-2 text-xs text-muted-foreground hover:bg-muted hover:text-foreground'
                  }
                >
                  {zeroKeyMode ? '查看岗位与依据' : '详情'} <ArrowUpRight size={12} />
                </Link>
              </div>
            </div>
          )
        })}
      </div>
      {zeroKeyMode && (
        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border/70 bg-muted/25 px-4 py-2 text-[11.5px] text-muted-foreground">
          <span>当前为本机免费模式，可直接使用现有简历投递或开启 AI 解锁一岗一策改简历。</span>
          <div className="flex items-center gap-3 shrink-0">
            <Link href="/resumes" prefetch={false} className="text-foreground/85 hover:text-primary hover:underline">
              查看我的简历
            </Link>
            <Link href="/env-config?tab=ai" prefetch={false} className="inline-flex items-center gap-0.5 font-medium text-primary hover:underline">
              开启 AI 能力 <ArrowUpRight size={11} />
            </Link>
          </div>
        </div>
      )}
    </div>
  )
}

function TailorCandidateCard({
  payload, onReplyPrompt,
}: {
  payload: Record<string, unknown>
  onReplyPrompt: (text: string, ctx?: ChatContextAttachment) => void
}) {
  const savedId = typeof payload.savedResumeId === 'number' ? payload.savedResumeId : null
  const savedUpdatedAt = typeof payload.savedResumeUpdatedAt === 'string' && payload.savedResumeUpdatedAt ? payload.savedResumeUpdatedAt : undefined
  const sourceResumeId = typeof payload.sourceResumeId === 'number' ? payload.sourceResumeId : undefined
  const platform = typeof payload.targetPlatform === 'string' && payload.targetPlatform ? payload.targetPlatform : undefined
  const jobId = typeof payload.targetJobId === 'number' ? payload.targetJobId : undefined
  const trackId = typeof payload.targetTrackId === 'number' ? payload.targetTrackId : undefined
  const preservedExisting = payload.preservedExisting === true
  const company = String(payload.targetCompanyName || '')
  const title = String(payload.targetJobTitle || '目标岗位')
  const changeSummary = String(payload.changeSummary || '已生成候选定制稿，尚未覆盖你的原简历')
  const preview = String(payload.tailoredMarkdownPreview || '')
  const changes = Array.isArray(payload.changes) ? (payload.changes as TailorChangeItem[]) : []
  const questions = Array.isArray(payload.followUpQuestions) ? (payload.followUpQuestions as FollowUpQ[]) : []
  const warnings = Array.isArray(payload.warnings) ? (payload.warnings as string[]) : []
  const [expanded, setExpanded] = useState(false)

  return (
    <div className={card + ' overflow-hidden border-primary/25'}>
      <header className="flex flex-wrap items-center justify-between gap-2 border-b border-border/70 bg-primary/[0.04] px-4 py-3">
        <div className="min-w-0">
          <div className="flex flex-wrap items-center gap-1.5 text-xs font-semibold text-primary">
            <FileEdit size={14} />
            {preservedExisting ? '已保留当前定制草稿（未覆盖原手改）' : '定制简历草稿已备好（未覆盖原简历）'}
          </div>
          <p className="privacy-mask mt-0.5 text-sm font-medium text-foreground">
            {company ? `${company} · ` : ''}{title}
          </p>
        </div>
        {savedId && (
          <Button size="sm" asChild className="h-8 text-xs">
            <Link href={`/resumes?tab=tailored&resumeId=${savedId}`} prefetch={false}>
              打开对比并采纳 <ArrowUpRight size={13} />
            </Link>
          </Button>
        )}
      </header>
      <div className="space-y-3 px-4 py-3.5 text-xs">
        <p className="privacy-mask text-muted-foreground">{changeSummary}</p>
        {changes.length > 0 && (
          <ul className="space-y-1.5 rounded-xl border border-border/70 bg-muted/25 px-3 py-2.5">
            {changes.slice(0, 4).map((c, idx) => (
              <li key={idx} className="privacy-mask flex items-start gap-1.5 leading-5 text-foreground/90">
                <span className="mt-1.5 h-1.5 w-1.5 shrink-0 rounded-full bg-primary/70" />
                <span className="min-w-0 flex-1">
                  {c.rationale ? <strong className="font-medium text-foreground">{c.rationale}：</strong> : null}
                  {c.after || c.before || ''}
                </span>
              </li>
            ))}
          </ul>
        )}
        {warnings.length > 0 && (
          <div className="privacy-mask rounded-lg bg-amber-500/10 px-3 py-2 text-amber-800 dark:text-amber-300">
            {warnings[0]}
          </div>
        )}
        {questions.length > 0 && (
          <div className="space-y-1.5 rounded-xl bg-muted/45 p-3">
            <div className="font-medium text-foreground">补充以下细节可直接更新当前草稿（点击直接回答）：</div>
            <ul className="space-y-1.5">
              {questions.slice(0, 3).map((q, idx) => (
                <li key={q.id || idx}>
                  {q.answer ? (
                    <div className="privacy-mask rounded-lg bg-card/80 px-2.5 py-1.5 text-xs leading-5 text-muted-foreground">
                      <span className="mr-1.5 rounded bg-emerald-500/15 px-1.5 py-0.5 text-[10.5px] font-medium text-emerald-700 dark:text-emerald-300">
                        已补充
                      </span>
                      {q.question} → {q.answer}
                    </div>
                  ) : (
                    <button
                      type="button"
                      onClick={() => onReplyPrompt(
                        `关于「${q.question}」我的实际情况是：`,
                        savedId ? {
                          label: `补充追问 · ${company ? company + ' · ' : ''}${title}`,
                          platform,
                          jobId,
                          trackId,
                          resumeId: sourceResumeId,
                          workspaceId: savedId,
                          expectedUpdatedAt: savedUpdatedAt,
                          questionId: q.id,
                          sceneHint: 'TAILOR_RESUME',
                        } : undefined
                      )}
                      className="privacy-mask w-full rounded-lg px-2 py-1.5 text-left text-xs leading-5 text-foreground/90 transition-colors hover:bg-card hover:text-primary"
                    >
                      {idx + 1}. {q.question}
                    </button>
                  )}
                </li>
              ))}
            </ul>
          </div>
        )}
        {preview && (
          <div>
            <button
              type="button"
              onClick={() => setExpanded(!expanded)}
              className="text-xs font-medium text-primary hover:underline"
            >
              {expanded ? '收起草稿片段' : '预览草稿正文片段'}
            </button>
            {expanded && (
              <pre className="privacy-mask mt-2 max-h-60 overflow-y-auto whitespace-pre-wrap break-words rounded-xl bg-muted/40 p-3 font-sans text-xs leading-6 text-foreground/90">
                {preview}
              </pre>
            )}
          </div>
        )}
      </div>
    </div>
  )
}

function MemoryProposalCard({
  payload, liveProposal, tracks = [], onProposalUpdated,
}: {
  payload: Record<string, unknown>
  liveProposal?: ProposalDto
  tracks?: TrackOption[]
  onProposalUpdated: (updated: ProposalDto) => void
}) {
  const proposalId = String(payload.proposalId || liveProposal?.id || '')
  const initialStatus = liveProposal?.status || String(payload.status || 'PENDING')
  const inner = (liveProposal?.payload || (payload.payload as Record<string, unknown>) || {})
  const isFact = (liveProposal?.proposalType || String(payload.proposalType || '')) === 'SAVE_CAREER_FACT'

  const [status, setStatus] = useState(initialStatus)
  const [editing, setEditing] = useState(false)
  const [content, setContent] = useState(String(liveProposal?.summary || payload.content || inner.content || ''))
  const [anchor, setAnchor] = useState(String(inner.experienceAnchor || ''))
  const [scope, setScope] = useState(String(inner.reuseScope || 'ALL_RELATED'))
  const [trackId, setTrackId] = useState<string>(
    inner.trackId != null && Number(inner.trackId) > 0 ? String(inner.trackId) : ''
  )
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState('')

  useEffect(() => {
    if (!liveProposal) return
    setStatus(liveProposal.status)
    const lp = liveProposal.payload || {}
    const nextContent = String(liveProposal.summary || lp.content || '')
    if (nextContent) setContent(nextContent)
    if (typeof lp.experienceAnchor === 'string') setAnchor(lp.experienceAnchor)
    if (typeof lp.reuseScope === 'string' && lp.reuseScope) setScope(lp.reuseScope)
    if (lp.trackId != null && Number(lp.trackId) > 0) setTrackId(String(lp.trackId))
  }, [liveProposal])

  const selectedTrackName = tracks.find(t => String(t.id) === trackId)?.name
  const missingTrackForScope = isFact && scope === 'TRACK_ONLY' && !trackId

  async function act(endpoint: 'confirm' | 'reject' | 'undo') {
    if (!proposalId || busy) return
    if (endpoint === 'confirm' && missingTrackForScope) {
      setErr('选择「仅指定求职方向」时请先选择一个求职方向，或改为其他复用范围。')
      setEditing(true)
      return
    }
    setBusy(true); setErr('')
    try {
      const body = endpoint === 'confirm'
        ? {
            content: content.trim(),
            experienceAnchor: anchor.trim(),
            reuseScope: scope,
            ...(scope === 'TRACK_ONLY' && trackId ? { trackId: Number(trackId) } : {}),
          }
        : {}
      const res = await fetch(`${API_BASE}/api/agent/proposals/${proposalId}/${endpoint}`, {
        method: 'POST',
        headers: csrfHeaders,
        body: JSON.stringify(body),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok) {
        setErr(data.message || '操作失败，请稍后重试')
        return
      }
      setStatus(data.status)
      setEditing(false)
      onProposalUpdated(data as ProposalDto)
    } catch {
      setErr('未能连接本机服务，请稍后重试')
    } finally {
      setBusy(false)
    }
  }

  const scopeDisplayLabel = scope === 'PERSONAL_ONLY'
    ? '仅个人记录（不写入简历）'
    : scope === 'TRACK_ONLY'
      ? (selectedTrackName ? `仅限「${selectedTrackName}」方向` : '仅指定求职方向')
      : '所有相关岗位'

  return (
    <div className={card + ' overflow-hidden border-primary/25 bg-card'}>
      <header className="flex items-center justify-between gap-2 border-b border-border/70 bg-primary/[0.04] px-4 py-2.5">
        <span className="flex items-center gap-1.5 text-xs font-semibold text-primary">
          <BookmarkCheck size={14} />
          {isFact ? '这段经历值得保留' : '这条求职偏好值得记住'}
        </span>
        {status === 'APPLIED' && (
          <span className="rounded-full bg-emerald-500/15 px-2 py-0.5 text-[11px] font-medium text-emerald-700 dark:text-emerald-300">
            已记住
          </span>
        )}
        {status === 'REJECTED' && (
          <span className="text-[11px] text-muted-foreground">仅本次使用</span>
        )}
        {status === 'UNDONE' && (
          <span className="text-[11px] text-muted-foreground">已撤销</span>
        )}
      </header>
      <div className="space-y-2.5 px-4 py-3 text-sm">
        {editing ? (
          <div className="space-y-2.5">
            <textarea
              rows={3}
              maxLength={400}
              className={input}
              value={content}
              onChange={e => setContent(e.target.value)}
            />
            {isFact && (
              <div className="space-y-2">
                <div className="grid gap-2 sm:grid-cols-2">
                  <input
                    className={input}
                    maxLength={120}
                    placeholder="所属公司或职位（选填）"
                    value={anchor}
                    onChange={e => setAnchor(e.target.value)}
                  />
                  <select
                    aria-label="补充经历复用范围"
                    className={input}
                    value={scope}
                    onChange={e => {
                      const nextScope = e.target.value
                      setScope(nextScope)
                      if (nextScope === 'TRACK_ONLY' && !trackId && tracks.length === 1) {
                        setTrackId(String(tracks[0].id))
                      }
                    }}
                  >
                    <option value="ALL_RELATED">所有相关岗位可用</option>
                    <option value="TRACK_ONLY">仅指定求职方向可用</option>
                    <option value="PERSONAL_ONLY">仅个人记录，不写入简历</option>
                  </select>
                </div>
                {scope === 'TRACK_ONLY' && (
                  tracks.length > 0 ? (
                    <select
                      aria-label="指定求职方向"
                      className={input + ' privacy-mask'}
                      value={trackId}
                      onChange={e => setTrackId(e.target.value)}
                    >
                      <option value="">请选择具体的求职方向…</option>
                      {tracks.map(t => (
                        <option key={t.id} value={String(t.id)}>{t.name}</option>
                      ))}
                    </select>
                  ) : (
                    <p className="text-xs text-muted-foreground">
                      暂未配置求职方向，请先前往「求职意向」添加方向或改选其他范围。
                    </p>
                  )
                )}
              </div>
            )}
          </div>
        ) : (
          <>
            <p className="privacy-mask leading-6 text-foreground">{content}</p>
            {isFact && (anchor || scope) && (
              <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                {anchor && <span className="privacy-mask">所属经历：{anchor}</span>}
                <span className="privacy-mask">使用范围：{scopeDisplayLabel}</span>
              </div>
            )}
          </>
        )}

        {err && <p role="alert" className="text-xs text-rose-700 dark:text-rose-400">{err}</p>}

        {status === 'PENDING' && (
          <div className="flex flex-wrap items-center gap-2 pt-1">
            <Button type="button" size="sm" className="h-7 px-3 text-xs" disabled={busy || !content.trim()} onClick={() => void act('confirm')}>
              <Check size={13} />确认记住
            </Button>
            <Button type="button" size="sm" variant="ghost" className={secondary + ' h-7 px-2.5 text-xs'} disabled={busy} onClick={() => setEditing(!editing)}>
              <PencilLine size={12} />{editing ? '完成修改' : '修改'}
            </Button>
            <Button type="button" size="sm" variant="ghost" className="h-7 px-2.5 text-xs text-muted-foreground" disabled={busy} onClick={() => void act('reject')}>
              仅本次使用
            </Button>
          </div>
        )}

        {status === 'APPLIED' && (
          <div className="flex items-center justify-between pt-0.5 text-xs text-muted-foreground">
            <span>以后改简历和准备面试时会自动按需参考，也可随时在「我的资料」修改。</span>
            <Button type="button" size="sm" variant="ghost" className="h-7 px-2 text-xs text-muted-foreground hover:text-foreground" disabled={busy} onClick={() => void act('undo')}>
              <RotateCcw size={12} />撤销
            </Button>
          </div>
        )}
      </div>
    </div>
  )
}

function UiHandoffCard({ payload }: { payload: Record<string, unknown> }) {
  const company = String(payload.company || '')
  const title = String(payload.jobTitle || '目标岗位')
  const href = String(payload.href || '/boss')
  return (
    <div className={card + ' flex flex-wrap items-center justify-between gap-3 px-4 py-3'}>
      <div className="min-w-0 space-y-0.5">
        <div className="flex items-center gap-1.5 text-xs font-semibold text-primary">
          <Send size={13} />人工确认投递
        </div>
        <p className="privacy-mask text-sm text-foreground">
          {company ? `${company} · ` : ''}{title}（择栖不会自动代投，请进入确认页亲自核对后发送）
        </p>
      </div>
      <Button size="sm" asChild className="h-8 text-xs">
        <Link href={href} prefetch={false}>前往确认投递 <ArrowUpRight size={13} /></Link>
      </Button>
    </div>
  )
}

export function AdvisorCardList({
  cards, proposalsById, tracks = [], zeroKeyMode = false, onTailorJob, onReplyPrompt, onProposalUpdated,
}: {
  cards: AgentCard[]
  proposalsById: Record<string, ProposalDto>
  tracks?: TrackOption[]
  zeroKeyMode?: boolean
  onTailorJob: (prompt: string, ctx: ChatContextAttachment) => void
  onReplyPrompt: (text: string, ctx?: ChatContextAttachment) => void
  onProposalUpdated: (updated: ProposalDto) => void
}) {
  if (!cards || cards.length === 0) return null
  return (
    <div className="space-y-3 pt-1">
      {cards.map((c, idx) => {
        if (c.type === 'JOB_RECOMMENDATIONS') {
          return <JobRecommendationsCard key={`rec-${idx}`} payload={c.payload} zeroKeyMode={zeroKeyMode} onTailorJob={onTailorJob} />
        }
        if (c.type === 'TAILOR_CANDIDATE') {
          return <TailorCandidateCard key={`tailor-${idx}`} payload={c.payload} onReplyPrompt={onReplyPrompt} />
        }
        if (c.type === 'MEMORY_PROPOSAL') {
          const pid = String(c.payload.proposalId || '')
          return (
            <MemoryProposalCard
              key={`prop-${pid || idx}`}
              payload={c.payload}
              liveProposal={pid ? proposalsById[pid] : undefined}
              tracks={tracks}
              onProposalUpdated={onProposalUpdated}
            />
          )
        }
        if (c.type === 'UI_HANDOFF') {
          return <UiHandoffCard key={`handoff-${idx}`} payload={c.payload} />
        }
        return null
      })}
    </div>
  )
}
