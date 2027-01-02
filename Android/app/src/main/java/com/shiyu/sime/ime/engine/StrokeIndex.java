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
            "2468", "23", "5", "245", "26", "28", "37", "47",
            "39", "7", "7", "7", "7", "79", "79", "79",
            "7", "79", "7", "589", "7", "589", "7", "79",
            "7", "7", "79", "27", "47", "69", "5", "69"
    };

    /** Selectable stroke with stable source ID. */
    public static final class StrokeOption {
        public final int id;
        public final String name;
        public final int frequency;
        StrokeOption(int id, String name, int frequency) {
            this.id = id; this.name = name; this.frequency = frequency;
        }
    }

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

    /** ID-bearing choices ranked by corpus continuations after a mixed prefix. */
    public List<StrokeOption> getStrokeOptionsForKey(char key, String prefix, int[] selectedIds) {
        if (key < '1' || key > '9') return Collections.emptyList();
        List<Integer> ids = new ArrayList<>();
        for (int id = 0; id < KEYS_BY_SOURCE_ID.length; id++) {
            boolean mapped = key == '1' ? id >= 5 : KEYS_BY_SOURCE_ID[id].indexOf(key) >= 0;
            if (mapped) ids.add(id);
        }
        int[] contextual = null;
        if (prefix != null && !prefix.isEmpty()) {
            contextual = new int[STROKE_NAMES.length];
            for (Entry entry : entries) {
                boolean[] positions = new boolean[entry.strokeIds.length + 1];
                collectMixedPrefixPositions(entry.strokeIds, prefix, selectedIds, 0, 0,
                        positions, new boolean[prefix.length() + 1][entry.strokeIds.length + 1]);
                for (int p = 0; p < entry.strokeIds.length; p++) {
                    if (positions[p]) contextual[entry.strokeIds[p]]++;
                }
            }
            int matched = 0;
            for (int id : ids) matched += contextual[id];
            if (matched == 0) contextual = null;
        }
        final int[] frequencies = contextual != null ? contextual : strokeFrequencies;
        Collections.sort(ids, (a, b) -> {
            int byFrequency = Integer.compare(frequencies[b], frequencies[a]);
            return byFrequency != 0 ? byFrequency : Integer.compare(a, b);
        });
        List<StrokeOption> result = new ArrayList<>(ids.size());
        for (int id : ids) result.add(new StrokeOption(id, STROKE_NAMES[id], frequencies[id]));
        return result;
    }

    /** Return all stroke names mapped to a key, ordered by corpus frequency. */
    public String getStrokeNamesForKey(char key) {
        return getStrokeNamesForKey(key, "");
    }

    /** Rank mapped strokes by corpus continuations after the entered prefix. */
    public String getStrokeNamesForKey(char key, String prefix) {
        if (key < '1' || key > '9') return "";
        List<Integer> strokeIds = new ArrayList<>();
        for (int i = 0; i < KEYS_BY_SOURCE_ID.length; i++) {
            boolean matchesKey = key == '1' ? i >= 5
                    : KEYS_BY_SOURCE_ID[i].indexOf(key) >= 0;
            if (matchesKey) strokeIds.add(i);
        }
        int[] contextualFrequencies = null;
        if (prefix != null && !prefix.isEmpty()) {
            contextualFrequencies = new int[STROKE_NAMES.length];
            for (Entry entry : entries) {
                boolean[] nextPositions = new boolean[entry.strokeIds.length + 1];
                collectPrefixPositions(entry.strokeIds, prefix, 0, 0, nextPositions,
                        new boolean[prefix.length() + 1][entry.strokeIds.length + 1]);
                for (int position = 0; position < entry.strokeIds.length; position++) {
                    if (nextPositions[position]) contextualFrequencies[entry.strokeIds[position]]++;
                }
            }
            int matched = 0;
            for (int strokeId : strokeIds) matched += contextualFrequencies[strokeId];
            if (matched == 0) contextualFrequencies = null;
        }
        final int[] rankingFrequencies = contextualFrequencies != null
                ? contextualFrequencies : strokeFrequencies;
        Collections.sort(strokeIds, (left, right) -> {
            int byFrequency = Integer.compare(rankingFrequencies[right], rankingFrequencies[left]);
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
        int[] ids = new int[result.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = result.get(i);
        return ids;
    }

    /** Match selected IDs exactly and unselected positions by their digit-key mapping. */
    public int[] findTokenIds(String code, int[] selectedIds) {
        if (selectedIds == null || selectedIds.length == 0) return findTokenIds(code);
        if (!isValidQuery(code) || selectedIds.length != code.length() || entries.length == 0) return new int[0];
        for (int id : selectedIds) if (id < -1 || id >= STROKE_NAMES.length) return new int[0];
        List<Integer> result = new ArrayList<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        byte[][] memo = new byte[code.length() + 1][maxCodeLength + 1];
        int[][] memoStamp = new int[code.length() + 1][maxCodeLength + 1];
        int stamp = 0;
        for (Entry entry : entries) {
            if (matchesMixed(entry.strokeIds, code, selectedIds, 0, 0,
                    memo, memoStamp, ++stamp, false) && seen.add(entry.tokenId)) result.add(entry.tokenId);
        }
        int[] ids = new int[result.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = result.get(i);
        return ids;
    }

    /** True when the complete token stroke sequence matches a mixed query exactly. */
    public boolean isExactMatch(String code, int[] selectedIds, int tokenId) {
        if (!isValidQuery(code) || selectedIds == null
                || selectedIds.length != code.length() || tokenId <= 0) return false;
        List<Entry> tokenEntries = entriesByTokenId.get(tokenId);
        if (tokenEntries == null) return false;
        byte[][] memo = new byte[code.length() + 1][maxCodeLength + 1];
        int[][] memoStamp = new int[code.length() + 1][maxCodeLength + 1];
        int stamp = 0;
        for (Entry entry : tokenEntries) {
            if (matchesMixed(entry.strokeIds, code, selectedIds, 0, 0,
                    memo, memoStamp, ++stamp, true)) return true;
        }
        return false;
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

    /** Collect every position that can follow the digit prefix, honoring key 1 wildcard rules. */
    private static void collectPrefixPositions(int[] strokeIds, String query,
                                               int queryIndex, int strokeIndex,
                                               boolean[] positions, boolean[][] visited) {
        if (visited[queryIndex][strokeIndex]) return;
        visited[queryIndex][strokeIndex] = true;
        if (queryIndex == query.length()) {
            positions[strokeIndex] = true;
            return;
        }
        char expected = query.charAt(queryIndex);
        if (expected == '1') {
            boolean maySkip = !(query.length() == 2
                    && (query.equals("12") || query.equals("17")));
            if (maySkip) collectPrefixPositions(strokeIds, query, queryIndex + 1, strokeIndex, positions, visited);
            if (strokeIndex < strokeIds.length && strokeIds[strokeIndex] >= 5) {
                collectPrefixPositions(strokeIds, query, queryIndex + 1, strokeIndex + 1, positions, visited);
            }
        } else if (strokeIndex < strokeIds.length && keyMatches(strokeIds[strokeIndex], expected)) {
            collectPrefixPositions(strokeIds, query, queryIndex + 1, strokeIndex + 1, positions, visited);
        }
    }

    private static void collectMixedPrefixPositions(int[] strokes, String query, int[] selected,
            int qi, int si, boolean[] positions, boolean[][] visited) {
        if (visited[qi][si]) return;
        visited[qi][si] = true;
        if (qi == query.length()) { positions[si] = true; return; }
        int id = selected != null && qi < selected.length ? selected[qi] : -1;
        if (id >= 0) {
            if (si < strokes.length && strokes[si] == id)
                collectMixedPrefixPositions(strokes, query, selected, qi + 1, si + 1, positions, visited);
            return;
        }
        char expected = query.charAt(qi);
        if (expected == '1') {
            boolean maySkip = !(query.length() == 2 && (query.equals("12") || query.equals("17")));
            if (maySkip) collectMixedPrefixPositions(strokes, query, selected, qi + 1, si, positions, visited);
            if (si < strokes.length && strokes[si] >= 5)
                collectMixedPrefixPositions(strokes, query, selected, qi + 1, si + 1, positions, visited);
        } else if (si < strokes.length && keyMatches(strokes[si], expected)) {
            collectMixedPrefixPositions(strokes, query, selected, qi + 1, si + 1, positions, visited);
        }
    }

    private static boolean matchesMixed(int[] strokes, String code, int[] selected,
            int qi, int si, byte[][] memo, int[][] memoStamp, int stamp, boolean exact) {
        if (qi == code.length()) return exact ? si == strokes.length : si > 0;
        if (memoStamp[qi][si] == stamp) return memo[qi][si] == 1;
        boolean matched;
        int selectedId = selected[qi];
        if (selectedId >= 0) {
            matched = si < strokes.length && strokes[si] == selectedId
                    && matchesMixed(strokes, code, selected, qi + 1, si + 1,
                            memo, memoStamp, stamp, exact);
        } else {
            char expected = code.charAt(qi);
            if (expected == '1') {
                boolean maySkip = !(code.length() == 2 && (code.equals("12") || code.equals("17")));
                matched = maySkip && matchesMixed(strokes, code, selected, qi + 1, si,
                        memo, memoStamp, stamp, exact);
                if (!matched && si < strokes.length && strokes[si] >= 5)
                    matched = matchesMixed(strokes, code, selected, qi + 1, si + 1,
                            memo, memoStamp, stamp, exact);
            } else {
                matched = si < strokes.length && keyMatches(strokes[si], expected)
                        && matchesMixed(strokes, code, selected, qi + 1, si + 1,
                                memo, memoStamp, stamp, exact);
            }
        }
        memoStamp[qi][si] = stamp;
        memo[qi][si] = (byte) (matched ? 1 : 2);
        return matched;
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
