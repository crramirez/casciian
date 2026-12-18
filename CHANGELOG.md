# Changelog

## Unreleased

- Add native tables to `RichText` (`RichText.Table`, `Builder.table`) and
  Casciian markup (`[table header=1 align="left,right"]`, `[row]`,
  `[cell]`). `RichTextLayout` draws the borders and sizes columns for the
  available width, shrinking columns and word-wrapping cells when the table
  does not fit.
- The Markdown parser now emits GFM tables as `RichText.Table` blocks
  instead of pre-drawn box characters, so tables reflow with the widget.
- Add independent ECMA-48 overline support (SGR 53/55, reset by SGR 0)
  throughout the public cell API, ECMA48 backend, ANSI viewer, screen
  compositing, and built-in terminal emulator.
- Support optional `overline` in saved themes and rich-text markup, plus
  HTML export. Default themes and widgets retain their existing appearance.
- Extend the existing ANSI demo with overline combinations, Unicode,
  decorated spaces, and same-row table separators. Visual decoration
  depends on host terminal support.
