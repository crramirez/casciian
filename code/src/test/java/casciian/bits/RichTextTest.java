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

import java.util.List;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link RichText} and its {@link RichText.Builder}.
 */
class RichTextTest {

    // -----------------------------------------------------------------------
    // Builder basics
    // -----------------------------------------------------------------------

    @Test
    void testEmptyBuilder() {
        RichText text = RichText.builder().build();
        assertTrue(text.getRuns().isEmpty());
        assertTrue(text.isEmpty());
        assertEquals("", text.getPlainText());
    }

    @Test
    void testAppendPlainText() {
        RichText text = RichText.builder()
            .append("Hello ")
            .append("world")
            .build();
        // Same (default) attributes so runs are merged.
        assertEquals(1, text.getRuns().size());
        assertEquals("Hello world", text.getPlainText());
    }

    @Test
    void testAppendEmptyIgnored() {
        RichText text = RichText.builder()
            .append("")
            .append(null)
            .append("x")
            .build();
        assertEquals(1, text.getRuns().size());
        assertEquals("x", text.getPlainText());
    }

    @Test
    void testAdjacentEqualAttributesMerged() {
        CellAttributes bold = CellAttributes.builder().bold(true).build();
        RichText text = RichText.builder()
            .append("a", bold)
            .append("b", bold)
            .build();
        assertEquals(1, text.getRuns().size());
        assertEquals("ab", text.getRuns().get(0).getText());
        assertTrue(text.getRuns().get(0).getAttributes().isBold());
    }

    @Test
    void testDifferentAttributesNotMerged() {
        CellAttributes bold = CellAttributes.builder().bold(true).build();
        RichText text = RichText.builder()
            .append("a")
            .append("b", bold)
            .build();
        assertEquals(2, text.getRuns().size());
        assertFalse(text.getRuns().get(0).getAttributes().isBold());
        assertTrue(text.getRuns().get(1).getAttributes().isBold());
    }

    // -----------------------------------------------------------------------
    // Immutability / defensive copies
    // -----------------------------------------------------------------------

    @Test
    void testRunsListIsReadOnly() {
        RichText text = RichText.builder().append("x").build();
        assertThrows(UnsupportedOperationException.class,
            () -> text.getRuns().clear());
    }

    @Test
    void testAttributesDefensivelyCopiedIn() {
        CellAttributes attr = CellAttributes.builder().bold(true).build();
        RichText text = RichText.builder().append("x", attr).build();
        // Mutating the source after building must not affect the run.
        attr.setBold(false);
        assertTrue(text.getRuns().get(0).getAttributes().isBold());
    }

    @Test
    void testAttributesDefensivelyCopiedOut() {
        RichText text = RichText.builder()
            .append("x", CellAttributes.builder().bold(true).build())
            .build();
        RichText.Run run = text.getRuns().get(0);
        run.getAttributes().setBold(false);
        // The run's own attributes are unchanged.
        assertTrue(run.getAttributes().isBold());
    }

    // -----------------------------------------------------------------------
    // Hyperlinks
    // -----------------------------------------------------------------------

    @Test
    void testLink() {
        RichText text = RichText.builder()
            .link("Casciian repository",
                "https://github.com/crramirez/casciian")
            .build();
        assertEquals(1, text.getRuns().size());
        CellAttributes attr = text.getRuns().get(0).getAttributes();
        assertEquals("https://github.com/crramirez/casciian",
            attr.getHyperlink());
        assertTrue(attr.isHyperlink());
    }

    // -----------------------------------------------------------------------
    // Nested temporary styles
    // -----------------------------------------------------------------------

    @Test
    void testPushPopScopes() {
        CellAttributes bold = CellAttributes.builder().bold(true).build();
        RichText text = RichText.builder()
            .append("normal ")
            .push(bold)
            .append("bold")
            .pop()
            .append(" normal")
            .build();
        List<RichText.Run> runs = text.getRuns();
        assertEquals(3, runs.size());
        assertFalse(runs.get(0).getAttributes().isBold());
        assertTrue(runs.get(1).getAttributes().isBold());
        assertFalse(runs.get(2).getAttributes().isBold());
    }

    @Test
    void testPopOnDefaultScopeIsSafe() {
        RichText text = RichText.builder()
            .pop().pop()
            .append("x")
            .build();
        assertEquals("x", text.getPlainText());
    }

    // -----------------------------------------------------------------------
    // Layout (RichText -> Cells) via RichTextLayout.layout
    // -----------------------------------------------------------------------

    @Test
    void testLayoutWraps() {
        RichText text = RichText.builder().append("ABCDE").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 3);
        assertEquals(2, lines.size());
        assertEquals("ABC", cellsToString(lines.get(0)));
        assertEquals("DE", cellsToString(lines.get(1)));
    }

    @Test
    void testWordWrapKeepsEmojiPaddingAndCombiningMarksWithTheirBase() {
        RichText text = RichText.builder().append("a ⚙️e\u0301!").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 5, true,
            run -> null);

        assertThat(lines).extracting(RichTextLayout.Line::getWidth)
            .containsExactly(1, 4);
        List<Cell> word = lines.get(1).getCells();
        assertThat(word.get(0)).hasToString("⚙️");
        assertThat(word.get(2)).hasToString("e\u0301");
        assertThat(word.get(3).getChar()).isEqualTo('!');
    }

    @Test
    void testEmojiBoundariesNextToTextAndNewlines() {
        List<AnsiParser.Line> lines = AnsiParser.parse("👩‍💻1\n🇪🇸!", 3);
        assertThat(lines).extracting(AnsiParser.Line::getWidth)
            .containsExactly(3, 3);
        assertThat(lines.get(0).getCells().get(0)).hasToString("👩‍💻");
        assertThat(lines.get(0).getCells().get(2).getChar()).isEqualTo('1');
        assertThat(lines.get(1).getCells().get(0)).hasToString("🇪🇸");
    }

    @Test
    void testControlCharactersBreakClustersAndCannotBeEmbeddedInCells() {
        RichText text = RichText.builder()
            .append("\u0600\u001b[2J\u0600\nX\r\nY\u007f\u0301!")
            .build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 80);

        assertThat(lines).hasSize(3);
        assertThat(lines.get(0).getCells())
            .allSatisfy(cell -> assertThat(cell.toString()).doesNotContain("\u001b"))
            .extracting(Cell::getChar).contains((int) '[');
        assertThat(cellsToString(lines.get(1))).isEqualTo("X");
        assertThat(cellsToString(lines.get(2))).isEqualTo("Y!");
        assertThat(StringUtils.toComplexCells("\u0600\u001b\n"))
            .extracting(ComplexCell::toString)
            .containsExactly("\u0600", "\u001b", "\n");
    }

    @Test
    void testClustersSpanStyledRunsUsingFirstCodepointAttributes() {
        List<Cell> cells = AnsiParser.parse("e\033[31m\u0301!\033[0m👩"
            + "\033[31m‍💻\033[0m🇪\033[31m🇸?", 80)
            .get(0).getCells();

        assertThat(cells.get(0)).hasToString("e\u0301");
        assertThat(cells.get(0).isDefaultColor(true)).isTrue();
        assertThat(cells.get(1).getForeColor()).isEqualTo(Color.RED);
        assertThat(cells.get(2)).hasToString("👩‍💻");
        assertThat(cells.get(2).isDefaultColor(true)).isTrue();
        assertThat(cells.get(4)).hasToString("🇪🇸");
        assertThat(cells.get(4).isDefaultColor(true)).isTrue();
        assertThat(cells.get(6).getForeColor()).isEqualTo(Color.RED);
    }

    @Test
    void testClustersStopAtImageBlocks() {
        RichText text = RichText.builder().append("e")
            .image("path", "image").append("\u0301!").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 80);

        assertThat(lines).extracting(RichTextTest::cellsToString)
            .containsExactly("e", "image", "!");
    }

    @Test
    void testConsumedStyledRunsAreNotReplayedAfterIgnoredCharacters() {
        CellAttributes bold = CellAttributes.builder().bold(true).build();
        RichText text = RichText.builder().append("a")
            .append("\u0001\u0301", bold).build();
        assertThat(RichTextLayout.layout(text, 80))
            .extracting(RichTextTest::cellsToString).containsExactly("a");

        RichText withImage = RichText.builder().image("path", "image")
            .append("\n", bold).append("z").build();
        assertThat(RichTextLayout.layout(withImage, 80))
            .extracting(RichTextTest::cellsToString)
            .containsExactly("image", "z");
    }

    @Test
    void testOverwritingWideGlyphsAndPadding() {
        assertThat(AnsiParser.parse("⚙️\b!", 80).get(0).getCells())
            .extracting(Cell::getChar).containsExactly((int) ' ', (int) '!');
        assertThat(AnsiParser.parse("⚙️\r!", 80).get(0).getCells())
            .extracting(Cell::getChar).containsExactly((int) '!', (int) ' ');
        assertThat(AnsiParser.parse("a⚙️\b\t!", 80).get(0).getCells())
            .extracting(Cell::getChar)
            .containsExactly((int) 'a', 32, 32, 32, 32, 32, 32, 32, (int) '!');
        assertThat(AnsiParser.parse("a⚙️\r😀", 80).get(0).getCells())
            .extracting(Cell::getChar).containsExactly(0x1F600, 32, 32);
    }

    @Test
    void testSingleCodepointCellsKeepOrdinaryCellEquality() {
        Cell parsed = AnsiParser.parse("A", 80).get(0).getCells().get(0);
        Cell expected = new Cell('A', parsed);
        assertThat(parsed).isEqualTo(expected);
        assertThat(expected).isEqualTo(parsed);
        assertThat(parsed.hashCode()).isEqualTo(expected.hashCode());
    }

    @Test
    void testManyCarriageReturnUpdatesKeepLastValue() {
        RichText text = RichText.builder().append("progress\r".repeat(100_000)
            + "done    ").build();
        assertThat(RichTextLayout.layout(text, 80))
            .extracting(RichTextTest::cellsToString).containsExactly("done    ");
    }

    @Test
    void testLayoutWordWrapMovesWholeWords() {
        RichText text = RichText.builder()
            .append("hello ")
            .append("brave", CellAttributes.builder().bold(true).build())
            .append(" new world")
            .build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 8, true,
            run -> null);
        assertEquals(List.of("hello", "brave", "new", "world"),
            lines.stream().map(RichTextTest::cellsToString).toList());
        assertTrue(lines.get(1).getCells().get(0).isBold());
    }

    @Test
    void testLayoutWordWrapKeepsWordFillingLineAndDropsBreakSpace() {
        RichText text = RichText.builder().append("abc def ghi").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 7, true,
            run -> null);
        assertEquals(List.of("abc def", "ghi"),
            lines.stream().map(RichTextTest::cellsToString).toList());
    }

    @Test
    void testLayoutWordWrapPreservesTabAfterFullLine() {
        RichText text = RichText.builder().append("abc def\tghi").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 7, true,
            run -> null);
        assertEquals(List.of("abc def", "ghi"),
            lines.stream().map(RichTextTest::cellsToString).toList());
    }

    @Test
    void testLayoutWordWrapSplitsWordsLongerThanWidth() {
        RichText text = RichText.builder().append("ab abcdefgh").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 4, true,
            run -> null);
        assertEquals(List.of("ab", "abcd", "efgh"),
            lines.stream().map(RichTextTest::cellsToString).toList());
    }

    @Test
    void testLayoutWithoutWordWrapBreaksMidWord() {
        RichText text = RichText.builder().append("hello world").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 8);
        assertEquals(List.of("hello wo", "rld"),
            lines.stream().map(RichTextTest::cellsToString).toList());
    }

    @Test
    void testLayoutCarriesAttributes() {
        CellAttributes bold = CellAttributes.builder().bold(true).build();
        RichText text = RichText.builder()
            .append("a")
            .append("b", bold)
            .build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 80);
        List<Cell> cells = lines.get(0).getCells();
        assertFalse(cells.get(0).isBold());
        assertTrue(cells.get(1).isBold());
    }

    @Test
    void testLayoutNewlinesInRunText() {
        RichText text = RichText.builder().append("a\nb").build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 80);
        assertEquals(2, lines.size());
        assertEquals("a", cellsToString(lines.get(0)));
        assertEquals("b", cellsToString(lines.get(1)));
    }

    @Test
    void testLayoutEmptyAndInvalidInputs() {
        RichText empty = RichText.builder().build();
        assertThat(RichTextLayout.layout(null, 4)).isEmpty();
        assertThat(RichTextLayout.layout(null, 4, run -> null)).isEmpty();
        for (int width : new int[] {0, -1}) {
            assertThat(RichTextLayout.layout(empty, width)).isEmpty();
            assertThat(RichTextLayout.layout(empty, width, run -> null))
                .isEmpty();
        }
        List<RichTextLayout.Line> lines = RichTextLayout.layout(empty, 4);
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().getWidth()).isZero();
    }

    @Test
    void testLayoutControlCharactersAcrossStyledRuns() {
        RichText text = RichText.builder().append("abc\t")
            .append("\bX\rY\n", CellAttributes.builder().bold(true).build())
            .build();
        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 4);
        assertThat(lines).extracting(RichTextTest::cellsToString)
            .containsExactly("YbcX", "");
        assertThat(lines.getFirst().getWidth()).isEqualTo(4);
        assertThat(lines.getFirst().getCells().getFirst().isBold()).isTrue();
        assertThat(lines.getFirst().getCells().get(1).isBold()).isFalse();
        assertThat(lines.getFirst().getCells().getLast().isBold()).isTrue();
    }

    @Test
    void testLayoutWideCharactersAtWidthBoundary() {
        RichText text = RichText.builder().append("a界b").build();
        assertThat(RichTextLayout.layout(text, 2))
            .extracting(RichTextTest::cellsToString)
            .containsExactly("a", "界 ", "b");
        assertThat(RichTextLayout.layout(text, 1))
            .extracting(RichTextTest::cellsToString)
            .containsExactly("a", "界", "b");
    }

    @Test
    void testAnsiParseRetainsCompatibleLines() {
        String source = "ab\033[1;31m界\tX\rY\n";
        List<AnsiParser.Line> parsed = AnsiParser.parse(source, 4);
        List<RichTextLayout.Line> laidOut =
            RichTextLayout.layout(AnsiParser.toRichText(source), 4);
        assertThat(parsed).hasSameSizeAs(laidOut);
        for (int i = 0; i < parsed.size(); i++) {
            assertThat(parsed.get(i).getWidth())
                .isEqualTo(laidOut.get(i).getWidth());
            assertThat(parsed.get(i).getCells())
                .containsExactlyElementsOf(laidOut.get(i).getCells());
        }
    }

    // -----------------------------------------------------------------------
    // Tables
    // -----------------------------------------------------------------------

    @Test
    void testTableLayoutRepeatsMarginAndAbsorbsBlockNewline() {
        RichText.Table table = RichText.Table.builder()
            .headerRows(1)
            .alignment(1, RichText.Table.Alignment.RIGHT)
            .row("Name", "Qty")
            .row("kiwi", "12")
            .build();
        RichText text = RichText.builder()
            .append("top\n> ")
            .table(table)
            .append("\nafter")
            .build();

        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 80);

        assertThat(lines).extracting(RichTextTest::cellsToString)
            .containsExactly(
                "top",
                "> \u250c\u2500\u2500\u2500\u2500\u2500\u2500\u252c"
                    + "\u2500\u2500\u2500\u2500\u2500\u2510",
                "> \u2502 Name \u2502 Qty \u2502",
                "> \u251c\u2500\u2500\u2500\u2500\u2500\u2500\u253c"
                    + "\u2500\u2500\u2500\u2500\u2500\u2524",
                "> \u2502 kiwi \u2502  12 \u2502",
                "> \u2514\u2500\u2500\u2500\u2500\u2500\u2500\u2534"
                    + "\u2500\u2500\u2500\u2500\u2500\u2518",
                "after");
        assertThat(lines).extracting(RichTextLayout.Line::getSourceLine)
            .containsExactly(0, 1, 1, 2, 2, 2, 3);
        assertThat(text.getPlainText())
            .isEqualTo("top\n> Name\tQty\nkiwi\t12\nafter");
    }

    @Test
    void testTableWithoutColumnsKeepsSourceLines() {
        RichText.Table table = RichText.Table.builder()
            .row(List.<RichText>of()).row(List.<RichText>of())
            .row(List.<RichText>of()).build();
        RichText text = RichText.builder()
            .append("a\n").table(table).append("\nz").build();

        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 80);

        assertThat(lines).extracting(RichTextTest::cellsToString)
            .containsExactly("a", "z");
        assertThat(lines).extracting(RichTextLayout.Line::getSourceLine)
            .containsExactly(0, 4);
        assertThat(text.getPlainText()).isEqualTo("a\n\n\n\nz");
    }

    @Test
    void testEmptyTableFlushesBufferedTextBeforeAdvancingSourceLine() {
        RichText.Table table = RichText.Table.builder()
            .row(List.<RichText>of()).row(List.<RichText>of()).build();
        RichText text = RichText.builder().append("prefix").table(table)
            .append("\nafter").build();

        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 80);

        assertThat(lines).extracting(RichTextTest::cellsToString)
            .containsExactly("prefix", "after");
        assertThat(lines).extracting(RichTextLayout.Line::getSourceLine)
            .containsExactly(0, 2);
    }

    @Test
    void testTableColumnsShrinkAndWrapToTheAvailableWidth() {
        RichText.Table table = RichText.Table.builder()
            .row("short", "a much longer cell that has to wrap")
            .row("x", "")
            .build();
        RichText text = RichText.builder().table(table).build();

        for (int width = 12; width <= 50; width++) {
            final int limit = width;
            List<RichTextLayout.Line> lines = RichTextLayout.layout(text,
                limit);
            assertThat(lines).allSatisfy(line ->
                assertThat(line.getWidth()).isLessThanOrEqualTo(limit));
            assertThat(lines).extracting(RichTextLayout.Line::getWidth)
                .containsOnly(lines.get(0).getWidth());
        }
        assertThat(RichTextLayout.layout(text, 20))
            .extracting(RichTextTest::cellsToString)
            .contains("\u2502 short \u2502 a much   \u2502");
    }

    @Test
    void testNestedTableStructuralMinimumIsPreservedWhenShrinking() {
        RichText nestedCell = RichText.builder().table(
            RichText.Table.builder().row("x").build()).build();
        RichText.Table table = RichText.Table.builder()
            .row(nestedCell, RichText.builder().append("xxxxx").build())
            .build();

        List<RichTextLayout.Line> lines = RichTextLayout.layout(
            RichText.builder().table(table).build(), 13);

        assertThat(lines).allSatisfy(line ->
            assertThat(line.getWidth()).isLessThanOrEqualTo(13));
        assertThat(lines).extracting(RichTextTest::cellsToString)
            .anyMatch(line -> line.contains("\u250c\u2500\u2500\u2500\u2510"));
    }

    @Test
    void testImageAlternativeTextDoesNotAddToNestedTableWidth() {
        RichText firstCell = RichText.builder().image("image", "x")
            .append("\n").table(
                RichText.Table.builder().row("x").build()).build();
        RichText secondCell = RichText.builder()
            .image("image", "x".repeat(100)).append("\n").table(
                RichText.Table.builder().row("x").build()).build();
        RichText text = RichText.builder().table(
            RichText.Table.builder().row(firstCell, secondCell).build())
            .build();

        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 17);

        assertThat(lines).allSatisfy(line ->
            assertThat(line.getWidth()).isLessThanOrEqualTo(17));
    }

    @Test
    void testNestedTableSizingHandlesDeepNesting() {
        RichText nestedCell = RichText.builder().append("x").build();
        for (int i = 0; i < 24; i++) {
            nestedCell = RichText.builder().table(
                RichText.Table.builder().row(nestedCell).build()).build();
        }
        RichText text = RichText.builder().table(
            RichText.Table.builder().row(nestedCell).build()).build();

        List<RichTextLayout.Line> lines = RichTextLayout.layout(text, 128);

        assertThat(lines).isNotEmpty();
        assertThat(lines).allSatisfy(line ->
            assertThat(line.getWidth()).isLessThanOrEqualTo(128));
    }

    @Test
    void testTableRunsAreDistinctAndKeepBorderAttributes() {
        RichText.Table table = RichText.Table.builder().row("a").build();
        CellAttributes border = CellAttributes.builder().bold(true).build();
        RichText text = RichText.builder()
            .table(table, border).table(table, border).build();

        assertThat(text.getRuns()).hasSize(2);
        assertThat(text.isEmpty()).isFalse();
        assertThat(text.getRuns().get(0).getTable()).isEqualTo(
            RichText.Table.builder().row("a").build());
        assertThat(RichText.builder().appendRichText(text).build())
            .isEqualTo(text);
        assertTrue(RichTextLayout.layout(text, 80).get(0).getCells()
            .get(0).isBold());
    }

    // -----------------------------------------------------------------------
    // equals / hashCode
    // -----------------------------------------------------------------------

    @Test
    void testEqualsAndHashCode() {
        RichText a = RichText.builder().append("x").build();
        RichText b = RichText.builder().append("x").build();
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static String cellsToString(final RichTextLayout.Line line) {
        StringBuilder sb = new StringBuilder();
        for (Cell cell : line.getCells()) {
            sb.appendCodePoint(cell.getChar());
        }
        return sb.toString();
    }
}
