import { useEffect, useMemo, useRef, useState } from 'react'
import type { LogEntry } from '../lib/api'
import { OUTCOMES, outcomeOf, type Outcome } from '../lib/outcomes'
import { fmtInt, usePrefersReducedMotion } from '../lib/hooks'


/**
 * The prism: recent traffic enters from the left as one beam and refracts into one ray per
 * destination. Ray thickness is that destination's share. A pulse travels a ray only when a
 * new request lands there, so motion always means "something just happened".
 */

const W = 760
const H = 380
const BEAM_Y = H / 2
const APEX_X = 300
const PRISM = { left: 262, right: 338, top: BEAM_Y - 62, bottom: BEAM_Y + 62 }
const RAY_START_X = 322
const END_X = 560
const ROW_TOP = 34
const ROW_GAP = (H - ROW_TOP * 2) / (OUTCOMES.length - 1)
const MAX_RAY = 26

interface Pulse {
  id: string
  outcome: Outcome
}

function rayPath(i: number): string {
  const y0 = BEAM_Y + (i - (OUTCOMES.length - 1) / 2) * 7
  const y1 = ROW_TOP + i * ROW_GAP
  const c1 = RAY_START_X + 110
  const c2 = END_X - 120
  return `M ${RAY_START_X} ${y0} C ${c1} ${y0}, ${c2} ${y1}, ${END_X} ${y1}`
}

export function PrismFlow({ logs, beamLabel }: { logs: LogEntry[]; beamLabel: string }) {
  const reduced = usePrefersReducedMotion()
  const counts = useMemo(() => {
    const c = Object.fromEntries(OUTCOMES.map((o) => [o.id, 0])) as Record<Outcome, number>
    for (const l of logs) c[outcomeOf(l)]++
    return c
  }, [logs])
  const total = logs.length

  // New requests since the last poll become pulses on their ray.
  const seen = useRef<Set<string> | null>(null)
  const [pulses, setPulses] = useState<Pulse[]>([])
  useEffect(() => {
    if (seen.current === null) {
      seen.current = new Set(logs.map((l) => l.request_id)) // first load: no burst of old traffic
      return
    }
    const fresh = logs.filter((l) => !seen.current!.has(l.request_id))
    fresh.forEach((l) => seen.current!.add(l.request_id))
    if (!fresh.length || reduced) return
    const batch = fresh.slice(0, 24).map((l) => ({ id: l.request_id, outcome: outcomeOf(l) }))
    setPulses((p) => [...p, ...batch])
    // not cleared on re-render: each batch removes itself once its animation is over
    window.setTimeout(() => setPulses((p) => p.filter((x) => !batch.includes(x))), 1600)
  }, [logs, reduced])

  const beamWidth = total ? Math.min(MAX_RAY + 6, 6 + Math.log2(total + 1) * 3.2) : 2

  return (
    <svg className="prism-svg" viewBox={`0 0 ${W} ${H}`} role="img"
      aria-label={`Where the last ${total} requests went: ` +
        OUTCOMES.map((o) => `${o.label} ${counts[o.id]}`).join(', ')}>
      <defs>
        <linearGradient id="glass" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0" stopColor="#ffffff" />
          <stop offset="1" stopColor="#dfe5ee" />
        </linearGradient>
        {OUTCOMES.map((o, i) => (
          <path key={o.id} id={`ray-${o.id}`} d={rayPath(i)} />
        ))}
      </defs>

      {/* incoming beam */}
      <line x1={18} y1={BEAM_Y} x2={APEX_X - 20} y2={BEAM_Y} stroke="var(--ink)" strokeWidth={beamWidth}
        strokeLinecap="round" opacity={total ? 0.9 : 0.25} />
      <text className="beam-label" x={18} y={BEAM_Y - beamWidth / 2 - 10}>
        {beamLabel}
      </text>

      {/* rays */}
      {OUTCOMES.map((o) => {
        const share = total ? counts[o.id] / total : 0
        const w = counts[o.id] ? 2 + share * MAX_RAY : 1.5
        return (
          <use key={o.id} href={`#ray-${o.id}`} className={`ray${counts[o.id] ? '' : ' empty'}`}
            stroke={o.color} strokeWidth={w} opacity={counts[o.id] ? 0.85 : 0.45} />
        )
      })}

      {/* pulses: one per new request */}
      {pulses.map((p) => {
        const o = OUTCOMES.find((x) => x.id === p.outcome)!
        return (
          <circle key={p.id} r={4.5} fill={o.color} stroke="#fff" strokeWidth={1.5}>
            <animateMotion dur="1.4s" fill="freeze" calcMode="spline" keySplines="0.3 0 0.2 1" keyTimes="0;1">
              <mpath href={`#ray-${p.outcome}`} />
            </animateMotion>
            <animate attributeName="opacity" values="1;1;0" keyTimes="0;0.8;1" dur="1.4s" fill="freeze" />
          </circle>
        )
      })}

      {/* the prism */}
      <polygon points={`${APEX_X},${PRISM.top} ${PRISM.right},${PRISM.bottom} ${PRISM.left},${PRISM.bottom}`}
        fill="url(#glass)" stroke="var(--ink)" strokeWidth={1.5} strokeLinejoin="round" />

      {/* destination labels */}
      {OUTCOMES.map((o, i) => {
        const y = ROW_TOP + i * ROW_GAP
        const share = total ? Math.round((counts[o.id] / total) * 100) : 0
        return (
          <g key={o.id} transform={`translate(${END_X + 14}, ${y})`}>
            <text className="label" y={-2}>{o.label}</text>
            <text className="hint" y={14}>{o.hint}</text>
            <text className="count" x={W - END_X - 30} y={-2} textAnchor="end" fill={counts[o.id] ? o.color : 'var(--ink-3)'}>
              {fmtInt(counts[o.id])}
            </text>
            <text className="hint" x={W - END_X - 30} y={14} textAnchor="end">{share}%</text>
          </g>
        )
      })}
    </svg>
  )
}
