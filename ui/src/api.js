// Data access. Every path goes through the same origin (nginx in Docker, Vite in development),
// so the browser never needs credentials or cross-origin access to the backend services.

async function getJson(url) {
  const r = await fetch(url, { cache: 'no-store' })
  if (!r.ok) throw new Error(`${r.status} ${url}`)
  return r.json()
}

/** Instant query: [{labels, value}] */
export async function instant(expr) {
  const j = await getJson(`/api/prom/query?query=${encodeURIComponent(expr)}`)
  return (j.data?.result ?? []).map((s) => ({ labels: s.metric, value: Number(s.value[1]) }))
}

/** Range query over the last `seconds`: [{labels, points: [[ms, value]]}] */
export async function range(expr, seconds, step) {
  const end = Date.now() / 1000
  const q = new URLSearchParams({ query: expr, start: String(end - seconds), end: String(end), step: String(step) })
  const j = await getJson(`/api/prom/query_range?${q}`)
  return (j.data?.result ?? []).map((s) => ({
    labels: s.metric,
    points: s.values.map(([t, v]) => [t * 1000, Number(v)]),
  }))
}

/** Alerting rules with their current state. */
export async function rules() {
  const j = await getJson('/api/prom/rules?type=alert')
  return j.data?.groups ?? []
}

export const decisions = () => getJson('/api/decisions')

// ---- traffic service (the load generator) ----
export const trafficState = () => getJson('/api/ctl/state')
export const recent = (after) => getJson(`/api/ctl/recent?after=${after}`)
export const setRate = (client, rps) =>
  getJson(`/api/ctl/set?client=${encodeURIComponent(client)}&rps=${rps}`)
export const send = (client, n) => getJson(`/api/ctl/send?client=${encodeURIComponent(client)}&n=${n}`)

export async function act(action) {
  const r = await fetch(`/api/ctl/act/${action}`, { cache: 'no-store' })
  const j = await r.json().catch(() => ({ ok: false, message: `${r.status}` }))
  return { ok: r.ok && j.ok, text: j.message }
}
