package dev.aston.mygo.music.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageInstaller;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.core.content.ContextCompat;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Native update transport and installation. No repository credentials enter the APK. */
final class AppUpdater {
    interface Host {
        boolean trusted();
        boolean foreground();
        void restoreFocus();
        void allowPrompt(boolean manual, PromptCheck check);
    }
    interface PromptCheck { void result(boolean allowed); }
    private final Activity activity;
    private final Host host;
    private final SharedPreferences preferences;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger generation = new AtomicInteger();
    private final File directory, partial, apk;
    private final UpdateTransport transport = new UpdateTransport("MyGoMusicTV/" + BuildConfig.VERSION_NAME);
    private volatile boolean destroyed;
    private volatile String snapshot = "{}";
    private boolean started, checking, downloading, promptAllowed, manualPrompt, promptCheckPending, downloadPending;
    private Manifest latest;
    private String state = "idle", message = "", proxy;
    private long downloaded;
    private AlertDialog dialog;
    private ProgressBar progress;
    private TextView progressText;
    private volatile int verifiedApkCode;
    private boolean cacheCheckComplete, pendingInstallResume;
    private boolean installResultReceiverRegistered;
    private final BroadcastReceiver installResultReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { handleInstallResult(intent); }
    };

    AppUpdater(Activity activity, Host host) {
        this.activity = activity; this.host = host;
        preferences = activity.getSharedPreferences("MyGoAppUpdates", Activity.MODE_PRIVATE);
        int legacy = preferences.getInt("dismissed_code", 0);
        if (legacy > 0) preferences.edit().putBoolean("notified_" + legacy, true).remove("dismissed_code").apply();
        proxy = preferences.getString("proxy", null);
        try { if (proxy != null) proxy = UpdatePolicy.proxyPrefix(proxy); } catch (IllegalArgumentException invalid) { proxy = null; }
        directory = new File(activity.getCacheDir(), "app-updates");
        partial = new File(directory, "update.part"); apk = new File(directory, "update.apk");
        try { latest = new Manifest(new JSONObject(preferences.getString("manifest", "{}")), activity.getPackageName()); }
        catch (Exception invalid) { latest = null; }
        if (hasCompatibleUpdate()) { state = "available"; message = "发现新版本 " + latest.name; }
        IntentFilter installResultFilter = new IntentFilter(UpdateInstallReceiver.ACTION_RESULT);
        ContextCompat.registerReceiver(activity, installResultReceiver, installResultFilter, ContextCompat.RECEIVER_NOT_EXPORTED);
        installResultReceiverRegistered = true;
        publish();
    }

    private static final class Manifest {
        final int code, minSdk;
        final long bytes;
        final String name, packageName, sha256, url, notes;
        final JSONObject json;
        Manifest(JSONObject json, String installedPackage) throws Exception {
            if (json.getInt("schema") != 1) throw new IOException("不支持的版本信息格式");
            this.json = json;
            code = json.getInt("version_code"); minSdk = json.getInt("min_sdk");
            name = json.getString("version_name"); packageName = json.getString("package_name");
            bytes = json.getLong("size"); sha256 = json.getString("sha256").toLowerCase(java.util.Locale.ROOT);
            url = json.getString("download_url"); notes = json.optString("release_notes", "");
            UpdatePolicy.validate(packageName, code, name, minSdk, bytes, sha256, url, installedPackage, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME);
            if (notes.length() > 16000) throw new IOException("版本说明过长");
        }
    }

    private boolean hasCompatibleUpdate() {
        return supported() && latest != null && UpdatePolicy.compatibleUpdate(latest.code, latest.minSdk, BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT);
    }

    final class Bridge {
        @JavascriptInterface public String getStatus() { return host.trusted() ? snapshot : "{}"; }
        @JavascriptInterface public void check() { if (host.trusted()) activity.runOnUiThread(() -> checkNow(true)); }
        @JavascriptInterface public void checkDue() { if (host.trusted()) activity.runOnUiThread(() -> { checkNow(false); maybePrompt(); }); }
        @JavascriptInterface public void setProxy(String value) {
            if (!host.trusted()) return;
            activity.runOnUiThread(() -> {
                if (checking || downloading || downloadPending || "installing".equals(state)) return;
                try {
                    proxy = "auto".equals(value) ? null : UpdatePolicy.proxyPrefix(value);
                    SharedPreferences.Editor edit=preferences.edit();
                    if(proxy==null)edit.remove("proxy");else edit.putString("proxy",proxy);
                    edit.apply(); publish();
                } catch (IllegalArgumentException invalid) { message = invalid.getMessage(); publish(); }
            });
        }
        @JavascriptInterface public void install() {
            if (host.trusted()) activity.runOnUiThread(() -> {
                if (latest != null && "ready".equals(state)) launchInstaller(latest);
            });
        }
        @JavascriptInterface public void setPromptAllowed(boolean allowed) {
            if (host.trusted()) activity.runOnUiThread(() -> { promptAllowed = allowed; maybePrompt(); });
        }
    }

    void start() {
        if (started || destroyed) return;
        started = true;
        worker.execute(this::cleanupCache);
        if (!supported()) { state = "unsupported"; message = BuildConfig.DEBUG ? "调试版不覆盖更新，请使用正式版" : "更新下载源尚未启用"; publish(); return; }
        checkNow(false);
    }

    private void cleanupCache() {
        directory.mkdirs();
        partial.delete();
        try {
            if (apk.isFile()) {
                PackageInfo info = activity.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
                if (info == null || info.versionCode <= BuildConfig.VERSION_CODE
                        || System.currentTimeMillis() - apk.lastModified() > UpdatePolicy.APK_RETENTION) apk.delete();
                Manifest target = latest;
                if (apk.isFile() && target != null && apk.length() == target.bytes && info != null && info.versionCode == target.code) {
                    try {
                        if (!hash(apk).equals(target.sha256)) throw new IOException("安装包完整性校验失败");
                        verifyArchive(target, apk);
                        verifiedApkCode = target.code;
                        activity.runOnUiThread(() -> {
                            if (destroyed || latest != target || verifiedApkCode != target.code) return;
                            state = "ready"; downloaded = target.bytes; message = "更新包已验证，可继续安装"; publish();
                        });
                    } catch (Exception invalid) { apk.delete(); }
                }
            }
        } finally {
            activity.runOnUiThread(() -> {
                cacheCheckComplete = true;
                if (pendingInstallResume && !destroyed && host.foreground()) {
                    pendingInstallResume = false;
                    resume();
                }
            });
        }
    }

    private void checkNow(boolean manual) {
        if (destroyed || !started || !host.trusted() || !supported()) return;
        if (manual && checking && host.foreground()) { manualPrompt = true; return; }
        boolean busy = downloading || checking || dialog != null || "installing".equals(state) || preferences.getBoolean("waiting_permission", false) || preferences.getBoolean("waiting_installer", false) || promptCheckPending || downloadPending;
        long now = System.currentTimeMillis();
        // Record attempts (including manual and failed checks), not just successes.
        long lastAttempt = Math.max(preferences.getLong("last_attempt", 0), preferences.getLong("last_auto_attempt", 0));
        if (!UpdatePolicy.shouldCheck(host.foreground(), busy, manual, now, lastAttempt)) return;
        preferences.edit().putLong("last_attempt", now).remove("last_auto_attempt").apply();
        checking = true; manualPrompt = manual; state = "checking"; message = "正在检查更新…"; publish();
        final int epoch = generation.incrementAndGet();
        final String selectedProxy = proxy;
        final Manifest known = latest;
        final int knownCode = known == null ? BuildConfig.VERSION_CODE : known.code;
        final int fence = preferences.getInt("rollback_fence", 0);
        worker.execute(() -> {
            Manifest result = null;
            boolean authoritative = false;
            String error = "暂时无法连接更新服务，请稍后重试";
            String origin = UpdatePolicy.manifestUrl() + "?check=" + now;
            String recent = recentRoute("manifest", selectedProxy);
            UpdateTransport.Guard guard = () -> ensureValid(epoch);
            UpdateTransport.Work<CheckResult> read = attempt -> {
                boolean direct = attempt.source.equals(origin);
                Manifest candidate = new Manifest(new JSONObject(readManifest(attempt)), activity.getPackageName());
                if (!UpdatePolicy.acceptsCatalog(candidate.code, BuildConfig.VERSION_CODE, knownCode, fence, direct))
                    throw new IOException("更新镜像尚未刷新");
                if (known != null && candidate.code == known.code &&
                        (!candidate.name.equals(known.name) || candidate.bytes != known.bytes ||
                        !candidate.sha256.equals(known.sha256) || candidate.minSdk != known.minSdk))
                    throw new IOException("同一版本的更新信息不一致");
                // A mirror cannot withdraw a known compatible update. The direct
                // catalog is authoritative when mirror results are stale/incompatible.
                if (!direct && known != null && UpdatePolicy.compatibleUpdate(known.code, known.minSdk,
                        BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT) && candidate.minSdk > Build.VERSION.SDK_INT)
                    throw new IOException("需要官方直连确认版本兼容性");
                return new CheckResult(candidate, direct);
            };
            int count = UpdatePolicy.sources(origin, selectedProxy).length, index = 0;
            try {
                for (List<String> batch : UpdateRoutes.batches(origin, selectedProxy, recent)) {
                    ensureValid(epoch);
                    boolean direct = batch.get(0).equals(origin);
                    publishAttempt("检查更新", index, count, direct, epoch, false);
                    index += batch.size();
                    try {
                        List<UpdateTransport.Result<CheckResult>> accepted;
                        if (batch.size() == 1) accepted = Collections.singletonList(
                                transport.request(batch.get(0), guard, UpdateRoutes.MANIFEST_MS, read));
                        else accepted = transport.batch(batch, guard, UpdateRoutes.MANIFEST_MS, true, read);
                        if (!accepted.isEmpty()) {
                            UpdateTransport.Result<CheckResult> winner = accepted.get(0);
                            result = winner.value.manifest;
                            authoritative = winner.value.direct;
                            rememberRoute("manifest", origin, winner.source, epoch);
                            break;
                        }
                    } catch (Exception failure) { ensureValid(epoch); error = friendly(failure); }
                }
            } catch (Exception cancelled) { if (!valid(epoch)) return; error = friendly(cancelled); }
            if (result == null) error = UpdatePolicy.failedRoutes(selectedProxy, error);
            final Manifest response = result;
            final boolean direct = authoritative;
            final String failure = error;
            activity.runOnUiThread(() -> {
                if (!valid(epoch)) return;
                checking = false;
                if (response == null) {
                    if (hasCompatibleUpdate()) {
                        state = verifiedApkCode == latest.code ? "ready" : "available"; message = "检查失败，保留已发现的新版本 " + latest.name + "：" + failure;
                    } else { state = "error"; message = "检查失败：" + failure; }
                    publish(); maybePrompt(); return;
                }
                latest = response;
                preferences.edit().putString("manifest", response.json.toString())
                        .putInt("rollback_fence", UpdatePolicy.nextRollbackFence(fence, knownCode, response.code, direct)).apply();
                if (response.minSdk > Build.VERSION.SDK_INT) { state = "incompatible"; message = "新版本需要更高版本的 Android"; }
                else if (response.code > BuildConfig.VERSION_CODE && verifiedApkCode == response.code) { state = "ready"; message = "更新包已验证，可继续安装"; }
                else if (response.code > BuildConfig.VERSION_CODE) { state = "available"; message = "发现新版本 " + response.name; }
                else { state = "current"; message = "已是最新版本"; }
                publish(); maybePrompt();
            });
        });
    }

    private static final class CheckResult {
        final Manifest manifest;
        final boolean direct;
        CheckResult(Manifest manifest, boolean direct) { this.manifest = manifest; this.direct = direct; }
    }

    private void publishAttempt(String operation, int index, int count, boolean direct, int epoch, boolean download) {
        String route = UpdatePolicy.attemptMessage(operation, index, count, direct);
        activity.runOnUiThread(() -> {
            if (!valid(epoch) || (download ? !downloading : !checking)) return;
            if (download) downloaded = 0;
            message = route;
            publish();
            if (download && progress != null) { progress.setIndeterminate(true); progress.setProgress(0); }
            if (download && progressText != null) progressText.setText(text(message));
        });
    }

    private String recentRoute(String kind, String selected) {
        return UpdateRoutes.recent(preferences.getString("update_route_" + kind, ""),
                preferences.getLong("update_route_time_" + kind, 0), System.currentTimeMillis(), selected);
    }

    private void rememberRoute(String kind, String origin, String source, int epoch) throws IOException {
        ensureValid(epoch);
        preferences.edit().putString("update_route_" + kind, UpdateRoutes.prefix(origin, source))
                .putLong("update_route_time_" + kind, System.currentTimeMillis()).apply();
    }

    private String readManifest(UpdateTransport.Attempt attempt) throws Exception {
        HttpURLConnection request = attempt.open();
        try (InputStream stream = attempt.stream(request); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = stream.read(buffer)) != -1) {
                attempt.check();
                if (output.size() + count > 65536) throw new IOException("版本信息超过大小限制");
                output.write(buffer, 0, count);
            }
            attempt.check();
            return output.toString("UTF-8");
        }
    }

    private void checkPackageLength(HttpURLConnection request, long expected) throws IOException {
        String length = request.getHeaderField("Content-Length");
        if (length != null && Long.parseLong(length) != expected) throw new IOException("安装包大小不匹配");
    }

    private Boolean probePackage(UpdateTransport.Attempt attempt, Manifest target) throws Exception {
        HttpURLConnection request = attempt.open();
        checkPackageLength(request, target.bytes);
        try (InputStream stream = attempt.stream(request)) {
            try { UpdateRoutes.requireApkPrefix(stream, target.bytes); }
            finally { attempt.endProbeResponse(); }
        }
        attempt.check();
        return true;
    }

    private boolean canShow() {
        return !destroyed && host.foreground() && host.trusted() && promptAllowed
                && !activity.isFinishing() && !activity.isDestroyed() && dialog == null;
    }

    private void maybePrompt() {
        if (!"available".equals(state) || !hasCompatibleUpdate() || !canShow() || promptCheckPending || downloadPending) return;
        if (!UpdatePolicy.shouldNotify(latest.code, preferences.getInt("dismissed_code", 0), preferences.getBoolean("notified_" + latest.code, false), manualPrompt)) return;
        final Manifest target = latest;
        promptCheckPending = true;
        host.allowPrompt(manualPrompt, allowed -> {
            promptCheckPending = false;
            if (!allowed || !canShow() || target != latest || !"available".equals(state)) return;
            manualPrompt = false;
            AlertDialog prompt = new AlertDialog.Builder(activity, Appearance.light(activity) ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert).setTitle(text("发现新版本 ") + target.name)
                .setMessage((target.notes.isEmpty() ? text("My Music+ 有新版本可以安装。") : target.notes) + text("\n\n覆盖升级保留账号和记录。"))
                .setNegativeButton(text("稍后"), (d, which) -> defer(target))
                .setPositiveButton(text("立即更新"), (d, which) -> beginDownload(target)).create();
            prompt.setOnCancelListener(d -> defer(target));
            show(prompt, AlertDialog.BUTTON_NEGATIVE);
            preferences.edit().putBoolean("notified_" + target.code, true).apply();
        });
    }

    private void defer(Manifest target) {
        preferences.edit().putBoolean("notified_" + target.code, true).apply();
    }

    private void show(AlertDialog next, int focusButton) {
        dialog = next;
        next.setOnShowListener(d -> next.getButton(focusButton).requestFocus());
        next.setOnDismissListener(d -> {
            if (dialog == next) dialog = null;
            if (!destroyed) host.restoreFocus();
        });
        next.show();
    }

    private void beginDownload(Manifest target) {
        // The confirmation is dismissed by Android after its click listener returns.
        if(downloadPending || downloading || target != latest || !hasCompatibleUpdate())return;
        downloadPending = true;
        activity.getWindow().getDecorView().post(() -> {
            downloadPending = false;
            if (destroyed || downloading || target != latest || !hasCompatibleUpdate()) return;
            if (dialog != null) { AlertDialog old = dialog; dialog = null; old.dismiss(); }
            downloading = true; downloaded = 0; state = "downloading"; message = "正在下载 " + target.name; publish();
            final int epoch = generation.incrementAndGet();
            showDownloadProgress();
            final String selectedProxy=proxy;
            worker.execute(() -> download(target, selectedProxy, epoch));
        });
    }

    private void showDownloadProgress() {
        LinearLayout panel = new LinearLayout(activity); panel.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        panel.setPadding(padding, padding, padding, padding);
        progressText = new TextView(activity); progressText.setText(text("正在连接下载服务…")); progressText.setTextSize(17);
        progress = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100); progress.setIndeterminate(true);
        panel.addView(progressText); panel.addView(progress, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog next = new AlertDialog.Builder(activity, Appearance.light(activity) ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert).setTitle(text("下载更新")).setView(panel)
                .setNegativeButton(text("取消"), (d, which) -> cancelDownload()).create();
        next.setOnCancelListener(d -> cancelDownload());
        show(next, AlertDialog.BUTTON_NEGATIVE);
    }

    private void download(Manifest target, String selectedProxy, int epoch) {
        try {
            ensureValid(epoch);
            directory.mkdirs();
            // An invalid cached archive is not a network failure. Discard it and
            // try the real routes instead of stopping before the first attempt.
            if (apk.isFile()) {
                try {
                    if (apk.length() == target.bytes && hash(apk).equals(target.sha256)) {
                        verifyArchive(target, apk);
                        ensureValid(epoch);
                        completed(target, epoch); return;
                    }
                } catch (Exception invalidCache) { ensureValid(epoch); }
            }
            apk.delete();
            String recent = recentRoute("apk", selectedProxy);
            UpdateTransport.Guard guard = () -> ensureValid(epoch);
            String error = "下载暂时不可用";
            int index = 0, count = UpdatePolicy.sources(target.url, selectedProxy).length;
            for (List<String> batch : UpdateRoutes.batches(target.url, selectedProxy, recent)) {
                ensureValid(epoch);
                List<String> sources = new ArrayList<>();
                int batchIndex = index;
                index += batch.size();
                if (batch.size() == 1 && UpdateRoutes.directOrPreferred(target.url, selectedProxy, recent, batch.get(0))) {
                    sources.add(batch.get(0));
                } else {
                    publishAttempt("检测可用更新线路", batchIndex, count, false, epoch, true);
                    try {
                        List<UpdateTransport.Result<Boolean>> probed = transport.batch(batch, guard,
                                UpdateRoutes.FIRST_BYTE_MS, false, attempt -> probePackage(attempt, target));
                        for (UpdateTransport.Result<Boolean> item : probed) sources.add(item.source);
                    } catch (Exception failure) { ensureValid(epoch); error = friendly(failure); }
                }
                for (String source : sources) {
                    ensureValid(epoch);
                    partial.delete();
                    boolean direct = source.equals(target.url);
                    int sourceIndex = batchIndex + batch.indexOf(source);
                    publishAttempt("下载安装包", sourceIndex, count, direct, epoch, true);
                    try {
                        transport.request(source, guard, 0, attempt -> {
                            HttpURLConnection request = attempt.open();
                            checkPackageLength(request, target.bytes);
                            try (InputStream stream = attempt.stream(request)) {
                                UpdateFiles.copyChecked(stream, partial, target.bytes, target.sha256, new UpdateFiles.Monitor() {
                                    private long lastProgress;
                                    private final UpdateRoutes.SpeedWindow speed = new UpdateRoutes.SpeedWindow();
                                    public void check() throws IOException { attempt.check(); }
                                    public void progress(long bytes) throws IOException {
                                        long now = android.os.SystemClock.elapsedRealtime();
                                        speed.received(bytes, now);
                                        if (now - lastProgress > 250) { updateProgress(bytes, target.bytes, epoch); lastProgress = now; }
                                    }
                                });
                            }
                            ensureValid(epoch);
                            verifyArchive(target, partial);
                            return true;
                        });
                        ensureValid(epoch);
                        if (!partial.renameTo(apk)) throw new IOException("无法保存更新安装包");
                        rememberRoute("apk", target.url, source, epoch);
                        completed(target, epoch);
                        return;
                    } catch (Exception failure) { partial.delete(); ensureValid(epoch); error = friendly(failure); }
                }
            }
            throw new IOException(error);
        } catch (Exception failure) {
            partial.delete();
            apk.delete();
            final String text = UpdatePolicy.failedRoutes(selectedProxy, friendly(failure));
            activity.runOnUiThread(() -> {
                if (!valid(epoch)) return;
                downloading = false; dismissDialog(); state = "error"; message = "下载失败：" + text; publish();
                showFailure(message);
            });
        }
    }

    private void completed(Manifest target, int epoch) {
        activity.runOnUiThread(() -> {
            if (!valid(epoch)) return;
            downloading = false; downloaded = target.bytes; verifiedApkCode = target.code; state = "ready"; message = "安装包已验证，可以安装";
            latest = target; dismissDialog(); publish();
            if (host.foreground() && host.trusted()) host.allowPrompt(true, allowed -> { if (allowed && canShow() && target == latest && "ready".equals(state)) launchInstaller(target); });
        });
    }

    private void updateProgress(long bytes, long total, int epoch) {
        activity.runOnUiThread(() -> {
            if (!valid(epoch) || !downloading) return;
            downloaded = bytes; publish();
            if (progress != null) { progress.setIndeterminate(false); progress.setProgress((int) (bytes * 100 / total)); }
            if (progressText != null) progressText.setText(String.format(java.util.Locale.ROOT,
                    text("已下载 %1$.1f / %2$.1f MB · %3$d%%"), bytes / 1048576.0, total / 1048576.0, bytes * 100 / total));
        });
    }

    private void verifyArchive(Manifest target, File file) throws Exception {
        PackageManager manager = activity.getPackageManager();
        PackageInfo archive = manager.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNATURES);
        PackageInfo installed = manager.getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNATURES);
        if (archive == null || !UpdatePolicy.matchingArchive(installed.packageName, installed.versionCode,
                archive.packageName, archive.versionCode, archive.versionName, target.code, target.name,
                signerHashes(installed.signatures), signerHashes(archive.signatures)))
            throw new IOException("安装包的应用、版本或签名不匹配，已停止安装");
        if (Build.VERSION.SDK_INT >= 24 && archive.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT)
            throw new IOException("设备 Android 版本不满足安装要求");
    }

    private String[] signerHashes(Signature[] signatures) throws Exception {
        if (signatures == null) return new String[0];
        String[] result = new String[signatures.length];
        for (int i = 0; i < signatures.length; i++) result[i] = UpdatePolicy.hex(MessageDigest.getInstance("SHA-256").digest(signatures[i].toByteArray()));
        return result;
    }

    private String hash(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[32768]; int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return UpdatePolicy.hex(digest.digest());
    }

    private void launchInstaller(Manifest target) {
        if (!apk.isFile() || apk.length() != target.bytes || verifiedApkCode != target.code || destroyed) return;
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            showInstallPermission(target, "请允许 My Music+ 安装更新。授权返回后会自动继续安装。");
            return;
        }
        try {
            rememberInstallHandoff(target, "view");
            launchViewInstaller();
            state = "installing"; message = "已打开系统安装器，请完成系统确认"; publish();
        } catch (Exception viewFailure) {
            launchSessionInstaller(target, "普通安装入口失败：" + friendly(viewFailure));
        }
    }

    private void launchSessionInstaller(Manifest target, String reason) {
        if (!apk.isFile() || apk.length() != target.bytes || verifiedApkCode != target.code || destroyed) return;
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            showInstallPermission(target, "请先允许 My Music+ 安装更新，再使用备用安装流程。");
            return;
        }
        rememberInstallHandoff(target, "session");
        state = "installing"; message = "正在准备备用系统安装入口…"; publish();
        worker.execute(() -> {
            try {
                installWithPackageInstaller(target);
            } catch (Exception sessionFailure) {
                preferences.edit().putBoolean("waiting_installer", false)
                        .putInt("install_status", PackageInstaller.STATUS_FAILURE)
                        .putString("install_message", "系统安装器启动失败：" + friendly(sessionFailure)).apply();
                activity.runOnUiThread(() -> {
                    if (!destroyed && latest == target) showInstallRecovery(target,
                            reason + "\n备用安装入口失败：" + friendly(sessionFailure));
                });
            }
        });
    }

    void resume() {
        if (destroyed) return;
        int targetCode = preferences.getInt("install_target_code", 0);
        if (targetCode <= 0) { publish(); if(started) activity.getWindow().getDecorView().post(() -> { checkNow(false); maybePrompt(); }); return; }
        if (BuildConfig.VERSION_CODE >= targetCode) {
            clearInstallHandoff();
            state = "current"; message = "更新已安装"; publish(); return;
        }
        Manifest target = latest != null && latest.code == targetCode ? latest : null;
        if (target == null || !apk.isFile() || apk.length() != target.bytes) {
            preferences.edit().putBoolean("waiting_permission", false).putBoolean("waiting_installer", false).apply();
            message = "已下载的更新包不可用，请重新检查更新"; publish(); return;
        }
        if (!cacheCheckComplete || verifiedApkCode != target.code) {
            pendingInstallResume = true;
            return;
        }
        if (preferences.getBoolean("waiting_permission", false)) {
            preferences.edit().putBoolean("waiting_permission", false).apply();
            if (Build.VERSION.SDK_INT < 26 || activity.getPackageManager().canRequestPackageInstalls()) {
                launchInstaller(target);
            } else {
                showInstallRecovery(target, "安装权限尚未开启。已验证的安装包仍保留，可继续授权或重试。");
            }
            return;
        }
        if (preferences.getBoolean("waiting_installer", false)) {
            int status = preferences.getInt("install_status", Integer.MIN_VALUE);
            String detail = preferences.getString("install_message", "");
            preferences.edit().putBoolean("waiting_installer", false).remove("install_status").remove("install_message").apply();
            String reason = status == Integer.MIN_VALUE || status == PackageInstaller.STATUS_PENDING_USER_ACTION
                    ? "系统安装尚未完成。安装包已保留，可再次打开安装界面。"
                    : UpdateInstallStatus.message(status, detail);
            showInstallRecovery(target, reason);
            return;
        }
        consumeInstallerResult();
        publish();
    }

    private void handleInstallResult(Intent intent) {
        if (intent == null) return;
        int targetCode = intent.getIntExtra(UpdateInstallReceiver.EXTRA_TARGET_CODE, 0);
        int status = intent.getIntExtra(UpdateInstallReceiver.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String detail = intent.getStringExtra(UpdateInstallReceiver.EXTRA_STATUS_MESSAGE);
        if (targetCode <= 0 || status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                state = "installing"; message = "等待系统确认安装…"; publish();
            }
            return;
        }
        handleTerminalInstallResult(targetCode, status, detail);
    }

    private void consumeInstallerResult() {
        int status = preferences.getInt("install_status", Integer.MIN_VALUE);
        if (status == Integer.MIN_VALUE) return;
        int targetCode = preferences.getInt("install_target_code", 0);
        String detail = preferences.getString("install_message", "");
        preferences.edit().remove("install_status").remove("install_message").putBoolean("waiting_installer", false).apply();
        handleTerminalInstallResult(targetCode, status, detail);
    }

    private void handleTerminalInstallResult(int targetCode, int status, String detail) {
        if (status == PackageInstaller.STATUS_SUCCESS) {
            clearInstallHandoff(); state = "current"; message = "更新已安装"; publish(); return;
        }
        if (latest == null || latest.code != targetCode) return;
        state = "ready";
        message = "安装未完成，已保留验证过的安装包";
        publish();
        if (host.foreground() && !destroyed) showInstallRecovery(latest, UpdateInstallStatus.message(status, detail));
    }

    private void showInstallPermission(Manifest target, String explanation) {
        AlertDialog permission = new AlertDialog.Builder(activity, Appearance.light(activity) ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert).setTitle(text("允许安装更新"))
                .setMessage(text(explanation))
                .setNegativeButton(text("稍后"), null)
                .setPositiveButton(text("去设置"), (d, which) -> openInstallPermissionSettings(target))
                .create();
        show(permission, AlertDialog.BUTTON_NEGATIVE);
    }

    private void openInstallPermissionSettings(Manifest target) {
        preferences.edit().putInt("install_target_code", target.code)
                .putString("manifest", target.json.toString()).putBoolean("waiting_permission", true)
                .putBoolean("waiting_installer", false).apply();
        try {
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName())));
        } catch (Exception specificFailure) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + activity.getPackageName())));
            } catch (Exception fallbackFailure) {
                preferences.edit().putBoolean("waiting_permission", false).apply();
                showInstallRecovery(target, "设备无法打开安装权限设置。请在系统设置中允许此应用安装未知来源应用后，回到这里继续安装。");
            }
        }
    }

    private void showInstallRecovery(Manifest target, String explanation) {
        preferences.edit().putBoolean("waiting_installer", false).remove("install_status").remove("install_message").apply();
        state = "ready"; message = "安装未完成，已保留验证过的安装包"; publish();
        if (!host.foreground() || destroyed || dialog != null) return;
        AlertDialog.Builder retry = new AlertDialog.Builder(activity, Appearance.light(activity) ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert).setTitle(text("继续安装 ") + target.name)
                .setMessage(text(explanation) + text("\n\n已校验的安装包仍保留，可以重试安装。"))
                .setNegativeButton(text("稍后"), null)
                .setPositiveButton(text("继续安装"), (d, which) -> launchInstaller(target));
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            retry.setNeutralButton(text("去设置"), (d, which) -> openInstallPermissionSettings(target));
        } else {
            retry.setNeutralButton(text("备用方式"), (d, which) -> launchSessionInstaller(target, explanation));
        }
        show(retry.create(), AlertDialog.BUTTON_POSITIVE);
    }

    private void rememberInstallHandoff(Manifest target, String mode) {
        preferences.edit().putInt("install_target_code", target.code)
                .putString("install_mode", mode).putInt("install_status", Integer.MIN_VALUE)
                .putString("install_message", "").putString("manifest", target.json.toString())
                .putBoolean("waiting_permission", false).putBoolean("waiting_installer", true).apply();
    }

    private void clearInstallHandoff() {
        preferences.edit().remove("install_target_code").remove("install_mode")
                .remove("install_status").remove("install_message")
                .putBoolean("waiting_permission", false).putBoolean("waiting_installer", false).apply();
    }

    private void launchViewInstaller() throws Exception {
        Intent install = new Intent(Intent.ACTION_VIEW);
        Uri uri = Uri.parse("content://" + activity.getPackageName() + ".updates/apk");
        install.setDataAndType(uri, "application/vnd.android.package-archive");
        install.setClipData(ClipData.newUri(activity.getContentResolver(), "update", uri));
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        activity.startActivity(install);
    }

    private void installWithPackageInstaller(Manifest target) throws Exception {
        PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(activity.getPackageName());
        params.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        int sessionId = installer.createSession(params);
        boolean committed = false;
        PackageInstaller.Session session = null;
        try {
            session = installer.openSession(sessionId);
            try (InputStream input = new FileInputStream(apk);
                 OutputStream output = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buffer = new byte[32768]; int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                session.fsync(output);
            }
            rememberInstallHandoff(target, "session");
            Intent callback = new Intent(activity, UpdateInstallReceiver.class);
            callback.setAction(UpdateInstallReceiver.ACTION_STATUS);
            callback.setData(Uri.parse("mygo-update://session/" + sessionId));
            callback.putExtra(UpdateInstallReceiver.EXTRA_TARGET_CODE, target.code);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent status = PendingIntent.getBroadcast(activity, sessionId, callback, flags);
            session.commit(status.getIntentSender());
            committed = true;
        } finally {
            if (session != null) {
                try { session.close(); } catch (Exception ignored) { }
            }
            if (!committed) {
                try { installer.abandonSession(sessionId); } catch (Exception ignored) { }
            }
        }
    }

    private void showFailure(String text) {
        if (!host.foreground() || destroyed || dialog != null) return;
        show(new AlertDialog.Builder(activity, Appearance.light(activity) ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert).setTitle(text("更新未完成")).setMessage(text(text))
                .setPositiveButton(text("知道了"), null).create(), AlertDialog.BUTTON_POSITIVE);
    }

    private void cancelDownload() {
        generation.incrementAndGet();
        transport.cancel();
        downloading = false; state = latest == null ? "idle" : "available"; message = "已取消下载";
        if (latest != null) defer(latest);
        publish();
    }

    boolean back() {
        if (dialog == null || !dialog.isShowing()) return false;
        dialog.cancel(); return true;
    }

    private void dismissDialog() {
        if (dialog != null) { AlertDialog old = dialog; dialog = null; old.dismiss(); }
        progress = null; progressText = null;
    }

    private boolean valid(int epoch) { return !destroyed && generation.get() == epoch; }
    private void ensureValid(int epoch) throws IOException { if (!valid(epoch)) throw new IOException("更新操作已取消"); }
    private String friendly(Exception error) {
        if (error instanceof java.net.SocketTimeoutException) return "连接超时，应用会自动尝试其他更新线路";
        if (error instanceof java.net.UnknownHostException) return "无法连接更新服务，应用会自动尝试其他线路";
        if (error instanceof org.json.JSONException) return "更新信息无法读取，请稍后重试";
        String detail = error.getMessage();
        return detail == null ? "网络或文件校验失败" : detail.length() > 240 ? detail.substring(0,240) + "…" : detail;
    }

    private String text(String value) { return UpdateText.get(activity, value); }
    private boolean supported() { return !BuildConfig.DEBUG && BuildConfig.UPDATE_ENABLED && !UpdatePolicy.manifestUrl().isEmpty(); }
    void refreshAppearance() { publish(); }

    private void publish() {
        try {
            JSONObject value = new JSONObject();
            value.put("supported", supported()); value.put("current_version", BuildConfig.VERSION_NAME);
            value.put("current_code", BuildConfig.VERSION_CODE); value.put("state", state); value.put("message", text(message));
            value.put("downloaded", downloaded);
            value.put("proxy", proxy == null ? "auto" : proxy);
            value.put("update_available", hasCompatibleUpdate());
            value.put("release_notes", latest == null ? "" : latest.notes);
            value.put("latest_version", latest == null ? "" : latest.name);
            value.put("latest_code", latest == null ? 0 : latest.code);
            value.put("size", latest == null ? 0 : latest.bytes); snapshot = value.toString();
        } catch (Exception ignored) { /* Keep the last complete status. */ }
    }

    void destroy() {
        destroyed = true; generation.incrementAndGet();
        transport.shutdown();
        if (installResultReceiverRegistered) {
            try { activity.unregisterReceiver(installResultReceiver); } catch (Exception ignored) { }
            installResultReceiverRegistered = false;
        }
        dismissDialog(); worker.shutdownNow();
    }
}
