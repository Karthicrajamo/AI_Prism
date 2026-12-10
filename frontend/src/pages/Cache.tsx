import { useMemo } from 'react'
import { api } from '../lib/api'
import { fmtInt, fmtPct, fmtTime, usePoll } from '../lib/hooks'
import { isTrue } from '../lib/outcomes'
import { Notice, PageHead } from '../components/ui'

export function Cache() {
  const cache = usePoll(() => api.cache(), 3000)
  const keys = usePoll(() => api.keys(), 10000)
  const logs = usePoll(() => api.logs(300), 3000)

  const teams = useMemo(() => Object.fromEntries((keys.data ?? []).map((k) => [k.virtual_key, k])), [keys.data])
  const recentHits = (logs.data ?? []).filter((l) => l.cache === 'hit').slice(0, 12)
  const c = cache.data

  return (
    <>
      <PageHead title="Cache"
        intro="Repeated and reworded questions are answered from each team's own cache, at no cost. Teams never see each other's entries." />
      <div className="stack">
        {cache.error && <Notice>{cache.error}</Notice>}
        <section className="grid-hero">
          <div className="panel">
            <div className="panel-head">
              <h2>Hit rate by team</h2>
              <span className="sub">Since the gateway started logging</span>
            </div>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr><th>Team</th><th>Hit rate</th><th className="num">Hits</th><th className="num">Misses</th><th className="num">Stored answers</th></tr>
                </thead>
                <tbody>
                  {(keys.data ?? []).map((k) => {
                    const row = c?.per_key.find((p) => p.virtual_key === k.virtual_key)
                    const enabled = isTrue(k.cache_enabled)
                    return (
                      <tr key={k.virtual_key}>
                        <td><span className="team">{k.team}</span></td>
                        <td style={{ minWidth: 180 }}>
                          {enabled ? (
                            <div className="meter">
                              <div className="meter-text">{fmtPct(row?.hit_rate ?? 0)}</div>
                              <div className="meter-track">
                                <div className="meter-fill" style={{ width: `${(row?.hit_rate ?? 0) * 100}%`, background: 'var(--ray-cache)' }} />
                              </div>
                            </div>
                          ) : (
                            <span className="sub">Cache off for this team</span>
                          )}
                        </td>
                        <td className="num">{fmtInt(row?.hits ?? 0)}</td>
                        <td className="num">{fmtInt(row?.misses ?? 0)}</td>
                        <td className="num">{fmtInt(row?.entries ?? 0)}</td>
                      </tr>
                    )
                  })}
                </tbody>
              </table>
            </div>
          </div>
          <div className="panel stats">
            <div className="stat"><span className="k">Hit rate</span><span className="v">{c ? fmtPct(c.hit_rate) : '–'}</span></div>
            <div className="stat"><span className="k">Hits</span><span className="v">{c ? fmtInt(c.hits) : '–'}</span></div>
            <div className="stat"><span className="k">Misses</span><span className="v">{c ? fmtInt(c.misses) : '–'}</span></div>
            <div className="stat"><span className="k">Embedding model</span><span className="v" style={{ fontSize: 'var(--t-base)' }}><code>{c?.embedder ?? '–'}</code></span></div>
          </div>
        </section>

        <section className="panel">
          <div className="panel-head">
            <h2>Recent cache hits</h2>
            <span className="sub">Similarity is how close the new question was to a stored one</span>
          </div>
          {recentHits.length === 0 ? (
            <p className="empty">No hits yet. In the Playground, send the "Cache: original" sample, then "Cache: paraphrase".</p>
          ) : (
            <div className="table-wrap">
              <table>
                <thead><tr><th>Time</th><th>Team</th><th>Match</th></tr></thead>
                <tbody>
                  {recentHits.map((l) => (
                    <tr key={l.request_id}>
                      <td className="sub">{fmtTime(l.created_at)}</td>
                      <td>{l.virtual_key ? teams[l.virtual_key]?.team : '–'}</td>
                      <td>{(l.route_reason ?? '').replace(/^.*cache hit \(/, '').replace(/\)$/, '')}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      </div>
    </>
  )
}
