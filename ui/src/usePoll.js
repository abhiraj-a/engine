import { useEffect, useRef, useState } from 'react'

/** Runs `load` now and then every `ms` (0 = only once); keeps the last good result if a refresh fails. */
export default function usePoll(load, ms, deps = []) {
  const [data, setData] = useState(null)
  const [error, setError] = useState(null)
  const busy = useRef(false)
  useEffect(() => {
    let alive = true
    const tick = async () => {
      if (busy.current) return
      busy.current = true
      try {
        const d = await load()
        if (alive) { setData(d); setError(null) }
      } catch (e) {
        if (alive) setError(e)
      } finally {
        busy.current = false
      }
    }
    tick()
    const id = ms > 0 ? setInterval(tick, ms) : null
    return () => { alive = false; if (id) clearInterval(id) }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [ms, ...deps])
  return { data, error }
}
