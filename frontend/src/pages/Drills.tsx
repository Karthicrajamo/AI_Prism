import { useCallback, useEffect, useState } from 'react'
import { Play } from 'lucide-react'
import { api, getMockConfig, sendChat, setMockConfig, type MockConfig } from '../lib/api'
import { fmtMs, fmtPct, fmtTime, usePoll } from '../lib/hooks'
import { Notice, PageHead } from '../components/ui'

type Preset = 'healthy' | 'down' | 'slow' | 'flaky' | 'limited'

const PRESETS: { id: Preset; label: string; cfg: MockConfig; expect: string }[] = [
  { id: 'healthy', label: 'Healthy', cfg: { mode: 'ok', fail_rate: 0, latency_ms: 0 }, expect: 'Answers normally' },
  { id: 'down', label: 'Down', cfg: { mode: 'down', fail_rate: 0, latency_ms: 0 }, expect: 'Every call returns 503' },
  { id: 'slow', label: 'Slow, 3 s', cfg: { mode: 'ok', fail_rate: 0, latency_ms: 3000 }, expect: 'Prism times out after 2.5 s' },
  { id: 'flaky', label: 'Flaky, 30%', cfg: { mode: 'ok', fail_rate: 0.3, latency_ms: 0 }, expect: '3 in 10 calls return 500' },
  { id: 'limited', label: 'Rate limited', cfg: { mode: 'rate_limited', fail_rate: 0, latency_ms: 0 }, expect: 'Every call returns 429' },
]

function presetOf(c?: MockConfig): Preset | null {
  if (!c) return null
  if (c.mode === 'down') return 'down'
  if (c.mode === 'rate_limited') return 'limited'
  if (Number(c.latency_ms) >= 2500) return 'slow'
  if (Number(c.fail_rate) > 0) return 'flaky'
  return 'healthy'
}

interface Probe {
  at: string
  provider: string | null
  fallback: boolean
  status: number
  ms: number
  note?: string
}

const PROVIDERS = ['alpha', 'beta'] as const

export function Drills() {
  const [configs, setConfigs] = useState<Record<string, MockConfig | undefined>>({})
  const [unreachable, setUnreachable] = useState(false)
  const [probes, setProbes] = useState<Probe[]>([])
  const [probing, setProbing] = useState(false)
  const health = usePoll(() => api.health(), 2000)
  const keys = usePoll(() => api.keys(), 10000)
  const probeKey = keys.data?.find((k) => k.model_allowlist.includes('fast') && k.rpm >= 100) ?? keys.data?.[0]

  const load = useCallback(async () => {
    try {
      const entries = await Promise.all(PROVIDERS.map(async (p) => [p, await getMockConfig(p)] as const))
      setConfigs(Object.fromEntries(entries))
      setUnreachable(false)
    } catch {
      setUnreachable(true)
    }
  }, [])
  useEffect(() => {
    load()
  }, [load])

  async function apply(provider: string, cfg: MockConfig) {
    try {
      const next = await setMockConfig(provider, cfg)
      setConfigs((c) => ({ ...c, [provider]: next }))
    } catch {
      setUnreachable(true)
    }
  }

  async function probe() {
    if (!probeKey) return
    setProbing(true)
    try {
      const r = await sendChat({ virtualKey: probeKey.virtual_key, model: 'fast', stream: false,
        prompt: `Failover probe ${Math.random().toString(36).slice(2, 8)}: what is a circuit breaker?` })
      setProbes((p) => [{ at: new Date().toISOString(), provider: r.provider, fallback: r.fallback, status: r.status,
        ms: r.totalMs, note: r.errorMessage }, ...p].slice(0, 10))
    } finally {
      setProbing(false)
    }
  }

  return (
    <>
      <PageHead title="Failover drills"
        intro="Break a provider on purpose, then send a request and watch Prism route around it."
        actions={
          <button className="btn primary" onClick={probe} disabled={probing || !probeKey || unreachable}>
            <Play size={15} /> {probing ? 'Sending…' : 'Send test request'}
          </button>
        } />
      <div className="stack">
        {unreachable && (
          <Notice tone="info">
            Drills talk to the mock providers on ports 9001 and 9002 through the development server. Start them with{' '}
            <code>java -jar target/prism-gateway.jar mock --port 9001 --name alpha</code> (and <code>beta</code> on 9002), then
            open the console with <code>npm run dev</code>.
          </Notice>
        )}
        <section className="grid-2">
          {PROVIDERS.map((p) => {
            const cfg = configs[p]
            const current = presetOf(cfg)
            const h = health.data?.find((x) => x.provider === p)
            const role = p === 'alpha' ? 'Primary for fast and smart' : 'Fallback for fast and smart'
            return (
              <div key={p} className="panel provider-card">
                <div className="panel-head" style={{ marginBottom: 0 }}>
                  <div className="provider-state">
                    <span className={`dot ${!h || h.requests === 0 ? '' : h.healthy ? 'ok' : 'bad'}`} />
                    {p}
                  </div>
                  <span className="sub">{role}</span>
                </div>
                <div className="drill-buttons" role="group" aria-label={`Set ${p} state`}>
                  {PRESETS.map((pr) => (
                    <button key={pr.id} className="btn sm" aria-pressed={current === pr.id} disabled={unreachable}
                      onClick={() => apply(p, pr.cfg)} title={pr.expect}>
                      {pr.label}
                    </button>
                  ))}
                </div>
                <p className="sub" style={{ margin: 0 }}>
                  {current ? PRESETS.find((x) => x.id === current)!.expect : 'State unknown'}.{' '}
                  {h && h.requests > 0 && <>Last minute: {h.requests} calls, {fmtPct(h.error_rate)} errors, p95 {fmtMs(h.p95_latency_ms)}.</>}
                </p>
              </div>
            )
          })}
        </section>

        <section className="panel">
          <div className="panel-head">
            <h2>Test requests</h2>
            <span className="sub">{probeKey ? `Sent as ${probeKey.team}, model fast` : ''}</span>
          </div>
          {probes.length === 0 ? (
            <p className="empty">Set alpha to Down, then send a test request. It should be served by beta.</p>
          ) : (
            <div className="timeline">
              {probes.map((r) => (
                <div key={r.at} className="timeline-row">
                  <span className="sub">{fmtTime(r.at)}</span>
                  <span>
                    {r.status === 200 ? (
                      <>Served by <b>{r.provider}</b>{' '}
                        {r.fallback ? <span className="tag fallback">fallback</span> : <span className="tag">primary</span>}</>
                    ) : (
                      <span style={{ color: 'var(--bad)' }}>{r.status}: {r.note}</span>
                    )}
                  </span>
                  <span className="sub">{fmtMs(r.ms)}</span>
                </div>
              ))}
            </div>
          )}
        </section>
      </div>
    </>
  )
}
