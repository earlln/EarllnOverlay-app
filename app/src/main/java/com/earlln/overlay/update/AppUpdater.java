package com.earlln.overlay.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 새 버전 알림 + 앱 안에서 받기 + 설치 화면 열기 (GitHub Releases).
 *
 * <p>공개 저장소의 최신 릴리스를 로그인 없이 확인한다 (GitHub 허용량: 시간당 60번, 앱은 6시간에 한 번).
 * 안드로이드는 앱이 몰래 설치할 수 없으므로 마지막 '설치'는 사용자가 누른다.
 * 같은 서명 키로 만든 APK 만 기존 앱 위에 설치된다.
 *
 * <p>쓰는 법: 첫 화면 onCreate 에서 {@link #checkOnLaunch}, onResume 에서 {@link #onResume}.
 * 설정 화면이 있으면 '업데이트 확인' 버튼에 {@link #checkNow}.
 */
public final class AppUpdater {
    private AppUpdater() {}

    private static final String PREFS = "earlln_app_update";
    private static final long CHECK_EVERY_MS = 6L * 60 * 60 * 1000;
    private static final long SNOOZE_MS = 24L * 60 * 60 * 1000;
    private static final String DIR = "earlln-updates";

    private static Handler main;
    private static volatile boolean busy;
    /** '이 출처 허용' 설정에 다녀오는 동안 기다리는 APK */
    private static File pendingApk;

    /** 릴리스 하나 */
    static final class Release {
        String tag = "", name = "", notes = "", page = "";
        String apkUrl, apkName;
        long apkSize, apkUpdatedMs;
    }

    // ── 화면에서 부르는 것 ─────────────────────────────────

    /** 앱을 열 때: 6시간에 한 번만 조용히 확인하고, 새 버전이 있을 때만 창을 띄움 */
    public static void checkOnLaunch(Activity activity, String repo) {
        SharedPreferences sp = prefs(activity);
        if (System.currentTimeMillis() - sp.getLong("lastCheck", 0) < CHECK_EVERY_MS) return;
        cleanOld(activity);
        check(activity, repo, false);
    }

    /** 설정의 '업데이트 확인' 버튼: 결과를 늘 알려 줌 */
    public static void checkNow(Activity activity, String repo) {
        check(activity, repo, true);
    }

    /** 설정 화면에서 돌아오면 이어서 설치 화면을 연다 */
    public static void onResume(Activity activity) {
        File f = pendingApk;
        if (f == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) return;
        pendingApk = null;
        install(activity, f);
    }

    // ── 확인 ──────────────────────────────────────────

    private static void check(final Activity activity, final String repo, final boolean manual) {
        if (busy) return;
        busy = true;
        if (manual) toast(activity, "새 버전을 확인하는 중…");
        final Context app = activity.getApplicationContext();
        new Thread(() -> {
            Release r = null;
            String error = null;
            try {
                r = fetchLatest(repo);
                prefs(app).edit().putLong("lastCheck", System.currentTimeMillis()).apply();
            } catch (Exception e) {
                error = "새 버전 정보를 받지 못했어요. 인터넷 연결을 확인해 주세요.";
            }
            final Release release = r;
            final String err = error;
            ui(() -> {
                busy = false;
                if (!alive(activity)) return;
                if (err != null) { if (manual) message(activity, "업데이트 확인", err); return; }
                PackageInfo me = self(activity);
                boolean newer = release != null && release.apkUrl != null && me != null
                        && isNewer(release.tag, me.versionName, release.apkUpdatedMs, me.lastUpdateTime);
                if (!newer) {
                    if (manual) message(activity, "업데이트 확인", "지금 쓰는 버전" + (me != null ? " v" + me.versionName : "") + " 이 최신입니다.");
                    return;
                }
                SharedPreferences sp = prefs(activity);
                boolean snoozed = release.tag.equals(sp.getString("snoozeTag", ""))
                        && System.currentTimeMillis() - sp.getLong("snoozeAt", 0) < SNOOZE_MS;
                if (manual || !snoozed) offer(activity, release, me);
            });
        }, "app-update-check").start();
    }

    private static void offer(final Activity activity, final Release r, PackageInfo me) {
        String title = "새 버전이 나왔어요" + (versionOf(r.tag) != null ? " (" + versionOf(r.tag) + ")" : "");
        StringBuilder msg = new StringBuilder();
        if (me != null) msg.append("지금 쓰는 버전: v").append(me.versionName).append("\n");
        if (r.apkSize > 0) msg.append(String.format(Locale.KOREA, "받을 파일: 약 %.1fMB\n", r.apkSize / 1048576.0));
        String notes = cleanNotes(r.notes);
        if (!notes.isEmpty()) msg.append("\n").append(notes).append("\n");
        msg.append("\n'업데이트'를 누르면 파일을 받은 뒤 설치 화면이 열려요. 쓰던 내용은 그대로 남습니다.");
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(msg.toString())
                .setPositiveButton("업데이트", (d, w) -> download(activity, r))
                .setNegativeButton("나중에", (d, w) -> prefs(activity).edit()
                        .putString("snoozeTag", r.tag).putLong("snoozeAt", System.currentTimeMillis()).apply())
                .show();
    }

    // ── 받기 ──────────────────────────────────────────

    private static void download(final Activity activity, final Release r) {
        final File dir = new File(activity.getCacheDir(), DIR);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final File out = new File(dir, safe(r.tag) + ".apk");
        if (out.exists() && (r.apkSize <= 0 || out.length() == r.apkSize)) { verifyAndInstall(activity, out); return; }

        final ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(r.apkSize <= 0);
        final TextView label = new TextView(activity);
        label.setText("0%");
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(bar);
        box.addView(label);
        final boolean[] cancelled = {false};
        final AlertDialog dlg = new AlertDialog.Builder(activity)
                .setTitle("새 버전 받는 중…")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("취소", (d, w) -> cancelled[0] = true)
                .show();

        new Thread(() -> {
            File part = new File(dir, out.getName() + ".part");
            String error = null;
            HttpURLConnection c = null;
            try {
                c = open(r.apkUrl, "application/octet-stream");
                long total = c.getContentLength() > 0 ? c.getContentLength() : r.apkSize;
                try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(part)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = 0;
                    int shown = -1;
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (cancelled[0]) throw new InterruptedException();
                        os.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            final int pct = (int) (done * 100 / total);
                            if (pct != shown) {
                                shown = pct;
                                ui(() -> { bar.setProgress(pct); label.setText(pct + "%"); });
                            }
                        }
                    }
                }
                if (r.apkSize > 0 && part.length() != r.apkSize) throw new IllegalStateException("파일이 덜 받아졌어요. 다시 해 주세요.");
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                if (!part.renameTo(out)) throw new IllegalStateException("받은 파일을 저장하지 못했어요.");
            } catch (InterruptedException e) {
                error = "";
            } catch (IllegalStateException e) {
                error = e.getMessage();
            } catch (Exception e) {
                error = "파일을 받지 못했어요. 인터넷 연결을 확인해 주세요.";
            } finally {
                if (c != null) c.disconnect();
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
            final String err = error;
            ui(() -> {
                if (dlg.isShowing() && alive(activity)) dlg.dismiss();
                if (!alive(activity)) return;
                if (err == null) verifyAndInstall(activity, out);
                else if (!err.isEmpty()) message(activity, "업데이트하지 못했어요", err);
            });
        }, "app-update-download").start();
    }

    /** 이 앱의 설치 파일이 맞는지 확인하고 설치 화면 */
    @SuppressWarnings("deprecation")
    private static void verifyAndInstall(Activity activity, File f) {
        PackageInfo info = activity.getPackageManager().getPackageArchiveInfo(f.getPath(), 0);
        if (info == null || !activity.getPackageName().equals(info.packageName)) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            message(activity, "업데이트하지 못했어요", "받은 파일이 이 앱의 설치 파일이 아니에요.");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            pendingApk = f;
            new AlertDialog.Builder(activity)
                    .setTitle("설치 허용이 필요해요")
                    .setMessage("처음 한 번은 이 앱에서 설치를 허용해야 해요.\n'허용하러 가기'에서 '이 출처 허용'을 켠 뒤 돌아오면 설치 화면이 열립니다.")
                    .setPositiveButton("허용하러 가기", (d, w) -> {
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName())));
                        } catch (ActivityNotFoundException e) {
                            toast(activity, "설정 화면을 열 수 없어요.");
                        }
                    })
                    .setNegativeButton("나중에", (d, w) -> pendingApk = null)
                    .show();
            return;
        }
        install(activity, f);
    }

    private static void install(Activity activity, File f) {
        try {
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".earllnupdate", f);
            Intent i = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
        } catch (Exception e) {
            message(activity, "업데이트하지 못했어요", "설치 화면을 열 수 없어요.");
        }
    }

    // ── GitHub ────────────────────────────────────────

    static Release fetchLatest(String repo) throws Exception {
        HttpURLConnection c = open("https://api.github.com/repos/" + repo + "/releases/latest", "application/vnd.github+json");
        try {
            String text;
            try (InputStream in = c.getInputStream()) { text = readAll(in); }
            return parseRelease(text);
        } finally {
            c.disconnect();
        }
    }

    static Release parseRelease(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        Release r = new Release();
        r.tag = o.optString("tag_name", "");
        r.name = o.optString("name", "");
        r.notes = o.isNull("body") ? "" : o.optString("body", "");
        r.page = o.optString("html_url", "");
        JSONArray assets = o.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.optString("name", "");
                String low = name.toLowerCase(Locale.ROOT);
                if (!low.endsWith(".apk") || low.contains("unsigned")) continue;
                r.apkName = name;
                r.apkUrl = a.optString("browser_download_url", null);
                r.apkSize = a.optLong("size", 0);
                r.apkUpdatedMs = parseTime(a.optString("updated_at", ""));
                break;
            }
        }
        return r;
    }

    private static HttpURLConnection open(String url, String accept) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("User-Agent", "earlln-app-updater");
        int code = c.getResponseCode();
        if (code < 200 || code > 299) {
            c.disconnect();
            throw new IllegalStateException("HTTP " + code);
        }
        return c;
    }

    // ── 버전 비교 (테스트하기 쉽게 순수 함수) ──────────────────

    private static final Pattern VERSION = Pattern.compile("(\\d+(?:\\.\\d+)+)");

    /** "v1.2.3", "app-v1.2.3", "v1.2.3-build45" → "1.2.3". 버전이 없으면 null ("latest") */
    static String versionOf(String text) {
        if (text == null) return null;
        Matcher m = VERSION.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    static int compareVersions(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length ? parseLong(x[i]) : 0, q = i < y.length ? parseLong(y[i]) : 0;
            if (p != q) return p > q ? 1 : -1;
        }
        return 0;
    }

    /**
     * 릴리스가 지금 앱보다 새것인지.
     * 태그에 버전이 있으면 버전으로 비교하고, 버전이 같거나("v1.1.0-build45" 처럼 빌드만 다른 경우)
     * "latest" 처럼 버전이 없으면 파일이 올라온 시각과 이 앱을 설치한 시각으로 비교한다.
     * (앱마다 빌드 번호와 versionCode 규칙이 달라도 맞게 동작하도록)
     */
    static boolean isNewer(String tag, String installedName, long assetUpdatedMs, long installedAtMs) {
        String remote = versionOf(tag);
        String local = versionOf(installedName);
        if (remote != null && local != null) {
            int c = compareVersions(remote, local);
            if (c != 0) return c > 0;
        }
        // 같은 버전을 다시 올렸거나 고정 태그: 설치한 뒤에 다시 올라온 파일이면 새것 (시계 차이 10분 여유)
        return assetUpdatedMs > 0 && installedAtMs > 0 && assetUpdatedMs > installedAtMs + 10 * 60 * 1000;
    }

    static String cleanNotes(String notes) {
        if (notes == null) return "";
        String s = notes.replace("\r", "").replace("**", "").replaceAll("(?m)^#+\\s*", "").trim();
        return s.length() > 1200 ? s.substring(0, 1200) + "…" : s;
    }

    // ── 도우미 ─────────────────────────────────────────

    private static long parseLong(String s) {
        try { return Long.parseLong(s.replaceAll("\\D", "")); } catch (NumberFormatException e) { return 0; }
    }

    private static long parseTime(String iso) {
        if (iso == null || iso.isEmpty()) return 0;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(iso).getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    private static String readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }

    private static String safe(String s) {
        String t = s == null ? "" : s.replaceAll("[^A-Za-z0-9._-]", "_");
        return t.isEmpty() ? "latest" : t;
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo self(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0); }
        catch (PackageManager.NameNotFoundException e) { return null; }
    }

    /** 설치를 마친 예전 APK 정리 */
    private static void cleanOld(Context c) {
        File[] files = new File(c.getCacheDir(), DIR).listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.equals(pendingApk)) continue;
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static synchronized void ui(Runnable r) {
        if (main == null) main = new Handler(Looper.getMainLooper());
        main.post(r);
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean alive(Activity a) {
        return !a.isFinishing() && !(Build.VERSION.SDK_INT >= 17 && a.isDestroyed());
    }

    private static void toast(Context c, String s) {
        Toast.makeText(c, s, Toast.LENGTH_SHORT).show();
    }

    private static void message(Activity a, String title, String s) {
        new AlertDialog.Builder(a).setTitle(title).setMessage(s).setPositiveButton("확인", null).show();
    }
}
