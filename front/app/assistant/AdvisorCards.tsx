'use client'

import Link from 'next/link'
import { useState } from 'react'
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
}

function JobRecommendationsCard({
  payload, onTailorJob,
}: {
  payload: Record<string, unknown>
  onTailorJob: (prompt: string, ctx: ChatContextAttachment) => void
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
                {job.jobId && (
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className={secondary + ' h-7 px-2.5 text-xs'}
                    onClick={() => onTailorJob(
                      `请针对「${job.company || ''} · ${job.title || ''}」（platform=${platform}, jobId=${job.jobId}）帮我生成一份针对性定制简历草稿。`,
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
                  className="inline-flex h-7 items-center gap-0.5 rounded-md px-2 text-xs text-muted-foreground hover:bg-muted hover:text-foreground"
                >
                  详情 <ArrowUpRight size={12} />
                </Link>
              </div>
            </div>
          )
        })}
      </div>
    </div>
  )
}

function TailorCandidateCard({
  payload, onReplyPrompt,
}: {
  payload: Record<string, unknown>
  onReplyPrompt: (text: string) => void
}) {
  const savedId = typeof payload.savedResumeId === 'number' ? payload.savedResumeId : null
  const company = String(payload.targetCompanyName || '')
  const title = String(payload.targetJobTitle || '目标岗位')
  const changeSummary = String(payload.changeSummary || '已生成候选定制稿，尚未覆盖你的原简历')
  const preview = String(payload.tailoredMarkdownPreview || '')
  const questions = Array.isArray(payload.followUpQuestions) ? (payload.followUpQuestions as FollowUpQ[]) : []
  const warnings = Array.isArray(payload.warnings) ? (payload.warnings as string[]) : []
  const [expanded, setExpanded] = useState(false)

  return (
    <div className={card + ' overflow-hidden border-primary/25'}>
      <header className="flex flex-wrap items-center justify-between gap-2 border-b border-border/70 bg-primary/[0.04] px-4 py-3">
        <div className="min-w-0">
          <div className="flex items-center gap-1.5 text-xs font-semibold text-primary">
            <FileEdit size={14} />
            定制简历草稿已备好（未覆盖原简历）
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
        {warnings.length > 0 && (
          <div className="privacy-mask rounded-lg bg-amber-500/10 px-3 py-2 text-amber-800 dark:text-amber-300">
            {warnings[0]}
          </div>
        )}
        {questions.length > 0 && (
          <div className="space-y-1.5 rounded-xl bg-muted/45 p-3">
            <div className="font-medium text-foreground">补充以下细节可进一步提升针对性（点击直接回答）：</div>
            <ul className="space-y-1.5">
              {questions.slice(0, 3).map((q, idx) => (
                <li key={q.id || idx}>
                  <button
                    type="button"
                    onClick={() => onReplyPrompt(`关于「${q.question}」我的实际情况是：`)}
                    className="privacy-mask w-full rounded-lg px-2 py-1.5 text-left text-xs leading-5 text-foreground/90 transition-colors hover:bg-card hover:text-primary"
                  >
                    {idx + 1}. {q.question}
                  </button>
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
  payload, liveProposal, onProposalUpdated,
}: {
  payload: Record<string, unknown>
  liveProposal?: ProposalDto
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
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState('')

  async function act(endpoint: 'confirm' | 'reject' | 'undo') {
    if (!proposalId || busy) return
    setBusy(true); setErr('')
    try {
      const body = endpoint === 'confirm'
        ? { content: content.trim(), experienceAnchor: anchor.trim(), reuseScope: scope }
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
              <div className="grid gap-2 sm:grid-cols-2">
                <input
                  className={input}
                  maxLength={120}
                  placeholder="所属公司或职位（选填）"
                  value={anchor}
                  onChange={e => setAnchor(e.target.value)}
                />
                <select className={input} value={scope} onChange={e => setScope(e.target.value)}>
                  <option value="ALL_RELATED">所有相关岗位可用</option>
                  <option value="PERSONAL_ONLY">仅个人记录，不写入简历</option>
                </select>
              </div>
            )}
          </div>
        ) : (
          <>
            <p className="privacy-mask leading-6 text-foreground">{content}</p>
            {isFact && (anchor || scope) && (
              <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                {anchor && <span className="privacy-mask">所属经历：{anchor}</span>}
                <span>使用范围：{scope === 'PERSONAL_ONLY' ? '仅个人记录' : '所有相关岗位'}</span>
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
  cards, proposalsById, onTailorJob, onReplyPrompt, onProposalUpdated,
}: {
  cards: AgentCard[]
  proposalsById: Record<string, ProposalDto>
  onTailorJob: (prompt: string, ctx: ChatContextAttachment) => void
  onReplyPrompt: (text: string) => void
  onProposalUpdated: (updated: ProposalDto) => void
}) {
  if (!cards || cards.length === 0) return null
  return (
    <div className="space-y-3 pt-1">
      {cards.map((c, idx) => {
        if (c.type === 'JOB_RECOMMENDATIONS') {
          return <JobRecommendationsCard key={`rec-${idx}`} payload={c.payload} onTailorJob={onTailorJob} />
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
