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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

/**
 * RichText is a lightweight, effectively immutable representation of styled
 * text.  It is the canonical internal model for rich text in Casciian: ANSI
 * escape sequences, the {@link CasciianMarkupParser Casciian markup language},
 * and the programmatic {@link Builder} all produce a {@code RichText}, which
 * can then be laid out into {@link Cell} grids for a given width by
 * {@link RichTextLayout#layout(RichText, int)}.
 *
 * <pre>
 * ANSI ──────────────┐
 * Casciian Markup ───┼──&gt; RichText ──&gt; layout/wrapping ──&gt; Cells
 * Java Builder ──────┤
 * Markdown ──────────┘
 * </pre>
 *
 * <p>
 * A {@code RichText} is a sequence of {@link Run}s.  Each run is text, a
 * block image with alternative text, or a block {@link Table}, with
 * {@link CellAttributes}.  The model is
 * deliberately independent of terminal width and of ANSI: it does not convert
 * characters into cells and it does not perform wrapping or size table
 * columns.  Those concerns belong to the layout stage.
 * </p>
 */
public final class RichText {

    // ------------------------------------------------------------------------
    // Inner class: Run -------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * A run is one contiguous string of text or a standalone image with a
     * file path and alternative text, sharing a single {@link CellAttributes}.
     * Runs are immutable; the attributes are
     * defensively copied on the way in and on the way out so callers cannot
     * mutate the shared state of a {@link RichText}.
     */
    public static final class Run {

        /**
         * The run text.  May contain newlines and other control characters.
         */
        private final String text;

        private final String imagePath;

        private final Table table;

        /**
         * The attributes shared by every character in this run.  This
         * instance is private to the run and is never handed out directly.
         */
        private final CellAttributes attributes;

        /**
         * Package-private constructor.  Defensively copies the attributes.
         *
         * @param text the run text
         * @param attributes the attributes for the run (copied)
         */
        Run(final String text, final CellAttributes attributes) {
            this(text, attributes, null, null);
        }

        private Run(final String text, final CellAttributes attributes,
                final String imagePath, final Table table) {
            this.text = (text == null) ? "" : text;
            this.attributes = new CellAttributes(attributes);
            this.imagePath = imagePath;
            this.table = table;
        }

        /**
         * Whether this run is a standalone image block.
         *
         * @return true for an image, including one with empty alternative text
         */
        public boolean isImage() {
            return imagePath != null;
        }

        /**
         * Get the image file path. Parsing does not open this file.
         *
         * @return the path, or null for a text run
         */
        public String getImagePath() {
            return imagePath;
        }

        /**
         * Whether this run is a standalone table block.
         *
         * @return true for a table
         */
        public boolean isTable() {
            return table != null;
        }

        /**
         * Get the table of a table run.  The run attributes style its
         * borders and cell padding.
         *
         * @return the table, or null for text and image runs
         */
        public Table getTable() {
            return table;
        }

        /**
         * Get the run text, alternative text for an image, or the plain text
         * of a table ({@link Table#getPlainText()}).
         *
         * @return the text of this run
         */
        public String getText() {
            return text;
        }

        /**
         * Get a copy of this run's attributes.  The returned instance is a
         * defensive copy; mutating it has no effect on the run.
         *
         * @return a copy of the run attributes
         */
        public CellAttributes getAttributes() {
            return new CellAttributes(attributes);
        }

        /**
         * Package-private accessor that returns the run's own attributes
         * without copying, for internal read-only use (e.g. layout).
         *
         * @return the run attributes (do not mutate)
         */
        CellAttributes attributes() {
            return attributes;
        }

        @Override
        public boolean equals(final Object rhs) {
            if (!(rhs instanceof Run that)) {
                return false;
            }
            return text.equals(that.text)
                && Objects.equals(imagePath, that.imagePath)
                && Objects.equals(table, that.table)
                && attributes.equals(that.attributes);
        }

        @Override
        public int hashCode() {
            return Objects.hash(text, attributes, imagePath, table);
        }

        @Override
        public String toString() {
            return "Run(" + text + ", " + attributes + ")";
        }
    }

    // ------------------------------------------------------------------------
    // Inner class: Table -----------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * A table is an immutable grid of {@link RichText} cells, displayed as a
     * standalone block.  It only describes content and intent (column
     * alignment and leading header rows); column widths, cell wrapping and
     * borders are computed by {@link RichTextLayout} for the available width.
     */
    public static final class Table {

        /**
         * Horizontal alignment of a column.
         */
        public enum Alignment {
            /**
             * Align to the left edge (the default).
             */
            LEFT,

            /**
             * Center in the column.
             */
            CENTER,

            /**
             * Align to the right edge.
             */
            RIGHT
        }

        private final List<List<RichText>> rows;
        private final List<Alignment> alignments;
        private final int headerRows;
        private final int columnCount;

        private Table(final List<List<RichText>> rows,
                final List<Alignment> alignments, final int headerRows) {
            List<List<RichText>> copy = new ArrayList<>();
            int columns = 0;
            for (List<RichText> row : rows) {
                copy.add(List.copyOf(row));
                columns = Math.max(columns, row.size());
            }
            this.rows = Collections.unmodifiableList(copy);
            this.columnCount = columns;
            this.alignments = List.copyOf(alignments);
            this.headerRows = Math.min(Math.max(0, headerRows), copy.size());
        }

        /**
         * Get a new {@link Table.Builder}.
         *
         * @return a new table builder
         */
        public static Table.Builder builder() {
            return new Table.Builder();
        }

        /**
         * Get the rows, read-only.  Rows may have fewer cells than
         * {@link #getColumnCount()}; missing cells are displayed empty.
         *
         * @return an unmodifiable list of rows of cells
         */
        public List<List<RichText>> getRows() {
            return rows;
        }

        /**
         * Get the number of columns: the length of the longest row.
         *
         * @return the column count
         */
        public int getColumnCount() {
            return columnCount;
        }

        /**
         * Get the alignment of a column.
         *
         * @param column zero-based column index
         * @return the alignment, LEFT when none was set
         */
        public Alignment getAlignment(final int column) {
            if (column >= 0 && column < alignments.size()
                && alignments.get(column) != null) {
                return alignments.get(column);
            }
            return Alignment.LEFT;
        }

        /**
         * Get the number of leading header rows, which are separated from
         * the body by a rule.
         *
         * @return the header row count
         */
        public int getHeaderRows() {
            return headerRows;
        }

        /**
         * Get the plain text: one line per row, cells separated by tabs.
         * Line feeds inside cells become spaces, so the text has exactly one
         * line per row.
         *
         * @return the plain text of the table
         */
        public String getPlainText() {
            StringBuilder sb = new StringBuilder();
            for (int r = 0; r < rows.size(); r++) {
                if (r > 0) {
                    sb.append('\n');
                }
                List<RichText> row = rows.get(r);
                for (int c = 0; c < row.size(); c++) {
                    if (c > 0) {
                        sb.append('\t');
                    }
                    sb.append(row.get(c).getPlainText()
                        .replace("\r\n", " ").replace('\n', ' ')
                        .replace('\r', ' '));
                }
            }
            return sb.toString();
        }

        @Override
        public boolean equals(final Object rhs) {
            if (!(rhs instanceof Table that)) {
                return false;
            }
            if (headerRows != that.headerRows || !rows.equals(that.rows)) {
                return false;
            }
            for (int c = 0; c < Math.max(columnCount, that.columnCount);
                 c++) {
                if (getAlignment(c) != that.getAlignment(c)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            List<Alignment> effective = new ArrayList<>();
            for (int c = 0; c < columnCount; c++) {
                effective.add(getAlignment(c));
            }
            return Objects.hash(rows, effective, headerRows);
        }

        @Override
        public String toString() {
            return "Table(" + rows + ", " + alignments + ", header="
                + headerRows + ")";
        }

        /**
         * Builder for a {@link Table}.
         *
         * <pre>{@code
         * RichText.Table table = RichText.Table.builder()
         *     .alignment(1, RichText.Table.Alignment.RIGHT)
         *     .headerRows(1)
         *     .row(RichText.builder().append("Name").build(),
         *          RichText.builder().append("Qty").build())
         *     .row("apple", "3")
         *     .build();
         * }</pre>
         */
        public static final class Builder {

            private final List<List<RichText>> rows = new ArrayList<>();
            private final List<Alignment> alignments = new ArrayList<>();
            private int headerRows = 0;

            /**
             * Use {@link Table#builder()}.
             */
            private Builder() {
            }

            /**
             * Append a row of cells.
             *
             * @param cells the cells (null cells are empty)
             * @return this builder
             */
            public Builder row(final List<RichText> cells) {
                List<RichText> row = new ArrayList<>();
                for (RichText cell : cells) {
                    row.add(cell == null ? RichText.builder().build() : cell);
                }
                rows.add(row);
                return this;
            }

            /**
             * Append a row of cells.
             *
             * @param cells the cells (null cells are empty)
             * @return this builder
             */
            public Builder row(final RichText... cells) {
                return row(java.util.Arrays.asList(cells));
            }

            /**
             * Append a row of plain-text cells with default attributes.
             *
             * @param cells the cell texts (null cells are empty)
             * @return this builder
             */
            public Builder row(final String... cells) {
                List<RichText> row = new ArrayList<>();
                for (String cell : cells) {
                    row.add(RichText.builder().append(cell).build());
                }
                return row(row);
            }

            /**
             * Set the alignment of a column.
             *
             * @param column zero-based column index
             * @param alignment the alignment (null means LEFT)
             * @return this builder
             */
            public Builder alignment(final int column,
                    final Alignment alignment) {
                if (column < 0) {
                    throw new IllegalArgumentException("column < 0");
                }
                while (alignments.size() <= column) {
                    alignments.add(Alignment.LEFT);
                }
                alignments.set(column,
                    alignment == null ? Alignment.LEFT : alignment);
                return this;
            }

            /**
             * Set the number of leading header rows.
             *
             * @param count header row count (clamped to the row count)
             * @return this builder
             */
            public Builder headerRows(final int count) {
                headerRows = count;
                return this;
            }

            /**
             * Build the table.
             *
             * @return a new, immutable table
             */
            public Table build() {
                return new Table(rows, alignments, headerRows);
            }
        }
    }

    // ------------------------------------------------------------------------
    // Variables --------------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * The runs, in order.  Unmodifiable.
     */
    private final List<Run> runs;

    // ------------------------------------------------------------------------
    // Constructors -----------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Package-private constructor.  Use {@link #builder()} or one of the
     * parsers to obtain a {@code RichText}.
     *
     * @param runs the runs (already merged); wrapped unmodifiable
     */
    RichText(final List<Run> runs) {
        this.runs = Collections.unmodifiableList(new ArrayList<>(runs));
    }

    // ------------------------------------------------------------------------
    // Public API -------------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Get the runs of this rich text, read-only.
     *
     * @return an unmodifiable list of runs
     */
    public List<Run> getRuns() {
        return runs;
    }

    /**
     * Return true if this rich text contains neither text nor image or table
     * blocks.
     *
     * @return true if there are no text characters, images or tables
     */
    public boolean isEmpty() {
        for (Run run : runs) {
            if (run.isImage() || run.isTable() || !run.getText().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Get the plain text (all run text, image alternative text and table plain
     * text concatenated, without styling).
     *
     * @return the concatenated text of every run
     */
    public String getPlainText() {
        StringBuilder sb = new StringBuilder();
        for (Run run : runs) {
            sb.append(run.getText());
        }
        return sb.toString();
    }

    /**
     * Get a new {@link Builder} instance.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean equals(final Object rhs) {
        if (!(rhs instanceof RichText that)) {
            return false;
        }
        return runs.equals(that.runs);
    }

    @Override
    public int hashCode() {
        return runs.hashCode();
    }

    @Override
    public String toString() {
        return "RichText" + runs;
    }

    // ------------------------------------------------------------------------
    // Builder ----------------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Builder provides a convenient, fluent API for assembling a
     * {@link RichText} programmatically.
     *
     * <pre>{@code
     * RichText text = RichText.builder()
     *     .append("Build: ")
     *     .append("successful",
     *         CellAttributes.builder()
     *             .bold(true)
     *             .foreColorRGB(0x32CD70)
     *             .build())
     *     .append("\nDocumentation: ")
     *     .link("Casciian repository",
     *         "https://github.com/crramirez/casciian")
     *     .build();
     * }</pre>
     *
     * <p>
     * The builder keeps a stack of active styles so temporary styles can be
     * nested with {@link #push(CellAttributes)} / {@link #pop()}; text appended
     * without explicit attributes uses the style currently on top of the
     * stack.
     * </p>
     */
    public static final class Builder {

        /**
         * The runs collected so far. Adjacent text runs with equal attributes
         * are merged; image and table runs always remain distinct.
         */
        private final List<Run> runs = new ArrayList<>();

        /**
         * Stack of active styles.  The bottom of the stack is the default
         * style; {@link #push(CellAttributes)} adds a temporary style.
         */
        private final Deque<CellAttributes> styles = new ArrayDeque<>();

        /**
         * Public constructor.
         */
        public Builder() {
            styles.push(defaultAttributes());
        }

        /**
         * Append plain text using the current (top-of-stack) style.
         *
         * @param text the text to append
         * @return this builder
         */
        public Builder append(final String text) {
            return append(text, styles.peek());
        }

        /**
         * Append a model, preserving image and table blocks and styles.
         *
         * @param text the model to append
         * @return this builder
         */
        public Builder appendRichText(final RichText text) {
            if (text != null) {
                for (Run run : text.getRuns()) {
                    if (run.isImage()) {
                        image(run.getImagePath(), run.getText(),
                            run.getAttributes());
                    } else if (run.isTable()) {
                        table(run.getTable(), run.getAttributes());
                    } else {
                        append(run.getText(), run.getAttributes());
                    }
                }
            }
            return this;
        }

        /**
         * Append a standalone image using the current style. Images are loaded
         * by the displaying widget, not by this builder.
         *
         * @param path image file path (not null)
         * @param alt alternative text, used when the image cannot be loaded
         * @return this builder
         */
        public Builder image(final String path, final String alt) {
            return image(path, alt, styles.peek());
        }

        /**
         * Append a standalone image with explicit alternative-text attributes.
         *
         * @param path image file path (not null)
         * @param alt alternative text (null means empty)
         * @param attributes image and alternative-text attributes
         * @return this builder
         */
        public Builder image(final String path, final String alt,
                final CellAttributes attributes) {
            runs.add(new Run(alt, attributes == null
                ? defaultAttributes() : attributes,
                Objects.requireNonNull(path, "path"), null));
            return this;
        }

        /**
         * Append a standalone table block whose borders and cell padding use
         * the current style.  Cell content keeps its own attributes.
         *
         * @param table the table (not null)
         * @return this builder
         */
        public Builder table(final Table table) {
            return table(table, styles.peek());
        }

        /**
         * Append a standalone table block with explicit border attributes.
         *
         * @param table the table (not null)
         * @param attributes border and cell padding attributes
         * @return this builder
         */
        public Builder table(final Table table,
                final CellAttributes attributes) {
            Objects.requireNonNull(table, "table");
            runs.add(new Run(table.getPlainText(), attributes == null
                ? defaultAttributes() : attributes, null, table));
            return this;
        }

        /**
         * Append text with the given attributes.
         *
         * @param text the text to append
         * @param attributes the attributes for the text
         * @return this builder
         */
        public Builder append(final String text,
            final CellAttributes attributes) {

            if (text == null || text.isEmpty()) {
                return this;
            }
            CellAttributes attr = (attributes == null)
                ? defaultAttributes() : attributes;
            addRun(text, attr);
            return this;
        }

        /**
         * Append a hyperlink using the current style plus a single underline
         * and the given URI.
         *
         * @param text the visible link text
         * @param uri the OSC 8 hyperlink URI
         * @return this builder
         */
        public Builder link(final String text, final String uri) {
            CellAttributes attr = new CellAttributes(styles.peek());
            attr.setUnderlineStyle(CellAttributes.UNDERLINE_STYLE_SINGLE);
            attr.setHyperlink(uri);
            return append(text, attr);
        }

        /**
         * Append a hyperlink with explicit attributes and the given URI.
         *
         * @param text the visible link text
         * @param uri the OSC 8 hyperlink URI
         * @param attributes the base attributes (hyperlink is added on top)
         * @return this builder
         */
        public Builder link(final String text, final String uri,
            final CellAttributes attributes) {

            CellAttributes attr = (attributes == null)
                ? defaultAttributes() : new CellAttributes(attributes);
            attr.setHyperlink(uri);
            return append(text, attr);
        }

        /**
         * Push a temporary style scope.  Text appended with {@link
         * #append(String)} until the matching {@link #pop()} uses these
         * attributes.
         *
         * @param attributes the attributes for the new scope
         * @return this builder
         */
        public Builder push(final CellAttributes attributes) {
            styles.push((attributes == null)
                ? defaultAttributes() : new CellAttributes(attributes));
            return this;
        }

        /**
         * Pop the most recently pushed style scope.  The default (bottom)
         * scope is never popped.
         *
         * @return this builder
         */
        public Builder pop() {
            if (styles.size() > 1) {
                styles.pop();
            }
            return this;
        }

        /**
         * Build the {@link RichText}.
         *
         * @return a new, effectively immutable RichText
         */
        public RichText build() {
            return new RichText(runs);
        }

        /**
         * Add a run, merging with the previous run when the attributes are
         * equivalent.
         *
         * @param text the run text
         * @param attributes the run attributes
         */
        private void addRun(final String text,
            final CellAttributes attributes) {

            if (!runs.isEmpty()) {
                Run last = runs.get(runs.size() - 1);
                if (!last.isImage() && !last.isTable()
                    && last.attributes().equals(attributes)) {
                    runs.set(runs.size() - 1,
                        new Run(last.getText() + text, attributes));
                    return;
                }
            }
            runs.add(new Run(text, attributes));
        }
    }

    // ------------------------------------------------------------------------
    // Helpers ----------------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Create a default CellAttributes with both foreground and background
     * marked as the terminal/widget default color.
     *
     * @return a fresh default CellAttributes
     */
    static CellAttributes defaultAttributes() {
        CellAttributes attr = new CellAttributes();
        attr.setDefaultColor(true, true);
        attr.setDefaultColor(false, true);
        return attr;
    }
}
