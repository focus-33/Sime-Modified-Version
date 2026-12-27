package com.shiyu.sime.ime.engine;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Persistent per-T9-code candidate ordering. Positions two through four move
 * up one place per selection; the first selection from position five or later
 * jumps to position five and is not automatically promoted again.
 */
public final class RepeatedCandidateMemory {
    /** A persisted rank promotion expires after one year (two shared half-lives). */
    public static final long PROMOTION_TTL_MS = 2L * LearningWeight.HALF_LIFE_MS;

    private static final class Entry {
        final String code;
        final String text;
        final int score;
        final float evidence;
        final long updatedAt;
        final long promotedAt;
        final int promotionRank;
        Entry(String code, String text, int score, float evidence, long updatedAt, long promotedAt, int promotionRank) {
            this.code = code;
            this.text = text;
            this.score = score;
            this.evidence = evidence;
            this.updatedAt = updatedAt;
            this.promotedAt = promotedAt;
            this.promotionRank = promotionRank;
        }
    }

    private final File file;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<String, String> lastSelected = new LinkedHashMap<>();

    public RepeatedCandidateMemory(File file) {
        this.file = file;
        load();
    }

    /**
     * Candidates selected at position five or later jump to position five on their
     * first selection. Later selections do not automatically promote them again;
     * candidates in positions two through four move up one position per pick.
     * All automatic ordering is persisted.
     */
    public synchronized boolean recordSelection(String code, String text) {
        return recordSelection(code, text, -1);
    }

    public synchronized boolean recordSelection(String code, String text, int originalRank) {
        return recordSelectionAt(code, text, originalRank, System.currentTimeMillis());
    }

    synchronized boolean recordSelectionAt(String code, String text, int originalRank, long now) {
        String c = normalizeCode(code);
        if (c.isEmpty() || empty(text)) return false;
        String key = key(c, text);
        expirePromotions(c, now);
        Entry old = entries.get(key);
        int score = old == null ? 1 : (old.score == Integer.MAX_VALUE ? Integer.MAX_VALUE : old.score + 1);
        float evidence = (old == null ? 0f : LearningWeight.effectiveEvidence(old.evidence, old.updatedAt, now)) + 1f;
        long promotedAt = old == null ? 0L : old.promotedAt;
        int promotionRank = old == null ? -1 : old.promotionRank;
        // originalRank is zero-based: index 4 is the fifth visible candidate.
        // A tail candidate jumps to fifth place only once. Its persisted promotionRank
        // marks that automatic jump, so later picks cannot move it from fifth to fourth;
        // manual CandidateTuning rules remain separate and are applied afterwards.
        int targetRank = -1;
        if (originalRank >= 4) {
            if (old == null || old.promotionRank < 0) targetRank = 4;
        } else if (originalRank > 0) {
            // Positions two through four retain the one-position-per-pick rule.
            targetRank = originalRank - 1;
        }
        if (targetRank >= 0) {
            promotionRank = targetRank;
            // Shift persisted promotions in one pass. Replacing values through
            // Map.Entry.setValue() is non-structural for LinkedHashMap, so no
            // defensive copy of the full entry set is needed.
            long latestPromotion = 0L;
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                Entry other = item.getValue();
                if (!other.code.equals(c)) continue;
                latestPromotion = Math.max(latestPromotion, other.promotedAt);
                if (item.getKey().equals(key) || other.promotionRank < targetRank) continue;
                item.setValue(new Entry(other.code, other.text, other.score, other.evidence,
                        other.updatedAt, other.promotedAt, other.promotionRank + 1));
            }
            promotedAt = Math.max(now, latestPromotion + 1L);
        }
        entries.put(key, new Entry(c, text, score, evidence, now, promotedAt, promotionRank));
        lastSelected.put(c, text);
        trim();
        save();
        return true;
    }

    /** Apply persisted automatic candidate promotions in their saved order. */
    public synchronized void applyPromotions(String code,
            java.util.List<DecodeResult> candidates) {
        String c = normalizeCode(code);
        if (c.isEmpty() || candidates == null || candidates.isEmpty()) return;
        if (expirePromotions(c, System.currentTimeMillis())) save();
        java.util.List<Entry> promoted = new java.util.ArrayList<>();
        for (Entry entry : entries.values()) {
            if (entry.code.equals(c) && entry.promotionRank >= 0) {
                for (DecodeResult candidate : candidates) {
                    if (entry.text.equals(candidate.text)) {
                        promoted.add(entry);
                        break;
                    }
                }
            }
        }
        if (promoted.isEmpty()) return;
        java.util.Collections.sort(promoted, (a, b) -> {
            int rankOrder = Integer.compare(a.promotionRank, b.promotionRank);
            return rankOrder != 0 ? rankOrder : Long.compare(a.promotedAt, b.promotedAt);
        });
        java.util.List<DecodeResult> result = new java.util.ArrayList<>(candidates);
        for (Entry entry : promoted) {
            DecodeResult selected = null;
            for (DecodeResult candidate : result) {
                if (entry.text.equals(candidate.text)) {
                    selected = candidate;
                    break;
                }
            }
            if (selected == null) continue;
            result.remove(selected);
            result.add(Math.min(entry.promotionRank, result.size()), selected);
        }
        candidates.clear();
        candidates.addAll(result);
    }

    /** Expire positional rank only; keep selection counts and last-selected data intact. */
    private boolean expirePromotions(String code, long now) {
        boolean changed = false;
        for (Map.Entry<String, Entry> item : entries.entrySet()) {
            Entry entry = item.getValue();
            if (!entry.code.equals(code) || entry.promotionRank < 0) continue;
            if (entry.promotedAt > 0L && now - entry.promotedAt < PROMOTION_TTL_MS) continue;
            item.setValue(new Entry(entry.code, entry.text, entry.score, entry.evidence,
                    entry.updatedAt, 0L, -1));
            changed = true;
        }
        return changed;
    }

    public synchronized String lastSelected(String code) {
        return lastSelected.get(normalizeCode(code));
    }

    /**
     * Bounded, time-decaying preference. One explicit selection is evidence
     * only and must not change candidate order; promotion begins after the
     * second confirmation, using the shared 180-day decay curve.
     */
    public synchronized float selectionScore(String code, String text) {
        return selectionScoreAt(code, text, System.currentTimeMillis());
    }

    synchronized float selectionScoreAt(String code, String text, long now) {
        Entry e = entries.get(key(normalizeCode(code), text));
        if (e == null) return 0f;
        float effective = LearningWeight.effectiveEvidence(e.evidence, e.updatedAt, now);
        if (effective < 2f) return 0f;
        return LearningWeight.boost(effective);
    }

    private void load() {
        if (file == null) return;
        LearningFileIO.recover(file);
        if (!file.isFile()) return;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] p = line.split(String.valueOf((char) 9), -1);
                try {
                    if ((p.length >= 5 && p.length <= 8) && "C".equals(p[0])) {
                        String code = dec(p[1]), text = dec(p[2]);
                        int score = Integer.parseInt(p[3]);
                        long updated = Long.parseLong(p[4]);
                        long promotedAt = p.length >= 6 ? Long.parseLong(p[5]) : 0L;
                        int promotionRank = p.length >= 7 ? Integer.parseInt(p[6])
                                : (promotedAt > 0L ? 4 : -1);
                        float evidence = p.length >= 8 ? Float.parseFloat(p[7]) : (float) score;
                        long now = System.currentTimeMillis();
                        long futureLimit = now + TimeUnit.DAYS.toMillis(7);
                        if (code.isEmpty() || empty(text) || score < 1
                                || updated < 0L || promotedAt < 0L || promotionRank < -1
                                || Float.isNaN(evidence) || Float.isInfinite(evidence)
                                || evidence < 0f) continue;
                        // Repair implausible future timestamps so clock errors cannot
                        // freeze evidence decay or keep a promotion active indefinitely.
                        if (updated > futureLimit) updated = now;
                        if (promotedAt > futureLimit) {
                            promotedAt = 0L;
                            promotionRank = -1;
                        }
                        entries.put(key(code, text),
                                new Entry(code, text, score, evidence, updated, promotedAt, promotionRank));
                    } else if (p.length == 3 && ("L".equals(p[0]) || "F".equals(p[0]))) {
                        String code = dec(p[1]), text = dec(p[2]);
                        if (!code.isEmpty() && !empty(text)) lastSelected.put(code, text);
                    }
                } catch (RuntimeException ignored) {
                    // Ignore malformed rows without losing valid records.
                }
            }
        } catch (Exception ignored) {
            entries.clear();
            lastSelected.clear();
        }
        trim();
    }

    private void save() {
        if (file == null) return;
        StringBuilder data = new StringBuilder();
        for (Entry e : entries.values()) {
            data.append("C").append((char) 9).append(enc(e.code)).append((char) 9)
                    .append(enc(e.text)).append((char) 9).append(e.score).append((char) 9)
                    .append(e.updatedAt).append((char) 9).append(e.promotedAt)
                    .append((char) 9).append(e.promotionRank).append((char) 9)
                    .append(e.evidence).append('\n');
        }
        for (Map.Entry<String, String> e : lastSelected.entrySet()) {
            data.append("L").append((char) 9).append(enc(e.getKey())).append((char) 9)
                    .append(enc(e.getValue())).append('\n');
        }
        LearningFileIO.writeAtomically(file, data.toString());
    }

    private void trim() {
        while (entries.size() > 3000) {
            String oldest = null;
            long time = Long.MAX_VALUE;
            for (Map.Entry<String, Entry> e : entries.entrySet()) {
                if (e.getValue().updatedAt < time) {
                    time = e.getValue().updatedAt;
                    oldest = e.getKey();
                }
            }
            if (oldest == null) break;
            Entry removed = entries.remove(oldest);
            if (removed != null && removed.text.equals(lastSelected.get(removed.code))) {
                boolean remains = false;
                for (Entry e : entries.values()) {
                    if (e.code.equals(removed.code) && e.text.equals(removed.text)) {
                        remains = true;
                        break;
                    }
                }
                if (!remains) lastSelected.remove(removed.code);
            }
        }
    }

    private static String normalizeCode(String code) {
        if (code == null) return "";
        StringBuilder out = new StringBuilder(code.length());
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c >= '2' && c <= '9') out.append(c);
        }
        return out.toString();
    }

    private static String key(String code, String text) {
        return code + Character.toString((char) 1) + (text == null ? "" : text);
    }

    private static boolean empty(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return ""; }
    }

    private static String dec(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return ""; }
    }
}
