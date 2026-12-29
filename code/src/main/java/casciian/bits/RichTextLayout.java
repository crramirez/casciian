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
     * Run text is interpreted by grapheme cluster, honoring newline (LF),
     * carriage return (CR), tab (HT), backspace (BS), wide (double-width)
     * characters, and delayed wrapping at the width boundary. A cluster
     * spanning styled runs uses the attributes of its first codepoint.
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

        List<RichText.Run> runs = richText.getRuns();
        for (int runIndex = 0; runIndex < runs.size(); runIndex++) {
            RichText.Run run = runs.get(runIndex);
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
                int tableLineFeeds = (int) run.getText().chars()
                    .filter(c -> c == '\n').count();
                if (run.getTable().getColumnCount() == 0) {
                    if (tableLineFeeds > 0 && !currentLine.isEmpty()) {
                        lines.add(new Line(currentLine, source));
                        currentLine = new ArrayList<>();
                        col = 0;
                        pendingTabBoundary = false;
                    }
                    source += tableLineFeeds;
                    // Nothing to draw; absorb the block's line feed only if
                    // it would otherwise leave a blank row.
                    skipImageNewline = currentLine.isEmpty();
                    continue;
                }
                source += tableLineFeeds;
                int tableSource = source - tableLineFeeds;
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
            TextClusters clusters = new TextClusters(runs, runIndex);
            while (clusters.hasNext()) {
                Cell glyph = clusters.next();
                attr = glyph;
                int ch = glyph.getChar();
                if (skipImageNewline) {
                    if (ch == '\r') {
                        continue;
                    }
                    skipImageNewline = false;
                    if (ch == '\n') {
                        source++;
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
                        clearOverlaps(currentLine, col, 1);
                        putCell(currentLine, col, new Cell(' ', attr));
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
                } else if (!ExtendedGraphemeClusterUtils.isControl(ch)) {
                    int charWidth = glyph.getDisplayWidth();
                    if (charWidth == 0) {
                        continue;
                    }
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
                            continue;
                        }
                    }
                    pendingTabBoundary = false;
                    clearOverlaps(currentLine, col,
                        charWidth == 2 && col + 1 < width ? 2 : 1);
                    putCell(currentLine, col, glyph);
                    col++;
                    if (charWidth == 2 && col < width) {
                        // Wide character takes two columns; put a padding
                        // space for the right half (unless it would overflow
                        // the configured width, e.g. width == 1).
                        putCell(currentLine, col, new Cell(' ', attr));
                        col++;
                    }
                }
            }
            runIndex = clusters.runIndex - 1;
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
        int[] structuralMinimum = new int[columns];
        for (List<RichText> row : cells) {
            for (int c = 0; c < row.size(); c++) {
                ContentMetrics metrics = measureContent(row.get(c));
                natural[c] = Math.max(natural[c], metrics.naturalWidth());
                minimum[c] = Math.max(minimum[c],
                    longestWord(row.get(c).getPlainText()));
                structuralMinimum[c] = Math.max(structuralMinimum[c],
                    metrics.structuralMinimum());
            }
        }
        for (int c = 0; c < columns; c++) {
            natural[c] = Math.max(1, natural[c]);
            minimum[c] = Math.max(1, Math.min(minimum[c], natural[c]));
            structuralMinimum[c] = Math.max(1,
                Math.min(structuralMinimum[c], natural[c]));
        }
        int available = Math.max(columns, width - 3 * columns - 1);
        int[] widths = columnWidths(natural, minimum, structuralMinimum,
            available);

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

    private record ContentMetrics(int naturalWidth, int structuralMinimum,
            int lastLineWidth) {
    }

    private record TableMetrics(int naturalWidth, int structuralMinimum) {
    }

    /**
     * Measure cell content without rendering nested table blocks. This keeps
     * table sizing linear in the number of nested table cells.
     */
    private static ContentMetrics measureContent(final RichText content) {
        int natural = 0;
        int structural = 0;
        RichText.Builder segment = RichText.builder();
        for (RichText.Run run : content.getRuns()) {
            if (!run.isTable()) {
                if (run.isImage()) {
                    segment.image(run.getImagePath(), run.getText(),
                        run.attributes());
                } else {
                    segment.append(run.getText(), run.attributes());
                }
                continue;
            }
            if (run.getTable().getColumnCount() == 0) {
                continue;
            }

            ContentMetrics prefix = measureTextSegment(segment.build());
            TableMetrics nested = measureTable(run.getTable());
            natural = Math.max(natural, prefix.naturalWidth());
            natural = Math.max(natural,
                prefix.lastLineWidth() + nested.naturalWidth());
            structural = Math.max(structural,
                prefix.lastLineWidth() + nested.structuralMinimum());
            segment = RichText.builder();
        }

        ContentMetrics suffix = measureTextSegment(segment.build());
        natural = Math.max(natural, suffix.naturalWidth());
        return new ContentMetrics(natural, structural,
            suffix.lastLineWidth());
    }

    /**
     * Measure a segment containing text and image runs but no tables.
     */
    private static ContentMetrics measureTextSegment(final RichText segment) {
        List<Line> lines = layout(segment, UNBOUNDED, false, run -> null);
        int natural = 0;
        for (Line line : lines) {
            natural = Math.max(natural, line.getWidth());
        }
        RichText.Builder trailingText = RichText.builder();
        boolean afterImage = false;
        for (RichText.Run run : segment.getRuns()) {
            if (run.isImage()) {
                trailingText = RichText.builder();
                afterImage = true;
            } else if (afterImage) {
                trailingText.append(run.getText(), run.attributes());
            }
        }
        List<Line> trailingLines = afterImage
            ? layout(trailingText.build(), UNBOUNDED, false, run -> null)
            : lines;
        int lastLine = trailingLines.isEmpty() ? 0
            : trailingLines.getLast().getWidth();
        return new ContentMetrics(natural, 0, lastLine);
    }

    /**
     * Measure the natural and structural minimum widths of a table without
     * laying out any of its cells.
     */
    private static TableMetrics measureTable(final RichText.Table table) {
        int columns = table.getColumnCount();
        if (columns == 0) {
            return new TableMetrics(0, 0);
        }

        int[] natural = new int[columns];
        int[] structural = new int[columns];
        for (List<RichText> row : table.getRows()) {
            for (int c = 0; c < row.size(); c++) {
                ContentMetrics metrics = measureContent(row.get(c));
                natural[c] = Math.max(natural[c], metrics.naturalWidth());
                structural[c] = Math.max(structural[c],
                    metrics.structuralMinimum());
            }
        }
        for (int c = 0; c < columns; c++) {
            natural[c] = Math.max(1, natural[c]);
            structural[c] = Math.max(1, structural[c]);
        }
        return new TableMetrics(tableWidth(natural), tableWidth(structural));
    }

    private static int tableWidth(final int[] columns) {
        return sum(columns) + 3 * columns.length + 1;
    }

    /**
     * Choose column content widths that sum to at most {@code available}
     * (unless every column is already one cell wide).  Natural widths are
     * kept when they fit; otherwise nested-table structural minimums are
     * preserved before shrinking towards longest words and then one cell.
     *
     * @param natural unwrapped content width of each column
     * @param minimum longest-word width of each column
     * @param structuralMinimum minimum width required by nested tables
     * @param available the width available for content
     * @return the content width of each column
     */
    private static int[] columnWidths(final int[] natural,
            final int[] minimum, final int[] structuralMinimum,
            final int available) {
        if (sum(natural) <= available) {
            return natural.clone();
        }
        int[] combinedMinimum = new int[natural.length];
        for (int c = 0; c < natural.length; c++) {
            combinedMinimum[c] = Math.max(minimum[c],
                structuralMinimum[c]);
        }
        if (sum(combinedMinimum) <= available) {
            return grow(combinedMinimum, natural,
                available - sum(combinedMinimum));
        }
        if (sum(structuralMinimum) <= available) {
            return grow(structuralMinimum, combinedMinimum,
                available - sum(structuralMinimum));
        }
        int[] ones = new int[natural.length];
        java.util.Arrays.fill(ones, 1);
        return grow(ones, structuralMinimum, available - natural.length);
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
            if (i > 0 && line.get(i - 1).getDisplayWidth() == 2) {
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
            final Cell cell) {
        if (col == line.size()) {
            line.add(cell);
        } else {
            line.set(col, cell);
        }
    }

    private static void clearOverlaps(final List<Cell> line, final int col,
            final int width) {
        int start = Math.max(0, col - 1);
        int end = Math.min(line.size(), col + width);
        for (int i = start; i < end; i++) {
            if (line.get(i).getDisplayWidth() == 2
                    && i + 1 >= col) {
                Cell old = line.get(i);
                line.set(i, new Cell(' ', old));
                if (i + 1 < line.size()) {
                    line.set(i + 1, new Cell(' ', old));
                }
            }
        }
    }

    /**
     * Streams adjacent text runs, retaining the first codepoint's attributes.
     */
    private static final class TextClusters {
        private final List<RichText.Run> runs;
        private int runIndex;
        private int offset;

        TextClusters(final List<RichText.Run> runs, final int runIndex) {
            this.runs = runs;
            this.runIndex = runIndex;
        }

        boolean hasNext() {
            while (runIndex < runs.size()) {
                RichText.Run run = runs.get(runIndex);
                if (run.isImage() || run.isTable()) {
                    return false;
                }
                if (offset < run.getText().length()) {
                    return true;
                }
                runIndex++;
                offset = 0;
            }
            return false;
        }

        Cell next() {
            RichText.Run run = runs.get(runIndex);
            CellAttributes attr = run.attributes();
            int first = run.getText().codePointAt(offset);
            offset += Character.charCount(first);
            int previous = first;
            int riCount = ExtendedGraphemeClusterUtils.isRegionalIndicator(first)
                ? 1 : 0;
            StringBuilder cluster = null;
            while (hasNext()) {
                String text = runs.get(runIndex).getText();
                int ch = text.codePointAt(offset);
                boolean riPair =
                    ExtendedGraphemeClusterUtils.isRegionalIndicator(previous)
                    && ExtendedGraphemeClusterUtils.isRegionalIndicator(ch);
                boolean breaks = previous < 0x80 && ch < 0x80 ? true
                    : riPair ? riCount % 2 == 0
                    : ExtendedGraphemeClusterUtils.shouldBreak(previous, ch);
                if (breaks) {
                    break;
                }
                if (cluster == null) {
                    cluster = new StringBuilder().appendCodePoint(first);
                }
                cluster.appendCodePoint(ch);
                offset += Character.charCount(ch);
                if (riPair) {
                    riCount++;
                } else if (!ExtendedGraphemeClusterUtils.isRegionalIndicator(ch)) {
                    riCount = 0;
                }
                previous = ch;
            }
            return cluster == null ? new Cell(first, attr)
                : new ComplexCell(cluster.codePoints().toArray(), attr);
        }
    }
}
