package com.earlln.overlay.service;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.RequiresApi;
import androidx.core.app.NotificationCompat;

import com.earlln.overlay.R;
import com.earlln.overlay.note.NoteEntry;
import com.earlln.overlay.note.NotePanelController;
import com.earlln.overlay.ui.MainActivity;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * 오디오 캡처 → Vosk STT → MLKit 번역 → '📝 자막 노트' 오버레이 패널.
 *
 * 스레드 구조
 *  - main      : UI, 번역(TranslationEngine), 설정 수신
 *  - control   : 모델 다운로드/로드, 캡처 시작/중지/재시작 (단일 스레드 → 생명주기 작업이 서로 겹치지 않음)
 *  - capture   : AudioRecord.read + Recognizer (recLock 으로 close 와 상호 배제 → 네이티브 크래시 방지)
 */
public class SubtitleOverlayService extends Service {

    public static final String ACTION_UPDATE_SETTINGS = "com.earlln.overlay.UPDATE_SETTINGS";
    /** 알림의 '종료' 버튼 */
    public static final String ACTION_STOP = "com.earlln.overlay.STOP";
    /** 알림의 '일시정지/재개' 버튼 */
    public static final String ACTION_TOGGLE_PAUSE = "com.earlln.overlay.TOGGLE_PAUSE";
    /** 화면 공유 재허용 창에서 사용자가 거부/취소함 */
    public static final String ACTION_PROJECTION_DENIED = "com.earlln.overlay.PROJECTION_DENIED";
    public static final String EXTRA_PROJECTION_RESULT_CODE = "projectionResultCode";
    public static final String EXTRA_PROJECTION_DATA = "projectionData";

    public static volatile boolean isRunning = false;

    private static final String TAG = "EarllnOverlay";
    private static final String CHANNEL_ID = "subtitle_overlay_channel";
    private static final int NOTIFICATION_ID = 1;
    private static final int SAMPLE_RATE = 16000;

    /** 쉬지 않고 말할 때 문장을 강제로 끊는 기준 (긴 입력은 번역 품질과 표시가 모두 나빠짐) */
    private static final long MAX_SEGMENT_MS = 12_000;
    private static final int MAX_SEGMENT_WORDS = 35;

    /** 영상이 재생 중인데 내부 오디오가 이 시간 동안 완전 무음이면 캡처가 막힌 것으로 판단 → 마이크 전환 */
    private static final long BLOCKED_DETECT_MS = 4_000;
    /** 이 시간 동안 들어오는 소리가 없고 재생 중인 미디어도 없으면 '영상 앱 음소거 해제' 안내 */
    private static final long NO_AUDIO_HINT_MS = 8_000;
    /** 이 값 이상의 진폭이 있으면 '소리 있음' (16bit 기준, 약 -40dBFS) */
    private static final int SOUND_PEAK_THRESHOLD = 300;

    /** 오디오 장치 오류 시 자동 복구 제한 */
    private static final int MAX_AUTO_RESTARTS = 5;
    private static final long AUTO_RESTART_WINDOW_MS = 60_000;

    private static final int EN_PARTIAL_MAX_CHARS = 160;

    // ── UI (main) ──
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private NotePanelController notePanel;

    // ── 설정 ──
    private int fontSize = 18;
    private int bgAlpha = 180;
    private int buttonAlpha = 100; // 아이콘 버튼 불투명도 (%)
    /** 아이콘 버튼 위치 (설정). null 이면 아직 받지 않음 */
    private String buttonPos = null;
    /** 설정에서 위치를 새로 골랐음 → 손으로 옮긴 위치를 지우고 그 모서리로 이동 */
    private boolean buttonPosChanged = false;
    private volatile String langMode = "both";
    private volatile String audioSource = "internal";
    private volatile String sttModelKey = "small";
    /** 음성 인식 엔진: "online"(Deepgram) | "offline"(Vosk) */
    private volatile String sttEngine = "online";
    /** 온라인 인식이 실패해 이번 실행 동안 Vosk 로 대체 중 (엔진/키를 다시 설정하면 해제) */
    private volatile boolean onlineFailed = false;
    private int onlineRetries = 0;
    private volatile DeepgramStreamer streamer;
    /** 소리가 끊긴 뒤에도 이 시간 동안은 계속 보내 문장 끝을 인식시킴 */
    private static final long ONLINE_TRAIL_MS = 1500;
    private volatile boolean bottomSubtitle = true;

    // ── 생명주기 / 스레드 ──
    private volatile boolean destroyed = false;
    /** 일시정지: 오버레이는 유지하고 녹음/인식/번역만 멈춤 */
    private volatile boolean paused = false;
    private boolean pipelineStarted = false;
    private final ExecutorService control = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EarllnOverlayControl");
        t.setDaemon(true);
        return t;
    });

    // ── 오디오 캡처 (control 스레드에서만 변경) ──
    private volatile AudioRecord audioRecord;
    private Thread captureThread;
    private volatile boolean captureRunning = false;
    private volatile int captureSession = 0;
    private int autoRestartCount = 0;
    private long autoRestartWindowStart = 0;

    // ── MediaProjection ──
    private volatile MediaProjection mediaProjection;
    /** 재생 앱이 내부 오디오 캡처를 막은 것으로 판단됨 → 마이크 사용 (소스 변경/새 권한 시 초기화) */
    private volatile boolean internalBlocked = false;
    private AudioManager audioManager;
    /** 화면 공유 재허용 창을 띄운 상태 (중복으로 띄우지 않기 위함) */
    private boolean awaitingProjection = false;
    /** 재허용되면 바로 화면 번역을 이어서 실행 */
    private boolean screenTranslateAfterGrant = false;
    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            Log.w(TAG, "MediaProjection 종료됨 (화면 잠금/사용자 중지 등)");
            mediaProjection = null;
            screenCapturer.setProjection(null);
            if (!"mic".equals(audioSource)) {
                runOnControl(() -> restartCapture(captureSession));
            }
            setStatus("⚠️ 화면 공유가 끝났습니다 · 📷 를 누르면 다시 허용할 수 있습니다\n"
                + "(그동안 음성은 마이크로 인식 · 볼륨을 켜 두세요)");
        }
    };

    // ── Vosk (control 스레드에서 생성/해제, capture 스레드에서 사용) ──
    private final Object recLock = new Object();
    private Model voskModel;
    private VoskModelManager.ModelSpec loadedSpec;
    private Recognizer recognizer;

    // ── 화면 글자 번역 (main) ──
    private ScreenTextCapturer screenCapturer;
    /** 이미 노트에 추가한 화면 문장 (같은 화면을 다시 눌러도 중복 추가 안 함) */
    private final java.util.LinkedHashSet<String> screenSeen = new java.util.LinkedHashSet<>();
    private static final int MAX_SCREEN_SEEN = 300;
    /** 최근 추가한 화면 문장 키 (부분 문장 중복 판단용) */
    private final java.util.ArrayDeque<String> recentScreenKeys = new java.util.ArrayDeque<>();
    /** 🔁 자동 화면 번역 */
    private static final long AUTO_SCREEN_INTERVAL_MS = 3000;
    private boolean autoScreen = false;
    private boolean autoScreenAfterGrant = false;

    // ── 번역 (main) ──
    private TranslationEngine translationEngine;
    /** ✨ AI 번역 (Claude) — 확정 문장의 기기 번역을 문맥 반영 번역으로 교체 */
    private LlmTranslator llmTranslator;
    /** 번역 엔진: "llm"(Claude) | "basic"(기기 번역만) */
    private volatile String translateEngine = "llm";
    /** AI 번역에 함께 보낼 직전 문장 수 */
    private static final int LLM_CONTEXT_LINES = 4;

    private final BroadcastReceiver settingsReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            applyIntentSettings(intent, true);
        }
    };

    // ── 생명주기 ──────────────────────────────────────────────────────────────

    @Override
    public void onCreate() {
        super.onCreate();
        isRunning = true;
        notePanel = new NotePanelController(this, mainHandler, new NotePanelController.Actions() {
            @Override public void onQuit() { stopSelf(); }
            @Override public void onScreenTranslate() { translateScreen(); }
            @Override public void onTogglePause() { togglePause(); }
            @Override public void onToggleAutoScreen() { toggleAutoScreen(); }
            @Override public void onApiCheck() { checkApis(); }
            @Override public void onCleared() {
                screenSeen.clear(); // 같은 화면을 다시 읽으면 다시 추가되도록
                recentScreenKeys.clear();
                setStatus("🗑 기록을 지웠습니다");
            }
        });
        screenCapturer = new ScreenTextCapturer(this, mainHandler);
        audioManager = getSystemService(AudioManager.class);
        createNotificationChannel();
        registerReceiver(settingsReceiver,
            new IntentFilter(ACTION_UPDATE_SETTINGS), Context.RECEIVER_NOT_EXPORTED);
        llmTranslator = new LlmTranslator(mainHandler, this::setStatus,
            state -> notePanel.setApiStatus(null, "Claude " + state));
        mainHandler.post(this::refreshLlmApiIdle);
        translationEngine = new TranslationEngine(mainHandler, new TranslationEngine.Listener() {
            @Override public void onPartialTranslated(String ko) {
                if (!destroyed && !"en".equals(langMode)) notePanel.setLiveKo(ko);
            }
            @Override public void onStatus(String msg) { setStatus(msg); }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf(); // 알림의 '종료' 버튼
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_PROJECTION_DENIED.equals(intent.getAction())) {
            awaitingProjection = false;
            screenTranslateAfterGrant = false;
            autoScreenAfterGrant = false;
            setStatus("⚠️ 화면 공유가 허용되지 않아 화면 번역을 할 수 없습니다");
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_TOGGLE_PAUSE.equals(intent.getAction())) {
            if (pipelineStarted) togglePause(); // 알림의 '일시정지/재개' 버튼
            return START_NOT_STICKY;
        }
        boolean hasProjectionData = intent != null && intent.hasExtra(EXTRA_PROJECTION_DATA);
        startForegroundSafely(hasProjectionData);

        if (intent == null) {
            // 시스템 재시작 등으로 정보 없이 호출된 경우: 계속 실행할 근거가 없으므로 종료
            stopSelf();
            return START_NOT_STICKY;
        }

        applyIntentSettings(intent, pipelineStarted);

        if (hasProjectionData) {
            MediaProjection newProjection = createProjection(intent);
            if (newProjection != null) {
                MediaProjection old = mediaProjection;
                mediaProjection = newProjection;
                internalBlocked = false;
                screenCapturer.setProjection(newProjection);
                if (old != null) {
                    try { old.unregisterCallback(projectionCallback); old.stop(); }
                    catch (Exception ignored) {}
                }
                if (pipelineStarted) runOnControl(() -> restartCapture(captureSession));
            }
            awaitingProjection = false;
            if (newProjection != null && autoScreenAfterGrant) {
                autoScreenAfterGrant = false;
                screenTranslateAfterGrant = false;
                mainHandler.postDelayed(this::startAutoScreen, 600);
            } else if (newProjection != null && screenTranslateAfterGrant) {
                screenTranslateAfterGrant = false;
                setStatus("✅ 화면 공유가 다시 허용되었습니다");
                // 허용 창이 완전히 사라진 뒤 캡처
                mainHandler.postDelayed(this::translateScreen, 600);
            }
        }

        if (!notePanel.show()) {
            // 오버레이 권한이 취소된 경우 등
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!pipelineStarted) {
            pipelineStarted = true;
            setStatus("🔄 준비 중...");
            runOnControl(this::initPipeline);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        isRunning = false;
        captureRunning = false;
        mainHandler.removeCallbacksAndMessages(null);

        // read() 블로킹을 즉시 풀기 위해 먼저 stop
        AudioRecord ar = audioRecord;
        if (ar != null) {
            try { ar.stop(); } catch (Exception ignored) {}
        }

        // 네이티브 자원 해제는 캡처 스레드 종료를 기다린 뒤 control 스레드에서 수행
        try {
            control.execute(() -> {
                stopCapture();
                releaseModel();
            });
        } catch (RejectedExecutionException ignored) {}
        control.shutdown();

        MediaProjection mp = mediaProjection;
        mediaProjection = null;
        if (mp != null) {
            try { mp.unregisterCallback(projectionCallback); mp.stop(); } catch (Exception ignored) {}
        }
        if (screenCapturer != null) screenCapturer.release();
        if (translationEngine != null) translationEngine.close();
        if (llmTranslator != null) llmTranslator.close();
        if (notePanel != null) notePanel.destroy(); // 기록도 함께 삭제됨
        try { unregisterReceiver(settingsReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (notePanel != null) notePanel.onConfigurationChanged();
    }

    /** 앱을 최근 앱에서 스와이프로 종료할 때 서비스도 함께 종료 */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        stopSelf();
    }

    private void startForegroundSafely(boolean withProjection) {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                if (withProjection) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                startForeground(NOTIFICATION_ID, n, type);
                return;
            } catch (SecurityException e) {
                // 화면 캡처 동의가 무효한 경우 등 → 마이크 타입만으로 재시도
                Log.w(TAG, "startForeground(mediaProjection) 실패 → 마이크 전용", e);
            }
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    /** 포그라운드 서비스(mediaProjection 타입) 시작 이후에 생성해야 SecurityException이 나지 않음 */
    private MediaProjection createProjection(Intent intent) {
        try {
            int resultCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent data = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent.class)
                : intent.getParcelableExtra(EXTRA_PROJECTION_DATA);
            if (resultCode != Activity.RESULT_OK || data == null) return null;

            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            MediaProjection mp = mpm.getMediaProjection(resultCode, data);
            if (mp != null) {
                mp.registerCallback(projectionCallback, mainHandler);
                Log.d(TAG, "MediaProjection 생성 성공");
            }
            return mp;
        } catch (Exception e) {
            Log.e(TAG, "MediaProjection 생성 실패 → 마이크 사용", e);
            return null;
        }
    }

    // ── 설정 ─────────────────────────────────────────────────────────────────

    private void applyIntentSettings(Intent intent, boolean reactToChanges) {
        fontSize = intent.getIntExtra("fontSize", fontSize);
        bgAlpha  = intent.getIntExtra("bgAlpha", bgAlpha);
        buttonAlpha = intent.getIntExtra("buttonAlpha", buttonAlpha);
        String newPos = intent.getStringExtra("buttonPos");
        if (newPos != null) {
            if (buttonPos != null && !newPos.equals(buttonPos)) buttonPosChanged = true;
            buttonPos = newPos;
        }

        String newLang = intent.getStringExtra("langMode");
        if (newLang != null && !newLang.equals(langMode)) {
            langMode = newLang;
            if ("en".equals(newLang)) translationEngine.resetPending();
            // "English 전용"일 때 쌓인 문장도 번역이 필요해지면 뒤늦게 번역
            else mainHandler.post(this::translateMissingEntries);
        }

        String newSource = intent.getStringExtra("audioSource");
        boolean sourceChanged = newSource != null && !newSource.equals(audioSource);
        if (newSource != null) audioSource = newSource;
        if (sourceChanged) internalBlocked = false; // 사용자가 다시 고르면 내부 오디오 재시도

        if (intent.hasExtra("bottomSubtitle")) {
            bottomSubtitle = intent.getBooleanExtra("bottomSubtitle", true);
        }

        String newEngine = intent.getStringExtra("sttEngine");
        boolean engineChanged = newEngine != null && !newEngine.equals(sttEngine);
        if (newEngine != null) sttEngine = newEngine;
        String newTransEngine = intent.getStringExtra("translateEngine");
        if (newTransEngine != null && !newTransEngine.equals(translateEngine)) {
            translateEngine = newTransEngine;
            mainHandler.post(this::refreshLlmApiIdle);
        }
        if (intent.getBooleanExtra("llmKeyChanged", false) && llmTranslator != null) {
            llmTranslator.reset(); // 새 키로 다시 시도
            mainHandler.post(this::refreshLlmApiIdle);
        }

        boolean keyChanged = intent.getBooleanExtra("sttKeyChanged", false);
        if (engineChanged || keyChanged) {
            onlineFailed = false; // 다시 시도
            onlineRetries = 0;
        }

        String newModel = intent.getStringExtra("sttModel");
        boolean modelChanged = newModel != null && !newModel.equals(sttModelKey);
        if (newModel != null) sttModelKey = newModel;

        if (reactToChanges) {
            // control 스레드에서 직렬 처리 → 모델 로딩 중 변경되어도 캡처가 중복 생성되지 않음
            if (engineChanged || keyChanged) {
                runOnControl(this::switchEngine);
            } else if (modelChanged) {
                runOnControl(this::reloadModelIfNeeded);
            } else if (sourceChanged) {
                runOnControl(() -> restartCapture(captureSession));
            }
        }
        applySettings();
    }

    private void runOnControl(Runnable r) {
        if (destroyed) return;
        try {
            control.execute(() -> {
                if (destroyed) return;
                try {
                    r.run();
                } catch (Exception e) {
                    Log.e(TAG, "control 작업 오류", e);
                    setStatus("❌ 오류: " + e.getMessage());
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    // ── 파이프라인 (control 스레드) ────────────────────────────────────────────

    private void initPipeline() {
        // 구버전이 남긴 임시 zip 정리
        //noinspection ResultOfMethodCallIgnored
        new File(getFilesDir(), "vosk-model.zip").delete();
        if (useOnline()) { // 온라인 엔진은 Vosk 모델 없이 바로 시작
            startCapture();
            return;
        }
        if (loadModel()) {
            startCapture();
            if ("online".equals(sttEngine) && deepgramKey().isEmpty()) {
                setStatus("ℹ️ 지금은 오프라인(Vosk)으로 인식합니다\n⚙️ 설정에서 Deepgram API 키를 넣으면 더 정확한 온라인 인식을 씁니다");
            }
        }
    }

    // ── 음성 인식 엔진 선택 ────────────────────────────────────────────────

    private String deepgramKey() {
        return getSharedPreferences("secrets", MODE_PRIVATE).getString("deepgram_key", "").trim();
    }

    private boolean useOnline() {
        return "online".equals(sttEngine) && !onlineFailed && !deepgramKey().isEmpty();
    }

    /** 엔진/키 변경 또는 온라인 실패 시: 현재 설정에 맞는 엔진으로 캡처 재시작 (control 스레드) */
    private void switchEngine() {
        stopCapture();
        if (!useOnline() && voskModel == null && !loadModel()) return;
        startCapture();
    }

    private DeepgramStreamer.Listener onlineListener(int session) {
        return new DeepgramStreamer.Listener() {
            @Override public void onConnected() {
                mainHandler.post(() -> {
                    onlineRetries = 0;
                    if (session == captureSession) setSttApi("Deepgram ✅ 연결됨");
                });
            }
            @Override public void onPartial(String text) {
                if (session == captureSession) mainHandler.post(() -> onPartialResult(text));
            }
            @Override public void onFinal(String text) {
                if (session == captureSession && !TextNormalizer.isNoise(text)) {
                    mainHandler.post(() -> onFinalResult(text));
                }
            }
            @Override public void onError(String message, boolean fatal) {
                mainHandler.post(() -> handleOnlineError(session, message, fatal));
            }
        };
    }

    /** 온라인 인식 오류: 일시적이면 재연결(최대 3회), 아니면 Vosk 로 전환 (main) */
    private void handleOnlineError(int session, String msg, boolean fatal) {
        if (destroyed || session != captureSession || !captureRunning) return;
        if (!fatal && ++onlineRetries <= 3) {
            setStatus("⚠️ 온라인 인식 연결 끊김 · 재연결 중 (" + onlineRetries + "/3)\n" + msg);
            setSttApi("Deepgram ⚠️ 재연결 중 (" + onlineRetries + "/3)");
            mainHandler.postDelayed(() -> runOnControl(() -> restartCapture(session)), 2000L * onlineRetries);
            return;
        }
        onlineFailed = true;
        setSttApi("Deepgram ❌ " + msg + " → Vosk");
        setStatus((fatal ? "❌ " : "⚠️ ") + "온라인 인식 실패: " + msg
            + "\n📴 오프라인(Vosk)으로 전환합니다 · ⚙️ 설정에서 엔진을 다시 고르면 재시도");
        runOnControl(this::switchEngine);
    }

    private void reloadModelIfNeeded() {
        VoskModelManager.ModelSpec want = VoskModelManager.ModelSpec.fromKey(sttModelKey);
        if (useOnline()) { // 온라인 사용 중: 오프라인 모델은 다음에 필요할 때 새로 로드
            if (voskModel != null && want != loadedSpec) releaseModel();
            return;
        }
        if (want == loadedSpec && voskModel != null) return;
        stopCapture();
        releaseModel();
        if (loadModel()) startCapture();
    }

    /** 모델 설치 확인 → 로드. 로드 실패 시 손상으로 보고 1회 재설치 */
    private boolean loadModel() {
        VoskModelManager.ModelSpec spec = VoskModelManager.ModelSpec.fromKey(sttModelKey);
        VoskModelManager manager = new VoskModelManager(getFilesDir(), this::setStatus, () -> destroyed);

        for (int attempt = 0; attempt < 2; attempt++) {
            File dir;
            try {
                dir = manager.ensureInstalled(spec);
            } catch (IOException e) {
                if (!destroyed) setStatus("❌ STT 모델 다운로드 실패: " + e.getMessage()
                    + "\n네트워크 확인 후 다시 시작해 주세요");
                return false;
            }
            if (destroyed) return false;
            try {
                setStatus("⚙️ STT 모델 로딩 중..." + (spec == VoskModelManager.ModelSpec.LARGE
                    ? "\n(정확도 모델은 시간이 조금 걸립니다)" : ""));
                Model m = new Model(dir.getAbsolutePath());
                if (destroyed) { m.close(); return false; }
                voskModel = m;
                loadedSpec = spec;
                return true;
            } catch (Throwable e) {
                Log.e(TAG, "모델 로드 실패 → 재설치 시도", e);
                manager.delete(spec);
            }
        }
        setStatus("❌ STT 모델 로드 실패 (메모리 부족일 수 있습니다)\n빠른 모델로 바꿔 보세요");
        return false;
    }

    private void releaseModel() {
        if (voskModel != null) {
            try { voskModel.close(); } catch (Exception ignored) {}
            voskModel = null;
            loadedSpec = null;
        }
    }

    private void startCapture() {
        if (destroyed || paused || captureRunning) return;
        final boolean online = useOnline();
        if (!online && voskModel == null) return;

        Recognizer rec = null;
        if (!online) {
            try {
                rec = new Recognizer(voskModel, SAMPLE_RATE);
            } catch (Exception e) {
                setStatus("❌ 음성 인식기 생성 실패: " + e.getMessage());
                return;
            }
        }

        int minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufferSize = Math.max(minBuf, 4096) * 4;

        boolean internal = false;
        AudioRecord ar = null;
        String statusMsg;
        if ("mic".equals(audioSource)) {
            ar = buildMicAudioRecord(bufferSize);
            statusMsg = "🎤 마이크 캡처 중\n주변 소리를 인식합니다";
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ar = buildMicAudioRecord(bufferSize);
            statusMsg = "🎤 마이크 캡처 중\n(Android 10 미만은 내부 오디오 미지원)";
        } else if (mediaProjection == null) {
            ar = buildMicAudioRecord(bufferSize);
            statusMsg = "🎤 마이크 캡처 중\n(화면 공유 권한이 없어 내부 오디오 불가)";
        } else if (internalBlocked) {
            ar = buildMicAudioRecord(bufferSize);
            statusMsg = "🎤 마이크 캡처 중 (재생 앱이 내부 오디오를 막음)\n볼륨을 켜 두세요";
        } else {
            ar = buildInternalAudioRecord(bufferSize);
            if (isUsable(ar)) {
                internal = true;
                statusMsg = "📱 내부 오디오 캡처 중\n볼륨 0이어도 인식 가능";
            } else {
                releaseQuietly(ar);
                ar = buildMicAudioRecord(bufferSize);
                statusMsg = "⚠️ 내부 오디오 불가 → 🎤 마이크로 자동 전환";
            }
        }

        if (!isUsable(ar)) {
            releaseQuietly(ar);
            if (rec != null) rec.close();
            setStatus("❌ 오디오 녹음 초기화 실패\n다른 앱이 마이크를 사용 중인지 확인해 주세요");
            return;
        }

        try {
            ar.startRecording();
        } catch (Exception e) {
            Log.e(TAG, "startRecording 실패", e);
        }
        if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            releaseQuietly(ar);
            if (rec != null) rec.close();
            setStatus("❌ 녹음 시작 실패\n다른 앱이 마이크를 사용 중일 수 있습니다");
            return;
        }

        synchronized (recLock) { recognizer = rec; }
        audioRecord = ar;
        captureRunning = true;
        final int session = ++captureSession;

        DeepgramStreamer dg = null;
        if (online) {
            dg = new DeepgramStreamer(deepgramKey(), onlineListener(session));
            dg.connect();
            streamer = dg;
        }

        final boolean isInternal = internal;
        final AudioRecord arFinal = ar;
        final Recognizer recFinal = rec;
        final DeepgramStreamer dgFinal = dg;
        captureThread = new Thread(() -> captureLoop(session, arFinal, recFinal, isInternal, dgFinal), "AudioCapture");
        captureThread.setDaemon(true);
        captureThread.start();

        String engineLabel = online ? "☁️ 온라인 인식(Deepgram) · " : "📴 오프라인 인식(Vosk) · ";
        if (online) setSttApi("Deepgram ⏳ 연결 중");
        else if (!onlineFailed) refreshSttApiIdle(); // 실패로 Vosk 전환된 경우엔 실패 원인을 유지
        setStatus(engineLabel + statusMsg + (translationEngine.isReady() ? "" : "\n(번역 모델 준비 중...)"));
        mainHandler.post(() -> translationEngine.resetPending());
    }

    private void stopCapture() {
        captureRunning = false;
        AudioRecord ar = audioRecord;
        if (ar != null) {
            try { ar.stop(); } catch (Exception ignored) {}
        }
        Thread t = captureThread;
        if (t != null) {
            t.interrupt();
            try { t.join(2000); } catch (InterruptedException ignored) {}
            captureThread = null;
        }
        if (ar != null) {
            releaseQuietly(ar);
            audioRecord = null;
        }
        DeepgramStreamer dg = streamer;
        streamer = null;
        if (dg != null) {
            Log.d(TAG, String.format(java.util.Locale.US, "Deepgram 전송 %.1f초", dg.sentSeconds()));
            dg.close();
        }
        // 캡처 스레드는 recLock 안에서 captureRunning 을 다시 확인하므로, 여기서 닫아도 안전
        synchronized (recLock) {
            if (recognizer != null) {
                try { recognizer.close(); } catch (Exception ignored) {}
                recognizer = null;
            }
        }
    }

    /** session 이 여전히 현재 세션일 때만 재시작 (오래된 복구 요청 무시) */
    private void restartCapture(int session) {
        if (session != captureSession) return;
        stopCapture();
        startCapture();
    }

    private static boolean isUsable(AudioRecord ar) {
        return ar != null && ar.getState() == AudioRecord.STATE_INITIALIZED;
    }

    private static void releaseQuietly(AudioRecord ar) {
        if (ar == null) return;
        try { ar.release(); } catch (Exception ignored) {}
    }

    @RequiresApi(api = Build.VERSION_CODES.Q)
    private AudioRecord buildInternalAudioRecord(int bufferSize) {
        try {
            AudioPlaybackCaptureConfiguration captureConfig =
                new AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();

            AudioFormat audioFormat = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();

            return new AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .build();
        } catch (Exception e) {
            Log.e(TAG, "내부 오디오 캡처 생성 실패", e);
            return null;
        }
    }

    private AudioRecord buildMicAudioRecord(int bufferSize) {
        try {
            return new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            );
        } catch (Exception e) {
            Log.e(TAG, "마이크 AudioRecord 생성 실패", e);
            return null;
        }
    }

    // ── 캡처 루프 (capture 스레드) ────────────────────────────────────────────

    private void captureLoop(int session, AudioRecord ar, Recognizer rec, boolean internal, DeepgramStreamer dg) {
        byte[] buffer = new byte[4096]; // 16kHz mono 16bit 기준 128ms
        String lastPartial = "";
        long segmentStart = 0;
        long zeroSince = System.currentTimeMillis();
        long lastMusicCheck = 0;
        long lastLevelReport = 0;
        boolean soundInWindow = false;
        long quietSince = System.currentTimeMillis();
        boolean quietHinted = false;
        boolean fallbackRequested = false;
        boolean deviceError = false;
        // 온라인: 소리가 있을 때만 전송 (요금 절약). 말이 시작될 때 앞부분이 잘리지 않도록 직전 0.5초 보관
        boolean sending = false;
        long lastSoundAt = 0;
        java.util.ArrayDeque<byte[]> preroll = new java.util.ArrayDeque<>();

        while (captureRunning && session == captureSession) {
            int n;
            try {
                n = ar.read(buffer, 0, buffer.length);
            } catch (Exception e) {
                n = -1;
            }
            if (n < 0) {
                deviceError = captureRunning; // 의도적 중지가 아니면 장치 오류
                Log.w(TAG, "AudioRecord.read 오류 코드: " + n);
                break;
            }
            if (n == 0) continue;

            long now = System.currentTimeMillis();
            int peak = peakAmplitude(buffer, n);

            // 패널 상태 줄에 '소리 감지됨/없음' 표시 (약 1초마다)
            soundInWindow |= peak >= SOUND_PEAK_THRESHOLD;
            if (now - lastLevelReport >= 1000) {
                lastLevelReport = now;
                final boolean snd = soundInWindow;
                soundInWindow = false;
                mainHandler.post(() -> { if (!destroyed) notePanel.setAudioLevel(snd); });
            }

            // 한동안 소리가 전혀 없고 시스템에도 재생 중인 미디어가 없으면 → 영상 앱 음소거 안내 (1회)
            if (peak >= SOUND_PEAK_THRESHOLD) {
                quietSince = now;
                quietHinted = false;
            } else if (!quietHinted && now - quietSince >= NO_AUDIO_HINT_MS) {
                quietHinted = true;
                if (audioManager == null || !audioManager.isMusicActive()) {
                    setStatus(internal
                        ? "🔇 들어오는 소리가 없습니다\n영상 앱의 음소거(🔇)를 해제해 주세요 (휴대폰 볼륨은 0이어도 됩니다)"
                        : "🔇 들어오는 소리가 없습니다\n마이크 모드는 휴대폰 볼륨을 켜 두어야 합니다");
                }
            }

            // 내부 오디오가 '완전한 0'(디지털 무음)인데 시스템상 미디어가 재생 중이면 → 캡처 차단으로 판단
            if (internal && !fallbackRequested) {
                if (peak > 0) {
                    zeroSince = now;
                } else if (now - zeroSince >= BLOCKED_DETECT_MS && now - lastMusicCheck >= 500) {
                    lastMusicCheck = now;
                    if (audioManager != null && audioManager.isMusicActive()) {
                        fallbackRequested = true;
                        internalBlocked = true;
                        Log.w(TAG, "내부 오디오 캡처 차단 감지 → 마이크로 전환");
                        setStatus("⚠️ 재생 중인 앱이 내부 오디오 캡처를 막고 있어\n🎤 마이크로 자동 전환합니다");
                        final int s = session;
                        runOnControl(() -> restartCapture(s));
                    }
                }
            }

            if (dg != null) {
                if (peak >= SOUND_PEAK_THRESHOLD) {
                    if (!sending) {
                        for (byte[] p : preroll) dg.sendAudio(p, p.length);
                        preroll.clear();
                        sending = true;
                    }
                    lastSoundAt = now;
                } else if (sending && now - lastSoundAt > ONLINE_TRAIL_MS) {
                    sending = false;
                    dg.finalizeUtterance(now); // 지금까지 들은 문장 확정 요청
                }
                if (sending) {
                    dg.sendAudio(buffer, n);
                } else {
                    preroll.addLast(java.util.Arrays.copyOf(buffer, n));
                    if (preroll.size() > 4) preroll.removeFirst();
                    dg.keepAlive(now);
                }
                dg.tick(now);
                continue; // 온라인 모드는 Vosk 처리를 건너뜀
            }

            String finalJson = null;
            String partialJson = null;
            synchronized (recLock) {
                if (!captureRunning || recognizer != rec) break; // 이미 해제됨
                if (rec.acceptWaveForm(buffer, n)) {
                    finalJson = rec.getResult();
                } else {
                    partialJson = rec.getPartialResult();
                }
            }

            if (partialJson != null) {
                String partial = extract(partialJson, "partial");
                if (partial.isEmpty() || partial.equals(lastPartial)) continue;
                lastPartial = partial;
                now = System.currentTimeMillis();
                if (segmentStart == 0) segmentStart = now;

                // 계속 이어지는 발화는 강제로 끊어서 번역 → 지연/품질 개선
                if (now - segmentStart > MAX_SEGMENT_MS
                        || TextNormalizer.wordCount(partial) > MAX_SEGMENT_WORDS) {
                    synchronized (recLock) {
                        if (!captureRunning || recognizer != rec) break;
                        finalJson = rec.getFinalResult(); // 결과 반환 + 내부 상태 리셋
                    }
                } else {
                    final String p = partial;
                    mainHandler.post(() -> onPartialResult(p));
                    continue;
                }
            }

            if (finalJson != null) {
                lastPartial = "";
                segmentStart = 0;
                String text = extract(finalJson, "text");
                if (!TextNormalizer.isNoise(text)) {
                    mainHandler.post(() -> onFinalResult(text));
                }
            }
        }
        Log.d(TAG, "captureLoop 종료 (session " + session + ")");

        if (deviceError && !destroyed) scheduleAutoRestart(session);
    }

    /** 16bit little-endian PCM 의 최대 진폭 */
    private static int peakAmplitude(byte[] buf, int n) {
        int peak = 0;
        for (int i = 0; i + 1 < n; i += 2) {
            int v = Math.abs((short) ((buf[i] & 0xff) | (buf[i + 1] << 8)));
            if (v > peak) peak = v;
        }
        return peak;
    }

    private static String extract(String json, String key) {
        try {
            String s = new JSONObject(json).optString(key, "");
            return s == null ? "" : s.trim();
        } catch (Exception e) {
            Log.w(TAG, "JSON 파싱 실패: " + json);
            return "";
        }
    }

    /** 오디오 서버 재시작 등으로 녹음이 끊기면 자동 복구 (폭주 방지 제한 포함) */
    private void scheduleAutoRestart(int session) {
        long now = System.currentTimeMillis();
        mainHandler.post(() -> {
            if (now - autoRestartWindowStart > AUTO_RESTART_WINDOW_MS) {
                autoRestartWindowStart = now;
                autoRestartCount = 0;
            }
            if (++autoRestartCount > MAX_AUTO_RESTARTS) {
                setStatus("❌ 오디오 장치 오류가 반복됩니다\n자막을 중지 후 다시 시작해 주세요");
                return;
            }
            setStatus("⚠️ 오디오 끊김 감지 → 자동 복구 중...");
            mainHandler.postDelayed(() -> runOnControl(() -> restartCapture(session)), 1000);
        });
    }

    // ── 인식 결과 처리 (main) ─────────────────────────────────────────────────

    private void onPartialResult(String raw) {
        if (destroyed || paused) return; // 일시정지 직전에 들어온 결과는 버림
        String display = TextNormalizer.tail(TextNormalizer.forTranslation(raw, false), EN_PARTIAL_MAX_CHARS);
        if (display == null || display.isEmpty()) return;
        notePanel.setLive(display);
        if (!"en".equals(langMode)) translationEngine.submitPartial(raw);
    }

    private void onFinalResult(String raw) {
        if (destroyed || paused) return; // 일시정지 직전에 들어온 결과는 버림
        String sentence = TextNormalizer.forTranslation(raw, true);
        if (sentence.isEmpty()) return;
        notePanel.clearLive();
        NoteEntry entry = notePanel.addEntry(sentence);
        if (!"en".equals(langMode)) requestTranslation(entry);
    }

    /** 문장 하나 번역 → 해당 문장에 결과를 붙인다 */
    private void requestTranslation(NoteEntry entry) {
        entry.koState = NoteEntry.KoState.PENDING;
        notePanel.onEntryUpdated(entry);
        // ① 기기 번역(빠름)을 먼저 표시
        translationEngine.translateFinal(entry.en, ko -> {
            if (destroyed || entry.llm) return; // 이미 AI 번역이 들어왔으면 덮어쓰지 않음
            if (ko == null && entry.koState == NoteEntry.KoState.DONE) return;
            entry.ko = ko;
            entry.koState = ko != null ? NoteEntry.KoState.DONE : NoteEntry.KoState.FAILED;
            notePanel.onEntryUpdated(entry);
        });

        // ② AI 번역(문맥 반영)이 오면 교체
        String key = anthropicKey();
        if (!"llm".equals(translateEngine) || !llmTranslator.isUsable(key)) return;
        llmTranslator.translate(key, entry.en, contextBefore(entry), ko -> {
            if (destroyed || ko == null) return; // 실패하면 기기 번역 유지
            entry.ko = ko;
            entry.llm = true;
            entry.koState = NoteEntry.KoState.DONE;
            notePanel.onEntryUpdated(entry);
        });
    }

    private String anthropicKey() {
        return getSharedPreferences("secrets", MODE_PRIVATE).getString("anthropic_key", "").trim();
    }

    /** 이 문장 바로 앞의 영어 문장들 (오래된 것 → 최근) */
    private java.util.List<String> contextBefore(NoteEntry entry) {
        java.util.List<NoteEntry> all = notePanel.entries();
        int idx = all.indexOf(entry);
        if (idx < 0) idx = all.size();
        java.util.List<String> ctx = new java.util.ArrayList<>();
        for (int i = Math.max(0, idx - LLM_CONTEXT_LINES); i < idx; i++) ctx.add(all.get(i).en);
        return ctx;
    }

    private void translateMissingEntries() {
        if (destroyed || "en".equals(langMode)) return;
        for (NoteEntry e : notePanel.entries()) {
            if (e.koState == NoteEntry.KoState.NONE) requestTranslation(e);
        }
    }

    // ── API 상태 / 🩺 점검 ────────────────────────────────────────────────────

    /** 어느 스레드에서나 호출 가능 */
    private void setSttApi(String state) {
        mainHandler.post(() -> { if (!destroyed) notePanel.setApiStatus(state, null); });
    }

    private void setLlmApi(String state) {
        mainHandler.post(() -> { if (!destroyed) notePanel.setApiStatus(null, state); });
    }

    /** 음성 인식이 Vosk 로 돌 때의 상태 문구 */
    private void refreshSttApiIdle() {
        if ("online".equals(sttEngine) && deepgramKey().isEmpty()) {
            setSttApi("Deepgram ⚠️ 키 없음 → 📴 Vosk");
        } else if ("online".equals(sttEngine) && onlineFailed) {
            setSttApi("Deepgram ❌ 실패 → 📴 Vosk");
        } else if (!"online".equals(sttEngine)) {
            setSttApi("📴 오프라인(Vosk) 사용 중");
        }
    }

    /** 번역이 아직 한 번도 호출되지 않았을 때의 상태 문구 */
    private void refreshLlmApiIdle() {
        if (!"llm".equals(translateEngine)) setLlmApi("📴 기본 번역 사용 중");
        else if (anthropicKey().isEmpty()) setLlmApi("Claude ⚠️ 키 없음 (기본 번역)");
        else setLlmApi("Claude ⏳ 대기 (첫 문장에서 확인)");
    }

    /** 🩺 API 상태 줄을 누르면: 두 API 를 바로 점검 (Deepgram 은 요금 없음, Claude 는 아주 짧은 번역 1회) */
    private void checkApis() {
        if (destroyed) return;
        setStatus("🩺 API 점검 중...");

        String dk = deepgramKey();
        if ("online".equals(sttEngine) && !dk.isEmpty()) {
            setSttApi("Deepgram ⏳ 점검 중");
            DeepgramStreamer.checkKey(dk, (ok, detail) -> mainHandler.post(() -> {
                if (destroyed) return;
                setSttApi("Deepgram " + (ok ? "✅ " : "❌ ") + detail
                    + (ok && onlineFailed ? " → 다시 연결" : ""));
                if (ok && onlineFailed) { // 키가 정상인데 실패로 Vosk 중이었다면 온라인 재시도
                    onlineFailed = false;
                    onlineRetries = 0;
                    runOnControl(this::switchEngine);
                }
            }));
        } else {
            refreshSttApiIdle();
        }

        String ak = anthropicKey();
        if ("llm".equals(translateEngine) && !ak.isEmpty()) {
            llmTranslator.reset(); // 이전 오류로 꺼져 있었다면 다시 시도
            setLlmApi("Claude ⏳ 점검 중");
            // 결과는 HealthListener 로 API 상태 줄에 표시됨
            llmTranslator.translate(ak, "Can you hear me?", java.util.Collections.emptyList(), ko -> {});
        } else {
            refreshLlmApiIdle();
        }
    }

    // ── 일시정지 (main) ─────────────────────────────────────────────────────

    private void togglePause() {
        if (destroyed) return;
        paused = !paused;
        notePanel.setPaused(paused);
        if (paused) {
            notePanel.clearLive();
            translationEngine.resetPending(); // 진행 중이던 부분 번역은 버림
            runOnControl(this::stopCapture);  // 녹음 중지 → 마이크 해제, 배터리 절약
            setStatus("⏸ 일시정지됨 · ▶ 를 누르면 다시 시작합니다");
            setSttApi("⏸ 일시정지");
        } else {
            setStatus("▶ 다시 시작합니다...");
            runOnControl(this::startCapture);  // 모델이 아직 로딩 중이면 로딩 후 자동 시작
        }
        updateNotification();
    }

    private void updateNotification() {
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    // ── 화면 글자 번역 (main) ─────────────────────────────────────────────────

    /** 📷 한 번 번역: 오버레이를 잠깐 숨기고 화면 전체를 읽는다 */
    private void translateScreen() {
        if (destroyed || screenCapturer.isBusy()) return;
        if (mediaProjection == null) {
            requestProjectionAgain();
            return;
        }
        setStatus("📷 화면 글자 읽는 중...");
        // 오버레이가 캡처에 찍히지 않도록 숨기고, 화면에 반영될 시간을 준 뒤 캡처
        notePanel.setCaptureHidden(true);
        mainHandler.postDelayed(() -> {
            if (destroyed) return;
            screenCapturer.capture(new ScreenTextCapturer.Callback() {
                @Override public void onResult(java.util.List<ScreenTextCapturer.Block> blocks) {
                    if (destroyed) return;
                    notePanel.setCaptureHidden(false);
                    java.util.List<String> texts = new java.util.ArrayList<>();
                    for (ScreenTextCapturer.Block b : blocks) texts.add(b.text);
                    addScreenSentences(texts, false);
                }
                @Override public void onError(String message) {
                    if (destroyed) return;
                    notePanel.setCaptureHidden(false);
                    setStatus("⚠️ " + message);
                }
            });
        }, 200);
    }

    // ── 🔁 자동 화면 번역 (main) ─────────────────────────────────────────────

    private void toggleAutoScreen() {
        if (destroyed) return;
        if (autoScreen) {
            stopAutoScreen("🔁 자동 화면 번역을 껐습니다");
            return;
        }
        if (mediaProjection == null) {
            autoScreenAfterGrant = true; // 허용되면 자동 모드로 시작
            requestProjectionAgain();
            return;
        }
        startAutoScreen();
    }

    private void startAutoScreen() {
        autoScreen = true;
        notePanel.setAutoScreen(true);
        notePanel.showPanel();
        setStatus("🔁 자동 화면 번역 켜짐 · " + (AUTO_SCREEN_INTERVAL_MS / 1000) + "초마다 새 문장만 추가합니다"
            + "\n(📝 패널·버튼 아래에 가려진 글자는 읽지 않습니다)");
        mainHandler.removeCallbacks(autoScreenTick);
        mainHandler.postDelayed(autoScreenTick, 500);
    }

    private void stopAutoScreen(String msg) {
        autoScreen = false;
        mainHandler.removeCallbacks(autoScreenTick);
        notePanel.setAutoScreen(false);
        if (msg != null) setStatus(msg);
    }

    private final Runnable autoScreenTick = new Runnable() {
        @Override public void run() {
            if (!autoScreen || destroyed) return;
            if (mediaProjection == null) {
                stopAutoScreen("⚠️ 화면 공유가 끝나 자동 화면 번역을 껐습니다\n🔁 를 누르면 다시 허용할 수 있습니다");
                return;
            }
            // ⏸ 일시정지 중에는 자동 화면 번역도 쉼 (켜짐 상태는 유지)
            if (!paused && !screenCapturer.isBusy()) captureScreenAuto();
            mainHandler.postDelayed(this, AUTO_SCREEN_INTERVAL_MS);
        }
    };

    /** 자동 모드: 깜빡임이 없도록 오버레이는 숨기지 않고, 오버레이 영역의 글자만 제외 */
    private void captureScreenAuto() {
        final java.util.List<android.graphics.Rect> exclude = notePanel.getOverlayScreenRects();
        screenCapturer.capture(new ScreenTextCapturer.Callback() {
            @Override public void onResult(java.util.List<ScreenTextCapturer.Block> blocks) {
                if (destroyed || !autoScreen) return;
                java.util.List<String> texts = new java.util.ArrayList<>();
                for (ScreenTextCapturer.Block b : blocks) {
                    if (b.box != null && insideAny(b.box, exclude)) continue; // 우리 패널/버튼 위 글자
                    texts.add(b.text);
                }
                addScreenSentences(texts, true);
            }
            @Override public void onError(String message) {
                Log.w(TAG, "자동 화면 번역 실패: " + message); // 다음 주기에 다시 시도
            }
        });
    }

    private static boolean insideAny(android.graphics.Rect box, java.util.List<android.graphics.Rect> rects) {
        int cx = box.centerX(), cy = box.centerY();
        for (android.graphics.Rect r : rects) if (r.contains(cx, cy)) return true;
        return false;
    }

    /** 화면 공유가 끝난 상태 → 앱 재시작 없이 그 자리에서 '화면 공유 허용' 창을 띄움 */
    private void requestProjectionAgain() {
        if (awaitingProjection) return;
        awaitingProjection = true;
        if (!autoScreenAfterGrant) screenTranslateAfterGrant = true;
        setStatus("📷 화면 공유를 다시 허용해 주세요");
        try {
            startActivity(new Intent(this, com.earlln.overlay.ui.ProjectionRequestActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (Exception e) {
            Log.e(TAG, "화면 공유 재허용 창 실행 실패", e);
            awaitingProjection = false;
            screenTranslateAfterGrant = false;
            setStatus("⚠️ 화면 공유 창을 열 수 없습니다\n자막을 종료 후 다시 시작해 주세요");
        }
    }

    /** 화면에서 읽은 글자 → 새 영어 문장만 노트에 추가하고 번역 */
    private void addScreenSentences(java.util.List<String> blocks, boolean auto) {
        java.util.List<String> sentences = ScreenTextFilter.sentences(blocks);
        int added = 0;
        for (String s : sentences) {
            String key = ScreenTextFilter.key(s);
            if (key.isEmpty() || screenSeen.contains(key)) continue;          // 이미 추가한 문장
            if (ScreenTextFilter.isContainedIn(key, recentScreenKeys)) continue; // 최근 문장의 일부
            screenSeen.add(key);
            if (screenSeen.size() > MAX_SCREEN_SEEN) screenSeen.remove(screenSeen.iterator().next());
            recentScreenKeys.addLast(key);
            if (recentScreenKeys.size() > 30) recentScreenKeys.removeFirst();

            NoteEntry entry = notePanel.addEntry(s, true);
            if (!"en".equals(langMode)) requestTranslation(entry);
            added++;
        }
        if (auto) {
            if (added > 0) setStatus("🔁 화면에서 새 문장 " + added + "개를 추가했습니다");
            return; // 자동 모드는 새 문장이 없으면 조용히
        }
        if (added > 0) {
            setStatus("📷 화면에서 " + added + "문장을 번역합니다");
            notePanel.showPanel();
        } else if (!sentences.isEmpty()) {
            setStatus("📷 새로운 문장이 없습니다 (이미 노트에 있음)");
        } else {
            setStatus("📷 화면에서 영어 문장을 찾지 못했습니다\n(넷플릭스 등 캡처가 막힌 앱은 번역할 수 없습니다)");
        }
    }

    // ── 오버레이 UI (main) ────────────────────────────────────────────────────

    private void applySettings() {
        mainHandler.post(() -> {
            if (!destroyed) {
                notePanel.applySettings(fontSize, bgAlpha, langMode, bottomSubtitle);
                notePanel.setButtonAlpha(buttonAlpha);
                notePanel.setButtonPosition(buttonPos, buttonPosChanged);
                buttonPosChanged = false;
            }
        });
    }

    /** 상태 안내: 플로팅 버튼 아래 작은 라벨에 표시 (어느 스레드에서나 호출 가능) */
    private void setStatus(String msg) {
        Log.d(TAG, "STATUS: " + msg);
        mainHandler.post(() -> {
            if (!destroyed) notePanel.setStatus(msg);
        });
    }

    // ── 알림 ─────────────────────────────────────────────────────────────────

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID, "자막 오버레이", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
            new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(paused ? "EarllnOverlay 일시정지됨" : "EarllnOverlay 실행 중")
            .setContentText(paused ? "⏸ 음성 인식/번역이 멈춰 있습니다"
                : "📝 자막 노트 실행 중 · 화면 위 버튼으로 열기")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pi)
            .addAction(0, paused ? "재개" : "일시정지", PendingIntent.getService(this, 2,
                new Intent(this, SubtitleOverlayService.class).setAction(ACTION_TOGGLE_PAUSE),
                PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, "종료", PendingIntent.getService(this, 1,
                new Intent(this, SubtitleOverlayService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .build();
    }
}
