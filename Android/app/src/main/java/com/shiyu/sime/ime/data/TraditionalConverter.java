package com.shiyu.sime.ime.data;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * Simplified-to-traditional Chinese converter backed by a parallel vocab
 * file ({@code sime.ft.dict.txt}) where line {@code i} holds the traditional
 * form of token {@code i+1} (TokenID 1-based).
 */
public class TraditionalConverter {

    /**
     * [MEM] Compact storage: all traditional forms concatenated in one char[]
     * plus an offset index. The previous {@code String[]} of ~262k separate
     * String objects cost roughly 10 MB of Java heap (object headers dominate
     * for 1-3 character strings). This layout needs about 3 MB.
     */
    private static final class Table {
        final char[] chars;
        final int[] starts;  // starts[i]..starts[i+1] is entry i (length = entries + 1)
        Table(char[] chars, int[] starts) { this.chars = chars; this.starts = starts; }
        int size() { return starts.length - 1; }
    }

    private volatile Table table;
    private volatile File sourceFile;
    private final Object loadLock = new Object();
    private boolean loading;
    private final List<Runnable> loadCallbacks = new ArrayList<>();

    /** Configure the extracted asset location without reading it. */
    public void setSource(File ftDict) {
        sourceFile = ftDict;
    }

    /**
     * Load the table on demand. Calls made while a load is in progress are
     * coalesced; callbacks run after the load attempt finishes. The small
     * wait loop allows the native engine's background asset extraction to
     * finish without blocking the IME or decoder thread.
     */
    public void loadAsync(Runnable onLoaded) {
        boolean alreadyLoaded;
        synchronized (loadLock) {
            alreadyLoaded = table != null;
            if (!alreadyLoaded && onLoaded != null) loadCallbacks.add(onLoaded);
            if (!alreadyLoaded && loading) return;
            if (!alreadyLoaded) loading = true;
        }
        if (alreadyLoaded) {
            if (onLoaded != null) onLoaded.run();
            return;
        }
        Thread worker = new Thread(() -> {
            File file = sourceFile;
            for (int i = 0; i < 100 && (file == null || !file.exists()); i++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                file = sourceFile;
            }
            if (file != null && file.exists()) load(file);

            List<Runnable> callbacks;
            synchronized (loadLock) {
                loading = false;
                callbacks = new ArrayList<>(loadCallbacks);
                loadCallbacks.clear();
            }
            for (Runnable callback : callbacks) {
                try { callback.run(); } catch (RuntimeException ignored) { }
            }
        }, "sime-trad-table-load");
        worker.setDaemon(true);
        worker.start();
    }

    public boolean isLoaded() {
        return table != null;
    }

    public void load(File ftDict) {
        if (ftDict == null || !ftDict.exists()) return;
        try (java.io.Reader in = new InputStreamReader(
                new FileInputStream(ftDict), "UTF-8")) {
            int cap = (int) Math.min(Integer.MAX_VALUE - 8, ftDict.length() + 16);
            char[] buf = new char[Math.max(cap, 16)];
            int len = 0;
            int[] starts = new int[1 << 18];
            int lines = 0;
            starts[0] = 0;
            char[] chunk = new char[8192];
            int lineStart = 0;
            int n;
            while ((n = in.read(chunk)) > 0) {
                if (len + n > buf.length) {
                    buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
                }
                for (int k = 0; k < n; k++) {
                    char c = chunk[k];
                    if (c == '\n') {
                        int end = len;
                        if (end > lineStart && buf[end - 1] == '\r') end--;
                        // Entry boundary is recorded after the (CR-stripped) text.
                        if (lines + 2 > starts.length) {
                            starts = java.util.Arrays.copyOf(starts, starts.length * 2);
                        }
                        starts[lines + 1] = end;
                        lines++;
                        // Keep the next entry packed right after this one.
                        len = end;
                        lineStart = len;
                    } else {
                        buf[len++] = c;
                    }
                }
            }
            // A final unterminated, non-empty line counts as an entry.
            if (len > lineStart) {
                if (lines + 2 > starts.length) {
                    starts = java.util.Arrays.copyOf(starts, starts.length * 2);
                }
                starts[lines + 1] = len;
                lines++;
            }
            table = new Table(java.util.Arrays.copyOf(buf, len),
                    java.util.Arrays.copyOf(starts, lines + 1));
        } catch (Exception e) {
            // Silently fall back to no conversion.
        }
    }

    /** Release the table (used when traditional output is switched off). */
    public void unload() {
        table = null;
    }

    /**
     * Convert a decoded text string to traditional using per-token lookup.
     *
     * @param tokenIds token IDs from the decoder (1-based)
     * @param text     the simplified text to convert
     * @return traditional form, or the original text if no table is loaded
     */
    public String convert(int[] tokenIds, String text) {
        Table t = table;
        if (t == null || tokenIds == null || tokenIds.length == 0) return text;
        StringBuilder sb = new StringBuilder();
        final int size = t.size();
        for (int id : tokenIds) {
            int idx = id - 1;
            if (idx >= 0 && idx < size) {
                sb.append(t.chars, t.starts[idx], t.starts[idx + 1] - t.starts[idx]);
            }
        }
        return sb.length() > 0 ? sb.toString() : text;
    }
}
