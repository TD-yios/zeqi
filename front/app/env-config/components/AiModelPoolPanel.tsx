'use client'

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import {
  AlertTriangle,
  BarChart3,
  CheckCircle2,
  Cloud,
  Cpu,
  Edit3,
  Eye,
  EyeOff,
  Globe,
  KeyRound,
  Layers,
  Loader2,
  Plus,
  RefreshCw,
  Route,
  Search,
  Server,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Star,
  Trash2,
  Wifi,
  Wrench,
  X,
  Zap,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { CollapsibleSection } from '@/components/ui/collapsible-section'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Switch } from '@/components/ui/switch'
import { InfoTip } from '@/components/ui/tooltip'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { API_BASE } from '@/lib/api'
import { gatewayOrigin, needsGatewayKeyConfirmation, resolveDraftKeySourceOrigin } from '@/lib/llm-gateway'
import AiSceneRoutingTab from './AiSceneRoutingTab'
import AiUsageLedgerTab from './AiUsageLedgerTab'
import {
  formatCurrencyMap,
  formatTokenCount,
  type AiProtocol,
  type ApiKeyAction,
  type ProviderCapabilities,
  type ProviderPreset,
  type ProviderSummary,
  type ProxyMode,
  type SceneRouteItem,
  type UsageSummary,
} from './ai-routing-types'

interface AiModelPoolPanelProps {
  onPoolConfiguredChange?: (configured: boolean) => void
}

type CustomHeaderRow = {
  id: string
  key: string
  value: string
}

type EditorDraft = {
  id: string | null
  version: number | null
  originalOrigin: string | null
  apiKeyMasked: string
  hasApiKey: boolean
  name: string
  protocol: AiProtocol
  baseUrl: string
  apiKeyAction: ApiKeyAction
  apiKey: string
  keySourceOrigin: string | null
  confirmedKeyOrigin: string | null
  defaultModel: string
  cachedModels: string[]
  proxyMode: ProxyMode
  proxyUrl: string
  reasoningEffort: string
  capabilities: ProviderCapabilities
  customHeaders: CustomHeaderRow[]
  customHeadersSourceOrigin: string | null
  confirmedCustomHeadersOrigin: string | null
  currency: 'CNY' | 'USD'
  inputPricePer1m: string
  outputPricePer1m: string
  primary: boolean
  allowAsFallback: boolean
  enabled: boolean
}

let customHeaderRowSeq = 0
function nextCustomHeaderRowId(): string {
  customHeaderRowSeq += 1
  return `hdr_${customHeaderRowSeq}`
}

function customHeadersRecordToRows(record?: Record<string, string> | null): CustomHeaderRow[] {
  if (!record) return []
  return Object.entries(record)
    .filter(([k, v]) => Boolean(k.trim()) || Boolean(v.trim()))
    .map(([key, value]) => ({ id: nextCustomHeaderRowId(), key, value }))
}

function hasAnyCustomHeader(rows: CustomHeaderRow[]): boolean {
  return rows.some((r) => Boolean(r.key.trim()) || Boolean(r.value.trim()))
}

function buildCustomHeadersPayload(
  rows: CustomHeaderRow[]
): { ok: true; headers: Record<string, string> } | { ok: false; error: string } {
  const out: Record<string, string> = {}
  const seenLower = new Set<string>()
  let count = 0
  for (const row of rows) {
    const key = row.key.trim()
    const value = row.value.trim()
    if (!key && !value) continue
    if (!key) return { ok: false, error: '自定义请求头名称不能为空（可填完整或删除该行）' }
    if (!value) return { ok: false, error: `自定义请求头「${key}」的值不能为空` }
    const lower = key.toLowerCase()
    if (seenLower.has(lower)) {
      return { ok: false, error: `存在重复的自定义请求头（忽略大小写）：${key}` }
    }
    seenLower.add(lower)
    count += 1
    if (count > 20) {
      return { ok: false, error: '自定义请求头最多支持配置 20 项' }
    }
    out[key] = value
  }
  return { ok: true, headers: out }
}

const EMPTY_DRAFT: EditorDraft = {
  id: null,
  version: null,
  originalOrigin: null,
  apiKeyMasked: '',
  hasApiKey: false,
  name: '',
  protocol: 'OPENAI_COMPAT',
  baseUrl: '',
  apiKeyAction: 'REPLACE',
  apiKey: '',
  keySourceOrigin: null,
  confirmedKeyOrigin: null,
  defaultModel: '',
  cachedModels: [],
  proxyMode: 'DIRECT',
  proxyUrl: '',
  reasoningEffort: 'auto',
  capabilities: {},
  customHeaders: [],
  customHeadersSourceOrigin: null,
  confirmedCustomHeadersOrigin: null,
  currency: 'CNY',
  inputPricePer1m: '',
  outputPricePer1m: '',
  primary: false,
  allowAsFallback: false,
  enabled: true,
}

function isLocalUrl(rawUrl: string): boolean {
  try {
    const u = new URL(rawUrl.trim())
    const h = u.hostname.toLowerCase()
    return h === 'localhost'
      || h === '::1'
      || h === '0.0.0.0'
      || h === 'ollama'
      || h === 'host.docker.internal'
      || h.startsWith('127.')
      || h.startsWith('192.168.')
      || h.startsWith('10.')
      || u.port === '11434'
  } catch {
    return false
  }
}

function formatCooldown(seconds: number): string {
  const m = Math.floor(seconds / 60)
  const s = seconds % 60
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
}

function draftFromProvider(p: ProviderSummary): EditorDraft {
  const origin = gatewayOrigin(p.baseUrl)
  const headerRows = customHeadersRecordToRows(p.customHeaders)
  return {
    id: p.id,
    version: p.version,
    originalOrigin: origin,
    apiKeyMasked: p.apiKeyMasked || '',
    hasApiKey: p.hasApiKey,
    name: p.name,
    protocol: (p.protocol === 'OLLAMA' ? 'OLLAMA' : 'OPENAI_COMPAT') as AiProtocol,
    baseUrl: p.baseUrl,
    apiKeyAction: p.hasApiKey ? 'KEEP' : (p.protocol === 'OLLAMA' ? 'CLEAR' : 'REPLACE'),
    apiKey: '',
    keySourceOrigin: null,
    confirmedKeyOrigin: null,
    defaultModel: p.defaultModel,
    cachedModels: p.cachedModels || [],
    proxyMode: p.proxyMode || 'FOLLOW_GLOBAL',
    proxyUrl: p.proxyUrl || '',
    reasoningEffort: p.reasoningEffort || 'auto',
    capabilities: { ...(p.capabilities || {}) },
    customHeaders: headerRows,
    customHeadersSourceOrigin: headerRows.length > 0 ? origin : null,
    confirmedCustomHeadersOrigin: null,
    currency: p.currency === 'USD' ? 'USD' : 'CNY',
    inputPricePer1m: p.inputPricePer1m != null ? String(p.inputPricePer1m) : '',
    outputPricePer1m: p.outputPricePer1m != null ? String(p.outputPricePer1m) : '',
    primary: p.primary,
    allowAsFallback: p.allowAsFallback,
    enabled: p.enabled,
  }
}

function presetIcon(preset: ProviderPreset) {
  if (preset.protocol === 'OLLAMA') return <Cpu className="h-3.5 w-3.5 text-emerald-600 dark:text-emerald-400" />
  if (preset.capabilities?.supportsNativeSearch) return <Globe className="h-3.5 w-3.5 text-sky-600 dark:text-sky-400" />
  return <Cloud className="h-3.5 w-3.5 text-primary" />
}

export default function AiModelPoolPanel({ onPoolConfiguredChange }: AiModelPoolPanelProps) {
  const { privacyMode } = usePrivacy()

  const [loading, setLoading] = useState(true)
  const [providers, setProviders] = useState<ProviderSummary[]>([])
  const [routes, setRoutes] = useState<SceneRouteItem[]>([])
  const [presets, setPresets] = useState<ProviderPreset[]>([])
  const [webSearchProvider, setWebSearchProvider] = useState<string>('NONE')
  const [hasLegacySearchKey, setHasLegacySearchKey] = useState(false)
  const [usage, setUsage] = useState<UsageSummary | null>(null)
  const [usageLoading, setUsageLoading] = useState(false)

  // 折叠进阶区（当有 >=2 张卡或用户自定义过路由时自动展开）
  const [advancedOpen, setAdvancedOpen] = useState(false)
  const advancedInitializedRef = useRef(false)
  const prevProviderCountRef = useRef(0)
  const hasLoadedOnceRef = useRef(false)
  const [advancedTab, setAdvancedTab] = useState<'routes' | 'usage'>('routes')

  // 全局可选 AI_PROXY（仅用于存量升级用户与选择 FOLLOW_GLOBAL 的渠道查看/修改/清空）
  const [globalProxy, setGlobalProxy] = useState('')
  const [savedGlobalProxy, setSavedGlobalProxy] = useState('')
  const [savingGlobalProxy, setSavingGlobalProxy] = useState(false)
  const [globalProxyNotice, setGlobalProxyNotice] = useState<{ ok: boolean; text: string } | null>(null)

  // 0 模型空态首配表单
  const [quickDraft, setQuickDraft] = useState<EditorDraft>({ ...EMPTY_DRAFT, primary: true })
  const [quickShowKey, setQuickShowKey] = useState(false)
  const [quickTesting, setQuickTesting] = useState(false)
  const [quickFetchingModels, setQuickFetchingModels] = useState(false)
  const [quickSaving, setQuickSaving] = useState(false)
  const [quickNotice, setQuickNotice] = useState<{ ok: boolean; text: string } | null>(null)

  // 卡片操作态
  const [busyCardId, setBusyCardId] = useState<string | null>(null)
  const [testingWebSearch, setTestingWebSearch] = useState(false)
  const [togglingWebSearch, setTogglingWebSearch] = useState(false)
  const [deleteTarget, setDeleteTarget] = useState<ProviderSummary | null>(null)
  const [deleting, setDeleting] = useState(false)

  // 统一新建/编辑抽屉弹窗
  const [drawerOpen, setDrawerOpen] = useState(false)
  const [draft, setDraft] = useState<EditorDraft>(EMPTY_DRAFT)
  const [drawerShowKey, setDrawerShowKey] = useState(false)
  const [drawerHeadersOpen, setDrawerHeadersOpen] = useState(false)
  const [drawerSaving, setDrawerSaving] = useState(false)
  const [drawerTesting, setDrawerTesting] = useState(false)
  const [drawerFetchingModels, setDrawerFetchingModels] = useState(false)
  const [drawerNotice, setDrawerNotice] = useState<{ ok: boolean; text: string } | null>(null)

  // 统一反馈弹窗
  const [dialogResult, setDialogResult] = useState<{ ok: boolean; title: string; message: string } | null>(null)

  const loadUsage = useCallback(async () => {
    setUsageLoading(true)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/usage?days=30`, { cache: 'no-store' })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.data) {
        setUsage(data.data as UsageSummary)
      }
    } catch {
      // 忽略账本加载失败，不阻断配置页
    } finally {
      setUsageLoading(false)
    }
  }, [])

  const loadGlobalProxy = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/config/AI_PROXY`, { cache: 'no-store' })
      if (!res.ok) {
        setGlobalProxy('')
        setSavedGlobalProxy('')
        return
      }
      const data = await res.json().catch(() => ({}))
      const val = String(data?.data?.configValue || '').trim()
      setGlobalProxy(val)
      setSavedGlobalProxy(val)
    } catch {
      // 忽略全局代理读取失败，不阻断配置页
    }
  }, [])

  const handleSaveGlobalProxy = async (nextValue: string) => {
    setSavingGlobalProxy(true)
    setGlobalProxyNotice(null)
    try {
      const trimmed = nextValue.trim()
      const res = await fetch(`${API_BASE}/api/config`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ AI_PROXY: trimmed }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setGlobalProxy(trimmed)
        setSavedGlobalProxy(trimmed)
        setGlobalProxyNotice({
          ok: true,
          text: trimmed ? '已更新全局 AI_PROXY' : '已清空全局 AI_PROXY（将跟随系统环境变量或直连）',
        })
      } else {
        setGlobalProxyNotice({ ok: false, text: data.message || '保存全局 AI_PROXY 失败' })
      }
    } catch {
      setGlobalProxyNotice({ ok: false, text: '无法连接后端服务，保存失败' })
    } finally {
      setSavingGlobalProxy(false)
    }
  }

  const loadOverview = useCallback(async () => {
    if (!hasLoadedOnceRef.current) {
      setLoading(true)
    }
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/overview`, { cache: 'no-store' })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        hasLoadedOnceRef.current = true
        const nextProviders: ProviderSummary[] = Array.isArray(data.providers) ? data.providers : []
        const nextRoutes: SceneRouteItem[] = Array.isArray(data.routes) ? data.routes : []
        const nextPresets: ProviderPreset[] = Array.isArray(data.presets) ? data.presets : []
        setProviders(nextProviders)
        setRoutes(nextRoutes)
        setPresets(nextPresets)
        setWebSearchProvider(String(data.webSearchProvider || 'NONE').toUpperCase())
        setHasLegacySearchKey(Boolean(data.hasLegacySearchKey))
        onPoolConfiguredChange?.(Boolean(data.anyConfigured))

        if (!advancedInitializedRef.current) {
          const hasCustomRoute = nextRoutes.some(
            (r) => Boolean(r.providerId || r.modelOverride || r.fallbackMode !== 'OFF')
          )
          setAdvancedOpen(nextProviders.length >= 2 || hasCustomRoute)
          advancedInitializedRef.current = true
        } else if (prevProviderCountRef.current < 2 && nextProviders.length >= 2) {
          setAdvancedOpen(true)
        }
        prevProviderCountRef.current = nextProviders.length
      }
    } finally {
      setLoading(false)
    }
  }, [onPoolConfiguredChange])

  useEffect(() => {
    void loadOverview()
    void loadUsage()
    void loadGlobalProxy()
  }, [loadOverview, loadUsage, loadGlobalProxy])

  const closeDrawer = useCallback(() => {
    setDrawerOpen(false)
    setDrawerShowKey(false)
    setDrawerHeadersOpen(false)
    setDrawerNotice(null)
    setDraft(EMPTY_DRAFT)
  }, [])

  useEffect(() => {
    if (!drawerOpen) return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') closeDrawer()
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [drawerOpen, closeDrawer])

  const openCreateDrawer = () => {
    setDraft({
      ...EMPTY_DRAFT,
      primary: providers.length === 0,
      proxyMode: 'DIRECT',
    })
    setDrawerShowKey(false)
    setDrawerHeadersOpen(false)
    setDrawerNotice(null)
    setDrawerOpen(true)
  }

  const openEditDrawer = (p: ProviderSummary) => {
    setDraft(draftFromProvider(p))
    setDrawerShowKey(false)
    setDrawerHeadersOpen(false)
    setDrawerNotice(null)
    setDrawerOpen(true)
  }

  const applyPresetToDraft = (preset: ProviderPreset, target: 'quick' | 'drawer') => {
    const isOllama = preset.protocol === 'OLLAMA'
    const nextOrigin = gatewayOrigin(preset.baseUrl)
    const buildNext = (prev: EditorDraft): EditorDraft => {
      const originChanged = Boolean(nextOrigin && nextOrigin !== gatewayOrigin(prev.baseUrl))
      const originDiffersFromSaved = Boolean(prev.originalOrigin && nextOrigin && nextOrigin !== prev.originalOrigin)
      let nextKeyAction: ApiKeyAction = prev.apiKeyAction
      let nextApiKey = prev.apiKey
      let nextKeySourceOrigin = prev.keySourceOrigin
      if (isOllama) {
        nextKeyAction = 'CLEAR'
        nextApiKey = ''
        nextKeySourceOrigin = null
      } else if (!prev.id || prev.apiKeyAction === 'CLEAR' || originDiffersFromSaved) {
        nextKeyAction = 'REPLACE'
        if (originChanged || prev.apiKeyAction === 'CLEAR') {
          nextApiKey = ''
          nextKeySourceOrigin = null
        }
      } else if (originChanged) {
        nextApiKey = ''
        nextKeySourceOrigin = null
      }
      return {
        ...prev,
        name: preset.name,
        protocol: (isOllama ? 'OLLAMA' : 'OPENAI_COMPAT') as AiProtocol,
        baseUrl: preset.baseUrl,
        defaultModel: preset.suggestedModel,
        cachedModels: originChanged ? [] : prev.cachedModels,
        proxyMode: preset.proxyMode || 'DIRECT',
        currency: preset.currency === 'USD' ? 'USD' : 'CNY',
        inputPricePer1m: preset.inputPricePer1m != null ? String(preset.inputPricePer1m) : '',
        outputPricePer1m: preset.outputPricePer1m != null ? String(preset.outputPricePer1m) : '',
        capabilities: { ...(preset.capabilities || {}) },
        customHeaders: originChanged ? [] : prev.customHeaders,
        customHeadersSourceOrigin: originChanged ? null : prev.customHeadersSourceOrigin,
        confirmedCustomHeadersOrigin: null,
        apiKeyAction: nextKeyAction,
        apiKey: nextApiKey,
        keySourceOrigin: nextKeySourceOrigin,
        confirmedKeyOrigin: null,
      }
    }
    if (target === 'quick') {
      setQuickDraft(buildNext)
      setQuickNotice(null)
    } else {
      setDraft(buildNext)
      setDrawerNotice(null)
    }
  }

  const parseOptionalPrice = (raw: string): number | null => {
    const t = raw.trim()
    if (!t) return null
    const num = Number(t)
    return Number.isFinite(num) && num >= 0 ? num : null
  }

  const quickDraftOrigin = gatewayOrigin(quickDraft.baseUrl)
  const quickNeedsKeyConfirm = useMemo(() => {
    if (quickDraft.protocol === 'OLLAMA' || quickDraft.apiKeyAction !== 'REPLACE') return false
    return needsGatewayKeyConfirmation({
      draftBaseUrl: quickDraft.baseUrl,
      draftApiKey: quickDraft.apiKey,
      savedBaseUrl: '',
      savedApiKey: '',
      keySourceOrigin: quickDraft.keySourceOrigin,
      confirmedKeyOrigin: quickDraft.confirmedKeyOrigin,
    })
  }, [quickDraft.protocol, quickDraft.apiKeyAction, quickDraft.baseUrl, quickDraft.apiKey, quickDraft.keySourceOrigin, quickDraft.confirmedKeyOrigin])

  const drawerDraftOrigin = gatewayOrigin(draft.baseUrl)
  const drawerOriginChanged = useMemo(() => {
    if (!draft.id || !draft.hasApiKey || !draft.originalOrigin) return false
    const nextOrigin = gatewayOrigin(draft.baseUrl)
    return Boolean(nextOrigin && nextOrigin !== draft.originalOrigin && draft.apiKeyAction === 'KEEP')
  }, [draft.id, draft.hasApiKey, draft.originalOrigin, draft.baseUrl, draft.apiKeyAction])

  const drawerUnsavedKeyNeedsConfirm = useMemo(() => {
    if (draft.protocol === 'OLLAMA' || draft.apiKeyAction !== 'REPLACE') return false
    return needsGatewayKeyConfirmation({
      draftBaseUrl: draft.baseUrl,
      draftApiKey: draft.apiKey,
      savedBaseUrl: '',
      savedApiKey: '',
      keySourceOrigin: draft.keySourceOrigin,
      confirmedKeyOrigin: draft.confirmedKeyOrigin,
    })
  }, [draft.protocol, draft.apiKeyAction, draft.baseUrl, draft.apiKey, draft.keySourceOrigin, draft.confirmedKeyOrigin])

  const drawerHeadersNeedsConfirm = useMemo(() => {
    if (!hasAnyCustomHeader(draft.customHeaders) || !drawerDraftOrigin) return false
    if (!draft.customHeadersSourceOrigin || draft.customHeadersSourceOrigin === drawerDraftOrigin) return false
    return draft.confirmedCustomHeadersOrigin !== drawerDraftOrigin
  }, [draft.customHeaders, draft.customHeadersSourceOrigin, draft.confirmedCustomHeadersOrigin, drawerDraftOrigin])

  const drawerBlockedByOrigin = drawerOriginChanged || drawerUnsavedKeyNeedsConfirm || drawerHeadersNeedsConfirm

  const submitProvider = async (
    targetDraft: EditorDraft,
    setBusy: (b: boolean) => void,
    setNotice: (n: { ok: boolean; text: string } | null) => void,
    closeAfter: boolean
  ) => {
    if (targetDraft.apiKeyAction === 'REPLACE' && targetDraft.apiKey.includes('****')) {
      setNotice({ ok: false, text: '检测到掩码占位值，请填写新的真实 API Key，或选择「保留现存」' })
      return
    }
    const headersCheck = buildCustomHeadersPayload(targetDraft.customHeaders)
    if (!headersCheck.ok) {
      setNotice({ ok: false, text: headersCheck.error })
      return
    }
    setBusy(true)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/providers`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          id: targetDraft.id,
          version: targetDraft.version,
          name: targetDraft.name.trim(),
          protocol: targetDraft.protocol,
          baseUrl: targetDraft.baseUrl.trim(),
          apiKeyAction: targetDraft.apiKeyAction,
          apiKey: targetDraft.apiKeyAction === 'REPLACE' ? targetDraft.apiKey.trim() : null,
          defaultModel: targetDraft.defaultModel.trim(),
          cachedModels: targetDraft.cachedModels,
          proxyMode: targetDraft.protocol === 'OLLAMA' ? 'DIRECT' : targetDraft.proxyMode,
          proxyUrl: targetDraft.proxyMode === 'CUSTOM' ? targetDraft.proxyUrl.trim() : '',
          reasoningEffort: targetDraft.reasoningEffort || 'auto',
          capabilities: targetDraft.capabilities,
          customHeaders: headersCheck.headers,
          currency: targetDraft.currency,
          inputPricePer1m: parseOptionalPrice(targetDraft.inputPricePer1m),
          outputPricePer1m: parseOptionalPrice(targetDraft.outputPricePer1m),
          primary: targetDraft.primary,
          allowAsFallback: targetDraft.allowAsFallback,
          enabled: targetDraft.enabled,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        if (closeAfter) {
          closeDrawer()
        } else {
          setQuickDraft({ ...EMPTY_DRAFT, primary: true })
          setQuickShowKey(false)
          setQuickNotice(null)
        }
        await loadOverview()
        setDialogResult({
          ok: true,
          title: '模型渠道已保存',
          message: data.message || '模型池配置已生效',
        })
      } else {
        setNotice({ ok: false, text: data.message || '保存模型渠道失败' })
      }
    } catch {
      setNotice({ ok: false, text: '无法连接后端服务，保存失败' })
    } finally {
      setBusy(false)
    }
  }

  const probeDraft = async (
    targetDraft: EditorDraft,
    kind: 'test' | 'models',
    setBusy: (b: boolean) => void,
    setNotice: (n: { ok: boolean; text: string } | null) => void,
    applyModels: (models: string[]) => void,
    onOriginUsed?: (origin: string) => void
  ) => {
    const headersCheck = buildCustomHeadersPayload(targetDraft.customHeaders)
    if (!headersCheck.ok) {
      setNotice({ ok: false, text: headersCheck.error })
      return
    }
    const probeOrigin = gatewayOrigin(targetDraft.baseUrl)
    if (probeOrigin && hasAnyCustomHeader(targetDraft.customHeaders)) {
      onOriginUsed?.(probeOrigin)
    }
    setBusy(true)
    setNotice(null)
    try {
      const path = kind === 'models' ? '/api/ai/routing/providers/models' : '/api/ai/routing/providers/test'
      const res = await fetch(`${API_BASE}${path}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          id: targetDraft.id,
          mode: 'chat',
          protocol: targetDraft.protocol,
          baseUrl: targetDraft.baseUrl.trim(),
          apiKeyAction: targetDraft.apiKeyAction,
          apiKey: targetDraft.apiKeyAction === 'REPLACE' ? targetDraft.apiKey.trim() : null,
          model: targetDraft.defaultModel.trim(),
          proxyMode: targetDraft.protocol === 'OLLAMA' ? 'DIRECT' : targetDraft.proxyMode,
          proxyUrl: targetDraft.proxyMode === 'CUSTOM' ? targetDraft.proxyUrl.trim() : '',
          reasoningEffort: targetDraft.reasoningEffort || 'auto',
          customHeaders: headersCheck.headers,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (kind === 'models' && res.ok && data.success && Array.isArray(data.models)) {
        const ids = data.models
          .map((m: { id?: string } | string) => (typeof m === 'string' ? m : m?.id || ''))
          .filter(Boolean)
        applyModels(ids)
        setNotice({ ok: true, text: data.message || `已拉取 ${ids.length} 个可用模型` })
      } else {
        setNotice({
          ok: Boolean(res.ok && data.success),
          text: data.message || (res.ok && data.success ? '连接验证通过' : '验证失败'),
        })
        if (kind === 'test' && res.ok && data.success && targetDraft.id) {
          void loadOverview()
        }
      }
    } catch {
      setNotice({ ok: false, text: '无法连接后端服务，请检查服务状态' })
    } finally {
      setBusy(false)
    }
  }

  const handleCardTest = async (p: ProviderSummary, mode: 'chat' | 'web_search') => {
    setBusyCardId(`${p.id}:${mode}`)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/providers/test`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id: p.id, mode }),
      })
      const data = await res.json().catch(() => ({}))
      await loadOverview()
      setDialogResult({
        ok: Boolean(res.ok && data.success),
        title: mode === 'web_search'
          ? (data.success ? '原生联网探活成功' : '原生联网探活未通过')
          : (data.success ? '模型连接成功' : '模型连接失败'),
        message: data.message || (data.success ? '连接正常' : '连接失败'),
      })
    } catch {
      setDialogResult({ ok: false, title: '探活失败', message: '无法连接后端服务' })
    } finally {
      setBusyCardId(null)
    }
  }

  const handleCardFetchModels = async (p: ProviderSummary) => {
    setBusyCardId(`${p.id}:models`)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/providers/models`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id: p.id }),
      })
      const data = await res.json().catch(() => ({}))
      await loadOverview()
      setDialogResult({
        ok: Boolean(res.ok && data.success),
        title: data.success ? '已刷新模型列表' : '拉取模型失败',
        message: data.message || (data.success ? '模型列表已缓存' : '拉取失败'),
      })
    } catch {
      setDialogResult({ ok: false, title: '拉取失败', message: '无法连接后端服务' })
    } finally {
      setBusyCardId(null)
    }
  }

  const handleSetPrimary = async (p: ProviderSummary) => {
    setBusyCardId(`${p.id}:primary`)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/providers/${encodeURIComponent(p.id)}/set-primary`, {
        method: 'POST',
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        await loadOverview()
      } else {
        setDialogResult({ ok: false, title: '切换失败', message: data.message || '切换主力模型失败' })
      }
    } finally {
      setBusyCardId(null)
    }
  }

  const handleToggleCard = async (p: ProviderSummary, patch: { enabled?: boolean; allowAsFallback?: boolean }) => {
    setBusyCardId(`${p.id}:toggle`)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/providers/${encodeURIComponent(p.id)}/toggle`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ ...patch, version: p.version }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        await loadOverview()
      } else {
        setDialogResult({ ok: false, title: '更新失败', message: data.message || '更新模型状态失败' })
      }
    } finally {
      setBusyCardId(null)
    }
  }

  const handleConfirmDelete = async () => {
    if (!deleteTarget) return
    setDeleting(true)
    try {
      const res = await fetch(`${API_BASE}/api/ai/routing/providers/${encodeURIComponent(deleteTarget.id)}`, {
        method: 'DELETE',
      })
      const data = await res.json().catch(() => ({}))
      setDeleteTarget(null)
      await loadOverview()
      if (!res.ok || !data.success) {
        setDialogResult({ ok: false, title: '删除失败', message: data.message || '删除模型渠道失败' })
      }
    } finally {
      setDeleting(false)
    }
  }

  const handleSetWebSearchProvider = async (next: 'NONE' | 'LLM_NATIVE') => {
    if (togglingWebSearch || next === webSearchProvider) return
    setTogglingWebSearch(true)
    try {
      const res = await fetch(`${API_BASE}/api/config`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ WEB_SEARCH_PROVIDER: next }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setWebSearchProvider(next)
      } else {
        setDialogResult({ ok: false, title: '保存失败', message: data.message || '切换原生联网背调失败' })
      }
    } finally {
      setTogglingWebSearch(false)
    }
  }

  const handleTestActiveWebSearchRoute = async () => {
    setTestingWebSearch(true)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/search/test`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ provider: 'LLM_NATIVE' }),
      })
      const data = await res.json().catch(() => ({}))
      setDialogResult({
        ok: Boolean(res.ok && data.success),
        title: data.success ? '原生联网路由连通成功' : '原生联网路由测试未通过',
        message: data.message || (data.success ? '联网搜索可用' : '当前指派的联网模型未返回有效来源'),
      })
    } catch {
      setDialogResult({ ok: false, title: '测试失败', message: '无法连接后端服务' })
    } finally {
      setTestingWebSearch(false)
    }
  }

  const webSearchRoute = routes.find((r) => r.sceneKey === 'WEB_SEARCH')
  const customSceneCount = routes.filter((r) => Boolean(r.providerId || r.modelOverride)).length
  const fallbackSceneCount = routes.filter((r) => r.fallbackMode !== 'OFF').length
  const nativeWebSearchEnabled = webSearchProvider === 'LLM_NATIVE'
  const legacyWebSearchName = webSearchProvider === 'BOCHA' ? '博查 Bocha' : webSearchProvider === 'TAVILY' ? 'Tavily' : null

  const renderHealthPill = (p: ProviderSummary) => {
    if (!p.enabled) {
      return (
        <span className="inline-flex items-center gap-1 rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
          已停用
        </span>
      )
    }
    const status = p.health?.status ?? 'HEALTHY'
    if (status === 'QUOTA_EXHAUSTED') {
      return (
        <span className="inline-flex items-center gap-1 rounded-full border border-rose-500/35 bg-rose-500/10 px-2 py-0.5 text-[11px] font-medium text-rose-700 dark:text-rose-300 tabular-nums">
          <AlertTriangle className="h-3 w-3" />
          余额不足冷却 {formatCooldown(p.health.cooldownRemainingSeconds)}
        </span>
      )
    }
    if (status === 'COOLDOWN') {
      return (
        <span className="inline-flex items-center gap-1 rounded-full border border-amber-500/35 bg-amber-500/10 px-2 py-0.5 text-[11px] font-medium text-amber-800 dark:text-amber-200 tabular-nums">
          <AlertTriangle className="h-3 w-3" />
          限流冷却 {formatCooldown(p.health.cooldownRemainingSeconds)}
        </span>
      )
    }
    if (p.lastTestStatus === 'OK') {
      return (
        <span className="inline-flex items-center gap-1 rounded-full border border-emerald-500/30 bg-emerald-500/10 px-2 py-0.5 text-[11px] font-medium text-emerald-800 dark:text-emerald-200 tabular-nums">
          <CheckCircle2 className="h-3 w-3" />
          健康{p.lastTestLatencyMs ? ` · ${p.lastTestLatencyMs}ms` : ''}
        </span>
      )
    }
    if (p.lastTestStatus === 'FAIL') {
      return (
        <span className="inline-flex items-center gap-1 rounded-full border border-amber-500/35 bg-amber-500/10 px-2 py-0.5 text-[11px] font-medium text-amber-800 dark:text-amber-200">
          <AlertTriangle className="h-3 w-3" />
          上次测通异常
        </span>
      )
    }
    return (
      <span className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-2 py-0.5 text-[11px] text-muted-foreground">
        <Wifi className="h-3 w-3" />
        就绪
      </span>
    )
  }

  const renderProviderCard = (p: ProviderSummary, singleMode: boolean) => {
    const isOllama = p.protocol === 'OLLAMA'
    const proxyLabel = p.proxyMode === 'DIRECT'
      ? '强制直连'
      : p.proxyMode === 'CUSTOM'
      ? `专属代理 ${p.proxyUrl}`
      : '跟随全局代理'
    const priceLabel = isOllama || p.capabilities?.isFreeOrLocal
      ? '本地免费'
      : p.inputPricePer1m != null || p.outputPricePer1m != null
      ? `${p.currency === 'USD' ? '$' : '¥'}${p.inputPricePer1m ?? 0} / ${p.outputPricePer1m ?? 0}`
      : '未配单价'
    const isCardBusy = busyCardId?.startsWith(`${p.id}:`) ?? false

    return (
      <div
        key={p.id}
        className={`rounded-xl border p-4 flex flex-col justify-between gap-3 transition-colors ${
          p.enabled
            ? 'border-slate-200/90 dark:border-white/12 bg-slate-50/50 dark:bg-white/[0.025]'
            : 'border-slate-200/60 dark:border-white/[0.07] bg-slate-100/50 dark:bg-white/[0.015] opacity-75'
        }`}
      >
        <div className="space-y-3">
          {/* 卡片头 */}
          <div className="flex flex-wrap items-start justify-between gap-2">
            <div className="flex items-start gap-2.5 min-w-0">
              <div className="mt-0.5 flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
                {isOllama ? <Cpu className="h-4 w-4" /> : <Server className="h-4 w-4" />}
              </div>
              <div className="min-w-0">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-sm font-semibold text-foreground">{p.name}</span>
                  {p.primary && (
                    <span className="inline-flex items-center gap-1 rounded-full bg-primary/12 text-primary px-2 py-0.5 text-[11px] font-medium">
                      <Star className="h-3 w-3 fill-current" />
                      默认主力
                    </span>
                  )}
                  {p.allowAsFallback && (
                    <span className="inline-flex items-center gap-1 rounded-full border border-teal-500/30 bg-teal-500/10 text-teal-700 dark:text-teal-300 px-2 py-0.5 text-[11px] font-medium">
                      <ShieldCheck className="h-3 w-3" />
                      可兜底
                    </span>
                  )}
                </div>
                <div className="mt-0.5 text-[11.5px] font-mono text-muted-foreground truncate privacy-mask">
                  {p.baseUrl}
                </div>
              </div>
            </div>
            <div className="flex items-center gap-2 shrink-0">
              {renderHealthPill(p)}
              {(!singleMode || !p.enabled) && (
                <Switch
                  checked={p.enabled}
                  disabled={isCardBusy}
                  onCheckedChange={(checked) => void handleToggleCard(p, { enabled: checked })}
                  aria-label={`启停 ${p.name}`}
                />
              )}
            </div>
          </div>

          {/* 4 格核心参数 */}
          <div className={`grid ${singleMode ? 'grid-cols-2 sm:grid-cols-4' : 'grid-cols-2'} gap-2 rounded-lg border border-slate-200/80 dark:border-white/10 bg-white dark:bg-blacksection/60 p-2.5 text-xs`}>
            <div className="min-w-0">
              <div className="text-[11px] text-muted-foreground">默认模型</div>
              <div className="font-mono font-semibold text-foreground truncate">{p.defaultModel}</div>
            </div>
            <div className="min-w-0">
              <div className="text-[11px] text-muted-foreground">密钥状态</div>
              <div className="font-mono text-foreground truncate privacy-mask">
                {p.hasApiKey ? p.apiKeyMasked : (isOllama ? '免 Key（本地）' : '未填写')}
              </div>
            </div>
            <div className="min-w-0">
              <div className="text-[11px] text-muted-foreground">网络与推理</div>
              <div className="text-foreground truncate privacy-mask">
                {proxyLabel} · {p.reasoningEffort || 'auto'}
              </div>
            </div>
            <div className="min-w-0">
              <div className="text-[11px] text-muted-foreground">参考单价（百万）</div>
              <div className="text-foreground truncate privacy-mask">{priceLabel}</div>
            </div>
          </div>

          {/* 能力徽章行 */}
          <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
            {p.capabilities?.supportsNativeSearch && (
              <span className="inline-flex items-center gap-1 rounded-md border border-sky-500/25 bg-sky-500/10 px-1.5 py-0.5 text-sky-700 dark:text-sky-300">
                <Globe className="h-3 w-3" />
                原生联网
              </span>
            )}
            {p.capabilities?.supportsVision && (
              <span className="inline-flex items-center gap-1 rounded-md border border-indigo-500/25 bg-indigo-500/10 px-1.5 py-0.5 text-indigo-700 dark:text-indigo-300">
                <Eye className="h-3 w-3" />
                识图
              </span>
            )}
            {p.capabilities?.supportsTools && (
              <span className="inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-1.5 py-0.5 text-muted-foreground">
                <Wrench className="h-3 w-3" />
                工具
              </span>
            )}
            {(isOllama || p.capabilities?.isFreeOrLocal) && (
              <span className="inline-flex items-center gap-1 rounded-md border border-emerald-500/25 bg-emerald-500/10 px-1.5 py-0.5 text-emerald-700 dark:text-emerald-300">
                <Cpu className="h-3 w-3" />
                本地免费
              </span>
            )}
            {p.customHeaders && Object.keys(p.customHeaders).length > 0 && (
              <span className="inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-1.5 py-0.5 text-muted-foreground">
                <SlidersHorizontal className="h-3 w-3" />
                自定义头 ×{Object.keys(p.customHeaders).length}
              </span>
            )}
            <span className="text-muted-foreground">
              已缓存 {p.cachedModels?.length ?? 0} 个候选模型
            </span>
          </div>
        </div>

        {/* 卡片底部操作条 */}
        <div className="flex flex-wrap items-center justify-between gap-2 pt-2.5 border-t border-slate-200/70 dark:border-white/10">
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={isCardBusy}
              onClick={() => void handleCardTest(p, 'chat')}
              className="h-7 px-2.5 text-xs"
            >
              {busyCardId === `${p.id}:chat` ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Zap className="mr-1 h-3 w-3" />}
              测连通
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={isCardBusy}
              onClick={() => void handleCardTest(p, 'web_search')}
              className="h-7 px-2.5 text-xs border-sky-500/35 text-sky-700 dark:text-sky-300 hover:bg-sky-500/10"
            >
              {busyCardId === `${p.id}:web_search` ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Search className="mr-1 h-3 w-3" />}
              测联网
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={isCardBusy}
              onClick={() => void handleCardFetchModels(p)}
              className="h-7 px-2.5 text-xs"
            >
              {busyCardId === `${p.id}:models` ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <RefreshCw className="mr-1 h-3 w-3" />}
              拉模型
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={isCardBusy}
              onClick={() => openEditDrawer(p)}
              className="h-7 px-2.5 text-xs"
            >
              <Edit3 className="mr-1 h-3 w-3" />
              编辑
            </Button>
          </div>

          <div className="flex items-center gap-1.5">
            {!p.primary && (
              <Button
                type="button"
                variant="ghost"
                size="sm"
                disabled={isCardBusy}
                onClick={() => void handleSetPrimary(p)}
                className="h-7 px-2 text-xs text-primary"
              >
                <Star className="mr-1 h-3 w-3" />
                设为主力
              </Button>
            )}
            <Button
              type="button"
              variant="ghost"
              size="sm"
              disabled={isCardBusy}
              onClick={() => setDeleteTarget(p)}
              className="h-7 px-2 text-xs text-rose-600 dark:text-rose-400 hover:bg-rose-500/10"
            >
              <Trash2 className="h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      </div>
    )
  }

  return (
    <div className="space-y-4">
      {/* 1. 统一 AI 模型池主卡片（0 / 1 / N 自适应） */}
      <Card className="overflow-visible animate-in fade-in slide-in-from-bottom-4 duration-300">
        <CardHeader>
          <div className="flex flex-col gap-2.5 lg:flex-row lg:items-center lg:justify-between">
            <CardTitle className="flex flex-wrap items-center gap-2 min-w-0">
              <Layers className="h-5 w-5 text-primary shrink-0" />
              <span className="whitespace-nowrap">
                {providers.length === 0 ? '接入首个大模型' : providers.length === 1 ? '大模型配置' : 'AI 模型管理'}
              </span>
              <span className="rounded-full bg-primary/10 text-primary px-2 py-0.5 text-xs font-normal whitespace-nowrap">
                {providers.length === 0
                  ? '可选 · 不配也能用'
                  : providers.length === 1
                  ? '默认模型 · 自动保存'
                  : `已接入 ${providers.length} 个渠道 · 自动保存`}
              </span>
              <InfoTip
                maxWidth={380}
                content="在这里统一管理你的大模型账号（密钥仅存本机，页面不会明文回传）。只配 1 个模型时所有 AI 功能默认共用；添加多个模型后，可在下方为研判、联网背调、改简历、识图等分别挑选不同模型，并设置自动备用切换。"
              />
            </CardTitle>

            {providers.length > 0 && (
              <div className="flex flex-wrap items-center gap-2 shrink-0">
                <Button
                  type="button"
                  size="sm"
                  onClick={openCreateDrawer}
                  className="h-8 rounded-full px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                >
                  <Plus className="mr-1 h-3.5 w-3.5" />
                  {providers.length === 1 ? '添加更多模型' : '添加模型'}
                </Button>
              </div>
            )}
          </div>
        </CardHeader>

        <CardContent className="space-y-4">
          {loading ? (
            <div className="py-6 text-center text-xs text-muted-foreground">正在加载 AI 模型池...</div>
          ) : providers.length === 0 ? (
            /* 0 模型空态：清爽一键首配 */
            <div className="space-y-4">
              {presets.length > 0 && (
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-xs text-muted-foreground mr-1">常用渠道预设：</span>
                  {presets.map((preset) => (
                    <button
                      key={preset.key}
                      type="button"
                      onClick={() => applyPresetToDraft(preset, 'quick')}
                      className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-medium transition-colors cursor-pointer ${
                        quickDraft.baseUrl.trim() === preset.baseUrl
                          ? 'border-primary bg-primary/10 text-primary'
                          : 'border-slate-200 dark:border-white/15 bg-slate-50/80 dark:bg-white/5 text-foreground/80 hover:border-primary/50'
                      }`}
                    >
                      {presetIcon(preset)}
                      <span>{preset.name}</span>
                    </button>
                  ))}
                </div>
              )}

              <div className="grid grid-cols-1 md:grid-cols-3 gap-3.5 items-start">
                <div className="space-y-1.5">
                  <Label htmlFor="quickBaseUrl" className="text-xs">API Base URL</Label>
                  <Input
                    id="quickBaseUrl"
                    type="text"
                    autoComplete="off"
                    spellCheck={false}
                    value={quickDraft.baseUrl}
                    onChange={(e) => {
                      const nextUrl = e.target.value
                      setQuickDraft((prev) => {
                        const leavingOllama = prev.protocol === 'OLLAMA' && Boolean(gatewayOrigin(nextUrl)) && !isLocalUrl(nextUrl)
                        return {
                          ...prev,
                          baseUrl: nextUrl,
                          protocol: leavingOllama ? 'OPENAI_COMPAT' : prev.protocol,
                          apiKeyAction: leavingOllama ? 'REPLACE' : prev.apiKeyAction,
                          capabilities: leavingOllama ? { ...prev.capabilities, isFreeOrLocal: false } : prev.capabilities,
                          keySourceOrigin: resolveDraftKeySourceOrigin(nextUrl, prev.apiKey, prev.apiKey, prev.keySourceOrigin),
                        }
                      })
                    }}
                    placeholder="https://api.deepseek.com/v1"
                    className="h-9 text-xs font-mono privacy-mask"
                  />
                </div>

                <div className="space-y-1.5">
                  <Label htmlFor="quickApiKey" className="text-xs inline-flex items-center gap-1">
                    <KeyRound className="h-3.5 w-3.5 text-primary" />
                    <span>{quickDraft.protocol === 'OLLAMA' ? 'API Key（本地 Ollama 免填）' : 'API Key（仅存本机）'}</span>
                  </Label>
                  <div className="relative">
                    <Input
                      id="quickApiKey"
                      type="text"
                      autoComplete="off"
                      spellCheck={false}
                      data-lpignore="true"
                      data-1p-ignore="true"
                      data-form-type="other"
                      disabled={quickDraft.protocol === 'OLLAMA'}
                      value={quickDraft.apiKey}
                      onChange={(e) => {
                        const nextKey = e.target.value
                        setQuickDraft((prev) => ({
                          ...prev,
                          apiKeyAction: 'REPLACE',
                          apiKey: nextKey,
                          keySourceOrigin: resolveDraftKeySourceOrigin(prev.baseUrl, prev.apiKey, nextKey, prev.keySourceOrigin),
                          confirmedKeyOrigin: null,
                        }))
                      }}
                      placeholder={quickDraft.protocol === 'OLLAMA' ? '本地直连免密钥' : 'sk-xxxxxxxxxxxxxxxx'}
                      className={`h-9 pr-12 text-xs font-mono${quickShowKey && !privacyMode ? '' : ' secret-mask'}`}
                    />
                    {quickDraft.protocol !== 'OLLAMA' && (
                      <button
                        type="button"
                        disabled={privacyMode}
                        onClick={() => setQuickShowKey((v) => !v)}
                        className="absolute right-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground disabled:opacity-40"
                      >
                        {quickShowKey && !privacyMode ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                      </button>
                    )}
                  </div>
                </div>

                <div className="space-y-1.5">
                  <div className="flex items-center justify-between">
                    <Label htmlFor="quickModel" className="text-xs">默认模型名</Label>
                    <button
                      type="button"
                      disabled={quickFetchingModels || quickNeedsKeyConfirm || !quickDraft.baseUrl.trim()}
                      onClick={() =>
                        void probeDraft(quickDraft, 'models', setQuickFetchingModels, setQuickNotice, (ids) => {
                          setQuickDraft((prev) => ({
                            ...prev,
                            cachedModels: ids,
                            defaultModel: prev.defaultModel.trim() || ids[0] || '',
                          }))
                        })
                      }
                      className="text-[11px] font-medium text-primary hover:underline disabled:opacity-40"
                    >
                      {quickFetchingModels ? '拉取中...' : '拉取模型列表'}
                    </button>
                  </div>
                  <Input
                    id="quickModel"
                    list="quick-model-list"
                    value={quickDraft.defaultModel}
                    onChange={(e) => setQuickDraft((prev) => ({ ...prev, defaultModel: e.target.value }))}
                    placeholder="如 deepseek-chat / qwen-plus"
                    className="h-9 text-xs font-mono"
                  />
                  {quickDraft.cachedModels.length > 0 && (
                    <datalist id="quick-model-list">
                      {quickDraft.cachedModels.map((m) => <option key={m} value={m} />)}
                    </datalist>
                  )}
                </div>
              </div>

              {quickNeedsKeyConfirm && quickDraftOrigin && (
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                  <span className="inline-flex items-center gap-1.5">
                    <AlertTriangle className="h-4 w-4 shrink-0" />
                    <span>网关地址已改为 {quickDraftOrigin}。为防旧密钥泄露，请替换为新网关 API Key，或确认在此地址使用当前输入的 Key。</span>
                  </span>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    onClick={() => {
                      setQuickDraft((prev) => ({ ...prev, confirmedKeyOrigin: quickDraftOrigin }))
                      setQuickNotice(null)
                    }}
                    className="h-7 rounded-full px-3 text-[11px] shrink-0"
                  >
                    使用当前 Key
                  </Button>
                </div>
              )}

              {quickNotice && (
                <div
                  className={`rounded-xl border px-3 py-2 text-xs ${
                    quickNotice.ok
                      ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                      : 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300'
                  }`}
                >
                  {quickNotice.text}
                </div>
              )}

              <div className="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-slate-100 dark:border-white/10">
                <span className="text-xs text-muted-foreground">
                  不配模型也可 100% 免费本地使用行情大盘、自动蹲岗、10 维规则打分与推送；配好后可随时继续往模型池添加联网或识图模型。
                </span>
                <div className="flex items-center gap-2 shrink-0">
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={quickTesting || quickSaving || quickNeedsKeyConfirm || !quickDraft.baseUrl.trim() || !quickDraft.defaultModel.trim()}
                    onClick={() => void probeDraft(quickDraft, 'test', setQuickTesting, setQuickNotice, () => {})}
                    className="h-8 text-xs"
                  >
                    {quickTesting && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                    测试连通
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    disabled={quickSaving || quickNeedsKeyConfirm || !quickDraft.baseUrl.trim() || !quickDraft.defaultModel.trim()}
                    onClick={() => void submitProvider({ ...quickDraft, primary: true }, setQuickSaving, setQuickNotice, false)}
                    className="h-8 rounded-full px-4 text-xs"
                  >
                    {quickSaving && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                    保存并启用主力模型
                  </Button>
                </div>
              </div>
            </div>
          ) : providers.length === 1 ? (
            /* 1 模型态：精炼单卡 */
            renderProviderCard(providers[0], true)
          ) : (
            /* >= 2 模型态：多卡池网格 */
            <div className="grid grid-cols-1 lg:grid-cols-2 gap-3.5">
              {providers.map((p) => renderProviderCard(p, false))}
            </div>
          )}

          {/* 公司原生联网背调开关栏（与模型池 WEB_SEARCH 路由联动） */}
          {providers.length > 0 && (
            <div className="rounded-xl border border-sky-500/20 bg-sky-500/[0.04] px-4 py-3 space-y-1.5">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex flex-wrap items-center gap-2 text-xs font-semibold text-foreground min-w-0">
                  <Globe className="h-4 w-4 text-sky-600 dark:text-sky-400 shrink-0" />
                  <span>公司原生联网背调</span>
                  {webSearchRoute?.effectiveProviderName && (
                    <span className="rounded-full border border-sky-500/25 bg-sky-500/10 px-2 py-0.5 text-[11px] font-medium text-sky-700 dark:text-sky-300">
                      当前使用：{webSearchRoute.effectiveProviderName} · {webSearchRoute.effectiveModel}
                    </span>
                  )}
                  <InfoTip
                    maxWidth={380}
                    content="已适配阿里云百炼（通义千问）、智谱 GLM、火山方舟（豆包）、腾讯混元、百度千帆、OpenRouter 及支持联网的海外中转。可单独分配给支持联网的模型，与 DeepSeek 深度研判自由搭配。"
                  />
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={testingWebSearch || !webSearchRoute?.configured}
                    onClick={() => void handleTestActiveWebSearchRoute()}
                    className="h-7 px-2.5 text-xs border-sky-500/35 text-sky-700 dark:text-sky-300 hover:bg-sky-500/10"
                  >
                    {testingWebSearch ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Search className="mr-1 h-3 w-3" />}
                    测试联网效果
                  </Button>
                  {legacyWebSearchName ? (
                    <>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={togglingWebSearch}
                        onClick={() => void handleSetWebSearchProvider('LLM_NATIVE')}
                        className="h-7 px-2.5 text-xs"
                      >
                        切到模型原生联网（原 {legacyWebSearchName}{hasLegacySearchKey ? '' : '·缺Key'}）
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={togglingWebSearch}
                        onClick={() => void handleSetWebSearchProvider('NONE')}
                        className="h-7 px-2.5 text-xs"
                      >
                        关闭
                      </Button>
                    </>
                  ) : (
                    <Switch
                      checked={nativeWebSearchEnabled}
                      disabled={togglingWebSearch}
                      onCheckedChange={(checked) => void handleSetWebSearchProvider(checked ? 'LLM_NATIVE' : 'NONE')}
                      aria-label="公司原生联网背调开关"
                    />
                  )}
                </div>
              </div>
              <p className="text-[11px] leading-relaxed text-muted-foreground">
                若主力模型（如 DeepSeek）不支持联网，可点击上方「添加更多模型」加入通义千问、智谱或豆包，再在下方「AI 模型自定义路由与用量统计」里单独选给联网背调即可。
              </p>
            </div>
          )}

          {/* 全局默认 AI_PROXY 紧凑入口（仅在存在历史配置或有渠道选用“跟随全局代理”时露出，避免干扰直连用户） */}
          {(savedGlobalProxy.length > 0 || providers.some((p) => p.proxyMode === 'FOLLOW_GLOBAL')) && (
            <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.025] px-4 py-2.5 space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 text-xs font-medium text-foreground">
                  <Wifi className="h-3.5 w-3.5 text-primary shrink-0" />
                  <span>全局默认代理（AI_PROXY）</span>
                  <InfoTip
                    maxWidth={340}
                    content="仅对代理策略设为「跟随全局 AI_PROXY」的模型渠道及检查更新生效；「强制直连」渠道和本地 Ollama 会自动绕过。留空则回退系统环境变量或直连。"
                  />
                </div>
                <div className="flex flex-wrap items-center gap-1.5 flex-1 justify-end min-w-[240px]">
                  <Input
                    type="text"
                    autoComplete="off"
                    spellCheck={false}
                    value={globalProxy}
                    onChange={(e) => {
                      setGlobalProxy(e.target.value)
                      setGlobalProxyNotice(null)
                    }}
                    placeholder="如 http://127.0.0.1:7897（留空直连）"
                    className="h-7 max-w-[260px] text-xs font-mono privacy-mask"
                  />
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={savingGlobalProxy || globalProxy.trim() === savedGlobalProxy}
                    onClick={() => void handleSaveGlobalProxy(globalProxy)}
                    className="h-7 px-2.5 text-xs"
                  >
                    {savingGlobalProxy ? <Loader2 className="h-3 w-3 animate-spin" /> : '保存'}
                  </Button>
                  {savedGlobalProxy && (
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      disabled={savingGlobalProxy}
                      onClick={() => void handleSaveGlobalProxy('')}
                      className="h-7 px-2 text-xs text-muted-foreground hover:text-foreground"
                    >
                      清空
                    </Button>
                  )}
                </div>
              </div>
              {globalProxyNotice && (
                <div className={`text-[11px] ${globalProxyNotice.ok ? 'text-emerald-700 dark:text-emerald-300' : 'text-rose-600 dark:text-rose-300'}`}>
                  {globalProxyNotice.text}
                </div>
              )}
            </div>
          )}
        </CardContent>
      </Card>

      {/* 2. 紧凑折叠进阶区：按用途选模型 + 用量统计 */}
      {providers.length > 0 && (
        <CollapsibleSection
          variant="card"
          open={advancedOpen}
          onOpenChange={setAdvancedOpen}
          icon={<Route className="h-4 w-4" />}
          title="AI 模型自定义路由与用量统计"
          badge={
            <span className="rounded-full bg-muted px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
              {customSceneCount > 0 ? `已单独配置 ${customSceneCount} 项` : '全部使用默认模型'}
              {fallbackSceneCount > 0 ? ` · ${fallbackSceneCount} 项开启自动备用` : ''}
            </span>
          }
          summary={
            usage?.days30 ? (
              <span className="privacy-mask">
                {usage.days30.totalTokens > 0
                  ? `近 30 天 ${formatTokenCount(usage.days30.totalTokens)} tokens${Object.keys(usage.days30.costByCurrency || {}).length > 0 ? ` · 约 ${formatCurrencyMap(usage.days30.costByCurrency)}` : ''}`
                  : '近 30 天暂无调用'}
              </span>
            ) : undefined
          }
          subtitle="可为深度研判、联网背调、改简历、识图等分别挑选不同模型，遇限流或余额不足自动切备用模型，并查看本机 AI 用量记录。"
        >
          <div className="space-y-4">
            <div className="inline-flex rounded-xl border border-slate-200 dark:border-white/12 bg-slate-100/80 dark:bg-white/[0.04] p-1 text-xs font-medium">
              <button
                type="button"
                onClick={() => setAdvancedTab('routes')}
                className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 transition-colors cursor-pointer ${
                  advancedTab === 'routes'
                    ? 'bg-white dark:bg-white/12 text-foreground shadow-xs font-semibold'
                    : 'text-muted-foreground hover:text-foreground'
                }`}
              >
                <Route className="h-3.5 w-3.5" />
                <span>按用途选模型（6 项）</span>
              </button>
              <button
                type="button"
                onClick={() => {
                  setAdvancedTab('usage')
                  void loadUsage()
                }}
                className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 transition-colors cursor-pointer ${
                  advancedTab === 'usage'
                    ? 'bg-white dark:bg-white/12 text-foreground shadow-xs font-semibold'
                    : 'text-muted-foreground hover:text-foreground'
                }`}
              >
                <BarChart3 className="h-3.5 w-3.5" />
                <span>用量统计</span>
              </button>
            </div>

            {advancedTab === 'routes' ? (
              <AiSceneRoutingTab
                providers={providers}
                routes={routes}
                onSaved={(nextRoutes) => setRoutes(nextRoutes)}
              />
            ) : (
              <AiUsageLedgerTab
                usage={usage}
                loading={usageLoading}
                onRefresh={() => void loadUsage()}
              />
            )}
          </div>
        </CollapsibleSection>
      )}

      {/* 3. 统一新建 / 编辑抽屉弹窗（Portal 渲染） */}
      {drawerOpen && typeof document !== 'undefined' &&
        createPortal(
          <div
            className="fixed inset-0 z-[1000] flex items-center justify-center bg-black/50 backdrop-blur-[2px] p-4"
            onMouseDown={(e) => {
              if (e.target === e.currentTarget) closeDrawer()
            }}
          >
            <div className="w-full max-w-2xl max-h-[90vh] flex flex-col rounded-2xl border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] shadow-2xl overflow-hidden">
              <div className="px-5 py-4 border-b border-slate-200/80 dark:border-white/10 flex items-center justify-between gap-3">
                <div className="flex items-center gap-2.5">
                  <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-primary/12 text-primary">
                    <Sparkles className="h-4 w-4" />
                  </div>
                  <div>
                    <h3 className="text-sm font-bold text-foreground">
                      {draft.id ? `编辑模型渠道 · ${draft.name}` : '添加新模型渠道到池'}
                    </h3>
                    <p className="text-[11px] text-muted-foreground">
                      同一渠道凭证可在分场景分工里切换多个模型，无需重复填写 API Key
                    </p>
                  </div>
                </div>
                <Button type="button" variant="ghost" size="sm" onClick={closeDrawer} className="h-8 w-8 p-0">
                  <X className="h-4 w-4" />
                </Button>
              </div>

              <div className="p-5 overflow-y-auto space-y-4 text-xs">
                {/* 快捷渠道预设 */}
                {presets.length > 0 && (
                  <div className="space-y-1.5">
                    <div className="text-[11px] font-medium text-muted-foreground">一键渠道预设</div>
                    <div className="flex flex-wrap gap-1.5">
                      {presets.map((preset) => (
                        <button
                          key={preset.key}
                          type="button"
                          onClick={() => applyPresetToDraft(preset, 'drawer')}
                          className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-2.5 py-1 text-[11px] hover:border-primary/60 transition-colors cursor-pointer"
                        >
                          {presetIcon(preset)}
                          <span>{preset.name}</span>
                        </button>
                      ))}
                    </div>
                  </div>
                )}

                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                  <div className="space-y-1">
                    <Label htmlFor="drawerName" className="text-xs">渠道显示名称</Label>
                    <Input
                      id="drawerName"
                      value={draft.name}
                      onChange={(e) => setDraft((prev) => ({ ...prev, name: e.target.value }))}
                      placeholder="如 DeepSeek 官方 / 阿里云百炼"
                      className="h-9 text-xs"
                    />
                  </div>
                  <div className="space-y-1">
                    <Label htmlFor="drawerProtocol" className="text-xs">接入协议</Label>
                    <Select
                      id="drawerProtocol"
                      value={draft.protocol}
                      onChange={(e) => {
                        const nextProto = e.target.value as AiProtocol
                        setDraft((prev) => ({
                          ...prev,
                          protocol: nextProto,
                          proxyMode: nextProto === 'OLLAMA' ? 'DIRECT' : prev.proxyMode,
                          apiKeyAction: nextProto === 'OLLAMA'
                            ? 'CLEAR'
                            : (prev.apiKeyAction === 'CLEAR'
                                ? (prev.id && prev.hasApiKey ? 'KEEP' : 'REPLACE')
                                : prev.apiKeyAction),
                          apiKey: nextProto === 'OLLAMA' ? '' : prev.apiKey,
                          keySourceOrigin: nextProto === 'OLLAMA' ? null : prev.keySourceOrigin,
                          confirmedKeyOrigin: null,
                          capabilities: nextProto === 'OLLAMA'
                            ? { ...prev.capabilities, isFreeOrLocal: true }
                            : { ...prev.capabilities, isFreeOrLocal: false },
                        }))
                      }}
                      className="h-9 text-xs"
                    >
                      <option value="OPENAI_COMPAT">OpenAI 兼容协议（主流云厂商 / 中转 / Gemini 兼容）</option>
                      <option value="OLLAMA">本地 Ollama（免 Key · 强制直连绕过代理）</option>
                    </Select>
                  </div>
                </div>

                <div className="space-y-1">
                  <Label htmlFor="drawerBaseUrl" className="text-xs">API Base URL</Label>
                  <Input
                    id="drawerBaseUrl"
                    type="text"
                    autoComplete="off"
                    spellCheck={false}
                    value={draft.baseUrl}
                    onChange={(e) => {
                      const nextUrl = e.target.value
                      setDraft((prev) => {
                        const leavingOllama = prev.protocol === 'OLLAMA' && Boolean(gatewayOrigin(nextUrl)) && !isLocalUrl(nextUrl)
                        return {
                          ...prev,
                          baseUrl: nextUrl,
                          protocol: leavingOllama ? 'OPENAI_COMPAT' : prev.protocol,
                          apiKeyAction: leavingOllama
                            ? (prev.id && prev.hasApiKey && gatewayOrigin(nextUrl) === prev.originalOrigin ? 'KEEP' : 'REPLACE')
                            : prev.apiKeyAction,
                          capabilities: leavingOllama ? { ...prev.capabilities, isFreeOrLocal: false } : prev.capabilities,
                          keySourceOrigin: resolveDraftKeySourceOrigin(nextUrl, prev.apiKey, prev.apiKey, prev.keySourceOrigin),
                        }
                      })
                    }}
                    placeholder="https://api.deepseek.com/v1"
                    className="h-9 text-xs font-mono privacy-mask"
                  />
                </div>

                {drawerOriginChanged && (
                  <div className="flex items-start gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                    <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
                    <div>
                      检测到网关 Origin 已变更，为防止旧密钥泄漏给新域名，禁止使用「保留现存（KEEP）」。请切换到「替换新 Key」并填写新网关密钥。
                    </div>
                  </div>
                )}

                {!drawerOriginChanged && drawerUnsavedKeyNeedsConfirm && drawerDraftOrigin && (
                  <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                    <span className="inline-flex items-center gap-1.5">
                      <AlertTriangle className="h-4 w-4 shrink-0" />
                      <span>网关地址已改为 {drawerDraftOrigin}。为防旧密钥泄露，请替换为新网关 API Key，或确认在此地址使用当前输入的 Key。</span>
                    </span>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      onClick={() => {
                        setDraft((prev) => ({ ...prev, confirmedKeyOrigin: drawerDraftOrigin }))
                        setDrawerNotice(null)
                      }}
                      className="h-7 rounded-full px-3 text-[11px] shrink-0"
                    >
                      使用当前 Key
                    </Button>
                  </div>
                )}

                {drawerHeadersNeedsConfirm && drawerDraftOrigin && (
                  <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                    <span className="inline-flex items-center gap-1.5">
                      <AlertTriangle className="h-4 w-4 shrink-0" />
                      <span>
                        网关地址已改为 <span className="privacy-mask">{drawerDraftOrigin}</span>，当前仍带有 {draft.customHeaders.filter((r) => r.key.trim() || r.value.trim()).length} 项原地址自定义请求头。为防旧网关凭据串漏，建议清空后再保存。
                      </span>
                    </span>
                    <div className="flex items-center gap-1.5 shrink-0">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={() => {
                          setDraft((prev) => ({
                            ...prev,
                            customHeaders: [],
                            customHeadersSourceOrigin: null,
                            confirmedCustomHeadersOrigin: null,
                          }))
                          setDrawerNotice(null)
                        }}
                        className="h-7 rounded-full px-3 text-[11px]"
                      >
                        清空自定义头
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        onClick={() => {
                          setDraft((prev) => ({ ...prev, confirmedCustomHeadersOrigin: drawerDraftOrigin }))
                          setDrawerNotice(null)
                        }}
                        className="h-7 rounded-full px-2.5 text-[11px]"
                      >
                        仍用于新地址
                      </Button>
                    </div>
                  </div>
                )}

                {/* 三态密钥提交区块 */}
                <div className="rounded-xl border border-slate-200/90 dark:border-white/12 bg-slate-50/70 dark:bg-white/[0.03] p-3 space-y-2.5">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="inline-flex items-center gap-1.5 font-semibold text-foreground">
                      <KeyRound className="h-3.5 w-3.5 text-primary" />
                      API Key（仅存本机 · 零明文回传）
                    </span>
                    <div className="inline-flex rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 p-0.5 text-[11px]">
                      {draft.id && draft.hasApiKey && (
                        <button
                          type="button"
                          onClick={() => setDraft((prev) => ({ ...prev, apiKeyAction: 'KEEP', apiKey: '' }))}
                          className={`rounded-md px-2 py-0.5 cursor-pointer ${
                            draft.apiKeyAction === 'KEEP' ? 'bg-primary text-primary-foreground font-medium' : 'text-muted-foreground'
                          }`}
                        >
                          保留现存
                        </button>
                      )}
                      <button
                        type="button"
                        onClick={() => setDraft((prev) => ({ ...prev, apiKeyAction: 'REPLACE' }))}
                        className={`rounded-md px-2 py-0.5 cursor-pointer ${
                          draft.apiKeyAction === 'REPLACE' ? 'bg-primary text-primary-foreground font-medium' : 'text-muted-foreground'
                        }`}
                      >
                        {draft.id ? '替换新 Key' : '填写密钥'}
                      </button>
                      <button
                        type="button"
                        onClick={() => setDraft((prev) => ({ ...prev, apiKeyAction: 'CLEAR', apiKey: '' }))}
                        className={`rounded-md px-2 py-0.5 cursor-pointer ${
                          draft.apiKeyAction === 'CLEAR' ? 'bg-primary text-primary-foreground font-medium' : 'text-muted-foreground'
                        }`}
                      >
                        {draft.protocol === 'OLLAMA' || isLocalUrl(draft.baseUrl) ? '免密直连' : '清空密钥'}
                      </button>
                    </div>
                  </div>

                  {draft.apiKeyAction === 'KEEP' && (
                    <div className="text-[11.5px] text-muted-foreground">
                      当前已安全保存：<code className="font-mono text-foreground privacy-mask">{draft.apiKeyMasked || 'sk-****'}</code>（本次保存保留原密钥不变）
                    </div>
                  )}

                  {draft.apiKeyAction === 'REPLACE' && (
                    <div className="relative">
                      <Input
                        type="text"
                        autoComplete="off"
                        spellCheck={false}
                        data-lpignore="true"
                        data-1p-ignore="true"
                        data-form-type="other"
                        value={draft.apiKey}
                        onChange={(e) => {
                          const nextKey = e.target.value
                          setDraft((prev) => ({
                            ...prev,
                            apiKey: nextKey,
                            keySourceOrigin: resolveDraftKeySourceOrigin(prev.baseUrl, prev.apiKey, nextKey, prev.keySourceOrigin),
                            confirmedKeyOrigin: null,
                          }))
                        }}
                        placeholder="请输入新的明文 API Key（严禁粘贴含 **** 的掩码）"
                        className={`h-9 pr-12 text-xs font-mono${drawerShowKey && !privacyMode ? '' : ' secret-mask'}`}
                      />
                      <button
                        type="button"
                        disabled={privacyMode}
                        onClick={() => setDrawerShowKey((v) => !v)}
                        className="absolute right-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground disabled:opacity-40"
                      >
                        {drawerShowKey && !privacyMode ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                      </button>
                    </div>
                  )}

                  {draft.apiKeyAction === 'CLEAR' && (
                    <div className="text-[11.5px] text-muted-foreground">
                      {draft.protocol === 'OLLAMA' || isLocalUrl(draft.baseUrl)
                        ? '本机 / Ollama 端点免密钥直连，发送请求时不附带 Authorization 头。'
                        : '将显式清空该渠道已存密钥。'}
                    </div>
                  )}
                </div>

                {/* 默认模型 + 拉取候选 */}
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                  <div className="space-y-1">
                    <div className="flex items-center justify-between">
                      <Label htmlFor="drawerModel" className="text-xs">默认模型名称</Label>
                      <button
                        type="button"
                        disabled={drawerFetchingModels || !draft.baseUrl.trim() || drawerBlockedByOrigin}
                        onClick={() =>
                          void probeDraft(
                            draft,
                            'models',
                            setDrawerFetchingModels,
                            setDrawerNotice,
                            (ids) => {
                              setDraft((prev) => ({
                                ...prev,
                                cachedModels: ids,
                                defaultModel: prev.defaultModel.trim() || ids[0] || '',
                              }))
                            },
                            (origin) => {
                              setDraft((prev) => ({
                                ...prev,
                                customHeadersSourceOrigin: prev.customHeadersSourceOrigin ?? origin,
                              }))
                            }
                          )
                        }
                        className="text-[11px] font-medium text-primary hover:underline disabled:opacity-40"
                      >
                        {drawerFetchingModels ? '拉取中...' : '拉取可用模型'}
                      </button>
                    </div>
                    <Input
                      id="drawerModel"
                      list="drawer-model-list"
                      value={draft.defaultModel}
                      onChange={(e) => setDraft((prev) => ({ ...prev, defaultModel: e.target.value }))}
                      placeholder="如 deepseek-chat / qwen-plus"
                      className="h-9 text-xs font-mono"
                    />
                    {draft.cachedModels.length > 0 && (
                      <datalist id="drawer-model-list">
                        {draft.cachedModels.map((m) => <option key={m} value={m} />)}
                      </datalist>
                    )}
                  </div>

                  <div className="space-y-1">
                    <Label htmlFor="drawerEffort" className="text-xs">默认思考 / 推理强度</Label>
                    <Select
                      id="drawerEffort"
                      value={draft.reasoningEffort}
                      onChange={(e) => setDraft((prev) => ({ ...prev, reasoningEffort: e.target.value }))}
                      className="h-9 text-xs"
                    >
                      <option value="auto">自动（沿用模型/网关默认）</option>
                      <option value="none">关闭 none（最快响应）</option>
                      <option value="minimal">极简 minimal（关闭/极轻思考）</option>
                      <option value="low">低 low（快速/省额）</option>
                      <option value="medium">中 medium（均衡）</option>
                      <option value="high">高 high（深度研判）</option>
                      <option value="xhigh">极高 xhigh（GPT-5 / Codex）</option>
                    </Select>
                  </div>
                </div>

                {/* 代理策略 + 可选单价 */}
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                  <div className="space-y-1.5">
                    <Label htmlFor="drawerProxyMode" className="text-xs">网络代理策略</Label>
                    <Select
                      id="drawerProxyMode"
                      disabled={draft.protocol === 'OLLAMA'}
                      value={draft.protocol === 'OLLAMA' ? 'DIRECT' : draft.proxyMode}
                      onChange={(e) => setDraft((prev) => ({ ...prev, proxyMode: e.target.value as ProxyMode }))}
                      className="h-9 text-xs"
                    >
                      <option value="DIRECT">强制直连（国内渠道推荐，不受全局代理影响）</option>
                      <option value="FOLLOW_GLOBAL">跟随全局 AI_PROXY / 环境变量</option>
                      <option value="CUSTOM">自定义本卡专属代理</option>
                    </Select>
                    {draft.protocol !== 'OLLAMA' && draft.proxyMode === 'CUSTOM' && (
                      <Input
                        value={draft.proxyUrl}
                        onChange={(e) => setDraft((prev) => ({ ...prev, proxyUrl: e.target.value }))}
                        placeholder="http://127.0.0.1:7897"
                        className="h-8 text-xs font-mono privacy-mask"
                      />
                    )}
                  </div>

                  <div className="space-y-1.5">
                    <Label className="text-xs">估算单价（可选 · 每百万 Token）</Label>
                    <div className="flex items-center gap-1.5">
                      <Select
                        value={draft.currency}
                        onChange={(e) => setDraft((prev) => ({ ...prev, currency: e.target.value as 'CNY' | 'USD' }))}
                        className="h-9 w-24 text-xs shrink-0"
                      >
                        <option value="CNY">CNY ¥</option>
                        <option value="USD">USD $</option>
                      </Select>
                      <Input
                        type="number"
                        min="0"
                        step="0.01"
                        value={draft.inputPricePer1m}
                        onChange={(e) => setDraft((prev) => ({ ...prev, inputPricePer1m: e.target.value }))}
                        placeholder="输入价"
                        className="h-9 text-xs"
                      />
                      <Input
                        type="number"
                        min="0"
                        step="0.01"
                        value={draft.outputPricePer1m}
                        onChange={(e) => setDraft((prev) => ({ ...prev, outputPricePer1m: e.target.value }))}
                        placeholder="输出价"
                        className="h-9 text-xs"
                      />
                    </div>
                  </div>
                </div>

                {/* 能力标签勾选 */}
                <div className="space-y-1.5">
                  <div className="text-xs font-medium text-foreground">能力标签（用于场景提示与自动容灾过滤）</div>
                  <div className="flex flex-wrap gap-2">
                    {[
                      { key: 'supportsNativeSearch', label: '支持原生联网', icon: <Globe className="h-3.5 w-3.5" /> },
                      { key: 'supportsVision', label: '支持截图识图', icon: <Eye className="h-3.5 w-3.5" /> },
                      { key: 'supportsTools', label: '支持工具调用', icon: <Wrench className="h-3.5 w-3.5" /> },
                      { key: 'isFreeOrLocal', label: '本地 / 免费渠道', icon: <Cpu className="h-3.5 w-3.5" /> },
                    ].map((cap) => {
                      const active = Boolean(draft.capabilities[cap.key as keyof ProviderCapabilities])
                      return (
                        <button
                          key={cap.key}
                          type="button"
                          onClick={() =>
                            setDraft((prev) => ({
                              ...prev,
                              capabilities: {
                                ...prev.capabilities,
                                [cap.key]: !active,
                              },
                            }))
                          }
                          className={`inline-flex items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-xs transition-colors cursor-pointer ${
                            active
                              ? 'border-primary bg-primary/10 text-primary font-medium'
                              : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-muted-foreground'
                          }`}
                        >
                          {cap.icon}
                          <span>{cap.label}</span>
                        </button>
                      )
                    })}
                  </div>
                </div>

                {/* 显式容灾白名单（防乱烧钱护栏） */}
                <div className="rounded-xl border border-slate-200/90 dark:border-white/12 bg-slate-50/70 dark:bg-white/[0.03] px-3.5 py-2.5 flex items-center justify-between gap-3">
                  <div className="space-y-0.5">
                    <div className="font-semibold text-foreground flex items-center gap-1.5">
                      <ShieldCheck className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                      <span>允许作为池内自动兜底备选</span>
                    </div>
                    <p className="text-[11px] text-muted-foreground">
                      防乱烧钱护栏：仅开启此项的渠道允许被「池内自动容灾」自动切换，高价模型建议保持关闭。
                    </p>
                  </div>
                  <Switch
                    checked={draft.allowAsFallback}
                    onCheckedChange={(checked) => setDraft((prev) => ({ ...prev, allowAsFallback: checked }))}
                    aria-label="允许作为池内自动兜底备选"
                  />
                </div>

                {/* 折叠高级区：自定义 HTTP 请求头（默认收起，普通求职者零打扰） */}
                <CollapsibleSection
                  variant="card"
                  open={drawerHeadersOpen}
                  onOpenChange={setDrawerHeadersOpen}
                  icon={<SlidersHorizontal className="h-3.5 w-3.5" />}
                  title="自定义请求头（高级 · 可选）"
                  badge={
                    draft.customHeaders.filter((r) => r.key.trim() || r.value.trim()).length > 0 ? (
                      <span className="rounded-full bg-primary/10 px-2 py-0.5 text-[10.5px] font-medium text-primary">
                        已配 {draft.customHeaders.filter((r) => r.key.trim() || r.value.trim()).length} 项
                      </span>
                    ) : undefined
                  }
                  subtitle="适配 OpenRouter、Cloudflare AI Gateway、OpenCode Go 或企业自建网关等需要额外 Header 的场景。"
                >
                  <div className="space-y-2.5">
                    {draft.customHeaders.length === 0 ? (
                      <div className="text-[11px] text-muted-foreground">
                        当前未配置自定义请求头（普通官方接口留空即可）。
                      </div>
                    ) : (
                      <div className="space-y-2">
                        {draft.customHeaders.map((row, idx) => (
                          <div key={row.id} className="flex items-center gap-2">
                            <Input
                              type="text"
                              autoComplete="off"
                              spellCheck={false}
                              value={row.key}
                              onChange={(e) => {
                                const nextKey = e.target.value
                                setDraft((prev) => {
                                  const nextRows = prev.customHeaders.map((item) =>
                                    item.id === row.id ? { ...item, key: nextKey } : item
                                  )
                                  const nonEmpty = hasAnyCustomHeader(nextRows)
                                  const curOrigin = gatewayOrigin(prev.baseUrl)
                                  return {
                                    ...prev,
                                    customHeaders: nextRows,
                                    customHeadersSourceOrigin: nonEmpty ? (prev.customHeadersSourceOrigin ?? curOrigin) : null,
                                    confirmedCustomHeadersOrigin: null,
                                  }
                                })
                                setDrawerNotice(null)
                              }}
                              placeholder={idx === 0 ? '如 HTTP-Referer / User-Agent' : 'Header 名称'}
                              aria-label={`自定义请求头名称 ${idx + 1}`}
                              className="h-8 w-[42%] text-xs font-mono privacy-mask"
                            />
                            <Input
                              type="text"
                              autoComplete="off"
                              spellCheck={false}
                              value={row.value}
                              onChange={(e) => {
                                const nextVal = e.target.value
                                setDraft((prev) => {
                                  const nextRows = prev.customHeaders.map((item) =>
                                    item.id === row.id ? { ...item, value: nextVal } : item
                                  )
                                  const nonEmpty = hasAnyCustomHeader(nextRows)
                                  const curOrigin = gatewayOrigin(prev.baseUrl)
                                  return {
                                    ...prev,
                                    customHeaders: nextRows,
                                    customHeadersSourceOrigin: nonEmpty ? (prev.customHeadersSourceOrigin ?? curOrigin) : null,
                                    confirmedCustomHeadersOrigin: null,
                                  }
                                })
                                setDrawerNotice(null)
                              }}
                              placeholder={idx === 0 ? '如 https://github.com/banbanzhige/zeqi' : 'Header 值（支持 Alt+P 遮蔽）'}
                              aria-label={`自定义请求头值 ${idx + 1}`}
                              className="h-8 flex-1 text-xs font-mono privacy-mask-strong"
                            />
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              aria-label={`删除请求头 ${row.key || idx + 1}`}
                              onClick={() => {
                                setDraft((prev) => {
                                  const nextRows = prev.customHeaders.filter((item) => item.id !== row.id)
                                  const nonEmpty = hasAnyCustomHeader(nextRows)
                                  return {
                                    ...prev,
                                    customHeaders: nextRows,
                                    customHeadersSourceOrigin: nonEmpty ? prev.customHeadersSourceOrigin : null,
                                    confirmedCustomHeadersOrigin: nonEmpty ? prev.confirmedCustomHeadersOrigin : null,
                                  }
                                })
                                setDrawerNotice(null)
                              }}
                              className="h-8 w-8 p-0 text-muted-foreground hover:text-rose-600 shrink-0"
                            >
                              <Trash2 className="h-3.5 w-3.5" />
                            </Button>
                          </div>
                        ))}
                      </div>
                    )}
                    <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={draft.customHeaders.length >= 20}
                        onClick={() => {
                          setDraft((prev) => ({
                            ...prev,
                            customHeaders: [...prev.customHeaders, { id: nextCustomHeaderRowId(), key: '', value: '' }],
                          }))
                          setDrawerNotice(null)
                        }}
                        className="h-7 px-2.5 text-[11px]"
                      >
                        <Plus className="mr-1 h-3 w-3" />
                        添加请求头
                      </Button>
                      <span className="text-[10.5px] text-muted-foreground">
                        仅限可见 ASCII 字符，禁止覆盖 Host / Authorization / api-key 等保留头（最多 20 项）
                      </span>
                    </div>
                  </div>
                </CollapsibleSection>

                {drawerNotice && (
                  <div
                    className={`rounded-xl border px-3 py-2 text-xs ${
                      drawerNotice.ok
                        ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                        : 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300'
                    }`}
                  >
                    {drawerNotice.text}
                  </div>
                )}
              </div>

              <div className="px-5 py-3.5 border-t border-slate-200/80 dark:border-white/10 flex flex-wrap items-center justify-between gap-2">
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={drawerTesting || drawerSaving || drawerBlockedByOrigin || !draft.baseUrl.trim() || !draft.defaultModel.trim()}
                  onClick={() =>
                    void probeDraft(draft, 'test', setDrawerTesting, setDrawerNotice, () => {}, (origin) => {
                      setDraft((prev) => ({
                        ...prev,
                        customHeadersSourceOrigin: prev.customHeadersSourceOrigin ?? origin,
                      }))
                    })
                  }
                  className="h-8 text-xs"
                >
                  {drawerTesting ? <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> : <Zap className="mr-1.5 h-3.5 w-3.5" />}
                  测试连通
                </Button>
                <div className="flex items-center gap-2">
                  <Button type="button" variant="outline" size="sm" onClick={closeDrawer} className="h-8 text-xs">
                    取消
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    disabled={drawerSaving || drawerBlockedByOrigin || !draft.baseUrl.trim() || !draft.defaultModel.trim()}
                    onClick={() => void submitProvider(draft, setDrawerSaving, setDrawerNotice, true)}
                    className="h-8 rounded-full px-4 text-xs"
                  >
                    {drawerSaving && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                    保存到模型池
                  </Button>
                </div>
              </div>
            </div>
          </div>,
          document.body
        )}

      {/* 删除二次确认 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        onClose={() => setDeleteTarget(null)}
        onConfirm={() => void handleConfirmDelete()}
        tone="danger"
        title={`删除模型渠道「${deleteTarget?.name || ''}」`}
        description={
          deleteTarget?.primary && providers.length === 1
            ? '这是当前唯一一张模型卡，删除后将进入 0-Key 纯本地模式（重启不会自动恢复旧密钥），确认删除？'
            : '删除后，所有单独指派给该渠道的场景将自动回退为「跟随默认主力」，相关指定兜底将自动关闭。确认删除？'
        }
        confirmLabel={deleting ? '删除中...' : '确认删除'}
      />

      {/* 操作反馈弹窗 */}
      <ConfirmDialog
        open={Boolean(dialogResult)}
        onClose={() => setDialogResult(null)}
        tone={dialogResult?.ok ? 'success' : 'danger'}
        title={dialogResult?.title || ''}
        description={dialogResult?.message}
        hideCancel
        confirmLabel="知道了"
      />
    </div>
  )
}
