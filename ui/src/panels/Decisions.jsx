import Panel from './Panel.jsx'
import usePoll from '../usePoll.js'
import { decisions } from '../api.js'
import { clock } from '../format.js'

export default function Decisions({ panel, refreshMs }) {
  const { data, error } = usePoll(decisions, refreshMs)
  return (
    <Panel title={panel.title} desc={panel.desc} className="table-panel">
      <table className="grid-table">
        <thead><tr><th style={{ width: 70 }}>Time</th><th style={{ width: 140 }}>Decision</th><th style={{ width: 95 }}>About</th><th>Reason</th></tr></thead>
        <tbody>
          {(data ?? []).map((d) => {
            const [text, color] = panel.kinds[d.kind] ?? [d.kind, undefined]
            return (
              <tr key={d.id}>
                <td className="mono">{clock(Date.parse(d.at))}</td>
                <td style={{ color, fontWeight: 600 }}>{text}</td>
                <td>{d.subject}</td>
                <td className="why">{d.detail}</td>
              </tr>
            )
          })}
          {data && data.length === 0 && <tr><td colSpan={4} className="empty">No decisions yet</td></tr>}
          {error && !data && <tr><td colSpan={4} className="empty">Decision log not reachable</td></tr>}
        </tbody>
      </table>
    </Panel>
  )
}
