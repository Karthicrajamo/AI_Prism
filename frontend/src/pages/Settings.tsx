import { useState } from 'react'
import { api, getAdminToken, setAdminToken } from '../lib/api'
import { Notice, PageHead } from '../components/ui'

export function Settings() {
  const [token, setToken] = useState(getAdminToken())
  const [result, setResult] = useState<{ ok: boolean; text: string } | null>(null)

  async function save() {
    setAdminToken(token.trim())
    try {
      const keys = await api.keys()
      setResult({ ok: true, text: `Saved. Prism accepted the token and returned ${keys.length} teams.` })
    } catch (e) {
      setResult({ ok: false, text: e instanceof Error ? e.message : String(e) })
    }
  }

  return (
    <>
      <PageHead title="Settings" intro="The console reads usage, logs and cache data with the gateway's admin token." />
      <section className="panel stack" style={{ maxWidth: 560 }}>
        <label className="field">
          <span>Admin token</span>
          <input className="input" type="password" value={token} onChange={(e) => setToken(e.target.value)}
            autoComplete="off" />
        </label>
        <p className="sub" style={{ margin: 0 }}>
          The demo token is <code>prism-admin-demo</code>. Set <code>PRISM_ADMIN_TOKEN</code> on the gateway to change it.
          The token is kept in this browser only.
        </p>
        <div><button className="btn primary" onClick={save}>Save token</button></div>
        {result && <Notice tone={result.ok ? 'info' : 'error'}>{result.text}</Notice>}
      </section>
    </>
  )
}
