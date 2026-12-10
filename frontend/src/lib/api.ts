// Typed client for the Prism gateway's HTTP API.

export interface LogEntry {
  request_id: string
  virtual_key: string | null
  requested_model: string | null
  resolved_provider: string | null
  resolved_model: string | null
  status: string
  stream: boolean | number
  prompt_tokens: number
  completion_tokens: number
  cost_usd: number
  cache: 'hit' | 'miss' | null
  fallback: boolean | number
  route_reason: string | null
  retries: number
  latency_ms: number | null
  upstream_ms: number | null
  error: string | null
  created_at: string
}

export interface KeyRow {
  virtual_key: string
  team: string
  monthly_budget_usd: number
  rpm: number
  model_allowlist: string[]
  cache_enabled: boolean | number
  requests: number
  prompt_tokens: number
  completion_tokens: number
  cost_usd: number
  cache_hits: number
  rejected: number
}

export interface CacheStats {
  hits: number
  misses: number
  hit_rate: number
  embedder: string
  per_key: { virtual_key: string; hits: number; misses: number; hit_rate: number; entries: number }[]
}

export interface ProviderHealth {
  provider: string
  requests: number
  errors: number
  error_rate: number
  p95_latency_ms: number
  healthy: boolean
  window_seconds: number
}

export interface RouteDecision {
  tier: string
  difficulty: string
  score: number
  reason: string
}

export interface MockConfig {
  mode: 'ok' | 'down' | 'rate_limited'
  fail_rate: number
  latency_ms: number
}

export class ApiError extends Error {
  constructor(public status: number, message: string, public type?: string) {
    super(message)
  }
}

const TOKEN_KEY = 'prism.adminToken'
const DEFAULT_TOKEN = 'prism-admin-demo'

export function getAdminToken(): string {
  try {
    return localStorage.getItem(TOKEN_KEY) || DEFAULT_TOKEN
  } catch {
    return DEFAULT_TOKEN
  }
}

export function setAdminToken(token: string): void {
  try {
    localStorage.setItem(TOKEN_KEY, token)
  } catch {
    /* storage unavailable: the token lives for this page view only */
  }
}

async function adminGet<T>(path: string): Promise<T> {
  let res: Response
  try {
    res = await fetch(path, { headers: { 'X-Admin-Token': getAdminToken() } })
  } catch {
    throw new ApiError(0, 'Prism is not reachable. Start the gateway on port 8080.')
  }
  if (res.status === 401) throw new ApiError(401, 'The admin token was rejected. Update it in Settings.')
  if (!res.ok) throw new ApiError(res.status, `Prism answered ${res.status} for ${path}`)
  return res.json() as Promise<T>
}

export const api = {
  keys: () => adminGet<{ data: KeyRow[] }>('/admin/keys').then((r) => r.data),
  logs: (limit = 200, key?: string) =>
    adminGet<{ data: LogEntry[] }>(`/admin/logs?limit=${limit}${key ? `&key=${encodeURIComponent(key)}` : ''}`).then(
      (r) => r.data,
    ),
  cache: () => adminGet<CacheStats>('/admin/cache/stats'),
  health: () => adminGet<{ data: ProviderHealth[] }>('/admin/providers/health').then((r) => r.data),
  route: (prompt: string) => adminGet<RouteDecision>(`/admin/route?prompt=${encodeURIComponent(prompt)}`),
}

// ------------------------------------------------------------------ mock providers (dev proxy only)
export async function getMockConfig(provider: string): Promise<MockConfig> {
  const res = await fetch(`/mock/${provider}/admin/config`)
  if (!res.ok) throw new ApiError(res.status, `Mock ${provider} answered ${res.status}`)
  return res.json()
}

export async function setMockConfig(provider: string, cfg: Partial<MockConfig>): Promise<MockConfig> {
  const res = await fetch(`/mock/${provider}/admin/config`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(cfg),
  })
  if (!res.ok) throw new ApiError(res.status, `Mock ${provider} answered ${res.status}`)
  return res.json()
}

// ------------------------------------------------------------------ data plane
export interface ChatResult {
  status: number
  provider: string | null
  cache: string | null
  fallback: boolean
  costUsd: string | null
  text: string
  errorType?: string
  errorMessage?: string
  promptTokens?: number
  completionTokens?: number
  ttftMs?: number
  totalMs: number
}

export interface ChatOptions {
  virtualKey: string
  model: string
  prompt: string
  stream: boolean
  onDelta?: (text: string) => void
  onHeaders?: (r: Pick<ChatResult, 'status' | 'provider' | 'cache' | 'fallback' | 'costUsd'>) => void
  signal?: AbortSignal
}

/** Sends one chat completion. With stream=true, tokens arrive through onDelta as they are generated. */
export async function sendChat(o: ChatOptions): Promise<ChatResult> {
  const t0 = performance.now()
  const res = await fetch('/v1/chat/completions', {
    method: 'POST',
    headers: { Authorization: `Bearer ${o.virtualKey}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: o.model, stream: o.stream, messages: [{ role: 'user', content: o.prompt }] }),
    signal: o.signal,
  })
  const head = {
    status: res.status,
    provider: res.headers.get('x-prism-provider'),
    cache: res.headers.get('x-prism-cache'),
    fallback: res.headers.get('x-prism-fallback') === 'true',
    costUsd: res.headers.get('x-prism-cost-usd'),
  }
  o.onHeaders?.(head)

  if (!res.ok) {
    const body = await res.json().catch(() => ({}))
    return {
      ...head,
      text: '',
      errorType: body?.error?.type,
      errorMessage: body?.error?.message ?? `HTTP ${res.status}`,
      totalMs: performance.now() - t0,
    }
  }

  const isStream = (res.headers.get('content-type') || '').includes('text/event-stream')
  if (!isStream || !res.body) {
    const body = await res.json()
    const text: string = body?.choices?.[0]?.message?.content ?? ''
    o.onDelta?.(text)
    return {
      ...head,
      text,
      promptTokens: body?.usage?.prompt_tokens,
      completionTokens: body?.usage?.completion_tokens,
      ttftMs: performance.now() - t0,
      totalMs: performance.now() - t0,
    }
  }

  // Server-sent events: "data: {...}\n\n" ... "data: [DONE]"
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let text = ''
  let ttft: number | undefined
  let usage: { prompt_tokens?: number; completion_tokens?: number } | undefined
  let streamError: { type?: string; message?: string } | undefined
  for (;;) {
    const { value, done } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    let idx: number
    while ((idx = buffer.indexOf('\n\n')) >= 0) {
      const event = buffer.slice(0, idx)
      buffer = buffer.slice(idx + 2)
      for (const line of event.split('\n')) {
        if (!line.startsWith('data:')) continue
        const payload = line.slice(5).trim()
        if (payload === '[DONE]') continue
        try {
          const obj = JSON.parse(payload)
          if (obj.error) streamError = obj.error
          const delta: string | undefined = obj.choices?.[0]?.delta?.content
          if (delta) {
            if (ttft === undefined) ttft = performance.now() - t0
            text += delta
            o.onDelta?.(text)
          }
          if (obj.usage) usage = obj.usage
        } catch {
          /* ignore keep-alive or malformed lines */
        }
      }
    }
  }
  return {
    ...head,
    text,
    errorType: streamError?.type,
    errorMessage: streamError?.message,
    promptTokens: usage?.prompt_tokens,
    completionTokens: usage?.completion_tokens,
    ttftMs: ttft,
    totalMs: performance.now() - t0,
  }
}
