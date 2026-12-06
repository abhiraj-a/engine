import { useEffect, useRef, useState } from 'react'
import usePoll from '../usePoll.js'
import useRequests, { RESULT, summarize } from '../useRequests.js'
import { act, send, setRate, trafficState } from '../api.js'
import { RequestTable } from '../panels/Feed.jsx'
import Board from './Board.jsx'
import board from '../dashboard.json'

const CLIENTS = [
  ['web-app', 'Website users'],
  ['mobile-app', 'Mobile app users'],
  ['partner-api', 'A partner company calling our API'],
  ['scraper-bot', 'A bot, used to simulate an attack'],
]
const SLIDER_MAX = 100

/**
 * Sends real requests through the gateway. Nothing is sent until something here is used,
 * so the dashboard starts at 0 requests.
 */
export default function LoadTest() {
  const st = usePoll(trafficState, 1000)
  const { items } = useRequests(1000, 3000)
  const [log, setLog] = useState([])
  const s = st.data
  const p = s?.presets
  const note = (ok, text) => setLog((l) => [{ ok, text, at: new Date() }, ...l].slice(0, 8))

  const run = async (action) => {
    try {
      const r = await act(action)
      note(r.ok, r.text)
    } catch (e) {
      note(false, `Traffic service not reachable (${e.message})`)
    }
  }

  const servers = board.pages.dashboard.panels.find((x) => x.type === 'table' && x.by === 'server')
  const sending = s ? Object.values(s.rates).reduce((a, b) => a + b, 0) : 0

  return (
    <div className="lt">
      <header className="lt-head">
        <div>
          <h1>Load test</h1>
          <div className="dim">Send real requests through the gateway. Keep the dashboard open in another tab to watch what happens.</div>
        </div>
        <div className="lt-head-right">
          <span className="pill">{st.error ? 'traffic service not reachable' : `sending ${sending.toFixed(1)} req/s`}</span>
          <a className="btn" href="#/" target="_blank" rel="noreferrer">Open dashboard</a>
        </div>
      </header>

      <div className="lt-cols">
        <div className="lt-left">
          <section className="card">
            <h2>Clients</h2>
            <p className="dim">Each client has its own API key. Set how many requests per second it sends, or send a few by hand.</p>
            <table className="lt-clients">
              <thead><tr><th>Client</th><th>Requests per second</th><th>Send now</th><th>Last 10 s</th></tr></thead>
              <tbody>
                {CLIENTS.map(([name, about]) => (
                  <ClientRow key={name} name={name} about={about} rate={s?.base?.[name]}
                             items={items} onNote={note} />
                ))}
              </tbody>
            </table>
          </section>

          <section className="card">
            <h2>Scenarios</h2>
            <div className="actions">
              <Action label="Start normal users" onClick={() => run('normal')}
                      text={p ? `web-app ${p.normal['web-app']}, mobile-app ${p.normal['mobile-app']}, partner-api ${p.normal['partner-api']} req/s` : ''} />
              <Action label="Traffic spike" onClick={() => run('spike')} active={s?.spike}
                      text={p ? `Normal users grow ${p.spikeFactor}x over 40 s${s?.spike ? ` (now ${s.spikeFactor}x)` : ''}` : ''} />
              <Action label="Attack" onClick={() => run('attack')} active={s?.attack} tone="danger"
                      text={p ? `scraper-bot sends ${p.attackRps} req/s` : ''} />
              <Action label="Stop spike and attack" onClick={() => run('calm')} text="Normal users keep their rates" />
              <Action label="Stop all traffic" onClick={() => run('stop')} text="Every client to 0" />
            </div>
          </section>

          <section className="card two">
            <div>
              <h2>Servers</h2>
              <div className="actions">
                <Action label="Slow down server 2" onClick={() => run('degrade')} active={s?.degraded} tone="warn"
                        text="Extra CPU load + 400 ms slow disk" />
                <Action label="Make servers healthy" onClick={() => run('recover')} text="Undo the slowdown" />
              </div>
            </div>
            <div>
              <h2>Gateway protection</h2>
              <div className="segmented">
                <button type="button" className={s?.protection ? 'on' : ''} onClick={() => run('protection-on')}>ON</button>
                <button type="button" className={s && !s.protection ? 'on off' : ''} onClick={() => run('protection-off')}>OFF</button>
              </div>
              <p className="dim small">ON: adaptive limits, trust scores, health routing, prediction.<br />
                OFF: a traditional gateway (round robin and a circuit breaker).</p>
              <button type="button" className="btn" onClick={() => run('reset')}>Reset everything</button>
            </div>
          </section>

          <section className="card">
            <h2>Activity</h2>
            <ul className="log">
              {log.map((l, i) => (
                <li key={i} className={l.ok ? '' : 'err'}><span className="mono dim">{l.at.toTimeString().slice(0, 8)}</span> {l.text}</li>
              ))}
              {log.length === 0 && <li className="dim">Nothing yet.</li>}
            </ul>
          </section>
        </div>

        <div className="lt-right">
          <Board panels={board.liveStats} refreshMs={2000} rangeSeconds={300} />
          <div className="lt-servers">
            <Board panels={[{ ...servers, grid: { x: 0, y: 0, w: 24, h: 6 } }]} refreshMs={2000} rangeSeconds={300} />
          </div>
          <section className="panel table-panel lt-feed">
            <header className="panel-title"><span className="panel-name">Latest requests</span>
              <a className="panel-link" href="#/requests" target="_blank" rel="noreferrer">all requests</a></header>
            <div className="panel-body">
              <RequestTable rows={items.slice(-14).reverse()} compact />
              {items.length === 0 && <div className="empty">No requests yet.</div>}
            </div>
          </section>
        </div>
      </div>
    </div>
  )
}

function ClientRow({ name, about, rate, items, onNote }) {
  const [draft, setDraft] = useState(null)
  const timer = useRef(null)
  const value = draft ?? rate ?? 0
  useEffect(() => () => clearTimeout(timer.current), [])

  const change = (v) => {
    const n = Math.max(0, Math.min(SLIDER_MAX, Number(v) || 0))
    setDraft(n)
    clearTimeout(timer.current)
    timer.current = setTimeout(async () => {
      try {
        const r = await setRate(name, n)
        onNote(true, r.message)
      } catch (e) {
        onNote(false, `Could not set ${name}: ${e.message}`)
      }
      setDraft(null)
    }, 300)
  }

  const fire = async (n) => {
    try {
      const r = await send(name, n)
      const by = {}
      r.results.forEach((x) => { const k = RESULT[x.result]?.[0] ?? x.result; by[k] = (by[k] ?? 0) + 1 })
      const where = {}
      r.results.forEach((x) => { if (x.server) where[x.server] = (where[x.server] ?? 0) + 1 })
      const servers = Object.entries(where).sort().map(([k, c]) => `${k} x${c}`).join(', ')
      onNote(true, `${name}: sent ${n}, ${Object.entries(by).map(([k, c]) => `${c} ${k}`).join(', ')}${servers ? ` (answered by ${servers})` : ''}`)
    } catch (e) {
      onNote(false, `${name}: ${e.message}`)
    }
  }

  const last = summarize(items, 10, (r) => r.client === name)
  return (
    <tr>
      <td><div className="client-name">{name}</div><div className="dim small">{about}</div></td>
      <td>
        <div className="rate">
          <input type="range" min="0" max={SLIDER_MAX} step="1" value={value} onChange={(e) => change(e.target.value)} />
          <input type="number" min="0" max={SLIDER_MAX} step="1" value={value} onChange={(e) => change(e.target.value)} />
        </div>
      </td>
      <td className="nowrap">
        <button type="button" className="btn small" onClick={() => fire(1)}>1</button>
        <button type="button" className="btn small" onClick={() => fire(10)}>10</button>
      </td>
      <td className="small nowrap">
        {last.total === 0 ? <span className="dim">none</span> : (
          <>
            {last.total} sent · <span style={{ color: RESULT.ok[1] }}>{last.ok} ok</span>
            {last.limited > 0 && <> · <span style={{ color: RESULT.limited[1] }}>{last.limited} retry</span></>}
            {last.failed + last.timeout > 0 && <> · <span style={{ color: RESULT.failed[1] }}>{last.failed + last.timeout} failed</span></>}
          </>
        )}
      </td>
    </tr>
  )
}

function Action({ label, text, onClick, active = false, tone = '' }) {
  return (
    <div className="action">
      <button type="button" className={`btn ${tone} ${active ? 'active' : ''}`} onClick={onClick}>{label}</button>
      <span className="dim small">{text}{active && <b className="on-tag">running</b>}</span>
    </div>
  )
}
