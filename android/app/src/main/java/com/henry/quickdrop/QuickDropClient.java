package com.henry.quickdrop;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * QuickDrop 网络传输客户端：
 * - 上传支持 <= 20 MB 单次直传与 > 20 MB 自动分片（突破 Cloudflare 100 MB 限制）
 * - 下载直接写入系统 MediaStore.Downloads（先 IS_PENDING=1 校验 SHA-256，校验通过再原子可见）
 */
public final class QuickDropClient {
    private static final long CHUNK_THRESHOLD = 20L * 1024 * 1024;
    private static final long LAN_THRESHOLD = 2L * 1024 * 1024; // >= 2 MB 优先尝试同局域网直传
    private static final int LAN_CONNECT_TIMEOUT_MS = 350;      // 局域网极短握手超时，不通秒回退
    private static final int IO_BUFFER = 64 * 1024;

    public static final class LanPeer {
        public final List<String> ips;
        public final int port;
        public final long cachedAtMs;

        public LanPeer(List<String> ips, int port, long cachedAtMs) {
            this.ips = ips;
            this.port = port;
            this.cachedAtMs = cachedAtMs;
        }
    }

    public static final class LanOffer {
        public final String offerId;
        public final String filename;
        public final long size;
        public final String sha256;
        public final String mime;
        public final List<String> ips;
        public final int port;

        public LanOffer(String offerId, String filename, long size, String sha256, String mime, List<String> ips, int port) {
            this.offerId = offerId;
            this.filename = filename;
            this.size = size;
            this.sha256 = sha256;
            this.mime = mime;
            this.ips = ips;
            this.port = port;
        }

        public static LanOffer fromJson(JSONObject o) {
            List<String> ipList = new ArrayList<>();
            JSONArray arr = o.optJSONArray("ips");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String ip = arr.optString(i, "").trim();
                    if (!ip.isEmpty()) ipList.add(ip);
                }
            }
            return new LanOffer(
                    o.optString("offer_id", ""),
                    o.optString("filename", "unknown"),
                    o.optLong("size", 0),
                    o.optString("sha256", ""),
                    o.optString("mime", "application/octet-stream"),
                    ipList,
                    o.optInt("port", 0)
            );
        }
    }

    private static volatile LanPeer sCachedMacLan = null;

    public static void updateCachedMacLan(JSONObject obj) {
        if (obj == null) return;
        String dev = obj.optString("device", "mac");
        if (!"mac".equals(dev)) return;
        int port = obj.optInt("port", 0);
        JSONArray arr = obj.optJSONArray("ips");
        List<String> ips = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String ip = arr.optString(i, "").trim();
                if (!ip.isEmpty()) ips.add(ip);
            }
        }
        if (port > 0 && !ips.isEmpty()) {
            sCachedMacLan = new LanPeer(ips, port, System.currentTimeMillis());
        } else {
            sCachedMacLan = null;
        }
    }

    public static final class DropItem {
        public final String id;
        public final String filename;
        public final long size;
        public final String sha256;
        public final String mime;

        public DropItem(String id, String filename, long size, String sha256, String mime) {
            this.id = id;
            this.filename = filename;
            this.size = size;
            this.sha256 = sha256;
            this.mime = mime;
        }

        public static DropItem fromJson(JSONObject o) {
            return new DropItem(
                    o.optString("id", ""),
                    o.optString("filename", "unknown"),
                    o.optLong("size", 0),
                    o.optString("sha256", ""),
                    o.optString("mime", "application/octet-stream")
            );
        }
    }

    public static final class SavedFile {
        public final Uri uri;
        public final String filename;
        public final String mime;

        public SavedFile(Uri uri, String filename, String mime) {
            this.uri = uri;
            this.filename = filename;
            this.mime = mime;
        }
    }

    public static final class StagedUpload {
        public final String localPath;
        public final String filename;
        public final String mime;

        public StagedUpload(String localPath, String filename, String mime) {
            this.localPath = localPath;
            this.filename = filename;
            this.mime = mime;
        }
    }

    private final Context ctx;

    public QuickDropClient(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    private String baseUrl() {
        String u = Prefs.getServerUrl(ctx);
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    private HttpURLConnection openConn(String path, String method, int readTimeoutMs) throws IOException {
        URL url = new URL(baseUrl() + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Authorization", "Bearer " + Prefs.getToken(ctx));
        conn.setRequestProperty("User-Agent", "QuickDrop/1.0");
        return conn;
    }

    /**
     * 供设置面板「测试连接」按钮使用，不依赖已保存的 Prefs。
     */
    public static void testConnection(String rawServerUrl, String rawToken) throws IOException {
        String base = rawServerUrl == null ? "" : rawServerUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String token = rawToken == null ? "" : rawToken.trim();
        if (base.isEmpty() || token.isEmpty()) {
            throw new IOException("请先填写服务器地址和访问密钥");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/api/pending?device=phone").openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(10_000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("User-Agent", "QuickDrop/1.0");
        try {
            int code = conn.getResponseCode();
            if (code == 200) {
                return;
            }
            if (code == 401 || code == 403) {
                throw new IOException("访问密钥无效或被拒绝 (HTTP " + code + ")");
            }
            throw new IOException("服务器返回异常状态 (HTTP " + code + ")");
        } finally {
            conn.disconnect();
        }
    }

    /**
     * 先把系统分享过来的 Content Uri 拷贝到私有缓存目录，避免原 App 回收临时 URI 权限导致上传中断。
     */
    public static StagedUpload stageUriToCache(Context ctx, Uri uri) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        String mime = cr.getType(uri);
        if (mime == null || mime.isEmpty()) {
            mime = "application/octet-stream";
        }
        String filename = queryFilename(cr, uri, mime);

        File outbox = new File(ctx.getCacheDir(), "outbox");
        if (!outbox.exists()) {
            outbox.mkdirs();
        }
        File temp = new File(outbox, UUID.randomUUID().toString() + ".tmp");
        try (InputStream in = cr.openInputStream(uri);
             OutputStream out = new FileOutputStream(temp)) {
            if (in == null) {
                throw new IOException("无法读取所选文件");
            }
            byte[] buf = new byte[IO_BUFFER];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            temp.delete();
            throw e;
        }
        return new StagedUpload(temp.getAbsolutePath(), filename, mime);
    }

    private static String queryFilename(ContentResolver cr, Uri uri, String mime) {
        String name = null;
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    name = c.getString(idx);
                }
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.trim().isEmpty()) {
            String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            name = (ext != null && !ext.isEmpty()) ? ("share_" + stamp + "." + ext) : ("share_" + stamp);
        }
        return name.trim();
    }

    public List<DropItem> fetchPending() throws Exception {
        HttpURLConnection conn = openConn("/api/pending?device=phone", "GET", 20_000);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("拉取列表失败 HTTP " + code);
            }
            String body = readAllUtf8(conn.getInputStream());
            JSONObject obj = new JSONObject(body);
            JSONArray arr = obj.optJSONArray("items");
            List<DropItem> list = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    list.add(DropItem.fromJson(arr.getJSONObject(i)));
                }
            }
            return list;
        } finally {
            conn.disconnect();
        }
    }

    public HttpURLConnection openSseConnection() throws IOException {
        HttpURLConnection conn = openConn("/api/events?device=phone", "GET", 45_000);
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setUseCaches(false);
        return conn;
    }

    public void ackDrop(String id) throws IOException {
        HttpURLConnection conn = openConn("/api/ack/" + id, "POST", 15_000);
        try {
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(0);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("签收失败 HTTP " + code);
            }
        } finally {
            conn.disconnect();
        }
    }

    /**
     * 流式下载文件并原子写入手机系统 Download 目录（MediaStore.Downloads）。
     */
    public SavedFile downloadToDownloads(DropItem item) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        String mime = (item.mime == null || item.mime.isEmpty()) ? guessMime(item.filename) : item.mime;

        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, item.filename);
        values.put(MediaStore.Downloads.MIME_TYPE, mime);
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.Downloads.IS_PENDING, 1);

        Uri destUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (destUri == null) {
            throw new IOException("无法在下载目录创建文件");
        }

        HttpURLConnection conn = openConn("/api/files/" + item.id, "GET", 60_000);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("下载失败 HTTP " + code);
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 OutputStream out = cr.openOutputStream(destUri)) {
                if (out == null) {
                    throw new IOException("无法打开输出流");
                }
                byte[] buf = new byte[IO_BUFFER];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                }
                out.flush();
            }

            String actualSha = bytesToHex(md.digest());
            if (!item.sha256.isEmpty() && !actualSha.equalsIgnoreCase(item.sha256)) {
                throw new IOException("文件完整性校验失败");
            }

            // 校验通过后才取消 pending 标记，此时系统下载目录、相册、微信立刻可见
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            cr.update(destUri, done, null, null);
            return new SavedFile(destUri, item.filename, mime);
        } catch (Exception e) {
            cr.delete(destUri, null, null);
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    private HttpURLConnection openLanConn(String ip, int port, String path, String method, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        URL url = new URL("http://" + ip + ":" + port + path);
        // 显式跳过系统代理，确保局域网/热点内网 IP 直连不被 HTTP 代理劫持
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        conn.setRequestMethod(method);
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Authorization", "Bearer " + Prefs.getToken(ctx));
        conn.setRequestProperty("User-Agent", "QuickDrop/1.0");
        return conn;
    }

    /**
     * 尝试通过局域网直连 Mac 拉取大文件；若不在同局域网或握手失败，静默返回 null 等待 Mac 自动回退 VPS。
     */
    public SavedFile downloadFromLanOffer(LanOffer offer) {
        if (offer == null || offer.offerId.isEmpty() || offer.port <= 0 || offer.ips.isEmpty()) {
            return null;
        }
        ContentResolver cr = ctx.getContentResolver();
        String mime = (offer.mime == null || offer.mime.isEmpty() || "application/octet-stream".equals(offer.mime))
                ? guessMime(offer.filename) : offer.mime;

        for (String ip : offer.ips) {
            HttpURLConnection conn = null;
            Uri destUri = null;
            try {
                conn = openLanConn(ip, offer.port, "/lan/file/" + offer.offerId, "GET", LAN_CONNECT_TIMEOUT_MS, 60_000);
                int code = conn.getResponseCode();
                if (code != 200) {
                    continue;
                }

                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, offer.filename);
                values.put(MediaStore.Downloads.MIME_TYPE, mime);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                values.put(MediaStore.Downloads.IS_PENDING, 1);

                destUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (destUri == null) {
                    return null;
                }

                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     OutputStream out = cr.openOutputStream(destUri)) {
                    if (out == null) {
                        throw new IOException("无法打开输出流");
                    }
                    byte[] buf = new byte[IO_BUFFER];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        md.update(buf, 0, n);
                    }
                    out.flush();
                }

                String actualSha = bytesToHex(md.digest());
                if (!offer.sha256.isEmpty() && !actualSha.equalsIgnoreCase(offer.sha256)) {
                    throw new IOException("SHA-256 校验失败");
                }

                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(destUri, done, null, null);

                // 通知 Mac 局域网接收完成
                ackLanOffer(ip, offer.port, offer.offerId);
                return new SavedFile(destUri, offer.filename, mime);
            } catch (Exception ignored) {
                if (destUri != null) {
                    try {
                        cr.delete(destUri, null, null);
                    } catch (Exception ignored2) {
                    }
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    private void ackLanOffer(String ip, int port, String offerId) {
        HttpURLConnection conn = null;
        try {
            conn = openLanConn(ip, port, "/lan/ack/" + offerId, "POST", 2_000, 3_000);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(0);
            conn.getResponseCode();
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private LanPeer getOrFetchMacLan() {
        LanPeer cached = sCachedMacLan;
        long now = System.currentTimeMillis();
        if (cached != null && (now - cached.cachedAtMs) < 60_000 && cached.port > 0 && !cached.ips.isEmpty()) {
            return cached;
        }
        HttpURLConnection conn = null;
        try {
            conn = openConn("/api/lan/peer?device=mac", "GET", 2_500);
            conn.setConnectTimeout(2_000);
            if (conn.getResponseCode() == 200) {
                JSONObject obj = new JSONObject(readAllUtf8(conn.getInputStream()));
                updateCachedMacLan(obj);
                return sCachedMacLan;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return cached;
    }

    private String probeReachableMacIp(LanPeer peer) {
        if (peer == null || peer.port <= 0 || peer.ips.isEmpty()) return null;
        for (String ip : peer.ips) {
            HttpURLConnection conn = null;
            try {
                conn = openLanConn(ip, peer.port, "/lan/ping", "GET", LAN_CONNECT_TIMEOUT_MS, LAN_CONNECT_TIMEOUT_MS);
                if (conn.getResponseCode() == 200) {
                    return ip;
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    private boolean tryUploadViaLan(File file, String filename, String safeMime, String sha256) {
        LanPeer peer = getOrFetchMacLan();
        String reachableIp = probeReachableMacIp(peer);
        if (reachableIp == null || peer == null) {
            return false;
        }
        HttpURLConnection conn = null;
        try {
            long size = file.length();
            conn = openLanConn(reachableIp, peer.port, "/lan/upload", "POST", 1_500, 120_000);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(size);
            conn.setRequestProperty("Content-Type", safeMime);
            conn.setRequestProperty("X-Filename", URLEncoder.encode(filename, "UTF-8").replace("+", "%20"));
            conn.setRequestProperty("X-Sha256", sha256);

            try (InputStream in = new BufferedInputStream(new FileInputStream(file));
                 OutputStream out = conn.getOutputStream()) {
                byte[] buf = new byte[IO_BUFFER];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            return conn.getResponseCode() == 201;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 上传缓存文件发往 Mac：>= 2 MB 优先尝试同局域网直传，不通或失败自动无感回退 VPS（<= 20 MB 单次直传，> 20 MB 自动分片）。
     * 返回 true 表示通过局域网直传成功，false 表示通过 VPS 上传成功。
     */
    public boolean uploadFileToMac(File file, String filename, String mime) throws Exception {
        long size = file.length();
        String sha256 = sha256OfFile(file);
        String safeMime = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;

        if (size >= LAN_THRESHOLD && tryUploadViaLan(file, filename, safeMime, sha256)) {
            return true;
        }

        if (size <= CHUNK_THRESHOLD) {
            HttpURLConnection conn = openConn("/api/upload?target=mac", "POST", 120_000);
            try {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(size);
                conn.setRequestProperty("Content-Type", safeMime);
                conn.setRequestProperty("X-Filename", URLEncoder.encode(filename, "UTF-8").replace("+", "%20"));
                conn.setRequestProperty("X-Sha256", sha256);

                try (InputStream in = new BufferedInputStream(new FileInputStream(file));
                     OutputStream out = conn.getOutputStream()) {
                    byte[] buf = new byte[IO_BUFFER];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                }

                int code = conn.getResponseCode();
                if (code != 201) {
                    throw new IOException("上传失败 HTTP " + code);
                }
                return false;
            } finally {
                conn.disconnect();
            }
        }

        // 大文件走分片上传
        JSONObject initPayload = new JSONObject();
        initPayload.put("target", "mac");
        initPayload.put("filename", filename);
        initPayload.put("size", size);
        initPayload.put("mime", safeMime);
        JSONObject initResp = postJson("/api/uploads/init", initPayload, 201);
        String uploadId = initResp.getString("upload_id");
        int chunkSize = initResp.optInt("chunk_size", (int) CHUNK_THRESHOLD);

        int partIdx = 0;
        long offset = 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            while (offset < size) {
                int toRead = (int) Math.min(chunkSize, size - offset);
                HttpURLConnection partConn = openConn("/api/uploads/" + uploadId + "/part/" + partIdx, "PUT", 120_000);
                try {
                    partConn.setDoOutput(true);
                    partConn.setFixedLengthStreamingMode(toRead);
                    partConn.setRequestProperty("Content-Type", "application/octet-stream");
                    try (OutputStream out = partConn.getOutputStream()) {
                        byte[] buf = new byte[IO_BUFFER];
                        int remaining = toRead;
                        while (remaining > 0) {
                            int r = in.read(buf, 0, Math.min(buf.length, remaining));
                            if (r == -1) break;
                            out.write(buf, 0, r);
                            remaining -= r;
                        }
                        out.flush();
                    }
                    int code = partConn.getResponseCode();
                    if (code != 200) {
                        throw new IOException("分片 " + partIdx + " 上传失败 HTTP " + code);
                    }
                } finally {
                    partConn.disconnect();
                }
                offset += toRead;
                partIdx++;
            }
        }

        JSONObject donePayload = new JSONObject();
        donePayload.put("parts", partIdx);
        donePayload.put("sha256", sha256);
        postJson("/api/uploads/" + uploadId + "/complete", donePayload, 201);
        return false;
    }

    private JSONObject postJson(String path, JSONObject payload, int expectedCode) throws Exception {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = openConn(path, "POST", 60_000);
        try {
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(bytes.length);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
            int code = conn.getResponseCode();
            if (code != expectedCode) {
                throw new IOException("请求失败 " + path + " HTTP " + code);
            }
            return new JSONObject(readAllUtf8(conn.getInputStream()));
        } finally {
            conn.disconnect();
        }
    }

    private static String sha256OfFile(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[IO_BUFFER];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return bytesToHex(md.digest());
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return bos.toString("UTF-8");
    }

    private static String guessMime(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot >= 0 && dot < filename.length() - 1) {
            String ext = filename.substring(dot + 1).toLowerCase(Locale.US);
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null) return m;
        }
        return "application/octet-stream";
    }
}
