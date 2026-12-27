import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

function loadTsModule(relativePath, mocks = {}) {
  const source = readFileSync(new URL(relativePath, import.meta.url), 'utf8')
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  runInNewContext(outputText, {
    exports,
    require: (name) => mocks[name] ?? {},
  })
  return exports
}

const platformsMock = {
  getPlatformDescriptor: (raw) => {
    const norm = String(raw || '').trim().toLowerCase()
    if (norm === 'job51' || norm === '51job') return { platform: '51job' }
    return { platform: norm || 'boss' }
  },
}

function loadAnalysisTasks() {
  return loadTsModule('../lib/analysis-tasks.ts', {
    '@/lib/api': { API_BASE: 'http://127.0.0.1:9527' },
    '@/lib/platforms': platformsMock,
  })
}

test('terminal status and fingerprint distinguish retried tasks sharing the same id', () => {
  const mod = loadAnalysisTasks()

  assert.equal(mod.isTerminalAnalysisTask({ id: 1, status: 'DONE' }), true)
  assert.equal(mod.isTerminalAnalysisTask({ id: 1, status: 'FAILED' }), true)
  assert.equal(mod.isTerminalAnalysisTask({ id: 1, status: 'CANCELLED' }), true)
  assert.equal(mod.isTerminalAnalysisTask({ id: 1, status: 'QUEUED' }), false)
  assert.equal(mod.isTerminalAnalysisTask({ id: 1, status: 'ANALYZING' }), false)

  const firstFail = { id: 401, status: 'FAILED', finishedAt: '2026-12-27 16:00:00', retryCount: 0 }
  const retriedFail = { id: 401, status: 'FAILED', finishedAt: '2026-12-27 16:15:00', retryCount: 1 }
  const retriedDone = { id: 401, status: 'DONE', finishedAt: '2026-12-27 16:20:00', retryCount: 2 }

  assert.notEqual(
    mod.analysisTaskTerminalFingerprint(firstFail),
    mod.analysisTaskTerminalFingerprint(retriedFail),
  )
  assert.notEqual(
    mod.analysisTaskTerminalFingerprint(retriedFail),
    mod.analysisTaskTerminalFingerprint(retriedDone),
  )
})

test('dismissing idle failed queue hides existing failures but resurfaces when the same task fails again after retry', () => {
  const mod = loadAnalysisTasks()

  const failA = { id: 10, status: 'FAILED', finishedAt: '2026-12-27 15:00:00', retryCount: 0 }
  const failB = { id: 11, status: 'FAILED', finishedAt: '2026-12-27 15:05:00', retryCount: 0 }
  const doneC = { id: 12, status: 'DONE', finishedAt: '2026-12-27 15:10:00', retryCount: 0 }

  assert.equal(mod.hasUndismissedFailedTasks([failA, failB, doneC], new Set()), true)

  const dismissed = new Set(mod.mergeDismissedFailedFingerprints(new Set(), [failA, failB, doneC]))
  assert.equal(dismissed.size, 2)
  assert.equal(mod.hasUndismissedFailedTasks([failA, failB, doneC], dismissed), false)

  // 同一个 taskId=10 重试后再次失败，必须重新弹出提醒，不能被旧指纹吞掉
  const failARetried = { id: 10, status: 'FAILED', finishedAt: '2026-12-27 17:00:00', retryCount: 1 }
  assert.equal(mod.hasUndismissedFailedTasks([failARetried, failB, doneC], dismissed), true)
})

test('matchesAnalysisTaskTarget respects platform alias, rowId/jobKey, and trackId isolation', () => {
  const mod = loadAnalysisTasks()

  const task = {
    id: 402,
    platform: 'job51',
    sourceRowId: 88,
    jobKey: 'job51:88',
    trackId: 3,
    status: 'DONE',
  }

  assert.equal(mod.matchesAnalysisTaskTarget(task, { platform: '51job', jobId: 88, jobKey: 'other', trackId: 3 }), true)
  assert.equal(mod.matchesAnalysisTaskTarget(task, { platform: '51job', jobId: null, jobKey: 'job51:88', trackId: null }), true)
  assert.equal(mod.matchesAnalysisTaskTarget(task, { platform: 'boss', jobId: 88, jobKey: 'job51:88', trackId: 3 }), false)
  assert.equal(mod.matchesAnalysisTaskTarget(task, { platform: '51job', jobId: 88, jobKey: 'job51:88', trackId: 9 }), false)
})
