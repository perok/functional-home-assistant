# Plan: what an entity shows by itself, as Home Assistant has it

Agreed 2026-12-29. Two branches, one after the other.

## 1. `e.reading` (`entity-reading`)

What an entity shows when a card is told nothing: `heat · 21.6 °C` for a heater. `c.entityCard(e)` starts
from it, and it goes wherever a card takes a reading (`.secondary(door.reading)`).

- **The rules are HA's tile card's** (`entity_content.ts`, `render-entity-value.ts`): climate, cover, valve
  and humidifier show the state and one attribute, a light its brightness and a fan its speed, an update
  how far the install is. An attribute that is missing, or a level of 0, is left out, and the state shows alone.
- **In the library, not in the dump**: it is the same in every home. `hass/readings.pkl`, replacing
  `slotMod.valueOf`.
- **Kept from ours:** a door's word, a scene's clock time (HA counts "5 minutes ago", which would need the
  server to tick). **Left out for the same reason:** a timer's countdown; it shows its state.

## 2. HA's icons in the dump (`ha-icons`)

- `frontend/get_icons` at the dump, both categories. The entry an entity uses is picked by HA's rule:
  integration and `translation_key`, else domain and `device_class`, else the domain's.
- The dump holds each entry in use once, and an entity names its own. A fixed icon, one by state, or one by range.
- `core/icon.pkl` turns it into a fixed icon or a reading. The runtime learns nothing.
- **Layers, first that answers:** the entity's own `icon` (live), our `overrides`, HA's, our `additions`.
  Ours are by domain and device class in `hass/icons.pkl`, and hold only what differs from HA.
