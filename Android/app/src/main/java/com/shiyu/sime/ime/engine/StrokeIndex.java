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
            "2468", "3", "5", "245", "26", "28", "37", "47",
            "39", "7", "7", "7", "7", "79", "79", "79",
            "7", "79", "7", "589", "7", "589", "7", "79",
            "7", "7", "79", "27", "47", "69", "5", "69"
    };

    private static final class Entry {
        final String encodedStrokeIds;
        final int[] strokeIds;
        final int tokenId;
        final int[] spatialStrokeIds;

        Entry(String encodedStrokeIds, int[] strokeIds, int tokenId,
              int[] spatialStrokeIds) {
            this.encodedStrokeIds = encodedStrokeIds;
            this.strokeIds = strokeIds;
            this.tokenId = tokenId;
            this.spatialStrokeIds = spatialStrokeIds;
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
        return load(input, null, lookup);
    }

    /** Load the standard stroke index and optional per-stroke position bounds. */
    public static StrokeIndex load(InputStream input, InputStream positionInput,
                                   TokenIdLookup lookup) throws IOException {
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

        Map<String, byte[]> positionBounds = new java.util.HashMap<>();
        if (positionInput != null) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(positionInput, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty() || line.charAt(0) == '#') continue;
                    int tab = line.indexOf('\t');
                    if (tab <= 0 || tab == line.length() - 1) continue;
                    String text = line.substring(0, tab);
                    String encodedBounds = line.substring(tab + 1);
                    if (text.codePointCount(0, text.length()) != 1
                            || encodedBounds.isEmpty()
                            || (encodedBounds.length() % 10) != 0) continue;
                    positionBounds.put(text, decodePositionBounds(encodedBounds));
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
                int[] strokeIds = decodeStrokeIds(row[0]);
                byte[] bounds = positionBounds.get(row[1]);
                int[] spatialStrokeIds = bounds != null
                        && bounds.length == strokeIds.length * 5
                        ? buildSpatialStrokeOrder(strokeIds, bounds) : null;
                entries.add(new Entry(row[0], strokeIds, tokenId, spatialStrokeIds));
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

        // Collect both match classes independently, then merge by the source
        // index order. A token's position is determined by its earliest matching
        // entry, not by whether it matched standard or spatial stroke order.
        LinkedHashMap<Integer, Integer> standard =
                collectMatches(prefix, false);
        LinkedHashMap<Integer, Integer> spatial =
                collectMatches(prefix, true);
        LinkedHashMap<Integer, Integer> merged = new LinkedHashMap<>(standard);
        for (Map.Entry<Integer, Integer> match : spatial.entrySet()) {
            Integer previous = merged.get(match.getKey());
            if (previous == null || match.getValue() < previous) {
                merged.put(match.getKey(), match.getValue());
            }
        }

        List<Map.Entry<Integer, Integer>> ordered =
                new ArrayList<>(merged.entrySet());
        Collections.sort(ordered, Comparator.comparingInt(Map.Entry::getValue));
        int[] ids = new int[ordered.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = ordered.get(i).getKey();
        }
        return ids;
    }

    /**
     * Collect token IDs matching one stroke-order index. The value records
     * the entry's original position so standard and spatial matches can be
     * merged without giving either match class an ordering advantage.
     */
    private LinkedHashMap<Integer, Integer> collectMatches(
            String prefix, boolean spatial) {
        LinkedHashMap<Integer, Integer> matches = new LinkedHashMap<>();
        byte[][] memo = new byte[prefix.length() + 1][maxCodeLength + 1];
        int[][] memoStamp = new int[prefix.length() + 1][maxCodeLength + 1];
        int stamp = 0;
        for (int i = 0; i < entries.length; i++) {
            Entry entry = entries[i];
            int[] strokeIds = spatial ? entry.spatialStrokeIds : entry.strokeIds;
            if (strokeIds == null) continue;
            if (matchesPrefix(strokeIds, prefix, memo, memoStamp, ++stamp)) {
                matches.putIfAbsent(entry.tokenId, i);
            }
        }
        return matches;
    }

    /**
     * Return the best prefix-match tier for each supplied token ID:
     * 0 = standard stroke order, 1 = spatial order, and -1 = no match.
     */
    public int[] getMatchLevels(String code, int[] tokenIds) {
        if (!isValidQuery(code) || tokenIds == null || tokenIds.length == 0) {
            return new int[0];
        }
        int[] levels = new int[tokenIds.length];
        byte[][] memo = new byte[code.length() + 1][maxCodeLength + 1];
        int[][] memoStamp = new int[code.length() + 1][maxCodeLength + 1];
        int stamp = 0;
        for (int i = 0; i < tokenIds.length; i++) {
            int best = -1;
            List<Entry> tokenEntries = entriesByTokenId.get(tokenIds[i]);
            if (tokenEntries != null) {
                for (Entry entry : tokenEntries) {
                    int entryStamp = ++stamp;
                    if (matchesPrefix(entry.strokeIds, code, memo, memoStamp, entryStamp)) {
                        best = 0;
                        break;
                    }
                    if (entry.spatialStrokeIds != null
                            && matchesPrefix(entry.spatialStrokeIds, code,
                                    memo, memoStamp, ++stamp)) {
                        best = 1;
                    }
                }
            }
            levels[i] = best;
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

    /**
     * Build a stable spatial order from per-stroke bounds. A relation is added
     * only when strokes are separated on one axis and clearly overlap on the
     * perpendicular axis. Intersecting or diagonally separated bounds remain
     * in their original relative order.
     */
    private static int[] buildSpatialStrokeOrder(int[] strokeIds, byte[] bounds) {
        int count = strokeIds.length;
        if (count < 2 || bounds.length != count * 5) return null;

        boolean[][] before = new boolean[count][count];
        int[] indegree = new int[count];
        for (int i = 0; i < count; i++) {
            int iMinX = unpadMinCoordinate(bounds[i * 5 + 1] & 0xff);
            int iMinY = unpadMinCoordinate(bounds[i * 5 + 2] & 0xff);
            int iMaxX = unpadMaxCoordinate(bounds[i * 5 + 3] & 0xff);
            int iMaxY = unpadMaxCoordinate(bounds[i * 5 + 4] & 0xff);
            for (int j = i + 1; j < count; j++) {
                int jMinX = unpadMinCoordinate(bounds[j * 5 + 1] & 0xff);
                int jMinY = unpadMinCoordinate(bounds[j * 5 + 2] & 0xff);
                int jMaxX = unpadMaxCoordinate(bounds[j * 5 + 3] & 0xff);
                int jMaxY = unpadMaxCoordinate(bounds[j * 5 + 4] & 0xff);

                if (iMaxX < jMinX
                        && projectionsClearlyOverlap(iMinY, iMaxY, jMinY, jMaxY)) {
                    addSpatialEdge(before, indegree, i, j);
                } else if (jMaxX < iMinX
                        && projectionsClearlyOverlap(iMinY, iMaxY, jMinY, jMaxY)) {
                    addSpatialEdge(before, indegree, j, i);
                } else if (iMinY > jMaxY
                        && projectionsClearlyOverlap(iMinX, iMaxX, jMinX, jMaxX)) {
                    addSpatialEdge(before, indegree, i, j);
                } else if (jMinY > iMaxY
                        && projectionsClearlyOverlap(iMinX, iMaxX, jMinX, jMaxX)) {
                    addSpatialEdge(before, indegree, j, i);
                }
            }
        }

        int[] order = new int[count];
        boolean[] used = new boolean[count];
        boolean changed = false;
        for (int position = 0; position < count; position++) {
            int chosen = -1;
            // Stable topological sort: among currently unconstrained strokes,
            // retain the original standard stroke order.
            for (int i = 0; i < count; i++) {
                if (!used[i] && indegree[i] == 0) {
                    chosen = i;
                    break;
                }
            }
            // Conflicting spatial constraints are ambiguous: do not reorder.
            if (chosen < 0) return null;
            order[position] = chosen;
            used[chosen] = true;
            if (chosen != position) changed = true;
            for (int j = 0; j < count; j++) {
                if (before[chosen][j]) indegree[j]--;
            }
        }
        if (!changed) return null;

        int[] reordered = new int[count];
        for (int i = 0; i < count; i++) reordered[i] = strokeIds[order[i]];
        return reordered;
    }

    /** Remove the 3-unit expansion applied when position bounds were encoded. */
    private static int unpadMinCoordinate(int value) {
        return value == 0 ? 0 : Math.min(255, value + 3);
    }

    private static int unpadMaxCoordinate(int value) {
        return value == 255 ? 255 : Math.max(0, value - 3);
    }

    private static void addSpatialEdge(boolean[][] before, int[] indegree,
                                        int from, int to) {
        if (!before[from][to]) {
            before[from][to] = true;
            indegree[to]++;
        }
    }

    /** Require meaningful overlap, with a small tolerance for near-zero-width strokes. */
    private static boolean projectionsClearlyOverlap(int aMin, int aMax,
                                                       int bMin, int bMax) {
        int overlap = Math.min(aMax, bMax) - Math.max(aMin, bMin);
        if (overlap > 0) {
            int smallerSpan = Math.min(aMax - aMin, bMax - bMin);
            return smallerSpan <= 0 || overlap * 4 >= smallerSpan;
        }
        if (aMin == aMax && bMin == bMax) {
            return Math.abs(aMin - bMin) <= 3;
        }
        if (aMin == aMax) return aMin >= bMin - 3 && aMin <= bMax + 3;
        if (bMin == bMax) return bMin >= aMin - 3 && bMin <= aMax + 3;
        return false;
    }

    private static byte[] decodePositionBounds(String encoded) {
        byte[] bounds = new byte[encoded.length() / 2];
        for (int i = 0; i < bounds.length; i++) {
            bounds[i] = (byte) Integer.parseInt(
                    encoded.substring(i * 2, i * 2 + 2), 16);
        }
        return bounds;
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
