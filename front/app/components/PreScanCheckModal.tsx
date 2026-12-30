'use client'

import { useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import Link from 'next/link'
import { AlertTriangle, CheckCircle2, Compass, FileText, Play, Send, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import {
  type JobTrack,
  getTrackColorStyle,
  normalizePlatformCode,
} from '@/app/preferences/components/job-track-types'

export const PRE_SCAN_CHECK_ACK_KEY = 'zeqi_prescan_check_ack_v1'

/** 与后端 PlatformExpectationModels.PLATFORM_UI_NOISE_TITLES 严格对齐的明确平台栏目词 */
const PLATFORM_UI_NOISE_TITLES = new Set([
  '求职偏好', '求职意向', '求职期望', '偏好设置', '求职设置', '意向设置',
  '管理求职期望', '管理求职意向', '添加求职期望', '添加求职意向', '编辑求职期望', '编辑求职意向',
  '期望职位', '期望岗位', '期望行业', '期望城市', '期望地点', '期望薪资', '期望月薪',
  '工作性质', '工作类型', '到岗时间', '求职状态', '求职类型',
  '在线简历', '中文简历', '英文简历', '默认简历', '我的简历', '附件简历', '标准简历', '个人简历',
])

function isPlatformUiNoiseTitle(raw?: string | null): boolean {
  if (!raw) return true
  const normalized = raw.trim().replace(/\s+/g, '')
  return !normalized || PLATFORM_UI_NOISE_TITLES.has(normalized)
}

export function isPreScanCheckAcked(): boolean {
  if (typeof window === 'undefined') return true
  try {
    return window.localStorage.getItem(PRE_SCAN_CHECK_ACK_KEY) === '1'
  } catch {
    return false
  }
}

export function markPreScanCheckAcked(): void {
  if (typeof window === 'undefined') return
  try {
    window.localStorage.setItem(PRE_SCAN_CHECK_ACK_KEY, '1')
  } catch {
    // ignore storage errors
  }
}

export function resolveTrackKeywordsForPreview(
  track: JobTrack,
  platform: string,
  opts?: { enableExpectFeed?: boolean; enableKeywordSearch?: boolean }
): string[] {
  const normPlatform = normalizePlatformCode(platform)
  const includeKeywords = opts?.enableKeywordSearch !== false
  const includeExpectFeed = opts?.enableExpectFeed !== false
  const seen = new Set<string>()
  const out: string[] = []

  if (includeKeywords) {
    for (const kw of track.searchKeywords || []) {
      const trimmed = (kw || '').trim()
      if (!trimmed || isPlatformUiNoiseTitle(trimmed)) continue
      const key = trimmed.toLowerCase()
      if (!seen.has(key)) {
        seen.add(key)
        out.push(trimmed)
      }
    }
  }
  if (includeExpectFeed) {
    for (const exp of track.syncedExpectations || []) {
      if (!exp.enabled || exp.removedOnPlatform) continue
      if (normPlatform && normalizePlatformCode(exp.platform) !== normPlatform) continue
      const pos = (exp.positionName || exp.expectLabel || '').trim()
      if (!pos || isPlatformUiNoiseTitle(pos)) continue
      const key = pos.toLowerCase()
      if (!seen.has(key)) {
        seen.add(key)
        out.push(pos)
      }
    }
  }
  return out
}

export function shouldPromptPreScanCheck(opts: {
  platform: string
  requiresLogin: boolean
  targetTracks: JobTrack[]
  hasPriorRuns: boolean
  enableExpectFeed?: boolean
  enableKeywordSearch?: boolean
  hasStandalonePlatformSetup?: boolean
}): boolean {
  if (!opts.requiresLogin) return false
  if (isPreScanCheckAcked()) return false
  if (!opts.hasPriorRuns) return true
  if (opts.hasStandalonePlatformSetup && opts.targetTracks.length === 0) return false
  return opts.targetTracks.some(
    (track) =>
      resolveTrackKeywordsForPreview(track, opts.platform, {
        enableExpectFeed: opts.enableExpectFeed,
        enableKeywordSearch: opts.enableKeywordSearch,
      }).length === 0
  )
}

interface PreScanCheckModalProps {
  open: boolean
  platform: string
  platformName: string
  scanModeLabel: string
  targetTracks: JobTrack[]
  autoDeliver?: boolean
  enableExpectFeed?: boolean
  enableKeywordSearch?: boolean
  onClose: () => void
  onConfirmProceed: () => void
}

export default function PreScanCheckModal({
  open,
  platform,
  platformName,
  scanModeLabel,
  targetTracks,
  autoDeliver = false,
  enableExpectFeed,
  enableKeywordSearch,
  onClose,
  onConfirmProceed,
}: PreScanCheckModalProps) {
  const [dontAskAgain, setDontAskAgain] = useState(true)

  useEffect(() => {
    if (!open) return
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault()
        onClose()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [open, onClose])

  if (!open || typeof document === 'undefined') return null

  const normPlatform = normalizePlatformCode(platform)
  const autoActionLabel = normPlatform === 'boss' ? '自动打招呼' : '自动投递'
  const proceedLabel = autoDeliver
    ? normPlatform === 'boss'
      ? '跳过，直接采集并打招呼'
      : '跳过，直接采集并投递'
    : '跳过，直接开始采集'

  const previewOpts = { enableExpectFeed, enableKeywordSearch }
  const anyMissingKeywords = targetTracks.some(
    (t) => resolveTrackKeywordsForPreview(t, platform, previewOpts).length === 0
  )
  const anyMissingResume = targetTracks.length > 0 && targetTracks.every((t) => !t.resumeId)

  const handleProceed = () => {
    if (dontAskAgain) {
      markPreScanCheckAcked()
    }
    onConfirmProceed()
  }

  return createPortal(
    <div
      className="fixed inset-0 z-[1000] flex items-center justify-center bg-slate-950/45 backdrop-blur-[2px] p-4"
      role="dialog"
      aria-modal="true"
      aria-labelledby="prescan-check-title"
      onClick={(e) => {
        if (e.target === e.currentTarget) onClose()
      }}
    >
      <div className="w-full max-w-lg rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#161e2e] shadow-2xl overflow-hidden animate-in fade-in zoom-in-95 duration-150">
        <div className="flex items-start justify-between gap-3 px-5 pt-4 pb-3 border-b border-slate-100 dark:border-white/[0.08]">
          <div className="space-y-1">
            <h2 id="prescan-check-title" className="text-[15px] font-bold text-foreground flex items-center gap-2">
              <Compass className="h-4 w-4 text-primary shrink-0" />
              <span>{autoDeliver ? `开始采集并${autoActionLabel}前确认（可跳过）` : '开始采集前确认（可跳过）'}</span>
            </h2>
            <p className="text-xs text-muted-foreground leading-relaxed">
              即将执行 <strong className="text-foreground">{platformName} · {scanModeLabel}</strong>
              {autoDeliver ? `（当前已开启${autoActionLabel}）` : '（当前为纯采集模式，不会自动投递）'}。
              如果刚同步完简历或调整过岗位意向，建议核对下方采集方向与关键词后再启动。
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭弹窗"
            className="rounded-lg p-1 text-muted-foreground hover:text-foreground hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="px-5 py-4 space-y-3.5">
          {autoDeliver && (
            <div className="flex items-start gap-2 rounded-xl border border-amber-500/40 bg-amber-500/[0.09] px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200 leading-relaxed">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
              <span>
                本次运行已开启<strong>{autoActionLabel}</strong>，将向符合条件的岗位发送消息或投递简历，请特别核对方向关键词与绑定简历。
              </span>
            </div>
          )}

          {targetTracks.length > 0 ? (
            <div className="space-y-2 max-h-56 overflow-y-auto pr-0.5">
              {targetTracks.map((track) => {
                const color = getTrackColorStyle(track.colorTag)
                const kws = resolveTrackKeywordsForPreview(track, platform, previewOpts)
                return (
                  <div
                    key={track.id}
                    className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2.5 space-y-1.5"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-1.5">
                      <div className="flex items-center gap-1.5 min-w-0">
                        <span className={`h-2 w-2 rounded-full shrink-0 ${color.dot}`} />
                        <span className="text-xs font-semibold text-foreground truncate">{track.name}</span>
                        {track.homeCity && (
                          <span className="text-[11px] text-muted-foreground shrink-0">· {track.homeCity}</span>
                        )}
                      </div>
                      {track.resumeId ? (
                        <span className="inline-flex items-center gap-1 rounded-full border border-emerald-500/30 bg-emerald-500/10 px-2 py-0.5 text-[10.5px] font-medium text-emerald-700 dark:text-emerald-300 max-w-[200px]">
                          <CheckCircle2 className="h-3 w-3 shrink-0" />
                          <span className="truncate privacy-mask">{track.resumeTitle || '已绑定简历'}</span>
                        </span>
                      ) : (
                        <span className="inline-flex items-center gap-1 rounded-full border border-slate-300/80 dark:border-white/15 bg-white/80 dark:bg-white/5 px-2 py-0.5 text-[10.5px] text-muted-foreground">
                          <FileText className="h-3 w-3 shrink-0 opacity-70" />
                          <span>未单独绑简历</span>
                        </span>
                      )}
                    </div>
                    <div className="flex flex-wrap items-center gap-1">
                      <span className="text-[11px] text-muted-foreground mr-0.5">本平台采集词：</span>
                      {kws.length > 0 ? (
                        kws.slice(0, 6).map((kw) => (
                          <span
                            key={kw}
                            className="rounded-md border border-primary/25 bg-primary/[0.08] px-1.5 py-0.5 text-[11px] font-medium text-primary"
                          >
                            {kw}
                          </span>
                        ))
                      ) : (
                        <span className="inline-flex items-center gap-1 text-[11px] font-medium text-amber-700 dark:text-amber-300">
                          <AlertTriangle className="h-3 w-3 shrink-0" />
                          尚未设置有效搜索词，建议先补充以免采集为空或偏题
                        </span>
                      )}
                    </div>
                  </div>
                )
              })}
            </div>
          ) : (
            <div className="rounded-xl border border-amber-400/40 bg-amber-500/[0.08] px-3 py-2.5 text-xs text-amber-900 dark:text-amber-200 leading-relaxed">
              当前未检测到启用的求职方向，采集将按平台基础设置执行。建议先到「求职意向」确认目标方向与关键词。
            </div>
          )}

          {(anyMissingKeywords || anyMissingResume) && (
            <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] px-3 py-2 text-[11.5px] text-muted-foreground leading-relaxed">
              {anyMissingKeywords
                ? '部分方向尚未设置有效搜索词，系统会自动忽略“求职偏好”等平台栏目词，建议先补充具体岗位关键词。'
                : '尚未为方向单独绑定母版简历（会沿用全局默认简历或仅按方向词评分）；如需更精准打分，可前往简历中心绑定。'}
              {enableExpectFeed === false && enableKeywordSearch === false && (
                <span className="block mt-1 text-amber-700 dark:text-amber-300">
                  提示：当前平台的「自选方向检索」与「关键词补搜」均处于关闭状态。
                </span>
              )}
            </div>
          )}

          <div className="flex flex-wrap items-center gap-3 text-xs pt-0.5">
            <Link
              href="/preferences"
              onClick={onClose}
              className="inline-flex items-center gap-1 font-medium text-primary hover:underline"
            >
              <Compass className="h-3.5 w-3.5" />
              去核对求职意向与关键词 →
            </Link>
            <Link
              href="/resumes"
              onClick={onClose}
              className="inline-flex items-center gap-1 font-medium text-primary hover:underline"
            >
              <FileText className="h-3.5 w-3.5" />
              去简历中心查看或绑定 →
            </Link>
          </div>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-t border-slate-100 dark:border-white/[0.08] bg-slate-50/60 dark:bg-white/[0.02]">
          <label className="inline-flex items-center gap-1.5 text-xs text-muted-foreground cursor-pointer select-none">
            <input
              type="checkbox"
              checked={dontAskAgain}
              onChange={(e) => setDontAskAgain(e.target.checked)}
              className="h-3.5 w-3.5 rounded border-slate-300 text-primary focus:ring-primary"
            />
            <span>以后直接开始，不再提示</span>
          </label>
          <div className="flex items-center gap-2">
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={onClose}
              className="h-8 rounded-lg px-3 text-xs"
            >
              先去调整
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={handleProceed}
              className={`h-8 rounded-lg px-3.5 text-xs gap-1.5 ${
                autoDeliver
                  ? 'bg-amber-600 hover:bg-amber-700 text-white'
                  : 'bg-primary hover:bg-primary/90 text-primary-foreground'
              }`}
            >
              {autoDeliver ? <Send className="h-3.5 w-3.5" /> : <Play className="h-3.5 w-3.5" />}
              <span>{proceedLabel}</span>
            </Button>
          </div>
        </div>
      </div>
    </div>,
    document.body
  )
}
