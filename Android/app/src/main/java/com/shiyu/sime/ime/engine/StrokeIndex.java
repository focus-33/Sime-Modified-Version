package com.shiyu.sime.ime.engine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Compact prefix index for the seven-class stroke input layout. */
public final class StrokeIndex {
    public interface TokenIdLookup {
        int[] lookup(String[] texts);
    }

    private static final class Entry {
        final String code;
        final int tokenId;

        Entry(String code, int tokenId) {
            this.code = code;
            this.tokenId = tokenId;
        }
    }

    private final Entry[] entries;
    private final Map<Integer, List<Entry>> entriesByTokenId;

    private StrokeIndex(List<Entry> entries) {
        this.entries = entries.toArray(new Entry[0]);
        this.entriesByTokenId = new java.util.HashMap<>();
        for (Entry entry : this.entries) {
            this.entriesByTokenId.computeIfAbsent(
                    entry.tokenId, ignored -> new ArrayList<>()).add(entry);
        }
    }

    public static StrokeIndex load(InputStream input, TokenIdLookup lookup)
            throws IOException {
        if (input == null || lookup == null) return new StrokeIndex(Collections.emptyList());

        List<String[]> raw = new ArrayList<>();
        Map<String, Integer> textIndexes = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab == line.length() - 1) continue;
                String code = line.substring(0, tab);
                String text = line.substring(tab + 1);
                if (!isValidCode(code) || text.codePointCount(0, text.length()) != 1) continue;
                raw.add(new String[]{code, text});
                if (!textIndexes.containsKey(text)) {
                    textIndexes.put(text, textIndexes.size());
                }
            }
        }

        String[] texts = textIndexes.keySet().toArray(new String[0]);
        int[] ids = lookup.lookup(texts);
        if (ids == null || ids.length != texts.length) {
            throw new IOException("Invalid native stroke token map");
        }

        List<Entry> entries = new ArrayList<>(raw.size());
        for (String[] row : raw) {
            int index = textIndexes.get(row[1]);
            int tokenId = ids[index];
            if (tokenId > 0) entries.add(new Entry(row[0], tokenId));
        }
        Collections.sort(entries, Comparator
                .comparing((Entry e) -> e.code));
        return new StrokeIndex(entries);
    }

    /** Return token IDs whose stroke sequence matches the entered prefix.
     * The digit '8' is a wildcard matching any one of the seven stroke classes.
     */
    public int[] findTokenIds(String prefix) {
        if (!isValidQuery(prefix) || entries.length == 0) return new int[0];

        List<Integer> result = new ArrayList<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        if (prefix.indexOf('8') < 0) {
            int low = lowerBound(prefix);
            for (int i = low; i < entries.length && entries[i].code.startsWith(prefix); i++) {
                Entry entry = entries[i];
                if (seen.add(entry.tokenId)) result.add(entry.tokenId);
            }
        } else {
            for (Entry entry : entries) {
                if (matchesPrefix(entry.code, prefix) && seen.add(entry.tokenId)) {
                    result.add(entry.tokenId);
                }
            }
        }
        int[] ids = new int[result.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = result.get(i);
        return ids;
    }

    /** True when this token's complete stroke sequence matches the entered code. */
    public boolean isExactMatch(String code, int tokenId) {
        if (!isValidQuery(code) || tokenId <= 0) return false;
        List<Entry> tokenEntries = entriesByTokenId.get(tokenId);
        if (tokenEntries == null) return false;
        for (Entry entry : tokenEntries) {
            if (entry.code.length() == code.length()
                    && matchesPrefix(entry.code, code)) return true;
        }
        return false;
    }

    private int lowerBound(String prefix) {
        int low = 0;
        int high = entries.length;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (entries[mid].code.compareTo(prefix) < 0) low = mid + 1;
            else high = mid;
        }
        return low;
    }

    private static boolean matchesPrefix(String fullCode, String query) {
        if (fullCode.length() < query.length()) return false;
        for (int i = 0; i < query.length(); i++) {
            char expected = query.charAt(i);
            if (expected != '8' && expected != fullCode.charAt(i)) return false;
        }
        return true;
    }

    private static boolean isValidQuery(String code) {
        if (code == null || code.isEmpty()) return false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '2' || c > '9') return false;
        }
        return true;
    }

    private static boolean isValidCode(String code) {
        if (code.isEmpty()) return false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '2' || c > '9' || c == '8') return false;
        }
        return true;
    }
}
