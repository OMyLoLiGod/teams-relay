import { useCallback, useEffect, useRef, useState } from 'react'
import { Tag, Tooltip } from 'antd'
import { diffLines } from 'diff'
import { ApiError } from './api'
import { getLang, t } from './i18n'

export function fmtTime(s: string | null | undefined): string {
  if (!s) return '-'
  const d = new Date(s)
  if (Number.isNaN(d.getTime())) return s
  return d.toLocaleString(getLang() === 'zh' ? 'zh-CN' : 'en-GB', { hour12: false })
}

export function fmtAgo(s: string | null | undefined): string {
  if (!s) return '-'
  const sec = Math.round((Date.now() - new Date(s).getTime()) / 1000)
  if (sec < 60) return t(`${Math.max(sec, 0)}s ago`, `${Math.max(sec, 0)} 秒前`)
  if (sec < 3600) return t(`${Math.floor(sec / 60)} min ago`, `${Math.floor(sec / 60)} 分钟前`)
  if (sec < 86400) return t(`${Math.floor(sec / 3600)} h ago`, `${Math.floor(sec / 3600)} 小时前`)
  return t(`${Math.floor(sec / 86400)} days ago`, `${Math.floor(sec / 86400)} 天前`)
}

export function fmtDuration(from: string | null | undefined): string {
  if (!from) return '-'
  let sec = Math.max(0, Math.round((Date.now() - new Date(from).getTime()) / 1000))
  const d = Math.floor(sec / 86400)
  sec -= d * 86400
  const h = Math.floor(sec / 3600)
  sec -= h * 3600
  const m = Math.floor(sec / 60)
  if (d > 0) return t(`${d}d ${h}h`, `${d} 天 ${h} 小时`)
  if (h > 0) return t(`${h}h ${m}m`, `${h} 小时 ${m} 分`)
  return t(`${m}m ${sec - m * 60}s`, `${m} 分 ${sec - m * 60} 秒`)
}

export function fmtBytes(n: number | null | undefined): string {
  if (n === null || n === undefined) return '-'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`
}

export function errText(e: unknown): string {
  if (e instanceof ApiError) return e.details.length ? `${e.message}: ${e.details.join('; ')}` : e.message
  return e instanceof Error ? e.message : String(e)
}

/** 证书 DN 里取 CN。 */
export function cn(dn: string): string {
  const m = /(?:^|,)\s*CN=([^,]+)/.exec(dn)
  return m ? m[1] : dn
}

const OUTCOME_COLOR: Record<string, string> = {
  OK: 'green',
  DONE: 'green',
  DENY: 'red',
  FAIL: 'volcano',
  ABORT: 'orange',
  CANCELLED: 'default',
  UNAUTHORIZED: 'magenta',
}

export function OutcomeTag({ outcome }: { outcome: string }) {
  return <Tag color={OUTCOME_COLOR[outcome] ?? 'default'}>{outcome}</Tag>
}

const STATUS_COLOR: Record<string, string> = {
  QUEUED: 'blue',
  INFLIGHT: 'geekblue',
  DELIVERED: 'green',
  FAILED: 'red',
  EXPIRED: 'orange',
}

export function MsgStatusTag({ status }: { status: string }) {
  return <Tag color={STATUS_COLOR[status] ?? 'default'}>{status}</Tag>
}

export function DaysLeftTag({ days }: { days: number }) {
  const color = days < 0 ? 'red' : days < 7 ? 'red' : days < 30 ? 'orange' : 'green'
  return <Tag color={color}>{days < 0 ? t(`expired ${-days} days ago`, `已过期 ${-days} 天`) : t(`${days} days left`, `剩 ${days} 天`)}</Tag>
}

export function PathList({ items, color }: { items: string[] | undefined; color?: string }) {
  if (!items || items.length === 0) return <span style={{ color: '#999' }}>-</span>
  return (
    <>
      {items.map((p) => (
        <Tag key={p} color={color} style={{ fontFamily: 'monospace', marginBottom: 2 }}>
          {p}
        </Tag>
      ))}
    </>
  )
}

export function Mono({ children, tip }: { children: React.ReactNode; tip?: string }) {
  const el = <span style={{ fontFamily: 'monospace', wordBreak: 'break-all' }}>{children}</span>
  return tip ? <Tooltip title={tip}>{el}</Tooltip> : el
}

/** 行级差异（routes.yml / callers.yml 修改前后）。 */
export function DiffView({ before, after }: { before: string; after: string }) {
  const parts = diffLines(before, after)
  const changed = parts.some((p) => p.added || p.removed)
  return (
    <pre
      style={{
        maxHeight: 480,
        overflow: 'auto',
        background: '#fafafa',
        border: '1px solid #eee',
        padding: 8,
        fontSize: 12,
        margin: 0,
      }}
    >
      {!changed && <div style={{ color: '#999' }}>{t('(no changes)', '（没有变化）')}</div>}
      {parts.map((p, i) => {
        const lines = p.value.replace(/\n$/, '').split('\n')
        const bg = p.added ? '#e6ffed' : p.removed ? '#ffeef0' : undefined
        const sign = p.added ? '+ ' : p.removed ? '- ' : '  '
        return lines.map((l, j) => (
          <div key={`${i}-${j}`} style={{ background: bg, whiteSpace: 'pre-wrap' }}>
            {sign}
            {l}
          </div>
        ))
      })}
    </pre>
  )
}

/** 加载数据 + 可选的定时刷新。 */
export function useLoad<T>(fn: () => Promise<T>, deps: unknown[], refreshMs?: number) {
  const [data, setData] = useState<T | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const fnRef = useRef(fn)
  fnRef.current = fn

  const reload = useCallback(async () => {
    setLoading(true)
    try {
      setData(await fnRef.current())
      setError(null)
    } catch (e) {
      setError(errText(e))
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    reload()
    if (!refreshMs) return
    const t = setInterval(reload, refreshMs)
    return () => clearInterval(t)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, refreshMs])

  return { data, error, loading, reload, setData }
}

export function linesToList(s: string | undefined): string[] {
  return (s ?? '')
    .split('\n')
    .map((x) => x.trim())
    .filter(Boolean)
}

export function listToLines(l: string[] | undefined): string {
  return (l ?? []).join('\n')
}
