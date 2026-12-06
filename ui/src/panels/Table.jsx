import Panel from './Panel.jsx'
import usePoll from '../usePoll.js'
import { instant } from '../api.js'
import { fmt, thresholdColor } from '../format.js'

/** One row per value of the `by` label (server, client); one column per query. */
export default function Table({ panel, refreshMs }) {
  const by = panel.by ?? 'server'
  const { data } = usePoll(() => Promise.all(panel.columns.map((c) => instant(c.expr))), refreshMs, [panel.title])
  const table = new Map()
  ;(data ?? []).forEach((result, ci) =>
    result.forEach(({ labels, value }) => {
      if (!labels[by]) return
      const row = table.get(labels[by]) ?? {}
      row[panel.columns[ci].name] = value
      table.set(labels[by], row)
    }))
  const keys = [...table.keys()].sort()
  return (
    <Panel title={panel.title} desc={panel.desc} className="table-panel">
      <table className="grid-table centered">
        <thead>
          <tr><th>{panel.label ?? by}</th>{panel.columns.map((c) => <th key={c.name}>{c.name}</th>)}</tr>
        </thead>
        <tbody>
          {keys.map((k) => (
            <tr key={k}>
              <td className="key">{k}</td>
              {panel.columns.map((c) => <Cell key={c.name} col={c} value={table.get(k)[c.name]} />)}
            </tr>
          ))}
          {data && keys.length === 0 && <tr><td colSpan={panel.columns.length + 1} className="empty">No data yet</td></tr>}
        </tbody>
      </table>
    </Panel>
  )
}

function Cell({ col, value }) {
  if (value === undefined || Number.isNaN(value)) return <td className="dim">-</td>
  if (col.mapping) {
    const [text, color] = col.mapping[String(Math.round(value))] ?? [String(value), undefined]
    return <td style={{ color, fontWeight: 600 }}>{text}</td>
  }
  const text = col.unit ? fmt(value, col.unit, col.decimals ?? 0) : col.decimals ? value.toFixed(col.decimals) : Math.round(value)
  if (col.cell === 'background') {
    return <td className="bg-cell" style={{ background: thresholdColor(value, col.thresholds) }}>{text}</td>
  }
  if (col.cell === 'gauge') {
    const color = thresholdColor(value, col.thresholds)
    return (
      <td>
        <div className="gauge">
          <div className="gauge-bar" style={{ width: `${Math.min(100, Math.max(0, value))}%`, background: color }} />
          <span>{Math.round(value)}</span>
        </div>
      </td>
    )
  }
  return <td>{text}</td>
}
