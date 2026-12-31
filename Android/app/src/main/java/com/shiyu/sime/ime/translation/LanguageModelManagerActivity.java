package com.shiyu.sime.ime.translation;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.widget.PopupWindow;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.TranslateRemoteModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Language model manager shown as a focusable floating window attached to the IME view.
 */
public final class LanguageModelManagerActivity {

    private static final int TEXT = 0xFF202124;
    private static final int SECONDARY = 0xFF6B7280;

    private final Context context;
    private final Runnable onClose;
    private final PopupWindow popup;
    private final View anchor;
    private final FrameLayout popupRoot;
    private LinearLayout modelList;
    private TextView status;
    private Button refreshButton;
    private boolean loading;
    private boolean closed;
    private int popupY;
    private int maxPopupY;
    private DraggablePopupFrame draggableRoot;

    public LanguageModelManagerActivity(Context context, View anchor, Runnable onClose) {
        this.context = context;
        this.onClose = onClose;
        this.anchor = anchor;

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(dp(20), dp(24), dp(20), dp(16));
        TextView title = new TextView(context);
        title.setText("语言模型管理");
        title.setTextColor(TEXT);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setMinimumHeight(dp(56));
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView description = new TextView(context);
        description.setText("管理 Sime 已下载的离线翻译语言模型。删除后，再次使用该语言翻译时会按需重新下载。");
        description.setTextColor(SECONDARY);
        description.setTextSize(14);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = dp(8);
        root.addView(description, descLp);

        LinearLayout toolbar = new LinearLayout(context);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams toolbarLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toolbarLp.topMargin = dp(20);
        root.addView(toolbar, toolbarLp);

        status = new TextView(context);
        status.setTextColor(SECONDARY);
        status.setTextSize(13);
        toolbar.addView(status, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        refreshButton = new Button(context);
        refreshButton.setText("刷新");
        refreshButton.setOnClickListener(v -> loadModels());
        toolbar.addView(refreshButton);

        View divider = new View(context);
        divider.setBackgroundColor(0xFFE5E7EB);
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dividerLp.topMargin = dp(12);
        root.addView(divider, dividerLp);

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        modelList = new LinearLayout(context);
        modelList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(modelList, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        draggableRoot = new DraggablePopupFrame(context);
        popupRoot = draggableRoot;
        draggableRoot.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        draggableRoot.setDragScrollView(scroll);
        DisplayMetrics display = context.getResources().getDisplayMetrics();
        int navigationInset = getNavigationBarInset();
        int dragSpace = dp(64);
        // Keep the popup shorter than the display so it has a safe bottom gap,
        // while leaving equal room to drag it upward or downward.
        int popupHeight = Math.max(dp(240),
                display.heightPixels - navigationInset - dragSpace * 2);
        maxPopupY = dragSpace * 2;
        popup = new PopupWindow(popupRoot, display.widthPixels, popupHeight, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
        popup.setOutsideTouchable(false);
        popup.setTouchable(true);
        // Keep the popup above the system navigation area. The remaining bottom
        // space also provides room to drag the page vertically.
        popup.setClippingEnabled(false);
        popup.setOnDismissListener(() -> {
            closed = true;
            if (this.onClose != null) this.onClose.run();
        });
    }

    public void start() {
        if (!popup.isShowing() && anchor != null && anchor.isAttachedToWindow()) {
            popupY = dp(64);
            popup.showAtLocation(anchor, Gravity.TOP | Gravity.START, 0, popupY);
            loadModels();
        }
    }

    private int getNavigationBarInset() {
        int inset = 0;
        if (anchor != null && anchor.getRootWindowInsets() != null) {
            inset = anchor.getRootWindowInsets().getSystemWindowInsetBottom();
        }
        int resourceId = context.getResources().getIdentifier(
                "navigation_bar_height", "dimen", "android");
        if (resourceId != 0) {
            inset = Math.max(inset, context.getResources().getDimensionPixelSize(resourceId));
        }
        return inset;
    }

    /**
     * Allows dragging the floating window from its content while preserving
     * normal list scrolling and child click handling.
     */
    private final class DraggablePopupFrame extends FrameLayout {
        private final int touchSlop;
        private ScrollView dragScrollView;
        private float downRawX;
        private float downRawY;
        private float lastRawY;
        private boolean downInScroll;
        private boolean dragging;

        DraggablePopupFrame(Context context) {
            super(context);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        void setDragScrollView(ScrollView scrollView) {
            dragScrollView = scrollView;
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    lastRawY = downRawY;
                    dragging = false;
                    downInScroll = isInsideScroll(event.getRawX(), event.getRawY());
                    return false;

                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!dragging && Math.abs(dy) > touchSlop
                            && Math.abs(dy) > Math.abs(dx)) {
                        int direction = dy > 0 ? -1 : 1;
                        boolean listCanScroll = downInScroll && dragScrollView != null
                                && dragScrollView.canScrollVertically(direction);
                        if (!listCanScroll) {
                            dragging = true;
                            return true;
                        }
                    }
                    return dragging;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!dragging) {
                        downInScroll = false;
                    }
                    return dragging;

                default:
                    return dragging;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastRawY = event.getRawY();
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (popup.isShowing()) {
                        float currentRawY = event.getRawY();
                        int delta = Math.round(currentRawY - lastRawY);
                        popupY = Math.max(0, Math.min(maxPopupY, popupY + delta));
                        popup.update(0, popupY, -1, -1);
                        lastRawY = currentRawY;
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    downInScroll = false;
                    return true;

                default:
                    return true;
            }
        }

        private boolean isInsideScroll(float rawX, float rawY) {
            if (dragScrollView == null) return false;
            int[] location = new int[2];
            dragScrollView.getLocationOnScreen(location);
            return rawX >= location[0] && rawX < location[0] + dragScrollView.getWidth()
                    && rawY >= location[1] && rawY < location[1] + dragScrollView.getHeight();
        }
    }

    public void close() {
        if (closed) return;
        if (popup.isShowing()) {
            popup.dismiss();
        } else {
            closed = true;
            if (onClose != null) onClose.run();
        }
    }

    private void loadModels() {
        if (loading || closed || !popup.isShowing()) return;
        loading = true;
        refreshButton.setEnabled(false);
        status.setText("正在读取已下载模型…");
        modelList.removeAllViews();

        RemoteModelManager.getInstance()
                .getDownloadedModels(TranslateRemoteModel.class)
                .addOnSuccessListener(models -> {
                    if (closed) return;
                    loading = false;
                    refreshButton.setEnabled(true);
                    List<TranslateRemoteModel> sorted = new ArrayList<>(models);
                    Collections.sort(sorted, Comparator.comparing(
                            model -> displayLanguage(model.getLanguage())));
                    status.setText("已下载 " + sorted.size() + " 个语言模型");
                    modelList.removeAllViews();
                    if (sorted.isEmpty()) {
                        addMessage("当前没有已下载的翻译语言模型。");
                        return;
                    }
                    for (TranslateRemoteModel model : sorted) addModelRow(model);
                })
                .addOnFailureListener(error -> {
                    if (closed) return;
                    loading = false;
                    refreshButton.setEnabled(true);
                    status.setText("读取失败");
                    modelList.removeAllViews();
                    addMessage("无法读取语言模型列表，请稍后刷新重试。");
                    Toast.makeText(context, "读取语言模型失败", Toast.LENGTH_SHORT).show();
                });
    }

    private void addModelRow(TranslateRemoteModel model) {
        String language = model.getLanguage();
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, dp(12));

        LinearLayout labels = new LinearLayout(context);
        labels.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(context);
        name.setText(displayLanguage(language));
        name.setTextColor(TEXT);
        name.setTextSize(16);
        labels.addView(name);

        TextView code = new TextView(context);
        code.setText(language);
        code.setTextColor(SECONDARY);
        code.setTextSize(12);
        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        codeLp.topMargin = dp(3);
        labels.addView(code, codeLp);
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button delete = new Button(context);
        delete.setText("删除");
        delete.setTextColor(0xFFB3261E);
        delete.setOnClickListener(v -> showDeleteConfirmation(model));
        row.addView(delete);

        modelList.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View divider = new View(context);
        divider.setBackgroundColor(0xFFE5E7EB);
        modelList.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
    }

    private void showDeleteConfirmation(TranslateRemoteModel model) {
        final FrameLayout overlay = new FrameLayout(context);
        overlay.setBackgroundColor(0x66000000);
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(18), dp(20), dp(12));
        panel.setBackgroundColor(Color.WHITE);
        TextView title = new TextView(context);
        title.setText("删除语言模型");
        title.setTextColor(TEXT);
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        panel.addView(title);
        TextView message = new TextView(context);
        message.setText("确定删除“" + displayLanguage(model.getLanguage())
                + "”模型吗？删除后，再次使用该语言翻译时会重新下载。");
        message.setTextColor(TEXT);
        message.setTextSize(14);
        LinearLayout.LayoutParams messageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        messageLp.topMargin = dp(12);
        panel.addView(message, messageLp);
        LinearLayout actions = new LinearLayout(context);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        Button cancel = new Button(context);
        cancel.setText("取消");
        cancel.setOnClickListener(v -> popupRoot.removeView(overlay));
        actions.addView(cancel);
        Button confirm = new Button(context);
        confirm.setText("删除");
        confirm.setTextColor(0xFFB3261E);
        confirm.setOnClickListener(v -> {
            popupRoot.removeView(overlay);
            deleteModel(model);
        });
        actions.addView(confirm);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsLp.topMargin = dp(12);
        panel.addView(actions, actionsLp);
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        panelLp.leftMargin = dp(24);
        panelLp.rightMargin = dp(24);
        overlay.addView(panel, panelLp);
        popupRoot.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void deleteModel(TranslateRemoteModel model) {
        if (loading || closed) return;
        loading = true;
        refreshButton.setEnabled(false);
        status.setText("正在删除：" + displayLanguage(model.getLanguage()));
        RemoteModelManager.getInstance().deleteDownloadedModel(model)
                .addOnSuccessListener(unused -> {
                    if (closed) return;
                    loading = false;
                    refreshButton.setEnabled(true);
                    Toast.makeText(context, "模型已删除", Toast.LENGTH_SHORT).show();
                    loadModels();
                })
                .addOnFailureListener(error -> {
                    if (closed) return;
                    loading = false;
                    refreshButton.setEnabled(true);
                    status.setText("删除失败");
                    Toast.makeText(context, "删除模型失败，请稍后重试", Toast.LENGTH_SHORT).show();
                });
    }

    private String displayLanguage(String language) {
        if ("zh".equals(language)) return "中文（简体/繁体共用模型）";
        Locale locale = Locale.forLanguageTag(language);
        String name = locale.getDisplayName(Locale.getDefault());
        return name == null || name.trim().isEmpty() ? language : name;
    }

    private void addMessage(String message) {
        TextView empty = new TextView(context);
        empty.setText(message);
        empty.setTextColor(SECONDARY);
        empty.setTextSize(14);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(12), dp(36), dp(12), dp(36));
        modelList.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private int dp(int value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
    }
}
