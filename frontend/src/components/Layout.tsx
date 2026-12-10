import { NavLink, Outlet } from 'react-router-dom'
import { Activity, Database, FlaskConical, LayoutDashboard, ListTree, Settings, Zap } from 'lucide-react'
import { api } from '../lib/api'
import { usePoll } from '../lib/hooks'

const LINKS = [
  { to: '/', label: 'Overview', icon: LayoutDashboard, end: true },
  { to: '/requests', label: 'Requests', icon: ListTree },
  { to: '/playground', label: 'Playground', icon: FlaskConical },
  { to: '/cache', label: 'Cache', icon: Database },
  { to: '/drills', label: 'Failover drills', icon: Zap },
  { to: '/settings', label: 'Settings', icon: Settings },
]

export function PrismMark({ size = 22 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 32 32" aria-hidden>
      <path d="M2 16h9" stroke="var(--ink)" strokeWidth="2.4" strokeLinecap="round" />
      <path d="M21 14.5 30 7" stroke="var(--ray-fast)" strokeWidth="2.4" strokeLinecap="round" />
      <path d="M21 16h9" stroke="var(--ray-smart)" strokeWidth="2.4" strokeLinecap="round" />
      <path d="M21 17.5l9 7.5" stroke="var(--ray-cache)" strokeWidth="2.4" strokeLinecap="round" />
      <path d="M16 6 23 26H9z" fill="#fff" stroke="var(--ink)" strokeWidth="2" strokeLinejoin="round" />
    </svg>
  )
}

export function Layout() {
  const { data, error } = usePoll(() => api.health(), 5000)
  const connected = !!data && !error
  return (
    <div className="shell">
      <nav className="nav" aria-label="Main">
        <div className="brand">
          <PrismMark />
          Prism
        </div>
        {LINKS.map(({ to, label, icon: Icon, end }) => (
          <NavLink key={to} to={to} end={end}>
            <Icon size={17} aria-hidden />
            {label}
          </NavLink>
        ))}
        <div className="spacer" />
        <div className="conn" title={error ?? 'Connected to the gateway'}>
          <span className={`dot ${connected ? 'ok' : error ? 'bad' : ''}`} />
          {connected ? 'Gateway connected' : error ? 'Gateway unreachable' : 'Connecting…'}
          <Activity size={14} aria-hidden style={{ marginLeft: 'auto', opacity: 0.5 }} />
        </div>
      </nav>
      <main className="main" id="main">
        <Outlet />
      </main>
    </div>
  )
}
