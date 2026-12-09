import { useMemo, useState } from 'react'
import useRequests, { RESULT, summarize } from '../useRequests.js'
import { RequestTable } from '../panels/Feed.jsx'

/** Every request the gateway handles, from any client, as it happens. */
export default function Requests({ refreshMs }) {
  const [paused, setPaused] = useState(false)
  const [client, setClient] = useState('')
  const [result, setResult] = useState('')
  const { items, error } = useRequests(paused ? 0 : Math.min(refreshMs || 1000, 1000), 3000)
  const clients = useMemo(() => [...new Set(items.map((r) => r.client))].sort(), [items])
  const match = (r) => (!client || r.client === client) && (!result || r.result === result)
  const last10 = summarize(items, 10, match)
  const rows = useMemo(() => items.filter(match).slice(-300).reverse(), [items, client, result]) // eslint-disable-line

  return (
    <div className="page-pad">
      <div className="toolbar">
        <div className="counters">
          <Counter label="Last 10 s" value={last10.total} />
          {Object.entries(RESULT).map(([k, [label, color]]) => <Counter key={k} label={label} value={last10[k]} color={color} />)}
          <Counter label="Rate" value={`${(last10.total / 10).toFixed(1)} /s`} />
        </div>
        <div className="filters">
          <select value={client} onChange={(e) => setClient(e.target.value)}>
            <option value="">All clients</option>
            {clients.map((c) => <option key={c}>{c}</option>)}
          </select>
          <select value={result} onChange={(e) => setResult(e.target.value)}>
            <option value="">All results</option>
            {Object.entries(RESULT).map(([k, [label]]) => <option key={k} value={k}>{label}</option>)}
          </select>
          <button type="button" className={`btn ${paused ? 'primary' : ''}`} onClick={() => setPaused(!paused)}>
            {paused ? 'Resume' : 'Pause'}
          </button>
        </div>
      </div>
      <section className="panel table-panel requests">
        <div className="panel-body">
          <RequestTable rows={rows} />
          {!error && rows.length === 0 && (
            <div className="empty">No requests yet. Open the <a href="#/load-test" target="_blank" rel="noreferrer">Load test</a> page and send some.</div>
          )}
          {error && <div className="empty">Gateway not reachable</div>}
        </div>
      </section>
      <p className="note">Showing the newest 300 matching requests the gateway handled: the demo clients and anyone sending requests with their own API key (for example curl from another laptop). "From" is the caller's address.</p>
    </div>
  )
}

function Counter({ label, value, color }) {
  return (
    <div className="counter">
      <div className="counter-value" style={{ color }}>{value}</div>
      <div className="counter-label">{label}</div>
    </div>
  )
}
