import { useAuthStore } from '@/stores/auth'

export function parseContentDispositionFilename(header: string | null, fallback: string): string {
  if (!header) return fallback
  const utf8Match = /filename\*=UTF-8''([^;\r\n]+)/i.exec(header)
  if (utf8Match?.[1]) {
    try {
      return decodeURIComponent(utf8Match[1].trim())
    } catch {
      return utf8Match[1].trim()
    }
  }
  const quotedMatch = /filename="([^"]+)"/i.exec(header)
  if (quotedMatch?.[1]) return quotedMatch[1].trim()
  const bareMatch = /filename=([^;\r\n]+)/i.exec(header)
  if (bareMatch?.[1]) return bareMatch[1].trim()
  return fallback
}

let refreshDownloadFlight: { sessionId: string; task: Promise<void> } | undefined

async function fetchWithBearerRetry(path: string): Promise<Response> {
  const auth = useAuthStore()
  const sessionId = auth.sessionId
  const sentToken = auth.accessToken
  if (!sentToken) {
    throw new Error('会话已失效，请重新登录')
  }
  const res = await fetch(path, {
    headers: { Authorization: `Bearer ${sentToken}` },
  })
  if (res.status !== 401 || !sessionId) {
    return res
  }
  try {
    if (auth.accessToken === sentToken) {
      if (refreshDownloadFlight?.sessionId !== sessionId) {
        const task = auth.refresh().finally(() => {
          if (refreshDownloadFlight?.task === task) refreshDownloadFlight = undefined
        })
        refreshDownloadFlight = { sessionId, task }
      }
      await refreshDownloadFlight.task
    }
    if (auth.sessionId !== sessionId || !auth.accessToken) {
      throw new Error('会话已失效，请重新登录')
    }
    return await fetch(path, {
      headers: { Authorization: `Bearer ${auth.accessToken}` },
    })
  } catch (err) {
    if (auth.sessionId === sessionId) auth.expire()
    throw err instanceof Error ? err : new Error('会话已失效，请重新登录')
  }
}

/**
 * Downloads a protected file (such as CSV export) using Authorization: Bearer header
 * and triggers browser download via Blob ObjectURL without putting JWT in the URL.
 */
export async function downloadAuthenticatedFile(path: string, fallbackFilename: string): Promise<string> {
  const res = await fetchWithBearerRetry(path)
  if (!res.ok) {
    let message = `导出失败 (${res.status})`
    try {
      const text = await res.text()
      const errBody = JSON.parse(text) as { message?: string; error?: { message?: string } }
      message = errBody?.message ?? errBody?.error?.message ?? message
    } catch {
      // ignore non-json error body
    }
    throw new Error(message)
  }
  const blob = await res.blob()
  const filename = parseContentDispositionFilename(res.headers.get('content-disposition'), fallbackFilename)
  const objectUrl = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = objectUrl
  anchor.download = filename
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
  return filename
}
