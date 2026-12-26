# Plan: one shape for everything sent

A navigation sent eight events: a script, the nav buttons, the page's styles, the island, and its values
again as signals. Looking for why showed that values travel with HTML in four different ways, and that
what a control keeps in the browser can outlive it. This plan gives every send one shape.

## Principles

To go into the architecture doc's §0a, which says what is sent and not how:

1. **Every send has the same shape, whatever caused it**: signals, HTML, cursor. An empty part is left out.
2. **A value travels once per send.** On the stream it is a signal, and the HTML only binds it. Only a page
   load writes values into its HTML, since it has to stand on its own (ADR 0024). A morph re-applies an
   attribute only where its text changed, by Datastar's design, so HTML cannot carry a value to an element
   that is already there.
3. **What a control keeps starts with the control.** A signal outlives its element, so one the browser
   writes is set whenever its element appears, never only when it is missing.
4. **What only an edit can change is a file**, cached by the browser, and never part of the stream.
5. **An id means one thing on a page.** Islands share the hole they stand in and no names.

## Steps

1. **What a control keeps.** Today a slider shows its old position after a popup, a tab, a navigation or a
   light that was off; a tap's error and its late spinner carry over the same way. The kit gets one way to
   declare such signals, which starts them with the element, and a card spelling `__ifmissing` fails the
   build. The core's own follow the rule. Also: the missing space before a nav button's `data-fh-slow`.
2. **What each operation sends, recorded.** A checked-in list of events per operation: a value change, a
   morph, popup, tab, set member, navigation, Back, reconnect, a forgotten session, an edit. The random
   sequences check every send: its shape, no value twice, and no event that changes nothing.
3. **One shape.** A fill, a placed member with cards inside, a repaint and a landing go as a changed card
   does today: signals first, then HTML in the patch form. A signal may still repeat what the page has
   where the change behind it came out equal (ADR 0012).
4. **A navigation is an ordinary send.**
   - Every island's ids start with its name, not only one that holds others. The signals can then go
     ahead of the HTML without reaching the page being left.
   - A nav button is lit by the path's signals, as a tab is by its variable's, so nothing that stays is sent.
   - No script: the scroll is saved by the press, and the address follows the server's path signal.
5. **Styles and scripts are files.** A card's CSS and script go into one file for the site, named by its
   content; a card above 20 KB gets its own, which the page loads once when an island names it, as it does
   the chart library. Nothing of the head is sent on a navigation.

ADRs 0002, 0017, 0020 and 0025 and the architecture doc are rewritten with the step that changes them.
