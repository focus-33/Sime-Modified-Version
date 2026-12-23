package com.shiyu.sime.ime.keyboard;

import android.content.Context;
import android.widget.LinearLayout;

import com.shiyu.sime.ime.data.Symbols;
import com.shiyu.sime.ime.keyboard.framework.KeyDef;
import com.shiyu.sime.ime.keyboard.framework.KeyView;
import com.shiyu.sime.ime.keyboard.framework.KeyboardContainer;
import com.shiyu.sime.ime.keyboard.layouts.SymbolLayout;
import com.shiyu.sime.ime.theme.Typography;

/**
 * Symbol keyboard. The grid swaps when the user picks a different
 * category tab in the bottom navigation row; tab keys are wired with
 * a custom listener so the controller can rebuild the grid in place.
 *
 * <p>The bottom row contains only the category tabs. They share the
 * full row width equally; system Back leaves the symbol keyboard. ⌫
 * lives inside the symbol grid (row 3 right) per doubao layout.
 */
public class SymbolKeyboardView extends KeyboardView {

    private KeyboardContainer grid;
    private final KeyView[] tabKeys = new KeyView[SymbolLayout.tabCount()];
    private int currentTab = 0;

    public SymbolKeyboardView(Context context) {
        super(context);
        build();
    }

    private void build() {
        // Outer weights chosen so the grid's 3 rows match Qwerty row
        // 1-3 height (weight 1 each) and the bottom bar matches Qwerty
        // row 4 (weight 0.95).
        grid = new KeyboardContainer(getContext(), theme);
        LayoutParams gLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 3f);
        grid.setLayoutParams(gLp);
        grid.setOnKeyEmitListener(this::emit);
        addView(grid);

        LinearLayout bottomBar = buildBottomBar();
        LayoutParams brLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 0.95f);
        bottomBar.setLayoutParams(brLp);
        addView(bottomBar);

        loadTab(currentTab);
    }

    private LinearLayout buildBottomBar() {
        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(0, 0, 0, 0);

        for (int i = 0; i < SymbolLayout.tabCount(); i++) {
            final int idx = i;
            KeyDef def = KeyDef.normal(Symbols.TAB_NAMES[i], null)
                    .id(SymbolLayout.ID_TAB_PREFIX + i)
                    .labelSize(Typography.CALLOUT)
                    .build();
            KeyView kv = new KeyView(getContext(), theme, def, 3f, 5f);
            kv.setListener((d, action) -> {
                if (action != KeyView.KeyAction.CLICK) return;
                if (idx != currentTab) loadTab(idx);
            });
            tabKeys[i] = kv;
            bar.addView(kv, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        }

        return bar;
    }

    private void loadTab(int tab) {
        currentTab = tab;
        grid.setLayout(SymbolLayout.buildPage(tab));
        for (int i = 0; i < tabKeys.length; i++) {
            if (tabKeys[i] != null) tabKeys[i].setHighlighted(i == tab);
        }
    }
}
