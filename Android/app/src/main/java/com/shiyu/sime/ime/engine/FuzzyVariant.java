package com.shiyu.sime.ime.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** A fuzzy query containing one or more non-overlapping syllable substitutions. */
public final class FuzzyVariant {
    public final String value;
    public final String ruleId;
    public final float penalty;

    private static final class Edit {
        final int sourceStart;
        final int sourceEnd;
        final String sourceKey;
        final String targetKey;
        final String sourceSyllable;
        final String targetSyllable;
        final int sourceStartUnits;

        Edit(String original, int start, int end, String replacement,
             String sourceSyllable, String targetSyllable) {
            sourceStart = start;
            sourceEnd = end;
            sourceKey = original.substring(start, end);
            targetKey = replacement;
            this.sourceSyllable = sourceSyllable;
            this.targetSyllable = targetSyllable;
            sourceStartUnits = original.substring(0, start).replace("'", "").length();
        }
    }

    private final List<Edit> edits;

    FuzzyVariant(String original, int sourceStart, int sourceEnd,
                 String replacement, String sourcePinyinSyllable,
                 String targetPinyinSyllable, String ruleId, float penalty) {
        this(original, Collections.singletonList(new Edit(original, sourceStart,
                sourceEnd, replacement, sourcePinyinSyllable, targetPinyinSyllable)),
                ruleId);
    }

    private FuzzyVariant(String original, List<Edit> edits, String ruleId) {
        List<Edit> ordered = new ArrayList<>(edits);
        ordered.sort(Comparator.comparingInt(edit -> edit.sourceStart));
        StringBuilder query = new StringBuilder(original.length() + 8);
        int cursor = 0;
        for (Edit edit : ordered) {
            if (edit.sourceStart < cursor) throw new IllegalArgumentException("Overlapping fuzzy edits");
            query.append(original, cursor, edit.sourceStart).append(edit.targetKey);
            cursor = edit.sourceEnd;
        }
        query.append(original, cursor, original.length());
        this.value = query.toString();
        this.ruleId = ruleId;
        this.penalty = 0f;
        this.edits = Collections.unmodifiableList(ordered);
    }

    static FuzzyVariant combine(String original, List<FuzzyVariant> variants) {
        List<Edit> combined = new ArrayList<>();
        StringBuilder ids = new StringBuilder();
        for (FuzzyVariant variant : variants) {
            if (variant == null) return null;
            for (Edit edit : variant.edits) {
                for (Edit existing : combined) {
                    if (edit.sourceStart < existing.sourceEnd
                            && existing.sourceStart < edit.sourceEnd) return null;
                }
                combined.add(edit);
            }
            if (ids.length() > 0) ids.append('+');
            ids.append(variant.ruleId);
        }
        if (combined.size() < 2) return null;
        return new FuzzyVariant(original, combined, ids.toString());
    }

    public int matchCount() { return edits.size(); }

    String diagnosticInfo() {
        return ruleId + " query=" + value + " edits=" + edits.size();
    }

    public boolean consumesPartialSource(int originalConsumed) {
        return consumesPartialSource(originalConsumed, 0);
    }

    public boolean consumesPartialSource(int originalConsumed, int offset) {
        int relative = originalConsumed - offset;
        for (Edit edit : edits) {
            if (relative > edit.sourceStart && relative < edit.sourceEnd) return true;
        }
        return false;
    }

    boolean coversChangedSyllable(int mappedConsumed, int offset) {
        for (Edit edit : edits) {
            if (mappedConsumed >= edit.sourceEnd + offset) return true;
        }
        return false;
    }

    private int transformedStartUnits(int editIndex) {
        Edit edit = edits.get(editIndex);
        int delta = 0;
        for (int i = 0; i < editIndex; i++) {
            Edit previous = edits.get(i);
            delta += previous.targetSyllable.length() - previous.sourceSyllable.length();
        }
        return edit.sourceStartUnits + delta;
    }

    private boolean matchesEdit(String units, Edit edit, int wantedStart) {
        int flat = 0;
        int matched = 0;
        for (int i = 0; i < units.length(); i++) {
            char c = units.charAt(i);
            if (c == 39) continue;
            if (flat >= wantedStart && matched < edit.targetSyllable.length()) {
                if (c != edit.targetSyllable.charAt(matched)) return false;
                matched++;
                if (matched == edit.targetSyllable.length()) return true;
            }
            flat++;
        }
        return false;
    }

    boolean matchesTargetUnits(String units, int offset) {
        if (units == null || units.isEmpty()) return false;
        int unitCount = units.length() - units.replace("'", "").length();
        boolean checked = false;
        for (int i = 0; i < edits.size(); i++) {
            Edit edit = edits.get(i);
            int targetStart = transformedStartUnits(i);
            if (targetStart + edit.targetSyllable.length() + offset > unitCount) continue;
            if (!matchesEdit(units, edit, targetStart + offset)) return false;
            checked = true;
        }
        return checked;
    }

    public String restoreUnits(String units) {
        return restoreUnits(units, 0);
    }

    public String restoreUnits(String units, int offset) {
        if (units == null || units.isEmpty()) return units;
        int unitCount = units.length() - units.replace("'", "").length();
        List<Edit> applicable = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < edits.size(); i++) {
            Edit edit = edits.get(i);
            int targetStart = transformedStartUnits(i);
            if (targetStart + edit.targetSyllable.length() + offset > unitCount) continue;
            if (!matchesEdit(units, edit, targetStart + offset)) return units;
            applicable.add(edit);
            starts.add(targetStart + offset);
        }
        if (applicable.isEmpty()) return units;
        StringBuilder out = new StringBuilder(units.length() + applicable.size() * 2);
        int flat = 0;
        int editIndex = 0;
        Edit active = applicable.get(editIndex);
        int activeStart = starts.get(editIndex);
        int activeEnd = activeStart + active.targetSyllable.length();
        for (int i = 0; i < units.length(); i++) {
            char c = units.charAt(i);
            if (c == 39) {
                out.append(c);
                continue;
            }
            if (editIndex < applicable.size() && flat == activeStart) {
                out.append(active.sourceSyllable);
            }
            if (editIndex < applicable.size() && flat >= activeStart && flat < activeEnd) {
                flat++;
                if (flat >= activeEnd) {
                    editIndex++;
                    if (editIndex < applicable.size()) {
                        active = applicable.get(editIndex);
                        activeStart = starts.get(editIndex);
                        activeEnd = activeStart + active.targetSyllable.length();
                    }
                }
                continue;
            }
            out.append(c);
            flat++;
        }
        return out.toString();
    }

    /** Maps a transformed-query offset back to the user's original input. */
    public int mapConsumed(int variantConsumed) {
        if (variantConsumed < 0) return -1;
        int delta = 0;
        for (Edit edit : edits) {
            int targetStart = edit.sourceStart + delta;
            int targetEnd = targetStart + edit.targetKey.length();
            if (variantConsumed <= targetStart) return variantConsumed - delta;
            if (variantConsumed < targetEnd) return -1;
            delta += edit.targetKey.length() - (edit.sourceEnd - edit.sourceStart);
        }
        return variantConsumed - delta;
    }
}
