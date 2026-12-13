# ECMA-48 overline

Overline is a standardized ECMA-48 text attribute:

| Sequence | Effect |
|---|---|
| `CSI 53 m` | Enable overline |
| `CSI 55 m` | Disable only overline |
| `CSI 0 m` | Reset all graphic rendition attributes, including overline |

It coexists independently with underline, strikethrough, bold, reverse video,
and the other supported attributes. For example, `ESC[4;9;53mtextESC[0m`
enables underline, strikethrough, and overline together.

## Application API and themes

```java
CellAttributes separator = CellAttributes.builder()
    .overline(true)
    .foreColor(Color.CYAN)
    .build();
separator.setOverline(false);
boolean enabled = separator.isOverline();
```

`Cell` and `ComplexCell` inherit this API. Copies, equality, hashing, resets,
screen snapshots, and blending retain the attribute using the existing flags
word; no per-cell field was added. HTML export includes CSS `overline`.

Textual theme definitions accept the case-insensitive `overline` keyword,
and saving a theme preserves it with named, RGB, or palette colors:

```text
custom.separator = bold overline cyan on black
```

Rich-text markup supports `[overline]text[/]`, including nested scopes and
ANSI-to-markup export. The ANSI viewer preserves it when substituting theme
colors. Default themes and widgets are unchanged, including Turbo Vision.

## Rendering and embedded terminals

The ECMA48 backend combines changed overline state with existing SGR
parameters, emitting 53 or 55 only on a rendition transition. SGR 0 in the
existing full-reset and erase paths also clears overline. Decorated spaces
are not plain blank cells, so trailing overlined spaces are printed rather
than discarded by erase-to-end-of-line. Wide-character halves follow the
existing paired redraw logic.

`AnsiParser` and the built-in `casciian.terminal.ECMA48` emulator share
`SgrUtil`. The emulator retains overline through its existing rendition
save/restore, scrolling, resize, insertion, deletion, erasure, and display
buffer copies, with the same blank-cell semantics as other decorations.
`TTerminal` passes these cells to the host screen without removing overline,
so embedded applications and nested Casciian sessions can use it.

No capability negotiation or terminal-name/version checks are performed.
The host terminal determines the actual visual rendering. Unsupported
terminals may show the text without the decoration. Applications must not
rely on overline for essential structural elements unless support is
established. Future capability discovery could use XTGETTCAP `Smol`/`Rmol`,
but this is not implemented.

The existing ANSI / markup demo (`demo/ansi-demo.ansi`) shows independent and
combined decorations, continuous spaces, Unicode and double-width text,
reverse video, colors, and table separators on the same row as their text.
