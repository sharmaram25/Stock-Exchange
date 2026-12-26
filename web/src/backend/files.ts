/** Named after the log format, so that a browser with older logs starts new ones. */
const MAIN = 'exchange-v3'
const CHOSEN_KEY = 'exchange-files'
const LARGEST_LOG = 64 * 1024 * 1024
const DAY = 24 * 60 * 60 * 1_000

type Directory = Omit<FileSystemDirectoryHandle, 'entries'> & { entries(): AsyncIterable<[string, FileSystemFileHandle]> }

/**
 * Picks the files for this page's machines and returns how their names begin. Only one page can use them, so
 * a second tab gets an exchange of its own instead of an error, and keeps it when it is reloaded.
 */
export async function chooseFiles(machines: readonly number[]): Promise<string> {
  const directory = (await navigator.storage.getDirectory()) as unknown as Directory
  const files = await chooseName()
  sessionStorage.setItem(CHOSEN_KEY, files)

  const own = new Set(machines.flatMap((id) => [`${files}-${id}.log`, `${files}-${id}.votes`]))
  let tooLarge = false
  const stale: string[] = []
  for await (const [name, entry] of directory.entries()) {
    if (own.has(name)) {
      tooLarge ||= (await entry.getFile()).size > LARGEST_LOG
    } else if (!name.startsWith(MAIN) || (!isMain(name) && Date.now() - (await entry.getFile()).lastModified > DAY)) {
      stale.push(name)
    }
  }
  // All or none: machines with different histories could not agree on anything.
  if (tooLarge) stale.push(...own)
  await Promise.allSettled(stale.map((name) => directory.removeEntry(name)))
  return files
}

const isMain = (name: string) => /^exchange-v3-\d+\.(log|votes)$/.test(name)

async function chooseName() {
  const chosen = sessionStorage.getItem(CHOSEN_KEY)
  if (chosen && (await reserve(chosen, 3_000))) return chosen // the page before a reload may still be closing
  if (chosen !== MAIN && (await reserve(MAIN, 100))) return MAIN
  const own = `${MAIN}-${crypto.randomUUID()}`
  await reserve(own, 3_000)
  return own
}

/** Holds the name for as long as this page lives. */
function reserve(name: string, patience: number) {
  return new Promise<boolean>((resolve) => {
    navigator.locks.request(name, { signal: AbortSignal.timeout(patience) }, () => {
      resolve(true)
      return new Promise(() => {})
    }).catch(() => resolve(false))
  })
}
