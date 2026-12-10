import type { ReactNode } from 'react'
import { AlertCircle, Info } from 'lucide-react'
import type { LogEntry } from '../lib/api'
import { OUTCOME_BY_ID, outcomeOf, statusLabel } from '../lib/outcomes'
import { fmtUsd } from '../lib/hooks'

export function PageHead({ title, intro, actions }: { title: string; intro?: ReactNode; actions?: ReactNode }) {
  return (
    <header className="page-head">
      <div>
        <h1>{title}</h1>
        {intro && <p>{intro}</p>}
      </div>
      {actions && <div className="toolbar">{actions}</div>}
    </header>
  )
}

export function Notice({ children, tone = 'error' }: { children: ReactNode; tone?: 'error' | 'info' }) {
  const Icon = tone === 'error' ? AlertCircle : Info
  return (
    <div className={`notice${tone === 'info' ? ' info' : ''}`} role={tone === 'error' ? 'alert' : 'status'}>
      <Icon size={18} aria-hidden style={{ flex: 'none', marginTop: 1 }} />
      <div>{children}</div>
    </div>
  )
}

/** Status of a logged request, coloured by where it ended up. */
export function OutcomeBadge({ log }: { log: LogEntry }) {
  const o = OUTCOME_BY_ID[outcomeOf(log)]
  return (
    <span className="badge" style={{ ['--c' as string]: o.color }}>
      {statusLabel(log.status)}
    </span>
  )
}

export function BudgetMeter({ spent, budget }: { spent: number; budget: number }) {
  const pct = budget > 0 ? Math.min(100, (spent / budget) * 100) : 100
  const over = spent >= budget
  return (
    <div className={`meter${over ? ' over' : ''}`}>
      <div className="meter-text">
        {fmtUsd(spent)} of {fmtUsd(budget)}
        {over && <b style={{ color: 'var(--bad)' }}>, used up</b>}
      </div>
      <div className="meter-track" role="meter" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(pct)}
        aria-label="Budget used">
        <div className="meter-fill" style={{ width: `${Math.max(pct, spent > 0 ? 2 : 0)}%` }} />
      </div>
    </div>
  )
}
