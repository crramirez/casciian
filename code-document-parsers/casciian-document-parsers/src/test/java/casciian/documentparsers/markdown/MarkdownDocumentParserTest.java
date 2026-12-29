/*
 * Casciian Document Parsers add-on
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
package casciian.documentparsers.markdown;

import casciian.bits.Cell;
import casciian.bits.CellAttributes;
import casciian.bits.RichText;
import casciian.bits.RichTextLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Black-box tests for {@link MarkdownDocumentParser}: Markdown is parsed into
 * {@link RichText} and checked through its runs and its laid-out lines.
 */
class MarkdownDocumentParserTest {

    private final MarkdownDocumentParser parser = new MarkdownDocumentParser();

    @TempDir
    Path tempDir;

    @Test
    void inlineStylesBecomeCellAttributes() {
        RichText text = parser.parse(
            "**bold** *italic* ~~gone~~ `code` [link](https://example.com)",
            null);

        assertThat(attributesOf(text, "bold").isBold()).isTrue();
        assertThat(attributesOf(text, "italic").isItalic()).isTrue();
        assertThat(attributesOf(text, "gone").isStrikethrough()).isTrue();
        CellAttributes code = attributesOf(text, "code");
        assertThat(code.isDefaultColor(false)).isFalse();
        CellAttributes link = attributesOf(text, "link");
        assertThat(link.getHyperlink()).isEqualTo("https://example.com");
        assertThat(link.isUnderline()).isTrue();
        assertThat(text.getPlainText())
            .isEqualTo("bold italic gone code link");
    }

    @Test
    void relativeLinksResolveAgainstTheBaseDirectoryAndKeepSuffixes() {
        Path base = tempDir.resolve("docs");
        String destination = "guides/next%20page.md?mode=print#section";

        RichText text = parser.parse("[guide](" + destination + ")", base);

        assertThat(attributesOf(text, "guide").getHyperlink())
            .isEqualTo(base.toAbsolutePath().resolve("guides/next page.md")
                .toUri() + "?mode=print#section");
        RichText absolute = parser.parse(
            "[web](https://example.com/guide?q=1#top)", base);
        assertThat(attributesOf(absolute, "web").getHyperlink())
            .isEqualTo("https://example.com/guide?q=1#top");
    }

    @Test
    void headingsAreBoldAndTopLevelsAreUnderlined() {
        RichText text = parser.parse("# Title\n\n## Sub\n\n### Third\n\nBody",
            null);

        assertThat(lines(text)).containsExactly("Title", "\u2550".repeat(5),
            "", "Sub", "\u2500".repeat(3), "", "Third", "", "Body");
        assertThat(attributesOf(text, "Third").isBold()).isTrue();
    }

    @Test
    void lineBreaksFollowMarkdownSemantics() {
        RichText text = parser.parse("soft\nbreak\\\nhard", null);

        assertThat(lines(text)).containsExactly("soft break", "hard");
    }

    @Test
    void manySoftBreaksAreRenderedAsOnePlainTextSequence() {
        int wordCount = 2500;
        String markdown = "word\n".repeat(wordCount);
        String expected = "word ".repeat(wordCount - 1) + "word";

        assertThat(parser.parse(markdown, null).getPlainText())
            .isEqualTo(expected);
    }

    @Test
    void nestedAndOrderedListsAreIndented() {
        String markdown = """
            - one
            - two
              - nested
                1. deep
            - [x] done
            - [ ] todo

            3. three
            4. four
            """;

        assertThat(lines(parser.parse(markdown, null))).containsExactly(
            "\u2022 one",
            "\u2022 two",
            "  \u25e6 nested",
            "    1. deep",
            "\u2022 [x] done",
            "\u2022 [ ] todo",
            "",
            "3. three",
            "4. four");
    }

    @Test
    void nestedOrderedListsKeepIndependentNumbers() {
        String markdown = """
            4. outer
            5. second
               7. inner
               8. next
            6. third
            """;

        assertThat(lines(parser.parse(markdown, null))).containsExactly(
            "4. outer", "5. second 7. inner 8. next", "6. third");
    }

    @Test
    void looseListItemsAreSeparatedByBlankLines() {
        assertThat(lines(parser.parse("- a\n\n- b\n", null)))
            .containsExactly("\u2022 a", "", "\u2022 b");
    }

    @Test
    void blockQuotesArePrefixedWithABar() {
        String markdown = "before\n\n> first\n>\n> second\n\nafter";

        assertThat(lines(parser.parse(markdown, null))).containsExactly(
            "before", "", "\u2502 first", "\u2502", "\u2502 second", "",
            "after");
    }

    @Test
    void codeBlocksArePaddedPanelsWithExpandedTabs() {
        RichText text = parser.parse("```\nab\n\tc\n```", null);

        assertThat(lines(text)).containsExactly(" ab    ", "     c ");
    }

    @Test
    void tablesAreDrawnWithBordersAndAlignment() {
        String markdown = """
            | Name | Qty | Mid |
            |:-----|----:|:---:|
            | apple | 3 | x |
            | kiwi | 12 | yy |
            """;

        RichText text = parser.parse(markdown, null);

        assertThat(lines(text)).containsExactly(
            "\u250c\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u252c"
                + "\u2500\u2500\u2500\u2500\u2500\u252c"
                + "\u2500\u2500\u2500\u2500\u2500\u2510",
            "\u2502 Name  \u2502 Qty \u2502 Mid \u2502",
            "\u251c\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u253c"
                + "\u2500\u2500\u2500\u2500\u2500\u253c"
                + "\u2500\u2500\u2500\u2500\u2500\u2524",
            "\u2502 apple \u2502   3 \u2502  x  \u2502",
            "\u2502 kiwi  \u2502  12 \u2502 yy  \u2502",
            "\u2514\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2534"
                + "\u2500\u2500\u2500\u2500\u2500\u2534"
                + "\u2500\u2500\u2500\u2500\u2500\u2518");
        RichText.Table table = tables(text).get(0);
        assertThat(table.getHeaderRows()).isEqualTo(1);
        assertThat(table.getAlignment(1))
            .isEqualTo(RichText.Table.Alignment.RIGHT);
        assertThat(attributesOf(table.getRows().get(0).get(0), "Name")
            .isBold()).isTrue();
        assertThat(attributesOf(table.getRows().get(1).get(0), "apple")
            .isBold()).isFalse();
    }

    @Test
    void tablesWrapCellsToFitTheDisplayWidth() {
        RichText text = parser.parse("""
            | Item | Description |
            |------|-------------|
            | a | one two three four |
            """, null);

        assertThat(toStrings(RichTextLayout.layout(text, 20))).containsExactly(
            "\u250c" + "\u2500".repeat(6) + "\u252c"
                + "\u2500".repeat(11) + "\u2510",
            "\u2502 Item \u2502 Descripti \u2502",
            "\u2502      \u2502 on        \u2502",
            "\u251c" + "\u2500".repeat(6) + "\u253c"
                + "\u2500".repeat(11) + "\u2524",
            "\u2502 a    \u2502 one two   \u2502",
            "\u2502      \u2502 three     \u2502",
            "\u2502      \u2502 four      \u2502",
            "\u2514" + "\u2500".repeat(6) + "\u2534"
                + "\u2500".repeat(11) + "\u2518");
    }

    @Test
    void tablesInsideBlockQuotesKeepTheQuoteBar() {
        RichText text = parser.parse("""
            > | A |
            > |---|
            > | b |

            after
            """, null);

        assertThat(lines(text)).containsExactly(
            "\u2502 \u250c\u2500\u2500\u2500\u2510",
            "\u2502 \u2502 A \u2502",
            "\u2502 \u251c\u2500\u2500\u2500\u2524",
            "\u2502 \u2502 b \u2502",
            "\u2502 \u2514\u2500\u2500\u2500\u2518",
            "",
            "after");
    }

    @Test
    void tablesStartingAListItemDoNotRepeatTheMarker() {
        RichText text = parser.parse("""
            - | q |
              |---|
              | 1 |
            """, null);

        assertThat(lines(text)).containsExactly(
            "\u2022 ",
            "  \u250c\u2500\u2500\u2500\u2510",
            "  \u2502 q \u2502",
            "  \u251c\u2500\u2500\u2500\u2524",
            "  \u2502 1 \u2502",
            "  \u2514\u2500\u2500\u2500\u2518");
    }

    @Test
    void imagesAreResolvedAgainstTheBaseDirectory() {
        Path base = tempDir.toAbsolutePath();
        RichText text = parser.parse("Intro\n\n"
            + "![The logo](img/my%20logo.png \"title\")\n\n"
            + "![](/abs/pic.png)\n\nAfter", base);

        assertThat(images(text)).containsExactly(
            base.resolve("img/my logo.png").toString(),
            Path.of("/abs/pic.png").toString());
        assertThat(text.getRuns().stream().filter(RichText.Run::isImage)
            .map(RichText.Run::getText))
            .containsExactly("[The logo]", "[pic.png]");
        assertThat(linesWithImages(text)).containsExactly(
            "Intro", "", "<image>", "", "<image>", "", "After");
    }

    @Test
    void htmlImagesAreSupportedAndOtherTagsDropped() {
        RichText text = parser.parse(
            "<p align=\"center\"><img src='badge.png' alt=\"Badge\"> "
                + "a &amp; b<br>c</p>", Path.of("/docs"));

        assertThat(images(text)).containsExactly(
            Path.of("/docs/badge.png").toString());
        assertThat(linesWithImages(text))
            .containsExactly("<image>", "a & b", "c");
    }

    @Test
    void htmlTagsAndImageAttributesHandleQuotedAngleBracketsAndValues() {
        RichText image = parser.parse(
            "<img alt=\"A > B\" title=\"example src='wrong.png'\" "
                + "src=\"badge.png\">", tempDir);

        assertThat(images(image)).containsExactly(
            tempDir.toAbsolutePath().resolve("badge.png").toString());
        assertThat(image.getPlainText()).isEqualTo("[A > B]");

        RichText text = parser.parse(
            "before <span title=\"A > B\">visible</span> after", null);
        assertThat(text.getPlainText()).isEqualTo("before visible after");
    }

    @Test
    void htmlCommentsAreNotRendered() {
        RichText inline = parser.parse(
            "before<!-- hidden inline comment -->after", null);
        RichText block = parser.parse("<!-- hidden block comment -->", null);

        assertThat(inline.getPlainText()).isEqualTo("beforeafter");
        assertThat(block.getPlainText()).isEmpty();
    }

    @Test
    void htmlTagsHandleLongUnquotedAttributes() {
        String longAttribute = "x".repeat(100_000);
        RichText text = parser.parse(
            "<img src=\"badge.png\" alt=\"Badge\" title=" + longAttribute
                + ">before<br title=" + longAttribute
                + ">after<span title=" + longAttribute + ">visible</span>",
            tempDir);

        assertThat(images(text)).containsExactly(
            tempDir.toAbsolutePath().resolve("badge.png").toString());
        assertThat(text.getPlainText()).contains("before", "after", "visible");
    }

    @Test
    void remoteImagesBecomeHyperlinkedAlternativeText() {
        RichText text = parser.parse("![chart](https://example.com/c.png)",
            null);

        assertThat(images(text)).isEmpty();
        assertThat(text.getPlainText()).isEqualTo("[chart]");
        assertThat(attributesOf(text, "[chart]").getHyperlink())
            .isEqualTo("https://example.com/c.png");
    }

    @Test
    void protocolRelativeImagesRemainRemote() {
        RichText text = parser.parse("![badge](//example.com/badge.png)",
            tempDir);

        assertThat(images(text)).isEmpty();
        assertThat(attributesOf(text, "[badge]").getHyperlink())
            .isEqualTo("//example.com/badge.png");
    }

    @Test
    void htmlImageAttributesDoNotMatchDataAttributes() {
        RichText text = parser.parse(
            "<img data-src=\"large.png\" src=\"small.png\" "
                + "data-alt=\"Large\" alt=\"Small\">", tempDir);

        assertThat(images(text)).containsExactly(
            tempDir.toAbsolutePath().resolve("small.png").toString());
        assertThat(text.getPlainText()).contains("[Small]");
    }

    @Test
    void htmlBreaksSeparateWordsInsideTableCells() {
        RichText text = parser.parse("""
            | text |
            | --- |
            | first<br>second |
            """, null);

        assertThat(text.getPlainText()).contains("first second");
    }

    @Test
    void parsingAFileResolvesImagesNextToIt() throws IOException {
        Path docs = Files.createDirectories(tempDir.resolve("docs"));
        Path file = docs.resolve("README.md");
        Files.writeString(file, "# Doc\n\n![shot](shot.png)\n");

        RichText text = parser.parse(file);

        assertThat(images(text)).containsExactly(
            docs.toAbsolutePath().resolve("shot.png").toString());
    }

    @Test
    void streamsHonorTheMimeTypeCharset() throws IOException {
        byte[] latin1 = "caf\u00e9".getBytes(StandardCharsets.ISO_8859_1);

        RichText text = parser.parse(new ByteArrayInputStream(latin1),
            "text/markdown; charset=ISO-8859-1");

        assertThat(text.getPlainText()).isEqualTo("caf\u00e9");
    }

    @Test
    void leadingByteOrderMarkIsIgnored() {
        assertThat(lines(parser.parse("\ufeff# T", null)))
            .containsExactly("T", "\u2550");
    }

    // ------------------------------------------------------------------------

    private static CellAttributes attributesOf(final RichText text,
        final String fragment) {

        return text.getRuns().stream()
            .filter(run -> run.getText().contains(fragment))
            .findFirst()
            .orElseThrow(() -> new AssertionError("No run with " + fragment))
            .getAttributes();
    }

    private static List<RichText.Table> tables(final RichText text) {
        return text.getRuns().stream().filter(RichText.Run::isTable)
            .map(RichText.Run::getTable).toList();
    }

    private static List<String> images(final RichText text) {
        return text.getRuns().stream().filter(RichText.Run::isImage)
            .map(RichText.Run::getImagePath).toList();
    }

    private static List<String> lines(final RichText text) {
        return toStrings(RichTextLayout.layout(text, 80));
    }

    private static List<String> linesWithImages(final RichText text) {
        return toStrings(RichTextLayout.layout(text, 80, run -> {
            List<Cell> row = new ArrayList<>();
            for (char ch : "<image>".toCharArray()) {
                row.add(new Cell(ch));
            }
            return List.of(row);
        }));
    }

    private static List<String> toStrings(
        final List<RichTextLayout.Line> layout) {

        List<String> result = new ArrayList<>();
        for (RichTextLayout.Line line : layout) {
            StringBuilder sb = new StringBuilder();
            for (Cell cell : line.getCells()) {
                sb.appendCodePoint(cell.getChar());
            }
            result.add(sb.toString());
        }
        return result;
    }
}
