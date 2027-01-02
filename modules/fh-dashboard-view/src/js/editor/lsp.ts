import type { Extension } from "@codemirror/state"
import { LSPClient, languageServerExtensions } from "@codemirror/lsp-client"

/** What the page says of its language server. */
export type LspState = "starting" | "ready" | "lost" | "none"

// The client's own 3 s cover `initialize` too, and one that times out there
// never asks again. pkl-lsp is a JVM started for this page: a Pi needs longer.
const TIMEOUT = 60_000

const ABOUT_THE_CLI = ["Could not find Pkl CLI", "Project sync successful"]

const RETRY_MIN = 1_000
const RETRY_MAX = 30_000

/**
 * The language server at the address told last, from `open` to `close`: a socket
 * that closes otherwise (a restart, a laptop asleep) is opened again, onto a new
 * server, which is told what is open. That one can have another address.
 */
export function languageServer(on: (state: LspState) => void) {
  let url: string | null = null
  let wanted = false
  const client = new LSPClient({
    extensions: languageServerExtensions(),
    timeout: TIMEOUT,
    notificationHandlers: {
      // The image has no Pkl CLI and needs none: the server has what either
      // language server would have asked it for.
      "window/showMessage": (_, params) => ABOUT_THE_CLI.some((m) => params.message.startsWith(m)),
    },
  })
  let retry = RETRY_MIN
  let again: ReturnType<typeof setTimeout> | undefined
  let now: WebSocket | null = null
  function open() {
    const socket = (now = new WebSocket(url!))
    const handlers = new Set<(message: string) => void>()
    socket.onmessage = (e) => handlers.forEach((h) => h(e.data))
    socket.onopen = () => {
      if (socket !== now) return
      on("starting")
      client.connect({
        send: (message) => socket.send(message),
        subscribe: (h) => void handlers.add(h),
        unsubscribe: (h) => void handlers.delete(h),
      })
      client.initializing.then(
        () => {
          retry = RETRY_MIN
          on("ready")
        },
        () => socket.close(),
      )
    }
    socket.onclose = () => {
      if (socket !== now) return
      client.disconnect()
      on("lost")
      again = setTimeout(open, retry)
      retry = Math.min(retry * 2, RETRY_MAX)
    }
  }
  function close() {
    clearTimeout(again)
    const socket = now
    now = null
    client.disconnect()
    socket?.close()
  }
  function start() {
    on("starting")
    open()
  }
  return {
    /** Its part in the editor of a file, none where there is no server. */
    plugin: (path: string): Extension => (url ? client.plugin("file://" + encodeURI(path), "pkl") : []),
    /** Null where the server has none to tell of. */
    at(address: string | null) {
      const first = !url
      url = address ?? url
      if (!url) on("none")
      else if (first && wanted) start()
    },
    open() {
      wanted = true
      if (url) start()
    },
    close() {
      wanted = false
      close()
    },
  }
}
