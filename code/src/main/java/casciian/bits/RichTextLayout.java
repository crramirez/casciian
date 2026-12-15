/*
 * Casciian - Java Text User Interface
 *
 * Copyright 2025 Carlos Rafael Ramirez
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 */
package casciian.bits;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Lays out width-independent {@link RichText} as display lines of attributed
 * cells, independently of the source text format.
 *
 * <p>
 * {@link RichText.Table} blocks are drawn here with box-drawing borders.
 * Column widths are chosen for the available width: columns keep their
 * natural (unwrapped) width when the table fits, otherwise they shrink
 * towards the width of their longest word, and cell content is word-wrapped
 * to its column.  Content already on the line when a table starts (such as a
 * list indentation or block quote bar) becomes a left margin repeated on
 * every table row.
 * </p>
 */
public final class RichTextLayout {

    /**
     * A single laid-out line containing cells.
     */
    public static final class Line {
        private final List<Cell> cells;
        private final int sourceLine;
        private final RichText.Run imageRun;

        Line(final List<Cell> cells, final int sourceLine) {
            this(cells, sourceLine, null);
        }

        Line(final List<Cell> cells, final int sourceLine,
                final RichText.Run imageRun) {
            this.cells = List.copyOf(cells);
            this.sourceLine = sourceLine;
            this.imageRun = imageRun;
        }

        /**
         * Get the cells for this line.
         *
         * @return unmodifiable list of cells
         */
        public List<Cell> getCells() {
            return cells;
        }

        /**
         * Get the display width of this line (number of cells).
         *
         * @return number of cell columns
         */
        public int getWidth() {
            return cells.size();
        }

        /**
         * Get the zero-based logical source line (counting line feeds in the
         * rich text, including image alternative text and line feeds absorbed
         * at image and table block boundaries) on which this display line
         * starts.  Each table row counts as one source line, matching
         * {@link RichText.Table#getPlainText()}; table borders belong to the
         * row that follows them (the bottom border to the last row).
         *
         * @return the logical source line
         */
        public int getSourceLine() {
            return sourceLine;
        }

        /**
         * Get the image run rendered on this line.
         *
         * @return the image run whose rendered cells occupy this line, or
         * null for text lines (including alternative text shown in place of
         * an image that could not be rendered)
         */
        public RichText.Run getImageRun() {
            return imageRun;
        }
    }

    /**
     * Width used to measure the natural, unwrapped width of table cells.
     */
    private static final int UNBOUNDED = Integer.MAX_VALUE / 4;

    /**
     * Private constructor - utility class.
     */
    private RichTextLayout() {
    }

    /**
     * Lay out a {@link RichText} into a list of display lines with attributed
     * cells, wrapping at the given width and simulating the behavior of
     * {@code cat} in a terminal of the specified width.
     *
     * <p>
     * Run text is interpreted character by character, honoring newline (LF),
     * carriage return (CR), tab (HT), backspace (BS), wide (double-width)
     * characters, and delayed wrapping at the width boundary.
     * </p>
     *
     * @param richText the styled text to lay out
     * @param width the display width for wrapping (columns)
     * @return list of laid-out lines
     */
    public static List<Line> layout(final RichText richText, final int width) {
        return layout(richText, width, run -> null);
    }

    /**
     * Lay out text and standalone image blocks. The renderer receives an image
     * run and returns rows of cells already fitted to {@code width}; returning
     * null displays the alternative text instead. This callback permits screen
     * pixel metrics and image protocols to remain outside the text model.
     * One adjacent newline is absorbed at each block boundary (image or
     * table); additional newlines retain their blank rows.  Images inside
     * table cells are shown as their alternative text. Without a renderer, the two-argument
     * overload always uses alternative text.
     *
     * @param richText model to lay out
     * @param width maximum number of cell columns
     * @param imageRenderer renderer for image runs (must not be null)
     * @return laid-out rows
     */
    public static List<Line> layout(final RichText richText, final int width,
            final java.util.function.Function<RichText.Run,
                List<List<Cell>>> imageRenderer) {
        return layout(richText, width, false, imageRenderer);
    }

    /**
     * Lay out text and standalone image blocks, optionally wrapping at word
     * boundaries.
     *
     * <p>
     * When {@code wordWrap} is true, a line that overflows is broken after
     * the last space or tab on it, so whole words move to the next line; the
     * breaking whitespace is dropped. Words longer than the width, or lines
     * without any break opportunity, still wrap at the character boundary.
     * When false, this behaves like {@link #layout(RichText, int,
     * java.util.function.Function)}.
     * </p>
     *
     * @param richText model to lay out
     * @param width maximum number of cell columns
     * @param wordWrap if true, wrap at word boundaries
     * @param imageRenderer renderer for image runs (must not be null)
     * @return laid-out rows
     */
    public static List<Line> layout(final RichText richText, final int width,
            final boolean wordWrap,
            final java.util.function.Function<RichText.Run,
                List<List<Cell>>> imageRenderer) {
        if (richText == null || width <= 0) {
            return Collections.emptyList();
        }

        List<Line> lines = new ArrayList<>();
        List<Cell> currentLine = new ArrayList<>();
        int col = 0;
        int source = 0;
        boolean afterImage = false;
        boolean skipImageNewline = false;
        boolean pendingTabBoundary = false;

        for (RichText.Run run : richText.getRuns()) {
            CellAttributes attr = run.attributes();
            if (run.isImage()) {
                if (!currentLine.isEmpty()) {
                    lines.add(new Line(currentLine, source));
                    currentLine = new ArrayList<>();
                }
                List<List<Cell>> imageRows = imageRenderer.apply(run);
                if (imageRows == null || imageRows.isEmpty()) {
                    for (Line line : layout(RichText.builder()
                            .append(run.getText(), attr).build(), width,
                            wordWrap, r -> null)) {
                        lines.add(new Line(line.getCells(),
                            source + line.getSourceLine()));
                    }
                } else {
                    for (List<Cell> row : imageRows) {
                        lines.add(new Line(row, source, run));
                    }
                }
                source += (int) run.getText().chars()
                    .filter(c -> c == '\n').count();
                col = 0;
                afterImage = true;
                skipImageNewline = true;
                continue;
            }
            if (run.isTable()) {
                source += (int) run.getText().chars()
                    .filter(c -> c == '\n').count();
                if (run.getTable().getColumnCount() == 0) {
                    // Nothing to draw; absorb the block's line feed only if
                    // it would otherwise leave a blank row.
                    skipImageNewline = currentLine.isEmpty();
                    continue;
                }
                int tableSource = source - (int) run.getText().chars()
                    .filter(c -> c == '\n').count();
                List<Cell> margin = currentLine;
                List<List<Cell>> tableRows = new ArrayList<>();
                List<Integer> tableSources = new ArrayList<>();
                layoutTable(run.getTable(), attr, width - margin.size(),
                    tableRows, tableSources);
                for (int r = 0; r < tableRows.size(); r++) {
                    List<Cell> row = new ArrayList<>(margin);
                    row.addAll(tableRows.get(r));
                    lines.add(new Line(row,
                        tableSource + tableSources.get(r)));
                }
                currentLine = new ArrayList<>();
                col = 0;
                afterImage = true;
                skipImageNewline = true;
                pendingTabBoundary = false;
                continue;
            }
            String runText = run.getText();
            int i = 0;
            while (i < runText.length()) {
                int ch = runText.codePointAt(i);
                int charCount = Character.charCount(ch);
                if (skipImageNewline) {
                    if (ch == '\r') {
                        i += charCount;
                        continue;
                    }
                    skipImageNewline = false;
                    if (ch == '\n') {
                        source++;
                        i += charCount;
                        continue;
                    }
                }
                afterImage = false;

                if (ch == '\n') {
                    // Line feed: finish current line, start new one
                    lines.add(new Line(currentLine, source));
                    currentLine = new ArrayList<>();
                    col = 0;
                    source++;
                    pendingTabBoundary = false;
                } else if (ch == '\r') {
                    // Carriage return: move cursor to beginning of line
                    col = 0;
                    pendingTabBoundary = false;
                } else if (ch == '\t') {
                    // Tab: advance to next tab stop (every 8 columns)
                    int previousCol = col;
                    int nextTab = ((col / 8) + 1) * 8;
                    while (col < nextTab && col < width) {
                        putCell(currentLine, col, ' ', attr);
                        col++;
                    }
                    pendingTabBoundary = wordWrap && previousCol == width;
                    // Delayed wrap: leave the cursor at column==width and
                    // only wrap when the next printable character arrives.
                } else if (ch == '\b') {
                    // Backspace: move cursor back one column
                    if (col > 0) {
                        col--;
                    }
                    pendingTabBoundary = false;
                } else if (ch >= 0x20) {
                    // Printable character
                    int charWidth = StringUtils.width(ch);
                    if (col > 0 && col + charWidth > width) {
                        // Delayed wrap: the previous character filled the
                        // line, so wrap now that another character arrives.
                        List<Cell> carried = new ArrayList<>();
                        int carriedCol = 0;
                        if (wordWrap && ch != ' ' && !pendingTabBoundary) {
                            int brk = lastBreak(currentLine, col);
                            if (brk > 0) {
                                carried.addAll(currentLine.subList(brk + 1,
                                        currentLine.size()));
                                currentLine = new ArrayList<>(
                                    currentLine.subList(0, brk));
                                carriedCol = col - brk - 1;
                            }
                        }
                        lines.add(new Line(currentLine, source));
                        currentLine = carried;
                        col = carriedCol;
                        if (wordWrap && ch == ' ') {
                            // The space is the break itself: drop it.
                            pendingTabBoundary = false;
                            i += charCount;
                            continue;
                        }
                    }
                    pendingTabBoundary = false;
                    putCell(currentLine, col, ch, attr);
                    col++;
                    if (charWidth == 2 && col < width) {
                        // Wide character takes two columns; put a padding
                        // space for the right half (unless it would overflow
                        // the configured width, e.g. width == 1).
                        putCell(currentLine, col, ' ', attr);
                        col++;
                    }
                }
                // else: ignore other control characters

                i += charCount;
            }
        }

        // Add the last line if it still has buffered content, or if the
        // cursor is at column 0 with nothing buffered (empty input or a
        // trailing newline) so a final empty line is emitted.
        if (!currentLine.isEmpty() || (col == 0 && !afterImage)) {
            lines.add(new Line(currentLine, source));
        }

        return lines;
    }

    /**
     * Lay out a table into rows of cells no wider than {@code width} when
     * possible (each column needs at least one cell of content).
     *
     * @param table the table (at least one column)
     * @param border border and padding attributes
     * @param width the available width
     * @param rows receives the display rows
     * @param sources receives the table row index of each display row
     */
    private static void layoutTable(final RichText.Table table,
            final CellAttributes border, final int width,
            final List<List<Cell>> rows, final List<Integer> sources) {

        int columns = table.getColumnCount();
        List<List<RichText>> cells = table.getRows();
        int[] natural = new int[columns];
        int[] minimum = new int[columns];
        for (List<RichText> row : cells) {
            for (int c = 0; c < row.size(); c++) {
                for (Line line : layout(row.get(c), UNBOUNDED, false,
                        r -> null)) {
                    natural[c] = Math.max(natural[c], line.getWidth());
                }
                minimum[c] = Math.max(minimum[c],
                    longestWord(row.get(c).getPlainText()));
            }
        }
        for (int c = 0; c < columns; c++) {
            natural[c] = Math.max(1, natural[c]);
            minimum[c] = Math.max(1, Math.min(minimum[c], natural[c]));
        }
        int available = Math.max(columns, width - 3 * columns - 1);
        int[] widths = columnWidths(natural, minimum, available);

        rows.add(rule('\u250c', '\u252c', '\u2510', widths, border));
        sources.add(0);
        for (int r = 0; r < cells.size(); r++) {
            List<List<Line>> laidOut = new ArrayList<>();
            int height = 1;
            for (int c = 0; c < columns; c++) {
                RichText cell = c < cells.get(r).size()
                    ? cells.get(r).get(c) : RichText.builder().build();
                List<Line> lines = layout(cell, widths[c], true, x -> null);
                laidOut.add(lines);
                height = Math.max(height, lines.size());
            }
            for (int y = 0; y < height; y++) {
                List<Cell> row = new ArrayList<>();
                addCell(row, '\u2502', border);
                for (int c = 0; c < columns; c++) {
                    List<Cell> content = y < laidOut.get(c).size()
                        ? laidOut.get(c).get(y).getCells() : List.of();
                    int space = Math.max(0, widths[c] - content.size());
                    int left = switch (table.getAlignment(c)) {
                    case RIGHT -> space;
                    case CENTER -> space / 2;
                    default -> 0;
                    };
                    for (int i = 0; i <= left; i++) {
                        addCell(row, ' ', border);
                    }
                    row.addAll(content);
                    for (int i = 0; i <= space - left; i++) {
                        addCell(row, ' ', border);
                    }
                    addCell(row, '\u2502', border);
                }
                rows.add(row);
                sources.add(r);
            }
            if (r == table.getHeaderRows() - 1 && r < cells.size() - 1) {
                rows.add(rule('\u251c', '\u253c', '\u2524', widths, border));
                sources.add(r + 1);
            }
        }
        rows.add(rule('\u2514', '\u2534', '\u2518', widths, border));
        sources.add(Math.max(0, cells.size() - 1));
    }

    /**
     * Choose column content widths that sum to at most {@code available}
     * (unless every column is already one cell wide).  Natural widths are
     * kept when they fit; otherwise columns shrink towards their minimum
     * (longest word) width, and below that, towards one cell, sharing the
     * space in proportion to what each column needs.
     *
     * @param natural unwrapped content width of each column
     * @param minimum longest-word width of each column
     * @param available the width available for content
     * @return the content width of each column
     */
    private static int[] columnWidths(final int[] natural,
            final int[] minimum, final int available) {
        if (sum(natural) <= available) {
            return natural.clone();
        }
        if (sum(minimum) <= available) {
            return grow(minimum, natural, available - sum(minimum));
        }
        int[] ones = new int[natural.length];
        java.util.Arrays.fill(ones, 1);
        return grow(ones, minimum, available - natural.length);
    }

    /**
     * Grow widths from {@code base} towards {@code target}, sharing
     * {@code extra} cells in proportion to each column's shortfall.
     */
    private static int[] grow(final int[] base, final int[] target,
            final int extra) {
        int[] widths = base.clone();
        long need = 0;
        for (int c = 0; c < widths.length; c++) {
            need += target[c] - base[c];
        }
        if (need <= 0 || extra <= 0) {
            return widths;
        }
        int remaining = extra;
        for (int c = 0; c < widths.length; c++) {
            int add = (int) ((long) extra * (target[c] - base[c]) / need);
            widths[c] += add;
            remaining -= add;
        }
        for (int c = 0; remaining > 0 && c < widths.length; c++) {
            if (widths[c] < target[c]) {
                widths[c]++;
                remaining--;
            }
        }
        return widths;
    }

    private static int sum(final int[] values) {
        int total = 0;
        for (int value : values) {
            total += value;
        }
        return total;
    }

    /**
     * Get the display width of the longest whitespace-separated word.
     */
    private static int longestWord(final String text) {
        int longest = 0;
        for (String word : text.split("\\s+")) {
            longest = Math.max(longest, StringUtils.width(word));
        }
        return longest;
    }

    /**
     * Build one horizontal table rule.
     */
    private static List<Cell> rule(final char left, final char middle,
            final char right, final int[] widths, final CellAttributes attr) {
        List<Cell> row = new ArrayList<>();
        addCell(row, left, attr);
        for (int c = 0; c < widths.length; c++) {
            if (c > 0) {
                addCell(row, middle, attr);
            }
            for (int i = 0; i < widths[c] + 2; i++) {
                addCell(row, '\u2500', attr);
            }
        }
        addCell(row, right, attr);
        return row;
    }

    private static void addCell(final List<Cell> row, final int ch,
            final CellAttributes attr) {
        Cell cell = new Cell();
        cell.setTo(attr);
        cell.setChar(ch);
        row.add(cell);
    }

    /**
     * Find the last whitespace column before {@code col} that is a word
     * break opportunity, skipping the padding half of wide characters.
     *
     * @return the column index, or -1 if there is none
     */
    private static int lastBreak(final List<Cell> line, final int col) {
        for (int i = Math.min(col, line.size()) - 1; i >= 0; i--) {
            if (line.get(i).isImage() || line.get(i).getChar() != ' ') {
                continue;
            }
            if (i > 0 && StringUtils.width(line.get(i - 1).getChar()) == 2) {
                continue;
            }
            return i;
        }
        return -1;
    }

    /**
     * Place a character cell at the given column in the line, extending
     * the line if necessary.
     */
    private static void putCell(final List<Cell> line, final int col,
            final int ch, final CellAttributes attr) {
        // Extend line to reach the column
        while (line.size() <= col) {
            Cell pad = new Cell();
            pad.setDefaultColor(true, true);
            pad.setDefaultColor(false, true);
            line.add(pad);
        }
        Cell cell = new Cell();
        cell.setTo(attr);
        cell.setChar(ch);
        line.set(col, cell);
    }
}
