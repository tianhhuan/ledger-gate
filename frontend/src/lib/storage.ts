export function readStorage<T>(key: string): T | undefined {
  try {
    const value = localStorage.getItem(key)
    return value === null ? undefined : JSON.parse(value) as T
  } catch {
    return undefined
  }
}

export function writeStorage(key: string, value: unknown) {
  try {
    if (value === undefined) localStorage.removeItem(key)
    else localStorage.setItem(key, JSON.stringify(value))
  } catch {
    // The application can keep running in memory when storage is unavailable.
  }
}
