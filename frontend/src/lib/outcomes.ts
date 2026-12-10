import type { LogEntry } from './api'

/** Where a request ended up: one "ray" of the prism. Order is the order rays are drawn. */
export type Outcome = 'alpha-small' | 'alpha-large' | 'beta-small' | 'beta-large' | 'cache' | 'rejected' | 'failed'

export interface OutcomeMeta {
  id: Outcome
  label: string
  hint: string
  color: string
}

export const OUTCOMES: OutcomeMeta[] = [
  { id: 'alpha-small', label: 'alpha-small', hint: 'fast tier', color: 'var(--ray-fast)' },
  { id: 'alpha-large', label: 'alpha-large', hint: 'smart tier', color: 'var(--ray-smart)' },
  { id: 'beta-small', label: 'beta-small', hint: 'fast fallback', color: 'var(--ray-fallback)' },
  { id: 'beta-large', label: 'beta-large', hint: 'smart fallback', color: 'var(--ray-fallback-deep)' },
  { id: 'cache', label: 'Cache', hint: 'served at $0', color: 'var(--ray-cache)' },
  { id: 'rejected', label: 'Rejected', hint: 'key, limit or budget', color: 'var(--ray-rejected)' },
  { id: 'failed', label: 'Failed', hint: 'every provider down', color: 'var(--ray-failed)' },
]

export const OUTCOME_BY_ID = Object.fromEntries(OUTCOMES.map((o) => [o.id, o])) as Record<Outcome, OutcomeMeta>

export function outcomeOf(l: LogEntry): Outcome {
  if (l.status.startsWith('rejected')) return 'rejected'
  if (l.status === 'cache_hit') return 'cache'
  if (l.status.startsWith('upstream_error') || !l.resolved_model) return 'failed'
  const m = l.resolved_model as Outcome
  return OUTCOME_BY_ID[m] ? m : 'failed'
}

export function statusLabel(status: string): string {
  switch (status) {
    case 'ok':
      return 'Served'
    case 'cache_hit':
      return 'Cache hit'
    case 'rejected_auth':
      return 'Bad key'
    case 'rejected_invalid':
      return 'Bad request'
    case 'rejected_unknown_model':
      return 'Unknown model'
    case 'rejected_allowlist':
      return 'Model not allowed'
    case 'rejected_budget':
      return 'Over budget'
    case 'rejected_rate_limit':
      return 'Rate limited'
    case 'upstream_error':
      return 'All providers failed'
    case 'upstream_error_midstream':
      return 'Failed mid-stream'
    case 'client_disconnected':
      return 'Client left'
    default:
      return status
  }
}

export const isTrue = (v: boolean | number | null | undefined) => v === true || v === 1
