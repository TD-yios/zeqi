'use client'

import UnrestrictedPlatformLimitsCard from '@/app/components/UnrestrictedPlatformLimitsCard'
import AmapKeySettingsCard from './AmapKeySettingsCard'
import BrowserConcurrencyCard from './BrowserConcurrencyCard'
import BrowserEngineSettingsCard from './BrowserEngineSettingsCard'

interface CollectionSafetyPanelProps {
  initialFocusAmap?: boolean
}

export default function CollectionSafetyPanel({ initialFocusAmap = false }: CollectionSafetyPanelProps) {
  return (
    <div className="space-y-5">
      {/* 1. 多平台同时采集（浏览器并发） */}
      <BrowserConcurrencyCard />

      {/* 2. 外站采集与投递安全上限护栏（紧凑单行条，二次风险确认解锁） */}
      <UnrestrictedPlatformLimitsCard variant="card" />

      {/* 3. 采集浏览器内核兜底切换与网络代理 */}
      <BrowserEngineSettingsCard />

      {/* 4. 高德地图精准定位（可选，默认折叠；从地图页跳转时自动展开） */}
      <AmapKeySettingsCard initialExpanded={initialFocusAmap} />
    </div>
  )
}
