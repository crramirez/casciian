# DEC private mode preservation

Casciian changes several DEC private modes of the hosting terminal. On exit it
puts them back to what they were, instead of forcing fixed values.

## How the original state is learned

`ECMA48Terminal` sends one batch of DECRQM requests (`CSI ? Ps $ p`) right
after the XTVERSION and pixel-size requests, **before** it changes any mode.
`DecPrivateModes` (one instance per terminal) records the DECRPM answers
(`CSI ? Ps ; Pm $ y`) delivered by the existing reader-thread handler.

| Mode | Why it is preserved |
|---|---|
| 25 | Cursor visibility |
| 1000, 1002, 1003 | Mouse tracking. Casciian sets 1002 and 1003; 1000 is included because xterm keeps a single tracking level, so 1003 replaces an active 1000 |
| 1004 | Focus reporting |
| 1005, 1006 | Mouse coordinate encodings |
| 2004 | Bracketed paste |
| 1034, 1036 | Meta key handling (xterm) |
| 1070, 8452 | Sixel palette and cursor placement |

Left out on purpose:

- **7** (line wrap): Casciian never changes it.
- **1049** (alternate screen): entered and left symmetrically; it also saves
  the cursor, so a DECRQM value cannot describe it. The screen is left before
  the preserved modes are restored.
- **2026** (synchronized output): it only wraps single frames and every frame
  is closed again. It is still queried, but only to detect support.
- **80** (sixel scrolling): set and reset around each sixel image.

Each mode is `UNQUERIED`, `PENDING`, and then `CAPTURED` (Pm 1-4),
`UNSUPPORTED` (Pm 0) or `UNANSWERED`. Rules:

- Only the first answer for a mode is kept. Later answers, including the one to
  the 1005 query sent after mouse reporting is enabled, are ignored, so
  Casciian's own settings are never mistaken for the original ones.
- The Device Attributes response (answered by every terminal, and requested
  after the batch) is the sentinel: modes still pending become `UNANSWERED`
  and later answers are ignored. Nothing sleeps or blocks.

## Restoring

`closeTerminal()` first runs the existing fixed cleanup and then writes the
restore sequences, before the output is closed. A JVM shutdown hook does the
same if the application exits without `closeTerminal()`. The restore happens
once, whichever runs first, and is safe if initialization was partial.

- Captured modes with Pm 1 or 2 are set (`CSI ? Ps h`) or reset
  (`CSI ? Ps l`), each in its own sequence (JediTerm only honors the first
  parameter).
- Permanently set or reset modes (Pm 3 and 4) are never changed.
- Unsupported and unanswered modes keep the old fixed cleanup. Terminals that
  do not implement DECRQM therefore behave exactly as before.
- Mouse tracking and encoding modes are all reset first and then the original
  ones are set, so terminals where the last mode wins end up right.
- When the original bracketed paste state is known, the fixed `?2004l` is not
  sent, so it cannot undo the restore.

Kitty keyboard flags, modifyOtherKeys, the palette and the pointer shape are
not DEC private modes and keep their own cleanup.

DECRQM is preferred over XTSAVE/XTRESTORE for the host terminal: it is widely
supported, Casciian owns the saved state, and XTSAVE keeps a single value per
mode that a nested application can overwrite. No terminal is identified by
name.

## XTSAVE and XTRESTORE in the emulator

`casciian.terminal.ECMA48` implements `CSI ? Pm s` and `CSI ? Pm r` for nested
sessions. As in xterm there is one saved value per mode and no stack; a new
save replaces the old one, and mouse tracking (1000/1002/1003) and mouse
encoding (1005/1006) each share one slot. A mode that was never saved is
restored to its reset state. Restoring goes through the same code as
DECSET/DECRST, and only when the value differs. Supported modes: 1, 5, 6, 7,
25, 80, 1000-1006, 1070 and 8452; others, including the ones that clear the
screen (3, 1047-1049), are ignored. Without the `?`, `CSI s` and `CSI r` keep
meaning save cursor and DECSTBM. DECRQM now also reports mode 1004.
