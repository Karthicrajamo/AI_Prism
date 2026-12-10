import { useEffect, useMemo, useRef, useState } from 'react'
import { Send, Square } from 'lucide-react'
import { api, sendChat, type ChatResult, type RouteDecision } from '../lib/api'
import { fmtMs, fmtUsd, useDebounced, usePoll } from '../lib/hooks'
import { Notice, PageHead } from '../components/ui'

const SAMPLES: { label: string; prompt: string }[] = [
  { label: 'Hard: proof', prompt: 'Prove that the square root of 2 is irrational.' },
  {
    label: 'Long but easy',
    prompt:
      'Here is our on-call roster for the next two weeks: Monday - Priya, Tuesday - Chen, Wednesday - Amara, ' +
      'Thursday - Diego, Friday - Fatima, Saturday - Lucas, Sunday - Mei. Who is on call this Thursday?',
  },
  { label: 'Cache: original', prompt: 'How do I reset my password on the dashboard?' },
  { label: 'Cache: paraphrase', prompt: 'What are the steps to reset my dashboard password?' },
  { label: 'Cache: near miss', prompt: 'How do I reset my two-factor authentication on the dashboard?' },
  { label: 'Design question', prompt: 'Design a rate limiter for a multi-tenant API and explain the trade-offs.' },
]

interface Run extends ChatResult {
  prompt: string
  model: string
  team: string
}

export function Playground() {
  const keys = usePoll(() => api.keys(), 10000)
  const [keyId, setKeyId] = useState('')
  const [model, setModel] = useState('')
  const [stream, setStream] = useState(true)
  const [prompt, setPrompt] = useState(SAMPLES[0].prompt)
  const [busy, setBusy] = useState(false)
  const [live, setLive] = useState<Partial<Run> | null>(null)
  const [history, setHistory] = useState<Run[]>([])
  const [failure, setFailure] = useState<string | null>(null)
  const abort = useRef<AbortController | null>(null)

  // pick a sensible default key once keys load: the first one that may use "auto"
  useEffect(() => {
    if (keyId || !keys.data?.length) return
    const k = keys.data.find((x) => x.model_allowlist.includes('auto')) ?? keys.data[0]
    setKeyId(k.virtual_key)
  }, [keys.data, keyId])

  const key = useMemo(() => keys.data?.find((k) => k.virtual_key === keyId), [keys.data, keyId])
  useEffect(() => {
    if (key && !key.model_allowlist.includes(model)) {
      setModel(key.model_allowlist.includes('auto') ? 'auto' : key.model_allowlist[0])
    }
  }, [key, model])

  // live router preview for "auto"
  const debounced = useDebounced(prompt, 300)
  const [preview, setPreview] = useState<RouteDecision | null>(null)
  useEffect(() => {
    if (model !== 'auto' || !debounced.trim()) {
      setPreview(null)
      return
    }
    let alive = true
    api.route(debounced).then((d) => alive && setPreview(d)).catch(() => alive && setPreview(null))
    return () => {
      alive = false
    }
  }, [debounced, model])

  async function send() {
    if (!key || !prompt.trim()) return
    setBusy(true)
    setFailure(null)
    abort.current = new AbortController()
    setLive({ prompt, model, team: key.team, text: '' })
    try {
      const r = await sendChat({
        virtualKey: key.virtual_key,
        model,
        prompt,
        stream,
        signal: abort.current.signal,
        onHeaders: (h) => setLive((l) => ({ ...l, ...h })),
        onDelta: (text) => setLive((l) => ({ ...l, text })),
      })
      const run: Run = { ...r, prompt, model, team: key.team }
      setLive(run)
      setHistory((h) => [run, ...h].slice(0, 8))
    } catch (e) {
      if ((e as Error).name !== 'AbortError') setFailure('Prism did not answer. Check that the gateway is running on port 8080.')
    } finally {
      setBusy(false)
    }
  }

  const r = live
  return (
    <>
      <PageHead title="Playground"
        intro="Send a real request through the gateway as any team and see which model served it, what it cost, and whether the cache answered." />
      <div className="play">
        <section className="panel stack" aria-label="Request">
          <label className="field">
            <span>Team</span>
            <select className="input" value={keyId} onChange={(e) => setKeyId(e.target.value)}>
              {(keys.data ?? []).map((k) => (
                <option key={k.virtual_key} value={k.virtual_key}>{k.team}</option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>Model</span>
            <select className="input" value={model} onChange={(e) => setModel(e.target.value)}>
              {(key?.model_allowlist ?? []).map((m) => <option key={m} value={m}>{m}</option>)}
            </select>
          </label>
          <label className="field">
            <span>Prompt</span>
            <textarea className="input" rows={6} value={prompt} onChange={(e) => setPrompt(e.target.value)}
              onKeyDown={(e) => (e.metaKey || e.ctrlKey) && e.key === 'Enter' && send()} />
          </label>
          <div className="samples" aria-label="Sample prompts">
            {SAMPLES.map((s) => (
              <button key={s.label} className="sample" onClick={() => setPrompt(s.prompt)}>{s.label}</button>
            ))}
          </div>
          {preview && (
            <div className="route-preview" aria-live="polite">
              Auto will send this to <b style={{ color: preview.tier === 'smart' ? 'var(--ray-smart)' : 'var(--ray-fast)' }}>
                {preview.tier}</b> (difficulty score {preview.score.toFixed(1)}, smart from 2.0).
            </div>
          )}
          <div className="toolbar">
            <label className="toggle">
              <input type="checkbox" checked={stream} onChange={(e) => setStream(e.target.checked)} />
              Stream tokens
            </label>
            <span style={{ flex: 1 }} />
            {busy ? (
              <button className="btn" onClick={() => abort.current?.abort()}><Square size={14} /> Stop</button>
            ) : (
              <button className="btn primary" onClick={send} disabled={!key || !prompt.trim()}>
                <Send size={15} /> Send request
              </button>
            )}
          </div>
          {keys.error && <Notice>{keys.error}</Notice>}
        </section>

        <section className="panel" aria-label="Response" aria-live="polite">
          {!r && <p className="empty">Pick a sample or write a prompt, then send it.</p>}
          {r && (
            <>
              <div className="metrics">
                {r.status !== undefined && <span className="chip"><b>{r.status}</b></span>}
                {r.provider && <span className="chip">Served by <b>{r.provider}</b></span>}
                {r.cache && <span className="chip" style={r.cache === 'hit' ? { color: 'var(--ray-cache)' } : undefined}>
                  Cache <b>{r.cache}</b></span>}
                {r.fallback && <span className="chip" style={{ color: 'var(--ray-fallback-deep)' }}><b>Fallback used</b></span>}
                {r.costUsd != null && <span className="chip">Cost <b>{fmtUsd(Number(r.costUsd))}</b></span>}
                {r.ttftMs != null && <span className="chip">First token <b>{fmtMs(r.ttftMs)}</b></span>}
                {r.totalMs != null && <span className="chip">Total <b>{fmtMs(r.totalMs)}</b></span>}
                {r.completionTokens != null && (
                  <span className="chip">Tokens <b>{r.promptTokens ?? 0} in, {r.completionTokens} out</b></span>
                )}
              </div>
              {r.errorMessage ? (
                <Notice><b>{r.errorType ?? 'Error'}.</b> {r.errorMessage}</Notice>
              ) : (
                <div className="output">
                  {r.text}
                  {busy && <span className="caret" aria-hidden />}
                </div>
              )}
            </>
          )}
          {failure && <Notice>{failure}</Notice>}

          {history.length > 1 && (
            <div style={{ marginTop: 24 }}>
              <h2 className="panel-title">Earlier in this session</h2>
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr><th>Prompt</th><th>Team</th><th>Served by</th><th>Cache</th><th className="num">Cost</th><th className="num">Total</th></tr>
                  </thead>
                  <tbody>
                    {history.slice(1).map((h, i) => (
                      <tr key={i}>
                        <td style={{ maxWidth: 260, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{h.prompt}</td>
                        <td>{h.team}</td>
                        <td>{h.provider ?? '–'}</td>
                        <td>{h.cache ?? '–'}</td>
                        <td className="num">{h.costUsd != null ? fmtUsd(Number(h.costUsd)) : '–'}</td>
                        <td className="num">{fmtMs(h.totalMs)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </section>
      </div>
    </>
  )
}
