// Number formatting in the same style as the original dashboard.

export function fmt(value, unit, decimals = 0) {
  if (value === null || value === undefined || Number.isNaN(value)) return '-'
  switch (unit) {
    case 'percentunit':
      return `${(value * 100).toFixed(decimals)}%`
    case 's':
      if (Math.abs(value) < 1) return `${(value * 1000).toFixed(0)} ms`
      return `${value.toFixed(Math.max(decimals, 1))} s`
    case 'reqps':
      return `${value.toFixed(decimals)} req/s`
    default:
      return value.toFixed(decimals)
  }
}

/** Short axis labels. */
export function axis(value, unit) {
  if (unit === 'percentunit') return `${Math.round(value * 100)}%`
  if (unit === 's') return value < 1 ? `${Math.round(value * 1000)} ms` : `${value.toFixed(1)} s`
  if (unit === 'reqps') return `${Math.round(value)}`
  return Number.isInteger(value) ? String(value) : value.toFixed(1)
}

/** Colour from thresholds [[from, colour], ...]; the first entry's `from` is null. */
export function thresholdColor(value, steps) {
  let color = steps[0][1]
  for (const [from, c] of steps) if (from !== null && value >= from) color = c
  return color
}

export function legendName(template, labels) {
  return template.replace(/\{\{\s*(\w+)\s*\}\}/g, (_, k) => labels[k] ?? '')
}

export function clock(ms) {
  const d = new Date(ms)
  return d.toTimeString().slice(0, 8)
}
