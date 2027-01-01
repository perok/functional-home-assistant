import fontUrl from "@mdi/font/fonts/materialdesignicons-webfont.woff2?url"
import metaUrl from "@mdi/svg/meta.json?url"
import type { Option } from "./combo"

/** What of an icon's record is read here. */
type Icon = { name: string; codepoint: string; aliases: string[]; tags: string[] }

async function load(): Promise<Option[]> {
  const res = await fetch(metaUrl)
  if (!res.ok) throw new Error(`The icons' names: ${res.status}`)
  const icons: Icon[] = await res.json()
  // Its own copy: the editor's page takes no font from another host.
  document.fonts.add(new FontFace("fh-mdi", `url("${fontUrl}")`))
  return icons
    .map(({ name, codepoint, aliases, tags }) => ({
      value: `mdi:${name}`,
      text: name,
      also: [...aliases, ...tags].join(" "),
      glyph: String.fromCodePoint(parseInt(codepoint, 16)),
    }))
    .sort((a, b) => (a.text < b.text ? -1 : 1))
}

let loaded: Promise<Option[]> | null = null

/** Every icon there is, fetched when first asked for, and again after it failed. */
export const allIcons = () => (loaded ??= load().catch((e) => { loaded = null; throw e }))
