import { useState } from 'react'
import { Area, CartesianGrid, ComposedChart, Line, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts'
import Panel from './Panel.jsx'
import usePoll from '../usePoll.js'
import { range } from '../api.js'
import { axis, clock, fmt, legendName } from '../format.js'

const PALETTE = ['#5794f2', '#ff9830', '#73bf69', '#fade2a', '#ff7383', '#b877d9', '#8ab8ff', '#f2495c']
const DASH = { dash: '6 4', dot: '2 3', solid: undefined }

export default function TimeSeries({ panel, refreshMs, rangeSeconds }) {
  const step = Math.max(2, Math.round(rangeSeconds / 150))
  const { data } = usePoll(() => Promise.all(panel.series.map((s) => range(s.expr, rangeSeconds, step))),
    refreshMs, [panel.title, rangeSeconds])
  const [hidden, setHidden] = useState(() => new Set())
  const toggle = (key) => setHidden((h) => { const n = new Set(h); n.has(key) ? n.delete(key) : n.add(key); return n })

  // One line per returned series, named by the legend template.
  const lines = []
  const rows = new Map()
  ;(data ?? []).forEach((result, si) => {
    const cfg = panel.series[si]
    result.forEach((series) => {
      const name = legendName(cfg.legend, series.labels)
      const color = cfg.color ?? panel.colors?.[name] ?? PALETTE[lines.length % PALETTE.length]
      lines.push({ key: name, cfg, color })
      series.points.forEach(([t, v]) => {
        const row = rows.get(t) ?? { t }
        row[name] = v
        rows.set(t, row)
      })
    })
  })
  lines.sort((a, b) => (panel.colors ? a.key.localeCompare(b.key) : 0))
  let points = [...rows.values()].sort((a, b) => a.t - b.t)
  // A stacked chart cannot show a gap in one layer; leave out moments where a layer has no data
  // (e.g. the newest point, before Prometheus has scraped it) instead of drawing it as zero.
  if (panel.stack) points = points.filter((r) => lines.every((l) => r[l.key] !== undefined))
  const now = Date.now()
  const start = now - rangeSeconds * 1000
  const tickMs = rangeSeconds > 1800 ? 600000 : rangeSeconds > 600 ? 300000 : rangeSeconds > 300 ? 120000 : 60000
  const ticks = []
  for (let t = Math.ceil(start / tickMs) * tickMs; t <= now; t += tickMs) ticks.push(t)
  const domainY = [panel.min ?? 0, panel.max ?? 'auto']

  return (
    <Panel title={panel.title} desc={panel.desc} className="timeseries">
      <div className="chart">
        <ResponsiveContainer width="100%" height="100%">
          <ComposedChart data={points} margin={{ top: 6, right: 12, bottom: 0, left: 0 }}>
            <CartesianGrid stroke="#25282e" strokeDasharray="0" vertical={true} />
            <XAxis dataKey="t" type="number" scale="time" domain={[start, now]} ticks={ticks}
                   tickFormatter={(t) => clock(t).slice(0, 5)} stroke="#8e8e8e" tick={{ fontSize: 11 }}
                   allowDataOverflow />
            <YAxis domain={domainY} tickFormatter={(v) => axis(v, panel.unit)} stroke="#8e8e8e"
                   tick={{ fontSize: 11 }} width={52} allowDataOverflow={panel.max != null} />
            <Tooltip isAnimationActive={false}
                     contentStyle={{ background: '#22252b', border: '1px solid #3a3d44', fontSize: 12 }}
                     labelFormatter={(t) => clock(t)}
                     formatter={(v, n) => [fmt(v, panel.unit, panel.decimals ?? (panel.unit === 's' ? 2 : 1)), n]} />
            {lines.filter((l) => !hidden.has(l.key)).map(({ key, cfg, color }) => {
              const fill = panel.stack ? cfg.fill || 40 : cfg.fill
              return fill ? (
                <Area key={key} dataKey={key} name={key} type="linear" stroke={color} fill={color}
                      fillOpacity={fill / 100} strokeWidth={cfg.width ?? 1} dot={false}
                      stackId={panel.stack ? 'stack' : undefined} isAnimationActive={false} connectNulls />
              ) : (
                <Line key={key} dataKey={key} name={key} type="linear" stroke={color} strokeWidth={cfg.width ?? 1}
                      strokeDasharray={DASH[cfg.style]} dot={false} isAnimationActive={false} connectNulls />
              )
            })}
          </ComposedChart>
        </ResponsiveContainer>
      </div>
      <div className="legend">
        {lines.map(({ key, color, cfg }) => (
          <button key={key} type="button" className={`legend-item ${hidden.has(key) ? 'off' : ''}`}
                  title="Click to show or hide" onClick={() => toggle(key)}>
            <i style={{ background: color, opacity: cfg.style === 'solid' || !cfg.style ? 1 : 0.7 }} />{key}
          </button>
        ))}
      </div>
    </Panel>
  )
}
