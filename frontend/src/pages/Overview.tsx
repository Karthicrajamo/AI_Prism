import { useMemo } from 'react'
import { Bar, BarChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts'
import { api } from '../lib/api'
import { fmtInt, fmtMs, fmtPct, fmtUsd, percentile, usePoll } from '../lib/hooks'
import { OUTCOMES, outcomeOf, isTrue } from '../lib/outcomes'
import { PrismFlow } from '../components/PrismFlow'
import { BudgetMeter, Notice, PageHead } from '../components/ui'

const WINDOW = 250

export function Overview() {
  const logs = usePoll(() => api.logs(WINDOW), 2000)
  const keys = usePoll(() => api.keys(), 4000)
  const cache = usePoll(() => api.cache(), 4000)
  const health = usePoll(() => api.health(), 4000)
  const recent = logs.data ?? []

  const s = useMemo(() => {
    const served = recent.filter((l) => l.status === 'ok' || l.status === 'cache_hit')
    const lat = recent.filter((l) => l.status === 'ok' && l.latency_ms != null).map((l) => l.latency_ms as number)
    return {
      served: served.length,
      rejected: recent.filter((l) => l.status.startsWith('rejected')).length,
      fallbacks: recent.filter((l) => isTrue(l.fallback)).length,
      p50: percentile(lat, 0.5),
      p95: percentile(lat, 0.95),
    }
  }, [recent])

  const monthSpend = (keys.data ?? []).reduce((a, k) => a + Number(k.cost_usd), 0)
  const monthRequests = (keys.data ?? []).reduce((a, k) => a + Number(k.requests), 0)

  // per-minute traffic, last 30 minutes, stacked by destination
  const traffic = useMemo(() => {
    const now = Date.now()
    const buckets = Array.from({ length: 30 }, (_, i) => {
      const t = new Date(now - (29 - i) * 60_000)
      const row: Record<string, number | string> = {
        minute: t.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
      }
      OUTCOMES.forEach((o) => (row[o.id] = 0))
      return row
    })
    for (const l of recent) {
      const ago = Math.floor((now - new Date(l.created_at).getTime()) / 60_000)
      if (ago < 0 || ago > 29) continue
      const row = buckets[29 - ago]
      row[outcomeOf(l)] = (row[outcomeOf(l)] as number) + 1
    }
    return buckets
  }, [recent])

  const error = logs.error ?? keys.error

  return (
    <>
      <PageHead title="Overview" intro="Where traffic is going right now, what it costs, and whether providers are healthy." />
      <div className="stack">
        {error && <Notice>{error}</Notice>}

        <section className="grid-hero">
          <div className="panel prism-panel">
            <div className="panel-head">
              <h2>Where requests went</h2>
              <span className="sub">Updates every 2 seconds</span>
            </div>
            <div className="prism-scroll">
              <PrismFlow logs={recent}
                beamLabel={recent.length < WINDOW ? `All ${fmtInt(recent.length)} requests so far` : `Latest ${WINDOW} requests`} />
            </div>
          </div>

          <div className="panel stats" aria-label="Key figures">
            <div className="stat">
              <span className="k">Requests this month</span>
              <span className="v">{fmtInt(monthRequests)}</span>
            </div>
            <div className="stat">
              <span className="k">Spend this month</span>
              <span className="v">{fmtUsd(monthSpend)}</span>
            </div>
            <div className="stat">
              <span className="k">Cache hit rate</span>
              <span className="v">
                {cache.data ? fmtPct(cache.data.hit_rate) : '–'}
                {cache.data && <small>{fmtInt(cache.data.hits)} hits</small>}
              </span>
            </div>
            <div className="stat">
              <span className="k">Latency p50 / p95</span>
              <span className="v">
                {fmtMs(s.p50)}
                <small>{fmtMs(s.p95)}</small>
              </span>
            </div>
            <div className="stat">
              <span className="k">Failovers</span>
              <span className="v">
                {fmtInt(s.fallbacks)}
                <small>of {fmtInt(s.served)} served</small>
              </span>
            </div>
            <div className="stat">
              <span className="k">Rejected</span>
              <span className="v">{fmtInt(s.rejected)}</span>
            </div>
          </div>
        </section>

        <section className="panel">
          <div className="panel-head">
            <h2>Traffic, last 30 minutes</h2>
            <span className="sub">Requests per minute, coloured by destination</span>
          </div>
          <div style={{ height: 220 }}>
            <ResponsiveContainer width="100%" height="100%">
              <BarChart data={traffic} barCategoryGap={3} margin={{ top: 4, right: 4, bottom: 0, left: -18 }}>
                <CartesianGrid vertical={false} stroke="var(--line-soft)" />
                <XAxis dataKey="minute" tickLine={false} axisLine={{ stroke: 'var(--line)' }} minTickGap={36}
                  tick={{ fontSize: 12, fill: 'var(--ink-3)' }} />
                <YAxis allowDecimals={false} tickLine={false} axisLine={false} tick={{ fontSize: 12, fill: 'var(--ink-3)' }} />
                <Tooltip cursor={{ fill: 'var(--sunk)' }}
                  contentStyle={{ borderRadius: 8, border: '1px solid var(--line)', fontSize: 13 }} />
                {OUTCOMES.map((o) => (
                  <Bar key={o.id} dataKey={o.id} name={o.label} stackId="t" fill={o.color} isAnimationActive={false} />
                ))}
              </BarChart>
            </ResponsiveContainer>
          </div>
        </section>

        <section className="grid-2">
          <div className="panel">
            <div className="panel-head">
              <h2>Teams</h2>
              <span className="sub">This month</span>
            </div>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Team</th>
                    <th className="num">Requests</th>
                    <th className="num">Rejected</th>
                    <th>Budget</th>
                  </tr>
                </thead>
                <tbody>
                  {(keys.data ?? []).map((k) => (
                    <tr key={k.virtual_key}>
                      <td>
                        <span className="team">{k.team}</span>
                        <span className="sub" style={{ display: 'block' }}>
                          {k.model_allowlist.join(', ')}, up to {k.rpm} per minute
                        </span>
                      </td>
                      <td className="num">{fmtInt(k.requests)}</td>
                      <td className="num">{fmtInt(k.rejected)}</td>
                      <td>
                        <BudgetMeter spent={Number(k.cost_usd)} budget={Number(k.monthly_budget_usd)} />
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <div className="panel">
            <div className="panel-head">
              <h2>Providers</h2>
              <span className="sub">Last 60 seconds</span>
            </div>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Provider</th>
                    <th className="num">Calls</th>
                    <th className="num">Errors</th>
                    <th className="num">p95</th>
                  </tr>
                </thead>
                <tbody>
                  {(health.data ?? []).map((p) => (
                    <tr key={p.provider}>
                      <td>
                        <span className="badge" style={{
                          ['--c' as string]: p.requests === 0 ? 'var(--ink-3)' : p.healthy ? 'var(--ok)' : 'var(--bad)',
                        }}>
                          <b>{p.provider}</b>
                          <span className="sub">{p.requests === 0 ? 'idle' : p.healthy ? 'healthy' : 'degraded'}</span>
                        </span>
                      </td>
                      <td className="num">{fmtInt(p.requests)}</td>
                      <td className="num">{fmtPct(p.error_rate)}</td>
                      <td className="num">{fmtMs(p.p95_latency_ms)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </section>
      </div>
    </>
  )
}
