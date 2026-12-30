/** The element of the editor's own page called `id`. */
export const part = <E extends HTMLElement>(id: string) => document.getElementById(id) as E
