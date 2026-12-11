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
package casciian.backend;

import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import casciian.event.TInputEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tests that ECMA48Terminal asks the host terminal for the original state of
 * the DEC private modes it changes, and puts them back on shutdown.
 */
@DisplayName("ECMA48Terminal DEC private mode preservation")
class ECMA48TerminalDecModesTest {

    private static final String END_SYNC = "\033[?2026l";
    private static final String DA = "\033[?62;4c";

    private final Backend backend = Mockito.mock(Backend.class);
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private PipedOutputStream host;
    private ECMA48Terminal terminal;

    @AfterEach
    void tearDown() throws Exception {
        if (terminal != null) {
            terminal.closeTerminal();
        }
        if (host != null) {
            host.close();
        }
    }

    private static String report(final int mode, final int value) {
        return "\033[?" + mode + ";" + value + "$y";
    }

    private void start() throws Exception {
        PipedInputStream input = new PipedInputStream(1 << 16);
        host = new PipedOutputStream(input);
        terminal = new ECMA48Terminal(backend, null, input, output);
    }

    /**
     * Send what the host terminal would answer, followed by a keypress that
     * is only seen after everything before it has been parsed.
     */
    private void reply(final String data) throws Exception {
        host.write((data + "k").getBytes(StandardCharsets.UTF_8));
        host.flush();
        List<TInputEvent> events = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 5000;
        while (events.isEmpty() && (System.currentTimeMillis() < deadline)) {
            terminal.getEvents(events);
            Thread.yield();
        }
        if (events.isEmpty()) {
            fail("The terminal did not process the replies");
        }
    }

    private String written() {
        return output.toString(StandardCharsets.UTF_8);
    }

    /**
     * What was written during shutdown, after Casciian's own cleanup.
     */
    private String restored() {
        String all = written();
        int end = all.lastIndexOf(END_SYNC);
        assertThat(end).as("cleanup ran").isGreaterThanOrEqualTo(0);
        return all.substring(end + END_SYNC.length());
    }

    private void close() {
        terminal.closeTerminal();
    }

    @Test
    @DisplayName("Originals are requested in one batch before any mode is changed")
    void queriesPrecedeChanges() throws Exception {
        start();
        String out = written();
        for (int mode : new int[] {25, 1000, 1002, 1003, 1004, 1005, 1006,
                2004}) {
            assertThat(out).contains("\033[?" + mode + "$p");
        }
        assertThat(out.indexOf("\033[?1003$p"))
            .isLessThan(out.indexOf("\033[?1003h"));
        assertThat(out.indexOf("\033[?2004$p"))
            .isLessThan(out.indexOf("\033[?2004h"));
        assertThat(out.indexOf("\033[?25$p"))
            .isLessThan(out.indexOf("\033[c"));
    }

    @Test
    @DisplayName("Modes that were on are turned on, modes that were off turned off")
    void restoresOriginalValues() throws Exception {
        start();
        reply(report(25, 2) + report(2004, 1) + report(1004, 1)
            + report(1006, 2) + report(1005, 2) + report(1002, 2)
            + report(1003, 2) + report(1000, 2) + DA);
        close();
        String tail = restored();
        assertThat(tail).contains("\033[?2004h", "\033[?1004h", "\033[?25l",
            "\033[?1006l", "\033[?1005l", "\033[?1003l", "\033[?1002l");
        assertThat(tail).doesNotContain("\033[?2004l", "\033[?1004l",
            "\033[?25h", "\033[?1006h", "\033[?1003h");
    }

    @Test
    @DisplayName("Cursor that was visible stays visible")
    void restoresVisibleCursor() throws Exception {
        start();
        reply(report(25, 1) + DA);
        close();
        assertThat(restored()).contains("\033[?25h");
    }

    @Test
    @DisplayName("Unsupported modes keep the fixed cleanup")
    void unsupportedModesKeepFixedCleanup() throws Exception {
        start();
        reply(report(2004, 0) + report(1004, 0) + DA);
        close();
        assertThat(restored()).doesNotContain("2004", "1004");
        assertThat(written()).contains("\033[?2004l", "\033[?1004l");
    }

    @Test
    @DisplayName("Permanently set and reset modes are not touched")
    void permanentModesAreNotChanged() throws Exception {
        start();
        reply(report(2004, 3) + report(25, 4) + report(1004, 1) + DA);
        close();
        String tail = restored();
        assertThat(tail).doesNotContain("2004", "?25");
        assertThat(tail).contains("\033[?1004h");
        // The fixed cleanup is kept for them.
        assertThat(written()).contains("\033[?2004l");
    }

    @Test
    @DisplayName("Without DECRQM replies the existing cleanup is unchanged")
    void noRepliesBackwardCompatible() throws Exception {
        start();
        reply(DA);
        close();
        assertThat(restored()).isEmpty();
        assertThat(written()).contains("\033[?2004l", "\033[?1003l",
            "\033[?1006l", "\033[?1049l");
    }

    @Test
    @DisplayName("Replies may arrive in any order")
    void outOfOrderReplies() throws Exception {
        start();
        reply(report(2004, 1) + report(25, 2) + report(1003, 1)
            + report(1000, 2) + report(1002, 2) + DA);
        close();
        assertThat(restored()).contains("\033[?2004h", "\033[?25l",
            "\033[?1003h");
    }

    @Test
    @DisplayName("Replies after Device Attributes are ignored")
    void delayedRepliesAreIgnored() throws Exception {
        start();
        reply(DA + report(2004, 1) + report(1004, 1));
        close();
        assertThat(restored()).isEmpty();
        assertThat(written()).contains("\033[?2004l");
    }

    @Test
    @DisplayName("Only the first reply per mode counts")
    void duplicateRepliesAreIgnored() throws Exception {
        start();
        // The second 1005 report answers the query sent after the mouse
        // modes were enabled, and describes Casciian's own setting.
        reply(report(1005, 2) + report(1005, 1) + report(2004, 1)
            + report(2004, 2) + DA + report(25, 2));
        close();
        String tail = restored();
        assertThat(tail).contains("\033[?1005l", "\033[?2004h");
        assertThat(tail).doesNotContain("\033[?1005h", "\033[?2004l",
            "\033[?25");
    }

    @Test
    @DisplayName("Mouse tracking and encoding are reset before the original ones are set")
    void mouseModesAreOrdered() throws Exception {
        start();
        reply(report(1000, 1) + report(1002, 2) + report(1003, 2)
            + report(1005, 1) + report(1006, 2) + DA);
        close();
        String tail = restored();
        assertThat(tail).doesNotContain("\033[?1003h", "\033[?1002h",
            "\033[?1006h");
        int reset3 = tail.indexOf("\033[?1003l");
        int reset0 = tail.indexOf("\033[?1000l");
        int set0 = tail.indexOf("\033[?1000h");
        assertThat(reset3).isGreaterThanOrEqualTo(0);
        assertThat(set0).isGreaterThan(Math.max(reset3, reset0));
        assertThat(tail.indexOf("\033[?1005h"))
            .isGreaterThan(tail.indexOf("\033[?1006l"));
    }

    @Test
    @DisplayName("Each mode is sent in its own sequence")
    void separateSequences() throws Exception {
        start();
        reply(report(1003, 1) + report(1006, 1) + report(2004, 1) + DA);
        close();
        assertThat(restored()).doesNotContain(";");
    }

    @Test
    @DisplayName("Repeated shutdown restores once")
    void repeatedShutdown() throws Exception {
        start();
        reply(report(2004, 1) + report(1003, 1) + DA);
        close();
        String first = written();
        close();
        close();
        assertThat(written()).isEqualTo(first);
        assertThat(restored()).contains("\033[?2004h");
    }

    @Test
    @DisplayName("The shutdown hook restores the modes, once, and shutdown does not undo them")
    void shutdownHookRestores() throws Exception {
        start();
        reply(report(2004, 1) + report(1003, 1) + report(1004, 1)
            + report(1006, 1) + report(25, 2) + DA);
        Thread hook = hook("decModesShutdownHook");
        Thread pasteHook = hook("bracketedPasteShutdownHook");
        assertThat(hook).isNotNull();

        hook.run();
        String afterHook = written();
        assertThat(restored()).contains("\033[?1003h", "\033[?1004h",
            "\033[?1006h", "\033[?25l", "\033[?2004h");

        // A late bracketed paste hook must not turn it off again.
        pasteHook.run();
        hook.run();
        assertThat(written()).isEqualTo(afterHook);

        close();
        assertThat(written().substring(afterHook.length()))
            .doesNotContain("\033[?1003l", "\033[?1004l", "\033[?1006l",
                "\033[?25h", "\033[?2004l");
        assertThat(restored()).contains("\033[?1003h", "\033[?1004h",
            "\033[?1006h", "\033[?25l", "\033[?2004h");
    }

    @Test
    @DisplayName("Shutdown before any reply arrived is safe")
    void partialInitialization() throws Exception {
        start();
        close();
        assertThat(restored()).isEmpty();
    }

    @Test
    @DisplayName("Capture status is tracked per mode")
    void statusTracking() {
        DecPrivateModes modes = new DecPrivateModes();
        assertThat(modes.getStatus(25)).isEqualTo(DecPrivateModes.Status.UNQUERIED);
        assertThat(new DecPrivateModes().takeRestoreSequence()).isEmpty();

        modes.queryAll();
        assertThat(modes.queryAll()).isEmpty();
        assertThat(modes.getStatus(25)).isEqualTo(DecPrivateModes.Status.PENDING);
        modes.onReport(25, 1);
        modes.onReport(1004, 0);
        modes.onDeviceAttributes();
        modes.onReport(25, 2);
        modes.onReport(2004, 1);
        assertThat(modes.getStatus(25)).isEqualTo(DecPrivateModes.Status.CAPTURED);
        assertThat(modes.getStatus(1004)).isEqualTo(DecPrivateModes.Status.UNSUPPORTED);
        assertThat(modes.getStatus(2004)).isEqualTo(DecPrivateModes.Status.UNANSWERED);
        assertThat(modes.takeRestoreSequence()).isEqualTo("\033[?25h");
        assertThat(modes.takeRestoreSequence()).isEmpty();
    }

    private Thread hook(final String name) throws Exception {
        Field field = ECMA48Terminal.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Thread) field.get(terminal);
    }
}
