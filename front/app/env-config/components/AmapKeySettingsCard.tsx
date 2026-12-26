'use client'

import { useEffect, useState } from 'react'
import { CheckCircle2, ExternalLink, Loader2, MapPin, Save } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { CollapsibleSection } from '@/components/ui/collapsible-section'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { InfoTip } from '@/components/ui/tooltip'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { API_BASE } from '@/lib/api'

interface AmapKeySettingsCardProps {
  initialExpanded?: boolean
}

export default function AmapKeySettingsCard({ initialExpanded = false }: AmapKeySettingsCardProps) {
  const { privacyMode } = usePrivacy()
  const [open, setOpen] = useState(initialExpanded)
  const [loading, setLoading] = useState(true)
  const [amapWebKey, setAmapWebKey] = useState('')
  const [savedKey, setSavedKey] = useState('')
  const [showKey, setShowKey] = useState(false)
  const [saving, setSaving] = useState(false)
  const [testing, setTesting] = useState(false)
  const [dialog, setDialog] = useState<{ ok: boolean; title: string; message: string } | null>(null)

  useEffect(() => {
    let active = true
    fetch(`${API_BASE}/api/config/AMAP_WEB_KEY`, { cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : null))
      .then((json) => {
        if (!active || !json?.success || !json.data) return
        const loaded = String(json.data.configValue || '').trim()
        setAmapWebKey(loaded)
        setSavedKey(loaded)
      })
      .catch(() => {})
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => {
      active = false
    }
  }, [])

  useEffect(() => {
    if (!initialExpanded) return
    setOpen(true)
    const timer = window.setTimeout(() => {
      document.getElementById('amap-key-card')?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    }, 120)
    return () => window.clearTimeout(timer)
  }, [initialExpanded])

  const trimmed = amapWebKey.trim()
  const dirty = !loading && trimmed !== savedKey
  const configured = Boolean(savedKey)

  const handleSave = async () => {
    if (saving || !dirty) return
    setSaving(true)
    try {
      const res = await fetch(`${API_BASE}/api/config`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ AMAP_WEB_KEY: trimmed }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setSavedKey(trimmed)
        setDialog({
          ok: true,
          title: '高德 Key 已保存',
          message: trimmed ? '已保存高德地图 Web 服务 Key，可在市场行情商圈地图中一键补全写字楼坐标。' : '已清空高德地图 Key，商圈地图将继续使用 0-Key 保底展示。',
        })
      } else {
        setDialog({ ok: false, title: '保存失败', message: data.message || '保存高德 Key 失败' })
      }
    } catch {
      setDialog({ ok: false, title: '保存失败', message: '无法连接后端服务' })
    } finally {
      setSaving(false)
    }
  }

  const handleTest = async () => {
    if (testing || !trimmed) return
    setTesting(true)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/boss/geo/test-amap`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ key: trimmed }),
      })
      const data = await res.json().catch(() => ({}))
      setDialog({
        ok: Boolean(data.success),
        title: data.success ? '高德 Key 验证通过' : '高德 Key 验证失败',
        message: data.message || (data.success ? '高德 Web 服务 Key 验证通过' : '高德 Key 验证失败'),
      })
    } catch {
      setDialog({ ok: false, title: '高德 Key 验证失败', message: '测试失败：无法连接后端服务' })
    } finally {
      setTesting(false)
    }
  }

  return (
    <>
      <CollapsibleSection
        id="amap-key-card"
        variant="card"
        open={open}
        onOpenChange={setOpen}
        icon={<MapPin className="h-4 w-4" />}
        title="高德地图精准定位（可选）"
        badge={
          configured ? (
            <span className="inline-flex items-center gap-1 rounded-full border border-emerald-500/30 bg-emerald-500/10 px-2 py-0.5 text-[11px] font-medium text-emerald-700 dark:text-emerald-300">
              <CheckCircle2 className="h-3 w-3" />
              已配置
            </span>
          ) : (
            <span className="rounded-full bg-muted px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
              未配置 · 0-Key 保底地图可用
            </span>
          )
        }
        infoTip={
          <InfoTip
            maxWidth={340}
            content="不填也可正常使用 0-Key 保底商圈地图；填入免费的高德「Web服务」Key 后，可将采集到的历史写字楼地址一次性解析为精准坐标并永久缓存到本地 SQLite。"
          />
        }
        subtitle="用于为历史采集的岗位写字楼地址补全精准坐标（个人开发者每日免费 5000 次，每条地址仅查一次永久缓存）。"
      >
        <div className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-1.5">
              <Label htmlFor="amapWebKey" className="text-xs">高德 Web 服务 Key（AMAP_WEB_KEY）</Label>
              <InfoTip content="请在高德开放平台创建「Web服务」类型 Key，仅存本机 SQLite。" />
            </div>
            <a
              href="https://console.amap.com/dev/key/app"
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex items-center gap-1 text-xs text-primary hover:underline shrink-0"
            >
              <span>去高德开放平台免费申请</span>
              <ExternalLink className="h-3 w-3" />
            </a>
          </div>

          <div className="flex flex-col gap-2 sm:flex-row">
            <div className="relative flex-1">
              <Input
                id="amapWebKey"
                type="text"
                autoComplete="off"
                spellCheck={false}
                data-lpignore="true"
                data-1p-ignore="true"
                data-form-type="other"
                disabled={loading || saving}
                value={amapWebKey}
                onChange={(e) => setAmapWebKey(e.target.value)}
                placeholder="选填：如 a1b2c3d4e5f6...（个人开发者每天免费 5000 次）"
                className={`pr-14 text-xs${showKey && !privacyMode ? '' : ' secret-mask'}`}
              />
              <Button
                onClick={() => setShowKey((v) => !v)}
                disabled={privacyMode}
                title={privacyMode ? '隐私模式下禁止明文显示密钥' : undefined}
                variant="ghost"
                size="sm"
                className="absolute right-1 top-1/2 -translate-y-1/2 h-7 text-xs"
                type="button"
              >
                {privacyMode ? '已保护' : showKey ? '隐藏' : '显示'}
              </Button>
            </div>
            <div className="flex items-center gap-2 shrink-0">
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={testing || !trimmed}
                onClick={() => void handleTest()}
                className="h-9 min-w-[84px] justify-center text-xs"
              >
                {testing ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : null}
                测试 Key
              </Button>
              <Button
                type="button"
                size="sm"
                disabled={saving || !dirty}
                onClick={() => void handleSave()}
                className="h-9 min-w-[88px] justify-center text-xs"
              >
                {saving ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Save className="mr-1 h-3.5 w-3.5" />}
                保存 Key
              </Button>
            </div>
          </div>
        </div>
      </CollapsibleSection>

      <ConfirmDialog
        open={Boolean(dialog)}
        onClose={() => setDialog(null)}
        tone={dialog?.ok ? 'success' : 'danger'}
        title={dialog?.title || ''}
        description={dialog?.message}
        hideCancel
        confirmLabel="知道了"
      />
    </>
  )
}
