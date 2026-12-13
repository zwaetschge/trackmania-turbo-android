package ch.plum.tmturbo.recomp;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Manages two Vulkan driver slots inside app-private storage (files/drivers/):
 *  1. On-demand Droid-Deck/Drivers DD-Turnip-Emu (files/drivers/dd-turnip-<ver>/),
 *     verified via SHA-256 and preserving meta.json, NOTICE, and LICENSES/.
 *  2. User-imported custom Adrenotools .zip or arm64-v8a .so (files/drivers/custom/).
 * Performs pre-flight meta.json minApi, ELF64 AArch64, and PT_LOAD page-size checks.
 */
final class VulkanDriverManager {
    private static final String META_FILE = "driver_meta.json";
    private static final int ELF_MACHINE_AARCH64 = 183; // 0xB7
    private static final long MAX_IMPORT_BYTES = 128L * 1024L * 1024L;

    static final String PREF_DD_VER  = "vk_dd_ver";
    static final String PREF_DD_NAME = "vk_dd_name";
    static final String PREF_DD_DESC = "vk_dd_desc";
    static final String PREF_DD_DIR  = "vk_dd_dir";
    static final String PREF_DD_LIB  = "vk_dd_lib";

    private static final String DD_LATEST_API = "https://api.github.com/repos/Droid-Deck/Drivers/releases/latest";
    private static final String DD_FALLBACK_VER = "v1.5.0";
    private static final String DD_FALLBACK_ZIP =
            "https://github.com/Droid-Deck/Drivers/releases/download/DD-Turnip-v1.5.0/DD-Turnip-Emu-v1.5.0.zip";
    private static final String DD_FALLBACK_SHA =
            "https://github.com/Droid-Deck/Drivers/releases/download/DD-Turnip-v1.5.0/DD-Turnip-Emu-v1.5.0.zip.sha256";

    interface ProgressCallback {
        void onProgress(String message, int percent);
    }

    static final class DriverInfo {
        final String name;
        final String version;
        final String description;
        final String libraryName;
        final File dir;
        final File libraryFile;

        DriverInfo(String name, String version, String description, String libraryName, File dir) {
            this.name = name;
            this.version = version;
            this.description = description;
            this.libraryName = libraryName;
            this.dir = dir;
            this.libraryFile = new File(dir, libraryName);
        }
    }

    static final class ImportResult {
        final boolean ok;
        final String message;
        final DriverInfo info;

        ImportResult(boolean ok, String message, DriverInfo info) {
            this.ok = ok;
            this.message = message;
            this.info = info;
        }
    }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final File driversRoot;
    private final File customDir;

    VulkanDriverManager(Context ctx, SharedPreferences prefs) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.driversRoot = new File(this.ctx.getFilesDir(), "drivers");
        this.customDir = new File(driversRoot, "custom");
    }

    /* ---- On-demand Droid-Deck/Drivers DD-Turnip-Emu slot ---- */

    DriverInfo getDdTurnip() {
        String dir = prefs.getString(PREF_DD_DIR, "");
        String lib = prefs.getString(PREF_DD_LIB, "");
        if (dir.isEmpty() || lib.isEmpty() || lib.contains("/") || lib.contains("..")) return null;
        File d = new File(dir);
        File so = new File(d, lib);
        if (!so.isFile() || so.length() < 64) return null;
        String ver = prefs.getString(PREF_DD_VER, "");
        String name = prefs.getString(PREF_DD_NAME, "DD-Turnip-Emu");
        String desc = prefs.getString(PREF_DD_DESC, ver);
        return new DriverInfo(name, ver, desc, lib, d);
    }

    boolean hasDdTurnip() { return getDdTurnip() != null; }

    /* ---- User-imported Custom driver slot ---- */

    DriverInfo getInstalled() {
        File meta = new File(customDir, META_FILE);
        if (!meta.isFile()) return null;
        try {
            JSONObject obj = new JSONObject(readUtf8(meta));
            String name = obj.optString("name", "").trim();
            String lib = obj.optString("libraryName", "").trim();
            String relDir = obj.optString("relDir", "").trim();
            if (lib.isEmpty() || lib.contains("/") || lib.contains("..")) return null;
            File d = relDir.isEmpty() ? customDir : new File(customDir, relDir);
            File so = new File(d, lib);
            if (!so.isFile() || so.length() < 64) return null;
            if (name.isEmpty()) name = lib;
            return new DriverInfo(name, "", "", lib, d);
        } catch (Exception ignored) {
            return null;
        }
    }

    boolean hasInstalled() { return getInstalled() != null; }

    boolean remove() { return deleteRecursive(customDir); }

    static void clearBootPendingMarker(File userDir) {
        if (userDir == null) return;
        try {
            File m = new File(userDir, ".vk_boot_pending");
            if (m.exists()) m.delete();
        } catch (Exception ignored) { }
    }

    static String consumeBootFallbackNotice(File userDir) {
        if (userDir == null) return null;
        File f = new File(userDir, ".vk_boot_fallback");
        if (!f.isFile()) return null;
        String name = "";
        try { name = readUtf8(f).trim(); } catch (Exception ignored) { }
        f.delete();
        return name.isEmpty() ? "Turnip" : name;
    }

    /** Downloads latest DD-Turnip-Emu .zip + .sha256 from Droid-Deck/Drivers, verifies digest, and installs. */
    ImportResult downloadLatestDroidDeckTurnip(File userDir, ProgressCallback cb) {
        File tmpZip = new File(ctx.getCacheDir(), "dd_turnip_dl.zip");
        File stageDir = new File(ctx.getFilesDir(), "drivers_dd_staging");
        try {
            if (cb != null) cb.onProgress(S.t(R.string.driver_dd_downloading), 0);
            String zipUrl = null;
            String shaUrl = null;
            String assetName = null;
            String versionTag = null;

            try {
                String json = httpGetText(DD_LATEST_API, 15000);
                JSONObject rel = new JSONObject(json);
                String tagName = rel.optString("tag_name", "").trim();
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        String n = a.optString("name", "");
                        String u = a.optString("browser_download_url", "");
                        if (n.startsWith("DD-Turnip-Emu-") && n.endsWith(".zip")) {
                            assetName = n;
                            zipUrl = u;
                        } else if (n.startsWith("DD-Turnip-Emu-") && n.endsWith(".zip.sha256")) {
                            shaUrl = u;
                        }
                    }
                }
                if (zipUrl != null && !tagName.isEmpty()) {
                    versionTag = tagName.replace("DD-Turnip-", "");
                    if (!versionTag.startsWith("v")) versionTag = "v" + versionTag;
                }
            } catch (Exception ignored) {
                // Fall back to pinned known-good release URL on API rate limits or transient errors.
            }

            if (zipUrl == null) {
                zipUrl = DD_FALLBACK_ZIP;
                shaUrl = DD_FALLBACK_SHA;
                assetName = "DD-Turnip-Emu-" + DD_FALLBACK_VER + ".zip";
                versionTag = DD_FALLBACK_VER;
            }
            if (versionTag == null || versionTag.isEmpty()) versionTag = extractVersionFromName(assetName);
            if (shaUrl == null) shaUrl = zipUrl + ".sha256";

            String expectedSha = null;
            try {
                String shaTxt = httpGetText(shaUrl, 15000);
                expectedSha = parseSha256Token(shaTxt);
            } catch (Exception ignored) { }

            String actualSha = httpDownloadFile(zipUrl, tmpZip, assetName, cb);
            if (expectedSha != null && !expectedSha.equalsIgnoreCase(actualSha)) {
                return new ImportResult(false, S.t(R.string.driver_dd_err_sha256), null);
            }

            if (cb != null) cb.onProgress(S.f(R.string.driver_dd_verifying, assetName), 95);
            deleteRecursive(stageDir);
            if (!stageDir.mkdirs()) {
                return new ImportResult(false, S.f(R.string.driver_import_failed, "mkdir staging"), null);
            }

            ExtractedPackage pkg = extractDriverZip(tmpZip, stageDir, assetName);
            if (!pkg.ok) {
                return new ImportResult(false, pkg.error, null);
            }

            String cleanVer = sanitizeDirToken(pkg.version != null && !pkg.version.isEmpty() ? pkg.version : versionTag);
            driversRoot.mkdirs();
            File dstDir = new File(driversRoot, "dd-turnip-" + cleanVer);
            deleteRecursive(dstDir);
            if (!stageDir.renameTo(dstDir)) {
                copyDir(stageDir, dstDir);
                deleteRecursive(stageDir);
            }

            // Prune older dd-turnip-* versions after new install succeeds.
            File[] siblings = driversRoot.listFiles();
            if (siblings != null) {
                for (File f : siblings) {
                    if (f.isDirectory() && f.getName().startsWith("dd-turnip-") && !f.equals(dstDir)) {
                        deleteRecursive(f);
                    }
                }
            }

            File finalTarget = new File(dstDir, pkg.targetRelPath);
            finalTarget.setReadable(true, false);
            finalTarget.setExecutable(true, false);
            File finalDir = finalTarget.getParentFile() != null ? finalTarget.getParentFile() : dstDir;
            String finalLib = finalTarget.getName();
            String verShort = versionTag != null && !versionTag.isEmpty() ? versionTag : cleanVer;
            String desc = (pkg.description != null && !pkg.description.isEmpty())
                    ? pkg.description
                    : (pkg.driverVersion != null && !pkg.driverVersion.isEmpty() ? pkg.driverVersion : verShort);

            prefs.edit()
                    .putString(PREF_DD_VER, verShort)
                    .putString(PREF_DD_NAME, pkg.driverName)
                    .putString(PREF_DD_DESC, desc)
                    .putString(PREF_DD_DIR, finalDir.getAbsolutePath())
                    .putString(PREF_DD_LIB, finalLib)
                    .apply();
            clearBootPendingMarker(userDir);

            DriverInfo info = getDdTurnip();
            return new ImportResult(true, S.f(R.string.driver_dd_installed, pkg.driverName, desc), info);
        } catch (Exception e) {
            return new ImportResult(false, S.f(R.string.driver_dd_err_net, String.valueOf(e.getMessage())), null);
        } finally {
            if (tmpZip.exists()) tmpZip.delete();
            if (stageDir.exists()) deleteRecursive(stageDir);
        }
    }

    ImportResult importUri(Uri uri, File userDir) {
        ContentResolver cr = ctx.getContentResolver();
        String displayName = queryDisplayName(cr, uri);
        if (displayName == null || displayName.isEmpty()) displayName = "custom_driver";

        File stage = new File(ctx.getCacheDir(), "driver_stage_" + System.currentTimeMillis());
        try {
            if (!stage.mkdirs()) {
                return new ImportResult(false, S.f(R.string.driver_import_failed, "mkdir failed"), null);
            }
            File picked = new File(stage, "picked.bin");
            try (InputStream in = cr.openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(picked)) {
                if (in == null) return new ImportResult(false, S.f(R.string.driver_import_failed, "unreadable URI"), null);
                byte[] buf = new byte[65536];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_IMPORT_BYTES) {
                        return new ImportResult(false, S.f(R.string.driver_import_failed, "file too large"), null);
                    }
                    out.write(buf, 0, n);
                }
            }

            byte[] magic = new byte[4];
            try (InputStream in = new FileInputStream(picked)) {
                if (in.read(magic) < 4) {
                    return new ImportResult(false, S.t(R.string.driver_import_invalid), null);
                }
            }

            File outDir = new File(stage, "extracted");
            if (!outDir.mkdirs()) {
                return new ImportResult(false, S.f(R.string.driver_import_failed, "mkdir failed"), null);
            }

            String driverName;
            String libraryName;
            String relDir = "";

            boolean isZip = magic[0] == 'P' && magic[1] == 'K' && (magic[2] == 3 || magic[2] == 5 || magic[2] == 7);
            boolean isElf = magic[0] == 0x7F && magic[1] == 'E' && magic[2] == 'L' && magic[3] == 'F';

            if (isZip) {
                ExtractedPackage pkg = extractDriverZip(picked, outDir, displayName);
                if (!pkg.ok) return new ImportResult(false, pkg.error, null);
                driverName = pkg.driverName;
                int sl = pkg.targetRelPath.lastIndexOf('/');
                if (sl >= 0) {
                    relDir = pkg.targetRelPath.substring(0, sl);
                    libraryName = pkg.targetRelPath.substring(sl + 1);
                } else {
                    libraryName = pkg.targetRelPath;
                }
            } else if (isElf) {
                String elfErr = validateElfFile(picked);
                if (elfErr != null) return new ImportResult(false, elfErr, null);
                String safeName = displayName.replaceAll("[^A-Za-z0-9._-]", "_");
                if (!safeName.toLowerCase(Locale.ROOT).endsWith(".so")) safeName = safeName + ".so";
                if (!safeName.startsWith("lib") && !safeName.startsWith("vulkan.")) safeName = "lib" + safeName;
                libraryName = safeName;
                driverName = stripExtension(displayName);
                File dst = new File(outDir, libraryName);
                try (InputStream in = new FileInputStream(picked)) { copyStream(in, dst); }
            } else {
                return new ImportResult(false, S.t(R.string.driver_import_invalid), null);
            }

            JSONObject metaOut = new JSONObject();
            metaOut.put("name", driverName);
            metaOut.put("libraryName", libraryName);
            metaOut.put("relDir", relDir);
            try (FileOutputStream fo = new FileOutputStream(new File(outDir, META_FILE))) {
                fo.write(metaOut.toString().getBytes(StandardCharsets.UTF_8));
            }

            deleteRecursive(customDir);
            driversRoot.mkdirs();
            if (!outDir.renameTo(customDir)) {
                copyDir(outDir, customDir);
            }
            setSoPermissions(customDir);
            clearBootPendingMarker(userDir);

            DriverInfo info = getInstalled();
            if (info == null) {
                return new ImportResult(false, S.f(R.string.driver_import_failed, "verification failed"), null);
            }
            return new ImportResult(true, S.f(R.string.driver_import_ok, info.name), info);
        } catch (Exception e) {
            return new ImportResult(false, S.f(R.string.driver_import_failed, e.getMessage() != null ? e.getMessage() : e.toString()), null);
        } finally {
            deleteRecursive(stage);
        }
    }

    private static final class ExtractedPackage {
        boolean ok;
        String error;
        String driverName;
        String driverVersion;
        String description;
        String version;
        String targetRelPath;
    }

    /**
     * Extracts .so libraries AND preserves meta.json, NOTICE, and LICENSES/ from an Adrenotools ZIP.
     * Validates meta.json minApi, ELF64 AArch64 header, and PT_LOAD page-size alignment.
     */
    private ExtractedPackage extractDriverZip(File zipFile, File stageDir, String fallbackName) throws Exception {
        ExtractedPackage out = new ExtractedPackage();
        String metaName = null;
        String metaLib = null;
        String metaVer = null;
        String metaDesc = null;
        int metaMinApi = 0;
        List<String> extractedSos = new ArrayList<>();
        String stageCanon = stageDir.getCanonicalPath() + File.separator;

        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry e;
            byte[] buf = new byte[32768];
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String rawName = e.getName().replace('\\', '/');
                while (rawName.startsWith("/")) rawName = rawName.substring(1);
                if (rawName.isEmpty() || rawName.contains("..")) continue;
                String base = rawName.contains("/") ? rawName.substring(rawName.lastIndexOf('/') + 1) : rawName;
                String low = rawName.toLowerCase(Locale.ROOT);
                String lowBase = base.toLowerCase(Locale.ROOT);

                boolean isMeta = lowBase.equals("meta.json");
                boolean isSo = lowBase.endsWith(".so");
                boolean isNoticeOrLicense = lowBase.equals("notice")
                        || lowBase.startsWith("license")
                        || low.startsWith("licenses/")
                        || low.contains("/licenses/");

                if (!isMeta && !isSo && !isNoticeOrLicense) continue;

                File outFile = new File(stageDir, rawName);
                String outCanon = outFile.getCanonicalPath();
                if (!outCanon.startsWith(stageCanon)) continue;
                File parent = outFile.getParentFile();
                if (parent != null) parent.mkdirs();

                ByteArrayOutputStream metaBuf = isMeta ? new ByteArrayOutputStream() : null;
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    int n;
                    long entryBytes = 0;
                    while ((n = zis.read(buf)) > 0) {
                        entryBytes += n;
                        if (entryBytes > MAX_IMPORT_BYTES) {
                            out.error = S.f(R.string.driver_import_failed, "file too large");
                            return out;
                        }
                        fos.write(buf, 0, n);
                        if (metaBuf != null && metaBuf.size() < 65536) metaBuf.write(buf, 0, n);
                    }
                }
                outFile.setReadable(true, false);

                if (isMeta && metaBuf != null) {
                    try {
                        JSONObject j = new JSONObject(new String(metaBuf.toByteArray(), StandardCharsets.UTF_8));
                        if (j.has("name")) metaName = j.optString("name", "").trim();
                        if (j.has("libraryName")) metaLib = j.optString("libraryName", "").trim();
                        if (j.has("driverVersion")) metaVer = j.optString("driverVersion", "").trim();
                        if (j.has("description")) metaDesc = j.optString("description", "").trim();
                        if (j.has("minApi")) metaMinApi = j.optInt("minApi", 0);
                    } catch (Exception ignored) { }
                } else if (isSo) {
                    extractedSos.add(rawName);
                }
            }
        }

        if (metaMinApi > 0 && Build.VERSION.SDK_INT < metaMinApi) {
            out.error = S.f(R.string.driver_err_min_api, metaMinApi, Build.VERSION.SDK_INT);
            return out;
        }
        if (extractedSos.isEmpty()) {
            out.error = S.t(R.string.driver_import_no_so);
            return out;
        }
        String targetRel = pickTargetSo(extractedSos, metaLib);
        if (targetRel == null) {
            out.error = S.t(R.string.driver_import_no_so);
            return out;
        }
        String elfErr = validateElfFile(new File(stageDir, targetRel));
        if (elfErr != null) {
            out.error = elfErr;
            return out;
        }

        out.ok = true;
        out.targetRelPath = targetRel;
        out.driverName = (metaName != null && !metaName.isEmpty()) ? metaName : stripExtension(fallbackName);
        out.driverVersion = metaVer;
        out.description = (metaDesc != null && !metaDesc.isEmpty()) ? metaDesc : metaVer;
        out.version = extractVersionFromName(out.driverName);
        return out;
    }

    /** Validates ELF64 LE AArch64 header AND PT_LOAD p_align >= kernel page size (4 KiB / 16 KiB). */
    private static String validateElfFile(File f) {
        long pageSize = 4096L;
        try {
            long ps = Os.sysconf(OsConstants._SC_PAGESIZE);
            if (ps > 0) pageSize = ps;
        } catch (Throwable ignored) { }

        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            byte[] eh = new byte[64];
            if (raf.read(eh) < 64) return S.t(R.string.driver_import_not_arm64);
            if (eh[0] != 0x7F || eh[1] != 'E' || eh[2] != 'L' || eh[3] != 'F') return S.t(R.string.driver_import_not_arm64);
            if (eh[4] != 2 || eh[5] != 1) return S.t(R.string.driver_import_not_arm64);
            int machine = u16(eh, 18);
            if (machine != ELF_MACHINE_AARCH64) return S.t(R.string.driver_import_not_arm64);

            long phoff = u64(eh, 32);
            int phentsize = u16(eh, 54);
            int phnum = u16(eh, 56);
            if (phentsize < 56 || phnum <= 0 || phnum > 1024) return S.t(R.string.driver_import_not_arm64);
            byte[] ph = new byte[56];
            long minAlign = Long.MAX_VALUE;
            boolean hasLoad = false;
            for (int i = 0; i < phnum; i++) {
                raf.seek(phoff + (long) i * phentsize);
                if (raf.read(ph) < 56) break;
                int pType = (int) u32(ph, 0);
                if (pType == 1) { // PT_LOAD
                    hasLoad = true;
                    long pAlign = u64(ph, 48);
                    if (pAlign < minAlign) minAlign = pAlign;
                }
            }
            if (!hasLoad) return S.t(R.string.driver_import_not_arm64);
            if (minAlign < pageSize) {
                return S.f(R.string.driver_err_page_size,
                        (int) Math.max(1L, minAlign / 1024L), (int) (pageSize / 1024L));
            }
            return null;
        } catch (Exception e) {
            return S.t(R.string.driver_import_not_arm64);
        }
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }

    private static long u64(byte[] b, int o) {
        return u32(b, o) | (u32(b, o + 4) << 32);
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr, int timeoutMs) throws Exception {
        String cur = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "TMTurboAndroid/0.15");
            c.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream, */*");
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("empty redirect");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            if (code < 200 || code >= 300) {
                c.disconnect();
                throw new IOException("HTTP " + code);
            }
            return c;
        }
        throw new IOException("too many redirects");
    }

    private static String httpGetText(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection c = openFollowingRedirects(urlStr, timeoutMs);
        try (InputStream in = c.getInputStream()) {
            return readStreamUtf8(in, 512 * 1024);
        } finally {
            c.disconnect();
        }
    }

    private String httpDownloadFile(String urlStr, File dst, String displayName, ProgressCallback cb) throws Exception {
        HttpURLConnection c = openFollowingRedirects(urlStr, 25000);
        try (InputStream in = c.getInputStream();
             FileOutputStream out = new FileOutputStream(dst)) {
            long total = c.getContentLengthLong();
            long done = 0;
            int lastPct = -1;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                done += n;
                if (done > MAX_IMPORT_BYTES) throw new IOException("file too large");
                md.update(buf, 0, n);
                out.write(buf, 0, n);
                if (cb != null && total > 0) {
                    int pct = (int) Math.min(94L, (done * 94L) / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        cb.onProgress(S.f(R.string.driver_dd_progress, displayName, pct), pct);
                    }
                }
            }
            byte[] dig = md.digest();
            StringBuilder hex = new StringBuilder(64);
            for (byte b : dig) hex.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            return hex.toString();
        } finally {
            c.disconnect();
        }
    }

    private static String parseSha256Token(String text) {
        if (text == null) return null;
        for (String t : text.trim().split("\\s+")) {
            if (t.length() == 64 && t.matches("[0-9a-fA-F]{64}")) return t.toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private static String extractVersionFromName(String s) {
        if (s == null) return "";
        Matcher m = Pattern.compile("v\\d+(?:\\.\\d+)+").matcher(s);
        return m.find() ? m.group() : "";
    }

    private static String sanitizeDirToken(String s) {
        if (s == null) return "latest";
        String clean = s.replaceAll("[^A-Za-z0-9._\\-]", "").trim();
        return clean.isEmpty() ? "latest" : clean;
    }

    private static String pickTargetSo(List<String> extractedSos, String metaLib) {
        if (metaLib != null && !metaLib.isEmpty()) {
            String wanted = metaLib.replace('\\', '/');
            for (String s : extractedSos) if (s.equals(wanted)) return s;
            String wantedBase = wanted.contains("/") ? wanted.substring(wanted.lastIndexOf('/') + 1) : wanted;
            for (String s : extractedSos) {
                String base = s.contains("/") ? s.substring(s.lastIndexOf('/') + 1) : s;
                if (base.equals(wantedBase)) return s;
            }
            return null;
        }
        for (String s : extractedSos) {
            String base = (s.contains("/") ? s.substring(s.lastIndexOf('/') + 1) : s).toLowerCase(Locale.ROOT);
            if (base.startsWith("vulkan.") || base.startsWith("libvulkan")) return s;
        }
        return extractedSos.get(0);
    }

    private static void setSoPermissions(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) setSoPermissions(f);
            else if (f.getName().endsWith(".so")) {
                f.setReadable(true, false);
                f.setExecutable(true, false);
            }
        }
    }

    private static String queryDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        String seg = uri.getLastPathSegment();
        return seg != null ? seg.substring(seg.lastIndexOf('/') + 1) : null;
    }

    private static String stripExtension(String s) {
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(0, dot) : s;
    }

    private static void copyStream(InputStream in, File dst) throws IOException {
        try (FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String readStreamUtf8(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n, total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) break;
            bos.write(buf, 0, n);
        }
        return bos.toString("UTF-8");
    }

    static String readUtf8(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readStreamUtf8(in, 256 * 1024);
        }
    }

    private static void copyDir(File src, File dst) throws IOException {
        dst.mkdirs();
        File[] list = src.listFiles();
        if (list == null) return;
        for (File f : list) {
            File target = new File(dst, f.getName());
            if (f.isDirectory()) copyDir(f, target);
            else try (InputStream in = new FileInputStream(f)) { copyStream(in, target); }
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursive(c);
        }
        return f.delete();
    }
}
