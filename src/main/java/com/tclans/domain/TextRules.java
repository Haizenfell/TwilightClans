package com.tclans.domain;

import java.util.*;

/** No MiniMessage parsing: &0..&f/&k..&o/&r and &#RRGGBB are formatting; && is literal &. */
public final class TextRules {
    private TextRules() {}
    public static String name(String input, int maximum) {
        if (input == null || input.length() > maximum || !input.matches("[A-Za-z0-9_]+"))
            throw new ClanException("INVALID_NAME");
        return input;
    }
    public static String normalizedName(String input) { return input.toLowerCase(Locale.ROOT); }
    public record TagPart(String text, String format) {}
    public static String tag(String input, int maximum) {
        List<TagPart> parts = parseTag(input);
        int length = parts.stream().mapToInt(p -> p.text().codePointCount(0, p.text().length())).sum();
        if (length < 1 || length > maximum) throw new ClanException("INVALID_TAG_LENGTH");
        return input;
    }
    public static List<TagPart> parseTag(String input) {
        if (input == null || input.length() > 2048) throw new ClanException("INVALID_TAG");
        List<TagPart> parts = new ArrayList<>(); StringBuilder current = new StringBuilder(); String format = "";
        for (int i = 0; i < input.length();) {
            char c = input.charAt(i);
            if (c == '&' && i + 1 < input.length()) {
                char next = input.charAt(i + 1);
                if (next == '&') { current.append('&'); i += 2; continue; }
                String code = null;
                if (next == '#' && i + 8 <= input.length() && input.substring(i + 2, i + 8).matches("[0-9A-Fa-f]{6}")) {
                    code = input.substring(i, i + 8); i += 8;
                } else if ("0123456789abcdefklmnor".indexOf(Character.toLowerCase(next)) >= 0) {
                    code = "&" + Character.toLowerCase(next); i += 2;
                }
                if (code != null) {
                    if (!current.isEmpty()) { parts.add(new TagPart(current.toString(), format)); current.setLength(0); }
                    // Color and reset clear previous styles; decorations accumulate with the current color.
                    format = code.length() > 2 || "0123456789abcdefr".indexOf(code.charAt(1)) >= 0 ? code : format + code;
                    continue;
                }
            }
            int cp = input.codePointAt(i);
            // Whitelist printable ASCII plus letters/digits; exclude invisible/bidi/control/combining characters.
            if (!(cp >= 0x20 && cp <= 0x7e || cp >= 0x0400 && cp <= 0x052f && Character.isLetterOrDigit(cp))
                    || Character.getType(cp) == Character.FORMAT || Character.isISOControl(cp))
                throw new ClanException("INVALID_TAG_CHARACTER");
            current.appendCodePoint(cp); i += Character.charCount(cp);
        }
        if (!current.isEmpty()) parts.add(new TagPart(current.toString(), format));
        return List.copyOf(parts);
    }
    public static String visibleTag(String input) {
        return parseTag(input).stream().map(TagPart::text).collect(java.util.stream.Collectors.joining());
    }
}
