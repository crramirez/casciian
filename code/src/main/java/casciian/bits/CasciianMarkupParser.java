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
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * CasciianMarkupParser converts between a lightweight, human-readable markup
 * language and a {@link RichText} model, so styled text can be authored without
 * hand-writing ANSI escape sequences.
 *
 * <p>Supported syntax:</p>
 *
 * <pre>
 * Normal text
 *
 * [bold]bold text[/]
 *
 * [bold italic fg=#ffcc00]
 * Multiple attributes
 * [/]
 *
 * [fg=#ff0000]RGB foreground[/]
 * [bg=#202020]RGB background[/]
 * [fg=palette:214 bg=palette:17]256-color palette[/]
 * [u=curly]Curly underline[/]
 * [link="https://github.com/crramirez/casciian"]Casciian repository[/]
 * <!-- comments are not rendered -->
 * </pre>
 *
 * <p>Tags nest, and the shorthand {@code [/]} closes the most recently opened
 * scope.  An explicit closing tag such as {@code [/bold]} is also accepted and
 * closes the most recently opened scope (the name is not validated).</p>
 *
 * <p>HTML comments, including multiline comments, are ignored. Escape a
 * literal comment opener with a backslash.</p>
 *
 * <p>To write a literal {@code [}, double it: {@code [[} renders as
 * {@code [}.</p>
 *
 * <p>Supported style tokens (whitespace-separated inside a tag):</p>
 * <ul>
 *   <li>{@code bold}, {@code faint} (alias {@code dim}), {@code italic},
 *       {@code blink}, {@code reverse}, {@code hidden}, {@code overline},
 *       {@code strike} (alias {@code strikethrough})</li>
 *   <li>{@code underline} (alias {@code u}) for a single underline, or
 *       {@code u=<style>} / {@code underline=<style>} where {@code <style>} is
 *       one of {@code none}, {@code single}, {@code double}, {@code curly},
 *       {@code dotted}, {@code dashed}</li>
 *   <li>{@code fg=<color>} and {@code bg=<color>} where {@code <color>} is
 *       {@code #rrggbb}, {@code palette:<0-255>}, {@code default}, or a named
 *       color ({@code black}, {@code red}, {@code green}, {@code yellow},
 *       {@code blue}, {@code magenta}, {@code cyan}, {@code white}, their
 *       {@code bright*} variants, and {@code gray} / {@code grey})</li>
 *   <li>{@code link="<uri>"} (quotes optional) to set an OSC 8 hyperlink.
 *       Inside quoted values, {@code \"} escapes a double quote and
 *       {@code \\} escapes a backslash; other backslashes are literal.
 *       Unquoted values do not interpret backslash escapes.</li>
 *   <li>{@code [image="file path" ]Alt-text[/]} inserts a standalone image
 *       block. Its body is literal alternative text (double {@code [} to
 *       escape it); images are loaded only when displayed. Styling on the tag
 *       or its enclosing scope applies to alternative text.</li>
 * </ul>
 *
 * <p>Tables are standalone blocks built from {@code [table]}, {@code [row]}
 * and {@code [cell]} tags.  Cell bodies are markup; text between cells and
 * rows (such as line feeds used for readability) is ignored.  Column widths,
 * cell wrapping and borders are computed by {@link RichTextLayout} for the
 * available width.</p>
 *
 * <pre>
 * [table header=1 align="left,right" fg=cyan]
 * [row bold][cell]Name[/][cell]Qty[/][/]
 * [row][cell]apple[/][cell]3[/][/]
 * [/table]
 * </pre>
 *
 * <ul>
 *   <li>{@code header=<n>} marks the first {@code n} rows as header rows,
 *       separated from the body by a rule.</li>
 *   <li>{@code align="<a>,<a>,..."} sets column alignments, one per column:
 *       {@code left} ({@code l}), {@code center} ({@code c}) or
 *       {@code right} ({@code r}).</li>
 *   <li>Style tokens on {@code [table]} apply to the borders and cell
 *       padding.  Cell content inherits the enclosing scope plus the style
 *       tokens of its {@code [row]} and {@code [cell]} tags.</li>
 * </ul>
 */
public final class CasciianMarkupParser {

    /**
     * Private constructor - utility class.
     */
    private CasciianMarkupParser() {
    }

    /**
     * Parse a markup string into a {@link RichText}.
     *
     * @param markup the markup text (may be null)
     * @return the parsed RichText (never null; empty when markup is null/empty)
     */
    public static RichText parse(final String markup) {
        return parse(markup, RichText.defaultAttributes());
    }

    /**
     * Parse markup starting from the given base style.
     *
     * @param markup the markup text (may be null)
     * @param base the style of the bottom scope
     * @return the parsed RichText
     */
    private static RichText parse(final String markup,
        final CellAttributes base) {

        RichText.Builder builder = RichText.builder();
        if (markup == null || markup.isEmpty()) {
            return builder.build();
        }

        // Scope stack.  The bottom entry is the base style.
        Deque<CellAttributes> scopes = new ArrayDeque<>();
        scopes.push(base);

        StringBuilder run = new StringBuilder();
        int i = 0;
        int len = markup.length();
        boolean noMoreCommentTerminators = false;
        while (i < len) {
            if (markup.charAt(i) == '\\') {
                int slashEnd = i + 1;
                while (slashEnd < len && markup.charAt(slashEnd) == '\\') {
                    slashEnd++;
                }
                int slashCount = slashEnd - i;
                if ((slashCount & 1) != 0
                    && markup.startsWith("<!--", slashEnd)) {
                    run.append("\\".repeat(slashCount / 2)).append("<!--");
                    i = slashEnd + 4;
                } else {
                    run.append(markup, i, slashEnd);
                    i = slashEnd;
                }
                continue;
            }
            if (!noMoreCommentTerminators && markup.startsWith("<!--", i)) {
                int end = markup.indexOf("-->", i + 4);
                if (end >= 0) {
                    i = end + 3;
                    continue;
                }
                noMoreCommentTerminators = true;
            }
            char c = markup.charAt(i);
            if (c == '[') {
                // Escaped literal "[["
                if (i + 1 < len && markup.charAt(i + 1) == '[') {
                    run.append('[');
                    i += 2;
                    continue;
                }
                int close = findClose(markup, i + 1);
                if (close < 0) {
                    // No closing bracket: treat the remainder as literal text.
                    run.append(markup.substring(i));
                    break;
                }
                String body = markup.substring(i + 1, close).trim();
                // Flush the buffered run using the current (pre-change) style.
                flush(builder, run, scopes.peek());
                if (body.startsWith("/")) {
                    if (scopes.size() > 1) {
                        scopes.pop();
                    }
                } else {
                    CellAttributes attr = parseTag(body, scopes.peek());
                    if (hasFlag(body, "table")) {
                        int end = findScopeEnd(markup, close + 1);
                        builder.table(parseTable(body,
                            markup.substring(close + 1, end), scopes.peek()),
                            attr);
                        i = end < len ? findClose(markup, end + 1) + 1 : len;
                        continue;
                    }
                    String imagePath = imagePath(body);
                    if (imagePath != null) {
                        StringBuilder alt = new StringBuilder();
                        i = readImageAlt(markup, close + 1, alt);
                        builder.image(imagePath, alt.toString(), attr);
                        continue;
                    }
                    scopes.push(attr);
                }
                i = close + 1;
            } else {
                run.append(c);
                i++;
            }
        }
        flush(builder, run, scopes.peek());
        return builder.build();
    }

    /**
     * Serialize rich text as canonical markup accepted by {@link #parse(String)}.
     * Each styled run has an independent scope; default-styled text has no
     * tags. Literal opening brackets are doubled and literal comment openers
     * are escaped with a backslash. The original tag nesting, aliases, and
     * spelling are not retained.
     *
     * <p>Only markup-supported attributes are represented: bold, faint,
     * italic, blink, reverse, hidden, strikethrough, overline, underline style,
     * foreground and background colors, and hyperlinks. Other CellAttributes state
     * (such as protection, bold transparency, and animations), inactive color
     * fields behind terminal-default colors, and empty hyperlink URIs are not
     * represented.</p>
     *
     * @param text the rich text (may be null)
     * @return the markup (never null; empty when text is null/empty)
     */
    public static String toMarkup(final RichText text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder markup = new StringBuilder();
        for (RichText.Run run : text.getRuns()) {
            if (!run.isImage() && !run.isTable() && run.getText().isEmpty()) {
                continue;
            }
            CellAttributes attr = run.getAttributes();
            List<String> tokens = new ArrayList<>();
            if (run.isImage()) {
                tokens.add("image=" + quote(run.getImagePath()));
            }
            if (run.isTable()) {
                tokens.add("table");
                RichText.Table table = run.getTable();
                if (table.getHeaderRows() > 0) {
                    tokens.add("header=" + table.getHeaderRows());
                }
                List<String> alignments = new ArrayList<>();
                boolean aligned = false;
                for (int c = 0; c < table.getColumnCount(); c++) {
                    RichText.Table.Alignment alignment = table.getAlignment(c);
                    aligned |= alignment != RichText.Table.Alignment.LEFT;
                    alignments.add(alignment.name().toLowerCase(Locale.ROOT));
                }
                if (aligned) {
                    tokens.add("align=\"" + String.join(",", alignments)
                        + "\"");
                }
            }
            tokens.addAll(styleTokens(attr));
            if (!tokens.isEmpty()) {
                markup.append('[').append(String.join(" ", tokens)).append(']');
            }
            if (run.isTable()) {
                appendTable(markup, run.getTable());
            } else {
                markup.append(run.isImage()
                    ? run.getText().replace("[", "[[")
                    : escapeText(run.getText()));
            }
            if (!tokens.isEmpty()) {
                markup.append("[/]");
            }
        }
        return markup.toString();
    }

    // ------------------------------------------------------------------------
    // Private helpers --------------------------------------------------------
    // ------------------------------------------------------------------------

    /**
     * Append the rows of a table, one per line, as {@code [row]} and
     * {@code [cell]} tags.
     *
     * @param markup the target
     * @param table the table
     */
    private static void appendTable(final StringBuilder markup,
        final RichText.Table table) {

        List<List<RichText>> rows = table.getRows();
        for (int r = 0; r < rows.size(); r++) {
            if (r > 0) {
                markup.append('\n');
            }
            markup.append("[row]");
            for (RichText cell : rows.get(r)) {
                markup.append("[cell]").append(toMarkup(cell)).append("[/]");
            }
            markup.append("[/]");
        }
    }

    /**
     * Quote a tag value, escaping backslashes and double quotes.
     *
     * @param value the value
     * @return the quoted value
     */
    private static String quote(final String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
            + "\"";
    }

    /**
     * Escape literal text so it can be parsed as markup without loss.
     *
     * @param text the text to escape
     * @return escaped text
     */
    private static String escapeText(final String text) {
        StringBuilder escaped = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '[') {
                escaped.append("[[");
                i++;
            } else if (text.charAt(i) == '\\') {
                int slashEnd = i + 1;
                while (slashEnd < text.length()
                    && text.charAt(slashEnd) == '\\') {
                    slashEnd++;
                }
                if (text.startsWith("<!--", slashEnd)) {
                    for (int j = i; j < slashEnd; j++) {
                        escaped.append("\\\\");
                    }
                    escaped.append('\\');
                    escaped.append("<!--");
                    i = slashEnd + 4;
                } else {
                    escaped.append(text, i, slashEnd);
                    i = slashEnd;
                }
            } else if (text.startsWith("<!--", i)) {
                escaped.append("\\<!--");
                i += 4;
            } else {
                escaped.append(text.charAt(i));
                i++;
            }
        }
        return escaped.toString();
    }

    /**
     * Get the markup style tokens for the markup-supported attributes.
     *
     * @param attr the attributes
     * @return the tokens, possibly empty
     */
    private static List<String> styleTokens(final CellAttributes attr) {
        List<String> tokens = new ArrayList<>();
        if (attr.isBold()) {
            tokens.add("bold");
        }
        if (attr.isFaint()) {
            tokens.add("faint");
        }
        if (attr.isItalic()) {
            tokens.add("italic");
        }
        if (attr.isBlink()) {
            tokens.add("blink");
        }
        if (attr.isReverse()) {
            tokens.add("reverse");
        }
        if (attr.isHidden()) {
            tokens.add("hidden");
        }
        if (attr.isStrikethrough()) {
            tokens.add("strike");
        }
        if (attr.isOverline()) {
            tokens.add("overline");
        }
        String link = attr.getHyperlink();
        boolean hasLink = link != null && !link.isEmpty();
        if (hasLink) {
            tokens.add("link=" + quote(link));
        }
        // A link token enables underlining, so restore the actual style last.
        if (hasLink || attr.getUnderlineStyle()
                != CellAttributes.UNDERLINE_STYLE_NONE) {
            String style = switch (attr.getUnderlineStyle()) {
            case CellAttributes.UNDERLINE_STYLE_SINGLE -> "single";
            case CellAttributes.UNDERLINE_STYLE_DOUBLE -> "double";
            case CellAttributes.UNDERLINE_STYLE_CURLY -> "curly";
            case CellAttributes.UNDERLINE_STYLE_DOTTED -> "dotted";
            case CellAttributes.UNDERLINE_STYLE_DASHED -> "dashed";
            default -> "none";
            };
            tokens.add("u=" + style);
        }
        if (!attr.isDefaultColor(true)) {
            tokens.add("fg=" + markupColor(attr, true));
        }
        if (!attr.isDefaultColor(false)) {
            tokens.add("bg=" + markupColor(attr, false));
        }
        return tokens;
    }

    /**
     * Get the value of an {@code image=} token in a tag body.
     *
     * @param body the tag body
     * @return the unquoted image path, or null if the tag is not an image
     */
    private static String imagePath(final String body) {
        String path = null;
        for (String token : tokenize(body)) {
            int eq = token.indexOf('=');
            if (eq >= 0 && token.substring(0, eq).equalsIgnoreCase("image")) {
                path = unquote(token.substring(eq + 1));
            }
        }
        return path;
    }

    /**
     * Get the value of a {@code key=value} token in a tag body.
     *
     * @param body the tag body
     * @param key the key
     * @return the unquoted value, or null if absent
     */
    private static String tokenValue(final String body, final String key) {
        String value = null;
        for (String token : tokenize(body)) {
            int eq = token.indexOf('=');
            if (eq >= 0 && token.substring(0, eq).equalsIgnoreCase(key)) {
                value = unquote(token.substring(eq + 1));
            }
        }
        return value;
    }

    /**
     * Whether a tag body contains a bare keyword token.
     *
     * @param body the tag body
     * @param flag the keyword
     * @return true if the keyword is present without a value
     */
    private static boolean hasFlag(final String body, final String flag) {
        for (String token : tokenize(body)) {
            if (token.equalsIgnoreCase(flag)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Read the literal alternative text of an image, up to and including
     * its closing tag.
     *
     * @param s the source string
     * @param start the index just after the image tag
     * @param alt receives the alternative text (may be null)
     * @return the index after the closing tag, or the string length
     */
    private static int readImageAlt(final String s, final int start,
        final StringBuilder alt) {

        int i = start;
        while (i < s.length()) {
            if (s.startsWith("[[", i)) {
                if (alt != null) {
                    alt.append('[');
                }
                i += 2;
            } else if (s.charAt(i) == '[' && isClosingTag(s, i)) {
                return findClose(s, i + 1) + 1;
            } else {
                if (alt != null) {
                    alt.append(s.charAt(i));
                }
                i++;
            }
        }
        return i;
    }

    /**
     * Find the closing tag that ends a scope whose body starts at
     * {@code start}, skipping nested scopes and image alternative text.
     *
     * @param s the source string
     * @param start the index just after the opening tag
     * @return the index of the {@code [} of the closing tag, or the string
     * length when the scope is not closed
     */
    private static int findScopeEnd(final String s, final int start) {
        int depth = 1;
        int i = start;
        boolean noMoreCommentTerminators = false;
        while (i < s.length()) {
            if (s.charAt(i) == '\\') {
                int slashEnd = i + 1;
                while (slashEnd < s.length()
                    && s.charAt(slashEnd) == '\\') {
                    slashEnd++;
                }
                if (((slashEnd - i) & 1) != 0
                    && s.startsWith("<!--", slashEnd)) {
                    i = slashEnd + 4;
                } else {
                    i = slashEnd;
                }
                continue;
            }
            if (!noMoreCommentTerminators && s.startsWith("<!--", i)) {
                int end = s.indexOf("-->", i + 4);
                if (end >= 0) {
                    i = end + 3;
                    continue;
                }
                noMoreCommentTerminators = true;
            }
            if (s.startsWith("[[", i)) {
                i += 2;
                continue;
            }
            if (s.charAt(i) != '[') {
                i++;
                continue;
            }
            int close = findClose(s, i + 1);
            if (close < 0) {
                break;
            }
            String body = s.substring(i + 1, close).trim();
            if (body.startsWith("/")) {
                depth--;
                if (depth == 0) {
                    return i;
                }
                i = close + 1;
            } else if (imagePath(body) != null
                && !hasFlag(body, "table")) {
                i = readImageAlt(s, close + 1, null);
            } else {
                depth++;
                i = close + 1;
            }
        }
        return s.length();
    }

    /**
     * Parse the body of a {@code [table]} tag.
     *
     * @param tag the table tag body (header and alignment tokens)
     * @param body the markup between the table tag and its closing tag
     * @param base the enclosing scope's attributes, inherited by cells
     * @return the table
     */
    private static RichText.Table parseTable(final String tag,
        final String body, final CellAttributes base) {

        RichText.Table.Builder table = RichText.Table.builder();
        Integer header = parseInt(String.valueOf(tokenValue(tag, "header")));
        if (header != null) {
            table.headerRows(header);
        }
        String align = tokenValue(tag, "align");
        if (align != null) {
            String[] names = align.split(",");
            for (int c = 0; c < names.length; c++) {
                table.alignment(c, alignment(names[c].trim()));
            }
        }

        List<RichText> row = null;
        CellAttributes rowAttr = base;
        int i = 0;
        boolean noMoreCommentTerminators = false;
        while (i < body.length()) {
            if (body.charAt(i) == '\\') {
                int slashEnd = i + 1;
                while (slashEnd < body.length()
                    && body.charAt(slashEnd) == '\\') {
                    slashEnd++;
                }
                if (((slashEnd - i) & 1) != 0
                    && body.startsWith("<!--", slashEnd)) {
                    i = slashEnd + 4;
                } else {
                    i = slashEnd;
                }
                continue;
            }
            if (!noMoreCommentTerminators && body.startsWith("<!--", i)) {
                int end = body.indexOf("-->", i + 4);
                if (end >= 0) {
                    i = end + 3;
                    continue;
                }
                noMoreCommentTerminators = true;
            }
            if (body.startsWith("[[", i)) {
                i += 2;
                continue;
            }
            if (body.charAt(i) != '[') {
                i++;
                continue;
            }
            int close = findClose(body, i + 1);
            if (close < 0) {
                break;
            }
            String tagBody = body.substring(i + 1, close).trim();
            i = close + 1;
            if (tagBody.startsWith("/")) {
                if (row != null) {
                    table.row(row);
                    row = null;
                }
            } else if (hasFlag(tagBody, "cell")) {
                if (row == null) {
                    row = new ArrayList<>();
                    rowAttr = base;
                }
                int end = findScopeEnd(body, i);
                row.add(parse(body.substring(i, end),
                    parseTag(tagBody, rowAttr)));
                i = end < body.length() ? findClose(body, end + 1) + 1
                    : body.length();
            } else if (hasFlag(tagBody, "row")) {
                if (row != null) {
                    table.row(row);
                }
                row = new ArrayList<>();
                rowAttr = parseTag(tagBody, base);
            } else if (imagePath(tagBody) != null) {
                i = readImageAlt(body, i, null);
            }
        }
        if (row != null) {
            table.row(row);
        }
        return table.build();
    }

    /**
     * Map an alignment name to a table column alignment.
     *
     * @param name the name
     * @return the alignment (LEFT for unknown names)
     */
    private static RichText.Table.Alignment alignment(final String name) {
        switch (name.toLowerCase(Locale.ROOT)) {
        case "center", "centre", "c":
            return RichText.Table.Alignment.CENTER;
        case "right", "r":
            return RichText.Table.Alignment.RIGHT;
        default:
            return RichText.Table.Alignment.LEFT;
        }
    }

    /**
     * Format the active explicit color of a channel.
     *
     * @param attr the attributes
     * @param foreground true for foreground, false for background
     * @return a markup color value
     */
    private static String markupColor(final CellAttributes attr,
        final boolean foreground) {

        int palette = foreground
            ? attr.getForeColorPalette() : attr.getBackColorPalette();
        if (palette >= 0) {
            return "palette:" + palette;
        }
        int rgb = foreground ? attr.getForeColorRGB() : attr.getBackColorRGB();
        if (rgb >= 0) {
            return String.format(Locale.ROOT, "#%06x", rgb);
        }
        Color color = foreground ? attr.getForeColor() : attr.getBackColor();
        return color.toString().replace(" ", "");
    }

    /**
     * Flush the buffered run text into the builder with the given attributes,
     * then clear the buffer.
     *
     * @param builder the target builder
     * @param run the run text buffer (cleared afterwards)
     * @param attr the attributes for the buffered text
     */
    private static void flush(final RichText.Builder builder,
        final StringBuilder run, final CellAttributes attr) {

        if (run.length() > 0) {
            builder.append(run.toString(), attr);
            run.setLength(0);
        }
    }

    /**
     * Determine whether the tag opened at {@code open} is a closing tag such
     * as {@code [/]} or {@code [/image]}.
     *
     * @param s the source string
     * @param open the index of the opening {@code [}
     * @return true if a complete closing tag starts at {@code open}
     */
    private static boolean isClosingTag(final String s, final int open) {
        int close = findClose(s, open + 1);
        return close >= 0 && s.substring(open + 1, close).trim().startsWith("/");
    }

    /**
     * Find the index of the {@code ]} that closes a tag started at
     * {@code start}, ignoring {@code ]} characters that appear inside a
     * double-quoted value.
     *
     * @param s the source string
     * @param start the index just after the opening {@code [}
     * @return the index of the closing {@code ]}, or -1 if none
     */
    private static int findClose(final String s, final int start) {
        boolean inQuote = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuote && isQuotedEscape(s, i)) {
                i++;
            } else if (c == '"') {
                inQuote = !inQuote;
            } else if (c == ']' && !inQuote) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Parse a tag body into a new {@link CellAttributes}, starting from a copy
     * of the enclosing scope's attributes so that nested tags inherit outer
     * styling.
     *
     * @param body the tag body (already trimmed, without the brackets)
     * @param base the enclosing scope's attributes
     * @return a new CellAttributes with the tag's tokens applied
     */
    private static CellAttributes parseTag(final String body,
        final CellAttributes base) {

        CellAttributes attr = new CellAttributes(base);
        for (String token : tokenize(body)) {
            applyToken(token, attr);
        }
        return attr;
    }

    /**
     * Split a tag body into tokens on whitespace, keeping quoted values (which
     * may contain whitespace) intact.
     *
     * @param body the tag body
     * @return the list of tokens
     */
    private static List<String> tokenize(final String body) {
        List<String> tokens = new ArrayList<>();
        StringBuilder token = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inQuote && isQuotedEscape(body, i)) {
                token.append(c).append(body.charAt(++i));
            } else if (c == '"') {
                inQuote = !inQuote;
                token.append(c);
            } else if (Character.isWhitespace(c) && !inQuote) {
                if (token.length() > 0) {
                    tokens.add(token.toString());
                    token.setLength(0);
                }
            } else {
                token.append(c);
            }
        }
        if (token.length() > 0) {
            tokens.add(token.toString());
        }
        return tokens;
    }

    /**
     * Apply a single style token to the given attributes.  Unknown tokens are
     * ignored.
     *
     * @param token the token (e.g. "bold", "fg=#ff0000", "u=curly")
     * @param attr the attributes to modify
     */
    private static void applyToken(final String token,
        final CellAttributes attr) {

        int eq = token.indexOf('=');
        String key = (eq < 0 ? token : token.substring(0, eq))
            .toLowerCase(Locale.ROOT);
        String value = (eq < 0) ? null : unquote(token.substring(eq + 1));

        switch (key) {
        case "bold":
            attr.setBold(true);
            return;
        case "faint", "dim":
            attr.setFaint(true);
            return;
        case "italic":
            attr.setItalic(true);
            return;
        case "blink":
            attr.setBlink(true);
            return;
        case "reverse":
            attr.setReverse(true);
            return;
        case "hidden":
            attr.setHidden(true);
            return;
        case "overline":
            attr.setOverline(true);
            return;
        case "strike", "strikethrough":
            attr.setStrikethrough(true);
            return;
        case "underline", "u":
            attr.setUnderlineStyle(value == null
                ? CellAttributes.UNDERLINE_STYLE_SINGLE
                : underlineStyle(value));
            return;
        case "fg", "foreground":
            if (value != null) {
                applyColor(value, true, attr);
            }
            return;
        case "bg", "background":
            if (value != null) {
                applyColor(value, false, attr);
            }
            return;
        case "link":
            if (value != null) {
                attr.setHyperlink(value.isEmpty() ? null : value);
                if (attr.getUnderlineStyle()
                        == CellAttributes.UNDERLINE_STYLE_NONE) {
                    attr.setUnderlineStyle(
                        CellAttributes.UNDERLINE_STYLE_SINGLE);
                }
            }
            return;
        default:
            // Unknown token: ignore.
        }
    }

    /**
     * Map an underline style name to a {@link CellAttributes} underline style
     * constant.
     *
     * @param value the style name
     * @return the underline style constant (single for unknown values)
     */
    private static int underlineStyle(final String value) {
        switch (value.toLowerCase(Locale.ROOT)) {
        case "none", "off", "0":
            return CellAttributes.UNDERLINE_STYLE_NONE;
        case "single", "1":
            return CellAttributes.UNDERLINE_STYLE_SINGLE;
        case "double", "2":
            return CellAttributes.UNDERLINE_STYLE_DOUBLE;
        case "curly", "3":
            return CellAttributes.UNDERLINE_STYLE_CURLY;
        case "dotted", "4":
            return CellAttributes.UNDERLINE_STYLE_DOTTED;
        case "dashed", "5":
            return CellAttributes.UNDERLINE_STYLE_DASHED;
        default:
            return CellAttributes.UNDERLINE_STYLE_SINGLE;
        }
    }

    /**
     * Apply a color value to either the foreground or background of the given
     * attributes.  Recognizes {@code #rrggbb}, {@code palette:N}, the keyword
     * {@code default}, and named colors.  Unrecognized values are ignored.
     *
     * @param value the color value
     * @param foreground true for foreground, false for background
     * @param attr the attributes to modify
     */
    private static void applyColor(final String value,
        final boolean foreground, final CellAttributes attr) {

        String v = value.toLowerCase(Locale.ROOT);

        if (v.equals("default")) {
            if (foreground) {
                attr.setForeColor(Color.WHITE);
            } else {
                attr.setBackColor(Color.BLACK);
            }
            attr.setDefaultColor(foreground, true);
            return;
        }

        if (v.startsWith("#")) {
            Integer rgb = parseHex(v.substring(1));
            if (rgb != null) {
                if (foreground) {
                    attr.setForeColorRGB(rgb);
                } else {
                    attr.setBackColorRGB(rgb);
                }
                attr.setDefaultColor(foreground, false);
            }
            return;
        }

        if (v.startsWith("palette:")) {
            Integer idx = parseInt(v.substring("palette:".length()));
            if (idx != null && idx >= 0 && idx <= 255) {
                if (foreground) {
                    attr.setForeColorPalette(idx);
                } else {
                    attr.setBackColorPalette(idx);
                }
                attr.setDefaultColor(foreground, false);
            }
            return;
        }

        Color named = namedColor(v);
        if (named != null) {
            if (foreground) {
                attr.setForeColor(named);
            } else {
                attr.setBackColor(named);
            }
            attr.setDefaultColor(foreground, false);
        }
    }

    /**
     * Map a color name to a {@link Color} constant.
     *
     * @param name the lower-case color name
     * @return the color, or null if the name is not recognized
     */
    private static Color namedColor(final String name) {
        switch (name) {
        case "black":
            return Color.BLACK;
        case "red":
            return Color.RED;
        case "green":
            return Color.GREEN;
        case "yellow":
            return Color.YELLOW;
        case "blue":
            return Color.BLUE;
        case "magenta":
            return Color.MAGENTA;
        case "cyan":
            return Color.CYAN;
        case "white":
            return Color.WHITE;
        case "gray", "grey", "brightblack":
            return Color.BRIGHT_BLACK;
        case "brightred":
            return Color.BRIGHT_RED;
        case "brightgreen":
            return Color.BRIGHT_GREEN;
        case "brightyellow":
            return Color.BRIGHT_YELLOW;
        case "brightblue":
            return Color.BRIGHT_BLUE;
        case "brightmagenta":
            return Color.BRIGHT_MAGENTA;
        case "brightcyan":
            return Color.BRIGHT_CYAN;
        case "brightwhite":
            return Color.BRIGHT_WHITE;
        default:
            return null;
        }
    }

    /**
     * Remove surrounding double quotes and decode quote/backslash escapes.
     * Other backslashes, and all unquoted values, remain literal.
     *
     * @param value the raw value
     * @return the decoded value
     */
    private static String unquote(final String value) {
        if (value.length() >= 2 && value.charAt(0) == '"'
                && value.charAt(value.length() - 1) == '"') {
            String quoted = value.substring(1, value.length() - 1);
            StringBuilder decoded = new StringBuilder();
            for (int i = 0; i < quoted.length(); i++) {
                if (isQuotedEscape(quoted, i)) {
                    i++;
                }
                decoded.append(quoted.charAt(i));
            }
            return decoded.toString();
        }
        return value;
    }

    /**
     * Check for one of the two escapes supported inside a quoted value.
     *
     * @param value the source value
     * @param index the possible escape's start
     * @return true for an escaped quote or backslash
     */
    private static boolean isQuotedEscape(final String value, final int index) {
        return value.charAt(index) == '\\' && index + 1 < value.length()
            && (value.charAt(index + 1) == '"'
                || value.charAt(index + 1) == '\\');
    }

    /**
     * Parse a 6-digit hex color.  Returns null when the string is not exactly
     * six hexadecimal digits.
     *
     * @param hex the hex digits (without leading '#')
     * @return the RGB value, or null if invalid
     */
    private static Integer parseHex(final String hex) {
        if (hex.length() != 6) {
            return null;
        }
        try {
            return Integer.parseInt(hex, 16) & 0xFFFFFF;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Parse a base-10 integer, returning null on failure.
     *
     * @param s the string
     * @return the integer, or null if invalid
     */
    private static Integer parseInt(final String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
