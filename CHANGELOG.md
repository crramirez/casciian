# Changelog

## Unreleased

- Add independent ECMA-48 overline support (SGR 53/55, reset by SGR 0)
  throughout the public cell API, ECMA48 backend, ANSI viewer, screen
  compositing, and built-in terminal emulator.
- Support optional `overline` in saved themes and rich-text markup, plus
  HTML export. Default themes and widgets retain their existing appearance.
- Extend the existing ANSI demo with overline combinations, Unicode,
  decorated spaces, and same-row table separators. Visual decoration
  depends on host terminal support.
