import { API_BASE } from "@/lib/api"
import { getPlatformDescriptor } from "@/lib/platforms"
import type { AnalysisTask, QueueSummary } from "@/app/boss/analysis/AiDeepReportPanel"

export const TERMINAL_ANALYSIS_STATUSES = new Set(["DONE", "FAILED", "CANCELLED"])

export function isActiveAnalysisTask(task: AnalysisTask) {
  return task.status === "QUEUED" || task.status === "COLLECTING" || task.status === "ANALYZING"
}

export function isTerminalAnalysisTask(task: AnalysisTask) {
  return TERMINAL_ANALYSIS_STATUSES.has(task.status)
}

/** 终态任务指纹：携带 status / finishedAt / retryCount，避免同一 taskId 重试后被旧记录误吞 */
export function analysisTaskTerminalFingerprint(task: AnalysisTask) {
  return `${task.id}:${task.status}:${task.finishedAt ?? ""}:${task.retryCount ?? 0}`
}

export function failedQueueDismissStorageKey(platform: string) {
  return `zeqi.aiQueue.dismissedFailed.${platform}`
}

export function hasUndismissedFailedTasks(tasks: AnalysisTask[], dismissed: ReadonlySet<string>) {
  return tasks.some((task) => task.status === "FAILED" && !dismissed.has(analysisTaskTerminalFingerprint(task)))
}

export function mergeDismissedFailedFingerprints(
  current: ReadonlySet<string>,
  tasks: AnalysisTask[],
  limit = 60,
): string[] {
  const next: string[] = []
  const seen = new Set<string>()
  for (const task of tasks) {
    if (task.status !== "FAILED") continue
    const fp = analysisTaskTerminalFingerprint(task)
    if (seen.has(fp)) continue
    seen.add(fp)
    next.push(fp)
  }
  for (const fp of current) {
    if (next.length >= limit) break
    if (seen.has(fp)) continue
    seen.add(fp)
    next.push(fp)
  }
  return next.slice(0, limit)
}

export type AnalysisTaskTarget = {
  platform: string
  jobId?: number | null
  jobKey?: string | null
  trackId?: number | null
}

export function matchesAnalysisTaskTarget(task: AnalysisTask, target: AnalysisTaskTarget) {
  if (!task.platform || !target.platform) return false
  if (getPlatformDescriptor(task.platform).platform !== getPlatformDescriptor(target.platform).platform) {
    return false
  }
  const idMatch = task.sourceRowId != null && target.jobId != null && task.sourceRowId === target.jobId
  const keyMatch = Boolean(task.jobKey && target.jobKey && task.jobKey === target.jobKey)
  if (!idMatch && !keyMatch) return false
  if (task.trackId && target.trackId && task.trackId !== target.trackId) return false
  return true
}

export function mergeAnalysisTasks(current: AnalysisTask[], updates: AnalysisTask[], historyLimit: number) {
  const seen = new Set<number>()
  const active: AnalysisTask[] = []
  const history: AnalysisTask[] = []
  for (const task of [...updates, ...current]) {
    if (seen.has(task.id)) continue
    seen.add(task.id)
    if (isActiveAnalysisTask(task)) {
      active.push(task)
    } else if (history.length < historyLimit) {
      history.push(task)
    }
  }
  return [...active, ...history]
}


export function jobTrackKey(jobId: number, trackId?: number | null) {
  return `${jobId}:${trackId ?? "default"}`
}

type EnqueueGroupResult = { success?: boolean; message?: string; tasks?: AnalysisTask[]; summary?: QueueSummary }

export async function enqueueAnalysisGroups(
  platform: string,
  jobs: { id: number; bestTrackId?: number | null }[],
  trackId: number | null,
  forceRefreshCompany: boolean,
) {
  const groups = new Map<number | null, number[]>()
  for (const job of jobs) {
    const effectiveTrackId = trackId ?? job.bestTrackId ?? null
    const group = groups.get(effectiveTrackId) ?? []
    group.push(job.id)
    groups.set(effectiveTrackId, group)
  }
  const results: EnqueueGroupResult[] = []
  for (const [effectiveTrackId, jobIds] of groups) {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ platform, jobIds, forceRefreshCompany, trackId: effectiveTrackId }),
      })
      const data: EnqueueGroupResult = await res.json().catch(() => ({}))
      results.push({ ...data, success: res.ok && Boolean(data.success) })
    } catch {
      results.push({ success: false, message: "提交 AI 深度分析队列失败，请检查后端连接" })
    }
  }
  return {
    success: results.every((r) => r.success),
    message: results.map((r) => r.message).filter(Boolean).join("；"),
    tasks: results.flatMap((r) => r.tasks ?? []),
    summary: results.findLast((r) => r.summary != null)?.summary,
  }
}
