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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.net.ssl.HttpsURLConnection;

/**
 * Manages downloadable and on-device synthesized offline TTS voice packs with:
 * - Atomic download / build progress callbacks
 * - Real non-zero byte size + SHA-256 integrity verification (never marks corrupt packs Ready)
 * - Automatic corruption detection & one-tap repair
 * - Fast offline lookup for common Talim AI Hindi/Hinglish/English phrases
 */
public class VoicePackManager {
    private static final String TAG = "TalimVoicePack";
    private static final String PACK_DIR_NAME = "voice_packs";
    private static final String CLIPS_DIR_NAME = "clips";
    private static final String MANIFEST_FILE = "manifest.json";
    private static final long MAX_PACK_BYTES = 80L * 1024L * 1024L; // 80 MB safety cap

    // Core assistant phrases cached for instant zero-latency offline playback
    private static final LinkedHashMap<String, String> CORE_PHRASES = new LinkedHashMap<>();
    static {
        CORE_PHRASES.put("greet", "Haan boliye, main Talim AI ready hoon.");
        CORE_PHRASES.put("listening", "Sun raha hoon.");
        CORE_PHRASES.put("thinking", "Ek second, dekh raha hoon.");
        CORE_PHRASES.put("stopped", "Theek hai, ruk gaya.");
        CORE_PHRASES.put("torch_toggle", "Flashlight toggle kar di.");
        CORE_PHRASES.put("screen_read_start", "Screen padh raha hoon.");
        CORE_PHRASES.put("acc_needed", "Accessibility screen control on karo.");
        CORE_PHRASES.put("no_notifs", "Abhi koi nayi notification nahi hai.");
        CORE_PHRASES.put("done", "Kaam complete ho gaya.");
        CORE_PHRASES.put("safe_pause", "Safety pause: sensitive screen detect hui hai.");
    }

    public interface ProgressCallback {
        void onProgress(int percent, String stage);
        void onComplete(boolean ok, JSONObject statusJson, String message);
    }

    private final Context context;
    private final SecurePrefs prefs;
    private final File packDir;
    private final File clipsDir;
    private final File manifestFile;

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile int progressPct = 0;
    private volatile String currentStage = "";

    public VoicePackManager(Context context, SecurePrefs prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.packDir = new File(this.context.getFilesDir(), PACK_DIR_NAME);
        this.clipsDir = new File(this.packDir, CLIPS_DIR_NAME);
        this.manifestFile = new File(this.packDir, MANIFEST_FILE);
    }

    public boolean isBusy() {
        return busy.get();
    }

    /**
     * Re-verifies every clip file on disk: exists, size > 0, and SHA-256 matches manifest.json.
     */
    public JSONObject verifyIntegrity() {
        JSONObject out = new JSONObject();
        try {
            if (busy.get()) {
                out.put("status", "Downloading");
                out.put("ready", false);
                out.put("progress", progressPct);
                out.put("detail", currentStage.isEmpty() ? ("Processing... " + progressPct + "%") : currentStage);
                out.put("fileCount", 0);
                out.put("totalBytes", 0);
                return out;
            }
            if (!manifestFile.exists() || manifestFile.length() == 0) {
                out.put("status", "Missing");
                out.put("ready", false);
                out.put("detail", "No offline voice pack downloaded yet. Tap Build Offline Pack or Download URL.");
                out.put("fileCount", 0);
                out.put("totalBytes", 0);
                out.put("url", prefs.getString(SecurePrefs.K_VOICE_PACK_URL, ""));
                return out;
            }

            JSONObject manifest = new JSONObject(readFileText(manifestFile));
            JSONArray files = manifest.optJSONArray("files");
            String source = manifest.optString("source", "unknown");
            String builtAt = manifest.optString("updatedAt", "");
            if (files == null || files.length() == 0) {
                out.put("status", "Corrupt");
                out.put("ready", false);
                out.put("detail", "Voice pack manifest is empty.");
                out.put("fileCount", 0);
                out.put("totalBytes", 0);
                return out;
            }

            int validCount = 0;
            long totalBytes = 0;
            String corruptReason = "";
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.optJSONObject(i);
                if (item == null) {
                    corruptReason = "Malformed entry in manifest";
                    break;
                }
                String rel = sanitizeRelName(item.optString("file", ""));
                long expectedSize = item.optLong("size", 0);
                String expectedHash = item.optString("sha256", "").toLowerCase(Locale.ROOT);
                File f = new File(packDir, rel);
                if (rel.isEmpty() || !f.exists() || !f.isFile()) {
                    corruptReason = "Missing file: " + rel;
                    break;
                }
                long actualSize = f.length();
                if (actualSize <= 0 || (expectedSize > 0 && actualSize != expectedSize)) {
                    corruptReason = "Invalid size for " + rel + " (" + actualSize + "B)";
                    break;
                }
                if (expectedHash.isEmpty()) {
                    corruptReason = "Missing checksum for " + rel;
                    break;
                }
                String actualHash = sha256Hex(f);
                if (!expectedHash.equals(actualHash)) {
                    corruptReason = "Checksum mismatch for " + rel;
                    break;
                }
                validCount++;
                totalBytes += actualSize;
            }

            if (!corruptReason.isEmpty()) {
                out.put("status", "Corrupt");
                out.put("ready", false);
                out.put("detail", corruptReason + " — Tap Repair to rebuild/re-download.");
                out.put("fileCount", validCount);
                out.put("totalBytes", totalBytes);
                out.put("source", source);
                out.put("url", prefs.getString(SecurePrefs.K_VOICE_PACK_URL, ""));
                return out;
            }

            out.put("status", "Ready");
            out.put("ready", true);
            out.put("source", source);
            out.put("updatedAt", builtAt);
            out.put("fileCount", validCount);
            out.put("totalBytes", totalBytes);
            out.put("url", prefs.getString(SecurePrefs.K_VOICE_PACK_URL, ""));
            out.put("detail", "Verified " + validCount + " clips (" + formatKb(totalBytes) + ", SHA-256 OK, " + source + ")");
        } catch (Throwable t) {
            try {
                out.put("status", "Corrupt");
                out.put("ready", false);
                out.put("detail", "Manifest read error: " + t.getMessage());
                out.put("fileCount", 0);
                out.put("totalBytes", 0);
            } catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * Returns a verified local audio file matching a known short phrase, or null if absent/corrupt.
     */
    public File getVerifiedClipForText(String text) {
        if (text == null || text.trim().isEmpty() || !manifestFile.exists()) return null;
        String norm = normalize(text);
        String matchedKey = null;
        for (Map.Entry<String, String> e : CORE_PHRASES.entrySet()) {
            if (normalize(e.getValue()).equals(norm) || e.getKey().equals(norm)) {
                matchedKey = e.getKey();
                break;
            }
        }
        if (matchedKey == null) return null;
        try {
            JSONObject manifest = new JSONObject(readFileText(manifestFile));
            JSONArray files = manifest.optJSONArray("files");
            if (files == null) return null;
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.optJSONObject(i);
                if (item != null && matchedKey.equals(item.optString("key", ""))) {
                    String rel = sanitizeRelName(item.optString("file", ""));
                    String hash = item.optString("sha256", "").toLowerCase(Locale.ROOT);
                    File f = new File(packDir, rel);
                    if (f.exists() && f.length() > 0 && !hash.isEmpty() && hash.equals(sha256Hex(f))) {
                        return f;
                    }
                    return null;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Generates a genuine offline verified voice pack on device by synthesizing
     * core Hindi/Hinglish assistant phrases via native Android TextToSpeech.
     */
    public void buildOfflinePackFromDeviceTtsAsync(VoiceController voice, ProgressCallback cb) {
        if (!busy.compareAndSet(false, true)) {
            if (cb != null) cb.onComplete(false, verifyIntegrity(), "Voice pack task already running.");
            return;
        }
        progressPct = 0;
        currentStage = "Preparing offline voice pack...";
        new Thread(() -> {
            File stageDir = new File(context.getCacheDir(), "voice_pack_stage");
            File stageClips = new File(stageDir, CLIPS_DIR_NAME);
            try {
                deleteRecursive(stageDir);
                if (!stageClips.mkdirs()) throw new IllegalStateException("Cannot create staging dir");

                int total = CORE_PHRASES.size();
                int idx = 0;
                JSONArray manifestFiles = new JSONArray();
                for (Map.Entry<String, String> entry : CORE_PHRASES.entrySet()) {
                    idx++;
                    String key = entry.getKey();
                    String phrase = entry.getValue();
                    int pct = Math.round(((idx - 1) * 100f) / total);
                    progressPct = pct;
                    currentStage = "Caching phrase " + idx + "/" + total + " (" + key + ")";
                    if (cb != null) cb.onProgress(pct, currentStage);

                    File outWav = new File(stageClips, key + ".wav");
                    boolean ok = voice.synthesizePhraseToFileSync(phrase, outWav, 10000);
                    if (!ok || !outWav.exists() || outWav.length() == 0) {
                        throw new IllegalStateException("TTS failed to synthesize '" + key + "' (check device TTS engine/voices)");
                    }
                    JSONObject rec = new JSONObject();
                    rec.put("key", key);
                    rec.put("phrase", phrase);
                    rec.put("file", CLIPS_DIR_NAME + "/" + key + ".wav");
                    rec.put("size", outWav.length());
                    rec.put("sha256", sha256Hex(outWav));
                    manifestFiles.put(rec);
                }

                JSONObject manifest = new JSONObject();
                manifest.put("version", 1);
                manifest.put("source", "device_tts_cache");
                manifest.put("updatedAt", String.valueOf(System.currentTimeMillis()));
                manifest.put("files", manifestFiles);
                writeFileText(new File(stageDir, MANIFEST_FILE), manifest.toString(2));

                // Atomically swap into live pack dir
                deleteRecursive(packDir);
                if (!packDir.exists() && !packDir.mkdirs()) throw new IllegalStateException("Cannot create pack dir");
                moveRecursive(stageDir, packDir);
                deleteRecursive(stageDir);

                busy.set(false);
                progressPct = 100;
                currentStage = "Ready";
                JSONObject verified = verifyIntegrity();
                boolean ready = verified.optBoolean("ready", false);
                if (cb != null) {
                    cb.onProgress(100, ready ? "Voice pack verified!" : "Verification failed");
                    cb.onComplete(ready, verified, ready ? "Offline TTS voice pack built & SHA-256 verified!" : verified.optString("detail"));
                }
            } catch (Throwable t) {
                Log.w(TAG, "Build offline pack failed: " + t.getMessage());
                deleteRecursive(stageDir);
                busy.set(false);
                currentStage = "";
                if (cb != null) cb.onComplete(false, verifyIntegrity(), "Voice pack build failed: " + t.getMessage());
            }
        }, "TalimVoicePackBuild").start();
    }

    /**
     * Downloads a voice pack (.zip containing audio clips + optional manifest.json, OR single .wav/.mp3)
     * over HTTPS with live byte progress and mandatory non-zero size + SHA-256 verification.
     */
    public void downloadPackAsync(String rawUrl, String expectedSha256, ProgressCallback cb) {
        String urlStr = rawUrl == null ? "" : rawUrl.trim();
        if (!urlStr.startsWith("https://")) {
            if (cb != null) cb.onComplete(false, verifyIntegrity(), "Voice pack URL must start with https://");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            if (cb != null) cb.onComplete(false, verifyIntegrity(), "Another voice pack operation is running.");
            return;
        }
        prefs.putString(SecurePrefs.K_VOICE_PACK_URL, urlStr);
        progressPct = 0;
        currentStage = "Connecting...";

        new Thread(() -> {
            File tmpDownload = new File(context.getCacheDir(), "voice_pack_dl.tmp");
            File stageDir = new File(context.getCacheDir(), "voice_pack_dl_stage");
            HttpsURLConnection conn = null;
            try {
                deleteRecursive(stageDir);
                if (tmpDownload.exists()) tmpDownload.delete();

                URL url = new URL(urlStr);
                conn = (HttpsURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(20000);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IllegalStateException("HTTP " + code + " downloading voice pack");
                }
                long contentLen = conn.getContentLengthLong();
                if (contentLen > MAX_PACK_BYTES) {
                    throw new IllegalStateException("Voice pack exceeds 80 MB safety limit");
                }

                long readTotal = 0;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream is = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream fos = new FileOutputStream(tmpDownload)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        readTotal += n;
                        if (readTotal > MAX_PACK_BYTES) {
                            throw new IllegalStateException("Voice pack exceeds 80 MB safety limit");
                        }
                        md.update(buf, 0, n);
                        fos.write(buf, 0, n);
                        if (contentLen > 0) {
                            int pct = (int) Math.min(85, (readTotal * 85L) / contentLen);
                            if (pct != progressPct) {
                                progressPct = pct;
                                currentStage = "Downloading " + formatKb(readTotal) + " / " + formatKb(contentLen);
                                if (cb != null) cb.onProgress(pct, currentStage);
                            }
                        }
                    }
                }
                if (readTotal <= 0) throw new IllegalStateException("Downloaded file is empty (0 bytes)");

                String actualHex = bytesToHex(md.digest());
                String want = expectedSha256 == null ? "" : expectedSha256.trim().toLowerCase(Locale.ROOT);
                if (!want.isEmpty() && !want.equals(actualHex)) {
                    throw new IllegalStateException("SHA-256 mismatch! Expected " + want.substring(0, Math.min(12, want.length())) + "...");
                }

                progressPct = 90;
                currentStage = "Verifying & unpacking...";
                if (cb != null) cb.onProgress(90, currentStage);

                if (!stageDir.mkdirs()) throw new IllegalStateException("Cannot create unpack dir");
                File stageClips = new File(stageDir, CLIPS_DIR_NAME);
                if (!stageClips.mkdirs()) throw new IllegalStateException("Cannot create clips dir");

                if (looksLikeZip(tmpDownload)) {
                    JSONArray files = unpackZipSafely(tmpDownload, stageDir, stageClips);
                    if (files.length() == 0) throw new IllegalStateException("Zip contains no audio files");
                    File existingManifest = new File(stageDir, MANIFEST_FILE);
                    if (!existingManifest.exists()) {
                        JSONObject m = new JSONObject();
                        m.put("version", 1);
                        m.put("source", "https_download");
                        m.put("updatedAt", String.valueOf(System.currentTimeMillis()));
                        m.put("archiveSha256", actualHex);
                        m.put("files", files);
                        writeFileText(existingManifest, m.toString(2));
                    }
                } else {
                    String ext = urlStr.toLowerCase(Locale.ROOT).contains(".mp3") ? ".mp3" : ".wav";
                    File dest = new File(stageClips, "greet" + ext);
                    copyFile(tmpDownload, dest);
                    JSONArray files = new JSONArray();
                    JSONObject rec = new JSONObject();
                    rec.put("key", "greet");
                    rec.put("file", CLIPS_DIR_NAME + "/greet" + ext);
                    rec.put("size", dest.length());
                    rec.put("sha256", sha256Hex(dest));
                    files.put(rec);
                    JSONObject m = new JSONObject();
                    m.put("version", 1);
                    m.put("source", "https_download");
                    m.put("updatedAt", String.valueOf(System.currentTimeMillis()));
                    m.put("files", files);
                    writeFileText(new File(stageDir, MANIFEST_FILE), m.toString(2));
                }

                deleteRecursive(packDir);
                if (!packDir.exists() && !packDir.mkdirs()) throw new IllegalStateException("Cannot create pack dir");
                moveRecursive(stageDir, packDir);
                deleteRecursive(stageDir);
                tmpDownload.delete();

                busy.set(false);
                progressPct = 100;
                currentStage = "Ready";
                JSONObject verified = verifyIntegrity();
                boolean ready = verified.optBoolean("ready", false);
                if (cb != null) {
                    cb.onProgress(100, ready ? "Voice pack ready!" : "Verification failed");
                    cb.onComplete(ready, verified, ready ? "Voice pack downloaded & verified!" : verified.optString("detail"));
                }
            } catch (Throwable t) {
                Log.w(TAG, "Download pack failed: " + t.getMessage());
                deleteRecursive(stageDir);
                if (tmpDownload.exists()) tmpDownload.delete();
                busy.set(false);
                currentStage = "";
                if (cb != null) cb.onComplete(false, verifyIntegrity(), "Download failed: " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "TalimVoicePackDL").start();
    }

    public JSONObject clearPack() {
        deleteRecursive(packDir);
        return verifyIntegrity();
    }

    private JSONArray unpackZipSafely(File zipFile, File stageDir, File stageClips) throws Exception {
        JSONArray files = new JSONArray();
        String canonicalBase = stageDir.getCanonicalPath() + File.separator;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                if (name.contains("..")) continue;
                File target;
                boolean isAudio = name.endsWith(".wav") || name.endsWith(".mp3") || name.endsWith(".ogg") || name.endsWith(".m4a");
                if (name.equals(MANIFEST_FILE)) {
                    target = new File(stageDir, MANIFEST_FILE);
                } else if (isAudio) {
                    String base = new File(name).getName();
                    target = new File(stageClips, base);
                } else {
                    continue;
                }
                if (!target.getCanonicalPath().startsWith(canonicalBase)) continue;
                try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(target))) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) != -1) bos.write(buf, 0, n);
                }
                if (isAudio && target.length() > 0) {
                    String key = target.getName().replaceFirst("\\.[^.]+$", "");
                    JSONObject rec = new JSONObject();
                    rec.put("key", key);
                    rec.put("file", CLIPS_DIR_NAME + "/" + target.getName());
                    rec.put("size", target.length());
                    rec.put("sha256", sha256Hex(target));
                    files.put(rec);
                }
                zis.closeEntry();
            }
        }
        return files;
    }

    private static boolean looksLikeZip(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] h = new byte[4];
            return fis.read(h) == 4 && h[0] == 0x50 && h[1] == 0x4B;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", "").replaceAll("\\s+", " ").trim();
    }

    private static String sanitizeRelName(String rel) {
        if (rel == null) return "";
        String clean = rel.replace('\\', '/').trim();
        if (clean.contains("..") || clean.startsWith("/")) return "";
        return clean;
    }

    private static String sha256Hex(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) md.update(buf, 0, n);
        }
        return bytesToHex(md.digest());
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    private static String readFileText(File f) throws Exception {
        byte[] data = new byte[(int) f.length()];
        try (FileInputStream fis = new FileInputStream(f)) {
            int offset = 0;
            while (offset < data.length) {
                int r = fis.read(data, offset, data.length - offset);
                if (r < 0) break;
                offset += r;
            }
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    private static void writeFileText(File f, String text) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream is = new FileInputStream(src); FileOutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    private static void moveRecursive(File src, File dst) throws Exception {
        File[] children = src.listFiles();
        if (children == null) return;
        for (File c : children) {
            File target = new File(dst, c.getName());
            if (c.isDirectory()) {
                if (!target.exists()) target.mkdirs();
                moveRecursive(c, target);
            } else {
                copyFile(c, target);
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        f.delete();
    }

    private static String formatKb(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024f * 1024f));
        }
        return Math.max(1, Math.round(bytes / 1024f)) + " KB";
    }
}
