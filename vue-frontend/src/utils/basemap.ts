/** Check image decoding and CORS before treating an external basemap as available. */
export function probeBasemap(
  urls: string[],
  onReady: () => void,
  onFailure: () => void,
  timeoutMs = 12000,
): () => void {
  let settled = false
  let remaining = urls.length
  const cleanups: (() => void)[] = []
  const dispose = () => {
    settled = true
    cleanups.forEach(cleanup => cleanup())
  }
  const finish = (ready: boolean) => {
    if (settled) return
    dispose()
    if (ready) onReady()
    else onFailure()
  }
  if (!remaining) {
    finish(false)
    return dispose
  }
  for (const url of urls) {
    if (settled) break
    const image = new Image()
    image.crossOrigin = 'anonymous'
    const timer = setTimeout(() => finish(false), timeoutMs)
    cleanups.push(() => {
      clearTimeout(timer)
      image.onload = null
      image.onerror = null
    })
    image.onload = () => {
      clearTimeout(timer)
      if (!settled && --remaining === 0) finish(true)
    }
    image.onerror = () => finish(false)
    image.src = url
  }
  return dispose
}

export function tileUrlAt(template: string, center: [number, number], zoom: number): string {
  const z = Math.max(0, Math.floor(zoom))
  const n = 2 ** z
  const lng = ((center[0] + 180) % 360 + 360) % 360 - 180
  const lat = Math.max(-85.05112878, Math.min(85.05112878, center[1])) * Math.PI / 180
  const x = Math.min(n - 1, Math.max(0, Math.floor((lng + 180) / 360 * n)))
  const y = Math.min(n - 1, Math.max(0, Math.floor((1 - Math.asinh(Math.tan(lat)) / Math.PI) / 2 * n)))
  return template.replace('{z}', String(z)).replace('{x}', String(x)).replace('{y}', String(y))
}
