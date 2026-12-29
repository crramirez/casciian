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
package casciian;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

import casciian.bits.CellAttributes;
import casciian.bits.Color;
import casciian.bits.RichText;
import casciian.backend.ECMA48Backend;
import casciian.backend.HeadlessBackend;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link TTextAnsi}.
 */
class TTextAnsiTest {

    @Test
    void scrollingEmojiLineOverTableClearsRightBorder()
            throws UnsupportedEncodingException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ECMA48Backend backend = new ECMA48Backend(null,
            new ByteArrayInputStream(new byte[0]), output);
        TApplication application = new TApplication(backend);
        try {
            TWindow window = new TWindow(application, "Scroll", 0, 0, 40, 10);
            TTextAnsi widget = new TTextAnsi(window, "", 0, 0, 31, 2);
            String emoji = "  Emoji: 😀 🚀 🧪 🖥️ 🌈";
            widget.setMarkup(emoji + "\n[table fg=cyan][row][cell]"
                + "ABCDEFGHIJKLMNOPQRSTUVWXYZ[/][/][/]");
            widget.setVerticalValue(2);
            widget.draw();
            backend.flushScreen();
            assertThat(backend.getScreen().getCharXY(29, 0).getChar())
                .isEqualTo(0x2502);

            output.reset();
            widget.setVerticalValue(0);
            widget.draw();
            backend.flushScreen();
            // The emoji line spans 23 columns, leaving seven to erase.
            assertThat(output.toString(StandardCharsets.UTF_8))
                .contains(emoji + " ".repeat(7));
        } finally {
            application.exit();
            backend.shutdown();
        }
    }

    @Test
    void testOverlineSurvivesThemeSubstitutionAndAppending() {
        HeadlessBackend backend = new HeadlessBackend();
        TApplication application = new TApplication(backend);
        try {
            TWindow window = new TWindow(application, "Attributes", 0, 0, 40, 10);
            TTextAnsi widget = new TTextAnsi(window, "\033[4;9;53mA ",
                0, 0, 20, 4);
            widget.appendText("\u754c\033[55mB");
            widget.draw();
            for (int x = 0; x < 4; x++) {
                assertThat(backend.getCharXY(x, 0).isOverline())
                    .as("column %s", x).isTrue();
                assertThat(backend.getCharXY(x, 0).isUnderline()).isTrue();
                assertThat(backend.getCharXY(x, 0).isStrikethrough()).isTrue();
            }
            assertThat(backend.getCharXY(4, 0).isOverline()).isFalse();
            assertThat(backend.getCharXY(4, 0).isUnderline()).isTrue();
        } finally {
            application.exit();
            backend.shutdown();
        }
    }

    // -----------------------------------------------------------------------
    // Constructor and basic properties
    // -----------------------------------------------------------------------

    @Test
    void testConstructorSetsText() {
        TTextAnsi widget = new TTextAnsi(null, "Hello", 0, 0, 40, 10);
        assertEquals("Hello", widget.getText());
    }

    @Test
    void testSetText() {
        TTextAnsi widget = new TTextAnsi(null, "original", 0, 0, 40, 10);
        widget.setText("updated");
        assertEquals("updated", widget.getText());
    }

    @Test
    void testGetText() {
        TTextAnsi widget = new TTextAnsi(null, "test data", 0, 0, 40, 10);
        assertEquals("test data", widget.getText());
    }

    @Test
    void testAppendText() {
        TTextAnsi widget = new TTextAnsi(null, "Hello", 0, 0, 40, 10);
        widget.appendText(" World");
        assertEquals("Hello World", widget.getText());
    }

    @Test
    void testAppendTextToEmpty() {
        TTextAnsi widget = new TTextAnsi(null, "", 0, 0, 40, 10);
        widget.appendText("Content");
        assertEquals("Content", widget.getText());
    }

    @Test
    void testAppendTextToNull() {
        TTextAnsi widget = new TTextAnsi(null, null, 0, 0, 40, 10);
        widget.appendText("Content");
        assertEquals("Content", widget.getText());
    }

    @Test
    void testAppendTextPreservesStylesAfterSetRichText() {
        TTextAnsi widget = new TTextAnsi(null, "", 0, 0, 40, 10);
        RichText richText = RichText.builder()
            .append("Hello", CellAttributes.builder().bold(true).build())
            .build();

        widget.setRichText(richText);
        widget.appendText(" World");

        assertTrue(widget.getRichText().getRuns().get(0).getAttributes()
            .isBold());
    }

    @Test
    void testAppendTextPreservesStylesAfterSetMarkup() {
        TTextAnsi widget = new TTextAnsi(null, "", 0, 0, 40, 10);

        widget.setMarkup("[bold]Hello[/]");
        widget.appendText(" World");

        assertTrue(widget.getRichText().getRuns().get(0).getAttributes()
            .isBold());
    }

    @Test
    void testAppendTextInheritsActiveAnsiState() {
        TTextAnsi widget = new TTextAnsi(null, "", 0, 0, 40, 10);

        widget.setText("\033[1mA");
        widget.appendText("B");

        assertTrue(attributesForChar(widget.getRichText(), 'B').isBold());
    }

    @Test
    void testAppendTextUsesTrailingAnsiResetState() {
        TTextAnsi widget = new TTextAnsi(null, "", 0, 0, 40, 10);

        widget.setText("\033[1mA\033[0m");
        widget.appendText("B");

        assertFalse(attributesForChar(widget.getRichText(), 'B').isBold());
    }

    @Test
    void testAppendTextUsesTrailingHyperlinkState() {
        TTextAnsi widget = new TTextAnsi(null, "", 0, 0, 40, 10);

        widget.setText("A\033]8;;https://example.com\007");
        widget.appendText("B");

        assertEquals("https://example.com",
            attributesForChar(widget.getRichText(), 'B').getHyperlink());
    }

    // -----------------------------------------------------------------------
    // Widget dimensions
    // -----------------------------------------------------------------------

    @Test
    void testWidgetDimensions() {
        TTextAnsi widget = new TTextAnsi(null, "text", 5, 3, 40, 10);
        assertEquals(40, widget.getWidth());
        assertEquals(10, widget.getHeight());
        assertEquals(5, widget.getX());
        assertEquals(3, widget.getY());
    }

    // -----------------------------------------------------------------------
    // ANSI content handling
    // -----------------------------------------------------------------------

    @Test
    void testAnsiContentPreservedInGetText() {
        String ansiText = "\033[1;31mBold Red\033[0m Normal";
        TTextAnsi widget = new TTextAnsi(null, ansiText, 0, 0, 40, 10);
        assertEquals(ansiText, widget.getText());
    }

    @Test
    void testSetTextReflowsData() {
        TTextAnsi widget = new TTextAnsi(null, "Short", 0, 0, 40, 10);
        // Set a longer text; reflowData should be called internally
        String longText = "This is a much longer text that should "
            + "trigger wrapping at the widget width boundary";
        widget.setText(longText);
        assertEquals(longText, widget.getText());
    }

    @Test
    void testWrapsAtWordBoundaries() {
        // Five content columns: "ab cdef gh" wraps as "ab", "cdef", "gh"
        // (character wrapping would give only "ab cd", "ef gh").
        TTextAnsi widget = new TTextAnsi(null, "ab cdef gh", 0, 0, 6, 1);
        assertEquals(3, widget.getVerticalScroller().getBottomValue());
    }

    private static CellAttributes attributesForChar(final RichText richText,
            final char target) {
        int index = richText.getPlainText().indexOf(target);
        assertTrue(index >= 0);
        int offset = 0;
        for (RichText.Run run : richText.getRuns()) {
            int end = offset + run.getText().length();
            if (index < end) {
                return run.getAttributes();
            }
            offset = end;
        }
        fail("Character not found in runs");
        return null;
    }

    // -----------------------------------------------------------------------
    // setWidth / setHeight
    // -----------------------------------------------------------------------

    @Test
    void testSetWidthUpdatesWidth() {
        TTextAnsi widget = new TTextAnsi(null, "text", 0, 0, 40, 10);
        widget.setWidth(60);
        assertEquals(60, widget.getWidth());
    }

    @Test
    void testSetHeightUpdatesHeight() {
        TTextAnsi widget = new TTextAnsi(null, "text", 0, 0, 40, 10);
        widget.setHeight(20);
        assertEquals(20, widget.getHeight());
    }

    // -----------------------------------------------------------------------
    // applyBoldAsBright(): treat bold as bright on dark themes
    // -----------------------------------------------------------------------

    private static CellAttributes makeBrightDefault() {
        CellAttributes bright = new CellAttributes();
        bright.setForeColor(Color.BRIGHT_WHITE);
        return bright;
    }

    @Test
    void testApplyBoldAsBrightBrightensOnDarkTheme() {
        CellAttributes attrs = new CellAttributes();
        attrs.setForeColor(Color.RED);
        attrs.setBold(true);

        TTextAnsi.applyBoldAsBright(attrs, true, makeBrightDefault());

        assertEquals(Color.BRIGHT_RED, attrs.getForeColor());
        assertFalse(attrs.isBold());
    }

    @Test
    void testApplyBoldAsBrightLeavesLightThemeUnchanged() {
        CellAttributes attrs = new CellAttributes();
        attrs.setForeColor(Color.RED);
        attrs.setBold(true);

        TTextAnsi.applyBoldAsBright(attrs, false, makeBrightDefault());

        assertEquals(Color.RED, attrs.getForeColor());
        assertTrue(attrs.isBold());
    }

    @Test
    void testApplyBoldAsBrightIgnoresNonBoldCells() {
        CellAttributes attrs = new CellAttributes();
        attrs.setForeColor(Color.RED);
        attrs.setBold(false);

        TTextAnsi.applyBoldAsBright(attrs, true, makeBrightDefault());

        assertEquals(Color.RED, attrs.getForeColor());
        assertFalse(attrs.isBold());
    }

    @Test
    void testApplyBoldAsBrightRgbForegroundUsesDefaultColorBright() {
        CellAttributes attrs = new CellAttributes();
        attrs.setForeColorRGB(0xff0000);
        attrs.setBold(true);

        CellAttributes defaultColorBright = new CellAttributes();
        defaultColorBright.setForeColor(Color.BRIGHT_WHITE);

        TTextAnsi.applyBoldAsBright(attrs, true, defaultColorBright);

        // RGB foreground replaced by defaultColorBright foreground; bold cleared
        assertEquals(Color.BRIGHT_WHITE, attrs.getForeColor());
        assertTrue(attrs.getForeColorRGB() < 0);
        assertFalse(attrs.isBold());
    }

    @Test
    void testApplyBoldAsBrightPaletteForegroundUsesDefaultColorBright() {
        CellAttributes attrs = new CellAttributes();
        attrs.setForeColorPalette(196);
        attrs.setBold(true);

        CellAttributes defaultColorBright = new CellAttributes();
        defaultColorBright.setForeColorPalette(15);  // bright-white palette index

        TTextAnsi.applyBoldAsBright(attrs, true, defaultColorBright);

        // Palette foreground replaced by defaultColorBright palette index; bold cleared
        assertEquals(15, attrs.getForeColorPalette());
        assertFalse(attrs.isBold());
    }

    @Test
    void testApplyBoldAsBrightRgbForegroundLightThemeUnchanged() {
        CellAttributes attrs = new CellAttributes();
        attrs.setForeColorRGB(0xff0000);
        attrs.setBold(true);

        TTextAnsi.applyBoldAsBright(attrs, false, makeBrightDefault());

        assertEquals(0xff0000, attrs.getForeColorRGB());
        assertTrue(attrs.isBold());
    }
}
