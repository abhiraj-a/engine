import { useEffect, useState } from 'react'
import board from './dashboard.json'
import Board from './pages/Board.jsx'
import LoadTest from './pages/LoadTest.jsx'
import Requests from './pages/Requests.jsx'
import Alerts from './pages/Alerts.jsx'
import usePoll from './usePoll.js'
import { instant } from './api.js'

const NAV = [
  { id: '', label: 'Dashboard', page: 'dashboard' },
  { id: 'requests', label: 'Requests' },
  { id: 'servers', label: 'Servers', page: 'servers' },
  { id: 'clients', label: 'Clients', page: 'clients' },
  { id: 'ai', label: 'AI decisions', page: 'ai' },
  { id: 'alerts', label: 'Alerts' },
]
const RANGES = [[300, 'Last 5 minutes'], [900, 'Last 15 minutes'], [1800, 'Last 30 minutes'], [3600, 'Last 1 hour']]
const REFRESH = [[0, 'Off'], [1000, '1s'], [2000, '2s'], [5000, '5s'], [10000, '10s']]

function useHash() {
  const read = () => window.location.hash.replace(/^#\/?/, '')
  const [hash, setHash] = useState(read)
  useEffect(() => {
    const on = () => setHash(read())
    window.addEventListener('hashchange', on)
    return () => window.removeEventListener('hashchange', on)
  }, [])
  return hash
}

function useSetting(key, initial) {
  const [v, setV] = useState(() => Number(localStorage.getItem(key) ?? initial))
  return [v, (n) => { localStorage.setItem(key, String(n)); setV(n) }]
}

export default function App() {
  const route = useHash()
  if (route === 'load-test') return <LoadTest />
  return <Shell route={route} />
}

function Shell({ route }) {
  const [rangeSeconds, setRange] = useSetting('engine.range', 300)
  const [refreshMs, setRefresh] = useSetting('engine.refresh', 2000)
  const [time, setTime] = useState(new Date())
  useEffect(() => { const id = setInterval(() => setTime(new Date()), 1000); return () => clearInterval(id) }, [])
  const health = usePoll(() => instant('up'), 5000)
  const up = health.data ? health.data.filter((s) => s.value === 1).length : null

  const nav = NAV.find((n) => n.id === route) ?? NAV[0]
  useEffect(() => { document.title = `${nav.label} - Engine` }, [nav.label])
  const props = { refreshMs, rangeSeconds }

  return (
    <div className="shell">
      <aside className="side">
        <div className="wordmark">Engine</div>
        <nav>
          {NAV.map((n) => (
            <a key={n.id} href={`#/${n.id}`} className={n === nav ? 'active' : ''}>{n.label}</a>
          ))}
          <div className="side-sep" />
          <a href="#/load-test" target="_blank" rel="noreferrer">Load test <span className="ext">new tab</span></a>
        </nav>
        <div className="side-foot">
          <span className={`dot ${health.error ? 'bad' : 'good'}`} />
          {health.error ? 'Prometheus not reachable' : up === null ? 'connecting' : `${up}/${health.data.length} services up`}
        </div>
      </aside>
      <div className="main">
        <header className="topbar">
          <h1>{nav.label}</h1>
          <div className="top-right">
            <select value={rangeSeconds} onChange={(e) => setRange(Number(e.target.value))} aria-label="Time range">
              {RANGES.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
            </select>
            <label className="refresh">Refresh
              <select value={refreshMs} onChange={(e) => setRefresh(Number(e.target.value))}>
                {REFRESH.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
              </select>
            </label>
            <span className="clock">{time.toTimeString().slice(0, 8)}</span>
          </div>
        </header>
        {nav.page && <Board key={nav.page} panels={board.pages[nav.page].panels} {...props} />}
        {nav.id === 'requests' && <Requests {...props} />}
        {nav.id === 'alerts' && <Alerts {...props} />}
      </div>
    </div>
  )
}
