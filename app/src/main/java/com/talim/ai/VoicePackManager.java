package com.talim.ai;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.net.ssl.HttpsURLConnection;

/**
 * Dual Indian Male & Indian Female offline TTS Voice Pack manager stored in filesDir/voices/:
 * - Two selectable entries: "indian_male" and "indian_female".
 * - One-tap HTTPS download OR on-device Android TTS synthesis with progress %, cancel, retry,
 *   non-zero byte check, and SHA-256 integrity verification.
 * - Auto-activates newly verified voice pack for playback & TTS gender matching.
 */
public class VoicePackManager {
    private static final String TAG = "TalimVoicePack";
    public static final String PACK_MALE = "indian_male";
    public static final String PACK_FEMALE = "indian_female";
    private static final String VOICES_ROOT = "voices";
    private static final String CLIPS_DIR = "clips";
    private static final String MANIFEST_FILE = "manifest.json";
    private static final long MAX_PACK_BYTES = 80L * 1024L * 1024L;

    private static final LinkedHashMap<String, String> CORE_PHRASES = new LinkedHashMap<>();
    static {
        CORE_PHRASES.put("greet", "Haan boliye, main Talim AI sun raha hoon.");
        CORE_PHRASES.put("listening", "Sun raha hoon.");
        CORE_PHRASES.put("dismiss", "Theek hai, zaroorat ho to Talim bol kar bula lena.");
        CORE_PHRASES.put("stopped", "Theek hai, ruk gaya.");
        CORE_PHRASES.put("torch_toggle", "Flashlight toggle kar di.");
        CORE_PHRASES.put("screen_read_start", "Screen padh raha hoon.");
        CORE_PHRASES.put("cam_looking", "Camera se dekh raha hoon.");
        CORE_PHRASES.put("acc_needed", "Accessibility screen control on karo.");
        CORE_PHRASES.put("done", "Kaam complete ho gaya.");
        CORE_PHRASES.put("safe_pause", "Safety pause: sensitive screen detect hui hai.");
    }

    public interface ProgressCallback {
        void onProgress(String packId, int percent, String stage);
        void onComplete(String packId, boolean ok, boolean cancelled, JSONObject statusJson, String message);
    }

    private final Context context;
    private final SecurePrefs prefs;
    private final File voicesRoot;
    private final Map<String, AtomicBoolean> busyMap = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> cancelMap = new ConcurrentHashMap<>();
    private final Map<String, Integer> progressMap = new ConcurrentHashMap<>();
    private final Map<String, String> stageMap = new ConcurrentHashMap<>();

    public VoicePackManager(Context context, SecurePrefs prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.voicesRoot = new File(this.context.getFilesDir(), VOICES_ROOT);
        busyMap.put(PACK_MALE, new AtomicBoolean(false));
        busyMap.put(PACK_FEMALE, new AtomicBoolean(false));
        cancelMap.put(PACK_MALE, new AtomicBoolean(false));
        cancelMap.put(PACK_FEMALE, new AtomicBoolean(false));
    }

    public static String normalizePackId(String id) {
        if (id != null && id.toLowerCase(Locale.ROOT).contains("female")) return PACK_FEMALE;
        return PACK_MALE;
    }

    public static String genderForPack(String packId) {
        return PACK_FEMALE.equals(normalizePackId(packId)) ? "female" : "male";
    }

    public String getActivePackId() {
        String saved = prefs.getString(SecurePrefs.K_ACTIVE_VOICE_PACK, "");
        if (PACK_MALE.equals(saved) || PACK_FEMALE.equals(saved)) return saved;
        return "female".equalsIgnoreCase(prefs.getString(SecurePrefs.K_VOICE_GENDER, "male")) ? PACK_FEMALE : PACK_MALE;
    }

    public void activatePack(String packId) {
        String id = normalizePackId(packId);
        prefs.putString(SecurePrefs.K_ACTIVE_VOICE_PACK, id);
        prefs.putString(SecurePrefs.K_VOICE_GENDER, genderForPack(id));
    }

    public void cancelOperation(String packId) {
        String id = normalizePackId(packId);
        AtomicBoolean c = cancelMap.get(id);
        if (c != null) c.set(true);
    }

    public File getPackDir(String packId) { return new File(voicesRoot, normalizePackId(packId)); }

    public String getConfiguredUrl(String packId) {
        String id = normalizePackId(packId);
        String key = PACK_FEMALE.equals(id) ? SecurePrefs.K_VOICE_PACK_FEMALE_URL : SecurePrefs.K_VOICE_PACK_MALE_URL;
        String u = prefs.getString(key, "");
        if (u.isEmpty() && PACK_MALE.equals(id)) u = prefs.getString(SecurePrefs.K_VOICE_PACK_URL, "");
        return u;
    }

    public void setConfiguredUrl(String packId, String url) {
        String id = normalizePackId(packId);
        String key = PACK_FEMALE.equals(id) ? SecurePrefs.K_VOICE_PACK_FEMALE_URL : SecurePrefs.K_VOICE_PACK_MALE_URL;
        prefs.putString(key, url == null ? "" : url.trim());
    }

    public JSONObject verifyAllPacksJson() {
        JSONObject out = new JSONObject();
        try {
            String active = getActivePackId();
            JSONObject male = verifyPack(PACK_MALE);
            JSONObject female = verifyPack(PACK_FEMALE);
            JSONObject activeObj = PACK_FEMALE.equals(active) ? female : male;
            out.put("activePack", active);
            out.put("indian_male", male);
            out.put("indian_female", female);
            // Backwards-compatible top-level summary mirrors active pack
            out.put("status", activeObj.optString("status", "Missing"));
            out.put("ready", activeObj.optBoolean("ready", false));
            out.put("fileCount", activeObj.optInt("fileCount", 0));
            out.put("totalBytes", activeObj.optLong("totalBytes", 0));
            out.put("detail", activeObj.optString("label") + ": " + activeObj.optString("detail"));
        } catch (Exception ignored) {}
        return out;
    }

    public JSONObject verifyIntegrity() {
        return verifyAllPacksJson();
    }

    public JSONObject verifyPack(String rawPackId) {
        String id = normalizePackId(rawPackId);
        String label = PACK_FEMALE.equals(id) ? "Indian Female Voice" : "Indian Male Voice";
        File dir = getPackDir(id);
        File mf = new File(dir, MANIFEST_FILE);
        JSONObject out = new JSONObject();
        try {
            out.put("id", id);
            out.put("label", label);
            out.put("locale", "hi-IN / en-IN");
            out.put("active", id.equals(getActivePackId()));
            out.put("url", getConfiguredUrl(id));
            out.put("storagePath", "files/voices/" + id);

            AtomicBoolean busy = busyMap.get(id);
            if (busy != null && busy.get()) {
                int pct = progressMap.containsKey(id) ? progressMap.get(id) : 0;
                String st = stageMap.containsKey(id) ? stageMap.get(id) : "Working...";
                return out.put("status", "Downloading").put("ready", false).put("progress", pct)
                        .put("detail", st).put("fileCount", 0).put("totalBytes", 0);
            }
            if (!mf.exists() || mf.length() == 0) {
                return out.put("status", "Missing").put("ready", false)
                        .put("detail", "Not downloaded/cached yet.").put("fileCount", 0).put("totalBytes", 0);
            }

            JSONObject manifest = new JSONObject(readFileText(mf));
            int mfVer = manifest.optInt("version", 1);
            String mfGender = manifest.optString("gender", "");
            String expectedGender = genderForPack(id);
            if (mfVer < 3 || (!mfGender.isEmpty() && !expectedGender.equalsIgnoreCase(mfGender))) {
                return out.put("status", "Corrupt").put("ready", false)
                        .put("detail", "Outdated voice mapping (pre-v1.7.2) — tap Repair/Build to fix gender voice.")
                        .put("fileCount", 0).put("totalBytes", 0);
            }
            JSONArray files = manifest.optJSONArray("files");
            String source = manifest.optString("source", "unknown");
            if (files == null || files.length() == 0) {
                return out.put("status", "Corrupt").put("ready", false)
                        .put("detail", "Manifest empty.").put("fileCount", 0).put("totalBytes", 0);
            }

            int valid = 0;
            long totalBytes = 0;
            String err = "";
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.optJSONObject(i);
                if (item == null) { err = "Malformed manifest entry"; break; }
                String rel = sanitizeRel(item.optString("file", ""));
                long expSize = item.optLong("size", 0);
                String expHash = item.optString("sha256", "").toLowerCase(Locale.ROOT);
                File f = new File(dir, rel);
                if (rel.isEmpty() || !f.exists() || !f.isFile()) { err = "Missing " + rel; break; }
                long sz = f.length();
                if (sz <= 0 || (expSize > 0 && sz != expSize)) { err = "Size mismatch: " + rel; break; }
                if (expHash.isEmpty() || !expHash.equals(sha256Hex(f))) { err = "SHA-256 mismatch: " + rel; break; }
                valid++;
                totalBytes += sz;
            }
            if (!err.isEmpty()) {
                return out.put("status", "Corrupt").put("ready", false).put("source", source)
                        .put("fileCount", valid).put("totalBytes", totalBytes)
                        .put("detail", err + " — tap Retry/Build to repair.");
            }
            return out.put("status", "Ready").put("ready", true).put("source", source)
                    .put("fileCount", valid).put("totalBytes", totalBytes)
                    .put("detail", "Verified " + valid + " clips (" + formatKb(totalBytes) + ", SHA-256 OK)");
        } catch (Throwable t) {
            try { return out.put("status", "Corrupt").put("ready", false).put("detail", "Error: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public File getVerifiedClipForText(String packId, String text) {
        String id = normalizePackId(packId);
        if (text == null || text.trim().isEmpty()) return null;
        File dir = getPackDir(id);
        File mf = new File(dir, MANIFEST_FILE);
        if (!mf.exists()) return null;

        String norm = normalize(text);
        String key = null;
        for (Map.Entry<String, String> e : CORE_PHRASES.entrySet()) {
            if (normalize(e.getValue()).equals(norm) || e.getKey().equals(norm)) { key = e.getKey(); break; }
        }
        if (key == null) return null;
        try {
            JSONArray files = new JSONObject(readFileText(mf)).optJSONArray("files");
            if (files == null) return null;
            for (int i = 0; i < files.length(); i++) {
                JSONObject it = files.optJSONObject(i);
                if (it != null && key.equals(it.optString("key", ""))) {
                    String rel = sanitizeRel(it.optString("file", ""));
                    String hash = it.optString("sha256", "").toLowerCase(Locale.ROOT);
                    File f = new File(dir, rel);
                    if (f.exists() && f.length() > 0 && !hash.isEmpty() && hash.equals(sha256Hex(f))) return f;
                    return null;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public void buildOfflinePackAsync(String rawPackId, VoiceController voice, ProgressCallback cb) {
        String id = normalizePackId(rawPackId);
        String gender = genderForPack(id);
        AtomicBoolean busy = busyMap.get(id);
        AtomicBoolean cancel = cancelMap.get(id);
        if (busy == null || !busy.compareAndSet(false, true)) {
            if (cb != null) cb.onComplete(id, false, false, verifyPack(id), "Already building " + id);
            return;
        }
        cancel.set(false);
        progressMap.put(id, 0);
        stageMap.put(id, "Preparing " + gender + " voice...");

        new Thread(() -> {
            File stageDir = new File(context.getCacheDir(), "voice_stage_" + id);
            File stageClips = new File(stageDir, CLIPS_DIR);
            try {
                deleteRecursive(stageDir);
                if (!stageClips.mkdirs()) throw new IllegalStateException("Cannot create staging dir");

                int total = CORE_PHRASES.size(), i = 0;
                JSONArray manifestFiles = new JSONArray();
                for (Map.Entry<String, String> e : CORE_PHRASES.entrySet()) {
                    if (cancel.get()) throw new InterruptedException("Cancelled by user");
                    i++;
                    int pct = Math.round(((i - 1) * 100f) / total);
                    String stage = "Caching " + id.replace('_', ' ') + " " + i + "/" + total;
                    progressMap.put(id, pct);
                    stageMap.put(id, stage);
                    if (cb != null) cb.onProgress(id, pct, stage);

                    File outWav = new File(stageClips, e.getKey() + ".wav");
                    boolean ok = voice.synthesizePhraseWithGenderSync(e.getValue(), gender, outWav, 10000);
                    if (!ok || !outWav.exists() || outWav.length() == 0) {
                        throw new IllegalStateException("TTS failed on '" + e.getKey() + "' — check device TTS voices.");
                    }
                    manifestFiles.put(new JSONObject()
                            .put("key", e.getKey())
                            .put("file", CLIPS_DIR + "/" + e.getKey() + ".wav")
                            .put("size", outWav.length())
                            .put("sha256", sha256Hex(outWav)));
                }
                if (cancel.get()) throw new InterruptedException("Cancelled by user");

                JSONObject m = new JSONObject()
                        .put("version", 3).put("packId", id).put("gender", gender)
                        .put("source", "device_tts_cache")
                        .put("updatedAt", String.valueOf(System.currentTimeMillis()))
                        .put("files", manifestFiles);
                writeFileText(new File(stageDir, MANIFEST_FILE), m.toString(2));

                File targetDir = getPackDir(id);
                deleteRecursive(targetDir);
                if (!targetDir.exists() && !targetDir.mkdirs()) throw new IllegalStateException("Cannot create " + targetDir);
                moveRecursive(stageDir, targetDir);
                deleteRecursive(stageDir);

                busy.set(false);
                progressMap.put(id, 100);
                stageMap.put(id, "Ready");
                activatePack(id);
                JSONObject st = verifyPack(id);
                if (cb != null) {
                    cb.onProgress(id, 100, "Verified & activated!");
                    cb.onComplete(id, st.optBoolean("ready", false), false, st,
                            (PACK_FEMALE.equals(id) ? "Indian Female" : "Indian Male") + " voice pack verified & activated!");
                }
            } catch (InterruptedException ce) {
                deleteRecursive(stageDir);
                busy.set(false);
                stageMap.put(id, "Cancelled");
                if (cb != null) cb.onComplete(id, false, true, verifyPack(id), "Cancelled.");
            } catch (Throwable t) {
                Log.w(TAG, "Build failed for " + id + ": " + t.getMessage());
                deleteRecursive(stageDir);
                busy.set(false);
                stageMap.put(id, "");
                if (cb != null) cb.onComplete(id, false, false, verifyPack(id), "Build failed: " + t.getMessage());
            }
        }, "TalimVoiceBuild_" + id).start();
    }

    public void downloadPackAsync(String rawPackId, String rawUrl, String expectedSha256, ProgressCallback cb) {
        String id = normalizePackId(rawPackId);
        String urlStr = rawUrl == null ? "" : rawUrl.trim();
        if (!urlStr.startsWith("https://")) {
            if (cb != null) cb.onComplete(id, false, false, verifyPack(id), "Voice pack URL must start with https://");
            return;
        }
        AtomicBoolean busy = busyMap.get(id);
        AtomicBoolean cancel = cancelMap.get(id);
        if (busy == null || !busy.compareAndSet(false, true)) {
            if (cb != null) cb.onComplete(id, false, false, verifyPack(id), "Operation already running for " + id);
            return;
        }
        cancel.set(false);
        setConfiguredUrl(id, urlStr);
        progressMap.put(id, 0);
        stageMap.put(id, "Connecting...");

        new Thread(() -> {
            File tmp = new File(context.getCacheDir(), "vp_dl_" + id + ".tmp");
            File stageDir = new File(context.getCacheDir(), "vp_dl_stage_" + id);
            HttpsURLConnection conn = null;
            try {
                deleteRecursive(stageDir);
                if (tmp.exists()) tmp.delete();
                conn = (HttpsURLConnection) new URL(urlStr).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(20000);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
                long contentLen = conn.getContentLengthLong();
                if (contentLen > MAX_PACK_BYTES) throw new IllegalStateException("Pack exceeds 80 MB limit");

                long totalRead = 0;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream is = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream fos = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        if (cancel.get()) throw new InterruptedException("Download cancelled");
                        totalRead += n;
                        if (totalRead > MAX_PACK_BYTES) throw new IllegalStateException("Pack exceeds 80 MB limit");
                        md.update(buf, 0, n);
                        fos.write(buf, 0, n);
                        if (contentLen > 0) {
                            int pct = (int) Math.min(85, (totalRead * 85L) / contentLen);
                            progressMap.put(id, pct);
                            String st = "Downloading " + formatKb(totalRead) + " / " + formatKb(contentLen);
                            stageMap.put(id, st);
                            if (cb != null) cb.onProgress(id, pct, st);
                        }
                    }
                }
                if (totalRead <= 0) throw new IllegalStateException("Downloaded file is empty (0 bytes)");
                String actualHex = bytesToHex(md.digest());
                String want = expectedSha256 == null ? "" : expectedSha256.trim().toLowerCase(Locale.ROOT);
                if (!want.isEmpty() && !want.equals(actualHex)) {
                    throw new IllegalStateException("SHA-256 mismatch!");
                }
                if (cancel.get()) throw new InterruptedException("Download cancelled");

                progressMap.put(id, 90);
                stageMap.put(id, "Verifying & unpacking...");
                if (cb != null) cb.onProgress(id, 90, "Verifying & unpacking...");

                File stageClips = new File(stageDir, CLIPS_DIR);
                if (!stageClips.mkdirs()) throw new IllegalStateException("Cannot create unpack dir");
                if (looksLikeZip(tmp)) {
                    JSONArray files = unpackZipSafely(tmp, stageDir, stageClips);
                    if (files.length() == 0) throw new IllegalStateException("Zip contains no audio files");
                    File mf = new File(stageDir, MANIFEST_FILE);
                    if (!mf.exists()) {
                        writeFileText(mf, new JSONObject().put("version", 3).put("packId", id).put("gender", genderForPack(id))
                                .put("source", "https_download").put("archiveSha256", actualHex)
                                .put("updatedAt", String.valueOf(System.currentTimeMillis())).put("files", files).toString(2));
                    }
                } else {
                    String ext = urlStr.toLowerCase(Locale.ROOT).contains(".mp3") ? ".mp3" : ".wav";
                    File dst = new File(stageClips, "greet" + ext);
                    copyFile(tmp, dst);
                    JSONArray files = new JSONArray().put(new JSONObject().put("key", "greet")
                            .put("file", CLIPS_DIR + "/greet" + ext).put("size", dst.length()).put("sha256", sha256Hex(dst)));
                    writeFileText(new File(stageDir, MANIFEST_FILE), new JSONObject().put("version", 3).put("packId", id).put("gender", genderForPack(id))
                            .put("source", "https_download").put("updatedAt", String.valueOf(System.currentTimeMillis()))
                            .put("files", files).toString(2));
                }

                File targetDir = getPackDir(id);
                deleteRecursive(targetDir);
                if (!targetDir.exists() && !targetDir.mkdirs()) throw new IllegalStateException("Cannot create target dir");
                moveRecursive(stageDir, targetDir);
                deleteRecursive(stageDir);
                tmp.delete();

                busy.set(false);
                progressMap.put(id, 100);
                stageMap.put(id, "Ready");
                activatePack(id);
                JSONObject st = verifyPack(id);
                if (cb != null) {
                    cb.onProgress(id, 100, "Verified & activated!");
                    cb.onComplete(id, st.optBoolean("ready", false), false, st,
                            (PACK_FEMALE.equals(id) ? "Indian Female" : "Indian Male") + " voice pack downloaded & activated!");
                }
            } catch (InterruptedException ce) {
                deleteRecursive(stageDir); if (tmp.exists()) tmp.delete();
                busy.set(false); stageMap.put(id, "Cancelled");
                if (cb != null) cb.onComplete(id, false, true, verifyPack(id), "Download cancelled.");
            } catch (Throwable t) {
                deleteRecursive(stageDir); if (tmp.exists()) tmp.delete();
                busy.set(false); stageMap.put(id, "");
                if (cb != null) cb.onComplete(id, false, false, verifyPack(id), "Download failed: " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "TalimVoiceDL_" + id).start();
    }

    public JSONObject clearPack(String rawPackId) {
        if (rawPackId == null || rawPackId.isEmpty() || "all".equalsIgnoreCase(rawPackId)) {
            deleteRecursive(voicesRoot);
            return verifyAllPacksJson();
        }
        deleteRecursive(getPackDir(rawPackId));
        return verifyAllPacksJson();
    }

    private JSONArray unpackZipSafely(File zipFile, File stageDir, File stageClips) throws Exception {
        JSONArray files = new JSONArray();
        String base = stageDir.getCanonicalPath() + File.separator;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName().replace('\\', '/');
                if (name.contains("..")) continue;
                boolean isAudio = name.endsWith(".wav") || name.endsWith(".mp3") || name.endsWith(".ogg") || name.endsWith(".m4a");
                File target = name.equals(MANIFEST_FILE) ? new File(stageDir, MANIFEST_FILE)
                        : (isAudio ? new File(stageClips, new File(name).getName()) : null);
                if (target == null || !target.getCanonicalPath().startsWith(base)) continue;
                try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(target))) {
                    byte[] buf = new byte[8192]; int n;
                    while ((n = zis.read(buf)) != -1) bos.write(buf, 0, n);
                }
                if (isAudio && target.length() > 0) {
                    files.put(new JSONObject().put("key", target.getName().replaceFirst("\\.[^.]+$", ""))
                            .put("file", CLIPS_DIR + "/" + target.getName())
                            .put("size", target.length()).put("sha256", sha256Hex(target)));
                }
                zis.closeEntry();
            }
        }
        return files;
    }

    private static boolean looksLikeZip(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] h = new byte[4]; return fis.read(h) == 4 && h[0] == 0x50 && h[1] == 0x4B;
        } catch (Throwable ignored) { return false; }
    }
    private static String normalize(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", "").replaceAll("\\s+", " ").trim(); }
    private static String sanitizeRel(String rel) {
        if (rel == null) return "";
        String c = rel.replace('\\', '/').trim();
        return (c.contains("..") || c.startsWith("/")) ? "" : c;
    }
    private static String sha256Hex(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[16384]; int n;
            while ((n = is.read(buf)) != -1) md.update(buf, 0, n);
        }
        return bytesToHex(md.digest());
    }
    private static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }
    private static String readFileText(File f) throws Exception {
        byte[] d = new byte[(int) f.length()];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0; while (off < d.length) { int r = fis.read(d, off, d.length - off); if (r < 0) break; off += r; }
        }
        return new String(d, StandardCharsets.UTF_8);
    }
    private static void writeFileText(File f, String t) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(t.getBytes(StandardCharsets.UTF_8)); }
    }
    private static void copyFile(File s, File d) throws Exception {
        try (InputStream is = new FileInputStream(s); FileOutputStream os = new FileOutputStream(d)) {
            byte[] b = new byte[16384]; int n; while ((n = is.read(b)) != -1) os.write(b, 0, n);
        }
    }
    private static void moveRecursive(File s, File d) throws Exception {
        File[] list = s.listFiles(); if (list == null) return;
        for (File c : list) {
            File t = new File(d, c.getName());
            if (c.isDirectory()) { if (!t.exists()) t.mkdirs(); moveRecursive(c, t); }
            else copyFile(c, t);
        }
    }
    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) { File[] k = f.listFiles(); if (k != null) for (File x : k) deleteRecursive(x); }
        f.delete();
    }
    private static String formatKb(long bytes) {
        return bytes >= 1024L * 1024L
                ? String.format(Locale.ROOT, "%.1f MB", bytes / (1024f * 1024f))
                : Math.max(1, Math.round(bytes / 1024f)) + " KB";
    }
}
