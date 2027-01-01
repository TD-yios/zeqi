'use client'

import Link from 'next/link'
import { useEffect, useMemo, useState } from 'react'
import { AnimatePresence, motion, useReducedMotion } from 'framer-motion'
import { ArrowUpRight, BriefcaseBusiness, FileEdit, ShieldAlert, Sparkles } from 'lucide-react'
import { type ChatContextAttachment, type WorkbenchBrief } from './advisor-types'

/**
 * 轻量数字滚动递增组件：尊重系统 prefers-reduced-motion，无外部依赖。
 */
export function RollingNumber({ value, duration = 560 }: { value: number; duration?: number }) {
  const reduced = useReducedMotion()
  const target = Number.isFinite(value) ? Math.max(0, Math.round(value)) : 0
  const [display, setDisplay] = useState(() => (reduced ? target : 0))

  useEffect(() => {
    if (reduced || target === 0) {
      setDisplay(target)
      return
    }
    let raf = 0
    const start = performance.now()
    const tick = (now: number) => {
      const p = Math.min(1, (now - start) / duration)
      const eased = 1 - Math.pow(1 - p, 3)
      setDisplay(Math.round(target * eased))
      if (p < 1) raf = requestAnimationFrame(tick)
    }
    raf = requestAnimationFrame(tick)
    return () => cancelAnimationFrame(raf)
  }, [target, duration, reduced])

  return <span className="tabular-nums">{display.toLocaleString()}</span>
}

type TickerItem = {
  id: string
  kind: 'highlight' | 'risk' | 'progress' | 'brain'
  text: string
  privacyMask?: boolean
  actionLabel: string
  href?: string | null
  onAction?: () => void
}

/**
 * 单行轻量动态滚动求职情报带：
 * 收纳 24h 新增、红线拦截、近期面试与待定稿进展，垂直平滑轮播，悬停自动暂停，不喧宾夺主。
 */
export function AdvisorLiveTicker({
  brief,
  onSendPrompt,
  onOpenProfile,
}: {
  brief: WorkbenchBrief
  onSendPrompt: (text: string, ctx?: ChatContextAttachment) => void
  onOpenProfile: () => void
}) {
  const reduced = useReducedMotion()
  const [index, setIndex] = useState(0)
  const [paused, setPaused] = useState(false)

  const items = useMemo<TickerItem[]>(() => {
    const list: TickerItem[] = []

    for (let i = 0; i < (brief.highlights?.length ?? 0); i++) {
      const h = brief.highlights[i]
      list.push({
        id: `hl-${i}`,
        kind: 'highlight',
        text: h.detail ? `${h.title} · ${h.detail}` : h.title,
        actionLabel: h.actionLabel,
        href: h.actionType === 'CHAT_PROMPT' ? null : (h.href || '/explore'),
        onAction: h.actionType === 'CHAT_PROMPT' && h.promptText
          ? () => onSendPrompt(h.promptText!, { label: h.title, sceneHint: 'RECOMMEND_JOBS' })
          : undefined,
      })
    }

    for (let i = 0; i < (brief.recentProgress?.length ?? 0); i++) {
      const p = brief.recentProgress[i]
      const head = p.title ? `${p.company} · ${p.title}` : p.company
      list.push({
        id: `prog-${i}`,
        kind: 'progress',
        text: `${head} — ${p.summary}`,
        privacyMask: true,
        actionLabel: p.actionLabel,
        href: p.actionType === 'CHAT_PROMPT' ? null : (p.href || '/resumes'),
        onAction: p.actionType === 'CHAT_PROMPT' && p.promptText
          ? () => onSendPrompt(p.promptText!, {
              label: head,
              platform: p.platform || undefined,
              jobId: p.jobId || undefined,
              trackId: p.trackId || undefined,
              sceneHint: p.kind === 'TAILOR_PENDING' ? 'TAILOR_RESUME' : 'INTERVIEW_PREP',
            })
          : undefined,
      })
    }

    if ((brief.riskJobsCount ?? 0) > 0) {
      list.push({
        id: 'risk-pulse',
        kind: 'risk',
        text: `已自动识别并标记 ${brief.riskJobsCount} 个红线风险岗位，帮你提前避坑省时间`,
        actionLabel: '查看岗位库',
        href: '/explore',
      })
    }

    if (list.length === 1 && (brief.trackCount ?? 0) > 0) {
      list.push({
        id: 'brain-pulse',
        kind: 'brain',
        text: `已连通 ${brief.trackCount} 个求职方向与本机简历，发问时自动结合你的真实经历`,
        actionLabel: '我的资料',
        onAction: onOpenProfile,
      })
    }

    return list
  }, [brief, onSendPrompt, onOpenProfile])

  useEffect(() => {
    if (index >= items.length && items.length > 0) {
      setIndex(0)
    }
  }, [items.length, index])

  useEffect(() => {
    if (paused || reduced || items.length <= 1) return
    const timer = window.setInterval(() => {
      setIndex(prev => (prev + 1) % items.length)
    }, 4600)
    return () => window.clearInterval(timer)
  }, [paused, reduced, items.length])

  if (items.length === 0) return null

  const active = items[index % items.length]

  const renderIcon = (kind: TickerItem['kind']) => {
    if (kind === 'risk') return <ShieldAlert size={13} className="shrink-0 text-amber-600 dark:text-amber-400" />
    if (kind === 'progress') return <BriefcaseBusiness size={13} className="shrink-0 text-primary" />
    if (kind === 'brain') return <FileEdit size={13} className="shrink-0 text-primary" />
    return <Sparkles size={13} className="shrink-0 text-primary" />
  }

  return (
    <div
      onMouseEnter={() => setPaused(true)}
      onMouseLeave={() => setPaused(false)}
      onFocusCapture={() => setPaused(true)}
      onBlurCapture={() => setPaused(false)}
      className="mx-auto mt-5 flex h-10 w-full max-w-[680px] items-center gap-2.5 rounded-full border border-border/75 bg-muted/35 px-3.5 text-xs transition-colors hover:border-primary/35 hover:bg-muted/50"
    >
      {/* 呼吸感实况指示点 */}
      <span className="relative flex h-2 w-2 shrink-0" aria-hidden="true">
        {!reduced && (
          <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-primary/50 opacity-75" />
        )}
        <span className="relative inline-flex h-2 w-2 rounded-full bg-primary" />
      </span>

      {/* 垂直平滑滚动的内容槽 */}
      <div className="relative min-w-0 flex-1 overflow-hidden">
        <AnimatePresence mode="wait" initial={false}>
          <motion.div
            key={active.id}
            initial={reduced ? { opacity: 1 } : { opacity: 0, y: 10 }}
            animate={{ opacity: 1, y: 0 }}
            exit={reduced ? { opacity: 0 } : { opacity: 0, y: -10 }}
            transition={{ duration: 0.24, ease: 'easeOut' }}
            className="flex items-center justify-between gap-2.5"
          >
            <div className="flex min-w-0 flex-1 items-center gap-1.5">
              {renderIcon(active.kind)}
              <span
                className={`truncate text-[12px] text-foreground/85 ${active.privacyMask ? 'privacy-mask' : ''}`}
                title={active.privacyMask ? undefined : active.text}
              >
                {active.text}
              </span>
            </div>

            {active.onAction ? (
              <button
                type="button"
                onClick={active.onAction}
                className="inline-flex shrink-0 items-center gap-0.5 rounded-full bg-primary/10 px-2.5 py-0.5 text-[11.5px] font-medium text-primary transition-colors hover:bg-primary/15 cursor-pointer"
              >
                {active.actionLabel}
                <ArrowUpRight size={12} />
              </button>
            ) : active.href ? (
              <Link
                href={active.href}
                prefetch={false}
                className="inline-flex shrink-0 items-center gap-0.5 rounded-full bg-primary/10 px-2.5 py-0.5 text-[11.5px] font-medium text-primary transition-colors hover:bg-primary/15"
              >
                {active.actionLabel}
                <ArrowUpRight size={12} />
              </Link>
            ) : null}
          </motion.div>
        </AnimatePresence>
      </div>

      {/* 多条动态时的轻量圆点切换器 */}
      {items.length > 1 && (
        <div className="flex shrink-0 items-center gap-1 pl-0.5" role="tablist" aria-label="动态情报切换">
          {items.map((item, i) => (
            <button
              key={item.id}
              type="button"
              role="tab"
              aria-selected={i === index % items.length}
              aria-label={`切换到第 ${i + 1} 条动态`}
              onClick={() => setIndex(i)}
              className={`h-1.5 rounded-full transition-all cursor-pointer ${
                i === index % items.length
                  ? 'w-3.5 bg-primary'
                  : 'w-1.5 bg-muted-foreground/35 hover:bg-muted-foreground/60'
              }`}
            />
          ))}
        </div>
      )}
    </div>
  )
}
