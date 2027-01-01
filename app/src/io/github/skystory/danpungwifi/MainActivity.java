package io.github.skystory.danpungwifi;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 단풍전용와이파이드라이버 상태 화면.
 * NEMESIS '런처' 버튼이 이 화면을 띄운다. 루트 권한이 필요한 정보는 NEMESIS 의 root 명령
 * (nemesis root -c "sh .../status.sh ...")으로 받는다.
 *  - 15초마다: status.sh --app (가벼운 요약만) → 왼쪽 요약만 갱신
 *  - 새로고침 버튼·리포트 탭: status.sh --report (요약 + 전체 리포트)
 *  - 로그 탭: status.sh --log ap|wlan
 * 루트 명령은 작업 스레드 하나에서 차례로만 돌린다(겹치거나 쌓이지 않게).
 */
public class MainActivity extends Activity {

    // ---------------------------------------------------------------- 패키지 경로·명령
    private static final String PACKAGE_DIR = "/data/nemesis/apps/Danpung-Only-WiFidriver";
    private static final String STATUS_SCRIPT = PACKAGE_DIR + "/status.sh";
    private static final String[] NEMESIS_BINARIES = { "/system/xbin/nemesis", "/system/bin/nemesis" };
    private static final String LOG_TAG = "DanpungWifi";
    private static final long COMMAND_TIMEOUT_MS = 40000;
    private static final long AUTO_REFRESH_MS = 15000;
    private static final int REPORT_DISPLAY_LIMIT = 128 * 1024;   // 리포트는 앞부분 128KB 까지
    private static final int LOG_DISPLAY_LIMIT = 64 * 1024;       // 로그는 끝부분 64KB 까지

    // ---------------------------------------------------------------- 색(어두운 차량 화면용)
    private static final int COLOR_BACKGROUND = Color.rgb(18, 20, 23);
    private static final int COLOR_CARD = Color.rgb(30, 34, 40);
    private static final int COLOR_CARD_PRESSED = Color.rgb(48, 54, 63);
    private static final int COLOR_TEXT = Color.rgb(232, 234, 237);
    private static final int COLOR_TEXT_DIM = Color.rgb(154, 160, 166);
    private static final int COLOR_OK = Color.rgb(52, 199, 89);
    private static final int COLOR_WARN = Color.rgb(255, 176, 32);
    private static final int COLOR_BAD = Color.rgb(255, 90, 95);
    private static final int COLOR_ACCENT = Color.rgb(64, 156, 255);

    // 요약 항목: status.sh 의 키 → 화면 이름 (이 순서로 보여 줌)
    private static final String[][] SUMMARY_ROWS = {
        { "dongle", "동글" },
        { "driver", "드라이버" },
        { "wlan", "wlan0" },
        { "hal", "순정 연동" },
        { "ap", "핫스팟" },
        { "daemon", "핫스팟 데몬" },
        { "acc", "시동" },
        { "danpung", "단풍" },
        { "aa", "AA 자동 연결" },
    };

    // 오른쪽 탭
    private static final int TAB_REPORT = 0;
    private static final int TAB_AP_LOG = 1;
    private static final int TAB_WLAN_LOG = 2;

    // 루트 명령 결과 종류
    private static final int RESULT_OK = 0;
    private static final int RESULT_TIMEOUT = 1;
    private static final int RESULT_FAILED = 2;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, TextView[]> summaryViews = new LinkedHashMap<String, TextView[]>();
    private HandlerThread rootWorkerThread;
    private Handler rootWorker;

    private TextView versionText;
    private TextView refreshStateText;
    private TextView verdictText;
    private View verdictBar;
    private TextView detailText;
    private ScrollView detailScroll;
    private TextView[] tabButtons;
    private TextView usbButton;
    private TextView clearLogButton;

    private int selectedTab = TAB_REPORT;
    private String shownDetailText = "";
    private String lastReportText = "";
    private boolean screenVisible;
    private boolean autoRefreshPaused;          // 응답이 없으면 자동 갱신을 멈추고 수동 새로고침을 기다린다
    private boolean summaryQueued;              // 요약 요청이 이미 줄에 있으면 또 넣지 않는다
    private int detailRequestNumber;            // 오른쪽 칸 요청 순번 — 가장 최근 요청의 결과만 보여 준다
    private boolean usbSaveRunning;
    private boolean logClearRunning;
    private String appVersionName = "";

    private final Runnable autoRefresh = new Runnable() {
        @Override public void run() {
            if (!screenVisible) return;
            if (!autoRefreshPaused) requestSummary();
            mainHandler.postDelayed(this, AUTO_REFRESH_MS);
        }
    };

    // ================================================================ 화면 수명
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            PackageInfo packageInfo = getPackageManager().getPackageInfo(getPackageName(), 0);
            appVersionName = packageInfo.versionName != null ? packageInfo.versionName : "";
        } catch (Exception unknown) { appVersionName = ""; }
        rootWorkerThread = new HandlerThread("root-worker");
        rootWorkerThread.start();
        rootWorker = new Handler(rootWorkerThread.getLooper());
        setContentView(buildScreen());
        requestReport(true);                       // 처음 열 때는 전체 리포트까지
    }

    @Override
    protected void onResume() {
        super.onResume();
        screenVisible = true;
        mainHandler.removeCallbacks(autoRefresh);
        mainHandler.postDelayed(autoRefresh, AUTO_REFRESH_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        screenVisible = false;
        mainHandler.removeCallbacks(autoRefresh);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        rootWorker.removeCallbacksAndMessages(null);
        rootWorkerThread.quit();
    }

    // 뒤로가기와 '닫기'가 모두 여기로 온다. 이 차의 펌웨어는 닫을 때 GET_TASKS 권한을 확인해 없으면 예외를 낸다.
    // 권한은 매니페스트에 있지만, 받지 못했더라도 앱이 꺼지지 않고 화면만 뒤로 보내게 한다
    @Override
    public void finish() {
        try {
            super.finish();
        } catch (SecurityException closeDenied) {
            Log.w(LOG_TAG, "화면을 닫지 못해 뒤로 보냄", closeDenied);
            try { moveTaskToBack(true); }
            catch (SecurityException moveDenied) { Log.w(LOG_TAG, "화면을 뒤로 보내지도 못함", moveDenied); }
        }
    }

    // ================================================================ 화면 구성
    private View buildScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BACKGROUND);
        root.setPadding(dp(20), dp(14), dp(20), dp(14));

        root.addView(buildHeader(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyParams.topMargin = dp(12);
        root.addView(body, bodyParams);

        LinearLayout.LayoutParams leftParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f);
        leftParams.rightMargin = dp(14);
        body.addView(buildSummaryPanel(), leftParams);
        body.addView(buildDetailPanel(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f));
        return root;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        // 제목은 남는 폭만 쓰고 넘치면 말줄임(좁은 화면에서 버튼이 밀리지 않게)
        TextView titleText = label("단풍전용와이파이드라이버", 22, COLOR_TEXT, true);
        titleText.setSingleLine(true);
        titleText.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(titleText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        versionText = label(appVersionName.length() > 0 ? "앱 v" + appVersionName : "", 14, COLOR_TEXT_DIM, false);
        versionText.setSingleLine(true);
        versionText.setPadding(dp(10), 0, dp(6), 0);
        header.addView(versionText);

        header.addView(button("새로고침", new View.OnClickListener() {
            @Override public void onClick(View view) { manualRefresh(); }
        }));
        usbButton = button("USB 저장", new View.OnClickListener() {
            @Override public void onClick(View view) { saveReportToUsb(); }
        });
        header.addView(usbButton);
        clearLogButton = button("로그 삭제", new View.OnClickListener() {
            @Override public void onClick(View view) { confirmClearLogs(); }
        });
        header.addView(clearLogButton);
        header.addView(button("닫기", new View.OnClickListener() {
            @Override public void onClick(View view) { finish(); }
        }));
        return header;
    }

    private View buildSummaryPanel() {
        ScrollView summaryScroll = new ScrollView(this);
        LinearLayout summaryList = new LinearLayout(this);
        summaryList.setOrientation(LinearLayout.VERTICAL);
        summaryScroll.addView(summaryList);

        // 결과 띠: 왼쪽 색 막대 + 판정 문장
        LinearLayout verdictCard = card();
        verdictCard.setOrientation(LinearLayout.HORIZONTAL);
        verdictBar = new View(this);
        verdictBar.setBackgroundColor(COLOR_TEXT_DIM);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(dp(6), ViewGroup.LayoutParams.MATCH_PARENT);
        barParams.rightMargin = dp(14);
        verdictCard.addView(verdictBar, barParams);
        verdictText = label("상태를 불러오는 중…", 20, COLOR_TEXT, true);
        verdictCard.addView(verdictText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        summaryList.addView(verdictCard, cardParams());

        // 항목 줄: ● 이름  값
        LinearLayout rowsCard = card();
        rowsCard.setOrientation(LinearLayout.VERTICAL);
        for (String[] row : SUMMARY_ROWS) {
            LinearLayout rowLayout = new LinearLayout(this);
            rowLayout.setOrientation(LinearLayout.HORIZONTAL);
            rowLayout.setGravity(Gravity.CENTER_VERTICAL);
            rowLayout.setPadding(0, dp(6), 0, dp(6));

            TextView levelDot = label("●", 16, COLOR_TEXT_DIM, false);
            levelDot.setPadding(0, 0, dp(10), 0);
            rowLayout.addView(levelDot);

            TextView nameText = label(row[1], 17, COLOR_TEXT_DIM, false);
            rowLayout.addView(nameText, new LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView valueText = label("-", 17, COLOR_TEXT, false);
            rowLayout.addView(valueText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            rowsCard.addView(rowLayout);
            summaryViews.put(row[0], new TextView[] { levelDot, valueText });
        }
        summaryList.addView(rowsCard, cardParams());

        refreshStateText = label("", 15, COLOR_TEXT_DIM, false);
        refreshStateText.setPadding(dp(4), 0, 0, dp(4));
        summaryList.addView(refreshStateText);

        TextView helpText = label("● 초록 정상  ● 노랑 확인 필요  ● 빨강 문제  ● 회색 정보\n요약은 15초마다, 리포트·로그는 새로고침 때 갱신됩니다.", 14, COLOR_TEXT_DIM, false);
        helpText.setPadding(dp(4), dp(2), 0, 0);
        summaryList.addView(helpText);
        return summaryScroll;
    }

    private View buildDetailPanel() {
        LinearLayout detailPanel = new LinearLayout(this);
        detailPanel.setOrientation(LinearLayout.VERTICAL);

        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] tabNames = { "리포트", "핫스팟 로그", "드라이버 로그" };
        tabButtons = new TextView[tabNames.length];
        for (int tabIndex = 0; tabIndex < tabNames.length; tabIndex++) {
            final int clickedTab = tabIndex;
            tabButtons[tabIndex] = button(tabNames[tabIndex], new View.OnClickListener() {
                @Override public void onClick(View view) { selectTab(clickedTab); }
            });
            tabRow.addView(tabButtons[tabIndex]);
        }
        detailPanel.addView(tabRow);

        detailScroll = new ScrollView(this);
        detailScroll.setBackground(rounded(COLOR_CARD, dp(10)));
        detailScroll.setPadding(dp(14), dp(12), dp(14), dp(12));
        detailText = label("", 13, COLOR_TEXT, false);
        detailText.setTypeface(Typeface.MONOSPACE);
        detailScroll.addView(detailText);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollParams.topMargin = dp(8);
        detailPanel.addView(detailScroll, scrollParams);

        updateTabButtons();
        return detailPanel;
    }

    // ================================================================ 요청 (모두 작업 스레드 하나에서 차례로)
    /** 가벼운 요약(--app). 왼쪽만 바뀌고 오른쪽 칸·스크롤은 그대로. */
    private void requestSummary() {
        if (summaryQueued) return;
        summaryQueued = true;
        rootWorker.post(new Runnable() {
            @Override public void run() {
                final CommandResult result = runAsRoot("sh " + STATUS_SCRIPT + " --app");
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        summaryQueued = false;
                        if (handleFailure(result)) return;
                        showSummary(result.output);
                        markRefreshed("요약");
                    }
                });
            }
        });
    }

    /** 요약 + 전체 리포트(--report). */
    private void requestReport(final boolean moveToTop) {
        final int requestNumber = ++detailRequestNumber;
        refreshStateText.setText("리포트를 만드는 중…");
        rootWorker.post(new Runnable() {
            @Override public void run() {
                final CommandResult result = runAsRoot("sh " + STATUS_SCRIPT + " --report");
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        if (handleFailure(result)) return;
                        if (result.output.startsWith("@busy")) { refreshStateText.setText("다른 리포트 작업이 진행 중 — 잠시 뒤 새로고침"); return; }
                        showSummary(result.output);
                        int reportStart = result.output.indexOf("@report");
                        if (reportStart >= 0) lastReportText = limitHead(result.output.substring(reportStart + "@report".length()).trim(), REPORT_DISPLAY_LIMIT);
                        if (requestNumber == detailRequestNumber && selectedTab == TAB_REPORT) showDetail(lastReportText, moveToTop ? SCROLL_TOP : SCROLL_KEEP);
                        markRefreshed("리포트");
                    }
                });
            }
        });
    }

    /** 서비스 로그 끝부분(--log ap|wlan). */
    private void requestLog(final int tab, final boolean moveToEnd) {
        final int requestNumber = ++detailRequestNumber;
        rootWorker.post(new Runnable() {
            @Override public void run() {
                final CommandResult result = runAsRoot("sh " + STATUS_SCRIPT + " --log " + (tab == TAB_AP_LOG ? "ap" : "wlan"));
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        if (handleFailure(result)) return;
                        if (requestNumber != detailRequestNumber || selectedTab != tab) return;   // 그 사이 다른 탭을 눌렀으면 버림
                        showDetail(limitTail(result.output, LOG_DISPLAY_LIMIT), moveToEnd ? SCROLL_BOTTOM : SCROLL_FOLLOW);
                        markRefreshed("로그");
                    }
                });
            }
        });
    }

    private void manualRefresh() {
        autoRefreshPaused = false;
        if (selectedTab == TAB_REPORT) requestReport(false);
        else { requestSummary(); requestLog(selectedTab, false); }
    }

    private void selectTab(int tab) {
        if (tab == selectedTab) return;
        selectedTab = tab;
        updateTabButtons();
        if (tab == TAB_REPORT) {
            if (lastReportText.length() > 0) showDetail(lastReportText, SCROLL_TOP);
            else requestReport(true);
            return;
        }
        showDetail("로그를 불러오는 중…", SCROLL_TOP);
        requestLog(tab, true);
    }

    /** 예전 런처 동작(status.sh 인자 없이): USB 가 꽂혀 있으면 리포트 사본을 저장한다. */
    private void saveReportToUsb() {
        if (usbSaveRunning) return;
        usbSaveRunning = true;
        usbButton.setEnabled(false);
        usbButton.setTextColor(COLOR_TEXT_DIM);
        Toast.makeText(this, "리포트 · 핫스팟 로그 · 드라이버 로그를 USB 에 저장하는 중…", Toast.LENGTH_SHORT).show();
        rootWorker.post(new Runnable() {
            @Override public void run() {
                final CommandResult result = runAsRoot("sh " + STATUS_SCRIPT);
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        usbSaveRunning = false;
                        usbButton.setEnabled(true);
                        usbButton.setTextColor(COLOR_TEXT);
                        String message = result.kind == RESULT_TIMEOUT ? "응답이 없어 저장하지 못했습니다" : "리포트를 만들지 못했습니다";
                        if (result.kind == RESULT_OK && result.output.startsWith("@busy")) message = "다른 확인이 실행 중입니다 — 잠시 뒤 다시 눌러 주세요";
                        for (String line : result.output.split("\n")) {
                            if (line.startsWith("저장:")) message = line.substring("저장:".length()).trim();          // 3개 탭을 한 파일로 저장함
                            else if (line.startsWith("리포트:")) message = line.substring("리포트:".length()).trim(); // USB 없음 등
                        }
                        Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    /** 로그 삭제는 되돌릴 수 없으니 한 번 묻는다. (THEME_HOLO_DARK 는 API 23 에서 권장 중단일 뿐, 대상 4.4 에서는 정상) */
    @SuppressWarnings("deprecation")
    private void confirmClearLogs() {
        if (logClearRunning) return;
        new AlertDialog.Builder(this, AlertDialog.THEME_HOLO_DARK)
            .setTitle("로그 삭제")
            .setMessage("3개 탭(리포트 · 핫스팟 로그 · 드라이버 로그)의 로그를 모두 지웁니다.\n리포트의 커널 메시지도 지금 이후 것만 보입니다.\n문제를 알려 주실 로그가 있다면 먼저 \"USB 저장\"을 해 두세요.")
            .setNegativeButton("취소", null)
            .setPositiveButton("삭제", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) { clearLogs(); }
            })
            .show();
    }

    /** status.sh --clear-logs: 로그 파일 내용만 비운다(NEMESIS 가 열어 둔 채로 계속 덧붙여 쓸 수 있게). */
    private void clearLogs() {
        logClearRunning = true;
        clearLogButton.setEnabled(false);
        clearLogButton.setTextColor(COLOR_TEXT_DIM);
        rootWorker.post(new Runnable() {
            @Override public void run() {
                final CommandResult result = runAsRoot("sh " + STATUS_SCRIPT + " --clear-logs");
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        logClearRunning = false;
                        clearLogButton.setEnabled(true);
                        clearLogButton.setTextColor(COLOR_TEXT);
                        boolean cleared = result.kind == RESULT_OK && result.output.indexOf("@cleared") >= 0;
                        Toast.makeText(MainActivity.this, cleared ? "3개 탭의 로그를 모두 지웠습니다" : "로그를 지우지 못했습니다", Toast.LENGTH_LONG).show();
                        if (!cleared) return;
                        lastReportText = "";
                        // 보고 있는 탭을 바로 다시 읽는다(다른 탭은 누를 때 새로 읽음)
                        if (selectedTab == TAB_REPORT) { showDetail("(로그를 지웠습니다 — 새 리포트를 만드는 중…)", SCROLL_TOP); requestReport(true); }
                        else requestLog(selectedTab, true);
                    }
                });
            }
        });
    }

    /** 실패·시간 초과면 화면에 알리고 true. 시간 초과면 자동 갱신을 멈춘다(멈춘 명령이 쌓이지 않게). */
    private boolean handleFailure(CommandResult result) {
        if (result.kind == RESULT_OK && result.output.indexOf("@summary") >= 0) return false;
        if (result.kind == RESULT_OK && result.output.startsWith("@busy")) return false;
        if (result.kind == RESULT_OK && result.output.indexOf("@summary") < 0 && !looksLikeStatusCall(result)) return false;
        clearSummary();
        if (result.kind == RESULT_TIMEOUT) {
            autoRefreshPaused = true;
            setVerdict("bad", "응답이 없습니다 — 자동 갱신을 멈췄습니다. 새로고침을 눌러 다시 시도하세요");
        } else {
            setVerdict("bad", "상태를 읽지 못했습니다 — NEMESIS 와 패키지 설치 상태를 확인하세요");
        }
        lastReportText = "명령 결과(rc=" + result.exitCode + "):\n" + limitHead(result.output, REPORT_DISPLAY_LIMIT);
        if (selectedTab == TAB_REPORT) showDetail(lastReportText, SCROLL_TOP);
        refreshStateText.setText("갱신 실패 " + new SimpleDateFormat("HH:mm:ss").format(new Date()));
        return true;
    }

    /** 요약·리포트 요청이었는가(로그 요청은 @summary 가 없어도 정상). */
    private static boolean looksLikeStatusCall(CommandResult result) {
        return result.command.endsWith("--app") || result.command.endsWith("--report");
    }

    private void markRefreshed(String what) {
        refreshStateText.setText("마지막 " + what + " 갱신 " + new SimpleDateFormat("HH:mm:ss").format(new Date()));
    }

    // ================================================================ 결과 표시
    private void showSummary(String output) {
        int summaryStart = output.indexOf("@summary");
        if (summaryStart < 0) return;
        int summaryEnd = output.indexOf("@report", summaryStart);
        if (summaryEnd < 0) summaryEnd = output.length();
        for (String line : output.substring(summaryStart, summaryEnd).split("\n")) {
            int equalsAt = line.indexOf('=');
            int barAt = line.indexOf('|');
            if (equalsAt <= 0 || barAt < equalsAt) continue;
            String key = line.substring(0, equalsAt).trim();
            String level = line.substring(equalsAt + 1, barAt).trim();
            String text = line.substring(barAt + 1).trim();
            if ("verdict".equals(key)) setVerdict(level, text);
            else if ("version".equals(key)) showVersion(text);
            else setSummaryRow(key, level, text);
        }
    }

    /** 앱과 설치된 패키지 버전이 다르면(오프라인 업데이트 뒤 옛 앱이 남은 경우 등) 노랑으로 알린다. */
    private void showVersion(String packageVersion) {
        boolean mismatch = appVersionName.length() > 0 && packageVersion.length() > 0 && !"?".equals(packageVersion)
                && !appVersionName.equals(packageVersion);
        versionText.setText("v" + packageVersion + (mismatch ? " (앱 " + appVersionName + " — 패키지 다시 설치 권장)" : ""));
        versionText.setTextColor(mismatch ? COLOR_WARN : COLOR_TEXT_DIM);
    }

    private void setVerdict(String level, String text) {
        verdictText.setText(text);
        verdictBar.setBackgroundColor(levelColor(level));
    }

    private void setSummaryRow(String key, String level, String text) {
        TextView[] rowViews = summaryViews.get(key);
        if (rowViews == null) return;
        rowViews[0].setTextColor(levelColor(level));
        rowViews[1].setText(text);
    }

    /** 상태를 못 읽었을 때 예전 값(초록)이 남아 헷갈리지 않게 모두 회색 "-" 로. */
    private void clearSummary() {
        for (TextView[] rowViews : summaryViews.values()) {
            rowViews[0].setTextColor(COLOR_TEXT_DIM);
            rowViews[1].setText("-");
        }
    }

    private static final int SCROLL_KEEP = 0;     // 지금 위치 그대로
    private static final int SCROLL_TOP = 1;      // 맨 위로
    private static final int SCROLL_BOTTOM = 2;   // 맨 아래로
    private static final int SCROLL_FOLLOW = 3;   // 이미 맨 아래를 보고 있을 때만 아래로 따라감

    private void showDetail(String text, final int scrollMode) {
        String newText = text == null || text.length() == 0 ? "(내용 없음)" : text;
        boolean atBottom = detailScroll.getChildCount() > 0
                && detailScroll.getScrollY() + detailScroll.getHeight() >= detailScroll.getChildAt(0).getHeight() - dp(24);
        if (!newText.equals(shownDetailText)) {                    // 같은 내용이면 다시 그리지 않는다(스크롤·계산 비용)
            shownDetailText = newText;
            detailText.setText(newText);
        }
        final boolean goBottom = scrollMode == SCROLL_BOTTOM || (scrollMode == SCROLL_FOLLOW && atBottom);
        if (scrollMode == SCROLL_TOP) detailScroll.scrollTo(0, 0);
        else if (goBottom) detailScroll.post(new Runnable() { @Override public void run() { detailScroll.fullScroll(View.FOCUS_DOWN); } });
    }

    private void updateTabButtons() {
        for (int tabIndex = 0; tabIndex < tabButtons.length; tabIndex++) {
            boolean selected = tabIndex == selectedTab;
            tabButtons[tabIndex].setTextColor(selected ? COLOR_TEXT : COLOR_TEXT_DIM);
            tabButtons[tabIndex].setBackground(buttonBackground(selected ? COLOR_ACCENT : COLOR_CARD));
        }
    }

    private static int levelColor(String level) {
        if ("ok".equals(level)) return COLOR_OK;
        if ("warn".equals(level)) return COLOR_WARN;
        if ("bad".equals(level)) return COLOR_BAD;
        return COLOR_TEXT_DIM;
    }

    private static String limitHead(String text, int limit) {
        if (text.length() <= limit) return text;
        return text.substring(0, limit) + "\n… (너무 길어 " + (limit / 1024) + "KB 까지만 표시)";
    }

    private static String limitTail(String text, int limit) {
        if (text.length() <= limit) return text;
        String tail = text.substring(text.length() - limit);
        int lineStart = tail.indexOf('\n');
        return "… (앞부분 생략)\n" + (lineStart >= 0 ? tail.substring(lineStart + 1) : tail);
    }

    // ================================================================ 루트 명령 (NEMESIS root)
    private static final class CommandResult {
        final String command;
        final int kind;
        final int exitCode;
        final String output;
        CommandResult(String command, int kind, int exitCode, String output) {
            this.command = command; this.kind = kind; this.exitCode = exitCode; this.output = output;
        }
    }

    /** nemesis root -c "<명령>" 을 실행해 출력을 돌려준다(작업 스레드에서만 부름). 정해진 시간이 지나면 끊는다. */
    private static CommandResult runAsRoot(String shellCommand) {
        String nemesisBinary = null;
        for (String candidate : NEMESIS_BINARIES) if (new File(candidate).exists()) { nemesisBinary = candidate; break; }
        if (nemesisBinary == null) return new CommandResult(shellCommand, RESULT_FAILED, 127, "NEMESIS 명령(/system/xbin/nemesis)을 찾을 수 없습니다.");
        final Process process;
        try {
            process = new ProcessBuilder(nemesisBinary, "root", "-c", shellCommand).redirectErrorStream(true).start();
            process.getOutputStream().close();
        } catch (Exception startFailed) {
            return new CommandResult(shellCommand, RESULT_FAILED, 126, "명령을 시작하지 못했습니다: " + startFailed);
        }
        final ByteArrayOutputStream collected = new ByteArrayOutputStream();
        final int[] exitCode = { -1 };
        Thread reader = new Thread() {
            @Override public void run() {
                try {
                    InputStream stream = process.getInputStream();
                    byte[] buffer = new byte[8192];
                    int readCount;
                    while ((readCount = stream.read(buffer)) > 0) {
                        synchronized (collected) { collected.write(buffer, 0, readCount); }
                    }
                    stream.close();
                    exitCode[0] = process.waitFor();
                } catch (Exception ignored) { }
            }
        };
        reader.start();
        try { reader.join(COMMAND_TIMEOUT_MS); } catch (InterruptedException ignored) { }
        boolean timedOut = reader.isAlive();
        process.destroy();
        String text;
        synchronized (collected) {
            try { text = collected.toString("UTF-8"); } catch (Exception encodingFailed) { text = collected.toString(); }
        }
        if (timedOut) return new CommandResult(shellCommand, RESULT_TIMEOUT, -1, text + "\n(" + (COMMAND_TIMEOUT_MS / 1000) + "초 안에 끝나지 않아 중단)");
        return new CommandResult(shellCommand, RESULT_OK, exitCode[0], text);
    }

    // ================================================================ 보기 도우미
    private TextView label(String text, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private TextView button(String text, View.OnClickListener onClick) {
        TextView view = label(text, 16, COLOR_TEXT, false);
        view.setGravity(Gravity.CENTER);
        view.setSingleLine(true);
        view.setPadding(dp(16), dp(10), dp(16), dp(10));
        view.setBackground(buttonBackground(COLOR_CARD));
        view.setClickable(true);
        view.setOnClickListener(onClick);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.leftMargin = dp(8);
        view.setLayoutParams(params);
        return view;
    }

    private LinearLayout card() {
        LinearLayout view = new LinearLayout(this);
        view.setBackground(rounded(COLOR_CARD, dp(10)));
        view.setPadding(dp(16), dp(14), dp(16), dp(14));
        return view;
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(10);
        return params;
    }

    private StateListDrawable buttonBackground(int normalColor) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] { android.R.attr.state_pressed }, rounded(COLOR_CARD_PRESSED, dp(8)));
        states.addState(new int[] {}, rounded(normalColor, dp(8)));
        return states;
    }

    private static GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }
}
