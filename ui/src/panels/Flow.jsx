import Panel from './Panel.jsx'
import usePoll from '../usePoll.js'
import { instant } from '../api.js'

/** One box of the request-flow diagram: a few named live numbers. */
export default function Flow({ panel, refreshMs }) {
  const { data } = usePoll(() => Promise.all(panel.rows.map((r) => instant(r.expr))), refreshMs, [panel.title])
  return (
    <Panel title={panel.title} desc={panel.desc} className="flow">
      <div className="flow-rows">
        {panel.rows.map((r, i) => {
          const raw = data?.[i]?.[0]?.value
          const v = raw === undefined || Number.isNaN(raw) ? undefined : raw
          const mapped = r.mapping && v !== undefined ? r.mapping[String(Math.round(v))] : null
          const text = mapped ? mapped[0] : v === undefined ? '-'
            : r.unit === 'reqps' && v < 10 ? v.toFixed(1) : Math.round(v)
          return (
            <div className="flow-row" key={r.name}>
              <div className="flow-name">{r.name}</div>
              <div className="flow-value" style={{ color: mapped ? mapped[1] : r.color }}>{text}</div>
            </div>
          )
        })}
      </div>
    </Panel>
  )
}

export function Arrow() {
  return (
    <div className="flow-arrow">
      <svg width="28" height="16" viewBox="0 0 28 16"><path d="M0 8h24M18 2l6 6-6 6" fill="none" stroke="currentColor" strokeWidth="2" /></svg>
    </div>
  )
}
