import { Area, AreaChart, ResponsiveContainer, YAxis } from 'recharts'
import Panel from './Panel.jsx'
import usePoll from '../usePoll.js'
import { instant, range } from '../api.js'
import { fmt, thresholdColor } from '../format.js'

/** Big number with a coloured background and a sparkline of the selected time range. */
export default function Stat({ panel, refreshMs, rangeSeconds }) {
  const now = usePoll(() => instant(panel.expr), refreshMs, [panel.expr])
  const showSpark = !panel.mapping && panel.spark !== false
  const spark = usePoll(() => (showSpark ? range(panel.expr, rangeSeconds, Math.max(2, rangeSeconds / 100)) : null),
    refreshMs ? Math.max(refreshMs, 4000) : 0, [panel.expr, rangeSeconds])
  const raw = now.data?.[0]?.value
  const v = raw === undefined || Number.isNaN(raw) ? undefined : raw
  const mapped = panel.mapping && v !== undefined ? panel.mapping[String(Math.round(v))] : null
  const color = mapped ? mapped[1] : v === undefined ? '#3d4048' : thresholdColor(v, panel.thresholds)
  const points = (spark.data?.[0]?.points ?? []).map(([t, y]) => ({ t, y }))
  const text = mapped ? mapped[0] : v === undefined ? (panel.empty ?? '-')
    : panel.unit === 'none' && panel.decimals === 0 ? Math.round(v).toLocaleString('en-IN') : fmt(v, panel.unit, panel.decimals)
  return (
    <Panel title={panel.title} desc={panel.desc} className="stat">
      <div className="stat-fill" style={{ background: color }}>
        <div className={`stat-value ${v === undefined ? 'muted' : ''}`}>{text}</div>
        {showSpark && points.length > 1 && (
          <div className="stat-spark">
            <ResponsiveContainer width="100%" height="100%">
              <AreaChart data={points} margin={{ top: 0, right: 0, bottom: 0, left: 0 }}>
                <YAxis hide domain={[0, 'dataMax']} />
                <Area type="monotone" dataKey="y" stroke="rgba(255,255,255,0.5)" fill="rgba(255,255,255,0.15)"
                      strokeWidth={1.5} isAnimationActive={false} dot={false} />
              </AreaChart>
            </ResponsiveContainer>
          </div>
        )}
      </div>
    </Panel>
  )
}
