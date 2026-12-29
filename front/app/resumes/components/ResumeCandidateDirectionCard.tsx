'use client'

import { useEffect, useMemo, useState } from 'react'
import { Check, Compass, Loader2, Plus, Sparkles, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { API_BASE } from '@/lib/api'
import { isImeSafeEnter } from '@/lib/utils'
import {
  type JobTrack,
  TRACK_PLATFORM_OPTIONS,
  normalizePlatformCode,
} from '@/app/preferences/components/job-track-types'
import type { ParsedResumeDraft, ResumeSummary } from '@/app/preferences/components/resume-types'

const UI_NOISE_TITLES = new Set([
  '求职偏好',
  '求职意向',
  '求职期望',
  '期望职位',
  '期望岗位',
  '偏好设置',
  '求职状态',
  '在线简历',
  '我的简历',
  '附件简历',
  '个人简历',
  '编辑简历',
  '添加求职期望',
  '管理求职意向',
])

const QUICK_COMMERCIAL_PLATFORMS = TRACK_PLATFORM_OPTIONS.filter((p) =>
  ['boss', 'zhilian', 'liepin', 'job51'].includes(p.code)
)

function cleanCandidateKeywords(raw: string[] | undefined | null): string[] {
  if (!Array.isArray(raw)) return []
  const seen = new Set<string>()
  const out: string[] = []
  for (const item of raw) {
    const trimmed = (item || '').trim()
    if (trimmed.length < 2 || trimmed.length > 24) continue
    if (UI_NOISE_TITLES.has(trimmed)) continue
    const key = trimmed.toLowerCase()
    if (seen.has(key)) continue
    seen.add(key)
    out.push(trimmed)
  }
  return out
}

interface ResumeCandidateDirectionCardProps {
  resume: ResumeSummary
  draft: ParsedResumeDraft
  tracks: JobTrack[]
  onTrackCreated: (created: JobTrack) => Promise<void> | void
  onNotice: (n: { type: 'success' | 'error' | 'warning' | 'info'; text: string }) => void
}

/**
 * 同步或上传母版简历后，若用户尚未建立对应求职方向，展示可编辑的候选方向与采集关键词，
 * 由用户确认/微调后一键创建真实 JobTrack 并自动绑定当前母版与画像。
 */
export default function ResumeCandidateDirectionCard({
  resume,
  draft,
  tracks,
  onTrackCreated,
  onNotice,
}: ResumeCandidateDirectionCardProps) {
  const realTracks = useMemo(() => tracks.filter((t) => !t.baselineOnly), [tracks])
  const boundRealTracks = useMemo(
    () => realTracks.filter((t) => t.resumeId === resume.id),
    [realTracks, resume.id]
  )
  const existingTrackNames = useMemo(
    () => new Set(realTracks.map((t) => t.name.trim().toLowerCase())),
    [realTracks]
  )

  const suggestedRoles = useMemo(
    () =>
      cleanCandidateKeywords(draft.suggestedTargetRoles).filter(
        (role) => !existingTrackNames.has(role.toLowerCase())
      ),
    [draft.suggestedTargetRoles, existingTrackNames]
  )
  const fallbackSkillHints = useMemo(
    () =>
      cleanCandidateKeywords(draft.coreSkills)
        .filter((s) => !existingTrackNames.has(s.toLowerCase()))
        .slice(0, 6),
    [draft.coreSkills, existingTrackNames]
  )

  const defaultPlatforms = useMemo(() => {
    const syncPlat = resume.platformSyncSource ? normalizePlatformCode(resume.platformSyncSource) : ''
    if (syncPlat && QUICK_COMMERCIAL_PLATFORMS.some((p) => p.code === syncPlat)) {
      return [syncPlat]
    }
    return ['boss']
  }, [resume.platformSyncSource])

  const [dismissedResumeIds, setDismissedResumeIds] = useState<Record<number, boolean>>({})
  const [directionName, setDirectionName] = useState('')
  const [keywords, setKeywords] = useState<string[]>([])
  const [keywordInput, setKeywordInput] = useState('')
  const [selectedPlatforms, setSelectedPlatforms] = useState<string[]>(defaultPlatforms)
  const [creating, setCreating] = useState(false)

  useEffect(() => {
    const initial = suggestedRoles.slice(0, 3)
    setKeywords(initial)
    setDirectionName(initial[0] || '')
    setKeywordInput('')
    setSelectedPlatforms(defaultPlatforms)
  }, [resume.id, suggestedRoles, defaultPlatforms])

  const isPureImage = resume.extractionStatus === 'IMAGE_ONLY'
  const isTailored = resume.resumeKind === 'TAILORED'
  const shouldShow =
    !isPureImage &&
    !isTailored &&
    !dismissedResumeIds[resume.id] &&
    boundRealTracks.length === 0 &&
    (realTracks.length === 0 || suggestedRoles.length > 0)

  if (!shouldShow) return null

  const addKeyword = (raw: string) => {
    const parts = raw
      .split(/[,，、/;\n]+/)
      .map((s) => s.trim())
      .filter((s) => s.length >= 2 && s.length <= 24 && !UI_NOISE_TITLES.has(s))
    if (parts.length === 0) return
    setKeywords((prev) => {
      const seen = new Set(prev.map((k) => k.toLowerCase()))
      const next = [...prev]
      for (const p of parts) {
        if (next.length >= 6) break
        if (!seen.has(p.toLowerCase())) {
          seen.add(p.toLowerCase())
          next.push(p)
        }
      }
      if (!directionName.trim() && next.length > 0) {
        setDirectionName(next[0])
      }
      return next
    })
  }

  const removeKeyword = (target: string) => {
    setKeywords((prev) => prev.filter((k) => k !== target))
  }

  const togglePlatform = (code: string) => {
    setSelectedPlatforms((prev) =>
      prev.includes(code) ? prev.filter((c) => c !== code) : [...prev, code]
    )
  }

  const handleCreate = async () => {
    const mergedKeywords = [...keywords]
    const pendingInput = keywordInput.trim()
    if (pendingInput && pendingInput.length >= 2 && !UI_NOISE_TITLES.has(pendingInput)) {
      if (!mergedKeywords.some((k) => k.toLowerCase() === pendingInput.toLowerCase())) {
        mergedKeywords.push(pendingInput)
      }
    }
    const finalName = (directionName.trim() || mergedKeywords[0] || '').trim()
    if (!finalName) {
      onNotice({ type: 'warning', text: '请先输入或点选至少一个目标岗位词，再创建求职方向。' })
      return
    }
    if (UI_NOISE_TITLES.has(finalName)) {
      onNotice({ type: 'warning', text: `「${finalName}」是平台栏目词，请填写具体岗位名称（如：运维工程师）。` })
      return
    }
    const finalKeywords =
      mergedKeywords.length > 0 ? mergedKeywords : [finalName]

    setCreating(true)
    try {
      const res = await fetch(`${API_BASE}/api/tracks`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name: finalName,
          searchKeywords: finalKeywords,
          resumeId: resume.id,
          platforms: selectedPlatforms,
          enabled: true,
          inheritBaseline: true,
          applyResumeDraft: true,
          quotaWeight: 1,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || !data.track) {
        onNotice({ type: 'error', text: data.message || '创建求职方向失败，请重试。' })
        return
      }
      setKeywordInput('')
      await onTrackCreated(data.track as JobTrack)
      onNotice({
        type: 'success',
        text: `已创建求职方向「${data.track.name}」（搜索词：${finalKeywords.join('、')}），并自动关联当前母版与简历画像。`,
      })
    } catch {
      onNotice({ type: 'error', text: '网络异常，无法创建求职方向。' })
    } finally {
      setCreating(false)
    }
  }

  return (
    <Card className="border-primary/30 bg-primary/[0.03] dark:bg-primary/[0.05] shadow-xs">
      <CardContent className="p-4 space-y-3">
        <div className="flex items-start justify-between gap-2">
          <div className="space-y-0.5 min-w-0">
            <div className="flex flex-wrap items-center gap-1.5 text-[13px] font-semibold text-foreground">
              <Sparkles className="h-3.5 w-3.5 text-primary shrink-0" />
              <span>
                {suggestedRoles.length > 0
                  ? '根据当前简历识别的候选求职方向'
                  : '还没有求职方向？用当前简历快速创建一个'}
              </span>
            </div>
            <p className="text-[11.5px] text-muted-foreground leading-relaxed">
              确认或微调下方方向名称与采集搜索词后一键创建，会自动关联本母版并带入简历中的城市、学历与技能画像，避免采集跑偏。
            </p>
          </div>
          <button
            type="button"
            title="暂不创建"
            aria-label="关闭候选方向推荐"
            onClick={() => setDismissedResumeIds((prev) => ({ ...prev, [resume.id]: true }))}
            className="rounded-lg p-1 text-muted-foreground hover:text-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 transition-colors cursor-pointer shrink-0"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-12 gap-2.5 items-start">
          <div className="md:col-span-4 space-y-1">
            <label className="text-[11px] font-medium text-muted-foreground">方向名称</label>
            <Input
              value={directionName}
              onChange={(e) => setDirectionName(e.target.value)}
              placeholder="如：运维工程师 / 产品经理"
              className="h-8 text-xs bg-white dark:bg-white/5"
            />
          </div>

          <div className="md:col-span-8 space-y-1">
            <label className="text-[11px] font-medium text-muted-foreground">
              采集搜索词（可删除或补充，回车添加）
            </label>
            <div className="flex flex-wrap items-center gap-1.5 rounded-lg border border-slate-200/90 dark:border-white/15 bg-white dark:bg-white/5 px-2 py-1.5 min-h-[32px]">
              {keywords.map((kw) => (
                <span
                  key={kw}
                  className="inline-flex items-center gap-1 rounded-full border border-primary/30 bg-primary/10 px-2 py-0.5 text-[11px] font-medium text-primary"
                >
                  <span>{kw}</span>
                  <button
                    type="button"
                    aria-label={`移除搜索词 ${kw}`}
                    onClick={() => removeKeyword(kw)}
                    className="opacity-70 hover:opacity-100 cursor-pointer"
                  >
                    <X className="h-2.5 w-2.5" />
                  </button>
                </span>
              ))}
              <input
                value={keywordInput}
                onChange={(e) => setKeywordInput(e.target.value)}
                onKeyDown={(e) => {
                  if (isImeSafeEnter(e)) {
                    e.preventDefault()
                    addKeyword(keywordInput)
                    setKeywordInput('')
                  }
                }}
                placeholder={keywords.length === 0 ? '输入目标岗位词回车，如：运维工程师' : '继续添加搜索词…'}
                className="flex-1 min-w-[120px] bg-transparent text-xs text-foreground outline-none placeholder:text-muted-foreground/70"
              />
              {keywordInput.trim() && (
                <button
                  type="button"
                  onClick={() => {
                    addKeyword(keywordInput)
                    setKeywordInput('')
                  }}
                  className="inline-flex items-center gap-0.5 rounded-md bg-primary/10 px-1.5 py-0.5 text-[10.5px] font-medium text-primary hover:bg-primary/20 cursor-pointer"
                >
                  <Plus className="h-3 w-3" />
                  加入
                </button>
              )}
            </div>
          </div>
        </div>

        {/* 可点选补充的其余候选词或核心技能 */}
        {(() => {
          const pickedSet = new Set(keywords.map((k) => k.toLowerCase()))
          const extraRoles = suggestedRoles.filter((r) => !pickedSet.has(r.toLowerCase()))
          const extraHints = extraRoles.length > 0 ? extraRoles : fallbackSkillHints.filter((s) => !pickedSet.has(s.toLowerCase()))
          if (extraHints.length === 0) return null
          return (
            <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
              <span className="text-muted-foreground">
                {extraRoles.length > 0 ? '更多识别候选：' : '简历技能参考（点击加入）：'}
              </span>
              {extraHints.slice(0, 6).map((item) => (
                <button
                  key={item}
                  type="button"
                  onClick={() => addKeyword(item)}
                  className="inline-flex items-center gap-0.5 rounded-full border border-slate-200/90 dark:border-white/15 bg-white dark:bg-white/[0.04] px-2 py-0.5 text-[11px] text-foreground/85 hover:border-primary/50 hover:text-primary transition-colors cursor-pointer"
                >
                  <Plus className="h-2.5 w-2.5 opacity-70" />
                  <span>{item}</span>
                </button>
              ))}
            </div>
          )
        })()}

        <div className="flex flex-wrap items-center justify-between gap-2.5 pt-1 border-t border-primary/15">
          <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
            <span>启用采集平台：</span>
            {QUICK_COMMERCIAL_PLATFORMS.map((p) => {
              const active = selectedPlatforms.includes(p.code)
              return (
                <button
                  key={p.code}
                  type="button"
                  aria-pressed={active}
                  onClick={() => togglePlatform(p.code)}
                  className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] transition-colors cursor-pointer ${
                    active
                      ? 'border-primary bg-primary/12 text-primary font-medium'
                      : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-muted-foreground hover:text-foreground'
                  }`}
                >
                  <PlatformBrandLogo platform={p.code} className="h-3 w-3 rounded-[2px]" />
                  <span>{p.short}</span>
                  {active && <Check className="h-2.5 w-2.5 stroke-[3]" />}
                </button>
              )
            })}
          </div>

          <Button
            type="button"
            size="sm"
            disabled={creating || (!directionName.trim() && keywords.length === 0 && !keywordInput.trim())}
            onClick={() => void handleCreate()}
            className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs gap-1.5 shrink-0"
          >
            {creating ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Compass className="h-3.5 w-3.5" />}
            <span>{creating ? '创建中…' : '确认创建求职方向'}</span>
          </Button>
        </div>
      </CardContent>
    </Card>
  )
}
