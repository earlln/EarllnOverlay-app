package com.earlln.overlay.note;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.earlln.overlay.R;

import java.util.ArrayList;
import java.util.List;

/**
 * '📝 자막 노트' 오버레이 UI 전체를 관리한다. (메인 스레드 전용)
 *
 *  - 플로팅 버튼 : 화면 위에 항상 떠 있음. 탭 → 패널 열기/닫기, 드래그 → 이동. 아래에 상태 안내 라벨
 *  - 패널        : 우측 반투명 창. 확정 문장 + 번역이 차곡차곡 쌓임. 이동/크기조절/닫기/복사/공유
 *  - 📝 배지     : 패널이 닫혀 있는 동안 새로 들어온 문장 수 (📝 버튼 오른쪽 위)
 *  - 하단 자막   : (설정 시) 화면 아래 실시간 자막. 패널이 열려 있으면 자동 숨김, 터치는 아래 앱으로 통과
 */
public final class NotePanelController {

    private static final String TAG = "EarllnOverlay";
    private static final int MAX_ENTRIES = 500;
    private static final long STATUS_HIDE_MS = 6000;
    private static final long BAR_HIDE_MS = 5000;

    private enum PanelState { CLOSED, OPEN, HIDDEN }

    private final Context ctx;
    private final WindowManager wm;
    private final Handler handler;
    private final int touchSlop;

    private final List<NoteEntry> entries = new ArrayList<>();
    private final NoteAdapter adapter;

    // 플로팅 버튼
    private View buttonRoot;
    private TextView tvStatus;
    private WindowManager.LayoutParams buttonLp;

    // 패널
    private View panelRoot;
    private TextView tvTitle, tvEmpty, tvLiveEn, tvLiveKo, btnExpand, tvPanelStatus, tvApiStatus;
    /** API 상태 표시용 (Deepgram 음성 인식 / Claude 번역) */
    private String sttApi = "확인 중", llmApi = "확인 중";
    private View liveContainer;
    private RecyclerView rv;
    private WindowManager.LayoutParams panelLp;
    private boolean panelPositioned = false;
    /** 사용자가 손잡이(◢)로 정한 크기 (px, 0 이면 기본 크기) — 위치와 함께 저장됨 */
    private int customW = 0, customH = 0;
    private final android.content.SharedPreferences geoPrefs;

    // 패널 상태 줄 (마지막 상태 안내 + 소리 입력 여부)
    private String lastStatus = "🔄 준비 중...";
    private Boolean hasSound = null;

    // 하단 자막
    private View barView;
    private TextView tvBarKo, tvBarEn;
    private WindowManager.LayoutParams barLp;
    private boolean bottomEnabled = true;
    private final Runnable barHideRunnable = this::clearBar;

    // 숨김 탭
    private TextView tabView;
    private WindowManager.LayoutParams tabLp;

    private PanelState state = PanelState.CLOSED;
    private boolean expanded = false;
    private int unseen = 0;

    // 진행 중 문장
    private String liveEn, liveKo;

    // 설정
    private String langMode = "both";
    private int fontSize = 18;
    private int bgAlpha = 180;

    /** 서비스로 전달할 사용자 동작 */
    public interface Actions {
        /** ⏻ 두 번 탭 → 자막 종료 */
        void onQuit();
        /** 📷 화면 번역 */
        void onScreenTranslate();
        /** ⏸ 일시정지 / ▶ 재개 */
        void onTogglePause();
        /** 🗑 기록을 모두 지운 직후 */
        void onCleared();
        /** 🔁 자동 화면 번역 켜기/끄기 */
        void onToggleAutoScreen();
        /** 🩺 API 상태 줄을 눌렀을 때: Deepgram/Claude 즉시 점검 */
        void onApiCheck();
    }

    private final Actions actions;
    private TextView btnPause;
    /** 아이콘 버튼 줄 기본 위치 (설정) */
    private String buttonPos = "top_right";
    /** 아이콘 버튼 줄 불투명도 (0.2~1.0) */
    private float buttonAlpha = 1f;
    private View buttonRow;
    /** 📝 버튼 위 배지: 패널이 닫혀 있는 동안 새로 들어온 문장 수 */
    private TextView tvNoteBadge;
    private TextView btnAuto;

    // ⏻ 종료 (두 번 눌러야 종료 → 실수로 기록이 지워지는 것 방지)
    private TextView btnQuit;
    private boolean quitArmed = false;
    private final Runnable disarmQuitRunnable = this::disarmQuit;

    // 🗑 클리어 (두 번 눌러야 삭제)
    private TextView btnClear;
    private boolean clearArmed = false;
    private final Runnable disarmClearRunnable = this::disarmClear;

    private final Runnable hideStatusRunnable = () -> {
        if (tvStatus != null) tvStatus.setVisibility(View.GONE);
    };

    public NotePanelController(Context ctx, Handler mainHandler, Actions actions) {
        this.ctx = ctx;
        this.actions = actions;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        this.handler = mainHandler;
        this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        this.adapter = new NoteAdapter(entries, this::copyEntry);
        this.geoPrefs = ctx.getSharedPreferences("panel_geometry", Context.MODE_PRIVATE);
        customW = geoPrefs.getInt("w", 0);
        customH = geoPrefs.getInt("h", 0);
    }

    // ── 공개 API ──────────────────────────────────────────────────────────────

    /** 플로팅 버튼 표시. 오버레이 권한이 없으면 false */
    public boolean show() {
        if (buttonRoot != null) return true;
        try {
            buttonRoot = LayoutInflater.from(ctx).inflate(R.layout.overlay_note_button, null);
            tvStatus = buttonRoot.findViewById(R.id.tvNoteStatus);
            View btn = buttonRoot.findViewById(R.id.btnNote);

            buttonLp = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT);
            buttonRoot.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            if (geoPrefs.contains("btn_x")) { // 사용자가 끌어서 옮겨 둔 위치가 우선
                buttonLp.x = geoPrefs.getInt("btn_x", 0);
                buttonLp.y = geoPrefs.getInt("btn_y", dp(40));
            } else { // 설정의 '아이콘 버튼 위치' (기본: 오른쪽 위)
                placeButtonsAtCorner(buttonRoot.getMeasuredWidth(), buttonRoot.getMeasuredHeight());
            }
            clampMeasured(buttonRoot, buttonLp);

            btn.setOnTouchListener(new DragListener(buttonRoot, buttonLp, this::togglePanel, false));
            tvNoteBadge = buttonRoot.findViewById(R.id.tvNoteBadge);
            buttonRow = buttonRoot.findViewById(R.id.buttonRow);
            buttonRow.setAlpha(buttonAlpha);
            btnPause = buttonRoot.findViewById(R.id.btnPause);
            btnPause.setOnTouchListener(
                new DragListener(buttonRoot, buttonLp, actions::onTogglePause, false));
            btnAuto = buttonRoot.findViewById(R.id.btnAuto);
            btnAuto.setOnTouchListener(
                new DragListener(buttonRoot, buttonLp, actions::onToggleAutoScreen, false));
            buttonRoot.findViewById(R.id.btnScreen).setOnTouchListener(
                new DragListener(buttonRoot, buttonLp, actions::onScreenTranslate, false));
            wm.addView(buttonRoot, buttonLp);
            // 버튼 줄 크기가 바뀌면(상태 라벨 표시 등) 화면 밖으로 밀리지 않게 다시 맞춤
            buttonRoot.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (r - l == or - ol) return;
                v.post(() -> {
                    int before = buttonLp.x;
                    clamp(buttonRoot, buttonLp);
                    if (buttonLp.x != before) safeUpdate(buttonRoot, buttonLp);
                });
            });
            ensureBar();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "플로팅 버튼 생성 실패", e);
            buttonRoot = null;
            return false;
        }
    }

    /** 상태 안내 (버튼 아래 작은 라벨). 오류(❌)가 아니면 잠시 후 자동으로 숨김 */
    public void setStatus(String msg) {
        int nl = msg.indexOf('\n');
        lastStatus = nl > 0 ? msg.substring(0, nl) : msg;
        updatePanelStatus();
        if (tvStatus == null) return;
        tvStatus.setText(msg);
        tvStatus.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideStatusRunnable);
        if (!msg.startsWith("❌")) handler.postDelayed(hideStatusRunnable, STATUS_HIDE_MS);
    }

    /** API 상태 갱신 (null 이면 그 항목은 그대로) */
    public void setApiStatus(String stt, String llm) {
        if (stt != null) sttApi = stt;
        if (llm != null) llmApi = llm;
        updateApiStatusView();
    }

    private void updateApiStatusView() {
        if (tvApiStatus == null) return;
        tvApiStatus.setText("🎙 " + sttApi + "\n✨ " + llmApi + "  · 🩺 눌러서 점검");
    }

    /** 소리 입력 여부 (캡처 스레드에서 약 1초마다 전달) */
    public void setAudioLevel(boolean sound) {
        if (hasSound != null && hasSound == sound) return;
        hasSound = sound;
        updatePanelStatus();
    }

    /**
     * 설정의 '아이콘 버튼 위치' (top_left / top_right / bottom_left / bottom_right).
     * reset=true(설정에서 위치를 새로 고름)면 손으로 옮겨 둔 위치를 지우고 그 모서리로 이동.
     */
    public void setButtonPosition(String pos, boolean reset) {
        if (pos != null) buttonPos = pos;
        if (reset) geoPrefs.edit().remove("btn_x").remove("btn_y").apply();
        if (buttonRoot == null || geoPrefs.contains("btn_x")) return;
        int w = buttonRoot.getWidth() > 0 ? buttonRoot.getWidth() : buttonRoot.getMeasuredWidth();
        int h = buttonRoot.getHeight() > 0 ? buttonRoot.getHeight() : buttonRoot.getMeasuredHeight();
        placeButtonsAtCorner(w, h);
        clampMeasured(buttonRoot, buttonLp);
        safeUpdate(buttonRoot, buttonLp);
    }

    /** 고른 모서리에 버튼 줄 배치 (위는 상태 표시줄 아래, 아래는 영상 앱 하단 메뉴를 피해 띄움) */
    private void placeButtonsAtCorner(int w, int h) {
        boolean left = buttonPos.endsWith("left");
        boolean bottom = buttonPos.startsWith("bottom");
        buttonLp.x = left ? dp(8) : Math.max(0, screenW() - w - dp(8));
        buttonLp.y = bottom ? Math.max(0, screenH() - h - dp(140)) : dp(40);
    }

    /** 설정의 '아이콘 버튼 불투명도' (20~100%) — 버튼 줄에만 적용, 상태 라벨은 그대로 */
    public void setButtonAlpha(int percent) {
        buttonAlpha = Math.max(20, Math.min(100, percent)) / 100f;
        if (buttonRow != null) buttonRow.setAlpha(buttonAlpha);
    }

    public void applySettings(int fontSize, int bgAlpha, String langMode, boolean bottomSubtitle) {
        this.fontSize = fontSize;
        this.bgAlpha = Math.max(0, Math.min(255, bgAlpha));
        this.langMode = langMode == null ? "both" : langMode;
        adapter.setDisplay(this.langMode, enTextSize(), koTextSize());
        adapter.notifyDataSetChanged();
        stylePanel();
        refreshLive();

        bottomEnabled = bottomSubtitle;
        if (buttonRoot != null) {
            if (bottomEnabled) ensureBar();
            else removeBar();
        }
        styleBar();
        if ("ko".equals(this.langMode) && tvBarEn != null) tvBarEn.setVisibility(View.GONE);
        if ("en".equals(this.langMode) && tvBarKo != null) tvBarKo.setVisibility(View.GONE);
    }

    public List<NoteEntry> entries() {
        return entries;
    }

    /** 확정 문장 추가 (음성) */
    public NoteEntry addEntry(String en) {
        return addEntry(en, false);
    }

    /** 확정 문장 추가. fromScreen=true 면 화면 글자 번역(📷) 문장 */
    public NoteEntry addEntry(String en, boolean fromScreen) {
        boolean atBottom = isAtBottom();
        NoteEntry e = new NoteEntry(en, fromScreen);
        entries.add(e);
        adapter.notifyItemInserted(entries.size() - 1);
        if (entries.size() > MAX_ENTRIES) {
            entries.remove(0);
            adapter.notifyItemRemoved(0);
        }
        updateCounts();
        if (state == PanelState.OPEN) {
            if (atBottom) scrollToBottom();
        } else {
            unseen++;
            updateTab();
        }
        if (!fromScreen) showBarEn(en);
        return e;
    }

    /** 문장의 번역 상태가 바뀌었을 때 */
    public void onEntryUpdated(NoteEntry e) {
        int idx = indexOf(e);
        if (idx < 0) return;
        boolean atBottom = isAtBottom();
        adapter.notifyItemChanged(idx);
        if (idx == entries.size() - 1 && e.ko != null) showBarKo(e.ko);
        if (state == PanelState.OPEN && atBottom && idx == entries.size() - 1) scrollToBottom();
    }

    /** 진행 중 문장(영어) 갱신 */
    public void setLive(String en) {
        liveEn = en;
        refreshLive();
        showBarEn(en);
    }

    /** 진행 중 문장의 번역 갱신 */
    public void setLiveKo(String ko) {
        if (liveEn == null || liveEn.isEmpty()) return;
        liveKo = ko;
        refreshLive();
        showBarKo(ko);
    }

    public void clearLive() {
        liveEn = null;
        liveKo = null;
        refreshLive();
    }

    /** 일시정지 상태 표시 (⏸ ↔ ▶) */
    public void setPaused(boolean paused) {
        if (btnPause != null) {
            // 폭이 바뀌면 버튼 줄이 화면 밖으로 밀리므로 아이콘만 바꿈 (색으로 상태 구분)
            btnPause.setText(paused ? "▶" : "⏸");
            btnPause.setContentDescription(paused ? "재개" : "일시정지");
            btnPause.setBackgroundResource(paused ? R.drawable.bg_note_button_paused : R.drawable.bg_note_button);
        }
        hasSound = null; // 멈춘 동안에는 소리 표시 없음
        updatePanelStatus();
        if (paused) clearBar();
    }

    /** 🔁 자동 화면 번역 상태 표시 */
    public void setAutoScreen(boolean on) {
        if (btnAuto == null) return;
        btnAuto.setText("🔁"); // 글자 없이 아이콘만, 상태는 색으로 구분
        btnAuto.setContentDescription(on ? "자동 화면 번역 끄기" : "자동 화면 번역 켜기");
        btnAuto.setBackgroundResource(on ? R.drawable.bg_note_button_auto : R.drawable.bg_note_button);
    }

    /** 우리 오버레이(버튼·패널·탭·하단 자막)가 차지한 화면 영역 — 자동 화면 번역에서 이 안의 글자는 무시 */
    public List<android.graphics.Rect> getOverlayScreenRects() {
        List<android.graphics.Rect> rects = new ArrayList<>();
        for (View v : new View[] {buttonRoot, panelRoot, tabView, barView}) {
            if (v == null || !v.isAttachedToWindow() || v.getVisibility() != View.VISIBLE) continue;
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            rects.add(new android.graphics.Rect(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight()));
        }
        return rects;
    }

    /** 패널이 닫혀 있거나 접혀 있으면 연다 */
    public void showPanel() {
        if (state != PanelState.OPEN) openPanel();
        else scrollToBottom();
    }

    /** 화면 캡처 순간에 오버레이가 찍히지 않도록 잠깐 숨김/복원 */
    public void setCaptureHidden(boolean hidden) {
        int v = hidden ? View.INVISIBLE : View.VISIBLE;
        if (buttonRoot != null) buttonRoot.setVisibility(v);
        if (panelRoot != null) panelRoot.setVisibility(v);
        if (tabView != null) tabView.setVisibility(v);
        if (barView != null) {
            if (hidden) barView.setVisibility(View.INVISIBLE);
            else updateBarVisibility();
        }
    }

    /** 화면 회전 등 크기 변경 시 창 위치/크기 재조정 */
    public void onConfigurationChanged() {
        if (state == PanelState.OPEN && panelRoot != null) {
            applyPanelSize();
            clamp(panelRoot, panelLp);
            safeUpdate(panelRoot, panelLp);
        }
        if (state == PanelState.HIDDEN && tabView != null) {
            placeTab();
            safeUpdate(tabView, tabLp);
        }
        if (buttonRoot != null) {
            clamp(buttonRoot, buttonLp);
            safeUpdate(buttonRoot, buttonLp);
        }
    }

    public void destroy() {
        handler.removeCallbacks(hideStatusRunnable);
        handler.removeCallbacks(barHideRunnable);
        handler.removeCallbacks(disarmQuitRunnable);
        handler.removeCallbacks(disarmClearRunnable);
        removeBar();
        safeRemove(panelRoot);
        safeRemove(tabView);
        safeRemove(buttonRoot);
        panelRoot = null;
        tabView = null;
        buttonRoot = null;
        tvStatus = null;
        state = PanelState.CLOSED;
        entries.clear();
    }

    // ── 패널 열기/닫기/숨기기/확장 ────────────────────────────────────────────

    private void togglePanel() {
        if (state == PanelState.OPEN) closePanel();
        else openPanel();
    }

    private void openPanel() {
        if (panelRoot == null && !inflatePanel()) return;
        if (state == PanelState.OPEN) return;
        if (state == PanelState.HIDDEN) {
            safeRemove(tabView);
        }

        applyPanelSize();
        if (!panelPositioned) {
            if (!expanded && geoPrefs.contains("x")) { // 지난번 위치 복원
                panelLp.x = geoPrefs.getInt("x", 0);
                panelLp.y = geoPrefs.getInt("y", 0);
            } else {
                placePanelDefault();
            }
            panelPositioned = true;
        }
        clamp(panelRoot, panelLp);
        try {
            wm.addView(panelRoot, panelLp);
        } catch (Exception e) {
            Log.e(TAG, "패널 표시 실패", e);
            state = PanelState.CLOSED;
            return;
        }
        state = PanelState.OPEN;
        updateBarVisibility();
        unseen = 0;
        updateTab();
        refreshLive();
        updateCounts();
        scrollToBottom();
    }

    /** ✕ : 패널만 닫음 (기록은 유지, 버튼으로 다시 열면 이어서 보임) */
    private void closePanel() {
        if (state == PanelState.OPEN) safeRemove(panelRoot);
        if (state == PanelState.HIDDEN) safeRemove(tabView);
        state = PanelState.CLOSED;
        updateBarVisibility();
        unseen = 0; // 닫은 뒤 새로 들어오는 문장 수를 📝 배지에 표시
        updateTab();
    }

    /** 예전 '숨기기(가장자리 탭)'는 없앰 → 닫기와 같음. 다시 열기는 📝 버튼, 새 문장 수는 📝 배지로 표시 */
    private void hidePanel() {
        closePanel();
    }

    private void toggleExpand() {
        if (panelRoot == null) return;
        expanded = !expanded;
        applyPanelSize();
        if (expanded) {
            panelLp.x = (screenW() - panelLp.width) / 2;
            panelLp.y = (screenH() - panelLp.height) / 2;
        } else if (geoPrefs.contains("x")) {
            panelLp.x = geoPrefs.getInt("x", 0); // 확대 전 위치로 복귀
            panelLp.y = geoPrefs.getInt("y", 0);
        } else {
            placePanelDefault();
        }
        clamp(panelRoot, panelLp);
        btnExpand.setText(expanded ? "⤡" : "⤢");
        if (state == PanelState.OPEN) safeUpdate(panelRoot, panelLp);
    }

    private void applyPanelSize() {
        int w = screenW(), h = screenH();
        if (expanded) {
            panelLp.width = w - dp(16);
            panelLp.height = (int) (h * 0.85f);
        } else if (customW > 0 && customH > 0) {
            panelLp.width = clampInt(customW, minPanelW(), w);
            panelLp.height = clampInt(customH, minPanelH(), h);
        } else {
            panelLp.width = Math.min(w - dp(16), Math.max((int) (w * 0.45f), dp(300)));
            panelLp.height = (int) (h * 0.6f);
        }
    }

    private int minPanelW() { return dp(180); }
    private int minPanelH() { return dp(150); }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(v, Math.max(min, max)));
    }

    /** 패널 위치/크기 저장 (확대 상태의 크기는 저장하지 않음) */
    private void saveGeometry() {
        if (panelLp == null || expanded) return;
        geoPrefs.edit()
            .putInt("x", panelLp.x).putInt("y", panelLp.y)
            .putInt("w", customW).putInt("h", customH)
            .apply();
    }

    /** ◢ 손잡이: 끌어서 패널 크기 변경 */
    private final class ResizeListener implements View.OnTouchListener {
        private float downX, downY;
        private int startW, startH;

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    startW = panelLp.width;
                    startH = panelLp.height;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int w = startW + (int) (ev.getRawX() - downX);
                    int h = startH + (int) (ev.getRawY() - downY);
                    // 화면 밖으로 넘어가지 않게 현재 위치 기준으로 제한
                    panelLp.width = clampInt(w, minPanelW(), screenW() - panelLp.x);
                    panelLp.height = clampInt(h, minPanelH(), screenH() - panelLp.y);
                    safeUpdate(panelRoot, panelLp);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    customW = panelLp.width;
                    customH = panelLp.height;
                    if (expanded) { // 크게 보기 중에 조절하면 그 크기를 새 기본 크기로
                        expanded = false;
                        btnExpand.setText("⤢");
                    }
                    saveGeometry();
                    return true;
                default:
                    return true;
            }
        }
    }

    /** 기본 위치: 화면 우측 */
    private void placePanelDefault() {
        panelLp.x = screenW() - panelLp.width - dp(20); // 가장자리 제스처 영역을 피해 약간 안쪽
        panelLp.y = (int) (screenH() * 0.12f);
    }

    private void placeTab() {
        tabView.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        tabLp.x = screenW() - tabView.getMeasuredWidth();
        clamp(tabView, tabLp);
    }

    @SuppressLint("ClickableViewAccessibility")
    private boolean inflatePanel() {
        try {
            panelRoot = LayoutInflater.from(ctx).inflate(R.layout.overlay_note_panel, null);
        } catch (Exception e) {
            Log.e(TAG, "패널 생성 실패", e);
            return false;
        }
        tvTitle = panelRoot.findViewById(R.id.tvPanelTitle);
        tvEmpty = panelRoot.findViewById(R.id.tvEmpty);
        tvLiveEn = panelRoot.findViewById(R.id.tvLiveEn);
        tvLiveKo = panelRoot.findViewById(R.id.tvLiveKo);
        liveContainer = panelRoot.findViewById(R.id.liveContainer);
        btnExpand = panelRoot.findViewById(R.id.btnExpand);
        tvPanelStatus = panelRoot.findViewById(R.id.tvPanelStatus);
        tvApiStatus = panelRoot.findViewById(R.id.tvApiStatus);
        tvApiStatus.setOnClickListener(v -> actions.onApiCheck());
        updateApiStatusView();
        rv = panelRoot.findViewById(R.id.rvNotes);

        LinearLayoutManager lm = new LinearLayoutManager(ctx);
        lm.setStackFromEnd(true); // 문장이 적을 때도 아래(최신)부터 채움
        rv.setLayoutManager(lm);
        rv.setItemAnimator(null); // 빠르게 쌓일 때 깜빡임 방지
        rv.setAdapter(adapter);

        panelLp = overlayParams(dp(300), dp(400));

        tvTitle.setOnTouchListener(new DragListener(panelRoot, panelLp, null, false));
        panelRoot.findViewById(R.id.resizeHandle).setOnTouchListener(new ResizeListener());
        panelRoot.findViewById(R.id.btnRefresh).setOnClickListener(v -> actions.onScreenTranslate());
        panelRoot.findViewById(R.id.btnCopyAll).setOnClickListener(v -> copyAll());
        // 상태 줄도 잡고 끌어서 패널 이동 가능
        tvPanelStatus.setOnTouchListener(new DragListener(panelRoot, panelLp, null, false));
        panelRoot.findViewById(R.id.btnShare).setOnClickListener(v -> shareAll());
        btnExpand.setOnClickListener(v -> toggleExpand());
        panelRoot.findViewById(R.id.btnClose).setOnClickListener(v -> closePanel());
        btnClear = panelRoot.findViewById(R.id.btnClear);
        btnClear.setOnClickListener(v -> onClearTapped());
        btnQuit = panelRoot.findViewById(R.id.btnQuit);
        btnQuit.setOnClickListener(v -> onQuitTapped());

        stylePanel();
        updateCounts();
        updatePanelStatus();
        return true;
    }

    // ── 하단 자막 ────────────────────────────────────────────────────────────

    private void ensureBar() {
        if (!bottomEnabled || barView != null) return;
        try {
            barView = LayoutInflater.from(ctx).inflate(R.layout.overlay_subtitle_bar, null);
            tvBarKo = barView.findViewById(R.id.tvBarKo);
            tvBarEn = barView.findViewById(R.id.tvBarEn);
            barLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
            barLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            barLp.y = dp(40);
            // Android 12+: 불투명도 0.8 이하인 창만 터치가 아래 앱으로 통과됨 (영상 조작 가능)
            barLp.alpha = 0.8f;
            styleBar();
            wm.addView(barView, barLp);
            updateBarVisibility();
        } catch (Exception e) {
            Log.e(TAG, "하단 자막 생성 실패", e);
            barView = null;
        }
    }

    private void removeBar() {
        handler.removeCallbacks(barHideRunnable);
        safeRemove(barView);
        barView = null;
        tvBarKo = null;
        tvBarEn = null;
    }

    private void styleBar() {
        if (barView == null) return;
        tvBarKo.setTextSize(fontSize);
        tvBarEn.setTextSize(Math.max(12, fontSize - 3));
        tvBarKo.setBackgroundColor(Color.argb(bgAlpha, 0, 0, 0));
        tvBarEn.setBackgroundColor(Color.argb(bgAlpha * 5 / 6, 0, 0, 0));
    }

    private void updateBarVisibility() {
        if (barView == null) return;
        barView.setVisibility(state == PanelState.OPEN ? View.GONE : View.VISIBLE);
    }

    private void showBarEn(String en) {
        if (barView == null || "ko".equals(langMode)) return;
        tvBarEn.setText(en);
        tvBarEn.setVisibility(View.VISIBLE);
        scheduleBarHide();
    }

    private void showBarKo(String ko) {
        if (barView == null || "en".equals(langMode)) return;
        tvBarKo.setText(ko);
        tvBarKo.setVisibility(View.VISIBLE);
        scheduleBarHide();
    }

    private void scheduleBarHide() {
        handler.removeCallbacks(barHideRunnable);
        handler.postDelayed(barHideRunnable, BAR_HIDE_MS);
    }

    private void clearBar() {
        if (barView == null) return;
        tvBarKo.setVisibility(View.GONE);
        tvBarEn.setVisibility(View.GONE);
    }

    // ── 종료 ────────────────────────────────────────────────────────────────

    private void onQuitTapped() {
        if (quitArmed) {
            handler.removeCallbacks(disarmQuitRunnable);
            actions.onQuit();
            return;
        }
        quitArmed = true;
        btnQuit.setText("종료?");
        btnQuit.setTextSize(12);
        btnQuit.getLayoutParams().width = dp(52);
        btnQuit.requestLayout();
        toast("한 번 더 누르면 자막이 종료됩니다 (기록 삭제)");
        handler.postDelayed(disarmQuitRunnable, 3000);
    }

    private void disarmQuit() {
        quitArmed = false;
        if (btnQuit == null) return;
        btnQuit.setText("⏹");
        btnQuit.setTextSize(16);
        btnQuit.getLayoutParams().width = dp(34);
        btnQuit.requestLayout();
    }

    // ── 클리어 ──────────────────────────────────────────────────────────────

    private void onClearTapped() {
        if (entries.isEmpty()) {
            toast("지울 기록이 없습니다");
            return;
        }
        if (clearArmed) {
            handler.removeCallbacks(disarmClearRunnable);
            disarmClear();
            clearEntries();
            return;
        }
        clearArmed = true;
        btnClear.setText("삭제?");
        btnClear.setTextSize(12);
        btnClear.getLayoutParams().width = dp(46);
        btnClear.requestLayout();
        toast("한 번 더 누르면 기록이 모두 지워집니다");
        handler.postDelayed(disarmClearRunnable, 3000);
    }

    private void disarmClear() {
        clearArmed = false;
        if (btnClear == null) return;
        btnClear.setText("🗑");
        btnClear.setTextSize(16);
        btnClear.getLayoutParams().width = dp(34);
        btnClear.requestLayout();
    }

    /** 노트 기록 전체 삭제 (자막 실행/일시정지 상태는 그대로) */
    private void clearEntries() {
        int n = entries.size();
        entries.clear();
        adapter.notifyDataSetChanged();
        unseen = 0;
        updateTab();
        updateCounts();
        clearBar();
        actions.onCleared();
        toast(n + "문장을 지웠습니다");
    }

    // ── 복사 / 공유 ──────────────────────────────────────────────────────────

    private void copyEntry(NoteEntry e) {
        copyText(e.toText(langMode), "문장이 복사되었습니다");
    }

    private void copyAll() {
        if (entries.isEmpty()) {
            toast("복사할 문장이 없습니다");
            return;
        }
        copyText(NoteEntry.transcript(entries, langMode),
            "전체 " + entries.size() + "문장이 복사되었습니다");
    }

    private void copyText(String text, String doneMsg) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("자막 노트", text));
            // Android 13+ 는 시스템이 복사 확인 UI를 직접 보여줌
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(doneMsg);
        } catch (Exception ex) {
            Log.e(TAG, "복사 실패", ex);
            toast("복사에 실패했습니다");
        }
    }

    private void shareAll() {
        if (entries.isEmpty()) {
            toast("공유할 문장이 없습니다");
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "자막 노트")
            .putExtra(Intent.EXTRA_TEXT, NoteEntry.transcript(entries, langMode));
        Intent chooser = Intent.createChooser(send, "자막 노트 공유");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(chooser);
            hidePanel(); // 공유 화면을 가리지 않도록 패널을 접어둠
        } catch (Exception ex) {
            Log.e(TAG, "공유 실패", ex);
            toast("공유 화면을 열 수 없습니다");
        }
    }

    // ── 표시 갱신 ────────────────────────────────────────────────────────────

    private void stylePanel() {
        if (panelRoot == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.argb(bgAlpha, 14, 14, 22));
        bg.setStroke(dp(1), Color.argb(Math.min(255, bgAlpha / 2 + 40), 124, 106, 255));
        panelRoot.setBackground(bg);
        panelRoot.setClipToOutline(true);
        tvLiveEn.setTextSize(enTextSize() - 1);
        tvLiveKo.setTextSize(koTextSize() - 1);
    }

    private void refreshLive() {
        if (liveContainer == null) return;
        boolean hasEn = liveEn != null && !liveEn.isEmpty();
        boolean hasKo = liveKo != null && !liveKo.isEmpty();
        if (!hasEn) {
            liveContainer.setVisibility(View.GONE);
            return;
        }
        liveContainer.setVisibility(View.VISIBLE);
        boolean showEn = !"ko".equals(langMode) || !hasKo;
        tvLiveEn.setVisibility(showEn ? View.VISIBLE : View.GONE);
        tvLiveEn.setText(liveEn);
        boolean showKo = !"en".equals(langMode) && hasKo;
        tvLiveKo.setVisibility(showKo ? View.VISIBLE : View.GONE);
        if (showKo) tvLiveKo.setText(liveKo);
    }

    private void updatePanelStatus() {
        if (tvPanelStatus == null) return;
        String level = hasSound == null ? "" : (hasSound ? "🔊 소리 감지됨 · " : "🔇 소리 없음 · ");
        tvPanelStatus.setText(level + lastStatus);
    }

    private void updateCounts() {
        if (tvTitle != null) {
            // 헤더 버튼이 많아 제목은 짧게: 문장 수만 표시
            tvTitle.setText(entries.isEmpty() ? "📝" : "📝 " + entries.size());
        }
        if (tvEmpty != null) tvEmpty.setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /** 📝 버튼 배지 갱신 (패널이 열려 있거나 새 문장이 없으면 숨김) */
    private void updateTab() {
        if (tvNoteBadge == null) return;
        boolean show = unseen > 0 && state != PanelState.OPEN;
        tvNoteBadge.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) tvNoteBadge.setText(unseen > 99 ? "99+" : String.valueOf(unseen));
    }

    private boolean isAtBottom() {
        return rv == null || !rv.canScrollVertically(1);
    }

    private void scrollToBottom() {
        if (rv != null && !entries.isEmpty()) rv.scrollToPosition(entries.size() - 1);
    }

    private int indexOf(NoteEntry e) {
        // 최신 문장일수록 업데이트가 잦으므로 뒤에서부터 탐색
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i).id == e.id) return i;
        }
        return -1;
    }

    private float enTextSize() { return Math.max(11, fontSize - 4); }
    private float koTextSize() { return Math.max(12, fontSize - 2); }

    // ── 창 관리 유틸 ─────────────────────────────────────────────────────────

    private static WindowManager.LayoutParams overlayParams(int w, int h) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        return lp;
    }

    private void clamp(View v, WindowManager.LayoutParams lp) {
        int vw = lp.width > 0 ? lp.width : v.getWidth();
        int vh = lp.height > 0 ? lp.height : v.getHeight();
        lp.x = Math.max(0, Math.min(lp.x, Math.max(0, screenW() - vw)));
        lp.y = Math.max(0, Math.min(lp.y, Math.max(0, screenH() - vh)));
    }

    /** 아직 화면에 붙기 전(width 0) 창을 측정 크기로 화면 안에 맞춤 */
    private void clampMeasured(View v, WindowManager.LayoutParams lp) {
        lp.x = Math.max(0, Math.min(lp.x, Math.max(0, screenW() - v.getMeasuredWidth())));
        lp.y = Math.max(0, Math.min(lp.y, Math.max(0, screenH() - v.getMeasuredHeight())));
    }

    private void safeUpdate(View v, WindowManager.LayoutParams lp) {
        if (v == null || !v.isAttachedToWindow()) return;
        try { wm.updateViewLayout(v, lp); } catch (Exception ignored) {}
    }

    private void safeRemove(View v) {
        if (v == null || !v.isAttachedToWindow()) return;
        try { wm.removeView(v); } catch (Exception ignored) {}
    }

    private DisplayMetrics metrics() {
        return ctx.getResources().getDisplayMetrics();
    }

    private int screenW() { return metrics().widthPixels; }
    private int screenH() { return metrics().heightPixels; }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, metrics());
    }

    private void toast(String msg) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
    }

    /** 드래그로 창 이동, 움직이지 않고 떼면 클릭으로 처리 */
    private final class DragListener implements View.OnTouchListener {
        private final View root;
        private final WindowManager.LayoutParams lp;
        private final Runnable onClick;
        private final boolean lockX;
        private float downX, downY;
        private int startX, startY;
        private boolean dragging;

        DragListener(View root, WindowManager.LayoutParams lp, Runnable onClick, boolean lockX) {
            this.root = root;
            this.lp = lp;
            this.onClick = onClick;
            this.lockX = lockX;
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - downX;
                    float dy = ev.getRawY() - downY;
                    if (!dragging && Math.hypot(dx, dy) > touchSlop) dragging = true;
                    if (dragging) {
                        if (!lockX) lp.x = startX + (int) dx;
                        lp.y = startY + (int) dy;
                        clamp(root, lp);
                        safeUpdate(root, lp);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!dragging && onClick != null) onClick.run();
                    if (dragging && root == panelRoot) saveGeometry(); // 패널 위치 기억
                    if (dragging && root == buttonRoot) {               // 버튼 줄 위치 기억
                        geoPrefs.edit().putInt("btn_x", lp.x).putInt("btn_y", lp.y).apply();
                    }
                    return true;
                default:
                    return true;
            }
        }
    }
}
