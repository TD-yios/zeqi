'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { BookUser, CheckCircle2, RefreshCw, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { API_BASE } from '@/lib/api'
import { AUTH_CSRF_HEADER, AUTH_CSRF_VALUE } from '@/lib/auth'
import { DossierPanel } from './DossierPanel'
import { MemoryPanel } from './MemoryPanel'
import { ManageMenu, ManagementDrawer, TransferDialog, healthCheckLabels } from './MemoryTools'
import {
  type Actions, type Change, type HealthCheck, type ManagePanel, type PromptTone, type Workspace, iconAction,
} from './career'

const base = API_BASE + '/api/career'
const csrfHeaders = { [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE }
type Prompt = { title: string; message: string; change: Change; tone: PromptTone }

/**
 * 参谋右上角「我的资料」抽屉：完整承载职业画像、补充经历、求职偏好与低频管理工具，
 * 平时隐藏不打扰，点击即开，且保留与 ConfirmDialog / 原生 <dialog> / Popover 零层级冲突的滑出结构。
 */
export function ProfileDrawer({
  open, onClose, onDataMutated,
}: {
  open: boolean
  onClose: () => void
  onDataMutated?: () => void
}) {
  const [data, setData] = useState<Workspace | null>(null)
  const [busy, setBusy] = useState(false)
  const [panel, setPanel] = useState<ManagePanel>(null)
  const [transfer, setTransfer] = useState<'import' | 'export' | null>(null)
  const [activeFilter, setActiveFilter] = useState<HealthCheck | null>(null)
  const [searchQuery, setSearchQuery] = useState('')
  const [searchOpen, setSearchOpen] = useState(false)
  const [searchResult, setSearchResult] = useState<{
    query: string; revision: number; observedAt: string; ids: string[]; error?: boolean
  }>()
  const [prompt, setPrompt] = useState<Prompt | null>(null)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const seq = useRef(0)
  const writing = useRef(false)

  const load = useCallback(async (signal?: AbortSignal) => {
    const n = ++seq.current
    try {
      const response = await fetch(base, { cache: 'no-store', signal })
      if (!response.ok) throw new Error()
      const view: Workspace = await response.json()
      if (n === seq.current) { setData(view); setError('') }
    } catch {
      if (!signal?.aborted && n === seq.current) setError('未能读取本机职业资料，请检查服务后刷新。')
    }
  }, [])

  useEffect(() => {
    if (!open) return
    const req = new AbortController()
    void load(req.signal)
    return () => req.abort()
  }, [open, load])

  useEffect(() => {
    if (!open) return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !e.defaultPrevented && !prompt && !transfer && !document.querySelector('dialog[open], [popover]:popover-open')) {
        onClose()
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [open, onClose, prompt, transfer])

  useEffect(() => {
    if (!notice) return
    const handle = window.setTimeout(() => setNotice(''), 3500)
    return () => window.clearTimeout(handle)
  }, [notice])

  const term = searchQuery.trim()
  const revision = data?.revision ?? -1
  const observedAt = data?.observedAt ?? ''

  useEffect(() => {
    if (!open || !term || !data) return
    const abort = new AbortController()
    const timer = setTimeout(async () => {
      try {
        const res = await fetch(base + '/memory/search', {
          method: 'POST',
          signal: abort.signal,
          headers: { ...csrfHeaders, 'Content-Type': 'application/json' },
          body: JSON.stringify({ query: term }),
        })
        if (!res.ok) throw new Error()
        const { ids } = await res.json()
        if (!abort.signal.aborted) setSearchResult({ query: term, revision, observedAt, ids })
      } catch {
        if (!abort.signal.aborted) setSearchResult({ query: term, revision, observedAt, ids: [], error: true })
      }
    }, 200)
    return () => { clearTimeout(timer); abort.abort() }
  }, [open, data, revision, observedAt, term])

  if (!open || typeof document === 'undefined') return null

  async function save({ path, method = 'POST', body, success }: Change) {
    if (!data || writing.current) return false
    writing.current = true
    seq.current++
    setBusy(true); setError(''); setNotice('')
    try {
      const binary = body instanceof File
      const res = await fetch(base + path + (path.includes('?') ? '&' : '?') + 'revision=' + data.revision, {
        method,
        headers: { 'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...csrfHeaders },
        body: binary ? body : body === undefined ? undefined : JSON.stringify(body),
      })
      const result = await res.json().catch(() => ({}))
      if (!res.ok) {
        setError(
          res.status === 409 ? result.message || '资料已更新，请刷新后再操作。'
          : res.status === 400 ? result.message || '请核对填写内容。'
          : '操作失败，请检查本机服务和解锁状态。'
        )
        return false
      }
      await load()
      onDataMutated?.()
      setNotice(
        typeof result?.imported === 'number'
          ? '已导入 ' + result.imported + ' 条待核对记录，跳过 ' + result.skipped + ' 条。'
            + (result.personalOnly ? '其中 ' + result.personalOnly + ' 条未匹配到方向，已设为仅个人记录。' : '')
            + '可在时光机中恢复导入前的资料。'
        : typeof result?.dismissed === 'number'
          ? '已忽略全部 ' + result.dismissed + ' 条历史线索'
        : success || '已保存'
      )
      return true
    } catch {
      setError('连接中断，请刷新核对本机资料。')
      return false
    } finally {
      setBusy(false); writing.current = false
    }
  }

  const latestSearch = searchResult?.query === term && searchResult.revision === revision && searchResult.observedAt === observedAt
    ? searchResult : undefined

  const filteredEntries = data
    ? (term
        ? data.entries.filter(e => latestSearch?.ids?.includes(e.id))
        : activeFilter
          ? data.entries.filter(e => {
              if (activeFilter === 'pending') return e.status === 'PROPOSED'
              if (activeFilter === 'recheck') return e.needsRecheck
              if (activeFilter === 'expired') return !!e.expiresAt && e.expiresAt <= data.observedAt
              return !!e.reviewAfterAt && e.reviewAfterAt <= data.observedAt
            })
          : null)
    : null

  const filterLabel = term
    ? (!latestSearch ? '查找中…' : latestSearch.error ? '查找失败，请重试' : `搜索结果 · ${filteredEntries?.length ?? 0} 条`)
    : activeFilter
      ? `${healthCheckLabels[activeFilter]} · ${filteredEntries?.length ?? 0} 条`
      : ''

  const actions: Actions | null = data && {
    data, busy, error,
    clearError: () => setError(''),
    reload: load,
    save,
    ask: (title, message, change, tone = 'info') => setPrompt({ title, message, change, tone }),
  }

  return createPortal(
    <div className="fixed inset-0 z-[60] flex justify-end bg-foreground/25 backdrop-blur-[1px]" onClick={e => { if (e.target === e.currentTarget) onClose() }}>
      <aside
        aria-label="我的资料"
        className="flex h-full w-[min(96vw,880px)] flex-col border-l border-border bg-background shadow-2xl"
      >
        <header className="sticky top-0 z-10 flex items-center justify-between gap-3 border-b border-border bg-card/95 px-6 py-4 backdrop-blur">
          <div className="flex items-center gap-2.5">
            <span className="flex h-8 w-8 items-center justify-center rounded-lg bg-primary/10 text-primary">
              <BookUser size={17} />
            </span>
            <div>
              <h2 className="text-base font-semibold text-foreground">我的资料</h2>
              <p className="text-xs text-muted-foreground">参谋对你的了解、补充经历与个人求职偏好（全部存留本机）</p>
            </div>
          </div>
          <div className="flex items-center gap-2">
            {data && (
              <ManageMenu
                data={data}
                busy={busy}
                activePanel={panel}
                onSelectPanel={next => {
                  setPanel(next)
                  if (next === 'health') setSearchOpen(true)
                }}
                onOpenTransfer={kind => { setError(''); setTransfer(kind) }}
              />
            )}
            <button type="button" className={iconAction} aria-label="关闭我的资料" onClick={onClose}>
              <X size={18} />
            </button>
          </div>
        </header>

        <div className="flex-1 space-y-6 overflow-y-auto px-6 py-5">
          {error && (
            <div role="alert" className="flex items-center justify-between gap-2 rounded-xl border border-destructive/20 bg-card px-4 py-2.5 text-sm text-rose-700 dark:text-rose-400">
              <span>{error}</span>
              <Button variant="ghost" size="sm" disabled={busy} onClick={() => void load()}>
                <RefreshCw size={14} />刷新资料
              </Button>
            </div>
          )}

          {notice && !error && (
            <div role="status" className="flex items-center gap-2 rounded-xl border border-primary/20 bg-card px-4 py-2.5 text-sm text-primary">
              <CheckCircle2 size={16} />
              <span className="privacy-mask tabular-nums">{notice}</span>
            </div>
          )}

          {actions ? (
            <>
              <ManagementDrawer
                {...actions}
                panel={panel}
                close={() => setPanel(null)}
                activeFilter={activeFilter}
                onToggleFilter={key => {
                  setSearchQuery('')
                  setActiveFilter(prev => prev === key ? null : key)
                }}
              />
              <DossierPanel {...actions} />
              <MemoryPanel
                {...actions}
                filteredEntries={filteredEntries}
                filterLabel={filterLabel}
                searchQuery={searchQuery}
                searchOpen={searchOpen}
                setSearchQuery={q => { setSearchQuery(q); setActiveFilter(null) }}
                setSearchOpen={setSearchOpen}
                clearFilter={() => { setSearchQuery(''); setActiveFilter(null) }}
                activeFilter={activeFilter}
              />
            </>
          ) : (
            !error && <p className="py-20 text-center text-sm text-muted-foreground">正在读取本机职业资料…</p>
          )}
        </div>
      </aside>

      {actions && transfer && (
        <TransferDialog
          {...actions}
          importing={transfer === 'import'}
          close={() => { setError(''); setTransfer(null) }}
        />
      )}

      <ConfirmDialog
        open={!!prompt}
        title={prompt?.title || ''}
        description={prompt?.message}
        tone={prompt?.tone ?? 'info'}
        loading={busy}
        confirmLabel="确认"
        onClose={() => setPrompt(null)}
        onConfirm={async () => { if (prompt) await save(prompt.change); setPrompt(null) }}
      />
    </div>,
    document.body
  )
}
