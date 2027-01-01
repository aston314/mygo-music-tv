package dev.aston.mygo.music.tv;

import java.net.URI;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Arrays;
import java.util.Locale;

/** Rules shared by checking, downloading and the final installer hand-off. */
final class UpdatePolicy {
    static final String REPOSITORY = BuildConfig.UPDATE_REPOSITORY;
    static String manifestUrl() { return BuildConfig.UPDATE_MANIFEST_URL; }
    static final String DEFAULT_PROXY = "https://ghfast.top/";
    // Established update mirrors used in the user's other TV editions.
    // The saved choice still goes first; GitHub is always the final route.
    static final String[] BUILTIN_PROXIES = {
            "https://gh-proxy.com/",
            "https://v4.gh-proxy.org/",
            "https://gh-proxy.org/",
            DEFAULT_PROXY
    };
    static final long MAX_APK_BYTES = 100L * 1024 * 1024;
    static final long CHECK_INTERVAL = 60L * 60 * 1000;
    static final long APK_RETENTION = 24L * 60 * 60 * 1000;

    static boolean automaticCheckDue(long now, long lastAttempt) {
        return lastAttempt <= 0 || lastAttempt > now || now - lastAttempt >= CHECK_INTERVAL;
    }

    static boolean shouldCheck(boolean foreground, boolean busy, boolean manual, long now, long lastAttempt) {
        return foreground && !busy && (manual || automaticCheckDue(now, lastAttempt));
    }

    static boolean compatibleUpdate(int code, int minSdk, int installedCode, int deviceSdk) {
        return code > installedCode && minSdk <= deviceSdk;
    }

    // A mirror may be behind the last accepted manifest. Direct HTTPS can
    // legitimately withdraw a release, but never authorizes an installed downgrade.
    static boolean acceptsCatalog(int candidate, int installed, int known, int rollbackFence, boolean direct) {
        if (candidate < installed) return false;
        if (direct) return true;
        return candidate >= known && (candidate == known || candidate > rollbackFence);
    }

    // Following a confirmed rollback, require direct confirmation for any later
    // mirror response inside the withdrawn version range.
    static int nextRollbackFence(int fence, int known, int candidate, boolean direct) {
        if (direct && candidate < known) return Math.max(fence, known);
        return candidate >= fence ? 0 : fence;
    }

    static boolean shouldNotify(int code, int legacyDismissedCode, boolean notified, boolean manual) {
        return manual || (!notified && code != legacyDismissedCode);
    }

    static String proxyPrefix(String value) {
        if (value == null || value.trim().isEmpty()) return "";
        String text = value.trim();
        URI uri = URI.create(text).normalize();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535)
            throw new IllegalArgumentException("请输入 HTTPS 代理地址，或留空使用 GitHub 直连");
        // Canonicalize host/default HTTPS port and separator to deduplicate
        // preset selections without changing the case-sensitive proxy path.
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort()) + path + "/";
    }

    static String[] sources(String origin) { return sources(origin, null); }
    static String[] sources(String origin, String proxy) {
        String selected = proxy == null ? null : proxyPrefix(proxy);
        // An explicitly empty preference means direct only, not automatic mirrors.
        if ("".equals(selected)) return new String[]{origin};
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        if (selected != null) paths.add(selected + origin);
        for (String preset : BUILTIN_PROXIES) {
            String prefix = proxyPrefix(preset);
            if (!prefix.isEmpty()) paths.add(prefix + origin);
        }
        paths.add(origin);
        return paths.toArray(new String[0]);
    }

    interface Validity { void check() throws IOException; }
    interface Attempt<T> {
        T run(String source, int index, int count, boolean direct) throws Exception;
    }

    /** Both manifest reads and verified APK downloads use exactly one attempt
     * per configured route. Cancellation is checked even after a failed request. */
    static <T> T firstSuccessfulSource(String origin, String proxy, Validity validity, Attempt<T> attempt) throws Exception {
        String[] routes = sources(origin, proxy);
        Exception last = null;
        for (int index = 0; index < routes.length; index++) {
            validity.check();
            try {
                T value = attempt.run(routes[index], index, routes.length, routes[index].equals(origin));
                validity.check();
                return value;
            } catch (Exception failure) {
                validity.check();
                last = failure;
            }
        }
        validity.check();
        throw last == null ? new IOException("暂时无法连接更新服务") : last;
    }

    static String attemptMessage(String operation, int index, int count, boolean direct) {
        if (direct) return (count > 1 ? "其他代理均未成功，" : "") + "正在通过 GitHub 直连" + operation + "…";
        return "正在通过代理 " + (index + 1) + "/" + (count - 1) + " " + operation + "…";
    }

    static String failedRoutes(String proxy, String error) {
        return proxy != null && proxyPrefix(proxy).isEmpty() ? "GitHub 直连失败：" + error
                : "所有更新线路均失败（含 GitHub 直连）：" + error;
    }

    static void validate(String packageName, int code, String name, int minSdk, long bytes,
                         String sha256, String download, String installedPackage, int installedCode, String installedName) {
        if (code < installedCode || code == installedCode && !installedName.equals(name))
            throw new IllegalArgumentException("更新信息尚未刷新或版本不一致，请稍后重试");
        if (!installedPackage.equals(packageName) || code <= 0 || name == null
                || !name.matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.-]+)?")
                || minSdk < 23 || bytes <= 0 || bytes > MAX_APK_BYTES
                || sha256 == null || !sha256.matches("[a-fA-F0-9]{64}"))
            throw new IllegalArgumentException("版本信息不完整或不匹配");
        URI uri = URI.create(download);
        String path = uri.getRawPath();
        String prefix = "/" + REPOSITORY + "/releases/download/v" + name + "/";
        if (!"https".equals(uri.getScheme()) || !"github.com".equals(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getPort() != -1
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || path == null || !path.equals(prefix + "mygo-music-tv-" + name + ".apk"))
            throw new IllegalArgumentException("安装包地址不是 My Music+ 公开发行文件");
    }

    static boolean matchingArchive(String installedPackage, int installedCode, String archivePackage,
                                   int archiveCode, String archiveName, int expectedCode, String expectedName,
                                   String[] installedSigners, String[] archiveSigners) {
        if (!installedPackage.equals(archivePackage) || archiveCode <= installedCode
                || archiveCode != expectedCode || !expectedName.equals(archiveName)
                || installedSigners == null || archiveSigners == null
                || installedSigners.length == 0 || installedSigners.length != archiveSigners.length) return false;
        String[] left = installedSigners.clone(), right = archiveSigners.clone();
        Arrays.sort(left); Arrays.sort(right);
        return Arrays.equals(left, right);
    }

    static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }
}
