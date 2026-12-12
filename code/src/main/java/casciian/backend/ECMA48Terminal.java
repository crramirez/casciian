/*
 * Casciian - Java Text User Interface
 *
 * Original work written 2013–2025 by Autumn Lamonte
 * and dedicated to the public domain via CC0.
 *
 * Modifications and maintenance:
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

import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.Reader;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import casciian.backend.terminal.OsUtils;
import casciian.backend.terminal.Terminal;
import casciian.backend.terminal.TerminalFactory;
import casciian.bits.Cell;
import casciian.bits.CellAttributes;
import casciian.bits.Color;
import casciian.bits.ComplexCell;
import casciian.bits.ImageRGB;
import casciian.bits.ArrayImageRGB;
import casciian.bits.Palette256;
import casciian.bits.StringUtils;
import casciian.bits.UnicodeGlyphImage;
import casciian.event.TCommandEvent;
import casciian.event.TInputEvent;
import casciian.event.TKeypressEvent;
import casciian.event.TMouseEvent;
import casciian.event.TPasteEvent;
import casciian.event.TResizeEvent;
import casciian.image.encoders.ImageEncoder;
import casciian.image.encoders.ImageEncoderRegistry;
import casciian.image.encoders.PngImageEncoder;

import static casciian.TCommand.*;
import static casciian.TKeypress.*;

/**
 * This class reads keystrokes and mouse events and emits output to ANSI
 * X3.64 / ECMA-48 type terminals e.g. xterm, linux, vt100, ansi.sys, etc.
 */
public class ECMA48Terminal extends LogicalScreen
    implements TerminalReader, Runnable {

    // ------------------------------------------------------------------------
    // Constants --------------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * OSC sequence identifier for querying/setting the color palette.
     * Used in OSC 4 sequences to query or set individual palette colors (0-255).
     */
    public static final String OSC_PALETTE = "4";

    /**
     * OSC sequence identifier for querying/setting the default foreground color.
     * Used in OSC 10 sequences to query or set the terminal's default text color.
     */
    public static final String OSC_DEFAULT_FORECOLOR = "10";

    /**
     * OSC sequence identifier for querying/setting the default background color.
     * Used in OSC 11 sequences to query or set the terminal's default background color.
     */
    public static final String OSC_DEFAULT_BACKCOLOR = "11";

    /**
     * OSC sequence identifier for querying/setting the mouse pointer shape.
     * Used in OSC 22 sequences to query or set the terminal's mouse pointer.
     * When mouse mode is enabled in xterm, this is used to change the I-beam
     * cursor to an arrow pointer for better visual consistency.
     */
    public static final String OSC_POINTER_SHAPE = "22";

    /**
     * OSC sequence identifier for the terminal clipboard.
     */
    public static final String OSC_CLIPBOARD = "52";

    /**
     * Arrow pointer shape name for xterm OSC 22 sequence.
     */
    private static final String POINTER_SHAPE_LEFT_PTR = "left_ptr";

    /**
     * Default xterm pointer shape to restore
     */
    private static final String POINTER_SHAPE_DEFAULT = "default";

    /**
     * String that XTVERSION should contain if the terminal is Konsole
     */
    private static final String XTVERSION_FOR_KONSOLE = "Konsole";

    /**
     * String that XTVERSION should contain if the terminal is XTerm
     */
    private static final String XTVERSION_FOR_XTERM = "XTerm";

    /**
     * String that XTVERSION should contain if the terminal is Warp
     */
    private static final String XTVERSION_FOR_WARP = "Warp";

    /**
     * String that XTVERSION should contain if the terminal is iTerm2
     */
    private static final String XTVERSION_FOR_ITERM2 = "iTerm2";

    /**
     * Minimum iTerm2 version supporting the no-cursor-movement image option.
     */
    private static final Pattern ITERM2_VERSION = Pattern.compile(
        "iTerm2\\s+(\\d+)\\.(\\d+)");

    /**
     * Maximum encoded payload size retained by the iTerm2 image cache.
     */
    private static final long ITERM2_IMAGE_CACHE_MAX_PAYLOAD_BYTES =
        8L * 1024 * 1024;

    /**
     * VT2026 Begin Synchronized Update (BSU).
     */
    private static final String BEGIN_SYNCHRONIZED_UPDATE = "\033[?2026h";

    /**
     * VT2026 End Synchronized Update (ESU).
     */
    private static final String END_SYNCHRONIZED_UPDATE = "\033[?2026l";

    /**
     * Enable xterm bracketed paste mode.
     */
    private static final String ENABLE_BRACKETED_PASTE = "\033[?2004h";

    /**
     * Disable xterm bracketed paste mode.
     */
    private static final String DISABLE_BRACKETED_PASTE = "\033[?2004l";

    /**
     * Query and select xterm modifyOtherKeys level 2.
     */
    private static final String QUERY_MODIFY_OTHER_KEYS = "\033[?4m";
    private static final String ENABLE_MODIFY_OTHER_KEYS = "\033[>4;2m";
    private static final String RESET_MODIFY_OTHER_KEYS = "\033[>4m";

    /**
     * Sequence that terminates bracketed paste input.
     */
    private static final String BRACKETED_PASTE_END = "\033[201~";

    /**
     * Maximum number of characters that the reusable frame buffer will
     * retain between redraws.
     */
    private static final int FRAME_BUFFER_MAX_CHARS = 65536;

    /**
     * The local hostname used in OSC 7 file:// URIs.
     */
    private static final String HOSTNAME = getHostname();

    /**
     * States in the input parser.
     */
    private enum ParseState {
        GROUND,
        ESCAPE,
        ESCAPE_INTERMEDIATE,
        CSI_ENTRY,
        CSI_PARAM,
        XTVERSION,
        OSC,
        APC,
        MOUSE,
        MOUSE_SGR,
        PASTE,
    }

    /**
     * Available Casciian images support.
     */
    private enum JexerImageOption {
        DISABLED,
        RGB,
    }

    /**
     * Keyboard input protocol currently confirmed for this terminal.
     */
    public enum KeyboardProtocol {
        /** Historical VT input, including its control-key ambiguities. */
        LEGACY,
        /** xterm modifyOtherKeys level 2. */
        MODIFY_OTHER_KEYS,
        /** Kitty's CSI u disambiguated keyboard protocol. */
        KITTY,
    }

    /**
     * Whether XTQMODKEYS has confirmed modifyOtherKeys support.
     */
    public enum ModifyOtherKeysSupport {
        /** No XTQMODKEYS response has arrived. */
        UNKNOWN,
        /** XTQMODKEYS reported a valid level. */
        SUPPORTED,
    }

    /**
     * Available text blink options.
     */
    private enum TextBlinkOption {
        OFF,
        HARD,
        SOFT,
        AUTO,
    }

    // ------------------------------------------------------------------------
    // Variables --------------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Emit debugging to stderr.
     */
    private static final boolean DEBUG_TO_STDERR = false;

    /**
     * The backend that is reading from this terminal.
     */
    private final Backend backend;

    /**
     * The session information.
     */
    private SessionInfo sessionInfo;

    /**
     * The event queue, filled up by a thread reading on input.  This is also
     * the monitor guarding its own contents, so it must never be reassigned.
     */
    private final List<TInputEvent> eventQueue = new ArrayList<>();

    /**
     * If true, we want the reader thread to exit gracefully.
     */
    private volatile boolean stopReaderThread;

    /**
     * The reader thread.  Assigned once by each root constructor.
     */
    private final Thread readerThread;

    /**
     * Parameters being collected.  E.g. if the string is \033[1;3m, then
     * params[0] will be 1 and params[1] will be 3.
     */
    private final List<String> params = new ArrayList<>();

    /**
     * Current parsing state.
     */
    private ParseState state;

    /**
     * The time we entered ESCAPE.  If we get a bare escape without a code
     * following it, this is used to return that bare escape.
     */
    private long escapeTime;

    /**
     * How long to wait for the rest of an ESC [ M mouse report before
     * giving up on it.  (An incomplete UTF-8 character has no timeout: like
     * InputStreamReader, the decoder waits for the rest of it, or replaces
     * it with U+FFFD as soon as a byte arrives that cannot continue it.)
     */
    private static final long INCOMPLETE_INPUT_TIMEOUT_MILLIS = 100;

    /**
     * If true, input is read as raw bytes and decoded here (UTF-8 for text,
     * raw bytes for legacy X10 mouse coordinates).  If false, input is read
     * as characters from a Reader (caller-supplied Readers, or the native
     * Windows console), in which case X10 coordinate bytes 0x80-0xFF may
     * already have been replaced by the Reader's charset decoder.
     */
    private boolean byteInput;

    /**
     * UTF-8 decoder for the byte input path.
     */
    private final Utf8InputDecoder utf8Decoder = new Utf8InputDecoder();

    /**
     * Decoder for the bytes of an ESC [ M mouse report on the byte input
     * path.  Its encoding (X10 vs UTF-8/1005) persists across reports.
     */
    private final LegacyMouseReportDecoder legacyMouseDecoder =
        new LegacyMouseReportDecoder();

    /**
     * The time we entered MOUSE.
     */
    private long mouseTime;

    /**
     * The time we last checked the window size.  We try not to spawn stty
     * more than once per second.
     */
    private long windowSizeTime;

    /**
     * true if mouse1 was down.  Used to report mouse1 on the release event.
     */
    private boolean mouse1;

    /**
     * true if mouse2 was down.  Used to report mouse2 on the release event.
     */
    private boolean mouse2;

    /**
     * true if mouse3 was down.  Used to report mouse3 on the release event.
     */
    private boolean mouse3;

    /**
     * Cache the cursor visibility value so we only emit the sequence when we
     * need to.
     */
    private boolean cursorOn = true;

    /**
     * Cache the last window size to figure out if a TResizeEvent needs to be
     * generated.
     */
    private TResizeEvent windowResize = null;

    /**
     * Window width in pixels.  Used for image support.
     */
    private int widthPixels = 640;

    /**
     * Window height in pixels.  Used for image support.
     */
    private int heightPixels = 400;

    /**
     * Text cell width in pixels.
     */
    private int textWidthPixels = -1;

    /**
     * Text cell height in pixels.
     */
    private int textHeightPixels = -1;

    /**
     * Cached estimated text cell width in pixels.  Computed once from
     * widthPixels / windowWidth and only updated when a fresh CSI 14t
     * response (CSI 4;h;w t) arrives.  This keeps the cell size stable
     * across terminal resizes.
     */
    private int cachedEstimatedTextWidth = -1;

    /**
     * Cached estimated text cell height in pixels.
     */
    private int cachedEstimatedTextHeight = -1;

    /**
     * Text blink option.
     */
    private TextBlinkOption textBlinkOption = TextBlinkOption.AUTO;

    /**
     * If true, blinking text should be visible right now based on the blink
     * time.
     */
    private boolean textBlinkVisible = true;

    /**
     * The percent of "dimming" to do when blinking text is invisible.  0
     * means no blinking; 100 means the foreground color matches the
     * background color.
     */
    private int blinkDimPercent = 100;

    /**
     * The number of millis to wait before switching the blink from visible
     * to invisible.  Set to 0 or negative to disable blinking.
     */
    private long blinkMillis = 500;

    /**
     * The time that the blink last flipped from visible to invisible or
     * from invisible to visible.
     */
    private long lastBlinkTime = 0;

    /**
     * If true, we are operating on a Genuine(tm) XTerm.
     */
    private boolean isGenuineXTerm = false;

    /**
     * If true, we are operating on iTerm2.
     */
    private boolean isITerm2 = false;

    /**
     * If true, emit image data via sixel.
     */
    private boolean sixel = true;

    /**
     * The sixel encoder.
     */
    private SixelEncoder sixelEncoder = null;

    /**
     * If true, ask sixel to be fast and dirty.
     */
    private boolean sixelFastAndDirty = false;

    /**
     * If true, the terminal supports leaving the terminal cursor to the
     * right of sixel images (DECSET 8452).
     */
    private boolean sixelCursorOnRight = false;

    /**
     * The sixel post-rendered string cache.
     * Volatile to ensure visibility when the cache is reset by one thread
     * and accessed by another (e.g., when setSixelPaletteSize() sets it to null
     * while toSixel() reads from it).
     */
    private volatile ImageCache sixelCache = null;

    /**
     * If not DISABLED, emit image data via Casciian image protocol if the
     * terminal supports it.
     */
    private JexerImageOption jexerImageOption = JexerImageOption.RGB;

    /**
     * The Casciian post-rendered string cache.
     * Volatile to ensure visibility when the cache is written by one thread
     * and accessed by another.
     */
    private volatile ImageCache jexerCache = null;

    /**
     * If true, emit image data via the kitty graphics protocol if the
     * terminal supports it.
     */
    private boolean kittyImagesAllowed = true;

    /**
     * If true, the terminal answered the kitty graphics support query.
     */
    private volatile boolean kittyImagesDetected = false;

    /**
     * If true, we are waiting on the reply to the kitty graphics support
     * query, so "ESC _" starts an APC response rather than Alt-_.
     */
    private boolean kittyGraphicsQuery = false;

    /**
     * The expected response body to the kitty graphics support query.
     */
    private static final String KITTY_GRAPHICS_QUERY_PREFIX = "Gi="
        + KittyImageEncoder.QUERY_IMAGE_ID;

    /**
     * The kitty graphics image/placement tracker, or null if not created
     * yet.
     */
    private KittyImageManager kittyImageManager = null;

    /**
     * If true, emit image data via the iTerm2 inline images protocol if
     * the terminal is iTerm2.
     */
    private boolean iterm2ImagesAllowed = true;

    /**
     * If true, XTVERSION identified the terminal as iTerm2, which supports
     * the iTerm2 inline images protocol.
     */
    private volatile boolean iterm2ImagesDetected = false;

    /**
     * The iTerm2 inline images encoder, or null if not created yet.
     */
    private volatile ITerm2ImageEncoder iterm2ImageEncoder = null;

    /**
     * The iTerm2 inline images post-rendered string cache.
     * Volatile to ensure visibility when the cache is written by one thread
     * and accessed by another.
     */
    private volatile ImageCache iterm2Cache = null;

    private ImageSnapshot[][] iterm2RenderedImages = new ImageSnapshot[0][0];

    /**
     * The Unicode glyph post-rendered string cache.
     * Volatile to ensure visibility when the cache is written by one thread
     * and accessed by another.
     */
    private volatile ImageCache unicodeGlyphCache = null;

    /**
     * The number of threads for image rendering.
     */
    private int imageThreadCount = 2;

    /**
     * If true, we changed the mouse pointer shape and need to restore it.
     */
    private boolean mousePointerShapeChanged = false;

    /**
     * If true, then we changed System.in and need to change it back.
     */
    private boolean setRawMode = false;

    /**
     * The terminal implementation used for setting raw/cooked mode.
     */
    private final Terminal terminal;

    /**
     * If true, the DA response has been seen and options that it affects
     * should not be reset in reloadOptions().
     */
    private boolean daResponseSeen = false;

    /**
     * Runtime state for the xterm modifyOtherKeys fallback.  Silence after
     * XTQMODKEYS leaves support UNKNOWN because setting level 2 may still work.
     */
    private volatile ModifyOtherKeysSupport modifyOtherKeysSupport =
        ModifyOtherKeysSupport.UNKNOWN;
    private final AtomicBoolean modifyOtherKeysRequested =
        new AtomicBoolean(false);
    private final AtomicBoolean modifyOtherKeysChangedByUs =
        new AtomicBoolean(false);
    private volatile int modifyOtherKeysOriginalLevel = -1;
    private volatile Thread modifyOtherKeysShutdownHook;

    /**
     * If true, we pushed the Kitty keyboard protocol ("disambiguated keys",
     * CSI u) flags onto the terminal's keyboard mode stack and still owe it
     * a pop.  Guarded so that the pop happens exactly once, whether it comes
     * from closeTerminal() or from the JVM shutdown hook.
     */
    private final AtomicBoolean kittyKeyboardPushed = new AtomicBoolean(false);

    /**
     * Whether the terminal has been observed to actively honor the Kitty
     * keyboard protocol.  Starts UNKNOWN and settles to SUPPORTED or
     * UNSUPPORTED shortly after connecting; see enableKittyKeyboard() for
     * how that determination is made.  Volatile because it is written from
     * the reader thread and read from application code.
     */
    private volatile KittyKeyboard.SupportState kittyKeyboardSupport =
        KittyKeyboard.SupportState.UNKNOWN;

    /**
     * Shutdown hook that pops the Kitty keyboard flags if the application
     * dies without calling closeTerminal().
     */
    private Thread kittyKeyboardShutdownHook;

    /**
     * If true, bracketed paste mode was enabled and must be disabled.
     */
    private final AtomicBoolean bracketedPasteEnabled =
        new AtomicBoolean(false);

    /**
     * Shutdown hook that disables bracketed paste mode if the application
     * exits without calling closeTerminal().
     */
    private Thread bracketedPasteShutdownHook;

    /**
     * The original state of the host terminal's DEC private modes, to be
     * restored on exit.  Per terminal instance.
     */
    private final DecPrivateModes decModes = new DecPrivateModes();

    /**
     * Whether the DEC cleanup has run, guarded by outputLock.
     */
    private boolean decModesCleanedUp;

    /**
     * Shutdown hook that restores the DEC private modes if the application
     * exits without calling closeTerminal().
     */
    private Thread decModesShutdownHook;

    /**
     * If true, '?' was seen in terminal response.
     */
    private boolean decPrivateModeFlag = false;

    /**
     * If true, '>' was seen in a terminal response.
     */
    private boolean xtermPrivateModeFlag = false;

    /**
     * If true, '$' was seen in terminal response.
     */
    private boolean decDollarModeFlag = false;

    /**
     * If true, we are waiting on the XTVERSION response.  (Which might never
     * come if this terminal doesn't support it.  Blech.)
     */
    private boolean xtversionQuery = false;

    /**
     * The string being built by XTVERSION.
     */
    private final StringBuilder xtversionResponse = new StringBuilder();

    /**
     * The string returned by XTVERSION.
     */
    private String terminalVersion = "";

    /**
     * The string being built by OSC.
     */
    private final StringBuilder oscResponse = new StringBuilder();

    /**
     * The string being built by APC.
     */
    private final StringBuilder apcResponse = new StringBuilder();

    /**
     * Pasted text being collected.
     */
    private final StringBuilder pasteText = new StringBuilder();

    /**
     * If true, this terminal has the mouse/keyboard focus.  We default to
     * true because terminals that lack FOCUS_EVENT_MOUSE mode should act
     * normally.
     */
    private boolean hasFocus = true;

    /**
     * If true, this terminal reported (via DECRPM) that it supports
     * Synchronized Output mode (2026).  See
     * <a href="https://gist.github.com/christianparpart/d8a62cc1ab659194337d73e399004036">the
     * Synchronized Output specification</a>
     * for details of this mode.  This only records the probe result: frame
     * wrapping is driven by {@link #synchronizedOutputEnabled}, because the
     * probe response can arrive after several frames have been emitted and
     * terminals without support silently ignore the sequences.
     */
    private volatile boolean hasSynchronizedOutput = false;

    /**
     * If true, wrap each frame in VT2026 Synchronized Output mode.
     * Legacy terminals safely ignore these control sequences, so this
     * defaults to true even before support probing completes.
     */
    private volatile boolean synchronizedOutputEnabled = true;

    /**
     * If true, this terminal requires explicitly overwriting images
     * with black pixels to destroy them.  If false, overwriting
     * images with text will destroy them.  Konsole is the only
     * terminal known at this time that requires
     * explicitlyDestroyImages to be true.
     */
    private boolean explicitlyDestroyImages = false;

    /**
     * The cells containing all-black pixels used to erase images when
     * explicityDestroyImages is true.  Only initialized if needed.
     */
    private ArrayList<Cell> blankImageRow = null;

    /**
     * The time we last flushed output in flushPhysical().
     */
    private long lastFlushTime;

    /**
     * The bytes written so far in the second currently in progress.
     */
    private int bytesPerSecond;

    /**
     * The total bytes written during the last completed second.
     */
    private int lastBytesPerSecond;

    /**
     * The terminal's input.  If an InputStream is not specified in the
     * constructor, then this InputStreamReader will be bound to System.in
     * with UTF-8 encoding.
     */
    private Reader input;

    /**
     * The terminal's output.  If an OutputStream is not specified in the
     * constructor, then this PrintWriter will be bound to System.out with
     * UTF-8 encoding.
     */
    private PrintWriter output;

    /**
     * Serialize writes that must remain atomic on the terminal stream.
     */
    private final Object outputLock = new Object();

    /**
     * Buffer reused by writeFrame() to hand frame characters to the output
     * writer.  Guarded by outputLock.
     */
    private char [] frameBuffer = new char[0];

    /**
     * The listening object that run() wakes up on new input.
     * This field is volatile to ensure visibility across threads when the
     * listener is changed via setListener() while the reader thread is running.
     */
    private volatile Object listener;

    // RGB colors matching the DOS/CGA colors.
    private static int MYBLACK;
    private static int MYRED;
    private static int MYGREEN;
    private static int MYYELLOW;
    private static int MYBLUE;
    private static int MYMAGENTA;
    private static int MYCYAN;
    private static int MYWHITE;
    private static int MYBRIGHT_BLACK;
    private static int MYBRIGHT_RED;
    private static int MYBRIGHT_GREEN;
    private static int MYBRIGHT_YELLOW;
    private static int MYBRIGHT_BLUE;
    private static int MYBRIGHT_MAGENTA;
    private static int MYBRIGHT_CYAN;
    private static int MYBRIGHT_WHITE;
    private static int DEFAULT_FORECOLOR;
    private static int DEFAULT_BACKCOLOR;

    /**
     * LRU cache for rendered image strings.
     * Uses LinkedHashMap with access-order for automatic LRU eviction.
     */
    private static final class ImageSnapshot {
        private final int width;
        private final int height;
        private final int[] pixels;

        ImageSnapshot(final ImageRGB image) {
            width = image.getWidth();
            height = image.getHeight();
            pixels = image.getRGB(0, 0, width, height, null, 0, width);
        }

        boolean matches(final ImageRGB image) {
            if (image == null || width != image.getWidth()
                || height != image.getHeight()) {
                return false;
            }
            if (pixels.length == 0) {
                return true;
            }
            // Bulk copy and vectorized compare: this runs for every image
            // cell on every isDirty() and flush, so per-pixel getRGB(x, y)
            // calls are too slow.
            int[] scratch = MATCH_SCRATCH.get();
            if (scratch.length < pixels.length) {
                scratch = new int[pixels.length];
                MATCH_SCRATCH.set(scratch);
            }
            image.getRGB(0, 0, width, height, scratch, 0, width);
            return Arrays.equals(pixels, 0, pixels.length,
                scratch, 0, pixels.length);
        }

        private static final ThreadLocal<int[]> MATCH_SCRATCH =
            ThreadLocal.withInitial(() -> new int[0]);
    }

    private static class ImageCache {

        private record Entry(String data, List<ImageSnapshot> snapshots,
                             long cost) {
        }

        /**
         * The entries stored in the cache using LinkedHashMap for LRU ordering.
         * LinkedHashMap with accessOrder=true automatically moves accessed entries to the end,
         * making the first entry always the least recently used.
         */
        private final java.util.LinkedHashMap<String, Entry> cache;

        /**
         * The maximum number of entries retained.
         */
        private final int maxEntries;

        /**
         * The maximum encoded payload size retained, or {@link Long#MAX_VALUE}
         * when the cache is limited only by entry count.
         */
        private final long maxPayloadBytes;

        /**
         * The encoded payload size currently retained.
         */
        private long cachedPayloadBytes;

        /**
         * Approximate number of characters per hashCode in the cache key.
         * Used for StringBuilder capacity estimation.
         */
        private static final int CHARS_PER_HASHCODE = 10;

        /**
         * Public constructor.
         *
         * @param maxSize the maximum number of entries
         */
        public ImageCache(final int maxSize) {
            this(maxSize, Long.MAX_VALUE);
        }

        /**
         * Constructor for a cache limited by both entry count and encoded
         * payload size.
         *
         * @param maxEntries the maximum number of entries
         * @param maxPayloadBytes the maximum encoded payload size in bytes
         */
        public ImageCache(final int maxEntries, final long maxPayloadBytes) {
            this.maxEntries = maxEntries;
            this.maxPayloadBytes = maxPayloadBytes;
            this.cache = new java.util.LinkedHashMap<>(
                Math.min(maxEntries + 1, 16), 0.75f, true);
        }

        /**
         * Make a unique key for a list of cells.
         *
         * @param cells the cells
         * @return the key
         */
        private String makeKey(final ArrayList<Cell> cells) {
            StringBuilder sb = new StringBuilder(cells.size() * CHARS_PER_HASHCODE);
            for (Cell cell : cells) {
                ImageRGB image = cell.getImage();
                sb.append(cell.hashCode()).append('/')
                    .append(image.getWidth()).append('x')
                    .append(image.getHeight()).append(';');
            }
            return sb.toString();
        }

        /**
         * Get an entry from the cache.
         *
         * @param cells the list of cells that are the cache key
         * @return the image string representing these cells, or null if this
         * list of cells is not in the cache
         */
        public synchronized String get(final ArrayList<Cell> cells) {
            Entry entry = cache.get(makeKey(cells));
            if (entry == null) {
                return null;
            }
            if (entry.snapshots() != null) {
                if (entry.snapshots().size() != cells.size()) {
                    return null;
                }
                for (int i = 0; i < cells.size(); i++) {
                    if (!entry.snapshots().get(i).matches(cells.get(i).getImage())) {
                        return null;
                    }
                }
            }
            return entry.data();
        }

        /**
         * Put an entry into the cache.
         *
         * @param cells the list of cells that are the cache key
         * @param data  the image string representing these cells
         */
        public synchronized void put(final ArrayList<Cell> cells, final String data) {
            String key = makeKey(cells);
            long cost = data.length();
            if (maxPayloadBytes != Long.MAX_VALUE) {
                cost = 128L + 2L * (data.length() + (long) key.length());
                for (Cell cell : cells) {
                    ImageRGB image = cell.getImage();
                    cost += 64L + 4L * image.getWidth() * image.getHeight();
                }
            }
            if (cost > maxPayloadBytes) {
                Entry previous = cache.remove(key);
                if (previous != null) {
                    cachedPayloadBytes -= previous.cost();
                }
                return;
            }
            List<ImageSnapshot> snapshots = maxPayloadBytes == Long.MAX_VALUE
                ? null : cells.stream()
                    .map(cell -> new ImageSnapshot(cell.getImage())).toList();
            Entry previous = cache.put(key, new Entry(data, snapshots, cost));
            if (previous != null) {
                cachedPayloadBytes -= previous.cost();
            }
            cachedPayloadBytes += cost;
            while ((cache.size() > maxEntries)
                || (cachedPayloadBytes > maxPayloadBytes)) {
                java.util.Iterator<java.util.Map.Entry<String, Entry>> iterator =
                    cache.entrySet().iterator();
                java.util.Map.Entry<String, Entry> eldest = iterator.next();
                cachedPayloadBytes -= eldest.getValue().cost();
                iterator.remove();
            }
        }
    }

    // ------------------------------------------------------------------------
    // Constructors -----------------------------------------------------------
    // ------------------------------------------------------------------------

    // Static constructor.
    static {
        setCGAColors();
    }

    /**
     * Constructor sets up state for getEvent().  If either windowWidth or
     * windowHeight are less than 1, the terminal is not resized.
     *
     * @param backend      the backend that will read from this terminal
     * @param listener     the object this backend needs to wake up when new
     *                     input comes in
     * @param input        an InputStream connected to the remote user, or null for
     *                     System.in.  If System.in is used, then on non-Windows systems it will
     *                     be put in raw mode; closeTerminal() will (blindly!) put System.in in
     *                     cooked mode.  input is read as raw bytes where the terminal
     *                     allows it and decoded as UTF-8 (legacy X10 mouse
     *                     coordinates are decoded from the raw bytes).
     * @param output       an OutputStream connected to the remote user, or null
     *                     for System.out.  output is always converted to a Writer with UTF-8
     *                     encoding.
     * @param windowWidth  the number of text columns to start with
     * @param windowHeight the number of text rows to start with
     * @throws UnsupportedEncodingException if an exception is thrown when
     *                                      creating the InputStreamReader
     */
    @SuppressWarnings("this-escape")
    public ECMA48Terminal(final Backend backend, final Object listener,
                          final InputStream input, final OutputStream output,
                          final int windowWidth,
                          final int windowHeight) throws UnsupportedEncodingException {

        this(backend, listener, input, output);

        // Send dtterm/xterm sequences, which will probably not work because
        // allowWindowOps is defaulted to false.
        if ((windowWidth > 0) && (windowHeight > 0)) {
            if (DEBUG_TO_STDERR) {
                System.err.println("ECMA48Terminal() request screen size " +
                    getWidth() + " x " + getHeight());
            }

            String resizeString = String.format("\033[8;%d;%dt", windowHeight,
                windowWidth);
            synchronized (outputLock) {
                this.output.write(resizeString);
                this.output.flush();
            }
        }
    }

    /**
     * Constructor sets up state for getEvent().
     *
     * @param backend  the backend that will read from this terminal
     * @param listener the object this backend needs to wake up when new
     *                 input comes in
     * @param input    an InputStream connected to the remote user, or null for
     *                 System.in.  If System.in is used, then on non-Windows systems it will
     *                 be put in raw mode; closeTerminal() will (blindly!) put System.in in
     *                 cooked mode.  input is read as raw bytes where the terminal
     *                 allows it and decoded as UTF-8 (legacy X10 mouse
     *                 coordinates are decoded from the raw bytes).
     * @param output   an OutputStream connected to the remote user, or null
     *                 for System.out.  output is always converted to a Writer with UTF-8
     *                 encoding.
     * @throws UnsupportedEncodingException if an exception is thrown when
     *                                      creating the InputStreamReader
     */
    @SuppressWarnings("this-escape")
    public ECMA48Terminal(final Backend backend, final Object listener,
                          final InputStream input,
                          final OutputStream output) throws UnsupportedEncodingException {

        this.backend = backend;

        resetParser();
        mouse1 = false;
        mouse2 = false;
        mouse3 = false;
        stopReaderThread = false;
        this.listener = listener;

        // Always create a terminal instance - it manages streams and features
        terminal = TerminalFactory.create(input, output, DEBUG_TO_STDERR);
        byteInput = terminal.isByteInputSupported();

        this.input = terminal.getReader();

        // Set raw mode if using system input
        if (input == null) {
            sttyRaw();
            setRawMode = true;
        }

        if (input instanceof SessionInfo inputAsSessionInfo) {
            // This is a TelnetInputStream that exposes window size and
            // environment variables from the telnet layer.
            sessionInfo = inputAsSessionInfo;
        }

        if (sessionInfo == null) {
            if (input == null) {
                // Reading right off the tty
                sessionInfo = new TTYSessionInfo(terminal);
            } else {
                sessionInfo = new TSessionInfo();
            }
        }

        // Get output writer from terminal
        this.output = terminal.getWriter();

        synchronized (outputLock) {
            // Request xterm version.  Due to the ambiguity between the response
            // and Alt-P, this must be the first thing to request.
            this.output.printf("%s", xtermReportVersion());

            // Request xterm report window/cell dimensions in pixels
            this.output.printf("%s", xtermReportPixelDimensions());

            // Remember the host terminal's DEC private modes before any of
            // them is changed, to put them back on exit.  The answers are
            // matched by mode number; Device Attributes below closes the
            // window in which a first answer is accepted.
            this.output.printf("%s", decModes.queryAll());
            registerDecModesShutdownHook();

            // Enable mouse reporting.  This also switches to the alternate
            // screen buffer (smcup), which is why the Kitty keyboard flags are
            // pushed only after this call, below: the protocol spec requires
            // terminals to keep independent keyboard mode stacks for the main
            // and alternate screens, so pushing before the switch would land
            // the flags on the stack Casciian never actually runs on, and they
            // would silently have no effect.
            this.terminal.enableMouseReporting(true);

            // Ask whether UTF-8 mouse coordinates (1005) took effect, to
            // tell legacy X10 reports from 1005 reports (both start with
            // ESC [ M).  See LegacyMouseReportDecoder.
            this.output.printf("%s", xtermQueryMode(1005));

            enableBracketedPaste();

            // Ask for the Kitty keyboard protocol ("disambiguated keys").
            // Terminals that do not support it, or have it turned off, ignore
            // this and keep sending legacy VT sequences.  This must be sent
            // before the Device Attributes request below: DA is answered by
            // every terminal, so seeing its response without having first seen
            // a reply to our capability query is how we conclude the protocol
            // is not active (see enableKittyKeyboard()).
            enableKittyKeyboard();

            // Ask whether the kitty graphics protocol is available.  Like
            // the keyboard query above, this must precede Device
            // Attributes: a reply arriving before the DA response means
            // the protocol is supported.
            queryKittyGraphics();

            // Request Device Attributes
            this.output.printf("\033[c");

            // Enable metaSendsEscape
            this.output.printf("%s", xtermMetaSendsEscape(true));

            // Request xterm report Synchronized Output support
            this.output.printf("%s", xtermQueryMode(2026));

            // Send CGA palette to terminal (unless using terminal's native
            // palette)
            if (!SystemProperties.isUseTerminalPalette()) {
                sendPalette();
            }

            // Request xterm report its ANSI colors
            this.output.printf("%s", xtermQueryAnsiColors());

            // Request xterm report sixelCursorOnRight support
            this.output.printf("%s", xtermQueryMode(8452));

            // Request xterm report its screen size
            this.output.printf("%s", xtermQueryWindowSize());

            this.output.flush();
        }

        // Query the screen size locally
        sessionInfo.queryWindowSize();
        setDimensions(sessionInfo.getWindowWidth(),
            sessionInfo.getWindowHeight());

        // Hang onto the window size
        windowResize = new TResizeEvent(backend, TResizeEvent.Type.SCREEN,
            sessionInfo.getWindowWidth(), sessionInfo.getWindowHeight());

        reloadOptions();

        // Spin up the input reader
        readerThread = new Thread(this);
        readerThread.start();

        // Clear the screen
        synchronized (outputLock) {
            this.output.write(clearAll());
            this.output.flush();
        }

    }

    /**
     * Constructor sets up state for getEvent().
     *
     * @param backend    the backend that will read from this terminal
     * @param listener   the object this backend needs to wake up when new
     *                   input comes in
     * @param input      the InputStream underlying 'reader'.  Its available()
     *                   method is used to determine if reader.read() will block or not.
     * @param reader     a Reader connected to the remote user.
     * @param writer     a PrintWriter connected to the remote user.
     * @param setRawMode if true, set System.in into raw mode with stty.
     *                   This should in general not be used.  It is here solely for Demo3,
     *                   which uses System.in.
     * @throws IllegalArgumentException if input, reader, or writer are null.
     */
    @SuppressWarnings("this-escape")
    public ECMA48Terminal(final Backend backend, final Object listener,
                          final InputStream input, final Reader reader, final PrintWriter writer,
                          final boolean setRawMode) {

        if (input == null) {
            throw new IllegalArgumentException("InputStream must be specified");
        }
        if (reader == null) {
            throw new IllegalArgumentException("Reader must be specified");
        }
        if (writer == null) {
            throw new IllegalArgumentException("Writer must be specified");
        }

        this.backend = backend;

        resetParser();

        mouse1 = false;
        mouse2 = false;
        mouse3 = false;
        stopReaderThread = false;
        this.listener = listener;

        // Create a terminal instance with the pre-wired streams
        // This allows future delegation of terminal features
        terminal = TerminalFactory.create(input, reader, writer, DEBUG_TO_STDERR);
        // The caller's Reader is the only consumer of the stream.
        byteInput = terminal.isByteInputSupported();

        this.input = reader;

        if (setRawMode) {
            sttyRaw();
        }
        this.setRawMode = setRawMode;

        if (input instanceof SessionInfo) {
            // This is a TelnetInputStream that exposes window size and
            // environment variables from the telnet layer.
            sessionInfo = (SessionInfo) input;
        }
        if (sessionInfo == null) {
            if (setRawMode) {
                // Reading right off the tty
                sessionInfo = new TTYSessionInfo(terminal);
            } else {
                sessionInfo = new TSessionInfo();
            }
        }

        this.output = writer;

        synchronized (outputLock) {
            // Request xterm version.  Due to the ambiguity between the response
            // and Alt-P, this must be the first thing to request.
            this.output.printf("%s", xtermReportVersion());

            // Request xterm report window/cell dimensions in pixels
            this.output.printf("%s", xtermReportPixelDimensions());

        // Remember the host terminal's DEC private modes before any of
        // them is changed, to put them back on exit.  The answers are
        // matched by mode number; Device Attributes below closes the
        // window in which a first answer is accepted.
        this.output.printf("%s", decModes.queryAll());
        registerDecModesShutdownHook();

        // Enable mouse reporting.  This also switches to the alternate
        // screen buffer (smcup), which is why the Kitty keyboard flags are
        // pushed only after this call, below: the protocol spec requires
        // terminals to keep independent keyboard mode stacks for the main
        // and alternate screens, so pushing before the switch would land
        // the flags on the stack Casciian never actually runs on, and they
        // would silently have no effect.
            this.terminal.enableMouseReporting(true);

            // Ask whether UTF-8 mouse coordinates (1005) took effect, to
            // tell legacy X10 reports from 1005 reports (both start with
            // ESC [ M).  See LegacyMouseReportDecoder.
            this.output.printf("%s", xtermQueryMode(1005));

        enableBracketedPaste();

        // Ask for the Kitty keyboard protocol ("disambiguated keys").
        // Terminals that do not support it, or have it turned off, ignore
        // this and keep sending legacy VT sequences.  This must be sent
        // before the Device Attributes request below: DA is answered by
        // every terminal, so seeing its response without having first seen
        // a reply to our capability query is how we conclude the protocol
        // is not active (see enableKittyKeyboard()).
        enableKittyKeyboard();

        // Ask whether the kitty graphics protocol is available.  Like the
        // keyboard query above, this must precede Device Attributes.
        queryKittyGraphics();

        // Request Device Attributes
        this.output.printf("\033[c");

            // Enable metaSendsEscape
            this.output.printf("%s", xtermMetaSendsEscape(true));

            // Request xterm report Synchronized Output support
            this.output.printf("%s", xtermQueryMode(2026));

            // Send CGA palette to terminal (unless using terminal's native
            // palette)
            if (!SystemProperties.isUseTerminalPalette()) {
                sendPalette();
            }

            // Request xterm report its ANSI colors
            this.output.printf("%s", xtermQueryAnsiColors());

            // Request xterm report its screen size
            this.output.printf("%s", xtermQueryWindowSize());

            this.output.flush();
        }

        // Query the screen size locally
        sessionInfo.queryWindowSize();
        setDimensions(sessionInfo.getWindowWidth(),
            sessionInfo.getWindowHeight());

        // Hang onto the window size
        windowResize = new TResizeEvent(backend, TResizeEvent.Type.SCREEN,
            sessionInfo.getWindowWidth(), sessionInfo.getWindowHeight());

        reloadOptions();

        // Spin up the input reader
        readerThread = new Thread(this);
        readerThread.start();

        // Clear the screen
        synchronized (outputLock) {
            this.output.write(clearAll());
            this.output.flush();
        }
    }

    /**
     * Constructor sets up state for getEvent().
     *
     * @param backend  the backend that will read from this terminal
     * @param listener the object this backend needs to wake up when new
     *                 input comes in
     * @param input    the InputStream underlying 'reader'.  Its available()
     *                 method is used to determine if reader.read() will block or not.
     * @param reader   a Reader connected to the remote user.
     * @param writer   a PrintWriter connected to the remote user.
     * @throws IllegalArgumentException if input, reader, or writer are null.
     */
    public ECMA48Terminal(final Backend backend, final Object listener,
                          final InputStream input, final Reader reader,
                          final PrintWriter writer) {

        this(backend, listener, input, reader, writer, false);
    }

    // ------------------------------------------------------------------------
    // LogicalScreen ----------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Set the window title.
     *
     * @param title the new title
     */
    @Override
    public void setTitle(final String title) {
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.write(getSetTitleString(title));
                writer.flush();
            }
        }
    }

    /**
     * Report the current working directory to the terminal (OSC 7).
     *
     * @param directory the new working directory
     */
    @Override
    public void setWorkingDirectory(final String directory) {
        if ((directory == null) || directory.isEmpty()) {
            return;
        }
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.write(getSetWorkingDirectoryString(directory));
                writer.flush();
            }
        }
    }

    @Override
    public boolean isDirty() {
        if (super.isDirty()) {
            return true;
        }
        synchronized (this) {
            if (isITerm2ImagesActive()) {
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        if (logical[x][y].isImage()
                            && (!matchesITerm2RenderedImage(x, y)
                                || (isITerm2BackgroundPainted()
                                    && attrToBackgroundColor(logical[x][y])
                                        != attrToBackgroundColor(physical[x][y])))) {
                            return true;
                        }
                    }
                }
            }
            if (isKittyImagesActive() && kittyImageManager != null) {
                final boolean paintBackground = isKittyBackgroundPainted();
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width;) {
                        if (!logical[x][y].isImage()) {
                            if (kittyImageManager.getPlacedImageId(x, y) != 0) {
                                return true;
                            }
                            x++;
                            continue;
                        }
                        int start = x;
                        List<Cell> cells = new ArrayList<>();
                        while (x < width && logical[x][y].isImage()) {
                            Cell cell = logical[x][y];
                            if (paintBackground && (attrToBackgroundColor(cell)
                                != attrToBackgroundColor(physical[x][y]))) {
                                return true;
                            }
                            cells.add(cell);
                            x++;
                        }
                        if (!kittyImageManager.matchesPlacement(start, y, cells)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * Push the logical screen to the physical device.
     */
    @Override
    public void flushPhysical() {
        StringBuilder sb = new StringBuilder();
        if ((cursorVisible)
            && (cursorY >= 0)
            && (cursorX >= 0)
            && (cursorY <= height - 1)
            && (cursorX <= width - 1)
        ) {
            flushString(sb);
            sb.append(cursor(true));
            sb.append(gotoXY(cursorX, cursorY));
        } else {
            sb.append(cursor(false));
            flushString(sb);
        }

        // See if it is time to flip the blink time.
        long nowTime = System.currentTimeMillis();
        if ((blinkMillis > 0)
            && (nowTime >= blinkMillis + lastBlinkTime)
        ) {
            lastBlinkTime = nowTime;
            textBlinkVisible = !textBlinkVisible;
        } else if (blinkMillis <= 0) {
            textBlinkVisible = true;
        }

        final int frameChars = sb.length();
        final boolean wrapFrame = synchronizedOutputEnabled && (frameChars > 0);
        int frameLength = frameChars;
        if (wrapFrame) {
            frameLength += BEGIN_SYNCHRONIZED_UPDATE.length()
                + END_SYNCHRONIZED_UPDATE.length();
        }
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                if (frameChars > 0) {
                    if (DEBUG_TO_STDERR) {
                        if (wrapFrame) {
                            System.err.printf("Writing %d bytes to terminal (sync)\n",
                                frameLength);
                            System.err.printf("flushPhysical() %s%s%s\n",
                                BEGIN_SYNCHRONIZED_UPDATE, sb,
                                END_SYNCHRONIZED_UPDATE);
                        } else {
                            System.err.printf("Writing %d bytes to terminal\n",
                                frameLength);
                        }
                    }
                    if (wrapFrame) {
                        writer.write(BEGIN_SYNCHRONIZED_UPDATE);
                    }
                    writeFrame(writer, sb);
                    if (wrapFrame) {
                        writer.write(END_SYNCHRONIZED_UPDATE);
                    }
                }
                writer.flush();

                long now = System.currentTimeMillis();
                if ((now / 1000) == (lastFlushTime / 1000)) {
                    bytesPerSecond += frameLength;
                } else {
                    // The second rolled over: publish what it accumulated and
                    // start the new second with this frame.
                    lastBytesPerSecond = bytesPerSecond;
                    bytesPerSecond = frameLength;
                }
                lastFlushTime = now;
            }
        }
    }

    /**
     * Write the contents of a rendered frame to the terminal without
     * allocating a String copy of it.  Frames up to
     * {@link #FRAME_BUFFER_MAX_CHARS} are copied into a buffer that is reused
     * across redraws; larger frames (for example those carrying image data)
     * use a temporary buffer so that the memory is not retained.  Callers
     * must hold outputLock.
     *
     * @param writer the writer to send the frame to
     * @param frame  the rendered frame
     */
    private void writeFrame(final PrintWriter writer,
        final StringBuilder frame) {

        int length = frame.length();
        char [] buffer;
        if (length <= FRAME_BUFFER_MAX_CHARS) {
            if (frameBuffer.length < length) {
                frameBuffer = new char[length];
            }
            buffer = frameBuffer;
        } else {
            buffer = new char[length];
        }
        frame.getChars(0, length, buffer, 0);
        writer.write(buffer, 0, length);
    }

    /**
     * Resize the physical screen to match the logical screen dimensions.
     */
    @Override
    public void resizeToScreen() {
        if (backend.isReadOnly()) {
            return;
        }
        if (!daResponseSeen) {
            if (DEBUG_TO_STDERR) {
                System.err.println("resizeToScreen() -- ABORT no DA seen --");
            }
            // Do not resize immediately until we have seen device
            // attributes.
            return;
        }

        if (DEBUG_TO_STDERR) {
            System.err.println("resizeToScreen() " + getWidth() + " x " +
                getHeight());
        }

        // Send dtterm/xterm sequences, which will probably not work because
        // allowWindowOps is defaulted to false.
        String resizeString = String.format("\033[8;%d;%dt", getHeight(),
            getWidth());
        if (output != null) {
            synchronized (outputLock) {
                PrintWriter writer = output;
                if (writer != null) {
                    writer.write(resizeString);
                    writer.flush();
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // TerminalReader ---------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Check if there are events in the queue.
     *
     * @return if true, getEvents() has something to return to the backend
     */
    public boolean hasEvents() {
        synchronized (eventQueue) {
            return !eventQueue.isEmpty();
        }
    }

    /**
     * Return any events in the IO queue.
     *
     * @param queue list to append new events to.  Callers use this list as
     *              its own monitor (see TApplication.primaryEventHandler()),
     *              so it is locked here as well for the benefit of callers
     *              that do not already hold it.  The lock is re-entrant for
     *              those that do.
     */
    @SuppressWarnings("SynchronizationOnLocalVariableOrMethodParameter")
    public void getEvents(final List<TInputEvent> queue) {
        synchronized (eventQueue) {
            if (!eventQueue.isEmpty()) {
                synchronized (queue) {
                    queue.addAll(eventQueue);
                }
                eventQueue.clear();
            }
        }
    }

    /**
     * Restore terminal to normal state.
     */
    public void closeTerminal() {

        // System.err.println("=== closeTerminal() ==="); System.err.flush();

        // Tell the reader thread to stop looking at input
        stopReaderThread = true;
        try {
            readerThread.join();
        } catch (InterruptedException e) {
            if (DEBUG_TO_STDERR) {
                //noinspection CallToPrintStackTrace
                e.printStackTrace();
            }
            Thread.currentThread().interrupt();
        }

        // Pop the Kitty keyboard protocol flags before anything can close
        // the output stream, so the host terminal is back in standard input
        // mode.
        restoreModifyOtherKeys();
        disableKittyKeyboard();
        disableBracketedPaste();

        // Restore original xterm mouse pointer shape if it was changed
        restoreXtermMousePointer();

        restorePalette();

        // Free any kitty graphics images while still on the alternate
        // screen.
        String kittyReset = "";
        synchronized (this) {
            if (kittyImageManager != null) {
                kittyReset = kittyImageManager.reset(0, 0);
            }
        }

        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.write(kittyReset);
                restoreDecModes();
                writer.flush();
            }
        }
        removeDecModesShutdownHook();

        if (setRawMode) {
            sttyCooked();
            setRawMode = false;
            // We don't close System.in/out
        } else {
            // Shut down the streams, this should wake up the reader thread
            // and make it exit.
            if (input != null) {
                try {
                    input.close();
                } catch (IOException e) {
                    // SQUASH
                }
                input = null;
            }
            synchronized (outputLock) {
                if (output != null) {
                    output.close();
                    output = null;
                }
            }
        }

        closeTerminalImpl();
    }

    /**
     * Push the Kitty keyboard protocol flags onto the terminal's keyboard
     * mode stack, and register a shutdown hook that pops them again if the
     * application dies before closeTerminal() runs.
     */
    private void enableKittyKeyboard() {
        if (!SystemProperties.isEcma48KittyKeyboard()) {
            // We were told not to ask.  From the application's point of
            // view this has the same effect as the terminal refusing: no
            // keystroke will ever be disambiguated.
            kittyKeyboardSupport = KittyKeyboard.SupportState.UNSUPPORTED;
            return;
        }
        if (output == null) {
            return;
        }
        if (!kittyKeyboardPushed.compareAndSet(false, true)) {
            return;
        }

        // Push the flags, then immediately ask the terminal to report them
        // back.  A terminal that honors the protocol answers with
        // "CSI ? flags u"; one that does not (or has the feature turned off
        // in its own config, as WezTerm does by default) stays silent.  The
        // Device Attributes request sent right after this in the
        // constructor is the sentinel that turns that silence into a
        // definite answer: see the 'c' case in processChar().
        output.printf("%s%s", KittyKeyboard.ENABLE, KittyKeyboard.QUERY);

        kittyKeyboardShutdownHook = new Thread(this::disableKittyKeyboard,
            "casciian-kitty-keyboard-restore");
        try {
            Runtime.getRuntime().addShutdownHook(kittyKeyboardShutdownHook);
        } catch (IllegalStateException e) {
            // The JVM is already shutting down.  Nothing to register.
            kittyKeyboardShutdownHook = null;
        }
    }

    /**
     * Pop the Kitty keyboard protocol flags, returning the host terminal to
     * standard input mode.  Safe to call more than once, and safe to call
     * from the shutdown hook.
     */
    private void disableKittyKeyboard() {
        synchronized (outputLock) {
            if (!kittyKeyboardPushed.compareAndSet(true, false)) {
                return;
            }
            PrintWriter out = output;
            if (out != null) {
                out.printf("%s", KittyKeyboard.DISABLE);
                out.flush();
            }
        }

        Thread hook = kittyKeyboardShutdownHook;
        kittyKeyboardShutdownHook = null;
        if ((hook != null) && (hook != Thread.currentThread())) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // The JVM is already shutting down, the hook will simply be
                // a no-op when it runs.
            }
        }
    }

    /**
     * Query the current xterm modifyOtherKeys level and request level 2.
     * Kitty must already have been found unavailable.  The query does not
     * block activation: unsupported terminals safely ignore both commands.
     */
    private void beginModifyOtherKeysNegotiation() {
        if ((kittyKeyboardSupport != KittyKeyboard.SupportState.UNSUPPORTED)
            || (SystemProperties.getEcma48ModifyOtherKeys()
                == SystemProperties.ModifyOtherKeysMode.DISABLED)
            || !modifyOtherKeysRequested.compareAndSet(false, true)
        ) {
            return;
        }

        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer == null) {
                modifyOtherKeysRequested.set(false);
                return;
            }
            modifyOtherKeysChangedByUs.set(true);
            writer.printf("%s%s", QUERY_MODIFY_OTHER_KEYS,
                ENABLE_MODIFY_OTHER_KEYS);
            writer.flush();
        }

        modifyOtherKeysShutdownHook = new Thread(
            this::restoreModifyOtherKeys,
            "casciian-modify-other-keys-restore");
        try {
            Runtime.getRuntime().addShutdownHook(
                modifyOtherKeysShutdownHook);
        } catch (IllegalStateException e) {
            modifyOtherKeysShutdownHook = null;
        }
    }

    /**
     * Record an XTQMODKEYS response.  Command ordering means the reported
     * value is the level from before Casciian's level-2 request.
     */
    private void recordModifyOtherKeysLevel() {
        if (!modifyOtherKeysRequested.get() || (params.size() != 2)
            || !"4".equals(params.getFirst())
        ) {
            return;
        }
        try {
            int level = Integer.parseInt(params.get(1));
            if ((level < 0) || (level > 2)) {
                return;
            }
            modifyOtherKeysOriginalLevel = level;
            modifyOtherKeysSupport = ModifyOtherKeysSupport.SUPPORTED;
            if (level == 2) {
                modifyOtherKeysChangedByUs.set(false);
                removeModifyOtherKeysShutdownHook();
            }
        } catch (NumberFormatException e) {
            // Ignore malformed terminal responses.
        }
    }

    /**
     * Restore exactly the modifyOtherKeys state Casciian changed.  When the
     * original level is unknown, use xterm's reset-to-initial form rather than
     * guessing level 0.
     */
    private void restoreModifyOtherKeys() {
        if (!modifyOtherKeysChangedByUs.compareAndSet(true, false)) {
            removeModifyOtherKeysShutdownHook();
            return;
        }
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                if (modifyOtherKeysOriginalLevel >= 0) {
                    writer.printf("\033[>4;%dm",
                        modifyOtherKeysOriginalLevel);
                } else {
                    writer.print(RESET_MODIFY_OTHER_KEYS);
                }
                writer.flush();
            }
        }
        removeModifyOtherKeysShutdownHook();
    }

    /**
     * Remove the modifyOtherKeys shutdown hook after restoration.
     */
    private void removeModifyOtherKeysShutdownHook() {
        Thread hook = modifyOtherKeysShutdownHook;
        modifyOtherKeysShutdownHook = null;
        if ((hook != null) && (hook != Thread.currentThread())) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // The JVM is already shutting down.
            }
        }
    }

    /**
     * Enable xterm bracketed paste mode and arrange to restore it on JVM
     * shutdown.
     */
    private void enableBracketedPaste() {
        synchronized (outputLock) {
            PrintWriter writer = output;
            if ((writer == null)
                || !bracketedPasteEnabled.compareAndSet(false, true)
            ) {
                return;
            }
            writer.print(ENABLE_BRACKETED_PASTE);
        }

        bracketedPasteShutdownHook = new Thread(this::disableBracketedPaste,
            "casciian-bracketed-paste-restore");
        try {
            Runtime.getRuntime().addShutdownHook(bracketedPasteShutdownHook);
        } catch (IllegalStateException e) {
            bracketedPasteShutdownHook = null;
        }
    }

    /**
     * Disable xterm bracketed paste mode.  Safe to call more than once and
     * safe to call from the shutdown hook.
     */
    private void disableBracketedPaste() {
        if (!bracketedPasteEnabled.compareAndSet(true, false)) {
            return;
        }

        synchronized (outputLock) {
            PrintWriter writer = output;
            // When the original state is known, restoreDecModes() puts it
            // back instead of this fixed cleanup.
            if ((writer != null) && !decModes.willRestore(2004)) {
                writer.print(DISABLE_BRACKETED_PASTE);
                writer.flush();
            }
        }

        Thread hook = bracketedPasteShutdownHook;
        bracketedPasteShutdownHook = null;
        if ((hook != null) && (hook != Thread.currentThread())) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // The JVM is already shutting down.
            }
        }
    }

    /**
     * Register a shutdown hook that restores the DEC private modes if the
     * application dies before closeTerminal() runs.
     */
    private void registerDecModesShutdownHook() {
        decModesShutdownHook = new Thread(this::restoreDecModes,
            "casciian-dec-modes-restore");
        try {
            Runtime.getRuntime().addShutdownHook(decModesShutdownHook);
        } catch (IllegalStateException e) {
            decModesShutdownHook = null;
        }
    }

    /**
     * Remove the DEC private modes shutdown hook.
     */
    private void removeDecModesShutdownHook() {
        Thread hook = decModesShutdownHook;
        decModesShutdownHook = null;
        if ((hook != null) && (hook != Thread.currentThread())) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // The JVM is already shutting down.
            }
        }
    }

    /**
     * Run the fixed terminal cleanup and then restore captured DEC private
     * modes.  Safe to call more than once and from the shutdown hook.
     */
    private void restoreDecModes() {
        synchronized (outputLock) {
            PrintWriter writer = output;
            if ((writer != null) && !decModesCleanedUp) {
                decModesCleanedUp = true;
                disableKittyKeyboard();
                terminal.enableMouseReporting(false);
                writer.printf("%s%s", cursor(true), defaultColor());
                writer.write(END_SYNCHRONIZED_UPDATE);
                writer.write(decModes.takeRestoreSequence());
                writer.flush();
            }
        }
    }

    /**
     * Restore the terminal's palette to its original state.
     */
    private void restorePalette() {
        if (SystemProperties.isUseTerminalPalette()) {
            return;
        }
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer == null) {
                return;
            }
            writer.print("\033]104\033\\");
            writer.flush();
        }
    }

    /**
     * Set listener to a different Object.
     *
     * @param listener the new listening object that run() wakes up on new
     *                 input
     */
    public void setListener(final Object listener) {
        this.listener = listener;
    }

    /**
     * Reload options from System properties.
     */
    public void reloadOptions() {
        if (DEBUG_TO_STDERR) {
            System.err.println("reloadOptions()");
        }

        // Default to sixel enabled.
        sixel = !System.getProperty("casciian.ECMA48.sixel", "true").equals("false");
        // Default to HQ quantizer.
        sixelEncoder = new HQSixelEncoder();

        sixelFastAndDirty = System.getProperty(
            "casciian.ECMA48.sixelFastAndDirty", "false").equals("true");
        sixelEncoder.reloadOptions();

        // Request xterm use the sixel settings we want
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.printf("%s", xtermSetSixelSettings());
            }
        }

        if (!daResponseSeen) {
            // Default to using JPG Casciian images if terminal supports it.
            String jexerImageStr = System.getProperty("casciian.ECMA48.jexerImages",
                "rgb").toLowerCase();
            if (jexerImageStr.equals("false")) {
                jexerImageOption = JexerImageOption.DISABLED;
            } else if (jexerImageStr.equals("rgb")) {
                jexerImageOption = JexerImageOption.RGB;
            }
        }

        reloadKittyImageOptions();
        reloadITerm2ImageOptions();

        String destroyImagesStr = System.getProperty("casciian.ECMA48.explicitlyDestroyImages",
            "auto").toLowerCase();
        explicitlyDestroyImages = destroyImagesStr.equals("true");

        // Image thread count.
        imageThreadCount = 2;
        try {
            imageThreadCount = Integer.parseInt(System.getProperty(
                "casciian.ECMA48.imageThreadCount", "2"));
            if (imageThreadCount < 1) {
                imageThreadCount = 1;
            }
        } catch (NumberFormatException e) {
            // SQUASH
        }

        // For text blinking, "auto" acts like "hard" except for genuine
        // XTerm where it acts like "soft".
        String textBlinkStr = System.getProperty("casciian.ECMA48.textBlink",
            "auto").toLowerCase();
        switch (textBlinkStr) {
            case "off" -> textBlinkOption = TextBlinkOption.OFF;
            case "hard" -> textBlinkOption = TextBlinkOption.HARD;
            case "soft" -> textBlinkOption = TextBlinkOption.SOFT;
            default -> {
                // "auto": leave the default in place.
            }
        }
        // casciian.textBlink overrides all
        if (!SystemProperties.isTextBlink()) {
            textBlinkOption = TextBlinkOption.OFF;
        }

        long millis = SystemProperties.getBlinkMillis();
        if (millis <= 0) {
            textBlinkOption = TextBlinkOption.OFF;
        } else {
            blinkMillis = millis;
        }

        int dimPercent = SystemProperties.getBlinkDimPercent();
        if ((dimPercent >= 0) && (dimPercent <= 100)) {
            blinkDimPercent = dimPercent;
            if (blinkDimPercent == 0) {
                textBlinkOption = TextBlinkOption.OFF;
            }
        }

        // Set custom colors
        setCustomSystemColors();
    }

    // ------------------------------------------------------------------------
    // Runnable ---------------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Hand a batch of freshly parsed events over to the backend thread and
     * wake up the listener, then clear the batch.  Does nothing if the batch
     * is empty.
     *
     * @param events the events parsed since the last publish
     */
    private void publishEvents(final List<TInputEvent> events) {
        if (events.isEmpty()) {
            return;
        }

        if (DEBUG_TO_STDERR) {
            System.err.print("Checking eventQueue...");
        }
        synchronized (eventQueue) {
            eventQueue.addAll(events);
        }
        if (DEBUG_TO_STDERR) {
            System.err.print("done.\n");
        }
        events.clear();

        wakeUpListener();
    }

    /**
     * Wake up the listener that run() notifies on new input, if there is one.
     */
    private void wakeUpListener() {
        // Read the volatile field once: setListener() can swap it out from
        // under us, and locking one instance while notifying another would
        // leave the waiter asleep.
        final Object currentListener = listener;
        if (currentListener == null) {
            return;
        }

        if (DEBUG_TO_STDERR) {
            System.err.print("Waking up listener...");
        }
        synchronized (currentListener) {
            currentListener.notifyAll();
        }
        if (DEBUG_TO_STDERR) {
            System.err.print("done.\n");
        }
    }

    /**
     * Read function runs on a separate thread.
     */
    public void run() {
        boolean done = false;
        // available() will often return > 1, so we need to read in chunks to
        // stay caught up.
        char[] readBuffer = byteInput ? null : new char[128];
        byte[] byteBuffer = byteInput ? new byte[128] : null;
        List<TInputEvent> events = new ArrayList<>();

        while (!done && !stopReaderThread) {
            try {
                // We assume that if inputStream has bytes available, then
                // input won't block on read().
                if (DEBUG_TO_STDERR) {
                    System.err.print("Looking for input...");
                }

                int n = terminal.available();

                if (DEBUG_TO_STDERR) {
                    if (n == 0) {
                        System.err.println("none.");
                    }
                    if (n < 0) {
                        System.err.printf("WHAT?!  n = %d\n", n);
                    }
                }

                if (n > 0) {
                    if (DEBUG_TO_STDERR) {
                        System.err.printf("%d bytes to read.\n", n);
                    }

                    int rc;
                    if (byteInput) {
                        if (byteBuffer.length < n) {
                            // The buffer wasn't big enough, make it huger
                            byteBuffer = new byte[byteBuffer.length * 2];
                        }
                        rc = terminal.readBytes(byteBuffer, 0, byteBuffer.length);
                    } else {
                        if (readBuffer.length < n) {
                            // The buffer wasn't big enough, make it huger
                            readBuffer = new char[readBuffer.length * 2];
                        }

                        if (DEBUG_TO_STDERR) {
                            System.err.printf("B4 read(): readBuffer.length = %d\n",
                                readBuffer.length);
                        }

                        rc = terminal.read(readBuffer, 0, readBuffer.length);
                    }

                    if (rc == -1) {
                        if (DEBUG_TO_STDERR) {
                            System.err.println(" ---- EOF ----");
                        }

                        // This is EOF
                        done = true;
                    } else {
                        if (DEBUG_TO_STDERR) {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < rc; i++) {
                                if (byteInput) {
                                    sb.append(String.format("%02x ",
                                            byteBuffer[i] & 0xFF));
                                } else {
                                    sb.append(readBuffer[i]);
                                }
                            }
                            System.err.printf("%d rc = %d INPUT: ",
                                System.currentTimeMillis(), rc);
                            System.err.println(sb);
                        }
                        if (byteInput) {
                            for (int i = 0; i < rc; i++) {
                                processByte(events, byteBuffer[i] & 0xFF);
                            }
                        } else {
                            for (int i = 0; i < rc; i++) {
                                int ch = readBuffer[i];
                                processChar(events, (char) ch);
                            }
                        }
                        getIdleEvents(events);
                        // Add to the queue for the backend thread to be able
                        // to obtain.
                        publishEvents(events);
                    }
                } else {
                    if (DEBUG_TO_STDERR) {
                        System.err.println("Looking for idle events");
                    }
                    getIdleEvents(events);
                    publishEvents(events);

                    synchronized (outputLock) {
                        PrintWriter writer = output;
                        if ((writer != null) && writer.checkError()) {
                            // This is EOF.
                            done = true;
                        }
                    }

                    // Wait 20 millis for more data
                    //noinspection BusyWait
                    Thread.sleep(20);
                }
            } catch (InterruptedException e) {
                // SQUASH
            } catch (IOException e) {
                // Never write to stderr unconditionally: the alternate screen
                // buffer is active and a stack trace would corrupt it.
                if (DEBUG_TO_STDERR) {
                    //noinspection CallToPrintStackTrace
                    e.printStackTrace();
                }
                done = true;
            }
        } // while (!done && !stopReaderThread)

        // Pass an event up to TApplication to tell it this Backend is done.
        synchronized (eventQueue) {
            eventQueue.add(new TCommandEvent(backend, cmBackendDisconnect));
        }
        wakeUpListener();
    }

    // ------------------------------------------------------------------------
    // ECMA48Terminal ---------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Get the terminal version, as returned by XTVERSION.
     *
     * @return the XTVERSION string, or empty string
     */
    public String getTerminalVersion() {
        return terminalVersion;
    }

    /**
     * Get the number of millis to wait before switching the blink from
     * visible to invisible.
     *
     * @return the number of milliseconds to wait before switching the blink
     * from visible to invisible
     */
    public long getBlinkMillis() {
        return blinkMillis;
    }

    /**
     * Set the number of millis to wait before switching the blink from
     * visible to invisible.
     *
     * @param millis the number of milliseconds to wait before switching the
     *               blink from visible to invisible
     */
    public void setBlinkMillis(final long millis) {
        blinkMillis = millis;
    }

    /**
     * Get the bytes per second from the last second.
     *
     * @return the bytes per second
     */
    public int getBytesPerSecond() {
        return lastBytesPerSecond;
    }

    /**
     * Get the width of a character cell in pixels.
     *
     * @return the width in pixels of a character cell
     */
    @Override
    public int getTextWidth() {
        if (textWidthPixels > 0) {
            return textWidthPixels;
        }
        // Use the cached estimate.  It is computed once at startup from
        // widthPixels / windowWidth and then only updated when a fresh
        // CSI 14t response (CSI 4;h;w t) arrives.  This avoids the
        // race between widthPixels (updated asynchronously by CSI
        // responses) and windowWidth (updated by SIGWINCH / stty) that
        // caused the cell size to fluctuate wildly on terminal resize.
        if (cachedEstimatedTextWidth <= 0) {
            int windowWidth = sessionInfo.getWindowWidth();
            if (windowWidth > 0) {
                cachedEstimatedTextWidth = widthPixels / windowWidth;
            }
        }
        return cachedEstimatedTextWidth > 0 ? cachedEstimatedTextWidth : 10;
    }

    /**
     * Get the height of a character cell in pixels.
     *
     * @return the height in pixels of a character cell
     */
    @Override
    public int getTextHeight() {
        if (textHeightPixels > 0) {
            return textHeightPixels;
        }
        if (cachedEstimatedTextHeight <= 0) {
            int windowHeight = sessionInfo.getWindowHeight();
            if (windowHeight > 0) {
                cachedEstimatedTextHeight = heightPixels / windowHeight;
            }
        }
        return cachedEstimatedTextHeight > 0 ? cachedEstimatedTextHeight : 20;
    }

    /**
     * Getter for sessionInfo.
     *
     * @return the SessionInfo
     */
    public SessionInfo getSessionInfo() {
        return sessionInfo;
    }

    /**
     * Get the output writer.
     *
     * <p>Writes made directly through the returned writer are not serialized
     * with this terminal's own frame writes, and can therefore land in the
     * middle of a synchronized update.  Prefer the methods on this class,
     * which serialize all terminal writes.
     *
     * @return the Writer
     */
    public PrintWriter getOutput() {
        return output;
    }

    /**
     * Get the current status of the text blink flag.
     *
     * @return true if blinking text should be visible
     */
    public boolean getTextBlinkVisible() {
        if (textBlinkOption == TextBlinkOption.OFF) {
            return true;
        }
        return textBlinkVisible;
    }

    /**
     * Set terminal to raw mode.
     *
     * <p>Configures the terminal for character-by-character input without echo.
     */
    private void sttyRaw() {
        if (terminal != null) {
            terminal.setRawMode();
        }
    }

    /**
     * Set terminal to cooked (normal) mode.
     */
    private void sttyCooked() {
        if (terminal != null) {
            terminal.setCookedMode();
        }
    }

    /**
     * Close the terminal if it was opened.
     */
    private void closeTerminalImpl() {
        if (terminal != null) {
            terminal.close();
        }
    }

    /**
     * Flush output.
     */
    public void flush() {
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.flush();
            }
        }
    }

    /**
     * Check whether frame writes are wrapped in VT2026 Synchronized Output.
     *
     * @return true if Synchronized Output wrapping is enabled
     */
    public boolean isSynchronizedOutputEnabled() {
        return synchronizedOutputEnabled;
    }

    /**
     * Enable or disable VT2026 Synchronized Output frame wrapping.
     *
     * @param enabled if true, wrap frames in CSI ? 2026 h/l
     */
    public void setSynchronizedOutputEnabled(final boolean enabled) {
        synchronizedOutputEnabled = enabled;
    }

    /**
     * Build an OSC 8 hyperlink control sequence.  Passing a non-null URI
     * opens (or changes) the hyperlink; passing null closes it.  The URI is
     * sanitized to strip control characters so it cannot inject arbitrary
     * escape sequences into the terminal stream.
     *
     * @param uri the hyperlink URI, or null to close the current hyperlink
     * @return the OSC 8 escape sequence
     */
    private String hyperlinkSequence(final String uri) {
        StringBuilder sb = new StringBuilder("\033]8;;");
        if (uri != null) {
            for (int i = 0; i < uri.length(); i++) {
                char c = uri.charAt(i);
                // Strip C0/C1 control characters and DEL to prevent escape
                // sequence injection.
                if ((c >= 0x20) && (c != 0x7F) && !((c >= 0x80) && (c <= 0x9F))) {
                    sb.append(c);
                }
            }
        }
        sb.append("\033\\");
        return sb.toString();
    }

    /**
     * Perform a somewhat-optimal rendering of a line.
     *
     * @param y        row coordinate.  0 is the top-most row.
     * @param sb       StringBuilder to write escape sequences to
     * @param lastAttr cell attributes from the last call to flushLine
     */
    private void flushLine(final int y, final StringBuilder sb,
                           CellAttributes lastAttr) {

        int lastX = -1;
        int textEnd = 0;
        for (int x = 0; x < width; x++) {
            Cell lCell = logical[x][y];
            if (!lCell.isBlank()
                || lCell.isDefaultColor(true)
                || lCell.isDefaultColor(false)
            ) {
                textEnd = x;
            }
        }
        // Push textEnd to first column beyond the text area
        textEnd++;

        // Wide-char glyphs occupy two cells: a LEFT half that carries the
        // glyph and a RIGHT half that is never emitted on its own (the
        // terminal auto-advances the cursor by two columns after the LEFT
        // half is printed).  The diff loop below only re-emits cells that
        // differ from the physical screen, so if just one half of a wide
        // glyph changed it could position the cursor directly onto the
        // RIGHT-half column (and then emit nothing there).  Some terminals
        // -- notably Windows Terminal -- handle a cursor move onto the right
        // half of a double-width glyph inconsistently, which shifts the rest
        // of the line by one column and produces a ragged, drifting render.
        // Keep wide glyphs anchored on their LEFT column by forcing both
        // halves to be redrawn together whenever either half changed.
        for (int x = 0; x < width - 1; x++) {
            ComplexCell lLeft = logical[x][y];
            ComplexCell lRight = logical[x + 1][y];
            if ((lLeft.getWidth() == Cell.Width.LEFT)
                && (lRight.getWidth() == Cell.Width.RIGHT)
            ) {
                boolean leftChanged = !lLeft.equals(physical[x][y]);
                boolean rightChanged = !lRight.equals(physical[x + 1][y]);
                if (leftChanged != rightChanged) {
                    // Only one half differs.  Force the matching half to be
                    // re-emitted as well so the pair is drawn as a unit
                    // starting from the LEFT column, never landing the cursor
                    // on the RIGHT half.
                    physical[x][y].unset();
                    physical[x + 1][y].unset();
                }
            }
        }

        // DEBUG
        // reallyCleared = true;

        final boolean reallyDebug = false;

        for (int x = 0; x < width; x++) {
            ComplexCell lCell = logical[x][y];
            ComplexCell pCell = physical[x][y];

            if (lCell.isImage()) {
                continue;
            }

            if (lCell.isBlink()) {
                switch (textBlinkOption) {
                    case OFF:
                        lCell = new ComplexCell(logical[x][y]);
                        lCell.setBlink(false);
                        break;

                    case SOFT:
                        lCell = new ComplexCell(logical[x][y]);
                        lCell.setBlink(false);
                        if (!textBlinkVisible) {
                            lCell.setDimmedForeColor(backend, blinkDimPercent);
                        }
                        break;

                    case AUTO:
                        // Fall through...
                    case HARD:
                        break;
                }
            }

            if (!lCell.equals(pCell) || lCell.isPulse() || reallyCleared) {

                if (DEBUG_TO_STDERR && reallyDebug) {
                    System.err.print("\n--\n");
                    System.err.printf(" Y: %d X: %d lastX %d textEnd %d\n",
                        y, x, lastX, textEnd);
                    System.err.printf("   lCell: %s\n", lCell);
                    System.err.printf("   pCell: %s\n", pCell);
                    System.err.printf("   lastAttr: %s\n", lastAttr);
                    System.err.print("    ====    \n");
                }

                if (lastAttr == null) {
                    lastAttr = new CellAttributes();
                    sb.append(normal());
                }

                // Place the cell
                if ((lastX != (x - 1)) || (lastX == -1)) {
                    if (!lCell.isImage()) {
                        if (DEBUG_TO_STDERR && reallyDebug) {
                            System.err.println("1 gotoXY() " + x + " " + y +
                                " lastX " + lastX);
                        }
                        // Advancing at least one cell, or the first gotoXY
                        sb.append(gotoXY(x, y));
                    }
                }

                if ((x == textEnd) && (textEnd < width - 1)) {
                    assert (lCell.isBlank());

                    for (int i = x; i < width; i++) {
                        assert (logical[i][y].isBlank());
                        // Physical is always updated
                        physical[i][y].reset();
                    }

                    // Clear remaining line
                    if (DEBUG_TO_STDERR && reallyDebug) {
                        System.err.println("2 gotoXY() " + x + " " + y +
                            " lastX " + lastX);
                        System.err.println("X: " + x + " clearRemainingLine()");
                    }
                    // Close any open OSC 8 hyperlink before clearing.
                    if (lastAttr.getHyperlink() != null) {
                        sb.append(hyperlinkSequence(null));
                    }
                    sb.append(gotoXY(x, y));
                    sb.append(clearRemainingLine());
                    lastAttr.reset();
                    return;
                }

                // Image cell: bypass the rest of the loop, it is not
                // rendered here.
                if (lCell.isImage()) {
                    // Save the last rendered cell
                    lastX = x;

                    // Physical is always updated
                    physical[x][y].setTo(lCell);
                    continue;
                }

                assert (!lCell.isImage());

                if (DEBUG_TO_STDERR && reallyDebug) {
                    System.err.println("3 gotoXY() " + x + " " + y +
                        " lastX " + lastX);
                }
                if (lastX != (x - 1)) {
                    sb.append(gotoXY(x, y));
                }

                // Now emit only the modified attributes.
                //
                // When the bold attribute is rendered as a bright color
                // (treatBoldAsBright enabled), the brightness is carried by the
                // color codes (90-97) below and we must NOT emit SGR 1.
                // Otherwise the bold attribute is emitted transparently as a
                // real SGR 1 / SGR 22 so the terminal decides how to show it.
                StringBuilder attrSgr = new StringBuilder(8);
                boolean lCellBoldAsBright = lCell.isBoldAsBright();
                boolean lastBoldAsBright = lastAttr.isBoldAsBright();
                boolean lCellSgrBold = lCell.isBold() && !lCellBoldAsBright;
                boolean lastSgrBold = lastAttr.isBold() && !lastBoldAsBright;
                // Bold (SGR 1) and faint (SGR 2) share the same "normal
                // intensity" reset code (SGR 22), so they must be resolved
                // together: at most one of them can be active at a time.
                int lCellIntensity = lCellSgrBold ? 1
                    : (lCell.isFaint() ? 2 : 0);
                int lastIntensity = lastSgrBold ? 1
                    : (lastAttr.isFaint() ? 2 : 0);
                if (lCellIntensity != lastIntensity) {
                    if ((lCellIntensity != 0) && (lastIntensity != 0)) {
                        attrSgr.append(";22");
                    }
                    switch (lCellIntensity) {
                        case 1 -> attrSgr.append(";1");
                        case 2 -> attrSgr.append(";2");
                        // lCellIntensity differs from lastIntensity and is 0,
                        // so lastIntensity is non-zero and must be reset.
                        default -> attrSgr.append(";22");
                    }
                }
                if (lCell.isItalic() != lastAttr.isItalic()) {
                    if (lCell.isItalic()) {
                        attrSgr.append(";3");
                    } else {
                        attrSgr.append(";23");
                    }
                }
                int lCellUnderlineStyle = lCell.getUnderlineStyle();
                int lastUnderlineStyle = lastAttr.getUnderlineStyle();
                if (lCellUnderlineStyle != lastUnderlineStyle) {
                    if ((lastUnderlineStyle != CellAttributes.UNDERLINE_STYLE_NONE)
                        && (lCellUnderlineStyle != CellAttributes.UNDERLINE_STYLE_NONE)
                    ) {
                        attrSgr.append(";24");
                    }
                    appendUnderlineSgr(attrSgr, lCellUnderlineStyle);
                }
                if (lCell.isBlink() != lastAttr.isBlink()) {
                    if (lCell.isBlink()) {
                        attrSgr.append(";5");
                    } else {
                        attrSgr.append(";25");
                    }
                }
                if (lCell.isReverse() != lastAttr.isReverse()) {
                    if (lCell.isReverse()) {
                        attrSgr.append(";7");
                    } else {
                        attrSgr.append(";27");
                    }
                }
                if (lCell.isHidden() != lastAttr.isHidden()) {
                    if (lCell.isHidden()) {
                        attrSgr.append(";8");
                    } else {
                        attrSgr.append(";28");
                    }
                }
                if (lCell.isStrikethrough() != lastAttr.isStrikethrough()) {
                    if (lCell.isStrikethrough()) {
                        attrSgr.append(";9");
                    } else {
                        attrSgr.append(";29");
                    }
                }
                if (lCell.isOverline() != lastAttr.isOverline()) {
                    attrSgr.append(lCell.isOverline() ? ";53" : ";55");
                }
                if (!attrSgr.isEmpty()) {
                    if (DEBUG_TO_STDERR && reallyDebug) {
                        System.err.println("2 attr: " + attrSgr.substring(1));
                    }
                    sb.append("\033[");
                    sb.append(attrSgr.substring(1));
                    sb.append("m");
                }

                boolean doForeColorRGB = false;
                int foreColorRGB = lCell.getForeColorRGB();
                long now = System.currentTimeMillis();
                if (lCell.isPulse()) {
                    foreColorRGB = lCell.getForeColorPulseRGB(backend, now);
                    int lastForeColorRGB = lastAttr.getForeColorRGB();
                    if (lastAttr.isPulse()) {
                        lastForeColorRGB = lastAttr.getForeColorRGB();
                    }
                    if ((foreColorRGB != lastForeColorRGB)
                        && !lCell.isDefaultColor(true)
                    ) {
                        doForeColorRGB = true;
                    }
                }
                if (doForeColorRGB
                    || ((lCell.getForeColorRGB() >= 0)
                    && !lCell.isDefaultColor(true)
                    && ((lCell.getForeColorRGB() != lastAttr.getForeColorRGB())
                    || (lastAttr.getForeColorRGB() < 0)))
                ) {
                    if (DEBUG_TO_STDERR && reallyDebug) {
                        System.err.println("3a set foreColorRGB");
                    }
                    sb.append(colorRGB(foreColorRGB, true));
                } else if ((lCell.getForeColorPalette() >= 0)
                    && !lCell.isDefaultColor(true)
                    && ((lCell.getForeColorPalette()
                        != lastAttr.getForeColorPalette())
                    || (lastAttr.getForeColorPalette() < 0))
                ) {
                    if (DEBUG_TO_STDERR && reallyDebug) {
                        System.err.println("3p set foreColorPalette");
                    }
                    sb.append(colorPalette(lCell.getForeColorPalette(), true));
                } else if (lCell.isDefaultColor(true)) {
                    if (!lastAttr.isDefaultColor(true)) {
                        if (DEBUG_TO_STDERR && reallyDebug) {
                            System.err.println("3b set DEFAULT foreColor");
                        }
                        sb.append("\033[39m");
                    }
                } else {
                    if ((lCell.getForeColorRGB() < 0)
                        && (lCell.getForeColorPalette() < 0)
                        && ((lastAttr.getForeColorRGB() >= 0)
                        || (lastAttr.getForeColorPalette() >= 0)
                        || !lCell.getForeColor().equals(lastAttr.getForeColor())
                        || lastAttr.isDefaultColor(true)
                        || lCellBoldAsBright != lastBoldAsBright
                        || lCellSgrBold != lastSgrBold)
                    ) {
                        if (DEBUG_TO_STDERR && reallyDebug) {
                            System.err.println("4 set foreColor");
                        }
                        if (lCellSgrBold
                            && !lCell.getForeColor().isBright()
                        ) {
                            // Bold text that must NOT be brightened: pin the
                            // foreground to its normal RGB value so a terminal
                            // that would otherwise render SGR 1 as a bright
                            // color cannot.  The SGR 1 emitted above still
                            // provides the bold weight.  This is safe under
                            // useTerminalPalette too: the terminal's own
                            // ANSI colors are always queried (see
                            // xtermQueryAnsiColors()) and reconciled into the
                            // MY* palette via setColorFromOsc(), triggering a
                            // full redraw, so getPaletteColor() already
                            // reflects the terminal's native colors once it
                            // responds -- the same trust model rgbColor()
                            // already relies on.
                            if (SystemProperties.isPaletteColor()
                                && !SystemProperties.isRgbColor()
                            ) {
                                sb.append(forcedPaletteColor(false,
                                    lCell.getForeColor(), true));
                            } else {
                                sb.append(forcedRgbColor(false,
                                    lCell.getForeColor(), true));
                            }
                        } else {
                            sb.append(color(lCell.getForeColor(), true, true,
                                lCellBoldAsBright));
                            sb.append(rgbColor(lCellBoldAsBright,
                                lCell.getForeColor(), true));
                            sb.append(paletteColor(lCellBoldAsBright,
                                lCell.getForeColor(), true));
                        }
                    }
                }

                if ((lCell.getBackColorRGB() >= 0)
                    && !lCell.isDefaultColor(false)
                    && ((lCell.getBackColorRGB() != lastAttr.getBackColorRGB())
                    || (lastAttr.getBackColorRGB() < 0))
                ) {
                    if (DEBUG_TO_STDERR && reallyDebug) {
                        System.err.println("5 set backColorRGB");
                    }
                    sb.append(colorRGB(lCell.getBackColorRGB(), false));
                } else if ((lCell.getBackColorPalette() >= 0)
                    && !lCell.isDefaultColor(false)
                    && ((lCell.getBackColorPalette()
                        != lastAttr.getBackColorPalette())
                    || (lastAttr.getBackColorPalette() < 0))
                ) {
                    if (DEBUG_TO_STDERR && reallyDebug) {
                        System.err.println("5p set backColorPalette");
                    }
                    sb.append(colorPalette(lCell.getBackColorPalette(), false));
                } else if (lCell.isDefaultColor(false)) {
                    if (!lastAttr.isDefaultColor(false)) {
                        if (DEBUG_TO_STDERR && reallyDebug) {
                            System.err.println("5b set DEFAULT backColor");
                        }
                        sb.append("\033[49m");
                    }
                } else {
                    if ((lCell.getBackColorRGB() < 0)
                        && (lCell.getBackColorPalette() < 0)
                        && ((lastAttr.getBackColorRGB() >= 0)
                        || (lastAttr.getBackColorPalette() >= 0)
                        || !lCell.getBackColor().equals(lastAttr.getBackColor())
                        || lastAttr.isDefaultColor(false))
                    ) {
                        if (DEBUG_TO_STDERR && reallyDebug) {
                            System.err.println("6 set backColor");
                        }
                        sb.append(color(lCell.getBackColor(), false, true));
                        sb.append(rgbColor(false,
                            lCell.getBackColor(), false));
                        sb.append(paletteColor(false,
                            lCell.getBackColor(), false));
                    }
                }

                // OSC 8 hyperlink: open, change, or close the hyperlink as
                // the cell's hyperlink URI changes relative to the last
                // emitted cell.  An empty URI closes the current hyperlink.
                if (!Objects.equals(lCell.getHyperlink(),
                        lastAttr.getHyperlink())
                ) {
                    sb.append(hyperlinkSequence(lCell.getHyperlink()));
                }

                // Emit the character
                if (lCell.getWidth() != Cell.Width.RIGHT) {
                    // Don't emit the right-half of full-width chars.
                    sb.append(lCell.toCharArray());
                }

                // Save the last rendered cell
                lastX = x;
                lastAttr.setTo(lCell);

                // Text cell: update, done.
                physical[x][y].setTo(lCell);

            } // if (!lCell.equals(pCell) || (reallyCleared == true))

        } // for (int x = 0; x < width; x++)

        // Close any OSC 8 hyperlink still open at the end of this row.  A
        // hyperlink never spans rows, and the OSC 8 state is a stream-global
        // toggle (unaffected by cursor moves), so if it is left open the next
        // row's text -- and everything drawn afterwards -- would incorrectly
        // become part of the link.  The clearRemainingLine() path above only
        // closes the link when there is blank space to the right of the text
        // (textEnd < width - 1); when the text reaches the right edge that
        // path is skipped, so the close must happen here as well.
        if ((lastAttr != null) && (lastAttr.getHyperlink() != null)) {
            sb.append(hyperlinkSequence(null));
            lastAttr.setHyperlink(null);
        }
    }

    /**
     * Receiver for the horizontal runs of image cells discovered by
     * {@link #forEachImageRun}.
     */
    private interface ImageRunConsumer {

        /**
         * Handle one run of adjacent image cells on a single row.
         *
         * @param x     column coordinate of the left-most cell in the run
         * @param y     row coordinate of the run
         * @param cells the cells in the run, freshly allocated for this call
         */
        void accept(int x, int y, ArrayList<Cell> cells);
    }

    /**
     * Find every horizontal run of image cells on the logical screen that
     * differs from the physical screen, updating the physical screen as it
     * goes, and hand each run to consumer.  This is the shared scan behind
     * both the single- and multi-threaded image flush paths.
     *
     * @param consumer the receiver for each run found
     */
    private void forEachImageRun(final ImageRunConsumer consumer) {
        final boolean compositeBackground = isITerm2BackgroundPainted();
        final boolean splitIncompatibleTiles = isITerm2ImagesActive();
        if (splitIncompatibleTiles
            && (iterm2RenderedImages.length != width
                || (width > 0 && iterm2RenderedImages[0].length != height))) {
            iterm2RenderedImages = new ImageSnapshot[width][height];
        }
        for (int y = 0; y < height; y++) {
            int x = 0;
            while (x < width) {
                if (!logical[x][y].isImage()) {
                    if (splitIncompatibleTiles) {
                        iterm2RenderedImages[x][y] = null;
                    }
                    x++;
                    continue;
                }

                Cell firstCell = logical[x][y];
                int tileWidth = firstCell.getImage().getWidth();
                int tileHeight = firstCell.getImage().getHeight();
                int right = x;
                // This little loop is a *HUGE* bottleneck for image cells
                // when imageId is not set.  Higher layers of code should
                // always aim to set imageId before putting it on the screen.
                while (right < width && logical[right][y].isImage()) {
                    Cell cell = logical[right][y];
                    if (splitIncompatibleTiles
                        && ((cell.getImage().getWidth() != tileWidth)
                            || (cell.getImage().getHeight() != tileHeight))) {
                        break;
                    }
                    boolean backgroundChanged = compositeBackground
                        && (attrToBackgroundColor(cell)
                            != attrToBackgroundColor(physical[right][y]));
                    if (backgroundChanged) {
                        iterm2Cache = null;
                    }
                    if (cell.equals(physical[right][y])
                        && !reallyCleared && !backgroundChanged
                        && (!splitIncompatibleTiles
                            || matchesITerm2RenderedImage(right, y))) {
                        break;
                    }
                    right++;
                }

                ArrayList<Cell> cellsToDraw = new ArrayList<>(right - x);
                for (int i = 0; i < (right - x); i++) {
                    cellsToDraw.add(logical[x + i][y]);

                    // Physical is always updated.
                    physical[x + i][y].setTo(logical[x + i][y]);
                    if (splitIncompatibleTiles) {
                        iterm2RenderedImages[x + i][y] =
                            new ImageSnapshot(logical[x + i][y].getImage());
                    }
                }

                if (!cellsToDraw.isEmpty()) {
                    ensureImageCache();
                    consumer.accept(x, y, cellsToDraw);
                }

                x = (right > x) ? right : (x + 1);
            }
        }
    }

    private boolean matchesITerm2RenderedImage(final int x, final int y) {
        return x < iterm2RenderedImages.length
            && y < iterm2RenderedImages[x].length
            && iterm2RenderedImages[x][y] != null
            && iterm2RenderedImages[x][y].matches(logical[x][y].getImage());
    }

    /**
     * Create the cache for whichever image encoding is currently active, if
     * it has not been created yet.
     */
    private void ensureImageCache() {
        if (isITerm2ImagesActive()) {
            if (iterm2Cache == null) {
                iterm2Cache = new ImageCache(height * width * 10,
                    ITERM2_IMAGE_CACHE_MAX_PAYLOAD_BYTES);
            }
        } else if (jexerImageOption != JexerImageOption.DISABLED) {
            if (jexerCache == null) {
                jexerCache = new ImageCache(height * width * 10);
            }
        } else if (sixel) {
            if (sixelCache == null) {
                sixelCache = new ImageCache(height * width * 10);
            }
        } else {
            if (unicodeGlyphCache == null) {
                unicodeGlyphCache = new ImageCache(height * width);
            }
        }
    }

    /**
     * Encode a run of image cells using whichever image encoding is currently
     * active.
     *
     * @param x     column coordinate of the left-most cell in the run
     * @param y     row coordinate of the run
     * @param cells the cells in the run
     * @return the string to emit to the terminal
     */
    private String encodeImage(final int x, final int y,
        final ArrayList<Cell> cells) {

        if (isITerm2ImagesActive()) {
            return toITerm2Image(x, y, cells);
        }
        if (jexerImageOption != JexerImageOption.DISABLED) {
            return toJexerImage(x, y, cells);
        }
        if (sixel) {
            return toSixel(x, y, cells);
        }
        return toPseudoImage(x, y, cells);
    }

    /**
     * Encode all of the image runs on the screen on virtual threads and
     * append the results to sb.
     * <p>
     * Image encoding is expensive, especially when the image is not in cache.
     * Since each encoded image carries its own gotoxy(), it does not matter
     * in what order they are delivered to the terminal, so they are sorted
     * for a stable frame instead.
     * <p>
     * Multi-threaded image encoding is experimental and likely broken.
     *
     * @param sb StringBuilder to write the encoded images to
     */
    private void flushImagesThreaded(final StringBuilder sb) {
        // Virtual threads are unbounded, so imageThreadCount is enforced with
        // a semaphore that limits how many encodings run at the same time.
        final Semaphore imagePermits = new Semaphore(imageThreadCount);
        final List<Future<String>> imageResults = new ArrayList<>();

        try (ExecutorService imageExecutor =
                 Executors.newVirtualThreadPerTaskExecutor()
        ) {
            forEachImageRun((x, y, cells) ->
                imageResults.add(imageExecutor.submit(() -> {
                    imagePermits.acquire();
                    try {
                        return encodeImage(x, y, cells);
                    } finally {
                        imagePermits.release();
                    }
                })));

            // Collect all the encoded images.
            List<String> threadedImages =
                new ArrayList<>(imageResults.size());
            for (Future<String> image : imageResults) {
                try {
                    threadedImages.add(image.get());
                } catch (ExecutionException e) {
                    // SQUASH
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            Collections.sort(threadedImages);
            for (String imageString : threadedImages) {
                sb.append(imageString);
            }
        }
    }

    /**
     * Render the screen to a string that can be emitted to something that
     * knows how to process ECMA-48/ANSI X3.64 escape sequences.
     *
     * @param sb StringBuilder to write escape sequences to
     */
    private void flushString(final StringBuilder sb) {
        CellAttributes attr = null;

        final boolean kittyImages = isKittyImagesActive();

        if (reallyCleared) {
            attr = new CellAttributes();
            sb.append(clearAll());
            synchronized (this) {
                if (kittyImageManager != null) {
                    sb.append(kittyImageManager.reset(width, height));
                }
            }
        }

        /*
         * For images support, draw all of the image output first, and
         * then draw all the text afterwards.
         */
        for (int y = 0; y < height; y++) {
            boolean unsetRow = false;
            boolean eraseImagesOnRow = false;
            for (int x = 0; x < width; x++) {
                ComplexCell lCell = logical[x][y];
                ComplexCell pCell = physical[x][y];

                // If physical has image data that will be overwritten by
                // text, then erase all of the images on this row for
                // terminals that require explicitlyDestroyImages to be true.
                if (pCell.isImage() && !lCell.isImage()) {
                    eraseImagesOnRow = true;
                }

                // If physical had non-image data that is now image data, the
                // entire row must be redrawn.
                if (lCell.isImage() && !pCell.isImage()) {
                    unsetRow = true;
                }
            }

            if (kittyImages) {
                // Kitty placements are tracked per run, so neither whole
                // row redraws nor blanking images are needed.
                continue;
            }

            if (unsetRow) {
                unsetImageRow(y);
            }

            if (explicitlyDestroyImages && eraseImagesOnRow) {
                for (int x = 0; x < width; x++) {
                    physical[x][y].unset();
                }
                if ((blankImageRow == null)
                    || (blankImageRow.size() < width)
                ) {
                    blankImageRow = new ArrayList<>(width);
                    Cell blank = new Cell();
                    ImageRGB newImage = new ArrayImageRGB(textWidthPixels,
                        textHeightPixels);
                    newImage.fillRect(0, 0, newImage.getWidth(),
                        newImage.getHeight(), 0x000000);
                    blank.setImage(newImage);
                    for (int x = 0; x < width; x++) {
                        blankImageRow.add(new Cell(blank));
                    }
                }
                sb.append(encodeImage(0, y, blankImageRow));
            }

        } //for (int y = 0; y < height; y++) {

        if (kittyImages) {
            flushKittyImages(sb, attr != null);
        } else if (imageThreadCount > 1) {
            flushImagesThreaded(sb);
        } else {
            forEachImageRun((x, y, cells) -> sb.append(encodeImage(x, y, cells)));
        }
        if ((attr != null) && isITerm2BackgroundPainted()) {
            // The text pass assumes the attributes left by clearAll().
            sb.append("\033[0;37;40m");
        }

        // Draw the text part now.
        for (int y = 0; y < height; y++) {
            flushLine(y, sb, attr);
        }

        // Close any OSC 8 hyperlink still open at the end of the flush so it
        // does not bleed into subsequent output.
        if ((attr != null) && (attr.getHyperlink() != null)) {
            sb.append(hyperlinkSequence(null));
            attr.setHyperlink(null);
        }

        reallyCleared = false;

        if (DEBUG_TO_STDERR && !hasSynchronizedOutput) {
            System.err.printf("flushString(): %s\n", sb.toString());
        }
    }

    /**
     * Check if screen will support incomplete image fragments over text
     * display.
     *
     * @return true if images can partially obscure text
     */
    public boolean isImagesOverText() {
        return false;
    }

    /**
     * Check if the terminal supports an image protocol (sixel or Casciian
     * image protocol) that can render bitmap image cells.
     *
     * @return true if bitmap image cells can be rendered natively
     */
    public boolean isImageProtocolSupported() {
        return sixel || (jexerImageOption != JexerImageOption.DISABLED)
            || isKittyImagesActive() || isITerm2ImagesActive();
    }

    /**
     * Get window/terminal system focus.
     *
     * @return true if this terminal has the mouse/keyboard focus
     */
    public boolean isFocused() {
        return hasFocus;
    }

    /**
     * Report whether the terminal has been observed to actively honor the
     * Kitty keyboard protocol (CSI u / "disambiguated keys").
     *
     * <p>This starts as UNKNOWN and settles to SUPPORTED or UNSUPPORTED
     * shortly after the connection is established, once either a reply to
     * the capability query or a sentinel response (proving the query was
     * ignored) has arrived.  Applications can poll this to adjust their UI,
     * for example to avoid advertising a Ctrl+I shortcut that a terminal
     * will only ever deliver as plain Tab.</p>
     *
     * @return the current support determination
     */
    public KittyKeyboard.SupportState getKittyKeyboardSupport() {
        return kittyKeyboardSupport;
    }

    /**
     * Report whether XTQMODKEYS has confirmed modifyOtherKeys support.
     *
     * @return current support determination
     */
    public ModifyOtherKeysSupport getModifyOtherKeysSupport() {
        return modifyOtherKeysSupport;
    }

    /**
     * Report whether level 2 has been requested.
     *
     * @return true after the fallback commands have been sent
     */
    public boolean isModifyOtherKeysRequested() {
        return modifyOtherKeysRequested.get();
    }

    /**
     * Report whether Casciian currently owes the terminal restoration.
     *
     * @return true if Casciian changed modifyOtherKeys state
     */
    public boolean isModifyOtherKeysChangedByUs() {
        return modifyOtherKeysChangedByUs.get();
    }

    /**
     * Get the level reported by XTQMODKEYS before Casciian requested level 2.
     *
     * @return 0, 1, or 2; -1 if no valid response arrived
     */
    public int getModifyOtherKeysOriginalLevel() {
        return modifyOtherKeysOriginalLevel;
    }

    /**
     * Return the best confirmed keyboard protocol.  A silent level-2 request
     * remains LEGACY here until XTQMODKEYS confirms support; callers can use
     * {@link #isModifyOtherKeysRequested()} to display that pending state.
     *
     * @return the authoritative effective protocol
     */
    public KeyboardProtocol getActiveKeyboardProtocol() {
        if (kittyKeyboardSupport == KittyKeyboard.SupportState.SUPPORTED) {
            return KeyboardProtocol.KITTY;
        }
        if (modifyOtherKeysRequested.get()
            && (modifyOtherKeysSupport == ModifyOtherKeysSupport.SUPPORTED)
        ) {
            return KeyboardProtocol.MODIFY_OTHER_KEYS;
        }
        return KeyboardProtocol.LEGACY;
    }

    /**
     * Set the mouse pointer (cursor) style.
     *
     * @param mouseStyle the pointer style string, one of: "default", "none",
     *                   "hand", "text", "move", or "crosshair"
     */
    public void setMouseStyle(@SuppressWarnings("unused") final String mouseStyle) {
        // TODO: For now disregard this.  OSC 22 came out with XTerm 367
        // which can select X11 cursors/pointers, but mintty implemented it
        // against Win32 cursors/pointers.  And neither bothered to implement
        // "really, just hide the damn pointer but still give me events" grr.
    }

    /**
     * Append a character to the parameter currently being collected.
     *
     * @param ch the character to append
     */
    private void appendToLastParam(final char ch) {
        params.set(params.size() - 1, params.getLast() + ch);
    }

    /**
     * Reset keyboard/mouse input parser.
     */
    private void resetParser() {
        state = ParseState.GROUND;
        params.clear();
        params.add("");
        decPrivateModeFlag = false;
        xtermPrivateModeFlag = false;
        decDollarModeFlag = false;
        xtversionResponse.setLength(0);
        oscResponse.setLength(0);
        apcResponse.setLength(0);
        pasteText.setLength(0);
        legacyMouseDecoder.reset();
    }

    /**
     * Produce a control character or one of the special ones (ENTER, TAB,
     * etc.).
     *
     * @param ch  Unicode code point
     * @param alt if true, set alt on the TKeypress
     * @return one TKeypress event, either a control character (e.g. isKey ==
     * false, ch == 'A', ctrl == true), or a special key (e.g. isKey == true,
     * fnKey == ESC)
     */
    private TKeypressEvent controlChar(final char ch, final boolean alt) {
        return switch (ch) {
            case 0x0D, 0x0A -> // Carriage return or Linefeed --> ENTER
                new TKeypressEvent(backend, kbEnter, alt, false, false);
            case 0x1B -> // ESC
                new TKeypressEvent(backend, kbEsc, alt, false, false);
            case '\t' -> // TAB
                new TKeypressEvent(backend, kbTab, alt, false, false);
            default ->
                // Make all other control characters come back as the alphabetic
                // character with the ctrl field set.  So SOH would be 'A' + ctrl.
                new TKeypressEvent(backend, false, 0, (char) (ch + 0x40),
                    alt, true, false);
        };
    }

    /**
     * Handle arrow key events. This is a common helper to avoid code duplication
     * between CSI (ESC [) and SS3 (ESC O) arrow key sequences.
     *
     * @param events the list to add events to
     * @param ch     the character identifying the arrow key ('A'=Up, 'B'=Down, 'C'=Right, 'D'=Left)
     * @param alt    true if Alt was pressed
     * @param ctrl   true if Ctrl was pressed
     * @param shift  true if Shift was pressed
     * @return true if the character was an arrow key, false otherwise
     */
    private boolean handleArrowKey(final List<TInputEvent> events, final int ch,
                                   final boolean alt, final boolean ctrl, final boolean shift) {
        TKeypressEvent event = switch (ch) {
            case 'A' -> new TKeypressEvent(backend, kbUp, alt, ctrl, shift);
            case 'B' -> new TKeypressEvent(backend, kbDown, alt, ctrl, shift);
            case 'C' -> new TKeypressEvent(backend, kbRight, alt, ctrl, shift);
            case 'D' -> new TKeypressEvent(backend, kbLeft, alt, ctrl, shift);
            default -> null;
        };
        if (event != null) {
            events.add(event);
            return true;
        }
        return false;
    }

    /**
     * Produce special key from CSI Pn ; Pm ; ... ~
     *
     * @return one KEYPRESS event representing a special key
     */
    private TInputEvent csiFnKey() {
        int key = 0;
        if (!params.isEmpty()) {
            try {
                key = Integer.parseInt(params.getFirst());
            } catch (NumberFormatException e) {
                return null; // Invalid parameter, ignore
            }
        }
        boolean alt = false;
        boolean ctrl = false;
        boolean shift = false;

        int otherKey = 0;
        if (params.size() > 1) {
            shift = csiIsShift(params.get(1));
            alt = csiIsAlt(params.get(1));
            ctrl = csiIsCtrl(params.get(1));
        }
        if (params.size() > 2) {
            try {
                otherKey = Integer.parseInt(params.get(2));
            } catch (NumberFormatException e) {
                return null; // Invalid parameter, ignore
            }
        }

        return switch (key) {
            case 1 -> new TKeypressEvent(backend, kbHome, alt, ctrl, shift);
            case 2 -> new TKeypressEvent(backend, kbIns, alt, ctrl, shift);
            case 3 -> new TKeypressEvent(backend, kbDel, alt, ctrl, shift);
            case 4 -> new TKeypressEvent(backend, kbEnd, alt, ctrl, shift);
            case 5 -> new TKeypressEvent(backend, kbPgUp, alt, ctrl, shift);
            case 6 -> new TKeypressEvent(backend, kbPgDn, alt, ctrl, shift);
            case 15 -> new TKeypressEvent(backend, kbF5, alt, ctrl, shift);
            case 17 -> new TKeypressEvent(backend, kbF6, alt, ctrl, shift);
            case 18 -> new TKeypressEvent(backend, kbF7, alt, ctrl, shift);
            case 19 -> new TKeypressEvent(backend, kbF8, alt, ctrl, shift);
            case 20 -> new TKeypressEvent(backend, kbF9, alt, ctrl, shift);
            case 21 -> new TKeypressEvent(backend, kbF10, alt, ctrl, shift);
            case 23 -> new TKeypressEvent(backend, kbF11, alt, ctrl, shift);
            case 24 -> new TKeypressEvent(backend, kbF12, alt, ctrl, shift);
            case 27 -> handleModifyOtherKeys(otherKey, alt, ctrl, shift);
            default -> null; // Unknown
        };
    }

    /**
     * Handle the modifyOtherKeys sequence (CSI 27).
     *
     * @param otherKey the key code
     * @param alt      true if alt was pressed
     * @param ctrl     true if ctrl was pressed
     * @param shift    true if shift was pressed
     * @return the corresponding keypress event, or null if unsupported
     */
    private TInputEvent handleModifyOtherKeys(final int otherKey, final boolean alt,
                                               final boolean ctrl, final boolean shift) {
        return switch (otherKey) {
            case 8 -> new TKeypressEvent(backend, kbBackspace, alt, ctrl, shift);
            case 9 -> new TKeypressEvent(backend, kbTab, alt, ctrl, shift);
            case 13 -> new TKeypressEvent(backend, kbEnter, alt, ctrl, shift);
            case 27 -> new TKeypressEvent(backend, kbEsc, alt, ctrl, shift);
            default -> {
                if (otherKey < 32) {
                    yield null;
                }
                if (otherKey >= 'a' && otherKey <= 'z' && ctrl) {
                    // Turn Ctrl-lowercase into Ctrl-uppercase
                    yield new TKeypressEvent(backend, false, 0, (otherKey - 32),
                        alt, ctrl, shift);
                }
                yield new TKeypressEvent(backend, false, 0, otherKey, alt, ctrl, shift);
            }
        };
    }

    /**
     * Produce mouse events based on "Any event tracking" and UTF-8
     * coordinates.  See
     * <a href="http://invisible-island.net/xterm/ctlseqs/ctlseqs.html#Mouse%20Tracking">XTerm
     * Control Sequences: Mouse Tracking</a>
     *
     * <p>The values are already decoded from either the legacy X10 or the
     * UTF-8 (1005) encoding, and still carry the protocol's +32 offset.
     *
     * @param cb the button value Cb
     * @param cx the column value Cx: 1-based column + 32, or 0 if the
     * column is beyond what the encoding can represent
     * @param cy the row value Cy: 1-based row + 32, or 0 if the row is beyond
     * what the encoding can represent
     * @return a MOUSE_MOTION, MOUSE_UP, or MOUSE_DOWN event
     */
    private TInputEvent parseMouse(final int cb, final int cx, final int cy) {
        int buttons = cb - 32;
        // xterm sends NUL for a position it cannot encode; that position is
        // past the right/bottom edge, so it is clamped below.
        int x = (cx == 0) ? Integer.MAX_VALUE : cx - 32 - 1;
        int y = (cy == 0) ? Integer.MAX_VALUE : cy - 32 - 1;

        // Clamp X and Y to the physical screen coordinates.
        if (x >= windowResize.getWidth()) {
            x = windowResize.getWidth() - 1;
        }
        if (y >= windowResize.getHeight()) {
            y = windowResize.getHeight() - 1;
        }

        TMouseEvent.Type eventType = TMouseEvent.Type.MOUSE_DOWN;
        boolean eventMouse1 = false;
        boolean eventMouse2 = false;
        boolean eventMouse3 = false;
        boolean eventMouseWheelUp = false;
        boolean eventMouseWheelDown = false;
        boolean eventMouseWheelLeft = false;
        boolean eventMouseWheelRight = false;
        boolean eventAlt = false;
        boolean eventCtrl = false;
        boolean eventShift = false;

        // System.err.printf("buttons: %04x\r\n", buttons);

        switch (buttons & 0xE3) {
            case 0:
                eventMouse1 = true;
                // X10 mouse protocol doesn't send the motion bit (32) during drag operations.
                // If mouse1 is already tracked as pressed, treat this as motion instead of
                // a new press event. This also fixes JLine on Windows.
                if (mouse1) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                } else {
                    mouse1 = true;
                }
                break;
            case 1:
                eventMouse2 = true;
                // Same fix for mouse2 dragging
                if (mouse2) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                } else {
                    mouse2 = true;
                }
                break;
            case 2:
                eventMouse3 = true;
                // Same fix for mouse3 dragging
                if (mouse3) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                } else {
                    mouse3 = true;
                }
                break;
            case 3:
                // Release or Move
                if (!mouse1 && !mouse2 && !mouse3) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                } else {
                    eventType = TMouseEvent.Type.MOUSE_UP;
                }
                if (mouse1) {
                    mouse1 = false;
                    eventMouse1 = true;
                }
                if (mouse2) {
                    mouse2 = false;
                    eventMouse2 = true;
                }
                if (mouse3) {
                    mouse3 = false;
                    eventMouse3 = true;
                }
                break;

            case 32:
                // Dragging with mouse1 down
                eventMouse1 = true;
                mouse1 = true;
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;

            case 33, // Dragging with mouse2 down
                 96, // Dragging with mouse2 down after wheelUp
                 97: // Dragging with mouse2 down after wheelDown
                eventMouse2 = true;
                mouse2 = true;
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;

            case 34:
                // Dragging with mouse3 down
                eventMouse3 = true;
                mouse3 = true;
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;

            case 64:
                eventMouseWheelUp = true;
                break;

            case 65:
                eventMouseWheelDown = true;
                break;

            case 66:
                eventMouseWheelRight = true;
                break;

            case 67:
                eventMouseWheelLeft = true;
                break;

            default:
                // Unknown, just make it motion
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;
        }

        if ((buttons & 0x04) != 0) {
            eventShift = true;
        }
        if ((buttons & 0x08) != 0) {
            eventAlt = true;
        }
        if ((buttons & 0x10) != 0) {
            eventCtrl = true;
        }

        return new TMouseEvent(backend, eventType, x, y, x, y, 0, 0,
            eventMouse1, eventMouse2, eventMouse3,
            eventMouseWheelUp, eventMouseWheelDown,
            eventMouseWheelLeft, eventMouseWheelRight,
            eventAlt, eventCtrl, eventShift);
    }

    /**
     * Produce mouse events based on "Any event tracking" and SGR
     * coordinates.  See
     * <a href="http://invisible-island.net/xterm/ctlseqs/ctlseqs.html#Mouse%20Tracking">XTerm
     * Control Sequences: Mouse Tracking</a>
     *
     * @param release if true, this was a release ('m')
     * @return a MOUSE_MOTION, MOUSE_UP, or MOUSE_DOWN event
     */
    private TInputEvent parseMouseSGR(final boolean release) {
        // SGR extended coordinates - mode 1006 or 1016
        if (params.size() < 3) {
            // Invalid position, bail out.
            return null;
        }
        int buttons = Integer.parseInt(params.get(0));
        int x = Integer.parseInt(params.get(1)) - 1;
        int y = Integer.parseInt(params.get(2)) - 1;
        int offsetX = 0;
        int offsetY = 0;

        // Clamp X and Y to the physical screen coordinates.
        if (x >= windowResize.getWidth()) {
            x = windowResize.getWidth() - 1;
        }
        if (y >= windowResize.getHeight()) {
            y = windowResize.getHeight() - 1;
        }

        TMouseEvent.Type eventType = TMouseEvent.Type.MOUSE_DOWN;
        boolean eventMouse1 = false;
        boolean eventMouse2 = false;
        boolean eventMouse3 = false;
        boolean eventMouseWheelUp = false;
        boolean eventMouseWheelDown = false;
        boolean eventMouseWheelLeft = false;
        boolean eventMouseWheelRight = false;
        boolean eventAlt = false;
        boolean eventCtrl = false;
        boolean eventShift = false;

        if (release) {
            eventType = TMouseEvent.Type.MOUSE_UP;
        }

        // Check if this is a wheel event - wheel events don't have releases
        int buttonCode = buttons & 0xE3;
        if (release && (buttonCode >= 64 && buttonCode <= 67)) {
            // Ignore release events for wheel buttons (vertical and horizontal)
            // Wheel events are instant actions, not press/release pairs
            return null;
        }

        boolean windowsMouseHack = isWindowsForMouseParsing();
        switch (buttons & 0xE3) {
            case 0:
                eventMouse1 = true;
                // Some Windows-native JLine backends (jline-terminal-jni's
                // AbstractWindowsTerminal.processMouseEvent) omit the SGR
                // motion bit (32) while dragging, resending the plain
                // button-down code instead. If mouse1 is already tracked
                // as pressed, treat the repeat as motion rather than a
                // new press.
                if (release) {
                    mouse1 = false;
                } else if (windowsMouseHack && mouse1) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                } else {
                    mouse1 = true;
                }
                break;
            case 1:
                eventMouse2 = true;
                if (release) {
                    mouse2 = false;
                } else if (windowsMouseHack && mouse2) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                } else {
                    mouse2 = true;
                }
                break;
            case 2:
                eventMouse3 = true;
                if (release) {
                    mouse3 = false;
                } else if (windowsMouseHack && mouse3) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                } else {
                    mouse3 = true;
                }
                break;
            case 3:
                // Some Windows-native JLine backends also omit the motion
                // bit for plain hover (no buttons down), sending the
                // X10-style "no button" code instead of 35. A real release
                // always keeps its own button code in SGR mode, so a
                // non-release 3 can only mean hover motion here.
                if (release) {
                    if (mouse1) {
                        mouse1 = false;
                        eventMouse1 = true;
                    } else if (mouse2) {
                        mouse2 = false;
                        eventMouse2 = true;
                    } else if (mouse3) {
                        mouse3 = false;
                        eventMouse3 = true;
                    } else {
                        // No button was tracked as pressed, so there is
                        // nothing to release. Emitting a MOUSE_UP with no
                        // button flags set would confuse downstream mouse-up
                        // handlers, so treat this as plain hover motion.
                        eventType = TMouseEvent.Type.MOUSE_MOTION;
                    }
                    break;
                }
                if (windowsMouseHack) {
                    eventType = TMouseEvent.Type.MOUSE_MOTION;
                    break;
                }
                return null;
            case 35:
                // Motion only, no buttons down
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;

            case 32:
                // Dragging with mouse1 down
                eventMouse1 = true;
                mouse1 = true;
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;

            case 33, // Dragging with mouse2 down
                 96, // Dragging with mouse2 down after wheelUp
                 97: // Dragging with mouse2 down after wheelDown
                eventMouse2 = true;
                mouse2 = true;
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;

            case 34:
                // Dragging with mouse3 down
                eventMouse3 = true;
                mouse3 = true;
                eventType = TMouseEvent.Type.MOUSE_MOTION;
                break;

            case 64:
                eventMouseWheelUp = true;
                break;

            case 65:
                eventMouseWheelDown = true;
                break;

            case 66:
                eventMouseWheelRight = true;
                break;

            case 67:
                eventMouseWheelLeft = true;
                break;

            default:
                // Unknown, bail out
                return null;
        }

        if ((buttons & 0x04) != 0) {
            eventShift = true;
        }
        if ((buttons & 0x08) != 0) {
            eventAlt = true;
        }
        if ((buttons & 0x10) != 0) {
            eventCtrl = true;
        }

        return new TMouseEvent(backend, eventType, x, y,
            x, y, offsetX, offsetY,
            eventMouse1, eventMouse2, eventMouse3,
            eventMouseWheelUp, eventMouseWheelDown,
            eventMouseWheelLeft, eventMouseWheelRight,
            eventAlt, eventCtrl, eventShift);
    }

    /**
     * Return any events in the IO queue due to timeout.
     *
     * @param queue list to append new events to
     */
    private void getIdleEvents(final List<TInputEvent> queue) {
        long nowTime = System.currentTimeMillis();

        // Check for new window size
        long windowSizeDelay = nowTime - windowSizeTime;
        if (windowSizeDelay > 1000) {

            // Always query the window size via the terminal/stty path.
            // This handles SIGWINCH-based resizes when running inside
            // a virtual terminal (e.g., TTerminal with ptypipe).
            // CSI 18 t responses are still processed separately when they
            // arrive, but we must also check the terminal directly to catch
            // resizes that come via SIGWINCH.
            sessionInfo.queryWindowSize();

            int newWidth = sessionInfo.getWindowWidth();
            int newHeight = sessionInfo.getWindowHeight();

            if ((newWidth != windowResize.getWidth())
                || (newHeight != windowResize.getHeight())
            ) {

                if (DEBUG_TO_STDERR) {
                    System.err.println("Screen size changed, old size " +
                        windowResize);
                    System.err.println("                     new size " +
                        newWidth + " x " + newHeight);
                    System.err.println("                cell size " +
                        getTextWidth() + " x " + getTextHeight());
                }

                synchronized (outputLock) {
                    PrintWriter writer = output;
                    if (writer != null) {
                        writer.printf("%s", xtermReportPixelDimensions());
                        writer.flush();
                    }
                }

                TResizeEvent event = new TResizeEvent(backend,
                    TResizeEvent.Type.SCREEN, newWidth, newHeight);
                windowResize = new TResizeEvent(backend,
                    TResizeEvent.Type.SCREEN, newWidth, newHeight);
                queue.add(event);
            }

            windowSizeTime = nowTime;
        }

        // ESCDELAY type timeout
        if (state == ParseState.ESCAPE) {
            long escDelay = nowTime - escapeTime;
            if (escDelay > 100) {
                // After 0.1 seconds, assume a true escape character
                queue.add(controlChar((char) 0x1B, false));
                resetParser();
            }
        }

        if ((state == ParseState.APC)
            && (nowTime - escapeTime > INCOMPLETE_INPUT_TIMEOUT_MILLIS)) {
            recoverIncompleteApc(queue, apcResponse.toString());
        }

        // Incomplete or ambiguous ESC [ M mouse report.  Terminals write
        // each report in one go, so if it is still unfinished it is either
        // a complete X10 report that also looks like the start of a 1005
        // report, or garbage.
        if ((state == ParseState.MOUSE)
            && (nowTime - mouseTime > INCOMPLETE_INPUT_TIMEOUT_MILLIS)
        ) {
            if (byteInput) {
                handleLegacyMouseResult(queue, legacyMouseDecoder.timeout());
            } else {
                String partial = params.getFirst();
                resetParser();
                for (int i = 0; i < partial.length(); i++) {
                    processChar(queue, partial.charAt(i));
                }
            }
        }
    }

    /**
     * Decode a CSI keyboard modifier parameter into its bitmask.  The wire
     * value is 1 + bitmask (Shift = 1, Alt = 2, Ctrl = 4, Super = 8, ...).
     * Any colon sub-parameter (the Kitty event type) is discarded.
     *
     * @param x the parameter text, for example "5" or "5:1"
     * @return the modifier bitmask, or 0 if the parameter is absent or
     * malformed
     */
    private static int csiModifiers(final String x) {
        if ((x == null) || x.isEmpty()) {
            return 0;
        }
        String base = x;
        int colon = base.indexOf(':');
        if (colon >= 0) {
            base = base.substring(0, colon);
        }
        try {
            int value = Integer.parseInt(base);
            return (value > 0 ? value - 1 : 0);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Returns true if the CSI parameter for a keyboard command means that
     * shift was down.
     */
    private boolean csiIsShift(final String x) {
        return KittyKeyboard.isShift(csiModifiers(x));
    }

    /**
     * Returns true if the CSI parameter for a keyboard command means that
     * alt was down.
     */
    private boolean csiIsAlt(final String x) {
        return KittyKeyboard.isAlt(csiModifiers(x));
    }

    /**
     * Returns true if the CSI parameter for a keyboard command means that
     * ctrl was down.
     */
    private boolean csiIsCtrl(final String x) {
        return KittyKeyboard.isCtrl(csiModifiers(x));
    }

    /**
     * Produce a keystroke from a Kitty keyboard protocol CSI u sequence.
     * Key release events are dropped: Casciian has no representation for
     * them.
     *
     * @return one KEYPRESS event, or null if the sequence was malformed,
     * named a key Casciian cannot represent, or was a key release
     */
    private TInputEvent parseKittyKey() {
        KittyKeyboard.KeyEvent keyEvent = KittyKeyboard.parse(params);
        if (keyEvent == null) {
            return null;
        }
        if (keyEvent.isRelease()) {
            return null;
        }
        return new TKeypressEvent(backend, keyEvent.key());
    }

    /**
     * Apply heuristics against the version string returned by XTVERSION.
     *
     * @param text the xtversion text string
     */
    private void fingerprintTerminal(final String text) {
        if (DEBUG_TO_STDERR) {
            System.err.println("fingerprintTerminal(): '" + text + "'");
        }
        if (text.length() > 1) {
            terminalVersion = text.substring(1);
        }

        if (text.contains(XTVERSION_FOR_XTERM)) {
            if (DEBUG_TO_STDERR) {
                System.err.println("  -- Genuine(tm) XTerm! -- ");
            }
            isGenuineXTerm = true;
            if (sixel && (textBlinkOption == TextBlinkOption.AUTO)) {
                if (DEBUG_TO_STDERR) {
                    System.err.println("  -- sixel enabled, so soft blink -- ");
                }
                textBlinkOption = TextBlinkOption.SOFT;
            }
        }

        // Konsole places image data underneath text, such that
        // erasing text will re-expose the image.  We need to
        // explicitly destroy any images being overwritten by text for
        // that case.
        if (text.contains(XTVERSION_FOR_KONSOLE)) {
            String str = System.getProperty("casciian.ECMA48.explicitlyDestroyImages");
            if ((str != null) && (str.equals("false"))) {
                if (DEBUG_TO_STDERR) {
                    System.err.println("  -- terminal requires " +
                        "explicitlyDestroyImages, but is disabled in config");
                }
                explicitlyDestroyImages = false;
            } else {
                if (DEBUG_TO_STDERR) {
                    System.err.println("  -- terminal requires explicitlyDestroyImages");
                }
                //explicitlyDestroyImages = true;
            }

            // Konsole doesn't support changing the palette, and the contrast between regular and bright colors
            // is too low in the default profile. So, we force sending fixed 256-color palette (color cube)
            // colors, unless the user has explicitly configured casciian.ECMA48.paletteColor or casciian.ECMA48.rgbColor.
            setPaletteOrRgbColorIfNotConfigured();
        }

        if (text.contains(XTVERSION_FOR_WARP)) {
            // Warp doesn't support changing the palette, and the contrast between regular and bright colors
            // is too low in the default profile. So, we force sending full rgb colors, unless the user has
            // explicitly configured casciian.ECMA48.rgbColor.
            setPaletteOrRgbColorIfNotConfigured();
        }

        if (text.contains(XTVERSION_FOR_ITERM2)) {
            if (DEBUG_TO_STDERR) {
                System.err.println("  -- iTerm2 -- ");
            }
            isITerm2 = true;
            if (isITerm2ImageVersionSupported()) {
                enableITerm2Images();
            }
        }

        setXtermMousePointer(POINTER_SHAPE_LEFT_PTR);
    }

    /**
     * Check whether the detected iTerm2 version supports
     * {@code doNotMoveCursor=1}.
     *
     * @return true for iTerm2 3.5 or later
     */
    private boolean isITerm2ImageVersionSupported() {
        Matcher matcher = ITERM2_VERSION.matcher(terminalVersion);
        if (!matcher.find()) {
            return false;
        }
        try {
            int major = Integer.parseInt(matcher.group(1));
            int minor = Integer.parseInt(matcher.group(2));
            return (major > 3) || ((major == 3) && (minor >= 5));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Enable 256-color palette mode or RGB color mode if the terminal palette is not in use and the
     * user has not explicitly configured the system property.
     */
    private void setPaletteOrRgbColorIfNotConfigured() {
        if (!SystemProperties.isUseTerminalPalette()) {

            String rgbColorProperty = System.getProperty(
                SystemProperties.CASCIIAN_ECMA48_RGB_COLOR);
            String paletteColorProperty = System.getProperty(
                SystemProperties.CASCIIAN_ECMA48_PALETTE_COLOR);

            // Only force a color mode when the user has not explicitly
            // configured either property, so we never enable both modes at
            // once or override the user's choice.
            if ((rgbColorProperty == null) && (paletteColorProperty == null)) {
                if (SystemProperties.isTranslucence()) {
                    SystemProperties.setRgbColor(true);
                } else {
                    SystemProperties.setPaletteColor(true);
                }
            }
        }
    }

    /**
     * Process an OSC response.
     *
     * @param text the OSC response string
     */
    void oscResponse(final String text) {
        oscResponse(text, null);
    }

    /**
     * Process an OSC response received by the input parser.
     *
     * @param text the OSC response string
     * @param events the event list receiving clipboard paste events
     */
    private void oscResponse(final String text,
        final List<TInputEvent> events) {

        if (DEBUG_TO_STDERR) {
            System.err.println("oscResponse(): '" + text + "'");
        }

        String[] ps = text.split(";", -1);
        if (ps.length == 0) {
            return;
        }
        final int oscIndex = 0;
        final int colorIndex = 1;
        int rgbIndex = 2;

        if (ps[oscIndex].equals(OSC_CLIPBOARD)) {
            if ((events == null) || (ps.length != 3) || !ps[1].equals("c")) {
                return;
            }
            try {
                byte[] clipboardBytes = Base64.getDecoder().decode(ps[2]);
                events.add(new TPasteEvent(backend,
                    new String(clipboardBytes, StandardCharsets.UTF_8)));
            } catch (IllegalArgumentException e) {
                // Ignore malformed Base64 clipboard responses.
            }
            return;
        }

        boolean isColorPalette = ps[oscIndex].equals(OSC_PALETTE);
        boolean isDefaultForegroundColor = ps[oscIndex].equals(OSC_DEFAULT_FORECOLOR);
        boolean isDefaultBackgroundColor = ps[oscIndex].equals(OSC_DEFAULT_BACKCOLOR);

        if (!isColorPalette && !isDefaultForegroundColor && !isDefaultBackgroundColor) {
            return;
        }

        if (isColorPalette && ps.length != 3) {
            return;
        }

        try {
            int color;
            if ((isDefaultForegroundColor || isDefaultBackgroundColor)) {
                if (ps.length != 2) {
                    return;
                }

                rgbIndex = 1;
                color = isDefaultForegroundColor ? 39 : 49;
            } else {
                color = Integer.parseInt(ps[colorIndex]);
            }

            String rgb = ps[rgbIndex];
            if (!rgb.startsWith("rgb:")) {
                return;
            }
            rgb = rgb.substring(4);
            if (DEBUG_TO_STDERR) {
                System.err.println("  Color " + color + " is " + rgb);
            }
            String[] rgbs = rgb.split("/");
            if (rgbs.length != 3) {
                return;
            }
            int red = Integer.parseInt(rgbs[0], 16);
            int green = Integer.parseInt(rgbs[1], 16);
            int blue = Integer.parseInt(rgbs[2], 16);
            if (rgbs[0].length() == 4) {
                red = red >> 8;
            }
            if (rgbs[1].length() == 4) {
                green = green >> 8;
            }
            if (rgbs[2].length() == 4) {
                blue = blue >> 8;
            }
            if (DEBUG_TO_STDERR) {
                System.err.printf("    RGB %02x%02x%02x\n",
                    red, green, blue);
            }
            int rgbColor = red << 16 | green << 8 | blue;
            setColorFromOsc(color, rgbColor);

            // We have changed a system color.  Redraw the entire screen.
            iterm2Cache = null;
            clearPhysical();
            reallyCleared = true;
        } catch (NumberFormatException e) {
            // SQUASH
        }
    }

    /**
     * Set a palette color from an OSC response.
     *
     * @param colorIndex the color index (0-15 for palette, 39 for default foreground, 49 for default background)
     * @param rgbColor   the RGB color value
     */
    private static void setColorFromOsc(final int colorIndex, final int rgbColor) {
        switch (colorIndex) {
            case 0 -> {
                MYBLACK = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BLACK");
            }
            case 1 -> {
                MYRED = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set RED");
            }
            case 2 -> {
                MYGREEN = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set GREEN");
            }
            case 3 -> {
                MYYELLOW = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set YELLOW");
            }
            case 4 -> {
                MYBLUE = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BLUE");
            }
            case 5 -> {
                MYMAGENTA = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set MAGENTA");
            }
            case 6 -> {
                MYCYAN = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set CYAN");
            }
            case 7 -> {
                MYWHITE = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set WHITE");
            }
            case 8 -> {
                MYBRIGHT_BLACK = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD BLACK");
            }
            case 9 -> {
                MYBRIGHT_RED = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD RED");
            }
            case 10 -> {
                MYBRIGHT_GREEN = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD GREEN");
            }
            case 11 -> {
                MYBRIGHT_YELLOW = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD YELLOW");
            }
            case 12 -> {
                MYBRIGHT_BLUE = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD BLUE");
            }
            case 13 -> {
                MYBRIGHT_MAGENTA = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD MAGENTA");
            }
            case 14 -> {
                MYBRIGHT_CYAN = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD CYAN");
            }
            case 15 -> {
                MYBRIGHT_WHITE = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set BOLD WHITE");
            }
            case 39 -> {
                DEFAULT_FORECOLOR = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set DEFAULT FOREGROUND");
            }
            case 49 -> {
                DEFAULT_BACKCOLOR = rgbColor;
                if (DEBUG_TO_STDERR) System.err.println("    Set DEFAULT BACKGROUND");
            }
            default -> {
                // Unknown color index, ignore
            }
        }
    }

    /**
     * Parses the next raw input byte (byte input path).
     *
     * <p>Raw byte interpretation is kept separate from Unicode decoding:
     * while an ESC [ M mouse report is being collected the bytes go,
     * undecoded, to the {@link LegacyMouseReportDecoder}, so that legacy X10
     * coordinate bytes 0x80-0xFF are not mangled.  All other bytes are
     * decoded as UTF-8 and handed to {@link #processChar(List, char)} exactly
     * as a UTF-8 Reader would have delivered them.
     *
     * @param events list to append new events to
     * @param b      the byte, as an unsigned value 0-255
     */
    private void processByte(final List<TInputEvent> events, final int b) {
        if (state == ParseState.MOUSE) {
            // Each byte of the report refreshes the inactivity timeout.
            mouseTime = System.currentTimeMillis();
            handleLegacyMouseResult(events, legacyMouseDecoder.add(b));
            return;
        }
        int codePoint = utf8Decoder.decode(b);
        if (codePoint == Utf8InputDecoder.MALFORMED_RETRY) {
            // b interrupted an incomplete character: replace that, then
            // process b on its own.  (U+FFFD cannot start a mouse report.)
            processCodePoint(events, Utf8InputDecoder.REPLACEMENT);
            codePoint = utf8Decoder.decode(b);
        }
        if (codePoint >= 0) {
            processCodePoint(events, codePoint);
        }
    }

    /**
     * Pass a decoded code point to the character parser, as UTF-16.
     *
     * @param events    list to append new events to
     * @param codePoint the Unicode code point
     */
    private void processCodePoint(final List<TInputEvent> events,
                                  final int codePoint) {
        if (Character.isBmpCodePoint(codePoint)) {
            processChar(events, (char) codePoint);
        } else {
            processChar(events, Character.highSurrogate(codePoint));
            processChar(events, Character.lowSurrogate(codePoint));
        }
    }

    /**
     * Act on a result of the {@link LegacyMouseReportDecoder}.
     *
     * @param events list to append new events to
     * @param result the decoder result
     */
    private void handleLegacyMouseResult(final List<TInputEvent> events,
                                         final int result) {
        if (result == LegacyMouseReportDecoder.NEED_MORE) {
            return;
        }
        if (result == LegacyMouseReportDecoder.COMPLETE) {
            events.add(parseMouse(legacyMouseDecoder.getButtons(),
                    legacyMouseDecoder.getX(), legacyMouseDecoder.getY()));
        } else if (DEBUG_TO_STDERR) {
            System.err.println("Discarding malformed ESC [ M mouse report");
        }
        // Take the leftovers before resetting: processing them may start a
        // new mouse report.
        int[] leftovers = legacyMouseDecoder.takeLeftovers();
        resetParser();
        for (int leftover : leftovers) {
            processByte(events, leftover);
        }
    }

    /**
     * Parses the next character of input to see if an InputEvent is
     * fully here.
     *
     * @param events list to append new events to
     * @param ch     Unicode code point
     */
    private void processChar(final List<TInputEvent> events, final char ch) {

        // ESCDELAY type timeout
        long nowTime = System.currentTimeMillis();
        if (state == ParseState.ESCAPE) {
            long escDelay = nowTime - escapeTime;
            if (escDelay > 250) {
                // After 0.25 seconds, assume a true escape character
                events.add(controlChar((char) 0x1B, false));
                resetParser();
            }
        }

        // TKeypress fields
        boolean ctrl = false;
        boolean alt = false;
        boolean shift = false;

        if (DEBUG_TO_STDERR) {
            System.err.printf("state: %s ch %c\r\n", state, ch);
        }

        switch (state) {
            case GROUND:

                if (ch == 0x1B) {
                    state = ParseState.ESCAPE;
                    escapeTime = nowTime;
                    return;
                }

                if (ch <= 0x1F) {
                    // Control character
                    events.add(controlChar(ch, false));
                    resetParser();
                    return;
                } else {
                    // Normal character
                    events.add(new TKeypressEvent(backend, false, 0, ch,
                        false, false, false));
                    resetParser();
                    return;
                }

            case ESCAPE:
                // 'P', during the XTVERSION query only, goes to XTVERSION.
                if ((ch == 'P') && xtversionQuery) {
                    state = ParseState.XTVERSION;
                    xtversionResponse.setLength(0);
                    xtversionQuery = false;
                    return;
                }
                xtversionQuery = false;

                if (ch == ']') {
                    state = ParseState.OSC;
                    oscResponse.setLength(0);
                    return;
                }

                // '_', while the kitty graphics query is outstanding, goes
                // to APC.  Otherwise it is Alt-_.
                if ((ch == '_') && kittyGraphicsQuery) {
                    state = ParseState.APC;
                    apcResponse.setLength(0);
                    escapeTime = nowTime;
                    return;
                }

                if (ch <= 0x1F) {
                    // ALT-Control character
                    events.add(controlChar(ch, true));
                    resetParser();
                    return;
                }

                if (ch == 'O') {
                    // This will be one of the function keys
                    state = ParseState.ESCAPE_INTERMEDIATE;
                    return;
                }

                // '[' goes to CSI_ENTRY
                if (ch == '[') {
                    state = ParseState.CSI_ENTRY;
                    return;
                }

                // Everything else is assumed to be Alt-keystroke
                if ((ch >= 'A') && (ch <= 'Z')) {
                    shift = true;
                }
                alt = true;
                events.add(new TKeypressEvent(backend, false, 0, ch,
                    alt, ctrl, shift));
                resetParser();
                return;

            case ESCAPE_INTERMEDIATE:
                if ((ch >= 'P') && (ch <= 'S')) {
                    // Function key
                    switch (ch) {
                        case 'P':
                            events.add(new TKeypressEvent(backend, kbF1));
                            break;
                        case 'Q':
                            events.add(new TKeypressEvent(backend, kbF2));
                            break;
                        case 'R':
                            events.add(new TKeypressEvent(backend, kbF3));
                            break;
                        case 'S':
                            events.add(new TKeypressEvent(backend, kbF4));
                            break;
                        default:
                            break;
                    }
                    resetParser();
                    return;
                }

                // Arrow keys in SS3 (ESC O) format - used by JLine on Windows
                // JLine's Windows terminal sends ESC O A/B/C/D instead of ESC [ A/B/C/D
                if (handleArrowKey(events, ch, alt, ctrl, shift)) {
                    resetParser();
                    return;
                }

                // Unknown keystroke, ignore
                resetParser();
                return;

            case CSI_ENTRY:
                // Numbers - parameter values
                if ((ch >= '0') && (ch <= '9')) {
                    appendToLastParam(ch);
                    state = ParseState.CSI_PARAM;
                    return;
                }
                // Parameter separator
                if (ch == ';') {
                    params.add("");
                    return;
                }

                if ((ch >= 0x30) && (ch <= 0x7E)) {
                    // Try arrow keys first using the unified handler
                    if (handleArrowKey(events, ch, alt, ctrl, shift)) {
                        resetParser();
                        return;
                    }

                    switch (ch) {
                        case 'H':
                            // Home
                            events.add(new TKeypressEvent(backend, kbHome));
                            resetParser();
                            return;
                        case 'F':
                            // End
                            events.add(new TKeypressEvent(backend, kbEnd));
                            resetParser();
                            return;
                        case 'Z':
                            // CBT - Cursor backward X tab stops (default 1)
                            events.add(new TKeypressEvent(backend, kbBackTab));
                            resetParser();
                            return;
                        case 'M':
                            // Mouse position, legacy X10 or UTF-8 (1005)
                            // coordinates
                            state = ParseState.MOUSE;
                            mouseTime = nowTime;
                            return;
                        case '<':
                            // Mouse position, SGR (1006) coordinates
                            state = ParseState.MOUSE_SGR;
                            return;
                        case '?':
                            // DEC private mode flag
                            decPrivateModeFlag = true;
                            return;
                        case '>':
                            // xterm private mode response.
                            xtermPrivateModeFlag = true;
                            return;
                        case 'I':
                            // Focus in
                            hasFocus = true;
                            resetParser();
                            return;
                        case 'O':
                            // Focus out
                            hasFocus = false;
                            resetParser();
                            return;
                        default:
                            break;
                    }
                }

                // Unknown keystroke, ignore
                resetParser();
                return;

            case MOUSE_SGR:
                // Numbers - parameter values
                if ((ch >= '0') && (ch <= '9')) {
                    appendToLastParam(ch);
                    return;
                }
                // Parameter separator
                if (ch == ';') {
                    params.add("");
                    return;
                }

                // 'M' generates a mouse press event, 'm' a release event.
                // Anything else is an unknown keystroke, ignored.
                if ((ch == 'M') || (ch == 'm')) {
                    TInputEvent event = parseMouseSGR(ch == 'm');
                    if (event != null) {
                        events.add(event);
                    }
                }
                resetParser();
                return;

            case CSI_PARAM:
                // Numbers - parameter values
                if ((ch >= '0') && (ch <= '9')) {
                    appendToLastParam(ch);
                    state = ParseState.CSI_PARAM;
                    return;
                }
                // Parameter separator
                if (ch == ';') {
                    params.add("");
                    return;
                }
                // Sub-parameter separator.  The Kitty keyboard protocol uses
                // these for alternate key codes and event types; keep them
                // attached to the parameter they qualify.
                if (ch == ':') {
                    appendToLastParam(ch);
                    return;
                }

                if (ch == '~') {
                    if ((params.size() == 1)
                        && params.getFirst().equals("200")
                    ) {
                        pasteText.setLength(0);
                        state = ParseState.PASTE;
                        return;
                    }
                    events.add(csiFnKey());
                    resetParser();
                    return;
                }

                if (ch == '$') {
                    // This will be the DECRPM response to a DECRQM mode
                    // query.
                    if (decPrivateModeFlag) {
                        decDollarModeFlag = true;
                        return;
                    }
                }

                if ((ch >= 0x30) && (ch <= 0x7E)) {
                    switch (ch) {
                        case 'A':
                            // Up
                            if (params.size() > 1) {
                                shift = csiIsShift(params.get(1));
                                alt = csiIsAlt(params.get(1));
                                ctrl = csiIsCtrl(params.get(1));
                            }
                            events.add(new TKeypressEvent(backend, kbUp, alt, ctrl, shift));
                            resetParser();
                            return;
                        case 'B':
                            // Down
                            if (params.size() > 1) {
                                shift = csiIsShift(params.get(1));
                                alt = csiIsAlt(params.get(1));
                                ctrl = csiIsCtrl(params.get(1));
                            }
                            events.add(new TKeypressEvent(backend, kbDown, alt, ctrl, shift));
                            resetParser();
                            return;
                        case 'C':
                            // Right
                            if (params.size() > 1) {
                                shift = csiIsShift(params.get(1));
                                alt = csiIsAlt(params.get(1));
                                ctrl = csiIsCtrl(params.get(1));
                            }
                            events.add(new TKeypressEvent(backend, kbRight, alt, ctrl, shift));
                            resetParser();
                            return;
                        case 'D':
                            // Left
                            if (params.size() > 1) {
                                shift = csiIsShift(params.get(1));
                                alt = csiIsAlt(params.get(1));
                                ctrl = csiIsCtrl(params.get(1));
                            }
                            events.add(new TKeypressEvent(backend, kbLeft, alt, ctrl, shift));
                            resetParser();
                            return;
                        case 'H':
                            // Home
                            if (params.size() > 1) {
                                shift = csiIsShift(params.get(1));
                                alt = csiIsAlt(params.get(1));
                                ctrl = csiIsCtrl(params.get(1));
                            }
                            events.add(new TKeypressEvent(backend, kbHome, alt, ctrl, shift));
                            resetParser();
                            return;
                        case 'F':
                            // End
                            if (params.size() > 1) {
                                shift = csiIsShift(params.get(1));
                                alt = csiIsAlt(params.get(1));
                                ctrl = csiIsCtrl(params.get(1));
                            }
                            events.add(new TKeypressEvent(backend, kbEnd, alt, ctrl, shift));
                            resetParser();
                            return;
                        case 'u':
                            if (decPrivateModeFlag) {
                                // CSI ? flags u: the terminal is answering
                                // our capability query, not sending a
                                // keystroke.  Its mere arrival proves the
                                // protocol is active right now, regardless
                                // of the specific flags value reported.
                                // Kitty has priority.  If fallback activation
                                // raced with an unexpectedly late response,
                                // restore it before selecting Kitty.
                                restoreModifyOtherKeys();
                                kittyKeyboardSupport =
                                    KittyKeyboard.SupportState.SUPPORTED;
                                resetParser();
                                return;
                            }
                            // Kitty keyboard protocol ("disambiguated
                            // keys"): CSI keycode ; modifiers [: event] u
                            TInputEvent kittyEvent = parseKittyKey();
                            if (kittyEvent != null) {
                                events.add(kittyEvent);
                            }
                            resetParser();
                            return;
                        case 'm':
                            if (xtermPrivateModeFlag) {
                                // CSI > 4 ; level m: XTQMODKEYS response.
                                recordModifyOtherKeysLevel();
                                resetParser();
                                return;
                            }
                            break;
                        case 'S':
                            // Report graphics property.
                            if (!decPrivateModeFlag) {
                                break;
                            }

                            if ((params.size() > 2)
                                && (!params.get(1).equals("0"))
                            ) {
                                if (DEBUG_TO_STDERR) {
                                    System.err.println("Graphics query error: "
                                        + params);
                                }
                                break;
                            }

                            if (params.size() > 2) {
                                if (DEBUG_TO_STDERR) {
                                    System.err.printf("Graphics result: " +
                                            "status %s Ps %s Pv %s\n", params.get(0),
                                        params.get(1), params.get(2));
                                }
                                if (params.getFirst().equals("1")) {
                                    try {
                                        int registers = Integer.parseInt(params.get(2));
                                        if (DEBUG_TO_STDERR) {
                                            System.err.println("Terminal reports " +
                                                registers + " sixel colors, current " +
                                                "size = " +
                                                sixelEncoder.getPaletteSize());
                                        }
                                        if ((registers >= 2)
                                            && (registers < sixelEncoder.getPaletteSize())
                                        ) {
                                            try {
                                                sixelEncoder.setPaletteSize(Integer.highestOneBit(registers));
                                                if (DEBUG_TO_STDERR) {
                                                    System.err.println("New palette size: "
                                                        + sixelEncoder.getPaletteSize());
                                                }
                                            } catch (IllegalArgumentException e) {
                                                if (DEBUG_TO_STDERR) {
                                                    System.err.println("Unsupported palette size: "
                                                        + registers);
                                                }
                                            }
                                        }
                                    } catch (NumberFormatException e) {
                                        if (DEBUG_TO_STDERR) {
                                            //noinspection CallToPrintStackTrace
                                            e.printStackTrace();
                                        }
                                    }
                                }
                            }
                            break;
                        case 'c':
                            // Device Attributes
                            if (!decPrivateModeFlag) {
                                break;
                            }
                            daResponseSeen = true;
                            decModes.onDeviceAttributes();

                            // A kitty graphics reply would have arrived
                            // before DA.  Stop treating ESC _ as APC.
                            kittyGraphicsQuery = false;

                            if (kittyKeyboardSupport
                                == KittyKeyboard.SupportState.UNKNOWN
                            ) {
                                // Every terminal answers Device Attributes.
                                // Its arrival without an earlier reply to
                                // our "CSI ? u" capability query (sent
                                // before this request) means that query was
                                // ignored: the protocol is not active right
                                // now, whether because the terminal does
                                // not implement it or has it turned off.
                                kittyKeyboardSupport =
                                    KittyKeyboard.SupportState.UNSUPPORTED;
                            }
                            if (kittyKeyboardSupport
                                == KittyKeyboard.SupportState.UNSUPPORTED
                            ) {
                                beginModifyOtherKeysNegotiation();
                            }

                            boolean reportsJexerImages = false;
                            boolean reportsSixelImages = false;
                            for (String x : params) {
                                if (DEBUG_TO_STDERR) {
                                    System.err.println("Device Attributes: x = " + x);
                                }
                                if (x.equals("4")) {
                                    // Terminal reports sixel support
                                    if (DEBUG_TO_STDERR) {
                                        System.err.println("Device Attributes: sixel");
                                    }
                                    reportsSixelImages = true;
                                    if (isGenuineXTerm
                                        && (textBlinkOption == TextBlinkOption.AUTO)
                                    ) {
                                        if (DEBUG_TO_STDERR) {
                                            System.err.println("  -- GenuineXTerm, so soft blink -- ");
                                        }
                                        textBlinkOption = TextBlinkOption.SOFT;
                                    }
                                }
                                if (x.equals("52")) {
                                    // Terminal reports OSC 52 support
                                    if (DEBUG_TO_STDERR) {
                                        System.err.println("Device Attributes: OSC52");
                                    }

                                    /*
                                     * For now, we do not expose the underlying
                                     * terminal capability to TApplication, because
                                     * we provide a per-application clipboard buffer
                                     * already.
                                     */
                                }

                                if (x.equals("445")) {
                                    // Terminal reports Casciian images support
                                    if (DEBUG_TO_STDERR) {
                                        System.err.println("Device Attributes: Casciian images");
                                    }
                                    reportsJexerImages = true;
                                }
                            }
                            if (!reportsSixelImages) {
                                // Terminal does not support Sixel images, disable them.
                                sixel = false;
                                if (DEBUG_TO_STDERR) {
                                    System.err.println("Device Attributes: Disable Sixel images");
                                }
                            }
                            if (!reportsJexerImages) {
                                // Terminal does not support Casciian images, disable them.
                                jexerImageOption = JexerImageOption.DISABLED;
                                if (DEBUG_TO_STDERR) {
                                    System.err.println("Device Attributes: Disable Casciian images");
                                }
                            }
                            resetParser();
                            return;
                        case 't':
                            // windowOps
                            if ((params.size() > 2) && (params.get(0).equals("4"))) {
                                int oldCellWidth = getTextWidth();
                                int oldCellHeight = getTextHeight();
                                if (DEBUG_TO_STDERR) {
                                    System.err.printf("windowOp 4t pixels: " +
                                            "height %s width %s\n",
                                        params.get(1), params.get(2));
                                }
                                try {
                                    widthPixels = Integer.parseInt(params.get(2));
                                    heightPixels = Integer.parseInt(params.get(1));
                                } catch (NumberFormatException e) {
                                    if (DEBUG_TO_STDERR) {
                                        //noinspection CallToPrintStackTrace
                                        e.printStackTrace();
                                    }
                                }
                                if (widthPixels <= 0) {
                                    widthPixels = 640;
                                }
                                if (heightPixels <= 0) {
                                    heightPixels = 400;
                                }
                                // Recompute the cached cell size estimate
                                // using the freshly reported pixel
                                // dimensions and current window size.
                                int w = sessionInfo.getWindowWidth();
                                int h = sessionInfo.getWindowHeight();
                                if (w > 0) {
                                    cachedEstimatedTextWidth = widthPixels / w;
                                }
                                if (h > 0) {
                                    cachedEstimatedTextHeight = heightPixels / h;
                                }
                                if (isKittyImagesActive()
                                    && (oldCellWidth != getTextWidth()
                                    || oldCellHeight != getTextHeight())) {
                                    clearPhysical();
                                }
                                if (DEBUG_TO_STDERR) {
                                    System.err.printf("   screen pixels: %d x %d",
                                        widthPixels, heightPixels);
                                    System.err.println("  new cell size: " +
                                        getTextWidth() + " x " + getTextHeight());
                                }
                            }
                            if ((params.size() > 2) && (params.get(0).equals("6"))) {
                                if (DEBUG_TO_STDERR) {
                                    System.err.printf("windowOp 6t text cell pixels: " +
                                            "cell height %s cell width %s\n",
                                        params.get(1), params.get(2));
                                    System.err.printf("             old screen size: " +
                                        "%d x %d cells\n", width, height);
                                }
                                int oldCellWidth = getTextWidth();
                                int oldCellHeight = getTextHeight();
                                try {
                                    textWidthPixels = Integer.parseInt(params.get(2));
                                    textHeightPixels = Integer.parseInt(params.get(1));
                                } catch (NumberFormatException e) {
                                    if (DEBUG_TO_STDERR) {
                                        //noinspection CallToPrintStackTrace
                                        e.printStackTrace();
                                    }
                                }
                                if (isKittyImagesActive()
                                    && (oldCellWidth != getTextWidth()
                                    || oldCellHeight != getTextHeight())) {
                                    clearPhysical();
                                }
                                if (DEBUG_TO_STDERR) {
                                    System.err.println("  new cell size: " +
                                        textWidthPixels + " x " + textHeightPixels);
                                }
                            }
                            if ((params.size() > 2) && (params.get(0).equals("8"))) {
                                if (DEBUG_TO_STDERR) {
                                    System.err.printf("windowOp 8t screen size: " +
                                            "height %s width %s\n",
                                        params.get(1), params.get(2));
                                    System.err.printf("             old screen size: " +
                                        "%d x %d\n", width, height);
                                }

                                // Since the terminal supports CSI 18 t, stop
                                // spawning stty.
                                if (sessionInfo instanceof TTYSessionInfo tty) {
                                    tty.windowSizeQuery = this::sendWindowSizeQuery;
                                    tty.lastFallbackQueryTime = System.currentTimeMillis();

                                    int newHeight = height;
                                    int newWidth = width;
                                    try {
                                        newWidth = Integer.parseInt(params.get(2));
                                        newHeight = Integer.parseInt(params.get(1));
                                    } catch (NumberFormatException e) {
                                        if (DEBUG_TO_STDERR) {
                                            //noinspection CallToPrintStackTrace
                                            e.printStackTrace();
                                        }
                                    }
                                    if (DEBUG_TO_STDERR) {
                                        System.err.println("  reported window size: " +
                                            newWidth + " x " + newHeight);
                                    }
                                    if ((newWidth != width)
                                        || (newHeight != height)
                                    ) {
                                        tty.windowWidth = newWidth;
                                        tty.windowHeight = newHeight;
                                        TResizeEvent event = new TResizeEvent(backend,
                                            TResizeEvent.Type.SCREEN, newWidth,
                                            newHeight);
                                        windowResize = new TResizeEvent(backend,
                                            TResizeEvent.Type.SCREEN,
                                            newWidth, newHeight);
                                        setDimensions(newWidth, newHeight);
                                        synchronized (eventQueue) {
                                            eventQueue.add(event);
                                        }
                                        wakeUpListener();
                                    }
                                }
                            }
                            resetParser();
                            return;
                        case 'y':
                            if (decPrivateModeFlag && decDollarModeFlag) {
                                if (DEBUG_TO_STDERR) {
                                    System.err.println("DECRPM: " + params);
                                }
                                // DECRPM response
                                if (params.size() == 2) {
                                    String pd = params.getFirst();
                                    String ps = params.get(1);
                                    try {
                                        decModes.onReport(
                                            Integer.parseInt(pd),
                                            Integer.parseInt(ps));
                                    } catch (NumberFormatException e) {
                                        // Not a mode report we can use.
                                    }
                                    if (pd.equals("1005")) {
                                        // UTF-8 mouse coordinates: set
                                        // (1) or permanently set (3) means
                                        // ESC [ M reports use 1005;
                                        // anything else (reset, or not
                                        // recognized at all) means X10.
                                        boolean utf8Mouse = ps.equals("1")
                                            || ps.equals("3");
                                        if (DEBUG_TO_STDERR) {
                                            System.err.println("DECRPM: " +
                                                "ESC [ M mouse encoding is " +
                                                (utf8Mouse ? "UTF-8" : "X10"));
                                        }
                                        legacyMouseDecoder.setEncoding(utf8Mouse
                                            ? LegacyMouseReportDecoder.Encoding.UTF8
                                            : LegacyMouseReportDecoder.Encoding.X10);
                                    }
                                    if (ps.equals("1")          // Set
                                        || ps.equals("2")       // Reset
                                        || ps.equals("3")       // Permanently set
                                        || ps.equals("4")       // Permanently reset
                                    ) {
                                        // This option was recognized, and is in some
                                        // state.
                                        if (pd.equals("2026")) {
                                            if (DEBUG_TO_STDERR) {
                                                System.err.println("DECRPM: " +
                                                    "has Synchronized Output support");
                                            }
                                            hasSynchronizedOutput = true;
                                        }
                                        if (pd.equals("8452")) {
                                            if (DEBUG_TO_STDERR) {
                                                System.err.println("DECRPM: " +
                                                    "has sixelCursorOnRight support");
                                            }
                                            sixelCursorOnRight = true;
                                        }
                                    }
                                }
                                resetParser();
                                return;
                            }
                            // Unknown
                            break;
                        default:
                            break;
                    }
                }

                // Unknown keystroke, ignore
                resetParser();
                return;

            case MOUSE:
                // Character input path only: the byte input path decodes
                // mouse reports in processByte().  Each character is one
                // value, which is right for 1005 through a UTF-8 Reader and
                // for X10 through a Latin-1 Reader.
                mouseTime = nowTime;
                appendToLastParam(ch);
                String mouseParam = params.getFirst();
                if (mouseParam.length() == 3) {
                    // We have enough to generate a mouse event
                    events.add(parseMouse(mouseParam.charAt(0),
                            mouseParam.charAt(1), mouseParam.charAt(2)));
                    resetParser();
                }
                return;

            case XTVERSION:
                if ((ch == '\\') &&
                    (!xtversionResponse.isEmpty()) &&
                    (xtversionResponse.charAt(xtversionResponse.length() - 1)
                        == 0x1B)
                ) {
                    // This is ST, end of the line.
                    fingerprintTerminal(xtversionResponse.substring(1,
                        xtversionResponse.length() - 1));
                    resetParser();
                    return;
                }

                // Continue collecting until we see ST.
                xtversionResponse.append(ch);
                return;

            case OSC:
                if ((ch == '\\') &&
                    (!oscResponse.isEmpty()) &&
                    (oscResponse.charAt(oscResponse.length() - 1)
                        == 0x1B)
                ) {
                    // This is ST, end of the line.
                    oscResponse(oscResponse.substring(0,
                        oscResponse.length() - 1), events);
                    resetParser();
                    return;
                }
                if (ch == 0x07) {
                    // This is BEL, end of the line.
                    oscResponse(oscResponse.toString(), events);
                    resetParser();
                    return;
                }

                // Continue collecting until we see ST.
                oscResponse.append(ch);
                return;

            case APC:
                if ((ch == '\\') &&
                    (!apcResponse.isEmpty()) &&
                    (apcResponse.charAt(apcResponse.length() - 1)
                        == 0x1B)
                ) {
                    // This is ST, end of the line.
                    apcResponse(apcResponse.substring(0,
                        apcResponse.length() - 1));
                    resetParser();
                    return;
                }

                String candidate = apcResponse.toString() + ch;
                if (isKittyQueryResponsePrefix(candidate)) {
                    apcResponse.append(ch);
                    escapeTime = nowTime;
                } else {
                    recoverIncompleteApc(events, candidate);
                }
                return;

            case PASTE:
                pasteText.append(ch);
                if ((ch == '~')
                    && (pasteText.length() >= BRACKETED_PASTE_END.length())
                    && pasteText.substring(pasteText.length()
                        - BRACKETED_PASTE_END.length())
                        .equals(BRACKETED_PASTE_END)
                ) {
                    pasteText.setLength(pasteText.length()
                        - BRACKETED_PASTE_END.length());
                    events.add(new TPasteEvent(backend, pasteText.toString()));
                    resetParser();
                }
                return;

            default:
                break;
        }

        // This "should" be impossible to reach
    }

    /**
     * Request (u)xterm to use the sixel settings we desire:
     * <p>
     * - disable sixel display mode
     * <p>
     * - disable private color registers (so that we can use one common
     * palette) if sixelSharedPalette is set
     * <p>
     * - query number of color registers
     * <p>
     * - sixel scrolling leaves cursor on right
     *
     * @return the string to emit to xterm
     */
    private String xtermSetSixelSettings() {
        if (sixelEncoder.hasSharedPalette()) {
            return "\033[?1070l\033[?1;1;0S\033[?8452h";
        } else {
            return "\033[?1070h\033[?1;1;0S\033[?8452h";
        }
    }

    /**
     * Request (u)xterm to report its program version (XTVERSION).
     * <p>
     * I am not a fan of fingerprinting terminals in this fashion.  They
     * should instead be reporting their features in DA1 using one of the
     * available ~10000 unused IDs out there.  It is also bad because the
     * string returned looks like "Alt-P | {other text} ST", which is
     * completely valid keyboard input, hence the boolean to bypass Alt-P
     * processing IF the response comes in AND this has to be the FIRST thing
     * we send to the terminal.
     * <p>
     * Alas, fingerprinting is now the path of least resistance.
     * <p>
     * On the brighter side, this does allow us to report the exact terminal
     * and version for end-user troubleshooting.
     *
     * @return the string to emit to xterm
     */
    private String xtermReportVersion() {
        xtversionQuery = true;
        return "\033[>0q";
    }

    /**
     * Request (u)xterm to report the current window and cell size dimensions
     * in pixels.
     *
     * @return the string to emit to xterm
     */
    private String xtermReportPixelDimensions() {
        // We will ask for both text cell and window dimensions (in that
        // order!), and hopefully one of them will work.
        return "\033[16t\033[14t";
    }

    /**
     * Tell (u)xterm that we want alt- keystrokes to send escape + character
     * rather than set the 8th bit.  Anyone who wants UTF8 should want this
     * enabled.
     *
     * @param on if true, enable metaSendsEscape
     * @return the string to emit to xterm
     */
    private String xtermMetaSendsEscape(@SuppressWarnings("SameParameterValue") final boolean on) {
        if (on) {
            return "\033[?1036h\033[?1034l";
        }
        return "\033[?1036l";
    }

    /**
     * Create an xterm OSC sequence to change the window title.
     *
     * @param title the new title
     * @return the string to emit to xterm
     */
    private String getSetTitleString(final String title) {
        return "\033]2;" + title + "\007";
    }

    /**
     * Create the escape sequence(s) used to report the current working
     * directory.  xterm-compatible terminals use OSC 7.  On Windows, and in
     * WSL when hosted by Windows Terminal, emit the Windows Terminal /
     * ConEmu OSC 9 ; 9 extension as well.
     *
     * @param directory the new working directory
     * @return the string to emit to the terminal
     */
    private String getSetWorkingDirectoryString(final String directory) {
        StringBuilder sb = new StringBuilder();
        sb.append("\033]7;");
        sb.append(directoryToFileUri(directory));
        sb.append("\033\\");
        String windowsTerminalPath =
            getWindowsTerminalWorkingDirectoryPath(directory);
        if (windowsTerminalPath != null) {
            sb.append("\033]9;9;");
            sb.append(windowsTerminalPath);
            sb.append("\033\\");
        }
        return sb.toString();
    }

    /**
     * Determine the path to report through Windows Terminal's OSC 9 ; 9
     * extension, if this session needs it.
     *
     * @param directory the directory path
     * @return the path to emit, or null if OSC 9 ; 9 should be skipped
     */
    private String getWindowsTerminalWorkingDirectoryPath(
        final String directory
    ) {
        if (OsUtils.isWindows()) {
            return directoryToWindowsTerminalPath(directory);
        }
        if (isWindowsTerminalSession()) {
            return wslDirectoryToWindowsTerminalPath(directory);
        }
        return null;
    }

    /**
     * Convert a filesystem path into a file:// URI as expected by OSC 7.
     *
     * @param directory the directory path
     * @return the file:// URI
     */
    private static String directoryToFileUri(final String directory) {
        String path = directory.replace('\\', '/');
        if (!path.startsWith("/")) {
            // Windows-style absolute (C:/...) or relative paths.
            path = "/" + path;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("file://");
        sb.append(HOSTNAME);
        for (byte b: path.getBytes(StandardCharsets.UTF_8)) {
            int ch = b & 0xFF;
            if (((ch >= 'A') && (ch <= 'Z'))
                || ((ch >= 'a') && (ch <= 'z'))
                || ((ch >= '0') && (ch <= '9'))
                || (ch == '/') || (ch == '-') || (ch == '_')
                || (ch == '.') || (ch == '~') || (ch == ':')
            ) {
                sb.append((char) ch);
            } else {
                sb.append(String.format("%%%02X", ch));
            }
        }
        return sb.toString();
    }

    /**
     * Convert a filesystem path into the native Windows path format expected
     * by Windows Terminal's OSC 9 ; 9 extension.
     *
     * @param directory the directory path
     * @return the Windows path
     */
    private static String directoryToWindowsTerminalPath(
        final String directory
    ) {
        return directory.replace('/', '\\');
    }

    /**
     * Determine if this process is hosted by Windows Terminal.
     *
     * @return true if Windows Terminal's WT_SESSION variable is present
     */
    protected boolean isWindowsTerminalSession() {
        String wtSession = System.getenv("WT_SESSION");
        return (wtSession != null) && !wtSession.isEmpty();
    }

    /**
     * Determine if Windows-specific mouse parsing workarounds should be used.
     *
     * @return true only on Windows
     */
    boolean isWindowsForMouseParsing() {
        return OsUtils.isWindows();
    }

    /**
     * Convert a WSL/Linux path to the Windows path syntax expected by
     * Windows Terminal's OSC 9 ; 9 extension.
     *
     * @param directory the directory path
     * @return the Windows path, or null if conversion fails
     */
    protected String wslDirectoryToWindowsTerminalPath(
        final String directory
    ) {
        try {
            Process process = new ProcessBuilder("wslpath", "-w", directory)
                .redirectErrorStream(true)
                .start();
            byte[] output = process.getInputStream().readAllBytes();
            if (process.waitFor() == 0) {
                String path = new String(output, StandardCharsets.UTF_8)
                    .trim();
                if (!path.isEmpty()) {
                    return path;
                }
            }
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /**
     * Obtain the local hostname to use in OSC 7 file:// URIs.
     *
     * @return the hostname, or "localhost" if it cannot be determined
     */
    private static String getHostname() {
        String name = System.getenv("HOSTNAME");
        if ((name == null) || name.isEmpty()) {
            name = System.getenv("COMPUTERNAME");
        }
        if ((name == null) || name.isEmpty()) {
            try {
                name = java.net.InetAddress.getLocalHost().getHostName();
            } catch (java.net.UnknownHostException e) {
                name = null;
            }
        }
        if ((name == null) || name.isEmpty()) {
            name = "localhost";
        }
        return name;
    }

    /**
     * Set sixel output support flag.
     *
     * @param sixel if true, then images will be emitted as sixel
     */
    public void setHasSixel(final boolean sixel) {
        // Don't step on the screen refresh thread.
        synchronized (this) {
            this.sixel = sixel;
            sixelEncoder.clearPalette();
            sixelCache = null;
            clearPhysical();
        }
    }

    /**
     * Get the sixel shared palette option.
     *
     * @return true if all sixel output is using the same palette that is set
     * in one DCS sequence and used in later sequences
     */
    @SuppressWarnings("unused")
    public boolean hasSixelSharedPalette() {
        return sixelEncoder.hasSharedPalette();
    }

    /**
     * Set the sixel shared palette option.
     *
     * @param sharedPalette if true, then all sixel output will use the same
     *                      palette that is set in one DCS sequence and used in later sequences
     */
    public void setSixelSharedPalette(final boolean sharedPalette) {
        // Don't step on the screen refresh thread.
        synchronized (this) {
            sixelEncoder.setSharedPalette(sharedPalette);
            sixelCache = null;
            clearPhysical();
        }
    }

    /**
     * Get the number of colors in the sixel palette.
     *
     * @return the palette size
     */
    @SuppressWarnings("unused")
    public int getSixelPaletteSize() {
        return sixelEncoder.getPaletteSize();
    }

    /**
     * Set the number of colors in the sixel palette.
     *
     * @param paletteSize the new palette size
     */
    public void setSixelPaletteSize(final int paletteSize) {
        // Don't step on the screen refresh thread.
        synchronized (this) {
            sixelEncoder.setPaletteSize(paletteSize);
            sixelCache = null;
            clearPhysical();
        }
    }

    // ------------------------------------------------------------------------
    // Kitty graphics protocol output support ---------------------------------
    // ------------------------------------------------------------------------

    /**
     * Send the kitty graphics support query, unless disabled by the
     * casciian.ECMA48.kittyImages property.  Callers must hold outputLock.
     */
    private void queryKittyGraphics() {
        if (System.getProperty("casciian.ECMA48.kittyImages", "true")
            .equalsIgnoreCase("false")
        ) {
            return;
        }
        kittyGraphicsQuery = true;
        this.output.printf("%s", KittyImageEncoder.query());
    }

    /**
     * Handle an APC response from the terminal.
     *
     * @param apc the text between "ESC _" and ST
     */
    private void apcResponse(final String apc) {
        if (DEBUG_TO_STDERR) {
            System.err.println("apcResponse(): '" + apc + "'");
        }
        if (!apc.startsWith("G")) {
            return;
        }
        kittyGraphicsQuery = false;
        if (KittyImageEncoder.isQueryOk(apc)) {
            if (DEBUG_TO_STDERR) {
                System.err.println("  -- kitty graphics supported --");
            }
            kittyImagesDetected = true;
            // Redraw any image cells with the new protocol.
            clearPhysical();
        }
    }

    private boolean isKittyQueryResponsePrefix(final String candidate) {
        if (candidate.length() > 256) {
            return false;
        }
        if (KITTY_GRAPHICS_QUERY_PREFIX.startsWith(candidate)) {
            return true;
        }
        if (!candidate.startsWith(KITTY_GRAPHICS_QUERY_PREFIX)) {
            return false;
        }
        String rest = candidate.substring(KITTY_GRAPHICS_QUERY_PREFIX.length());
        int separator = rest.indexOf(';');
        String params = separator < 0 ? rest : rest.substring(0, separator);
        if (!params.isEmpty() && !params.matches(",p=[0-9]*")
            && !",p=".startsWith(params)) {
            return false;
        }
        if (separator < 0) {
            return true;
        }
        if (params.equals(",p=")) {
            return false;
        }
        String message = rest.substring(separator + 1);
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            if (c == 0x1B && i == message.length() - 1) {
                continue;
            }
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    /**
     * Treat an APC that does not match the outstanding kitty query as an
     * Alt-_ keypress and parse its buffered characters again as input.
     *
     * @param events list to append new input events to
     * @param buffered characters collected after the Alt-_ prefix
     */
    private void recoverIncompleteApc(final List<TInputEvent> events,
        final String buffered) {
        kittyGraphicsQuery = false;
        resetParser();
        events.add(new TKeypressEvent(backend, false, 0, '_',
            true, false, false));
        for (int i = 0; i < buffered.length(); i++) {
            processChar(events, buffered.charAt(i));
        }
    }

    /**
     * Read the kitty graphics options from System properties:
     * casciian.ECMA48.kittyImages, casciian.ECMA48.kittyImageFormat, and
     * casciian.ECMA48.kittyImageCompression.
     */
    private void reloadKittyImageOptions() {
        boolean allowed = !System.getProperty("casciian.ECMA48.kittyImages",
            "true").equalsIgnoreCase("false");
        KittyImageEncoder.Format format = KittyImageEncoder.Format.parse(
            System.getProperty("casciian.ECMA48.kittyImageFormat"),
            KittyImageEncoder.Format.RGB);
        boolean compress = !System.getProperty(
            "casciian.ECMA48.kittyImageCompression", "true")
            .equalsIgnoreCase("false");

        synchronized (this) {
            KittyImageManager old = kittyImageManager;
            boolean sameEncoder = (old != null)
                && (old.getEncoder().getFormat() == format)
                && (old.getEncoder().isCompressed() == compress);
            if ((allowed == kittyImagesAllowed) && sameEncoder) {
                return;
            }
            kittyImagesAllowed = allowed;
            if (!sameEncoder) {
                kittyImageManager = new KittyImageManager(
                    new KittyImageEncoder(format, compress),
                    KittyImageManager.DEFAULT_STORAGE_BUDGET);
            }
            if (old != null) {
                writeKittyReset(old);
            }
            clearPhysical();
        }
    }

    /**
     * Free every image a kitty manager has placed, writing directly to the
     * terminal.
     *
     * @param manager the manager whose images should be freed
     */
    private void writeKittyReset(final KittyImageManager manager) {
        String reset = manager.reset(width, height);
        if (reset.isEmpty()) {
            return;
        }
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.write(reset);
                writer.flush();
            }
        }
    }

    /**
     * Check whether images are currently emitted with the kitty graphics
     * protocol.  The iTerm2 and Casciian image protocols have priority, and
     * kitty has priority over sixel.
     *
     * @return true if the terminal supports kitty graphics and it is enabled
     */
    private boolean isKittyImagesActive() {
        return kittyImagesAllowed && kittyImagesDetected
            && (kittyImageManager != null)
            && (jexerImageOption == JexerImageOption.DISABLED)
            && !isITerm2ImagesActive();
    }

    /**
     * Get the kitty graphics protocol flag.
     *
     * @return true if this terminal is emitting images with the kitty
     * graphics protocol
     */
    public boolean hasKittyImages() {
        return isKittyImagesActive();
    }

    /**
     * Set the kitty graphics output flag.  Images are only emitted with the
     * kitty graphics protocol if the terminal also reported support for it.
     *
     * @param kittyImages if true, then images will be emitted with the
     *                    kitty graphics protocol when supported
     */
    public void setHasKittyImages(final boolean kittyImages) {
        // Don't step on the screen refresh thread.
        synchronized (this) {
            kittyImagesAllowed = kittyImages;
            if (!kittyImages && (kittyImageManager != null)) {
                writeKittyReset(kittyImageManager);
            }
            clearPhysical();
        }
    }

    /**
     * Whether the text cell under a kitty image should be painted with the
     * image cell's background color before placing the image.  Transparent
     * RGBA pixels show the text cell underneath, and iTerm2 does not clear
     * the cell background beneath kitty images.
     *
     * @return true if the background must be painted under kitty images
     */
    private boolean isKittyBackgroundPainted() {
        return isITerm2 || ((kittyImageManager != null)
            && (kittyImageManager.getEncoder().getFormat()
                == KittyImageEncoder.Format.RGBA));
    }

    /**
     * Place changed horizontal image runs with the kitty graphics protocol.
     * Remove obsolete shared placements before drawing replacements or text.
     * Unchanged runs and cached pixels are never retransmitted.
     *
     * @param sb StringBuilder to write escape sequences to
     * @param restoreClearedAttributes if true, the text pass assumes the
     * attributes left by clearAll(), so restore them if they were changed
     */
    private synchronized void flushKittyImages(final StringBuilder sb,
        final boolean restoreClearedAttributes) {

        final KittyImageManager manager = kittyImageManager;
        if (!manager.isSized(width, height)) {
            sb.append(manager.reset(width, height));
        }
        sb.append(manager.setCellSize(getTextWidth(), getTextHeight()));
        final boolean paintBackground = isKittyBackgroundPainted();
        boolean attributesChanged = false;

        record KittyRun(int x, int y, List<Cell> cells, boolean redraw) {
        }
        List<KittyRun> runs = new ArrayList<>();
        // Delete obsolete shared placements before drawing any replacement:
        // a split run must not erase a new overlapping placement later.
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width;) {
                if (!logical[x][y].isImage()) {
                    sb.append(manager.remove(x, y));
                    x++;
                    continue;
                }
                int start = x;
                List<Cell> cells = new ArrayList<>();
                boolean redraw = reallyCleared;
                while (x < width && logical[x][y].isImage()) {
                    Cell cell = logical[x][y];
                    cells.add(cell);
                    redraw |= !physical[x][y].isImage()
                        || (paintBackground && (attrToBackgroundColor(cell)
                        != attrToBackgroundColor(physical[x][y])));
                    x++;
                }
                boolean sameImage = manager.matchesPlacement(start, y, cells);
                if (!sameImage) {
                    for (int column = start; column < x; column++) {
                        sb.append(manager.remove(column, y));
                    }
                }
                runs.add(new KittyRun(start, y, cells, redraw || !sameImage));
            }
        }
        for (KittyRun run : runs) {
            for (int i = 0; i < run.cells().size(); i++) {
                Cell cell = run.cells().get(i);
                physical[run.x() + i][run.y()].setTo(cell);
                if (run.redraw() && paintBackground) {
                    sb.append("\033[0m");
                    sb.append(gotoXY(run.x() + i, run.y()));
                    sb.append(colorRGB(attrToBackgroundColor(cell), false));
                    sb.append(' ');
                    attributesChanged = true;
                }
            }
            if (run.redraw()) {
                sb.append(manager.show(run.x(), run.y(), run.cells(),
                    gotoXY(run.x(), run.y()), true));
            }
        }
        if (attributesChanged && restoreClearedAttributes) {
            sb.append("\033[0;37;40m");
        }
    }

    // ------------------------------------------------------------------------
    // End kitty graphics protocol output support -----------------------------
    // ------------------------------------------------------------------------

    // ------------------------------------------------------------------------
    // iTerm2 inline images protocol output support ---------------------------
    // ------------------------------------------------------------------------

    /**
     * Read the iTerm2 inline images options from System properties:
     * casciian.ECMA48.iterm2Images, casciian.ECMA48.iterm2ImageFormat, and
     * casciian.ECMA48.iterm2ImageEncoder.
     */
    private void reloadITerm2ImageOptions() {
        boolean allowed = !System.getProperty("casciian.ECMA48.iterm2Images",
            "true").trim().equalsIgnoreCase("false");
        boolean alpha = System.getProperty(
            "casciian.ECMA48.iterm2ImageFormat", "rgb").trim()
            .equalsIgnoreCase("rgba");
        ImageEncoder fileEncoder = resolveITerm2FileEncoder(System.getProperty(
            "casciian.ECMA48.iterm2ImageEncoder", "auto"), alpha);

        synchronized (this) {
            ITerm2ImageEncoder old = iterm2ImageEncoder;
            boolean kittyWasActive = isKittyImagesActive();
            boolean sameEncoder = (old != null)
                && (old.getFileEncoder() == fileEncoder)
                && (old.isAlpha() == (alpha && fileEncoder.supportsAlpha()));
            if (!allowed) {
                iterm2RenderedImages = new ImageSnapshot[0][0];
            }
            if ((allowed == iterm2ImagesAllowed) && sameEncoder) {
                return;
            }
            iterm2ImagesAllowed = allowed;
            if (!sameEncoder) {
                iterm2ImageEncoder = new ITerm2ImageEncoder(fileEncoder, alpha);
                iterm2Cache = null;
            }
            if (kittyWasActive && !isKittyImagesActive()) {
                writeKittyReset(kittyImageManager);
            }
            clearPhysical();
        }
    }

    /**
     * Select the image file encoder for the iTerm2 protocol.  A configured
     * name or MIME type wins; otherwise the registered encoder with the
     * highest priority is used, falling back to the built-in PNG encoder
     * if the registry is empty.
     *
     * @param name the configured encoder name, MIME type, or "auto"
     * @param alpha if true, prefer encoders that keep alpha
     * @return the encoder
     */
    private static ImageEncoder resolveITerm2FileEncoder(final String name,
        final boolean alpha) {

        ImageEncoderRegistry registry = ImageEncoderRegistry.getInstance();
        String key = (name == null) ? "" : name.trim();
        if (!key.isEmpty() && !key.equalsIgnoreCase("auto")) {
            ImageEncoder named = registry.findEncoder(key).orElse(null);
            if (named != null) {
                return named;
            }
        }
        return registry.getPreferredEncoder(alpha)
            .orElseGet(PngImageEncoder::new);
    }

    /**
     * Turn on the iTerm2 inline images protocol after XTVERSION identified
     * iTerm2.  Any kitty images already drawn are freed, and every image
     * cell is redrawn with the new protocol.
     */
    private void enableITerm2Images() {
        synchronized (this) {
            boolean kittyWasActive = isKittyImagesActive();
            iterm2ImagesDetected = true;
            if (!isITerm2ImagesActive()) {
                return;
            }
            if (DEBUG_TO_STDERR) {
                System.err.println("  -- iTerm2 inline images enabled --");
            }
            if (kittyWasActive) {
                writeKittyReset(kittyImageManager);
            }
            clearPhysical();
        }
    }

    /**
     * Check whether images are currently emitted with the iTerm2 inline
     * images protocol.  It has top priority when the terminal is iTerm2.
     *
     * @return true if the terminal is iTerm2 and the protocol is enabled
     */
    private boolean isITerm2ImagesActive() {
        return iterm2ImagesAllowed && iterm2ImagesDetected
            && (iterm2ImageEncoder != null);
    }

    /**
     * Get the iTerm2 inline images protocol flag.
     *
     * @return true if this terminal is emitting images with the iTerm2
     * inline images protocol
     */
    public boolean hasITerm2Images() {
        return isITerm2ImagesActive();
    }

    /**
     * Set the iTerm2 inline images output flag.  Images are only emitted
     * with the iTerm2 protocol if the terminal was also identified as
     * iTerm2.
     *
     * @param iterm2Images if true, then images will be emitted with the
     *                     iTerm2 inline images protocol when supported
     */
    public void setHasITerm2Images(final boolean iterm2Images) {
        // Don't step on the screen refresh thread.
        synchronized (this) {
            boolean kittyWasActive = isKittyImagesActive();
            iterm2ImagesAllowed = iterm2Images;
            if (!iterm2Images) {
                iterm2RenderedImages = new ImageSnapshot[0][0];
            }
            if (kittyWasActive && !isKittyImagesActive()) {
                writeKittyReset(kittyImageManager);
            }
            clearPhysical();
        }
    }

    /**
     * Whether the SGR background is set to the image cell's background
     * color before an iTerm2 image, so that transparent pixels show it.
     *
     * @return true if images are sent with alpha
     */
    private boolean isITerm2BackgroundPainted() {
        final ITerm2ImageEncoder encoder = iterm2ImageEncoder;
        return isITerm2ImagesActive() && (encoder != null) && encoder.isAlpha();
    }

    /**
     * Create an iTerm2 inline image string representing a row of several
     * cells containing bitmap data.
     *
     * @param x     column coordinate.  0 is the left-most column.
     * @param y     row coordinate.  0 is the top-most row.
     * @param cells the cells containing the bitmap data
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String toITerm2Image(final int x, final int y,
        final ArrayList<Cell> cells) {

        assert (cells != null);
        assert (!cells.isEmpty());
        assert (cells.getFirst().getImage() != null);

        final ITerm2ImageEncoder encoder = iterm2ImageEncoder;
        StringBuilder sb = new StringBuilder();
        sb.append(sortableGotoXY(x, y));

        // Capture the volatile cache reference once to avoid race
        // conditions where another thread may set it to null.
        final ImageCache cache = iterm2Cache;
        boolean saveInCache = true;
        for (Cell cell : cells) {
            if (cell.isInvertedImage()) {
                saveInCache = false;
                break;
            }
            // Compute the hashcode so that the cell image hash is available
            // for looking up in the image cache.
            //noinspection ResultOfMethodCallIgnored
            cell.hashCode();
        }
        if (saveInCache && (cache != null)) {
            String cachedResult = cache.get(cells);
            if (cachedResult != null) {
                return sb.append(cachedResult).toString();
            }
        }

        // iTerm2 stretches the image over the cells itself, so the tiles
        // are joined without rescaling (which would also discard alpha).
        String image = encoder.transmitAndPlace(
            cellsToImage(cells, false, encoder.isAlpha()), cells.size(), 1);
        if (image == null) {
            // No valid image file could be made: leave the cells blank
            // rather than send a broken image, and do not cache that.
            return sb.append(normal()).repeat(' ', cells.size()).toString();
        }
        if (saveInCache && (cache != null)) {
            cache.put(cells, image);
        }
        return sb.append(image).toString();
    }

    // ------------------------------------------------------------------------
    // End iTerm2 inline images protocol output support -----------------------
    // ------------------------------------------------------------------------

    /**
     * Start a sixel string for display one row's worth of bitmap data.
     *
     * @param x column coordinate.  0 is the left-most column.
     * @param y row coordinate.  0 is the top-most row.
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String startSixel(final int x, final int y) {

        StringBuilder sb = new StringBuilder();

        assert sixel;

        // Place the cursor.
        sb.append(sortableGotoXY(x, y));

        // DCS
        sb.append("\033Pq");

        // We might need to emit the palette.
        sixelEncoder.emitPalette(sb);

        return sb.toString();
    }

    /**
     * End a sixel string for display one row's worth of bitmap data.
     *
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String endSixel() {
        assert sixel;

        // ST
        return "\033\\";
    }

    /**
     * Create a sixel string representing a row of several cells containing
     * bitmap data.
     *
     * @param x     column coordinate.  0 is the left-most column.
     * @param y     row coordinate.  0 is the top-most row.
     * @param cells the cells containing the bitmap data
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String toSixel(final int x, final int y,
                           final ArrayList<Cell> cells) {

        StringBuilder sb = new StringBuilder();

        assert (cells != null);
        assert (!cells.isEmpty());
        assert (cells.getFirst().getImage() != null);

        if (!sixel) {
            sb.append(normal());
            sb.append(gotoXY(x, y));
            sb.repeat(' ', cells.size());
            return sb.toString();
        }

        if ((y == height - 1) && (!sixelCursorOnRight || isGenuineXTerm)) {
            if (sixelEncoder instanceof HQSixelEncoder) {
                // HQ can emit images with transparency.  We can use that
                // along with DECSDM to get up to 1000 pixel width images on
                // the bottom row. We use this trick only with terminals that
                // do not support 8452 mode and the actual XTerm because it
                // always scrolls off the bottom line no matter what.
                emitSixelOnBottomRow(x, y, cells, sb);
                return sb.toString();
            } else {
                // We are on the bottom row.  If scrolling mode is enabled
                // (default), then VT320/xterm will scroll the entire screen if
                // we draw any pixels here.  Do not draw the image, bail out
                // instead.
                sb.append(normal());
                sb.append(gotoXY(x, y));
                sb.repeat(' ', cells.size());
                return sb.toString();
            }
        }

        boolean saveInCache = true;
        // Capture the volatile cache reference once to avoid race conditions
        // where another thread may set it to null between accesses.
        final ImageCache cache = sixelCache;
        if (sixelFastAndDirty) {
            saveInCache = false;
        } else {
            // Save and get rows to/from the cache that do NOT have inverted
            // cells.
            for (Cell cell : cells) {
                if (cell.isInvertedImage()) {
                    saveInCache = false;
                    break;
                }
                // Compute the hashcode so that the cell image hash is
                // available for looking up in the image cache.
                //noinspection ResultOfMethodCallIgnored
                cell.hashCode();
            }

            if (saveInCache && cache != null) {
                String cachedResult = cache.get(cells);
                if (cachedResult != null) {
                    // System.err.println("CACHE HIT");
                    sb.append(startSixel(x, y));
                    sb.append(cachedResult);
                    sb.append(endSixel());
                    return sb.toString();
                }
                // System.err.println("CACHE MISS");
            }
        }

        // If the final image would be larger than 1000 pixels wide, break it
        // up into smaller images, but at least 8 cells wide.  Or if we are
        // using the HQ encoder and will have more than some multiple of the
        // palette size in total pixels.
        int maxChunkLength = 1000;
        if ((sixelEncoder instanceof HQSixelEncoder)
            && (sixelEncoder.getPaletteSize() > 64)
        ) {
            //noinspection MathClampMigration
            maxChunkLength = Math.max(8 * getTextWidth(),
                Math.min(maxChunkLength,
                    sixelEncoder.getPaletteSize() * 10 / getTextHeight()));
        }
        if (cells.size() * getTextWidth() > maxChunkLength) {
            StringBuilder chunkSb = new StringBuilder();
            int chunkStart = 0;
            int chunkSize = maxChunkLength / getTextWidth();
            int remaining = cells.size();
            int chunkX = x;
            ArrayList<Cell> chunk;
            while (remaining > 0) {
                chunk = new ArrayList<>(cells.subList(chunkStart,
                    chunkStart + Math.min(chunkSize, remaining)));
                chunkSb.append(toSixel(chunkX, y, chunk));
                chunkStart += chunkSize;
                remaining -= chunkSize;
                chunkX += chunkSize;
            }
            return chunkSb.toString();
        }

        ImageRGB image = cellsToImage(cells);
        String sixel = sixelEncoder.toSixel(image);

        if (saveInCache && cache != null) {
            // This row is OK to save into the cache.
            cache.put(cells, sixel);
        }

        return (startSixel(x, y) + sixel + endSixel());
    }

    /**
     * Create a sixel string representing a row of several cells containing
     * bitmap data on the bottom.  This technique may not work on all
     * terminals, and is limited to 1000 pixels from the left edge.
     *
     * @param x     column coordinate.  0 is the left-most column.
     * @param y     row coordinate.  0 is the top-most row.
     * @param cells the cells containing the bitmap data
     * @param sb    the StringBuilder to write to
     */
    private void emitSixelOnBottomRow(final int x, final int y,
                                      final ArrayList<Cell> cells, final StringBuilder sb) {

        int cellWidth = getTextWidth();
        int cellHeight = getTextHeight();
        int pixelX = x * cellWidth;
        int pixelY = y * cellHeight;
        int maxPixelX = pixelX + (cells.size() * cellWidth);
        int maxPixelY = pixelY + cellHeight;
        if ((maxPixelX > 1000) || (maxPixelY > 1000)) {
            // There is no point, xterm will not display this image.
            sb.append(normal());
            sb.append(gotoXY(x, y));
            sb.repeat(' ', cells.size());
            return;
        }

        // The final image will be 1000 x 1000 or less.
        ImageRGB cellsImage = cellsToImage(cells);
        ImageRGB fullImage = cellsImage.resizeCanvas(
            Math.min(maxPixelX, cellsImage.getWidth()),
            Math.min(maxPixelY, cellsImage.getHeight()),
            0x000000);

        // HQSixelEncoder.toSixel() can accept allowTransparent.
        String sixel = ((HQSixelEncoder) sixelEncoder).toSixel(fullImage, false);
        sb.append("\033[?80h\033P0;1;0q");
        sb.append(sixel);
        // System.err.println("SIXEL: " + sixel);
        sb.append("\033\\\033[?80l");
    }

    /**
     * Get the sixel support flag.
     *
     * @return true if this terminal is emitting sixel
     */
    @SuppressWarnings("unused")
    public boolean hasSixel() {
        return sixel;
    }

    /**
     * Convert a horizontal range of cell's image data into a single
     * continuous image, rescaled and anti-aliased to match the current text
     * cell size.
     *
     * @param cells the cells containing image data
     * @return the image resized to the current text cell size
     */
    private ImageRGB cellsToImage(final List<Cell> cells) {
        return cellsToImage(cells, true);
    }

    /**
     * Convert a horizontal range of cell's image data into a single
     * continuous image.
     *
     * @param cells the cells containing image data
     * @param scaleToCells if true, rescale the image to the current text
     *                     cell size; the rescale discards alpha
     * @return the joined image
     */
    private ImageRGB cellsToImage(final List<Cell> cells,
        final boolean scaleToCells) {
        return cellsToImage(cells, scaleToCells, false);
    }

    /**
     * Convert a horizontal range of cell images into one image, optionally
     * compositing each tile against its own cell background.
     *
     * @param cells the cells containing image data
     * @param scaleToCells if true, rescale to the current text cell size
     * @param compositeBackground if true, composite transparent pixels over
     *                            each cell's background color
     * @return the joined image
     */
    private ImageRGB cellsToImage(final List<Cell> cells,
        final boolean scaleToCells, final boolean compositeBackground) {

        ImageRGB firstImage = cells.getFirst().getImage();
        int tileWidth = firstImage.getWidth();
        int tileHeight = firstImage.getHeight();

        // Piece cells.get(x).getImage() pieces together into one larger
        // image for final rendering.
        int totalWidth = 0;
        int fullWidth = cells.size() * tileWidth;
        for (Cell cell : cells) {
            totalWidth += cell.getImage().getWidth();
        }

        ImageRGB image = new ArrayImageRGB(fullWidth, tileHeight);

        int[] rgbArray;
        for (int i = 0; i < cells.size() - 1; i++) {

            try {
                rgbArray = cells.get(i).getImage().getRGB(0, 0,
                    tileWidth, tileHeight, null, 0, tileWidth);
            } catch (Exception e) {
                throw new RuntimeException("image " + tileWidth + "x" +
                    tileHeight +
                    " tile " + tileWidth + "x" +
                    tileHeight +
                    " cells.get(i).getImage() " +
                    cells.get(i).getImage() +
                    " i " + i +
                    " fullWidth " + fullWidth +
                    " fullHeight " + tileHeight, e);
            }
            image.setRGB(i * tileWidth, 0, tileWidth, tileHeight,
                rgbArray, 0, tileWidth);
        }
        totalWidth -= ((cells.size() - 1) * tileWidth);
        try {
            rgbArray = cells.getLast().getImage().getRGB(0, 0,
                totalWidth, tileHeight, null, 0, totalWidth);
        } catch (Exception e) {
            // TODO: Both of these setRGB cases are failing sometimes in
            // the multihead case.  Figure it out.
            return image;
                /*
                throw new RuntimeException("image " + tileWidth + "x" +
                    tileHeight + " cells.get(cells.size() - 1).getImage() " +
                    cells.get(cells.size() - 1).getImage(), e);
                 */
        }

        try {
            image.setRGB((cells.size() - 1) * tileWidth, 0, totalWidth,
                tileHeight, rgbArray, 0, totalWidth);
        } catch (Exception e) {
            // TODO: Both of these setRGB cases are failing sometimes in the
            // multihead case.  Figure it out.
            return image;
        }

        // Fill remaining area with background color if the last cell is narrower
        if (totalWidth < tileWidth) {
            int startX = (cells.size() - 1) * tileWidth + totalWidth;
            int remainingWidth = tileWidth - totalWidth;
            image.fillRect(startX, 0, remainingWidth, tileHeight, MYBLACK);
        }

        if (compositeBackground) {
            for (int i = 0; i < cells.size(); i++) {
                int[] pixels = image.getRGB(i * tileWidth, 0, tileWidth,
                    tileHeight, null, 0, tileWidth);
                int background = attrToBackgroundColor(cells.get(i));
                for (int pixel = 0; pixel < pixels.length; pixel++) {
                    pixels[pixel] = compositePixel(pixels[pixel], background);
                }
                image.setRGB(i * tileWidth, 0, tileWidth, tileHeight, pixels,
                    0, tileWidth);
            }
        }

        if (scaleToCells
            && ((image.getWidth() != cells.size() * getTextWidth())
                || (image.getHeight() != getTextHeight()))
        ) {
            image = image.scale(cells.size() * getTextWidth(), getTextHeight());
        }

        return image;
    }

    /**
     * Composite an ARGB pixel over an opaque RGB background.
     *
     * @param pixel the ARGB pixel
     * @param background the background RGB color
     * @return the opaque composited pixel
     */
    private static int compositePixel(final int pixel,
        final int background) {

        int alpha = pixel >>> 24;
        if (alpha == 255) {
            return pixel;
        }
        int inverseAlpha = 255 - alpha;
        int red = ((((pixel >>> 16) & 0xFF) * alpha)
            + (((background >>> 16) & 0xFF) * inverseAlpha) + 127) / 255;
        int green = ((((pixel >>> 8) & 0xFF) * alpha)
            + (((background >>> 8) & 0xFF) * inverseAlpha) + 127) / 255;
        int blue = (((pixel & 0xFF) * alpha)
            + ((background & 0xFF) * inverseAlpha) + 127) / 255;
        return 0xFF000000 | (red << 16) | (green << 8) | blue;
    }

    // ------------------------------------------------------------------------
    // End sixel output support -----------------------------------------------
    // ------------------------------------------------------------------------

    // ------------------------------------------------------------------------
    // Casciian image output support ---------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Create a Casciian images string representing a row of several cells
     * containing bitmap data.
     *
     * @param x     column coordinate.  0 is the left-most column.
     * @param y     row coordinate.  0 is the top-most row.
     * @param cells the cells containing the bitmap data
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String toJexerImage(final int x, final int y,
                                final ArrayList<Cell> cells) {

        StringBuilder sb = new StringBuilder();

        assert (cells != null);
        assert (!cells.isEmpty());
        assert (cells.getFirst().getImage() != null);

        if (jexerImageOption == JexerImageOption.DISABLED) {
            sb.append(normal());
            sb.append(sortableGotoXY(x, y));
            sb.repeat(' ', cells.size());
            return sb.toString();
        }

        // Save and get rows to/from the cache that do NOT have inverted
        // cells.
        // Capture the volatile cache reference once to avoid race conditions
        // where another thread may set it to null between accesses.
        final ImageCache cache = jexerCache;
        boolean saveInCache = true;
        for (Cell cell : cells) {
            if (cell.isInvertedImage()) {
                saveInCache = false;
                break;
            }
            // Compute the hashcode so that the cell image hash is available
            // for looking up in the image cache.
            //noinspection ResultOfMethodCallIgnored
            cell.hashCode();
        }
        if (saveInCache && cache != null) {
            String cachedResult = cache.get(cells);
            if (cachedResult != null) {
                sb.append(sortableGotoXY(x, y));
                sb.append(cachedResult);
                return sb.toString();
            }
            // System.err.println("CACHE MISS");
        }

        ImageRGB image = cellsToImage(cells);
        int fullHeight = image.getHeight();

        if (jexerImageOption == JexerImageOption.RGB) {

            // RGB
            sb.append(String.format("\033]445;0;%d;%d;0;", image.getWidth(),
                Math.min(image.getHeight(), fullHeight)));

            byte[] bytes = new byte[image.getWidth() * image.getHeight() * 3];
            int stride = image.getWidth();
            for (int px = 0; px < stride; px++) {
                for (int py = 0; py < image.getHeight(); py++) {
                    int rgb = image.getRGB(px, py);
                    bytes[(py * stride * 3) + (px * 3)] = (byte) ((rgb >>> 16) & 0xFF);
                    bytes[(py * stride * 3) + (px * 3) + 1] = (byte) ((rgb >>> 8) & 0xFF);
                    bytes[(py * stride * 3) + (px * 3) + 2] = (byte) (rgb & 0xFF);
                }
            }
            sb.append(StringUtils.toBase64(bytes));
            sb.append("\007");
        }

        if (saveInCache && cache != null) {
            // This row is OK to save into the cache.
            cache.put(cells, sb.toString());
        }

        return (gotoXY(x, y) + sb);
    }

    // ------------------------------------------------------------------------
    // End Casciian image output support -----------------------------------------
    // ------------------------------------------------------------------------

    // ------------------------------------------------------------------------
    // Pseudo image (Unicode half-block) output support -----------------------
    // ------------------------------------------------------------------------

    /**
     * Converts a list of {@code Cell} objects into a pseudo image representation
     * using ANSI escape codes for color and formatting. The resulting pseudo image
     * will be positioned at the specified coordinates.
     *
     * @param x the x-coordinate where the pseudo image will be rendered
     * @param y the y-coordinate where the pseudo image will be rendered
     * @param cells the list of {@code Cell} objects representing the image data; should not be null or empty
     * @return a {@code String} containing the ANSI escape codes and textual representation of the pseudo image
     */
    private String toPseudoImage(final int x, final int y,
                                 final ArrayList<Cell> cells) {

        StringBuilder sb = new StringBuilder();

        assert (cells != null);
        assert (!cells.isEmpty());
        assert (cells.getFirst().getImage() != null);

        // Check cache first.
        final ImageCache cache = unicodeGlyphCache;
        boolean saveInCache = true;
        for (Cell cell : cells) {
            if (cell.isInvertedImage()) {
                saveInCache = false;
                break;
            }
            // Compute the hashcode so that the cell image hash is available
            // for looking up in the image cache.
            //noinspection ResultOfMethodCallIgnored
            cell.hashCode();
        }
        if (saveInCache && cache != null) {
            String cachedResult = cache.get(cells);
            if (cachedResult != null) {
                sb.append(gotoXY(x, y));
                sb.append(cachedResult);
                return sb.toString();
            }
        }

        StringBuilder result = new StringBuilder();
        for (Cell cell : cells) {
            UnicodeGlyphImage glyphImage =
                new UnicodeGlyphImage(cell);
            Cell c = glyphImage.toHalfBlockGlyph();

            int foreColor = c.getForeColorRGB();
            int backColor = c.getBackColorRGB();
            result.append("\033[38;2;%d;%d;%d;48;2;%d;%d;%dm%c".formatted(
                (foreColor >>> 16) & 0xFF,
                (foreColor >>> 8) & 0xFF,
                foreColor & 0xFF,
                (backColor >>> 16) & 0xFF,
                (backColor >>> 8) & 0xFF,
                backColor & 0xFF,
                c.getChar()));
        }

        if (saveInCache && cache != null) {
            cache.put(cells, result.toString());
        }

        sb.append(gotoXY(x, y));
        sb.append(result);
        return sb.toString();
    }

    // ------------------------------------------------------------------------
    // End pseudo image output support ----------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Setup system colors to match CGA color palette.
     */
    private static void setCGAColors() {
        MYBLACK = 0x000000;
        MYRED = 0xaa0000;
        MYGREEN = 0x00aa00;
        MYYELLOW = 0xaa5500;
        MYBLUE = 0x0000aa;
        MYMAGENTA = 0xaa00aa;
        MYCYAN = 0x00aaaa;
        MYWHITE = 0xaaaaaa;
        MYBRIGHT_BLACK = 0x555555;
        MYBRIGHT_RED = 0xff5555;
        MYBRIGHT_GREEN = 0x55ff55;
        MYBRIGHT_YELLOW = 0xffff55;
        MYBRIGHT_BLUE = 0x5555ff;
        MYBRIGHT_MAGENTA = 0xff55ff;
        MYBRIGHT_CYAN = 0x55ffff;
        MYBRIGHT_WHITE = 0xffffff;
        DEFAULT_FORECOLOR = MYWHITE;
        DEFAULT_BACKCOLOR = MYBLACK;
    }

    /**
     * Setup ECMA48 colors to match those provided in system properties.
     */
    private void setCustomSystemColors() {
        String previousCommand = buildSendPaletteCommand();
        int previousForeColor = DEFAULT_FORECOLOR;
        int previousBackColor = DEFAULT_BACKCOLOR;

        MYBLACK = getCustomColor("casciian.ECMA48.color0", MYBLACK);
        MYRED = getCustomColor("casciian.ECMA48.color1", MYRED);
        MYGREEN = getCustomColor("casciian.ECMA48.color2", MYGREEN);
        MYYELLOW = getCustomColor("casciian.ECMA48.color3", MYYELLOW);
        MYBLUE = getCustomColor("casciian.ECMA48.color4", MYBLUE);
        MYMAGENTA = getCustomColor("casciian.ECMA48.color5", MYMAGENTA);
        MYCYAN = getCustomColor("casciian.ECMA48.color6", MYCYAN);
        MYWHITE = getCustomColor("casciian.ECMA48.color7", MYWHITE);
        MYBRIGHT_BLACK = getCustomColor("casciian.ECMA48.color8", MYBRIGHT_BLACK);
        MYBRIGHT_RED = getCustomColor("casciian.ECMA48.color9", MYBRIGHT_RED);
        MYBRIGHT_GREEN = getCustomColor("casciian.ECMA48.color10", MYBRIGHT_GREEN);
        MYBRIGHT_YELLOW = getCustomColor("casciian.ECMA48.color11", MYBRIGHT_YELLOW);
        MYBRIGHT_BLUE = getCustomColor("casciian.ECMA48.color12", MYBRIGHT_BLUE);
        MYBRIGHT_MAGENTA = getCustomColor("casciian.ECMA48.color13", MYBRIGHT_MAGENTA);
        MYBRIGHT_CYAN = getCustomColor("casciian.ECMA48.color14", MYBRIGHT_CYAN);
        MYBRIGHT_WHITE = getCustomColor("casciian.ECMA48.color15", MYBRIGHT_WHITE);

        DEFAULT_FORECOLOR = getCustomColor("casciian.ECMA48.color39",
            DEFAULT_FORECOLOR);
        DEFAULT_BACKCOLOR = getCustomColor("casciian.ECMA48.color49",
            DEFAULT_BACKCOLOR);

        boolean paletteChanged = !previousCommand.equals(buildSendPaletteCommand());
        if (paletteChanged || previousForeColor != DEFAULT_FORECOLOR
            || previousBackColor != DEFAULT_BACKCOLOR) {
            iterm2Cache = null;
            clearPhysical();
            reallyCleared = true;
        }
        if (paletteChanged) {
            sendPalette();
        }
    }

    /**
     * Setup one system color to match the RGB value provided in system
     * properties.
     *
     * @param key          the system property key
     * @param defaultColor the default color to return if key is not set, or
     *                     incorrect
     * @return a color from the RGB string, or defaultColor
     */
    private int getCustomColor(final String key, final int defaultColor) {

        String rgb = System.getProperty(key);
        if (rgb == null) {
            return defaultColor;
        }
        if (rgb.startsWith("#")) {
            rgb = rgb.substring(1);
        }
        try {
            return Integer.parseInt(rgb, 16);
        } catch (NumberFormatException e) {
            return defaultColor;
        }
    }

    /**
     * Convert a CellAttributes foreground color to an RGB color.
     *
     * @param attr the text attributes
     * @return the RGB color
     */
    public static int attrToForegroundColor(final CellAttributes attr) {
        if (attr.isDefaultColor(true)) {
            return getDefaultForeColorRGB();
        }

        int rgb = attr.getForeColorRGB();
        if (rgb >= 0) {
            return rgb;
        }

        int paletteIndex = attr.getForeColorPalette();
        if (paletteIndex >= 0) {
            return Palette256.toRgb(paletteIndex);
        }

        Color foreColor = attr.getForeColor();
        // A bright color (Color.BRIGHT_*) selects the high-intensity palette
        // entry.  The bold attribute does so only when treatBoldAsBright is
        // enabled (see CellAttributes.isBoldAsBright()).
        if (foreColor.isBright() || attr.isBoldAsBright()) {
            return switch (foreColor.getValue() & 0x07) {
                case 0 -> MYBRIGHT_BLACK;  // Color.BLACK
                case 1 -> MYBRIGHT_RED;    // Color.RED
                case 2 -> MYBRIGHT_GREEN;  // Color.GREEN
                case 3 -> MYBRIGHT_YELLOW; // Color.YELLOW
                case 4 -> MYBRIGHT_BLUE;   // Color.BLUE
                case 5 -> MYBRIGHT_MAGENTA;// Color.MAGENTA
                case 6 -> MYBRIGHT_CYAN;   // Color.CYAN
                case 7 -> MYBRIGHT_WHITE;  // Color.WHITE
                default -> throw new IllegalArgumentException("Invalid color: " + foreColor.getValue());
            };
        }
        return switch (foreColor.getValue()) {
            case 0 -> MYBLACK;   // Color.BLACK
            case 1 -> MYRED;     // Color.RED
            case 2 -> MYGREEN;   // Color.GREEN
            case 3 -> MYYELLOW;  // Color.YELLOW
            case 4 -> MYBLUE;    // Color.BLUE
            case 5 -> MYMAGENTA; // Color.MAGENTA
            case 6 -> MYCYAN;    // Color.CYAN
            case 7 -> MYWHITE;   // Color.WHITE
            default -> throw new IllegalArgumentException("Invalid color: " + foreColor.getValue());
        };
    }

    /**
     * Convert a CellAttributes background color to an RGB color.
     *
     * @param attr the text attributes
     * @return the RGB color
     */
    public static int attrToBackgroundColor(final CellAttributes attr) {
        if (attr.isDefaultColor(false)) {
            return getDefaultBackColorRGB();
        }

        int rgb = attr.getBackColorRGB();
        if (rgb >= 0) {
            return rgb;
        }

        int paletteIndex = attr.getBackColorPalette();
        if (paletteIndex >= 0) {
            return Palette256.toRgb(paletteIndex);
        }

        Color backColor = attr.getBackColor();
        // A bright background color (Color.BRIGHT_*) selects the
        // high-intensity palette entry.
        if (backColor.isBright()) {
            return switch (backColor.getValue() & 0x07) {
                case 0 -> MYBRIGHT_BLACK;  // Color.BLACK
                case 1 -> MYBRIGHT_RED;    // Color.RED
                case 2 -> MYBRIGHT_GREEN;  // Color.GREEN
                case 3 -> MYBRIGHT_YELLOW; // Color.YELLOW
                case 4 -> MYBRIGHT_BLUE;   // Color.BLUE
                case 5 -> MYBRIGHT_MAGENTA;// Color.MAGENTA
                case 6 -> MYBRIGHT_CYAN;   // Color.CYAN
                case 7 -> MYBRIGHT_WHITE;  // Color.WHITE
                default -> throw new IllegalArgumentException("Invalid color: " + backColor.getValue());
            };
        }
        return switch (backColor.getValue()) {
            case 0 -> MYBLACK;   // Color.BLACK
            case 1 -> MYRED;     // Color.RED
            case 2 -> MYGREEN;   // Color.GREEN
            case 3 -> MYYELLOW;  // Color.YELLOW
            case 4 -> MYBLUE;    // Color.BLUE
            case 5 -> MYMAGENTA; // Color.MAGENTA
            case 6 -> MYCYAN;    // Color.CYAN
            case 7 -> MYWHITE;   // Color.WHITE
            default -> throw new IllegalArgumentException("Invalid color: " + backColor.getValue());
        };
    }

    /**
     * Retrieve the default foreground color.
     *
     * @return the RGB color
     */
    public static int getDefaultForeColorRGB() {
        return DEFAULT_FORECOLOR;
    }

    /**
     * Retrieve the default background color.
     *
     * @return the RGB color
     */
    public static int getDefaultBackColorRGB() {
        return DEFAULT_BACKCOLOR;
    }

    /**
     * Create a T.416 RGB parameter sequence for a single color change.
     *
     * @param colorRGB   a 24-bit RGB value for foreground color
     * @param foreground if true, this is a foreground color
     * @return the string to emit to an ANSI / ECMA-style terminal,
     * e.g. "\033[42m"
     */
    private String colorRGB(final int colorRGB, final boolean foreground) {

        int colorRed = (colorRGB >>> 16) & 0xFF;
        int colorGreen = (colorRGB >>> 8) & 0xFF;
        int colorBlue = colorRGB & 0xFF;

        StringBuilder sb = new StringBuilder();
        if (foreground) {
            sb.append("\033[38;2;");
        } else {
            sb.append("\033[48;2;");
        }
        sb.append(String.format("%d;%d;%dm", colorRed, colorGreen, colorBlue));
        return sb.toString();
    }

    /**
     * Create a SGR indexed-color (256-color palette) parameter sequence for a
     * single color change.
     *
     * @param index      a 256-color palette index (0-255)
     * @param foreground if true, this is a foreground color
     * @return the string to emit to an ANSI / ECMA-style terminal,
     * e.g. "\033[38;5;Nm"
     */
    private String colorPalette(final int index, final boolean foreground) {
        if (foreground) {
            return String.format("\033[38;5;%dm", index & 0xFF);
        }
        return String.format("\033[48;5;%dm", index & 0xFF);
    }

    /**
     * Get the palette color for a Color constant.
     *
     * @param color the Color constant
     * @param bold  if true, return the bold/bright variant
     * @return the RGB palette color value
     */
    private static int getPaletteColor(final Color color, final boolean bold) {
        return (bold || color.isBright()) ? switch (color.getValue() & 0x07) {
            case 0 -> MYBRIGHT_BLACK;
            case 1 -> MYBRIGHT_RED;
            case 2 -> MYBRIGHT_GREEN;
            case 3 -> MYBRIGHT_YELLOW;
            case 4 -> MYBRIGHT_BLUE;
            case 5 -> MYBRIGHT_MAGENTA;
            case 6 -> MYBRIGHT_CYAN;
            case 7 -> MYBRIGHT_WHITE;
            default -> MYBRIGHT_WHITE;
        } : switch (color.getValue()) {
            case 0 -> MYBLACK;
            case 1 -> MYRED;
            case 2 -> MYGREEN;
            case 3 -> MYYELLOW;
            case 4 -> MYBLUE;
            case 5 -> MYMAGENTA;
            case 6 -> MYCYAN;
            case 7 -> MYWHITE;
            default -> MYWHITE;
        };
    }

    /**
     * Create a T.416 RGB parameter sequence for a palette color,
     * unconditionally, regardless of the {@code casciian.ECMA48.rgbColor}
     * system property.  Shared by {@link #rgbColor} (which applies that
     * property's gate) and by callers that must force an exact RGB value
     * regardless of the property, such as bold-pinning in the render loop.
     *
     * @param bold       if true, use the bright palette variant
     * @param color      one of the Color.WHITE, Color.BLUE, etc. constants
     * @param foreground if true, this is a foreground color
     * @return the string to emit to an ANSI/ECMA-style terminal,
     * e.g. "\033[38;2;RR;GG;BBm"
     */
    private String forcedRgbColor(final boolean bold, final Color color,
                            final boolean foreground) {
        return colorRGB(getPaletteColor(color, bold), foreground);
    }

    /**
     * Create a SGR indexed-color (256-color palette) parameter sequence for a
     * palette color, unconditionally, regardless of the
     * {@code casciian.ECMA48.paletteColor} system property.  The terminal-
     * neutral xterm color cube entry closest to the named color is used, so
     * the exact color is pinned even on terminals whose 16-color palette is
     * remapped or low-contrast.
     *
     * @param bold       if true, use the bright palette variant
     * @param color      one of the Color.WHITE, Color.BLUE, etc. constants
     * @param foreground if true, this is a foreground color
     * @return the string to emit to an ANSI/ECMA-style terminal,
     * e.g. "\033[38;5;Nm"
     */
    @SuppressWarnings("SameParameterValue")
    private String forcedPaletteColor(final boolean bold, final Color color,
                                      final boolean foreground) {
        return colorPalette(Palette256.fromRgb(getPaletteColor(color, bold)), foreground);
    }

    /**
     * Create a SGR indexed-color (256-color palette) parameter sequence for a
     * single color change, but only when the
     * {@code casciian.ECMA48.paletteColor} system property is enabled.  This
     * mirrors {@link #rgbColor(boolean, Color, boolean)}: the terminal-neutral
     * xterm color cube entry closest to the named color is emitted so that
     * terminals with a low-contrast or remapped 16-color palette still render
     * a well-defined color.
     *
     * @param bold       if true, use the bright palette variant
     * @param color      one of the Color.WHITE, Color.BLUE, etc. constants
     * @param foreground if true, this is a foreground color
     * @return the string to emit to an ANSI/ECMA-style terminal,
     * e.g. "\033[38;5;Nm", or "" if palette color mode is disabled
     */
    private String paletteColor(final boolean bold, final Color color,
                                final boolean foreground) {
        if (!SystemProperties.isPaletteColor()
            || SystemProperties.isRgbColor()
        ) {
            // RGB color takes precedence over the 256-color palette; do not
            // emit an indexed-color sequence that would override it.
            return "";
        }
        if (bold) {
            // Bold implies foreground only
            return colorPalette(Palette256.fromRgb(getPaletteColor(color, true)), true);
        }
        return colorPalette(Palette256.fromRgb(getPaletteColor(color, false)), foreground);
    }

    /**
     * Create a T.416 RGB parameter sequence for a single color change.
     *
     * @param bold       if true, set bold
     * @param color      one of the Color.WHITE, Color.BLUE, etc. constants
     * @param foreground if true, this is a foreground color
     * @return the string to emit to an xterm terminal with RGB support,
     * e.g. "\033[38;2;RR;GG;BBm"
     */
    private String rgbColor(final boolean bold, final Color color,
                            final boolean foreground) {
        if (!SystemProperties.isRgbColor()) {
            return "";
        }
        if (bold) {
            // Bold implies foreground only
            return forcedRgbColor(true, color, true);
        }
        return forcedRgbColor(false, color, foreground);
    }

    /**
     * Create a T.416 RGB parameter sequence for both foreground and
     * background color change.
     *
     * @param bold      if true, set bold
     * @param foreColor one of the Color.WHITE, Color.BLUE, etc. constants
     * @param backColor one of the Color.WHITE, Color.BLUE, etc. constants
     * @return the string to emit to an xterm terminal with RGB support,
     * e.g. "\033[38;2;RR;GG;BB;48;2;RR;GG;BBm"
     */
    private String rgbColor(final boolean bold, final Color foreColor,
                            final Color backColor) {
        if (!SystemProperties.isRgbColor()) {
            return "";
        }

        return rgbColor(bold, foreColor, true) +
            rgbColor(false, backColor, false);
    }

    /**
     * Create a SGR parameter sequence for a single color change.
     *
     * @param color      one of the Color.WHITE, Color.BLUE, etc. constants
     * @param foreground if true, this is a foreground color
     * @param header     if true, make the full header, otherwise just emit the
     *                   color parameter e.g. "42;"
     * @return the string to emit to an ANSI / ECMA-style terminal,
     * e.g. "\033[42m"
     */
    @SuppressWarnings("SameParameterValue")
    private String color(final Color color, final boolean foreground,
                         final boolean header) {

        return color(color, foreground, header, false);
    }

    /**
     * Create a SGR parameter sequence for a single color change.
     *
     * @param color      one of the Color.WHITE, Color.BLUE, etc. constants
     * @param foreground if true, this is a foreground color
     * @param header     if true, make the full header, otherwise just emit the
     *                   color parameter e.g. "42;"
     * @param bold       if true and foreground is true, use bright colors (90-97)
     *                   instead of normal colors (30-37). This is needed because some terminals
     *                   (e.g., Terminator, gnome-terminal) do not interpret SGR 1 (bold) as
     *                   switching to bright colors.
     * @return the string to emit to an ANSI / ECMA-style terminal,
     * e.g. "\033[42m" or "\033[92m" for bright green
     */
    private String color(final Color color, final boolean foreground,
                         final boolean header, final boolean bold) {

        int ecmaColor = color.getValue() & 0x07;
        boolean bright = bold || color.isBright();

        // Convert Color.* values to SGR numerics
        if (foreground) {
            if (bright) {
                // Use bright foreground colors (90-97) for bold/bright text.
                // This is the AIXterm-style bright colors which are widely
                // supported and do not rely on SGR 1 to switch to bright colors.
                ecmaColor += 90;
            } else {
                ecmaColor += 30;
            }
        } else {
            if (color.isBright()) {
                // Use bright background colors (100-107) for bright
                // background colors.
                ecmaColor += 100;
            } else {
                ecmaColor += 40;
            }
        }

        if (header) {
            return String.format("\033[%dm", ecmaColor);
        } else {
            return String.format("%d;", ecmaColor);
        }
    }

    /**
     * Append the SGR sequence for an underline style.
     *
     * @param attrSgr builder to append to
     * @param underlineStyle underline style
     */
    private static void appendUnderlineSgr(final StringBuilder attrSgr,
            final int underlineStyle) {

        switch (underlineStyle) {
        case CellAttributes.UNDERLINE_STYLE_NONE:
            attrSgr.append(";24");
            break;
        case CellAttributes.UNDERLINE_STYLE_SINGLE:
            attrSgr.append(";4");
            break;
        case CellAttributes.UNDERLINE_STYLE_DOUBLE:
            attrSgr.append(";21");
            break;
        case CellAttributes.UNDERLINE_STYLE_CURLY:
            attrSgr.append(";4:3");
            break;
        case CellAttributes.UNDERLINE_STYLE_DOTTED:
            attrSgr.append(";4:4");
            break;
        case CellAttributes.UNDERLINE_STYLE_DASHED:
            attrSgr.append(";4:5");
            break;
        default:
            throw new IllegalArgumentException(
                "Invalid underline style: " + underlineStyle);
        }
    }

    /**
     * Create a SGR parameter sequence to reset to VT100 defaults.
     *
     * @return the string to emit to an ANSI / ECMA-style terminal,
     * e.g. "\033[0m"
     */
    private String normal() {
        return normal(true) + rgbColor(false, Color.WHITE, Color.BLACK);
    }

    /**
     * Create a SGR parameter sequence to reset to ECMA-48 default
     * foreground/background.
     *
     * @return the string to emit to an ANSI / ECMA-style terminal,
     * e.g. "\033[0m"
     */
    private String defaultColor() {
        /*
         * VT100 normal.
         * Normal (neither bold nor faint).
         * Not italicized.
         * Not underlined.
         * Steady (not blinking).
         * Positive (not inverse).
         * Visible (not hidden).
         * Not crossed-out.
         * Default foreground color.
         * Default background color.
         */
        return "\033[0;22;23;24;25;27;28;29;39;49m";
    }

    /**
     * Create a SGR parameter sequence to reset to defaults.
     *
     * @param header if true, make the full header, otherwise just emit the
     *               bare parameter e.g. "0;"
     * @return the string to emit to an ANSI / ECMA-style terminal,
     * e.g. "\033[0m"
     */
    private String normal(@SuppressWarnings("SameParameterValue") final boolean header) {
        if (header) {
            return "\033[0;37;40m";
        }
        return "0;37;40";
    }

    /**
     * Create a SGR parameter sequence for enabling the visible cursor.
     *
     * @param on if true, turn on cursor
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String cursor(final boolean on) {
        if (on && !cursorOn) {
            cursorOn = true;
            return "\033[?25h";
        }
        if (!on && cursorOn) {
            cursorOn = false;
            return "\033[?25l";
        }
        return "";
    }

    /**
     * Clear the entire screen.  Because some terminals use back-color-erase,
     * set the color to white-on-black beforehand.
     *
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String clearAll() {
        return "\033[0;37;40m\033[2J";
    }

    /**
     * Clear the line from the cursor (inclusive) to the end of the screen.
     * Because some terminals use back-color-erase, set the color to
     * white-on-black beforehand.
     *
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String clearRemainingLine() {
        return "\033[0;37;40m\033[K";
    }

    /**
     * Move the cursor to (x, y).
     *
     * @param x column coordinate.  0 is the left-most column.
     * @param y row coordinate.  0 is the top-most row.
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String gotoXY(final int x, final int y) {
        return String.format("\033[%d;%dH", y + 1, x + 1);
    }

    /**
     * Move the cursor to (x, y).
     *
     * @param x column coordinate.  0 is the left-most column.
     * @param y row coordinate.  0 is the top-most row.
     * @return the string to emit to an ANSI / ECMA-style terminal
     */
    private String sortableGotoXY(final int x, final int y) {
        return String.format("\033[%02d;%02dH", y + 1, x + 1);
    }

    /**
     * Request (u)xterm report its screen size in cells.  Note package
     * private access.
     *
     * @return the string to emit to xterm
     */
    static String xtermQueryWindowSize() {
        return "\033[18t";
    }

    /**
     * Send a CSI 18 t screen size query to the terminal, serialized with all
     * other writes to the terminal stream.  This is handed to
     * {@link TTYSessionInfo} once the terminal has proven it answers CSI 8 t,
     * so that the session info does not write to the terminal on its own.
     */
    private void sendWindowSizeQuery() {
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.write(xtermQueryWindowSize());
                writer.flush();
            }
        }
    }

    /**
     * Request (u)xterm report support for a specific mode.
     *
     * @param mode the mode to query
     * @return the string to emit to xterm
     */
    private String xtermQueryMode(final int mode) {
        if (mode > 0) {
            String str = String.format("\033[?%d$p", mode);
            if (DEBUG_TO_STDERR) {
                System.err.printf("Sending DECRQM: %s\n", str);
            }
            return str;
        }
        return "";
    }

    /**
     * Request (u)xterm report the RGB values of its ANSI colors.
     *
     * @return the string to emit to xterm
     */
    private String xtermQueryAnsiColors() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            sb.append("\033]4;%d;?\033\\".formatted(i));
        }
        sb.append("\033]10;?\033\\");
        sb.append("\033]11;?\033\\");
        return sb.toString();
    }

    /**
     * Set xterm mouse pointer shape using OSC 22.
     *
     * @param shape the pointer shape name (e.g., "arrow", "xterm")
     */
    private void setXtermMousePointer(final String shape) {
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer == null) {
                return;
            }
            mousePointerShapeChanged = true;
            // OSC 22 ; shape ST - set pointer shape
            writer.printf("\033]%s;%s\033\\", OSC_POINTER_SHAPE, shape);
            writer.flush();
            if (DEBUG_TO_STDERR) {
                System.err.println("Set pointer shape to: " + shape);
            }
        }
    }

    /**
     * Restore the default xterm mouse pointer shape.
     * This is called when the terminal is closed.
     */
    private void restoreXtermMousePointer() {
        synchronized (outputLock) {
            if (mousePointerShapeChanged && (output != null)) {
                setXtermMousePointer(POINTER_SHAPE_DEFAULT);
                mousePointerShapeChanged = false;
                if (DEBUG_TO_STDERR) {
                    System.err.println("Restored pointer shape to: " + POINTER_SHAPE_DEFAULT);
                }
            }
        }
    }

    /**
     * Tell (u)xterm that we want to copy text to the system clipboard via
     * OSC 52.
     *
     * @param text string to copy
     */
    public void xtermSetClipboardText(final String text) {
        byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
        String textToCopy = StringUtils.toBase64(textBytes);
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.printf("\033]52;c;%s\033\\", textToCopy);
                writer.flush();
            }
        }
    }

    /**
     * Ask (u)xterm for the system CLIPBOARD selection via OSC 52.
     */
    public void xtermRequestClipboardText() {
        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer != null) {
                writer.printf("\033]%s;c;?\033\\", OSC_CLIPBOARD);
                writer.flush();
            }
        }
    }

    /**
     * Send OSC 4 sequences to set the entire terminal palette.
     * Uses the {@code MY*} color constants which are already initialized by
     * {@link #setCGAColors()} or {@link #setCustomSystemColors()}.
     * <p>
     * This method unconditionally emits the palette update when invoked; it does
     * not itself consult any system properties. The decision to call this method
     * is typically controlled by the {@code useTerminalPalette} system property
     * (via {@code SystemProperties.isUseTerminalPalette()}) in the constructors
     * or other callers.
     */
    private void sendPalette() {
        if (output == null) {
            if (DEBUG_TO_STDERR) {
                System.err.println("sendPalette(): output is null, skipping palette transmission");
            }
            return;
        }

        String command = buildSendPaletteCommand();

        synchronized (outputLock) {
            PrintWriter writer = output;
            if (writer == null) {
                return;
            }
            writer.write(command);
            writer.flush();
        }

        if (DEBUG_TO_STDERR) {
            System.err.println("Sent CGA palette (16 colors) to terminal");
        }
    }

    /**
     * Build the OSC 4 command sequence used to program the terminal's
     * 16-color palette.
     * <p>
     * This method uses the {@code MY*} color constants (which are expected
     * to have been initialized by {@code setCGAColors()} or
     * {@code setCustomSystemColors()}) and generates, for each palette
     * index 0–15, an OSC 4 sequence of the form:
     * </p>
     * <pre>
     *   ESC ] 4 ; index ; rgb:rrrr/gggg/bbbb ESC \
     * </pre>
     * where {@code rrrr}, {@code gggg}, and {@code bbbb} are 16-bit
     * (4-hex-digit) color components. Each 8-bit RGB component in the
     * {@code MY*} constants is expanded to 16 bits by repeating its
     * two-digit hexadecimal value (for example, {@code 0x12} becomes
     * {@code 0x1212}).
     *
     * @return a single {@link String} containing the concatenated OSC 4
     * sequences for all 16 palette entries, ready to be written to
     * the terminal output stream
     */
    private static String buildSendPaletteCommand() {

        // Palette colors using the MY* constants
        int[] colors = {
            MYBLACK,        // 0: Black
            MYRED,          // 1: Red
            MYGREEN,        // 2: Green
            MYYELLOW,       // 3: Yellow (brown)
            MYBLUE,         // 4: Blue
            MYMAGENTA,      // 5: Magenta
            MYCYAN,         // 6: Cyan
            MYWHITE,        // 7: White (light gray)
            MYBRIGHT_BLACK,   // 8: Bright Black (dark gray)
            MYBRIGHT_RED,     // 9: Bright Red
            MYBRIGHT_GREEN,   // 10: Bright Green
            MYBRIGHT_YELLOW,  // 11: Bright Yellow
            MYBRIGHT_BLUE,    // 12: Bright Blue
            MYBRIGHT_MAGENTA, // 13: Bright Magenta
            MYBRIGHT_CYAN,    // 14: Bright Cyan
            MYBRIGHT_WHITE    // 15: Bright White
        };

        // Pre-size to avoid internal resizing: ~50 bytes/color * 16 colors ≈ 800 bytes
        StringBuilder sb = new StringBuilder(800);
        for (int i = 0; i < colors.length; i++) {
            sb.append(buildColorOscSequence(i, colors[i]));
        }
        return sb.toString();
    }

    /**
     * Build a single OSC 4 sequence for setting a terminal palette color.
     * <p>
     * The generated sequence has the form:
     * </p>
     * <pre>
     *   ESC ] 4 ; index ; rgb:rrrr/gggg/bbbb ESC \
     * </pre>
     * where {@code rrrr}, {@code gggg}, and {@code bbbb} are 16-bit
     * (4-hex-digit) color components. Each 8-bit RGB component is expanded
     * to 16 bits by repeating its two-digit hexadecimal value (for example,
     * {@code 0x12} becomes {@code 0x1212}).
     *
     * @param index the palette index (0-15)
     * @param color the 24-bit RGB color value
     * @return the OSC 4 sequence string for this color
     */
    private static String buildColorOscSequence(final int index, final int color) {
        int red = (color >>> 16) & 0xFF;
        int green = (color >>> 8) & 0xFF;
        int blue = color & 0xFF;

        // Format: OSC 4 ; color-index ; rgb:rrrr/gggg/bbbb ST
        // Using 16-bit format (4 hex digits per component) for compatibility
        // Using argument_index to send each component only once to the formatter
        return "\033]4;%1$d;rgb:%2$02x%2$02x/%3$02x%3$02x/%4$02x%4$02x\033\\"
            .formatted(index, red, green, blue);
    }

}
