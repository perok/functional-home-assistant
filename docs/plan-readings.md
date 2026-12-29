# Plan: what a card reads is written one way

Steps 1 to 5 are agreed (2026-12-29). The two proposals at the end are not.

## What an author writes

```pkl
c.entityCard(heater).value(heater.attrs.current_temperature.withUnit())   // 21.6 °C
c.entityCard(tv).secondary(tv.attrs.media_title)
c.entityCard(odd).value(c.attr("my_attribute"))     // one Home Assistant does not document
c.entityCard(door).value(c.state).secondary("Front door")
c.entitySlider(lamp).value(c.its.percent)
```

- **A String is text**, in `.value` and `.secondary`, on every card. Today an entity card's `.value("x")`
  is an attribute and a slider's `.value("percent")` a keyword, while `.secondary("x")` is text.
- **`e.attrs`** holds the attributes Home Assistant documents for that kind of entity, offered as you
  type. A light offers all a light can have; reading one this light lacks fails the build, naming the
  ones it has.
- **`.withUnit()`** works on any reading of a state or an attribute, and knows where the unit is.

## Steps

1. **`lib/hass/attributes.pkl`**: a class per kind, a `Live` property per attribute. The names are those
   of `HassAttributes.scala`, held equal by `HassVocabularySuite`. The modelled classes in `hass.pkl`
   name theirs; for the other kinds the generated entity class does (`PklDump`).
2. **`Reading.withUnit()`**, over one table in the same file, by attribute name: another attribute
   (`current_temperature` → `temperature_unit`), a fixed unit (`humidity` → `%`), or a share of a range
   (`brightness` of 255). Any other takes `unit_of_measurement`. It replaces `simpleMod.attrUnit` and
   `suffixUnit`.
3. **A String is text** in `EntityCard.value`; `mayReport` and `ANY_REPORTS` go with the check.
4. **`c.state`**, and **`c.its.percent`** and **`c.its.level`** in place of the slider's keywords. They
   are in `c.its` because they mean the holding slider's own control and follow its switch; on another
   card the build says what to write instead.
5. Guides, ADRs 0013, 0015 and 0034, an editor case for `e.attrs.`.

**What breaks:** `.value("current_temperature")` and `.value("percent")` show those words. Neither is
refused: a text may be any text.

## Proposal: what an entity shows by itself

`e.reading`, declared in `hass.pkl` as `mainAxis` is, replaces the `if` chain in `slotMod.valueOf`: a
door's word, a scene's clock time, a heater's `21.6 °C`, else the state with its unit. An entity card's
`value` starts from it, and it can be used anywhere (`.secondary(door.reading)`). It stays in the
library, not in the generated dump, since it is the same in every home.

Open: a heater as `21.6 °C`, or as Home Assistant's own tile, `heat · 21.6 °C`.

## Proposal: Home Assistant's own icons in the dump

`frontend/get_icons` answers with an icon per device class and per integration entity, some by state or
by range. The dump would carry the entries this home uses (136, about 9 kB), and `core/icon.pkl` turn
an entity's into a fixed icon or a lookup on its state, as a lock's is today. The server learns
nothing new, and the three tables in `hass/icons.pkl` go. 453 of 1,192 entities would show another icon
than today, the one Home Assistant shows.
