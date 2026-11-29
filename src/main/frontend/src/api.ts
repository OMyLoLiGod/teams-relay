// 管理接口客户端。地址都是相对的（api/...），页面放在 /admin/ 或 nginx 前缀后面都能用。
import { getLang } from './i18n'

const TOKEN_KEY = 'relay-admin-token'

export class ApiError extends Error {
  status: number
  code: string
  details: string[]

  constructor(status: number, code: string, message: string, details: string[] = []) {
    super(message)
    this.status = status
    this.code = code
    this.details = details
  }
}

export function getToken(): string | null {
  try {
    return sessionStorage.getItem(TOKEN_KEY)
  } catch {
    return null
  }
}

export function setToken(token: string | null) {
  try {
    if (token) sessionStorage.setItem(TOKEN_KEY, token)
    else sessionStorage.removeItem(TOKEN_KEY)
  } catch {
    // 隐私模式等情况下拿不到 sessionStorage：只在内存里保存
  }
  memoryToken = token
}

let memoryToken: string | null = null

/** agent 控制台：bin/agent.sh console 打开的地址形如 /admin/#token=xxx，读取后从地址栏去掉。 */
export function takeTokenFromHash() {
  const m = /(?:^#|&)token=([0-9a-fA-F]{32,128})/.exec(window.location.hash)
  if (m) {
    setToken(m[1])
    history.replaceState(null, '', window.location.pathname + window.location.search)
  }
}

let onUnauthorized: () => void = () => {}
export function setUnauthorizedHandler(fn: () => void) {
  onUnauthorized = fn
}

export async function api<T>(path: string, init: { method?: string; body?: unknown } = {}): Promise<T> {
  const token = getToken() ?? memoryToken
  const headers: Record<string, string> = {
    Accept: 'application/json',
    'Accept-Language': getLang() === 'zh' ? 'zh-CN' : 'en',
  }
  if (token) headers.Authorization = `Bearer ${token}`
  if (init.body !== undefined) headers['Content-Type'] = 'application/json'
  const resp = await fetch(`api/${path}`, {
    method: init.method ?? 'GET',
    headers,
    body: init.body === undefined ? undefined : JSON.stringify(init.body),
    credentials: 'omit',
    cache: 'no-store',
  })
  const text = await resp.text()
  let data: unknown = null
  if (text) {
    try {
      data = JSON.parse(text)
    } catch {
      data = { message: text }
    }
  }
  if (!resp.ok) {
    const d = (data ?? {}) as { error?: string; message?: string; details?: string[] }
    if (resp.status === 401) onUnauthorized()
    throw new ApiError(resp.status, d.error ?? 'error', d.message ?? `HTTP ${resp.status}`, d.details ?? [])
  }
  return data as T
}

export const get = <T,>(path: string) => api<T>(path)
export const post = <T,>(path: string, body?: unknown) => api<T>(path, { method: 'POST', body: body ?? {} })
export const put = <T,>(path: string, body: unknown) => api<T>(path, { method: 'PUT', body })
export const del = <T,>(path: string) => api<T>(path, { method: 'DELETE' })

// ---------------- 类型 ----------------

export type Mode = 'server' | 'agent'

export interface Me {
  mode: Mode
  name: string
  role: 'admin' | 'viewer'
  version: string
}

export interface CertInfo {
  role: string
  source: string
  subject: string
  issuer: string
  notBefore: string
  notAfter: string
  daysLeft: number
  ca: boolean
  fingerprint: string
}

export interface AuditEvent {
  seq: number
  at: string
  outcome: string
  caller: string | null
  route: string | null
  method: string | null
  path: string | null
  status: number | null
  bytes: number | null
  ms: number | null
  error: string | null
  reason: string | null
}

export interface RouteForm {
  baseUrl: string
  allowMethods: string[]
  allowPaths: string[]
  denyPaths: string[]
  methodPaths: Record<string, string[]>
  stripHeaders: string[]
  injectHeaders: Record<string, string>
  rewriteLocation: boolean
  rewriteBodyUrls: boolean
  responseTimeout: string
  maxRequestBody: string
  maxConcurrent: number
  description?: string | null
}

export interface RouteSummary {
  name: string
  baseUrl: string
  allowMethods: string[]
  allowPaths: string[]
  denyPaths: string[]
  methodPaths: Record<string, string[]>
  stripHeaders: string[]
  injectHeaderNames: string[]
  rewriteLocation: boolean
  rewriteBodyUrls: boolean
  responseTimeout: string
  maxRequestBody: string
  maxConcurrent: number
}

export interface Validation {
  errors: string[]
  warnings: string[]
}

export interface Decision {
  allowed: boolean
  stage: string
  rule: string | null
  reason: string | null
  normalizedPath: string | null
}

export interface ProbeResult {
  reachable: boolean
  status: number | null
  contentType: string | null
  contentLength: number | null
  location: string | null
  ms: number
  error: string | null
  url: string
}

export interface Version {
  id: string
  savedAt: string
  user: string
  action: string
  summary: string
  summaryZh?: string | null
  size: number
}

export interface Change {
  at: string
  user: string
  action: string
  summary: string
  summaryZh?: string | null
  version: string
}
