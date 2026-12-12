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
package casciian.terminal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import casciian.backend.Backend;
import casciian.backend.ECMA48Terminal;
import casciian.backend.HeadlessBackend;
import casciian.bits.Cell;
import casciian.bits.ComplexCell;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Public-API regressions across the emulator, screen model and host renderer.
 */
class OverlineIntegrationTest {

    @Test
    void combinedSgrAndIndependentResets() throws Exception {
        DisplayLine line = parse(
            "\033[1;4;7;9;53mA \033[55mB\033[53;24;29mC\033[0mD")
            .getDisplayBuffer().get(0);
        assertThat(line.charAt(0).isOverline()).isTrue();
        assertThat(line.charAt(1).isOverline()).isTrue();
        assertThat(line.charAt(2).isOverline()).isFalse();
        assertThat(line.charAt(2).isUnderline()).isTrue();
        assertThat(line.charAt(2).isStrikethrough()).isTrue();
        assertThat(line.charAt(2).isBold()).isTrue();
        assertThat(line.charAt(2).isReverse()).isTrue();
        assertThat(line.charAt(3).isOverline()).isTrue();
        assertThat(line.charAt(3).isUnderline()).isFalse();
        assertThat(line.charAt(3).isStrikethrough()).isFalse();
        assertThat(line.charAt(4).isOverline()).isFalse();
    }

    @Test
    void decCursorSaveRestoresOverlineWithRendition() throws Exception {
        DisplayLine line = parse("\033[4;9;53mA\0337\033[0mB\0338C"
            + "\033[55mD").getDisplayBuffer().get(0);
        assertThat(line.charAt(1).getChar()).isEqualTo('C');
        assertThat(line.charAt(1).isOverline()).isTrue();
        assertThat(line.charAt(1).isUnderline()).isTrue();
        assertThat(line.charAt(1).isStrikethrough()).isTrue();
        assertThat(line.charAt(2).isOverline()).isFalse();
        assertThat(line.charAt(2).isUnderline()).isTrue();
    }

    @Test
    void insertionDeletionAndErasureUseExistingRenditionSemantics()
            throws Exception {
        DisplayLine line = parse("\033[4;53mABCD\033[2G\033[@"
            + "\033[3G\033[P\033[5G\033[X\033[55m\033[6G\033[X")
            .getDisplayBuffer().get(0);
        assertThat(line.charAt(0).getChar()).isEqualTo('A');
        assertThat(line.charAt(1).getChar()).isEqualTo(' ');
        assertThat(line.charAt(2).getChar()).isEqualTo('C');
        assertThat(line.charAt(3).getChar()).isEqualTo('D');
        assertThat(line.charAt(1).isOverline()).isFalse();
        assertThat(line.charAt(1).isUnderline()).isFalse();
        for (int x : new int[] {0, 2, 3, 4}) {
            assertThat(line.charAt(x).isOverline()).as("column %s", x).isTrue();
        }
        assertThat(line.charAt(4).getChar()).isEqualTo(' ');
        assertThat(line.charAt(5).isOverline()).isFalse();
    }

    @Test
    void scrollingAndResizePreserveOverlineAndSnapshotIsolation()
            throws Exception {
        withEmulator("\033[53mA\033[24;1H\n\033[55mB", emulator -> {
            TerminalState before = emulator.captureState();
            assertThat(before.getScrollbackBuffer().get(0).charAt(0).isOverline())
                .isTrue();
            emulator.setWidth(100);
            emulator.setHeight(26);
            TerminalState resized = emulator.captureState();
            assertThat(resized.getDisplayBuffer().get(1).charAt(0).getChar())
                .isEqualTo('A');
            assertThat(resized.getDisplayBuffer().get(1).charAt(0).isOverline())
                .isTrue();
            assertThat(resized.getDisplayBuffer().get(25).charAt(0).isOverline())
                .isFalse();
            ComplexCell copy = resized.getDisplayBuffer().get(1).charAt(0);
            copy.setOverline(false);
            assertThat(before.getScrollbackBuffer().get(0).charAt(0).isOverline())
                .isTrue();
        });
    }

    @Test
    void nestedSessionsRoundTripSpacesUnicodeAndWideCharacters()
            throws Exception {
        TerminalState state = parse(
            "\033[4;9;53mA  \u03bb\u754c\033[55mB\033[0mC");
        for (int depth = 0; depth < 3; depth++) {
            String hostOutput = render(state);
            assertThat(hostOutput).contains("\033[4;9;53m", "\033[55mB");
            state = parse(hostOutput);
            DisplayLine line = state.getDisplayBuffer().get(0);
            for (int x = 0; x < 6; x++) {
                assertThat(line.charAt(x).isOverline())
                    .as("session %s column %s", depth, x).isTrue();
                assertThat(line.charAt(x).isUnderline()).isTrue();
                assertThat(line.charAt(x).isStrikethrough()).isTrue();
            }
            assertThat(line.charAt(4).getChar()).isEqualTo(0x754C);
            assertThat(line.charAt(4).getWidth()).isEqualTo(Cell.Width.LEFT);
            assertThat(line.charAt(5).getWidth()).isEqualTo(Cell.Width.RIGHT);
            assertThat(line.charAt(6).getChar()).isEqualTo('B');
            assertThat(line.charAt(6).isOverline()).isFalse();
            assertThat(line.charAt(6).isUnderline()).isTrue();
            assertThat(line.charAt(6).isStrikethrough()).isTrue();
            assertThat(line.charAt(7).isUnderline()).isFalse();
        }
    }

    @Test
    void hostDoesNotEraseOverlinedTrailingBlanks() throws Exception {
        TerminalState state = parse("\033[53mA    \033[55m");
        TerminalState restored = parse(render(state));
        DisplayLine line = restored.getDisplayBuffer().get(0);
        for (int x = 0; x < 5; x++) {
            assertThat(line.charAt(x).isOverline()).isTrue();
        }
        assertThat(line.charAt(5).isOverline()).isFalse();
    }

    private static TerminalState parse(final String sequence) throws Exception {
        TerminalState[] result = new TerminalState[1];
        withEmulator(sequence, emulator -> result[0] = emulator.captureState());
        return result[0];
    }

    private static void withEmulator(final String sequence,
            final Consumer<ECMA48> action) throws Exception {
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        ECMA48 emulator = new ECMA48(ECMA48.DeviceType.XTERM,
            new ByteArrayInputStream((sequence + "\033[5n")
                .getBytes(StandardCharsets.UTF_8)),
            replies, null, new HeadlessBackend());
        try {
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!replies.toString(StandardCharsets.UTF_8).endsWith("\033[0n")
                    && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(replies.toString(StandardCharsets.UTF_8))
                .as("trailing DSR confirms input fully consumed")
                .endsWith("\033[0n");
            action.accept(emulator);
        } finally {
            emulator.close();
        }
    }

    private static String render(final TerminalState state) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ECMA48Terminal host = new ECMA48Terminal(mock(Backend.class), null,
            new ByteArrayInputStream(new byte[0]), output);
        try {
            host.setDimensions(state.getWidth(), state.getHeight());
            for (int y = 0; y < state.getHeight(); y++) {
                DisplayLine line = state.getDisplayBuffer().get(y);
                for (int x = 0; x < state.getWidth(); x++) {
                    ComplexCell cell = line.charAt(x);
                    if (cell.getWidth() != Cell.Width.RIGHT) {
                        host.putCharXY(x, y, cell);
                    }
                }
            }
            output.reset();
            host.flushPhysical();
            return output.toString(StandardCharsets.UTF_8);
        } finally {
            host.closeTerminal();
        }
    }
}
