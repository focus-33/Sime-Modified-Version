package com.shiyu.sime.ime.translation;

import android.app.Dialog;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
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

/** Displays downloaded ML Kit translation models in a dialog owned by the IME window. */
public final class LanguageModelManagerActivity {

    private static volatile LanguageModelManagerActivity activeInstance;

    public static void show(Context context) {
        LanguageModelManagerActivity manager = new LanguageModelManagerActivity(context);
        activeInstance = manager;
        manager.dialog.show();
        Window window = manager.dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.white);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
        }
        manager.loadModels();
    }

    /** Lets the IME consume Back while the model manager dialog is open. */
    public static boolean closeIfOpen() {
        LanguageModelManagerActivity manager = activeInstance;
        if (manager == null || !manager.dialog.isShowing()) return false;
        manager.dialog.dismiss();
        return true;
    }

    private static final int TEXT = 0xFF202124;
    private static final int SECONDARY = 0xFF6B7280;

    private final Context context;
    private final Dialog dialog;
    private LinearLayout modelList;
    private TextView status;
    private Button refreshButton;
    private boolean loading;

    private LanguageModelManagerActivity(Context context) {
        this.context = context;
        dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setOnDismissListener(unused -> {
            if (activeInstance == this) activeInstance = null;
        });
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                dialog.dismiss();
                return true;
            }
            return false;
        });

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(dp(20), dp(24), dp(20), dp(16));

        TextView title = new TextView(context);
        title.setText("语言模型管理");
        title.setTextColor(TEXT);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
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

        dialog.setContentView(root);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
    }

    private void loadModels() {
        if (loading) return;
        loading = true;
        refreshButton.setEnabled(false);
        status.setText("正在读取已下载模型…");
        modelList.removeAllViews();

        RemoteModelManager.getInstance()
                .getDownloadedModels(TranslateRemoteModel.class)
                .addOnSuccessListener(models -> {
                    if (!dialog.isShowing()) return;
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
                    if (!dialog.isShowing()) return;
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
        delete.setOnClickListener(v -> confirmDelete(model));
        row.addView(delete);

        modelList.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View divider = new View(context);
        divider.setBackgroundColor(0xFFE5E7EB);
        modelList.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
    }

    private void confirmDelete(TranslateRemoteModel model) {
        String name = displayLanguage(model.getLanguage());
        new AlertDialog.Builder(context)
                .setTitle("删除语言模型")
                .setMessage("确定删除“" + name + "”模型吗？删除后，再次使用该语言翻译时会重新下载。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) -> deleteModel(model))
                .show();
    }

    private void deleteModel(TranslateRemoteModel model) {
        if (loading) return;
        loading = true;
        refreshButton.setEnabled(false);
        status.setText("正在删除：" + displayLanguage(model.getLanguage()));
        RemoteModelManager.getInstance().deleteDownloadedModel(model)
                .addOnSuccessListener(unused -> {
                    loading = false;
                    refreshButton.setEnabled(true);
                    Toast.makeText(context, "模型已删除", Toast.LENGTH_SHORT).show();
                    loadModels();
                })
                .addOnFailureListener(error -> {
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
