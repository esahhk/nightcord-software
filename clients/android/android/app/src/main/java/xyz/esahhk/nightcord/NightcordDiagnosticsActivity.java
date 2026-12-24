package xyz.esahhk.nightcord;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

public class NightcordDiagnosticsActivity extends AppCompatActivity {

    public static final String EXTRA_FOCUS_ERROR_ID = "focus_error_id";
    public static final int RESULT_RETRY_RELOAD = 1001;

    private enum TabMode {
        ERRORS,
        LOGS,
        VERSIONS,
    }

    private NightcordDiagnostics diagnostics;
    private NightcordWebCacheManager cacheManager;

    private TabMode currentTab = TabMode.ERRORS;
    private String severityFilter = "ALL";
    private boolean newestFirst = true;
    private JSONObject selectedError = null;
    private JSONArray versionInventory = new JSONArray();

    private LinearLayout contentContainer;
    private TextView statusSummaryView;
    private Button tabErrorsBtn;
    private Button tabLogsBtn;
    private Button tabVersionsBtn;

    private String pendingExportContent = "";
    private ActivityResultLauncher<Intent> exportSafLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        diagnostics = NightcordDiagnostics.getInstance(this);
        cacheManager = new NightcordWebCacheManager(this);
        versionInventory = cacheManager.getVersionInventoryJson();

        String focusId = getIntent() != null ? getIntent().getStringExtra(EXTRA_FOCUS_ERROR_ID) : null;
        if (focusId != null && !focusId.isEmpty()) {
            selectedError = diagnostics.findErrorById(focusId);
        }

        exportSafLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                Uri uri = result.getData() != null ? result.getData().getData() : null;
                if (result.getResultCode() != RESULT_OK || uri == null || pendingExportContent == null) {
                    pendingExportContent = "";
                    return;
                }
                try (OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
                    if (out != null) {
                        out.write(pendingExportContent.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        Toast.makeText(this, "诊断报告已导出", Toast.LENGTH_SHORT).show();
                    }
                } catch (IOException | SecurityException e) {
                    Toast.makeText(this, "导出失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                } finally {
                    pendingExportContent = "";
                }
            }
        );

        getOnBackPressedDispatcher().addCallback(
            this,
            new OnBackPressedCallback(true) {
                @Override
                public void handleOnBackPressed() {
                    if (selectedError != null) {
                        selectedError = null;
                        renderBody();
                        return;
                    }
                    finish();
                }
            }
        );

        buildUi();
        renderBody();
    }

    private void buildUi() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat ctrl = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (ctrl != null) {
            ctrl.setAppearanceLightStatusBars(false);
            ctrl.setAppearanceLightNavigationBars(false);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#51476A"));

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        // Header bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Color.parseColor("#3E365B"));
        header.setPadding(dp(12), dp(10), dp(12), dp(10));

        Button backBtn = makePillButton("← 返回", "#51476A", "#7D7694");
        backBtn.setOnClickListener(v -> {
            if (selectedError != null) {
                selectedError = null;
                renderBody();
            } else {
                finish();
            }
        });
        header.addView(backBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));

        TextView titleView = new TextView(this);
        titleView.setText("程序错误诊断中心");
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleView.getPaint().setFakeBoldText(true);
        titleView.setPadding(dp(10), 0, dp(8), 0);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button reloadBtn = makePillButton("重试加载", "#315D70", "#45DDFD");
        reloadBtn.setOnClickListener(v -> {
            setResult(RESULT_RETRY_RELOAD);
            finish();
        });
        header.addView(reloadBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));

        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Status banner
        LinearLayout statusBox = new LinearLayout(this);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setBackgroundColor(Color.parseColor("#352E4F"));
        statusBox.setPadding(dp(12), dp(10), dp(12), dp(10));

        statusSummaryView = new TextView(this);
        statusSummaryView.setTextColor(Color.parseColor("#DCD7E5"));
        statusSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        statusSummaryView.setLineSpacing(0f, 1.35f);
        statusBox.addView(statusSummaryView);

        // Global action row
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setPadding(0, dp(8), 0, 0);

        Button copyAllBtn = makeSmallActionButton("复制完整报告");
        copyAllBtn.setOnClickListener(v -> copyText(diagnostics.buildFullDiagnosticsReportText(versionInventory), "完整诊断报告已复制"));
        actionRow.addView(copyAllBtn, makeActionLp(0));

        Button exportTxtBtn = makeSmallActionButton("导出 TXT");
        exportTxtBtn.setOnClickListener(v -> launchExportFile("nightcord-diagnostics.txt", "text/plain", diagnostics.buildFullDiagnosticsReportText(versionInventory)));
        actionRow.addView(exportTxtBtn, makeActionLp(dp(6)));

        Button exportJsonBtn = makeSmallActionButton("导出 JSON");
        exportJsonBtn.setOnClickListener(v -> launchExportFile("nightcord-diagnostics.json", "application/json", diagnostics.buildFullDiagnosticsReportJson(versionInventory, selectedError)));
        actionRow.addView(exportJsonBtn, makeActionLp(dp(6)));

        Button clearBtn = makeSmallActionButton("清空记录");
        clearBtn.setOnClickListener(v -> {
            diagnostics.clearErrors();
            selectedError = null;
            Toast.makeText(this, "已清空历史错误记录", Toast.LENGTH_SHORT).show();
            renderBody();
        });
        actionRow.addView(clearBtn, makeActionLp(dp(6)));

        HorizontalScrollView actionScroll = new HorizontalScrollView(this);
        actionScroll.setHorizontalScrollBarEnabled(false);
        actionScroll.setFillViewport(false);
        actionScroll.addView(
            actionRow,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        );
        statusBox.addView(actionScroll);
        root.addView(statusBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Tabs row
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setBackgroundColor(Color.parseColor("#29203B"));
        tabRow.setPadding(dp(10), dp(6), dp(10), dp(6));

        tabErrorsBtn = makeTabButton("错误记录");
        tabErrorsBtn.setOnClickListener(v -> {
            selectedError = null;
            currentTab = TabMode.ERRORS;
            renderBody();
        });
        tabRow.addView(tabErrorsBtn, makeTabLp(0));

        tabLogsBtn = makeTabButton("运行日志");
        tabLogsBtn.setOnClickListener(v -> {
            selectedError = null;
            currentTab = TabMode.LOGS;
            renderBody();
        });
        tabRow.addView(tabLogsBtn, makeTabLp(dp(6)));

        tabVersionsBtn = makeTabButton("版本信息");
        tabVersionsBtn.setOnClickListener(v -> {
            selectedError = null;
            currentTab = TabMode.VERSIONS;
            versionInventory = cacheManager.getVersionInventoryJson();
            renderBody();
        });
        tabRow.addView(tabVersionsBtn, makeTabLp(dp(6)));

        root.addView(tabRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        contentContainer = new LinearLayout(this);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setPadding(dp(12), dp(12), dp(12), dp(24));
        scroll.addView(contentContainer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private void renderBody() {
        versionInventory = cacheManager.getVersionInventoryJson();
        updateStatusSummary();
        updateTabButtons();
        contentContainer.removeAllViews();

        if (selectedError != null) {
            renderErrorDetail(selectedError);
            return;
        }
        if (currentTab == TabMode.ERRORS) {
            renderErrorsTab();
        } else if (currentTab == TabMode.LOGS) {
            renderLogsTab();
        } else {
            renderVersionsTab();
        }
    }

    private void updateStatusSummary() {
        String sourceLabel = NightcordDiagnostics.formatResourceSourceLabel(diagnostics.getCurrentResourceSource());
        String sha = diagnostics.getCurrentCommitSha();
        String shortSha = sha.length() > 8 ? sha.substring(0, 8) : sha;
        String text = String.format(
            Locale.US,
            "App v%s (%d) · Web v%s · 来源: %s%s\n%s · %s",
            diagnostics.getAppVersionName(),
            diagnostics.getAppVersionCode(),
            diagnostics.getCurrentWebVersion(),
            sourceLabel,
            shortSha.isEmpty() ? "" : " · #" + shortSha,
            diagnostics.getAndroidVersionLabel(),
            diagnostics.getWebViewVersionLabel()
        );
        statusSummaryView.setText(text);
    }

    private void updateTabButtons() {
        int errCount = diagnostics.getErrorCount();
        tabErrorsBtn.setText("错误 (" + errCount + ")");
        styleTabButton(tabErrorsBtn, currentTab == TabMode.ERRORS);
        styleTabButton(tabLogsBtn, currentTab == TabMode.LOGS);
        styleTabButton(tabVersionsBtn, currentTab == TabMode.VERSIONS);
    }

    private void renderErrorsTab() {
        LinearLayout filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(0, 0, 0, dp(10));

        String[] filters = new String[] { "ALL", NightcordDiagnostics.SEV_FATAL, NightcordDiagnostics.SEV_ERROR, NightcordDiagnostics.SEV_WARN };
        String[] labels = new String[] { "全部", "致命", "错误", "警告" };
        for (int i = 0; i < filters.length; i++) {
            final String f = filters[i];
            Button btn = makeSmallActionButton(labels[i]);
            boolean active = f.equals(severityFilter);
            styleFilterButton(btn, active);
            btn.setOnClickListener(v -> {
                severityFilter = f;
                renderBody();
            });
            filterRow.addView(btn, makeActionLp(i == 0 ? 0 : dp(6)));
        }

        Button sortBtn = makeSmallActionButton(newestFirst ? "最新 ↓" : "最早 ↑");
        sortBtn.setOnClickListener(v -> {
            newestFirst = !newestFirst;
            renderBody();
        });
        filterRow.addView(sortBtn, makeActionLp(dp(6)));
        HorizontalScrollView filterScroll = new HorizontalScrollView(this);
        filterScroll.setHorizontalScrollBarEnabled(false);
        filterScroll.setFillViewport(false);
        filterScroll.addView(
            filterRow,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        );
        contentContainer.addView(filterScroll);

        List<JSONObject> errors = diagnostics.getErrors(severityFilter, newestFirst);
        if (errors.isEmpty()) {
            contentContainer.addView(makeEmptyStateCard("当前筛选条件下没有错误记录。\n系统运行与资源加载异常时会自动记录到这里。"));
            return;
        }

        for (JSONObject err : errors) {
            LinearLayout card = makeCardLayout();
            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            String sev = err.optString("severity", "ERROR");
            TextView badge = new TextView(this);
            badge.setText(sev);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            badge.setTextColor(Color.BLACK);
            badge.getPaint().setFakeBoldText(true);
            badge.setPadding(dp(6), dp(2), dp(6), dp(2));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setCornerRadius(dp(4));
            if (NightcordDiagnostics.SEV_FATAL.equals(sev)) {
                badgeBg.setColor(Color.parseColor("#FE55A8"));
                badge.setTextColor(Color.WHITE);
            } else if (NightcordDiagnostics.SEV_WARN.equals(sev)) {
                badgeBg.setColor(Color.parseColor("#FFDD57"));
            } else {
                badgeBg.setColor(Color.parseColor("#45DDFD"));
            }
            badge.setBackground(badgeBg);
            top.addView(badge);

            TextView title = new TextView(this);
            title.setText(err.optString("title", "程序错误"));
            title.setTextColor(Color.WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            title.getPaint().setFakeBoldText(true);
            title.setPadding(dp(8), 0, 0, 0);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(top);

            TextView meta = new TextView(this);
            meta.setText(
                err.optString("timestampIso", "") +
                "  ·  " + err.optString("module", "") +
                "  ·  " + err.optString("type", "")
            );
            meta.setTextColor(Color.parseColor("#A8A0B9"));
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            meta.setPadding(0, dp(4), 0, 0);
            card.addView(meta);

            TextView summary = new TextView(this);
            summary.setText(err.optString("message", ""));
            summary.setTextColor(Color.parseColor("#DCD7E5"));
            summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            summary.setMaxLines(3);
            summary.setEllipsize(TextUtils.TruncateAt.END);
            summary.setPadding(0, dp(6), 0, 0);
            card.addView(summary);

            TextView tapHint = new TextView(this);
            tapHint.setText("点击查看详情、完整堆栈、上下文与导出选项 →");
            tapHint.setTextColor(Color.parseColor("#45DDFD"));
            tapHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            tapHint.setPadding(0, dp(6), 0, 0);
            card.addView(tapHint);

            card.setOnClickListener(v -> {
                selectedError = err;
                renderBody();
            });
            contentContainer.addView(card, makeCardLp());
        }
    }

    private void renderErrorDetail(JSONObject err) {
        LinearLayout topBtns = new LinearLayout(this);
        topBtns.setOrientation(LinearLayout.HORIZONTAL);
        topBtns.setPadding(0, 0, 0, dp(10));

        Button backList = makeSmallActionButton("← 返回列表");
        backList.setOnClickListener(v -> {
            selectedError = null;
            renderBody();
        });
        topBtns.addView(backList, makeActionLp(0));

        Button copyOne = makeSmallActionButton("复制错误报告");
        copyOne.setOnClickListener(v -> copyText(diagnostics.buildSingleErrorReportText(err, versionInventory), "错误报告已复制到剪贴板"));
        topBtns.addView(copyOne, makeActionLp(dp(6)));

        Button expTxt = makeSmallActionButton("导出 TXT");
        expTxt.setOnClickListener(v -> launchExportFile("nightcord-error.txt", "text/plain", diagnostics.buildSingleErrorReportText(err, versionInventory)));
        topBtns.addView(expTxt, makeActionLp(dp(6)));

        Button expJson = makeSmallActionButton("导出 JSON");
        expJson.setOnClickListener(v -> launchExportFile("nightcord-error.json", "application/json", diagnostics.buildFullDiagnosticsReportJson(versionInventory, err)));
        topBtns.addView(expJson, makeActionLp(dp(6)));

        HorizontalScrollView topBtnsScroll = new HorizontalScrollView(this);
        topBtnsScroll.setHorizontalScrollBarEnabled(false);
        topBtnsScroll.setFillViewport(false);
        topBtnsScroll.addView(
            topBtns,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        );
        contentContainer.addView(topBtnsScroll);

        LinearLayout card = makeCardLayout();
        addDetailRow(card, "错误标题", err.optString("title", ""));
        addDetailRow(card, "错误类型", err.optString("type", "") + " (" + err.optString("severity", "") + ")");
        addDetailRow(card, "发生时间", err.optString("timestampIso", ""));
        addDetailRow(card, "所属模块", err.optString("module", ""));
        addDetailRow(card, "错误摘要", err.optString("message", ""));
        addDetailRow(card, "异常类", err.optString("exceptionClass", ""));
        addDetailRow(card, "出错位置", err.optString("sourceLocation", ""));
        addDetailRow(card, "目标 URL", err.optString("url", ""));
        int status = err.optInt("httpStatus", 0);
        if (status > 0) {
            addDetailRow(card, "HTTP 状态码", String.valueOf(status));
        }
        addDetailRow(card, "请求信息 (脱敏)", err.optString("requestSummary", ""));
        addDetailRow(card, "响应信息 (脱敏)", err.optString("responseSummary", ""));
        addDetailRow(
            card,
            "运行版本",
            "App " + err.optString("appVersion", "") + " (" + err.optLong("appVersionCode", 0) + ") · Web " +
            err.optString("webVersion", "") + " · " +
            NightcordDiagnostics.formatResourceSourceLabel(err.optString("resourceSource", ""))
        );
        addDetailRow(card, "设备与内核", err.optString("androidVersion", "") + " · " + err.optString("webViewVersion", "") + " · " + err.optString("deviceEnv", ""));
        if (err.has("context")) {
            addDetailRow(card, "上下文数据", err.optJSONObject("context") != null ? err.optJSONObject("context").toString() : "");
        }
        contentContainer.addView(card, makeCardLp());

        // Collapsible raw error + stacktrace box
        String rawMsg = err.optString("rawMessage", "");
        String stack = err.optString("stackTrace", "");
        if (!rawMsg.isEmpty() || !stack.isEmpty()) {
            LinearLayout rawCard = makeCardLayout();
            TextView rawHeader = new TextView(this);
            rawHeader.setText("原始错误信息与完整堆栈 (点击折叠/展开)");
            rawHeader.setTextColor(Color.parseColor("#45DDFD"));
            rawHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            rawHeader.getPaint().setFakeBoldText(true);
            rawCard.addView(rawHeader);

            TextView mono = new TextView(this);
            mono.setText((rawMsg.isEmpty() ? "" : rawMsg + "\n\n") + stack);
            mono.setTextColor(Color.parseColor("#EFEBF5"));
            mono.setTypeface(Typeface.MONOSPACE);
            mono.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            mono.setTextIsSelectable(true);
            mono.setPadding(0, dp(8), 0, 0);
            mono.setVisibility(View.VISIBLE);
            rawCard.addView(mono);

            rawHeader.setOnClickListener(v ->
                mono.setVisibility(mono.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE)
            );
            contentContainer.addView(rawCard, makeCardLp());
        }
    }

    private void renderLogsTab() {
        List<JSONObject> logs = diagnostics.getRunLogs(250);
        if (logs.isEmpty()) {
            contentContainer.addView(makeEmptyStateCard("暂无运行日志。"));
            return;
        }
        LinearLayout card = makeCardLayout();
        for (JSONObject log : logs) {
            TextView row = new TextView(this);
            String lvl = log.optString("level", "INFO");
            row.setText(
                log.optString("timestampIso", "") +
                " [" + lvl + "][" + log.optString("stage", "") + "] " +
                log.optString("message", "")
            );
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            row.setTypeface(Typeface.MONOSPACE);
            if (NightcordDiagnostics.SEV_FATAL.equals(lvl) || NightcordDiagnostics.SEV_ERROR.equals(lvl)) {
                row.setTextColor(Color.parseColor("#FE8EC4"));
            } else if (NightcordDiagnostics.SEV_WARN.equals(lvl)) {
                row.setTextColor(Color.parseColor("#FFDD57"));
            } else {
                row.setTextColor(Color.parseColor("#DCD7E5"));
            }
            row.setPadding(0, dp(4), 0, dp(4));
            row.setTextIsSelectable(true);
            card.addView(row);
        }
        contentContainer.addView(card, makeCardLp());
    }

    private void renderVersionsTab() {
        if (versionInventory == null || versionInventory.length() == 0) {
            contentContainer.addView(makeEmptyStateCard("尚未检测到本地缓存或 APK 内置网页版本。"));
            return;
        }
        for (int i = 0; i < versionInventory.length(); i++) {
            JSONObject v = versionInventory.optJSONObject(i);
            if (v == null) {
                continue;
            }
            LinearLayout card = makeCardLayout();
            boolean active = v.optBoolean("isActive", false);
            addDetailRow(card, "状态层级", v.optString("tier", "") + (active ? "  [当前正在运行]" : ""));
            addDetailRow(card, "网页版本号", v.optString("version", "unknown"));
            addDetailRow(card, "版本来源", NightcordDiagnostics.formatResourceSourceLabel(v.optString("source", "")));
            addDetailRow(card, "Version ID", v.optString("versionId", ""));
            addDetailRow(card, "Commit SHA", v.optString("commitSha", ""));
            addDetailRow(card, "构建/下载时间", v.optString("time", ""));
            addDetailRow(
                card,
                "完整性与可启动",
                "SHA-256=" + v.optBoolean("integrityVerified", false) +
                " · Bootable=" + v.optBoolean("bootable", false) +
                " · 文件数=" + v.optInt("fileCount", 0)
            );
            contentContainer.addView(card, makeCardLp());
        }
    }

    private void addDetailRow(LinearLayout parent, String label, String value) {
        if (value == null || value.trim().isEmpty()) {
            return;
        }
        TextView tv = new TextView(this);
        tv.setText(label + ": " + value);
        tv.setTextColor(Color.parseColor("#EFEBF5"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setLineSpacing(0f, 1.35f);
        tv.setTextIsSelectable(true);
        tv.setPadding(0, dp(3), 0, dp(3));
        parent.addView(tv);
    }

    private View makeEmptyStateCard(String message) {
        LinearLayout card = makeCardLayout();
        TextView tv = new TextView(this);
        tv.setText(message);
        tv.setTextColor(Color.parseColor("#C5BED4"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(20), dp(12), dp(20));
        card.addView(tv);
        return card;
    }

    private LinearLayout makeCardLayout() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#3E365B"));
        bg.setStroke(dp(1), Color.parseColor("#6B6483"));
        bg.setCornerRadius(dp(10));
        card.setBackground(bg);
        return card;
    }

    private LinearLayout.LayoutParams makeCardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(10);
        return lp;
    }

    private Button makePillButton(String text, String fillHex, String strokeHex) {
        Button btn = new Button(this);
        btn.setAllCaps(false);
        btn.setText(text);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        btn.setPadding(dp(12), 0, dp(12), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(fillHex));
        bg.setStroke(dp(1), Color.parseColor(strokeHex));
        bg.setCornerRadius(dp(6));
        btn.setBackground(bg);
        return btn;
    }

    private Button makeSmallActionButton(String text) {
        Button btn = makePillButton(text, "#51476A", "#7D7694");
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setSingleLine(true);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setPadding(dp(11), 0, dp(11), 0);
        return btn;
    }

    private void styleFilterButton(Button btn, boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(active ? "#315D70" : "#51476A"));
        bg.setStroke(dp(1), Color.parseColor(active ? "#45DDFD" : "#7D7694"));
        bg.setCornerRadius(dp(6));
        btn.setBackground(bg);
    }

    private LinearLayout.LayoutParams makeActionLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(34)
        );
        lp.leftMargin = leftMargin;
        return lp;
    }

    private Button makeTabButton(String text) {
        Button btn = makePillButton(text, "#3E365B", "#6B6483");
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        return btn;
    }

    private void styleTabButton(Button btn, boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(active ? "#51476A" : "#29203B"));
        bg.setStroke(dp(1), Color.parseColor(active ? "#45DDFD" : "#51476A"));
        bg.setCornerRadius(dp(6));
        btn.setBackground(bg);
        btn.setTextColor(active ? Color.WHITE : Color.parseColor("#C5BED4"));
    }

    private LinearLayout.LayoutParams makeTabLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private void copyText(String content, String toastMsg) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Nightcord Diagnostics", content));
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }

    private void launchExportFile(String filename, String mimeType, String content) {
        pendingExportContent = content;
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(mimeType);
            intent.putExtra(Intent.EXTRA_TITLE, filename);
            exportSafLauncher.launch(intent);
        } catch (ActivityNotFoundException e) {
            pendingExportContent = "";
            Toast.makeText(this, "未找到可用的文件保存应用，请使用复制功能", Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
