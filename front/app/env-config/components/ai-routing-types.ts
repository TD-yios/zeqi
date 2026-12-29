export type AiProtocol = 'OPENAI_COMPAT' | 'OLLAMA'
export type ProxyMode = 'FOLLOW_GLOBAL' | 'DIRECT' | 'CUSTOM'
export type FallbackMode = 'OFF' | 'SPECIFIC' | 'POOL_AUTO'
export type ApiKeyAction = 'KEEP' | 'REPLACE' | 'CLEAR'
export type HealthStatus = 'HEALTHY' | 'COOLDOWN' | 'QUOTA_EXHAUSTED'

export interface HealthSnapshot {
  status: HealthStatus
  cooldownRemainingSeconds: number
  consecutiveFailures: number
  lastErrorCode: string | null
}

export interface ProviderCapabilities {
  supportsNativeSearch?: boolean | null
  supportsVision?: boolean | null
  supportsTools?: boolean | null
  supportsStreaming?: boolean | null
  supportsEmbedding?: boolean | null
  isFreeOrLocal?: boolean | null
}

export interface ModelMetaOverride {
  inputPricePer1m?: number | null
  outputPricePer1m?: number | null
  currency?: string | null
  supportsNativeSearch?: boolean | null
  supportsVision?: boolean | null
  supportsTools?: boolean | null
}

export interface ProviderSummary {
  id: string
  name: string
  protocol: string
  baseUrl: string
  apiKeyMasked: string
  hasApiKey: boolean
  defaultModel: string
  cachedModels: string[]
  proxyMode: ProxyMode
  proxyUrl: string
  reasoningEffort: string
  capabilities: ProviderCapabilities
  modelMetaOverrides?: Record<string, ModelMetaOverride>
  customHeaders?: Record<string, string>
  inputPricePer1m?: number | null
  outputPricePer1m?: number | null
  currency: 'CNY' | 'USD' | string
  primary: boolean
  allowAsFallback: boolean
  enabled: boolean
  sortOrder: number
  version: number
  lastTestStatus?: string | null
  lastTestMessage?: string | null
  lastTestLatencyMs?: number | null
  lastTestedAt?: string | null
  health: HealthSnapshot
}

export interface SceneRouteItem {
  sceneKey: string
  displayName: string
  description: string
  providerId: string | null
  modelOverride: string | null
  reasoningEffortOverride: string | null
  fallbackMode: FallbackMode
  fallbackProviderId: string | null
  fallbackModelOverride: string | null
  maxTokensBudget?: number | null
  effectiveProviderId?: string | null
  effectiveProviderName?: string | null
  effectiveModel?: string | null
  configured: boolean
}

export interface ProviderPreset {
  key: string
  name: string
  protocol: string
  baseUrl: string
  suggestedModel: string
  proxyMode: ProxyMode
  currency: string
  inputPricePer1m?: number | null
  outputPricePer1m?: number | null
  capabilities?: ProviderCapabilities
  hint: string
}

export interface UsageWindow {
  calls: number
  successCalls: number
  successRate: number
  promptTokens: number
  completionTokens: number
  cachedTokens: number
  totalTokens: number
  fallbackCalls: number
  costByCurrency: Record<string, number>
}

export interface SceneUsageItem {
  sceneKey: string
  displayName: string
  calls: number
  successCalls: number
  totalTokens: number
  cachedTokens: number
  costByCurrency: Record<string, number>
}

export interface ProviderUsageItem {
  providerId: string
  providerName: string
  calls: number
  successCalls: number
  fallbackCalls: number
  totalTokens: number
  cachedTokens: number
  costByCurrency: Record<string, number>
}

export interface UsageSummary {
  days: number
  droppedCount: number
  today: UsageWindow
  days7: UsageWindow
  days30: UsageWindow
  window: UsageWindow
  byScene: SceneUsageItem[]
  byProvider: ProviderUsageItem[]
}

export function formatTokenCount(n: number): string {
  if (!Number.isFinite(n) || n <= 0) return '0'
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(2)}M`
  if (n >= 10_000) return `${(n / 1_000).toFixed(1)}K`
  return n.toLocaleString('zh-CN')
}

export function formatCurrencyMap(map?: Record<string, number> | null): string {
  if (!map) return '未配单价'
  const parts: string[] = []
  if (typeof map.CNY === 'number' && Number.isFinite(map.CNY)) {
    parts.push(`¥${map.CNY.toFixed(map.CNY >= 1 ? 2 : 4)}`)
  }
  if (typeof map.USD === 'number' && Number.isFinite(map.USD)) {
    parts.push(`$${map.USD.toFixed(map.USD >= 1 ? 2 : 4)}`)
  }
  return parts.length > 0 ? parts.join(' + ') : '未配单价'
}
