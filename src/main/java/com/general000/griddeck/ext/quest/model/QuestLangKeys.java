package com.general000.griddeck.ext.quest.model;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java BetterQuesting GTNH 2.9.0 localization key and rich-text utilities.
 * <p>
 * GTNH 2.9.0 BetterQuesting encodes 16-byte big-endian quest / questline UUIDs with
 * URL-safe Base64 without padding (matching {@code txloader/forceload/betterquesting/lang/zh_CN.lang}), e.g.:
 * <ul>
 *   <li>{@code 00000000-0000-0000-0000-000000000000} -&gt; {@code AAAAAAAAAAAAAAAAAAAAAA}</li>
 *   <li>{@code 00000000-0000-0000-0000-0000000001ba} -&gt; {@code AAAAAAAAAAAAAAAAAAABug}</li>
 * </ul>
 */
public final class QuestLangKeys {

    private static final Pattern MC_COLOR_ALL = Pattern.compile("\u00A7[0-9a-fA-Fk-oK-OrR]");
    private static final Pattern MC_COLOR_FIRST = Pattern.compile("\u00A7[0-9a-fA-F]");
    private static final Pattern LANG_KEY_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]*(?:\\.[A-Za-z0-9_-]+)+$");
    private static final Pattern BQ_RICH_TAG = Pattern.compile(
        "\\[(?:/)?(?:note|warn|url|quest|img)(?:=[^\\]]*)?\\]", Pattern.CASE_INSENSITIVE);

    private QuestLangKeys() {}

    /**
     * Encodes a {@link UUID} as 16 big-endian bytes using Base64 URL-safe alphabet without padding.
     */
    public static String encodeUuidBase64Url(UUID uuid) {
        if (uuid == null) {
            return "";
        }
        byte[] bytes = ByteBuffer.allocate(16)
            .putLong(uuid.getMostSignificantBits())
            .putLong(uuid.getLeastSignificantBits())
            .array();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String questLineNameKey(UUID lineUuid) {
        String b64 = encodeUuidBase64Url(lineUuid);
        return b64.isEmpty() ? "" : ("betterquesting.questline." + b64 + ".name");
    }

    public static String questLineDescKey(UUID lineUuid) {
        String b64 = encodeUuidBase64Url(lineUuid);
        return b64.isEmpty() ? "" : ("betterquesting.questline." + b64 + ".desc");
    }

    public static String questNameKey(UUID questUuid) {
        String b64 = encodeUuidBase64Url(questUuid);
        return b64.isEmpty() ? "" : ("betterquesting.quest." + b64 + ".name");
    }

    public static String questDescKey(UUID questUuid) {
        String b64 = encodeUuidBase64Url(questUuid);
        return b64.isEmpty() ? "" : ("betterquesting.quest." + b64 + ".desc");
    }

    /**
     * Returns {@code true} if {@code raw} looks like a Minecraft / mod / BetterQuesting localization key
     * (e.g. {@code betterquesting.*}, {@code gtnh.*}, {@code quest.*}, {@code bq_standard.*}, etc.).
     */
    public static boolean looksLikeLangKey(String raw) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.indexOf(' ') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            return false;
        }
        if (trimmed.startsWith("betterquesting.")
            || trimmed.startsWith("gtnh.")
            || trimmed.startsWith("quest.")
            || trimmed.startsWith("bq_standard.")
            || trimmed.startsWith("bq.")) {
            return true;
        }
        return LANG_KEY_PATTERN.matcher(trimmed).matches();
    }

    /**
     * Normalizes BetterQuesting rich description line breaks ({@code \r\n}, {@code \r}, {@code %n} -&gt; {@code \n})
     * while preserving {@code [note]...[/note]}, {@code [warn]...[/warn]}, {@code [url]...[/url]}, and {@code §} codes.
     */
    public static String normalizeRichDescription(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        s = s.replace("%n", "\n");
        return s.trim();
    }

    /**
     * Converts a BetterQuesting description into clean plain text ({@code %n} -&gt; {@code \n},
     * {@code §} formatting stripped, {@code [note]/[warn]/[url]} tags cleaned) for backwards compatibility.
     */
    public static String toPlainDescription(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String normalized = normalizeRichDescription(raw);
        String noTags = BQ_RICH_TAG.matcher(normalized).replaceAll("");
        return stripColorCodes(noTags);
    }

    public static String extractFirstColorCode(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        Matcher m = MC_COLOR_FIRST.matcher(raw);
        return m.find() ? m.group() : "";
    }

    public static String stripColorCodes(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return MC_COLOR_ALL.matcher(raw).replaceAll("").trim();
    }
}
