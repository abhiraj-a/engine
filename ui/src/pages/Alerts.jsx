import usePoll from '../usePoll.js'
import { rules } from '../api.js'

const STATE = { firing: ['Firing', '#f85149'], pending: ['Pending', '#e3b341'], inactive: ['Normal', '#3fb950'] }

/** The alert rules Prometheus checks, and which are firing. Firing alerts are emailed by Alertmanager. */
export default function Alerts({ refreshMs }) {
  const { data, error } = usePoll(rules, refreshMs)
  const all = (data ?? []).flatMap((g) => g.rules.map((r) => ({ ...r, group: g.name })))
  const order = { firing: 0, pending: 1, inactive: 2 }
  all.sort((a, b) => order[a.state] - order[b.state] || a.group.localeCompare(b.group))
  const inbox = `${window.location.protocol}//${window.location.hostname}:8025`
  return (
    <div className="page-pad">
      <div className="toolbar">
        <div className="counters">
          {Object.entries(STATE).map(([k, [label, color]]) => (
            <div className="counter" key={k}>
              <div className="counter-value" style={{ color }}>{all.filter((r) => r.state === k).length}</div>
              <div className="counter-label">{label}</div>
            </div>
          ))}
        </div>
        <a className="btn" href={inbox} target="_blank" rel="noreferrer">Open email inbox</a>
      </div>
      <section className="panel table-panel">
        <div className="panel-body">
          <table className="grid-table">
            <thead><tr><th style={{ width: 90 }}>State</th><th style={{ width: 200 }}>Alert</th><th>What it means</th><th style={{ width: 90 }}>Email</th><th style={{ width: 110 }}>Group</th></tr></thead>
            <tbody>
              {all.map((r) => {
                const [label, color] = STATE[r.state] ?? [r.state]
                return (
                  <tr key={`${r.group}/${r.name}`}>
                    <td style={{ color, fontWeight: 600 }}>{label}</td>
                    <td>{r.annotations?.title ?? r.name}</td>
                    <td className="why">{meaning(r)}</td>
                    <td>{r.labels?.notify === 'email' ? 'yes' : <span className="dim">no</span>}</td>
                    <td className="dim">{r.group}</td>
                  </tr>
                )
              })}
              {error && !data && <tr><td colSpan={5} className="empty">Prometheus not reachable</td></tr>}
            </tbody>
          </table>
        </div>
      </section>
      <p className="note">Prometheus checks these rules every few seconds. Rules marked for email are sent to the team by Alertmanager when they fire, and again when they are resolved.</p>
    </div>
  )
}

// Firing alerts carry the filled-in text; otherwise show the rule's text without its template parts.
function meaning(r) {
  const live = r.alerts?.[0]?.annotations
  if (live?.summary) return live.summary
  const a = r.annotations ?? {}
  const text = a.description && !a.description.includes('{{') ? a.description : a.summary ?? ''
  return text.replace(/\{\{\s*\$labels\.route\s*\}\}/g, 'shop').replace(/\{\{\s*\$labels\.backend\s*\}\}/g, '(a server)')
    .replace(/\s*\(?[^ ]*\{\{[^}]*\}\}[^ ]*\)?/g, '')
}
