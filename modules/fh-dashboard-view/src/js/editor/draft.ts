import type { BuildError } from "./build"

/** What the server says of the draft (`p.editor.build`). */
export type Told = { draft: string; built: number; text: BuildError | null }

type Texts = Record<string, string>

/** The site with what is unsaved, which the server builds for this page of the editor alone. */
export function draft(
  unsaved: () => Texts,
  write: (files: Texts) => Promise<{ number: number } | null>,
  // Whether the newest text is still to be built, whatever changed it.
  building: (is: boolean) => void,
) {
  // Where it is served, once the server has told.
  let at: string | null = null
  let error: BuildError | null = null
  let asked: string | null = "{}"
  // The number of the text sent last, none where it did not get there.
  let sent: Promise<number | null> = Promise.resolve(0)
  // That of the text it was built with last, and who waits for a later one.
  let built = 0
  let waiting: { number: number; done: (builds: boolean) => void }[] = []

  /** Sends what is unsaved. Not at each letter: half of an edit does not build. */
  async function send() {
    if (!at) return null
    const files = unsaved()
    const texts = JSON.stringify(files)
    // On its way is not there yet: what asks next would be answered of the text before.
    if (texts === asked) return sent
    asked = texts
    sent = write(files).then((wrote) => {
      if (!wrote && asked === texts) asked = null
      return wrote?.number ?? null
    })
    building(true)
    void tellBuilding()
    return sent
  }

  async function tellBuilding() {
    const newest = sent
    const number = await newest
    if (newest === sent) building(number !== null && number > built)
  }

  return {
    get at() { return at },
    get error() { return error },
    get built() { return built },
    send,

    /** Once it has what is unsaved: whether that builds. */
    async builds() {
      const number = await send()
      if (number === null) return false
      return built >= number ? !error : new Promise<boolean>((done) => waiting.push({ number, done }))
    },

    /** Takes what the server says. True where it is another draft than before, which is sent what is unsaved first. */
    async told(told: Told) {
      error = told.text
      built = told.built
      const other = told.draft !== at
      waiting = waiting.filter(({ number, done }) => {
        if (!other && number > built) return true
        done(!other && !error)
        return false
      })
      if (other) {
        at = told.draft
        asked = "{}"
        sent = Promise.resolve(0)
        await send()
      }
      void tellBuilding()
      return other
    },
  }
}
