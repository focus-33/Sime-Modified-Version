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

    /** Human-readable names for source stroke IDs (0..31). */
    private static final String[] STROKE_NAMES = {
            "点", "横", "竖", "撇", "捺", "提", "横折", "横撇",
            "横钩", "横折钩", "横折提", "横折弯", "横折折", "横斜钩",
            "横折弯钩", "横撇弯钩", "横折折撇", "横折折折钩", "横折折折",
            "竖提", "竖折", "竖钩", "竖弯", "竖弯钩", "竖折撇",
            "竖折折", "竖折折钩", "撇点", "撇折", "斜钩", "弯钩", "卧钩"
    };

    /** Allowed keyboard keys for each source stroke ID (0..31). */
    private static final String[] KEYS_BY_SOURCE_ID = {
            "268", "3", "5", "245", "26", "28", "37", "47",
            "39", "7", "7", "7", "7", "79", "79", "79",
            "7", "79", "7", "589", "7", "589", "7", "79",
            "7", "7", "79", "27", "47", "69", "5", "69"
    };

    private static final class Entry {
        final String encodedStrokeIds;
        final int[] strokeIds;
        final int tokenId;

        Entry(String encodedStrokeIds, int[] strokeIds, int tokenId) {
            this.encodedStrokeIds = encodedStrokeIds;
            this.strokeIds = strokeIds;
            this.tokenId = tokenId;
        }
    }

    private final Entry[] entries;
    private final Map<Integer, List<Entry>> entriesByTokenId;
    private final int maxCodeLength;
    private final int[] strokeFrequencies;

    private StrokeIndex(List<Entry> entries) {
        this.entries = entries.toArray(new Entry[0]);
        this.entriesByTokenId = new java.util.HashMap<>();
        this.strokeFrequencies = new int[STROKE_NAMES.length];
        int maxLength = 0;
        for (Entry entry : this.entries) {
            this.entriesByTokenId.computeIfAbsent(
                    entry.tokenId, ignored -> new ArrayList<>()).add(entry);
            maxLength = Math.max(maxLength, entry.strokeIds.length);
            for (int strokeId : entry.strokeIds) {
                if (strokeId >= 0 && strokeId < strokeFrequencies.length) {
                    strokeFrequencies[strokeId]++;
                }
            }
        }
        this.maxCodeLength = maxLength;
    }

    /** Return every stroke mapped to a key, ordered by corpus frequency. */
    public String getStrokeNamesForKey(char key) {
        if (key < '1' || key > '9') return "";
        List<Integer> strokeIds = new ArrayList<>();
        for (int i = 0; i < KEYS_BY_SOURCE_ID.length; i++) {
            boolean matchesKey = key == '1' ? i >= 5
                    : KEYS_BY_SOURCE_ID[i].indexOf(key) >= 0;
            if (matchesKey) strokeIds.add(i);
        }
        Collections.sort(strokeIds, (left, right) -> {
            int byFrequency = Integer.compare(
                    strokeFrequencies[right], strokeFrequencies[left]);
            return byFrequency != 0 ? byFrequency : Integer.compare(left, right);
        });
        StringBuilder result = new StringBuilder();
        for (int strokeId : strokeIds) {
            if (result.length() > 0) result.append("、");
            result.append(STROKE_NAMES[strokeId]);
        }
        return result.toString();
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
                String encodedIds = line.substring(0, tab);
                String text = line.substring(tab + 1);
                if (!isValidEncodedStrokeIds(encodedIds)
                        || text.codePointCount(0, text.length()) != 1) continue;
                raw.add(new String[]{encodedIds, text});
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
            if (tokenId > 0) {
                entries.add(new Entry(row[0], decodeStrokeIds(row[0]), tokenId));
            }
        }
        Collections.sort(entries, Comparator.comparing(e -> e.encodedStrokeIds));
        return new StrokeIndex(entries);
    }

    /** Return token IDs matching a stroke prefix. Key '1' matches one non-basic
     * stroke (折、钩、提等), or may be ignored except for the exact queries 12/17.
     */
    public int[] findTokenIds(String prefix) {
        if (!isValidQuery(prefix) || entries.length == 0) return new int[0];

        List<Integer> result = new ArrayList<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        byte[][] memo = new byte[prefix.length() + 1][maxCodeLength + 1];
        int[][] memoStamp = new int[prefix.length() + 1][maxCodeLength + 1];
        int stamp = 0;
        for (Entry entry : entries) {
            if (matchesPrefix(entry.strokeIds, prefix, memo, memoStamp, ++stamp)
                    && seen.add(entry.tokenId)) {
                result.add(entry.tokenId);
            }
        }

        // Add bounded out-of-order matches after every standard-order match.
        byte[][][] swapMemo = new byte[prefix.length() + 1]
                [maxCodeLength + 1][MAX_TOLERANT_SWAPS + 1];
        int[][][] swapMemoStamp = new int[prefix.length() + 1]
                [maxCodeLength + 1][MAX_TOLERANT_SWAPS + 1];
        int swapStamp = 0;
        for (Entry entry : entries) {
            if (seen.contains(entry.tokenId)) continue;
            int swaps = minimumPrefixSwaps(entry.strokeIds, prefix,
                    0, 0, MAX_TOLERANT_SWAPS,
                    swapMemo, swapMemoStamp, ++swapStamp);
            if (swaps > 0 && swaps <= MAX_TOLERANT_SWAPS
                    && seen.add(entry.tokenId)) {
                result.add(entry.tokenId);
            }
        }

        int[] ids = new int[result.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = result.get(i);
        return ids;
    }

    /**
     * Return the best prefix-match tier for each supplied token ID:
     * 0 = standard order, 1 = one adjacent transposition, and -1 = no match.
     */
    public int[] getMatchLevels(String code, int[] tokenIds) {
        if (!isValidQuery(code) || tokenIds == null || tokenIds.length == 0) {
            return new int[0];
        }
        int[] levels = new int[tokenIds.length];
        byte[][] orderedMemo = new byte[code.length() + 1][maxCodeLength + 1];
        int[][] orderedMemoStamp = new int[code.length() + 1][maxCodeLength + 1];
        byte[][][] swapMemo = new byte[code.length() + 1]
                [maxCodeLength + 1][MAX_TOLERANT_SWAPS + 1];
        int[][][] swapMemoStamp = new int[code.length() + 1]
                [maxCodeLength + 1][MAX_TOLERANT_SWAPS + 1];
        int stamp = 0;
        for (int i = 0; i < tokenIds.length; i++) {
            int best = MAX_TOLERANT_SWAPS + 1;
            List<Entry> tokenEntries = entriesByTokenId.get(tokenIds[i]);
            if (tokenEntries != null) {
                for (Entry entry : tokenEntries) {
                    int entryStamp = ++stamp;
                    if (matchesPrefix(entry.strokeIds, code,
                            orderedMemo, orderedMemoStamp, entryStamp)) {
                        best = 0;
                        break;
                    }
                    int swaps = minimumPrefixSwaps(entry.strokeIds, code,
                            0, 0, MAX_TOLERANT_SWAPS,
                            swapMemo, swapMemoStamp, entryStamp);
                    if (swaps < best) best = swaps;
                    if (best == 0) break;
                }
            }
            levels[i] = best <= MAX_TOLERANT_SWAPS ? best : -1;
        }
        return levels;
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
            if (matchesExact(entry.strokeIds, code, memo, memoStamp, ++stamp)) return true;
        }
        return false;
    }

    private static boolean matchesPrefix(int[] strokeIds, String query,
                                         byte[][] memo, int[][] memoStamp, int stamp) {
        return matches(strokeIds, query, 0, 0, memo, memoStamp, stamp, false);
    }

    private static boolean matchesExact(int[] strokeIds, String query,
                                        byte[][] memo, int[][] memoStamp, int stamp) {
        return matches(strokeIds, query, 0, 0, memo, memoStamp, stamp, true);
    }

    private static boolean matches(int[] strokeIds, String query,
                                   int queryIndex, int strokeIndex,
                                   byte[][] memo, int[][] memoStamp, int stamp,
                                   boolean exact) {
        if (queryIndex == query.length()) {
            return exact ? strokeIndex == strokeIds.length : strokeIndex > 0;
        }
        if (memoStamp[queryIndex][strokeIndex] == stamp) {
            return memo[queryIndex][strokeIndex] == 1;
        }

        boolean matched;
        char expected = query.charAt(queryIndex);
        if (expected == '1') {
            boolean maySkip = !(query.length() == 2
                    && (query.equals("12") || query.equals("17")));
            matched = maySkip && matches(strokeIds, query,
                    queryIndex + 1, strokeIndex, memo, memoStamp, stamp, exact);
            if (!matched && strokeIndex < strokeIds.length
                    && strokeIds[strokeIndex] >= 5) {
                matched = matches(strokeIds, query,
                        queryIndex + 1, strokeIndex + 1,
                        memo, memoStamp, stamp, exact);
            }
        } else {
            matched = strokeIndex < strokeIds.length
                    && keyMatches(strokeIds[strokeIndex], expected)
                    && matches(strokeIds, query,
                            queryIndex + 1, strokeIndex + 1,
                            memo, memoStamp, stamp, exact);
        }
        memoStamp[queryIndex][strokeIndex] = stamp;
        memo[queryIndex][strokeIndex] = (byte) (matched ? 1 : 2);
        return matched;
    }

    private static final int MAX_TOLERANT_SWAPS = 1;

    /**
     * Find the minimum number of bounded transpositions needed to match a
     * prefix. Wildcard key '1' keeps its original skip/consume semantics and
     * is deliberately excluded from transpositions.
     */
    private static int minimumPrefixSwaps(int[] strokeIds, String query,
                                          int queryIndex, int strokeIndex,
                                          int swapsRemaining,
                                          byte[][][] memo, int[][][] memoStamp,
                                          int stamp) {
        if (queryIndex == query.length()) return strokeIndex > 0 ? 0 : 3;
        if (memoStamp[queryIndex][strokeIndex][swapsRemaining] == stamp) {
            return memo[queryIndex][strokeIndex][swapsRemaining] - 1;
        }

        final int noMatch = MAX_TOLERANT_SWAPS + 1;
        int best = noMatch;
        char expected = query.charAt(queryIndex);
        if (expected == '1') {
            boolean maySkip = !(query.length() == 2
                    && (query.equals("12") || query.equals("17")));
            if (maySkip) {
                best = minimumPrefixSwaps(strokeIds, query,
                        queryIndex + 1, strokeIndex, swapsRemaining,
                        memo, memoStamp, stamp);
            }
            if (strokeIndex < strokeIds.length && strokeIds[strokeIndex] >= 5) {
                int consumed = minimumPrefixSwaps(strokeIds, query,
                        queryIndex + 1, strokeIndex + 1, swapsRemaining,
                        memo, memoStamp, stamp);
                if (consumed < best) best = consumed;
            }
        } else {
            if (strokeIndex < strokeIds.length
                    && keyMatches(strokeIds[strokeIndex], expected)) {
                best = minimumPrefixSwaps(strokeIds, query,
                        queryIndex + 1, strokeIndex + 1, swapsRemaining,
                        memo, memoStamp, stamp);
            }

            if (swapsRemaining >= 1 && queryIndex + 1 < query.length()
                    && strokeIndex + 1 < strokeIds.length
                    && query.charAt(queryIndex + 1) != '1'
                    && keyMatches(strokeIds[strokeIndex], query.charAt(queryIndex + 1))
                    && keyMatches(strokeIds[strokeIndex + 1], expected)) {
                int swapped = minimumPrefixSwaps(strokeIds, query,
                        queryIndex + 2, strokeIndex + 2, swapsRemaining - 1,
                        memo, memoStamp, stamp);
                if (swapped < noMatch && swapped + 1 < best) {
                    best = swapped + 1;
                }
            }

        }

        memoStamp[queryIndex][strokeIndex][swapsRemaining] = stamp;
        memo[queryIndex][strokeIndex][swapsRemaining] = (byte) (best + 1);
        return best;
    }

    private static boolean keyMatches(int sourceStrokeId, char key) {
        return sourceStrokeId >= 0 && sourceStrokeId < KEYS_BY_SOURCE_ID.length
                && KEYS_BY_SOURCE_ID[sourceStrokeId].indexOf(key) >= 0;
    }

    private static boolean isValidQuery(String code) {
        if (code == null || code.isEmpty()) return false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '1' || c > '9') return false;
        }
        return true;
    }

    private static boolean isValidEncodedStrokeIds(String encoded) {
        if (encoded == null || encoded.isEmpty() || (encoded.length() & 1) != 0) {
            return false;
        }
        for (int i = 0; i < encoded.length(); i += 2) {
            int high = Character.digit(encoded.charAt(i), 16);
            int low = Character.digit(encoded.charAt(i + 1), 16);
            int id = (high << 4) | low;
            if (high < 0 || low < 0 || id >= KEYS_BY_SOURCE_ID.length) return false;
        }
        return true;
    }

    private static int[] decodeStrokeIds(String encoded) {
        int[] ids = new int[encoded.length() / 2];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = Integer.parseInt(encoded.substring(i * 2, i * 2 + 2), 16);
        }
        return ids;
    }
}
