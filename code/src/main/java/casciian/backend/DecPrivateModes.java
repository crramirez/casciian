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

import java.util.HashMap;
import java.util.Map;

/**
 * Remembers the state that the host terminal's DEC private modes had before
 * Casciian changed them, so that it can be put back on exit.
 *
 * <p>The state is learned with DECRQM ({@code CSI ? Ps $ p}) and DECRPM
 * ({@code CSI ? Ps ; Pm $ y}).  Every mode goes through the states
 * {@link Status#UNQUERIED}, {@link Status#PENDING} and then one of
 * {@link Status#CAPTURED}, {@link Status#UNSUPPORTED} or
 * {@link Status#UNANSWERED}.  Only the first DECRPM for a mode is kept, so
 * the reports that follow later capability queries (or that describe
 * Casciian's own settings) can never replace the original state.  The Device
 * Attributes response, which every terminal answers after the earlier
 * requests, closes the window: modes still pending at that point are
 * UNANSWERED and keep Casciian's fixed cleanup behavior.</p>
 *
 * <p>All methods are thread safe.</p>
 */
final class DecPrivateModes {

    /**
     * What is known about the original state of a mode.
     */
    enum Status {
        /** The original state was never asked for. */
        UNQUERIED,
        /** DECRQM was sent and no answer has arrived yet. */
        PENDING,
        /** The terminal never answered before Device Attributes did. */
        UNANSWERED,
        /** The terminal answered that it does not know the mode. */
        UNSUPPORTED,
        /** The original state is known. */
        CAPTURED
    }

    /**
     * Mouse tracking modes in the order they are set.  Casciian changes 1002
     * and 1003; 1000 is included because xterm keeps a single tracking
     * level, so enabling 1003 silently replaces a 1000 that was active.
     */
    private static final int[] MOUSE_TRACKING = {1000, 1002, 1003};

    /**
     * Mouse encoding modes in the order they are set (the last one set wins
     * in terminals that only keep one).
     */
    private static final int[] MOUSE_ENCODING = {1005, 1006};

    /**
     * The modes that are queried.  Left out on purpose: 7 (never changed by
     * Casciian), 1049 (the alternate screen is entered and left symmetrically
     * and also saves the cursor), and 2026 (Synchronized Output only wraps
     * single frames and is always closed again).
     */
    private static final int[] QUERIED = {
        25, 1000, 1002, 1003, 1004, 1005, 1006, 2004, 1034, 1036, 1070, 8452
    };

    private final Map<Integer, Status> status = new HashMap<>();
    private final Map<Integer, Integer> original = new HashMap<>();
    private boolean restored = false;

    /**
     * Build the batch of DECRQM requests, and start waiting for the answers.
     * This must be sent before any of the modes is changed.  It does
     * nothing the second time it is called.
     *
     * @return the string to emit to the terminal
     */
    synchronized String queryAll() {
        StringBuilder sb = new StringBuilder();
        for (int mode : QUERIED) {
            if (status.get(mode) == null) {
                status.put(mode, Status.PENDING);
                sb.append(String.format("\033[?%d$p", mode));
            }
        }
        return sb.toString();
    }

    /**
     * Handle a DECRPM response.
     *
     * @param mode the mode number
     * @param value the Pm value (0 - 4)
     */
    synchronized void onReport(final int mode, final int value) {
        if (restored || (status.get(mode) != Status.PENDING)) {
            return;
        }
        if (value == 0) {
            status.put(mode, Status.UNSUPPORTED);
        } else if ((value >= 1) && (value <= 4)) {
            status.put(mode, Status.CAPTURED);
            original.put(mode, value);
        }
    }

    /**
     * Handle the Device Attributes response: no more first answers are
     * expected.
     */
    synchronized void onDeviceAttributes() {
        for (Map.Entry<Integer, Status> entry : status.entrySet()) {
            if (entry.getValue() == Status.PENDING) {
                entry.setValue(Status.UNANSWERED);
            }
        }
    }

    /**
     * Get what is known about a mode.
     *
     * @param mode the mode number
     * @return the status
     */
    synchronized Status getStatus(final int mode) {
        Status result = status.get(mode);
        return (result == null) ? Status.UNQUERIED : result;
    }

    /**
     * Check whether a mode is put back by {@link #takeRestoreSequence()}
     * (it was captured and is not permanently set or reset).  This stays
     * true after the restore, so that a cleanup that runs later (for example
     * from another shutdown hook) still leaves the restored value alone.
     *
     * @param mode the mode number
     * @return true if the mode is restored
     */
    synchronized boolean willRestore(final int mode) {
        return willRestoreAfterTake(mode);
    }

    /**
     * Build the sequences that put every captured, changeable mode back.
     * The state moves to restored, so only the first call returns anything.
     *
     * <p>Each mode gets its own sequence, because some terminals only honor
     * the first parameter of a DECSET or DECRST.  Mouse tracking and encoding
     * modes are first all reset and then the originally set ones are set
     * again, so that terminals where the last mode set wins end in the
     * original state.</p>
     *
     * @return the string to emit, or an empty string
     */
    synchronized String takeRestoreSequence() {
        if (restored) {
            return "";
        }
        restored = true;

        StringBuilder sb = new StringBuilder();
        for (int[] group : new int[][] {MOUSE_TRACKING, MOUSE_ENCODING}) {
            for (int i = group.length - 1; i >= 0; i--) {
                if (willRestoreAfterTake(group[i])) {
                    sb.append(sequence(group[i], false));
                }
            }
            for (int mode : group) {
                if (willRestoreAfterTake(mode) && (original.get(mode) == 1)) {
                    sb.append(sequence(mode, true));
                }
            }
        }
        for (int mode : QUERIED) {
            if (isGrouped(mode)) {
                continue;
            }
            if (willRestoreAfterTake(mode)) {
                sb.append(sequence(mode, original.get(mode) == 1));
            }
        }
        return sb.toString();
    }

    private boolean willRestoreAfterTake(final int mode) {
        Integer value = original.get(mode);
        return (value != null) && ((value == 1) || (value == 2));
    }

    private static boolean isGrouped(final int mode) {
        for (int m : MOUSE_TRACKING) {
            if (m == mode) {
                return true;
            }
        }
        for (int m : MOUSE_ENCODING) {
            if (m == mode) {
                return true;
            }
        }
        return false;
    }

    private static String sequence(final int mode, final boolean set) {
        return String.format("\033[?%d%s", mode, set ? "h" : "l");
    }

}
