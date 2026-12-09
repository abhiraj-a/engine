import { useEffect, useRef, useState } from 'react'
import { recent } from './api.js'

/**
 * Live list of every request the gateway handled, from any client (newest last): the demo
 * clients and anyone sending requests with their own key, e.g. curl from another laptop.
 * Asks only for requests newer than the last one it has, every `ms`.
 */
export default function useRequests(ms = 1000, keep = 2000) {
  const [items, setItems] = useState([])
  const [error, setError] = useState(null)
  const last = useRef(0)
  useEffect(() => {
    let alive = true
    const tick = async () => {
      try {
        const batch = await recent(last.current)
        if (!alive) return
        setError(null)
        if (batch.length) {
          // The gateway restarted: its ids start again from 1.
          if (batch[0].id < last.current) { last.current = 0; setItems([]) }
          last.current = batch[batch.length - 1].id
          setItems((old) => old.concat(batch).slice(-keep))
        }
      } catch (e) {
        if (alive) setError(e)
      }
    }
    tick()
    const id = ms > 0 ? setInterval(tick, ms) : null
    return () => { alive = false; if (id) clearInterval(id) }
  }, [ms, keep])
  return { items, error }
}

/** Counts by result over the last `seconds`. */
export function summarize(items, seconds = 10, filter = () => true) {
  const since = Date.now() - seconds * 1000
  const s = { total: 0, ok: 0, limited: 0, failed: 0, timeout: 0, denied: 0 }
  for (let i = items.length - 1; i >= 0 && items[i].t >= since; i--) {
    if (!filter(items[i])) continue
    s.total++
    s[items[i].result] = (s[items[i].result] ?? 0) + 1
  }
  return s
}

export const RESULT = {
  ok: ['OK', '#3fb950'],
  limited: ['Asked to retry', '#e3b341'],
  failed: ['Failed', '#f85149'],
  timeout: ['Timed out', '#f85149'],
  denied: ['Rejected (no valid key)', '#f85149'],
}
