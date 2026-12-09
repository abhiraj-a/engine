import Panel from './Panel.jsx'
import useRequests, { RESULT } from '../useRequests.js'
import { clock } from '../format.js'

/** The newest requests, one per row. */
export default function Feed({ panel, refreshMs }) {
  const { items, error } = useRequests(refreshMs ? Math.min(refreshMs, 1000) : 0, 200)
  const rows = items.slice(-(panel.limit ?? 12)).reverse()
  return (
    <Panel title={panel.title} desc={panel.desc} className="table-panel"
           actions={<a className="panel-link" href="#/requests">all requests</a>}>
      <RequestTable rows={rows} compact />
      {!error && items.length === 0 && <div className="empty">No requests yet. Send one with curl, or start traffic on the Load test page.</div>}
      {error && items.length === 0 && <div className="empty">Gateway not reachable</div>}
    </Panel>
  )
}

export function RequestTable({ rows, compact = false }) {
  return (
    <table className="grid-table req-table">
      <thead>
        <tr>
          <th>Time</th>{!compact && <th>#</th>}<th>Client</th>{!compact && <th>Request</th>}
          <th>Status</th><th>Result</th><th>Server</th><th className="num">Took</th>{!compact && <th>From</th>}
        </tr>
      </thead>
      <tbody>
        {rows.map((r) => {
          const [label, color] = RESULT[r.result] ?? [r.result, undefined]
          return (
            <tr key={r.id}>
              <td className="mono">{clock(r.t)}{!compact && `.${String(r.t % 1000).padStart(3, '0')}`}</td>
              {!compact && <td className="mono dim">{r.id}</td>}
              <td>{r.client}</td>
              {!compact && <td className="mono">{r.method ?? 'GET'} {r.path}</td>}
              <td className="mono">{r.status || '-'}</td>
              <td style={{ color }}>{label}</td>
              <td>{shortServer(r.server) || <span className="dim">-</span>}</td>
              <td className="mono num">{r.ms} ms</td>
              {!compact && <td className="mono dim">{r.from}</td>}
            </tr>
          )
        })}
      </tbody>
    </table>
  )
}

// "engine-lb-server-2.onrender.com" (hosted) or "backend-2:9000" (laptop) -> "server-2";
// other hosts (the public APIs) are shown as they are.
function shortServer(s) {
  const m = s && s.match(/(?:backend|server)-(\d+)[.:]/)
  return m ? `server-${m[1]}` : s
}
