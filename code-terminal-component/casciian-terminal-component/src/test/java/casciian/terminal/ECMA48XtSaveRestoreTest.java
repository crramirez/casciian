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
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import casciian.backend.Backend;
import casciian.backend.ECMA48Terminal;
import casciian.backend.HeadlessBackend;
import casciian.event.TInputEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for XTSAVE (CSI ? Pm s), XTRESTORE (CSI ? Pm r) and the DECRQM
 * answers for the modes they handle.  Modes are observed through DECRQM.
 */
@DisplayName("ECMA48 XTSAVE / XTRESTORE")
class ECMA48XtSaveRestoreTest {

    private static final Pattern DECRPM =
        Pattern.compile("\033\\[\\?(\\d+);(\\d+)\\$y");

    /**
     * Run the input through an emulator and return everything it wrote
     * back.  A trailing DSR is the marker that the input was consumed.
     */
    private static String run(final String input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ECMA48 emulator = new ECMA48(ECMA48.DeviceType.XTERM,
            new ByteArrayInputStream((input + "\033[5n")
                .getBytes(StandardCharsets.UTF_8)),
            out, null, new HeadlessBackend());
        try {
            long deadline = System.currentTimeMillis() + 5000;
            while (!out.toString(StandardCharsets.UTF_8).endsWith("\033[0n")
                && (System.currentTimeMillis() < deadline)
            ) {
                Thread.sleep(5);
            }
        } finally {
            emulator.close();
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String query(final int... modes) {
        StringBuilder sb = new StringBuilder();
        for (int mode : modes) {
            sb.append("\033[?").append(mode).append("$p");
        }
        return sb.toString();
    }

    /** The DECRPM values, in the order they were reported. */
    private static List<Integer> values(final String reply) {
        List<Integer> result = new ArrayList<>();
        Matcher m = DECRPM.matcher(reply);
        while (m.find()) {
            result.add(Integer.parseInt(m.group(2)));
        }
        return result;
    }

    @Test
    @DisplayName("A single mode is saved and restored")
    void singleMode() throws Exception {
        String reply = run("\033[?25l\033[?25s\033[?25h" + query(25)
            + "\033[?25r" + query(25));
        assertThat(values(reply)).containsExactly(1, 2);
    }

    @Test
    @DisplayName("Several modes in one sequence")
    void multipleModes() throws Exception {
        String reply = run("\033[?7;25s\033[?7l\033[?25l" + query(7, 25)
            + "\033[?7;25r" + query(7, 25));
        assertThat(values(reply)).containsExactly(2, 2, 1, 1);
    }

    @Test
    @DisplayName("Each mode has its own saved value")
    void independentValues() throws Exception {
        // 7 is saved on, 25 is saved off.
        String reply = run("\033[?7s\033[?25l\033[?25s"
            + "\033[?7l\033[?25h" + "\033[?7r" + query(7, 25));
        assertThat(values(reply)).containsExactly(1, 1);
        reply = run("\033[?7s\033[?25l\033[?25s"
            + "\033[?7l\033[?25h" + "\033[?25r" + query(7, 25));
        assertThat(values(reply)).containsExactly(2, 2);
    }

    @Test
    @DisplayName("A new save replaces the earlier one")
    void saveReplaces() throws Exception {
        String reply = run("\033[?25s\033[?25l\033[?25s\033[?25h"
            + "\033[?25r" + query(25));
        assertThat(values(reply)).containsExactly(2);
        // There is no stack: a second restore gives the same value.
        reply = run("\033[?25s\033[?25l\033[?25r\033[?25l\033[?25r"
            + query(25));
        assertThat(values(reply)).containsExactly(1);
    }

    @Test
    @DisplayName("A mode that was never saved is restored to reset, like xterm")
    void restoreWithoutSave() throws Exception {
        String reply = run("\033[?1004h\033[?1004r" + query(1004)
            + "\033[?7r" + query(7));
        assertThat(values(reply)).containsExactly(2, 2);
    }

    @Test
    @DisplayName("Unsupported modes are ignored and do not disturb the others")
    void unsupportedModes() throws Exception {
        String reply = run("\033[?9999;7s\033[?7l\033[?9999;7r"
            + query(9999, 7) + "\033[?1049s\033[?1049r" + query(1049));
        assertThat(values(reply)).containsExactly(0, 1, 0);
    }

    @Test
    @DisplayName("Mouse tracking shares one saved slot, as in xterm")
    void mouseTracking() throws Exception {
        String reply = run("\033[?1003s\033[?1002h\033[?1003r"
            + query(1000, 1002, 1003));
        assertThat(values(reply)).containsExactly(2, 2, 2);

        reply = run("\033[?1002h\033[?1000s\033[?1000l\033[?1000r"
            + query(1000, 1002, 1003));
        assertThat(values(reply)).containsExactly(2, 1, 2);
    }

    @Test
    @DisplayName("Mouse encoding is saved and restored")
    void mouseEncoding() throws Exception {
        String reply = run("\033[?1005h\033[?1005s\033[?1006h\033[?1006r"
            + query(1005, 1006));
        assertThat(values(reply)).containsExactly(1, 2);
    }

    @Test
    @DisplayName("Focus reporting is reported by DECRQM and can be saved")
    void focusMode() throws Exception {
        String reply = run(query(1004) + "\033[?1004h" + query(1004)
            + "\033[?1004s\033[?1004l\033[?1004r" + query(1004));
        assertThat(values(reply)).containsExactly(2, 1, 1);
    }

    @Test
    @DisplayName("CSI s and CSI r keep their meaning without the ? marker")
    void otherSequencesSharingFinalCharacters() throws Exception {
        // Position, save the cursor with CSI s, move, take a mode save that
        // must not touch the saved cursor, then restore the cursor.
        String reply = run("\033[6;6H\033[s\033[1;1H\033[?25s\033[u\033[6n");
        assertThat(reply).startsWith("\033[6;6R");

        // XTRESTORE must not behave like DECSTBM, which homes the cursor.
        reply = run("\033[4;4H\033[?25r\033[6n");
        assertThat(reply).startsWith("\033[4;4R");

        // DECSTBM still works.
        reply = run("\033[4;4H\033[2;5r\033[6n");
        assertThat(reply).startsWith("\033[1;1R");
    }

    /**
     * Forwards the emulator's replies to the inner terminal, and records
     * them as well, since the inner terminal closes its input on shutdown.
     */
    private static final class Tee extends OutputStream {
        private final OutputStream pipe;
        private final ByteArrayOutputStream record = new ByteArrayOutputStream();

        Tee(final OutputStream pipe) {
            this.pipe = pipe;
        }

        @Override
        public synchronized void write(final int b) throws IOException {
            record.write(b);
            try {
                pipe.write(b);
            } catch (IOException e) {
                // The inner terminal is gone.
            }
        }

        @Override
        public void flush() {
            try {
                pipe.flush();
            } catch (IOException e) {
                // The inner terminal is gone.
            }
        }

        synchronized String recorded() {
            return record.toString(StandardCharsets.UTF_8);
        }
    }

    /**
     * The inner terminal's own shutdown closes its output, so keep it open
     * to be able to probe the emulator afterwards.
     */
    private static final class NoClose extends FilterOutputStream {
        NoClose(final OutputStream out) {
            super(out);
        }

        @Override
        public void write(final byte[] b, final int off, final int len)
            throws IOException {
            out.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }

    private static void awaitContains(final Tee tee, final String text)
        throws Exception {

        long deadline = System.currentTimeMillis() + 5000;
        while (!tee.recorded().contains(text)
            && (System.currentTimeMillis() < deadline)
        ) {
            Thread.sleep(5);
        }
        assertThat(tee.recorded()).contains(text);
    }

    @Test
    @DisplayName("A Casciian running in the emulator leaves it as it found it")
    void nestedCasciianSession() throws Exception {
        PipedOutputStream emulatorToInner = new PipedOutputStream();
        PipedInputStream innerInput =
            new PipedInputStream(emulatorToInner, 1 << 16);
        Tee tee = new Tee(emulatorToInner);
        PipedOutputStream innerToEmulator = new PipedOutputStream();
        PipedInputStream emulatorInput =
            new PipedInputStream(innerToEmulator, 1 << 16);

        ECMA48 emulator = new ECMA48(ECMA48.DeviceType.XTERM, emulatorInput,
            tee, null, new HeadlessBackend());
        ECMA48Terminal inner = null;
        try {
            // The outer terminal starts with the cursor hidden and focus
            // reporting on.
            innerToEmulator.write("\033[?25l\033[?1004h\033[5n"
                .getBytes(StandardCharsets.UTF_8));
            innerToEmulator.flush();
            awaitContains(tee, "\033[0n");

            inner = new ECMA48Terminal(Mockito.mock(Backend.class), null,
                innerInput, new NoClose(innerToEmulator));

            // Everything the emulator answers to the inner application
            // arrives before this DSR report, and then a keypress that the
            // inner application only sees once it has parsed all of it.
            innerToEmulator.write("\033[5n".getBytes(StandardCharsets.UTF_8));
            innerToEmulator.flush();
            long wait = System.currentTimeMillis() + 5000;
            while (tee.recorded().split("\033\\[0n", -1).length < 3
                && (System.currentTimeMillis() < wait)
            ) {
                Thread.sleep(5);
            }
            emulatorToInner.write('k');
            emulatorToInner.flush();
            List<TInputEvent> events = new ArrayList<>();
            long deadline = System.currentTimeMillis() + 5000;
            while (events.isEmpty()
                && (System.currentTimeMillis() < deadline)
            ) {
                inner.getEvents(events);
                Thread.yield();
            }
            assertThat(events).isNotEmpty();

            // While running, Casciian owns the modes.
            innerToEmulator.write(query(25, 1004, 1003, 1006)
                .getBytes(StandardCharsets.UTF_8));
            innerToEmulator.flush();
            awaitContains(tee, "\033[?1006;1$y");
            assertThat(values(tee.recorded()))
                .containsSequence(2, 1, 1, 1);

            int mark = tee.recorded().length();
            inner.closeTerminal();
            inner = null;

            innerToEmulator.write(query(25, 1004, 1002, 1003, 1005, 1006)
                .getBytes(StandardCharsets.UTF_8));
            innerToEmulator.flush();
            awaitContains(tee, "\033[?1006;");
            long end = System.currentTimeMillis() + 5000;
            while (values(tee.recorded().substring(mark)).size() < 6
                && (System.currentTimeMillis() < end)
            ) {
                Thread.sleep(5);
            }
            assertThat(values(tee.recorded().substring(mark)))
                .containsExactly(2, 1, 2, 2, 2, 2);
        } finally {
            if (inner != null) {
                inner.closeTerminal();
            }
            emulator.close();
        }
    }
}
