import Stat from '../panels/Stat.jsx'
import Flow, { Arrow } from '../panels/Flow.jsx'
import TimeSeries from '../panels/TimeSeries.jsx'
import Table from '../panels/Table.jsx'
import Decisions from '../panels/Decisions.jsx'
import Feed from '../panels/Feed.jsx'

const KINDS = { stat: Stat, flow: Flow, arrow: Arrow, timeseries: TimeSeries, table: Table, decisions: Decisions, feed: Feed }

/** Panels on Grafana's 24-column grid (30 px rows, 8 px gaps), as placed in dashboard.json. */
export default function Board({ panels, refreshMs, rangeSeconds }) {
  return (
    <div className="grid">
      {panels.map((p, i) => {
        const C = KINDS[p.type]
        const { x, y, w, h } = p.grid
        return (
          <div key={`${p.type}-${p.title ?? i}-${i}`} className="cell"
               style={{ gridColumn: `${x + 1} / span ${w}`, gridRow: `${y + 1} / span ${h}` }}>
            <C panel={p} refreshMs={refreshMs} rangeSeconds={rangeSeconds} />
          </div>
        )
      })}
    </div>
  )
}
