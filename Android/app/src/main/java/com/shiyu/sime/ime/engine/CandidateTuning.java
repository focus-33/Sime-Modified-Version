package com.shiyu.sime.ime.engine;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * User-defined candidate ordering and blocking. Rules are applied after
 * the engine has ranked candidates, so engine word-frequency (or its
 * user-history learning) can never override them.
 *
 * <p>Rules, applied in the order they were made (later wins):
 * <ul>
 *   <li>P a b - drag ordering constraint: a must appear before b</li>
 *   <li>F a   - a goes to the first position (移动到首位)</li>
 *   <li>L a   - a goes to the end of its class, i.e. after the last
 *       candidate with the same length (移动到末尾)</li>
 *   <li>B text - text is hidden until the user types it out manually</li>
 * </ul>
 */
public final class CandidateTuning {
    private static final int MAX_OPS = 400;

    private final File file;
    private final List<String[]> ops = new ArrayList<>();
    private final Set<String> blocked = new LinkedHashSet<>();
    private Runnable blockedListener;

    public CandidateTuning(File file) {
        this.file = file;
        load();
    }

    /** Identity of a candidate: pronunciation + text. */
    public static String idOf(DecodeResult c) {
        String u = c.units == null ? "" : c.units.toLowerCase();
        return u + "|" + c.text;
    }

    public synchronized boolean hasRules() {
        return !ops.isEmpty() || !blocked.isEmpty();
    }

    public synchronized boolean isBlocked(String text) {
        return blocked.contains(text);
    }

    public synchronized String[] blockedTexts() {
        return blocked.toArray(new String[0]);
    }

    public synchronized void setBlockedListener(Runnable listener) {
        blockedListener = listener;
    }

    private void notifyBlockedChanged() {
        Runnable listener = blockedListener;
        if (listener != null) listener.run();
    }

    // ===== Apply =====

    public synchronized List<DecodeResult> apply(List<DecodeResult> in) {
        if (!hasRules()) return in;
        List<DecodeResult> list = new ArrayList<>(in);
        for (String[] op : ops) {
            switch (op[0]) {
                case "P": applyPrefer(list, op[1], op[2]); break;
                case "F": applyFirst(list, op[1]); break;
                case "L": applyLast(list, op[1]); break;
                default: break;
            }
        }
        return list;
    }

    private static int indexOf(List<DecodeResult> l, String id) {
        for (int i = 0; i < l.size(); i++) if (idOf(l.get(i)).equals(id)) return i;
        return -1;
    }

    private static void applyPrefer(List<DecodeResult> l, String a, String b) {
        int ia = indexOf(l, a), ib = indexOf(l, b);
        if (ia < 0 || ib < 0 || ia < ib) return;
        l.add(ib, l.remove(ia));
    }

    private static void applyFirst(List<DecodeResult> l, String a) {
        int ia = indexOf(l, a);
        if (ia > 0) l.add(0, l.remove(ia));
    }

    private static int classOf(String text) {
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7f) { ascii = false; break; }
        }
        if (ascii) return -1; // English words form their own class
        return text.codePointCount(0, text.length());
    }

    private static void applyLast(List<DecodeResult> l, String a) {
        int ia = indexOf(l, a);
        if (ia < 0) return;
        DecodeResult c = l.remove(ia);
        int cls = classOf(c.text);
        int last = -1;
        for (int i = 0; i < l.size(); i++) {
            if (classOf(l.get(i).text) == cls) last = i;
        }
        l.add(last < 0 ? Math.min(ia, l.size()) : last + 1, c);
    }

    /**
     * Read-only explanation of manual rules that explicitly target this candidate.
     * It reports configured constraints only, not automatic/native ranking stages.
     */
    public synchronized String explainManualRules(DecodeResult candidate) {
        if (candidate == null) return "candidate=unknown";
        String id = idOf(candidate);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < ops.size(); i++) {
            String[] op = ops.get(i);
            if (id.equals(op[1])) {
                if (out.length() > 0) out.append("; ");
                out.append(op[0]).append(" rule #").append(i + 1);
                if ("P".equals(op[0])) out.append(" before ").append(op[2]);
                else if ("F".equals(op[0])) out.append(" move to first");
                else if ("L".equals(op[0])) out.append(" move to end of class");
            } else if ("P".equals(op[0]) && id.equals(op[2])) {
                if (out.length() > 0) out.append("; ");
                out.append("P rule #").append(i + 1).append(" places ")
                        .append(op[1]).append(" before candidate");
            }
        }
        if (blocked.contains(candidate.text)) {
            if (out.length() > 0) out.append("; ");
            out.append("blocked");
        }
        return out.length() == 0 ? "no matching manual rule" : out.toString();
    }

    // ===== Edits (all take the list the user is currently looking at) =====

    /**
     * [PD-V18] Drag-and-drop: put the candidate at {@code from} at position {@code to} of the
     * list the user is looking at. Moving forward needs one rule; moving back needs one rule per
     * candidate it has to pass.
     */
    public synchronized void moveTo(List<DecodeResult> view, int from, int to) {
        if (from < 0 || to < 0 || from >= view.size() || to >= view.size() || from == to) return;
        String moved = idOf(view.get(from));
        if (to < from) {
            addOp("P", moved, idOf(view.get(to)));
        } else {
            for (int i = from + 1; i <= to; i++) addOp("P", idOf(view.get(i)), moved);
        }
    }

    /** 移动到首位. */
    public synchronized void moveToFirst(List<DecodeResult> view, int idx) {
        if (idx < 0 || idx >= view.size()) return;
        addOp("F", idOf(view.get(idx)), "");
    }

    /** 移动到末尾 (of its class, not of the whole list). */
    public synchronized void moveToLast(List<DecodeResult> view, int idx) {
        if (idx < 0 || idx >= view.size()) return;
        addOp("L", idOf(view.get(idx)), "");
    }

    /** 屏蔽. */
    public synchronized void block(String text) {
        if (text == null || text.isEmpty()) return;
        if (blocked.add(text)) { save(); notifyBlockedChanged(); }
    }

    /**
     * Called with every committed string. A blocked word the user types out
     * by hand (it can no longer be picked) is unblocked.
     */
    public synchronized void onCommit(String text) {
        if (text != null && blocked.remove(text)) { save(); notifyBlockedChanged(); }
    }

    private void addOp(String type, String a, String b) {
        for (int i = ops.size() - 1; i >= 0; i--) {
            String[] o = ops.get(i);
            boolean same = o[0].equals(type) && o[1].equals(a) && o[2].equals(b);
            boolean reverse = type.equals("P") && o[0].equals("P")
                    && o[1].equals(b) && o[2].equals(a);
            boolean replaced = !type.equals("P") && !o[0].equals("P")
                    && o[1].equals(a);
            if (same || reverse || replaced) ops.remove(i);
        }
        ops.add(new String[] {type, a, b});
        while (ops.size() > MAX_OPS) ops.remove(0);
        save();
    }

    // ===== Persistence =====

    private static final int MAX_RULE_FIELD_LENGTH = 2048;
    private static final int MAX_BLOCKED_TEXT_LENGTH = 1024;

    private void load() {
        if (file == null) return;
        LearningFileIO.recover(file);
        if (!file.isFile()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.length() > MAX_RULE_FIELD_LENGTH * 2 + 8) continue;
                String[] p = line.split("\\t", -1);
                if (p.length == 2 && "B".equals(p[0])) {
                    if (validText(p[1], MAX_BLOCKED_TEXT_LENGTH)) blocked.add(p[1]);
                } else if (p.length == 3 && ops.size() < MAX_OPS
                        && validOperation(p[0], p[1], p[2])) {
                    ops.add(new String[] {p[0], p[1], p[2]});
                }
            }
        } catch (IOException ignored) {
            // LearningFileIO has already attempted backup recovery.
        }
    }

    private static boolean validText(String value, int maxLength) {
        return value != null && !value.isEmpty() && value.length() <= maxLength
                && value.indexOf('\t') < 0 && value.indexOf('\n') < 0
                && value.indexOf('\r') < 0;
    }

    private static boolean validOperation(String type, String a, String b) {
        if (!validText(a, MAX_RULE_FIELD_LENGTH)) return false;
        if ("P".equals(type)) return validText(b, MAX_RULE_FIELD_LENGTH);
        return ("F".equals(type) || "L".equals(type)) && b.isEmpty();
    }

    private void save() {
        if (file == null) return;
        StringBuilder data = new StringBuilder();
        for (String b : blocked) {
            if (validText(b, MAX_BLOCKED_TEXT_LENGTH)) data.append("B\t").append(b).append('\n');
        }
        for (String[] o : ops) {
            if (o != null && o.length == 3 && validOperation(o[0], o[1], o[2])) {
                data.append(o[0]).append('\t').append(o[1]).append('\t')
                        .append(o[2]).append('\n');
            }
        }
        LearningFileIO.writeAtomically(file, data.toString());
    }
}
