# Casciian design notes

Longer-form notes on subsystems where the "why" is not obvious from the code,
aimed at anyone — human or agent — picking the work back up later. These
complement `CLAUDE.md` at the repo root, which covers build commands, the
widget hierarchy, and house style.

| Document | Covers |
|---|---|
| [overline.md](overline.md) | ECMA-48 overline (SGR 53/55): API, themes, rendering, emulator propagation, and host compatibility |
| [kitty-keyboard-protocol.md](kitty-keyboard-protocol.md) | Unambiguous key reporting (CSI u): the handshake, the decoder, why Ctrl+I no longer collapses into Tab, and how to test it against a real terminal |
| [iterm2-inline-images.md](iterm2-inline-images.md) | iTerm2 inline images (OSC 1337): detection, top priority on iTerm2, the built-in PNG encoder (compression level and row filter choice, with benchmarks), and the pluggable `ImageEncoder` service for add-ons |
| [bracketed-paste.md](bracketed-paste.md) | Terminal paste detection, `TPasteEvent`, and integration with Casciian's internal clipboard and `cmPaste` command |
| [dec-private-modes.md](dec-private-modes.md) | Capturing the host terminal's DEC private modes with DECRQM and restoring them on exit, and XTSAVE/XTRESTORE in the built-in emulator |
| [osc7-working-directory.md](osc7-working-directory.md) | Reporting the current working directory to the hosting terminal (OSC 7): where it lives across the `Screen`/`Backend` hierarchy, and how it auto-syncs with `SystemProperties` |
