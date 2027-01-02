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

/** Compact prefix index for the eight-key stroke input layout. */
public final class StrokeIndex {
    public interface TokenIdLookup {
        int[] lookup(String[] texts);
    }

    private static final class Entry {
        final String code;
        final String wildcardMask;
        final int tokenId;

        Entry(String code, String wildcardMask, int tokenId) {
            this.code = code;
            this.wildcardMask = wildcardMask;
            this.tokenId = tokenId;
        }
    }

    private final Entry[] entries;
    private final Map<Integer, List<Entry>> entriesByTokenId;
    private final int maxCodeLength;

    private StrokeIndex(List<Entry> entries) {
        this.entries = entries.toArray(new Entry[0]);
        this.entriesByTokenId = new java.util.HashMap<>();
        int maxLength = 0;
        for (Entry entry : this.entries) {
            this.entriesByTokenId.computeIfAbsent(
                    entry.tokenId, ignored -> new ArrayList<>()).add(entry);
            maxLength = Math.max(maxLength, entry.code.length());
        }
        this.maxCodeLength = maxLength;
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
                int firstTab = line.indexOf('\t');
                int secondTab = firstTab < 0 ? -1 : line.indexOf('\t', firstTab + 1);
                if (firstTab <= 0 || secondTab <= firstTab + 1
                        || secondTab == line.length() - 1) continue;
                String code = line.substring(0, firstTab);
                String text = line.substring(firstTab + 1, secondTab);
                String wildcardMask = line.substring(secondTab + 1);
                if (!isValidCode(code)
                        || code.length() != wildcardMask.length()
                        || !isValidWildcardMask(wildcardMask)
                        || text.codePointCount(0, text.length()) != 1) continue;
                raw.add(new String[]{code, text, wildcardMask});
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
            if (tokenId > 0) entries.add(new Entry(row[0], row[2], tokenId));
        }
        Collections.sort(entries, Comparator.comparing((Entry e) -> e.code));
        return new StrokeIndex(entries);
    }

    /** Return token IDs matching a stroke prefix. Key '1' matches one non-basic
     * stroke (折、钩、提), or may be ignored to preserve matches without it.
     */
    public int[] findTokenIds(String prefix) {
        if (!isValidQuery(prefix) || entries.length == 0) return new int[0];

        List<Integer> result = new ArrayList<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        if (prefix.indexOf('1') < 0) {
            int low = lowerBound(prefix);
            for (int i = low; i < entries.length && entries[i].code.startsWith(prefix); i++) {
                Entry entry = entries[i];
                if (seen.add(entry.tokenId)) result.add(entry.tokenId);
            }
        } else {
            byte[][] memo = new byte[prefix.length() + 1][maxCodeLength + 1];
            int[][] memoStamp = new int[prefix.length() + 1][maxCodeLength + 1];
            int stamp = 0;
            for (Entry entry : entries) {
                if (matchesPrefix(entry.code, entry.wildcardMask, prefix,
                        memo, memoStamp, ++stamp) && seen.add(entry.tokenId)) {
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
        byte[][] memo = new byte[code.length() + 1][maxCodeLength + 1];
        int[][] memoStamp = new int[code.length() + 1][maxCodeLength + 1];
        int stamp = 0;
        for (Entry entry : tokenEntries) {
            if (matchesExact(entry.code, entry.wildcardMask, code,
                    memo, memoStamp, ++stamp)) return true;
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

    private static boolean matchesPrefix(String fullCode, String wildcardMask,
                                         String query, byte[][] memo,
                                         int[][] memoStamp, int stamp) {
        return matches(fullCode, wildcardMask, query, 0, 0,
                memo, memoStamp, stamp, false);
    }

    private static boolean matchesExact(String fullCode, String wildcardMask,
                                        String query, byte[][] memo,
                                        int[][] memoStamp, int stamp) {
        return matches(fullCode, wildcardMask, query, 0, 0,
                memo, memoStamp, stamp, true);
    }

    private static boolean matches(String fullCode, String wildcardMask,
                                   String query, int queryIndex, int codeIndex,
                                   byte[][] memo, int[][] memoStamp, int stamp,
                                   boolean exact) {
        if (queryIndex == query.length()) {
            return exact ? codeIndex == fullCode.length() : codeIndex > 0;
        }
        if (memoStamp[queryIndex][codeIndex] == stamp) {
            return memo[queryIndex][codeIndex] == 1;
        }

        boolean matched;
        char expected = query.charAt(queryIndex);
        if (expected == '1') {
            matched = matches(fullCode, wildcardMask, query,
                    queryIndex + 1, codeIndex, memo, memoStamp, stamp, exact);
            if (!matched && codeIndex < fullCode.length()
                    && wildcardMask.charAt(codeIndex) == '1') {
                matched = matches(fullCode, wildcardMask, query,
                        queryIndex + 1, codeIndex + 1,
                        memo, memoStamp, stamp, exact);
            }
        } else {
            matched = codeIndex < fullCode.length()
                    && fullCode.charAt(codeIndex) == expected
                    && matches(fullCode, wildcardMask, query,
                            queryIndex + 1, codeIndex + 1,
                            memo, memoStamp, stamp, exact);
        }
        memoStamp[queryIndex][codeIndex] = stamp;
        memo[queryIndex][codeIndex] = (byte) (matched ? 1 : 2);
        return matched;
    }

    private static boolean isValidQuery(String code) {
        if (code == null || code.isEmpty()) return false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '1' || c > '9') return false;
        }
        return true;
    }

    private static boolean isValidCode(String code) {
        if (code.isEmpty()) return false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '2' || c > '9') return false;
        }
        return true;
    }

    private static boolean isValidWildcardMask(String mask) {
        for (int i = 0; i < mask.length(); i++) {
            char c = mask.charAt(i);
            if (c != '0' && c != '1') return false;
        }
        return true;
    }
}
