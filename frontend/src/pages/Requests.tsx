import { useEffect, useMemo, useState } from 'react'
import { X } from 'lucide-react'
import { api, type LogEntry } from '../lib/api'
import { fmtInt, fmtMs, fmtTime, fmtUsd, usePoll } from '../lib/hooks'
import { isTrue, OUTCOME_BY_ID, outcomeOf, statusLabel } from '../lib/outcomes'
import { Notice, OutcomeBadge, PageHead } from '../components/ui'

type Filter = 'all' | 'served' | 'cache' | 'fallback' | 'rejected' | 'failed'

const FILTERS: { id: Filter; label: string }[] = [
  { id: 'all', label: 'All' },
  { id: 'served', label: 'Served' },
  { id: 'cache', label: 'Cache hits' },
  { id: 'fallback', label: 'Failovers' },
  { id: 'rejected', label: 'Rejected' },
  { id: 'failed', label: 'Failed' },
]

function matches(l: LogEntry, f: Filter): boolean {
  const o = outcomeOf(l)
  switch (f) {
    case 'all':
      return true
    case 'served':
      return l.status === 'ok'
    case 'cache':
      return o === 'cache'
    case 'fallback':
      return isTrue(l.fallback)
    case 'rejected':
      return o === 'rejected'
    case 'failed':
      return o === 'failed'
  }
}

export function Requests() {
  const [key, setKey] = useState('')
  const [filter, setFilter] = useState<Filter>('all')
  const [selected, setSelected] = useState<LogEntry | null>(null)
  const keys = usePoll(() => api.keys(), 10000)
  const logs = usePoll(() => api.logs(300, key || undefined), 2500, [key])
  const teamOf = useMemo(
    () => Object.fromEntries((keys.data ?? []).map((k) => [k.virtual_key, k.team])),
    [keys.data],
  )
  const rows = (logs.data ?? []).filter((l) => matches(l, filter))

  return (
    <>
      <PageHead title="Requests" intro="Every call through the gateway, newest first. Select a row to see how it was routed." />
      <div className="stack">
        {logs.error && <Notice>{logs.error}</Notice>}
        <div className="toolbar">
          <select className="input" style={{ width: 220 }} value={key} onChange={(e) => setKey(e.target.value)}
            aria-label="Team">
            <option value="">All teams</option>
            {(keys.data ?? []).map((k) => (
              <option key={k.virtual_key} value={k.virtual_key}>{k.team}</option>
            ))}
          </select>
          <div className="seg" role="group" aria-label="Outcome">
            {FILTERS.map((f) => (
              <button key={f.id} aria-pressed={filter === f.id} onClick={() => setFilter(f.id)}>{f.label}</button>
            ))}
          </div>
          <span className="sub" style={{ marginLeft: 'auto' }}>{fmtInt(rows.length)} shown</span>
        </div>

        <div className="panel" style={{ paddingTop: 6 }}>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Time</th>
                  <th>Team</th>
                  <th>Asked for</th>
                  <th>Served by</th>
                  <th>Result</th>
                  <th className="num">Tokens</th>
                  <th className="num">Cost</th>
                  <th className="num">Latency</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((l) => (
                  <tr key={l.request_id} className={`clickable${selected?.request_id === l.request_id ? ' selected' : ''}`}
                    tabIndex={0} onClick={() => setSelected(l)}
                    onKeyDown={(e) => (e.key === 'Enter' || e.key === ' ') && (e.preventDefault(), setSelected(l))}>
                    <td className="sub">{fmtTime(l.created_at)}</td>
                    <td>{l.virtual_key ? teamOf[l.virtual_key] ?? 'Unknown key' : 'No valid key'}</td>
                    <td>
                      <code>{l.requested_model || '–'}</code>{' '}
                      {isTrue(l.stream) && <span className="tag stream">stream</span>}
                    </td>
                    <td>
                      {l.resolved_model ? <code>{l.resolved_model}</code> : <span className="sub">–</span>}{' '}
                      {isTrue(l.fallback) && <span className="tag fallback">fallback</span>}
                    </td>
                    <td><OutcomeBadge log={l} /></td>
                    <td className="num">{fmtInt(l.prompt_tokens + l.completion_tokens)}</td>
                    <td className="num">{fmtUsd(Number(l.cost_usd))}</td>
                    <td className="num">{fmtMs(l.latency_ms)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            {!rows.length && (
              <p className="empty">
                {logs.data?.length ? 'No requests match this filter.' : 'No traffic yet. Send one from the Playground.'}
              </p>
            )}
          </div>
        </div>
      </div>
      {selected && <RequestDrawer log={selected} team={selected.virtual_key ? teamOf[selected.virtual_key] : undefined}
        onClose={() => setSelected(null)} />}
    </>
  )
}

/** Splits a stored route reason into readable steps and signals. */
function parseReason(reason: string | null): { steps: string[]; signals: string[] } {
  if (!reason) return { steps: [], signals: [] }
  const steps: string[] = []
  const signals: string[] = []
  for (const part of reason.split('; ')) {
    const dash = part.indexOf(' - ')
    if (dash > 0 && /score/.test(part)) {
      steps.push(part.slice(0, dash))
      signals.push(...part.slice(dash + 3).split(', '))
    } else steps.push(part)
  }
  return { steps, signals }
}

function RequestDrawer({ log, team, onClose }: { log: LogEntry; team?: string; onClose: () => void }) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && onClose()
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [onClose])
  const { steps, signals } = parseReason(log.route_reason)
  const o = OUTCOME_BY_ID[outcomeOf(log)]
  const gatewayMs = log.latency_ms != null && log.upstream_ms != null ? log.latency_ms - log.upstream_ms : null

  return (
    <>
      <div className="drawer-scrim" onClick={onClose} />
      <aside className="drawer" role="dialog" aria-modal="true" aria-labelledby="drawer-title">
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'start', gap: 12 }}>
          <div>
            <h2 id="drawer-title">{statusLabel(log.status)}</h2>
            <p className="sub" style={{ margin: '4px 0 0' }}>
              {new Date(log.created_at).toLocaleString()} <code>{log.request_id}</code>
            </p>
          </div>
          <button className="btn sm" onClick={onClose} aria-label="Close" autoFocus><X size={16} /></button>
        </div>

        <dl className="kv">
          <dt>Team</dt>
          <dd>{team ?? 'No valid key'}</dd>
          <dt>Asked for</dt>
          <dd><code>{log.requested_model || '–'}</code>{isTrue(log.stream) ? ', streaming' : ''}</dd>
          <dt>Served by</dt>
          <dd>
            <span className="badge" style={{ ['--c' as string]: o.color }}>
              {log.resolved_provider ? `${log.resolved_provider} / ${log.resolved_model}` : o.label}
            </span>
            {isTrue(log.fallback) && <> <span className="tag fallback">fallback</span></>}
          </dd>
          <dt>Cache</dt>
          <dd>{log.cache === 'hit' ? 'Hit, not billed' : log.cache === 'miss' ? 'Miss, response stored' : 'Not used'}</dd>
          <dt>Tokens</dt>
          <dd>{fmtInt(log.prompt_tokens)} in, {fmtInt(log.completion_tokens)} out</dd>
          <dt>Cost</dt>
          <dd>{fmtUsd(Number(log.cost_usd))}</dd>
          <dt>Latency</dt>
          <dd>
            {fmtMs(log.latency_ms)} total
            {log.upstream_ms != null && <>, {fmtMs(log.upstream_ms)} at the provider, {fmtMs(gatewayMs)} in Prism</>}
          </dd>
          <dt>Retries</dt>
          <dd>{log.retries}</dd>
          {log.error && (
            <>
              <dt>Error</dt>
              <dd style={{ color: 'var(--bad)' }}>{log.error}</dd>
            </>
          )}
        </dl>

        {(steps.length > 0 || signals.length > 0) && (
          <section>
            <h3 style={{ fontSize: 'var(--t-md)', margin: '0 0 8px' }}>How it was routed</h3>
            <ul className="signals">
              {steps.map((s) => <li key={s}>{s}</li>)}
            </ul>
            {signals.length > 0 && (
              <>
                <p className="sub" style={{ margin: '14px 0 6px' }}>Signals that decided the tier</p>
                <ul className="signals">
                  {signals.map((s) => <li key={s}>{s}</li>)}
                </ul>
              </>
            )}
          </section>
        )}
      </aside>
    </>
  )
}
