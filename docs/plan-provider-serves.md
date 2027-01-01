# Plan: a provider serves pages and a socket

`p.editor` answers with values: fetches and commands. Its preview is pages and its language server a
two-way stream, so both have hardcoded routes beside it (`/edit/draft/<id>/…`, `/lsp/pkl`). An instance
of a provider gets a third thing, addresses of its own:

```
p.editor, one instance per open editor page
├─ fetches    build, files
├─ commands   open, save, pick, …
└─ serves     /d/admin/edit/preview/<id>/d/<page>
              /d/admin/edit/lsp/<id>
```

## Decisions

- **What is served is `WebSocketBuilder2[IO] => HttpRoutes[IO]`**, mounted by the instance as part of its
  `Resource`, so it ends with the instance. `SessionProvider` does not change: `fh-ha` has no http4s server.
- **One place mounts** and holds the admin check, for every address an instance has.
- **The id is the instance's**, random, told by the fetch `build` as today. Two tabs stay apart.
- **The addresses are under `/d/admin/edit`** wherever the editor's card stands, since `admin` is a key no
  site can use.
- **The inner `/d/` stays**: a dashboard's links are relative to its base, as behind ingress.
- **Any logged-in admin can open a preview.** It ends with the instance.
- **A draft holds every page that is open in it**, not only the one asked for last, or a second viewer
  would take the first one's islands away.
- **The service worker keeps no copy of a preview**, which `/edit/…` gave for free.
- **One language server process per socket**, as today.

## Steps

1. Mounts, with the preview and the language server on them; `/edit/draft` and `/lsp/pkl` go.
2. A draft of several pages.
3. A link to the preview in the editor.
4. ADR 0031, ADR 0037, the architecture doc and `terminology.md`; this file goes.

Then, each on a branch of its own: the entity field, the yes/no switch, card names as annotations, the
icon picker.
