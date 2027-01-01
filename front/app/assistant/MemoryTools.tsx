'use client'

import { useEffect, useState } from 'react'
import { Activity, ArrowDownToLine, ArrowUpFromLine, RefreshCw, Search, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { API_BASE } from '@/lib/api'
import { exportTextFile } from '@/lib/file-export'
import { AUTH_CSRF_HEADER, AUTH_CSRF_VALUE } from '@/lib/auth'
import { type Actions, type Entry, Editor, SubmitRow, card, input, iconAction, date } from './career'

const base = API_BASE + '/api/career'
const headers = { [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE }
type Check = 'pending' | 'expired' | 'review' | 'recheck'
const checks: Record<Check,string> = {pending:'待确认', expired:'已到期',review:'建议复核',recheck:'依据已变化'}

function TransferDialog({data,save,error,busy,close,importing,reload,clearError}:Actions & {close:()=>void; importing:boolean}) {
  const [file,setFile] = useState<File>()
  const [format,setFormat] = useState('json')
  const [replace,setReplace] = useState(false)
  const [approved,setApproved] = useState(false)
  const [working,setWorking] = useState(false)
  const [warning,setWarning] = useState('')
  const [conflict,setConflict] = useState(false)
  const {privacyMode} = usePrivacy()
  function resetFeedback() {
    clearError()
    setWarning('')
    setConflict(false)
    setApproved(false)
  }
  async function refresh() {
    setWorking(true)
    resetFeedback()
    try { await reload() } finally { setWorking(false) }
  }
  async function submit() {
    if (busy || working || privacyMode) return
    setWarning('')
    setConflict(false)
    if (importing) {
      if (!file || (replace && !approved)) return
      const kind=file.name.split('.').pop()?.toLowerCase()
      if (!kind || !['md','json'].includes(kind) || !file.size || file.size>1024*1024) {
        setWarning('请选择不超过 1 MB 的非空 Markdown 或 JSON 文件。')
        return
      }
      const ok=await save({path:'/transfer/import?format='+kind+'&mode='+(replace?'REPLACE':'MERGE'),body:file})
      if (ok) close()
      return
    }
    setWorking(true)
    try {
      const res=await fetch(base+'/transfer/export?format='+format+'&revision='+data.revision,{method:'POST',headers})
      if (!res.ok) {
        const info=await res.json().catch(()=>({}))
        setConflict(res.status===409)
        setWarning(info.message || '导出失败，请刷新资料后重试。')
        return
      }
      if (!res.headers.get('content-disposition')?.includes('attachment')) {
        setWarning('未收到资料文件，请检查解锁状态。')
        return
      }
      const exported=await exportTextFile('zeqi-career.'+format,await res.text(),{
        mimeType:format==='md'?'text/markdown;charset=utf-8':'application/json;charset=utf-8',
        fallbackExt:format,
      })
      if (!exported.ok) {
        setWarning(exported.error || '保存失败，请重新选择保存位置。')
        return
      }
      if (!exported.cancelled) close()
    } catch {
      setWarning('未能连接本机服务，请稍后重试。')
    } finally { setWorking(false) }
  }
  return <Editor title={importing?'导入职业资料':'导出职业资料'} busy={busy||working} close={close} error={warning||error}>
    <form className="space-y-5 text-sm" onSubmit={event=>{event.preventDefault();void submit()}}>
      {(conflict || error) && <Button type="button" variant="outline" size="sm" disabled={busy||working} onClick={()=>void refresh()}>
        <RefreshCw/>刷新资料
      </Button>}
      {importing ? <>
        <p className="leading-6 text-muted-foreground">选择择栖导出的文件。导入前将自动保存快照。新记录进入待确认区，确认后才能用于生成。找不到对应方向的经历只作个人记录。</p>
        <label className="flex flex-col gap-2">资料文件
          <input type="file" accept=".md,.json" disabled={busy||working||privacyMode} className={input+' privacy-mask-strong file:mr-3 file:rounded-md file:border-0 file:bg-muted file:px-3 file:py-1 file:text-foreground'}
            onChange={event=>{setFile(event.target.files?.[0]);resetFeedback()}}/>
          <span className="text-xs tabular-nums text-muted-foreground">Markdown 或 JSON，最多 500 条、1 MB</span>
        </label>
        <fieldset disabled={busy||working} className="space-y-3">
          <legend className="mb-2 font-medium">如何处理现有资料</legend>
          <label className="flex items-center gap-2"><input type="radio" checked={!replace} onChange={()=>{setReplace(false);resetFeedback()}}/>合并，保留本机资料并补充新记录</label>
          <label className="flex items-center gap-2"><input type="radio" checked={replace} onChange={()=>{setReplace(true);resetFeedback()}}/>替换，保留锁定内容和已忽略记录的标记</label>
          {replace && <label className="flex items-start gap-2 rounded-lg bg-muted p-3 leading-5"><input className="mt-1" type="checkbox" checked={approved} onChange={e=>setApproved(e.target.checked)}/>我已了解，未锁定的记忆和待确认记录将被替换，文件内的档案将更新本机未锁定的板块。</label>}
        </fieldset>
      </> : <>
        <p className="leading-6 text-muted-foreground">文件包含职业档案和当前有效的已确认记录，包括仅限个人的素材。不会导出简历原件、行为足迹或时光机快照。文件未经加密，请妥善保管。</p>
        <label className="flex flex-col gap-2">文件格式
          <select className={input} disabled={working} value={format} onChange={event=>{setFormat(event.target.value);setWarning('')}}>
            <option value="json">JSON · 跨设备恢复</option><option value="md">Markdown · 阅读与恢复</option>
          </select>
        </label>
      </>}
      {privacyMode && <p className="text-xs text-muted-foreground">隐私模式下已暂停文件操作。</p>}
      <SubmitRow close={close} busy={busy||working} disabled={privacyMode || (importing && (!file || (replace&&!approved)))} label={importing?'确认导入':'下载资料'}/>
    </form>
  </Editor>
}

export function MemoryTools({children,...props}:Actions & {children:(entries:Entry[]|null)=>React.ReactNode}) {
  const {data,busy,clearError,ask}=props
  const [dialog,setDialog]=useState<'import'|'export'|null>(null)
  const [open,setOpen]=useState(false)
  const [filter,setFilter]=useState<Check|null>(null)
  const [query,setQuery]=useState('')
  const term=query.trim()
  const [result,setResult]=useState<{query:string;revision:number;observedAt:string;ids:string[];error?:boolean}>()
  const health=data.health
  const {revision,observedAt}=data
  const {privacyMode}=usePrivacy()
  useEffect(()=>{
    if (!term) return
    const abort=new AbortController()
    const timer=setTimeout(async()=>{
      try {
        const res=await fetch(base+'/memory/search',{method:'POST',signal:abort.signal,headers:{...headers,'Content-Type':'application/json'},body:JSON.stringify({query:term})})
        if (!res.ok) throw new Error()
        const {ids}=await res.json()
        if (!abort.signal.aborted) setResult({query:term,revision,observedAt,ids})
      } catch {
        if (!abort.signal.aborted) setResult({query:term,revision,observedAt,ids:[],error:true})
      }
    },200)
    return ()=>{clearTimeout(timer);abort.abort()}
  },[revision,observedAt,term])
  const latest=result?.query===term && result.revision===revision && result.observedAt===observedAt ? result : undefined
  const list=term ? data.entries.filter(e=>latest?.ids?.includes(e.id)) : filter ? data.entries.filter(e=>{
    if (filter==='pending') return e.status==='PROPOSED'
    if (filter==='recheck') return e.needsRecheck
    if (filter==='expired') return !!e.expiresAt && e.expiresAt<=data.observedAt
    return !!e.reviewAfterAt && e.reviewAfterAt<=data.observedAt
  }) : null
  function close() { clearError();setDialog(null) }
  return <>
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2">
        <label className="relative min-w-44 flex-1">
          <Search className="absolute left-3 top-2.5 text-muted-foreground" size={16}/>
          <input type="search" aria-label="搜索已确认记录" disabled={privacyMode} className={input+' pl-9 privacy-mask-strong'} placeholder="搜索有效记忆和经历" maxLength={80} value={query}
            onChange={e=>{setQuery(e.target.value);setFilter(null)}}/>
        </label>
        <Button size="sm" variant={open?'secondary':'ghost'} aria-expanded={open} onClick={()=>setOpen(!open)}><Activity/>记忆体检</Button>
        <Button size="sm" variant="ghost" disabled={busy||privacyMode} onClick={()=>{clearError();setDialog('import')}}><ArrowUpFromLine/>导入</Button>
        <Button size="sm" variant="ghost" disabled={busy||privacyMode} onClick={()=>{clearError();setDialog('export')}}><ArrowDownToLine/>导出</Button>
      </div>
      {open && health && <section className={card+' space-y-4 p-4'}>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h3 className="font-medium text-sm">需要核对的资料</h3>
          <Button variant="ghost" size="sm" disabled={busy} onClick={()=>ask('重建本机搜索？','如果已确认的记录搜索不到，可重新整理搜索数据。不会修改职业资料。',{path:'/memory/rebuild',success:'已重建本机搜索'})}><RefreshCw/>修复搜索</Button>
        </div>
        <div className="grid grid-cols-2 gap-3 sm:grid-cols-4">
          {(Object.keys(checks) as Check[]).map(key=><button key={key} aria-pressed={filter===key}
            className={'rounded-lg px-3 py-2 text-left text-xs '+(filter===key?'bg-primary/10 text-primary':'bg-muted/60 text-muted-foreground hover:bg-muted')}
            onClick={()=>{setQuery('');setFilter(filter===key?null:key)}}>{checks[key]}<span className="privacy-mask mt-1 block text-xl font-semibold tabular-nums text-foreground">{health[key]}</span></button>)}
        </div>
        <p className="privacy-mask text-xs leading-5 text-muted-foreground tabular-nums">{health.duplicates>0 && '有 '+health.duplicates+' 组相同内容，可能属于不同经历。'}到期或依据已变化的记录会暂停复用。选择上方分类即可逐条核对。</p>
        {health.conversions.length>0 && <div className="privacy-mask-strong overflow-x-auto">
          <h4 className="mb-2 text-sm font-medium">不同简历版本的求职反馈</h4>
          <table className="w-full min-w-[370px] text-right text-xs tabular-nums">
            <thead className="text-muted-foreground"><tr><th className="py-2 text-left">简历版本</th><th>沟通</th><th>回复</th><th>面试</th><th>录用</th></tr></thead>
            <tbody>{health.conversions.map(v=><tr key={v.revision} className="border-t border-border">
              <td className="max-w-64 break-words py-2 text-left">{v.title || data.masters.find(m=>String(m.id)===v.revision.split('@')[0])?.title || '已移除的简历'} · {date(v.revision.split('@')[1])}</td>
              <td>{v.contacted}</td><td>{v.replies}</td><td>{v.interviews}</td><td>{v.offers}</td></tr>)}</tbody>
          </table>
          <p className="mt-2 text-xs text-muted-foreground">仅统计有明确简历版本的沟通。各阶段按实际记录的岗位去重，未记录的阶段不推算。</p>
        </div>}
      </section>}
      {list && <div role="status" className="flex items-center justify-between text-sm text-muted-foreground">
        <span className="tabular-nums privacy-mask">{term && !latest ? '查找中…' : term && latest?.error ? '查找失败，请重试。' : (filter?checks[filter]:'搜索结果')+' · '+list.length+' 条'}</span>
        <button className={iconAction} aria-label="清除筛选" onClick={()=>{setFilter(null);setQuery('')}}><X size={16}/></button>
      </div>}
    </div>
    {children(list)}
    {dialog && <TransferDialog {...props} importing={dialog==='import'} close={close}/>}
  </>
}
