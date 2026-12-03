package com.henry.quickdrop;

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
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 静音常驻后台接收与发送执行服务：
 * - 维护 SSE 长连接实时收件，并在网络切换、手机解锁、手动点击时自动补拉
 * - 接管系统分享和文件选择器发起的后台上传队列，避免切出页面时上传中断
 */
public final class DropReceiverService extends Service {
    public static final String ACTION_START = "com.henry.quickdrop.ACTION_START";
    public static final String ACTION_STOP = "com.henry.quickdrop.ACTION_STOP";
    public static final String ACTION_SYNC_NOW = "com.henry.quickdrop.ACTION_SYNC_NOW";
    public static final String ACTION_UPLOAD_STAGED = "com.henry.quickdrop.ACTION_UPLOAD_STAGED";
    public static final String ACTION_STATE_CHANGED = "com.henry.quickdrop.STATE_CHANGED";

    public static final String EXTRA_PATHS = "paths";
    public static final String EXTRA_NAMES = "names";
    public static final String EXTRA_MIMES = "mimes";

    private static final String CHANNEL_BG = "quickdrop_bg";
    private static final String CHANNEL_ALERT = "quickdrop_done";
    private static final int FG_NOTIFY_ID = 1001;

    private static volatile boolean sOnline = false;
    private static volatile boolean sRunning = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService workerPool = Executors.newFixedThreadPool(2);
    private final Set<String> inflightIds = Collections.synchronizedSet(new HashSet<>());
    private final AtomicInteger notifySeq = new AtomicInteger(2000);

    private QuickDropClient client;
    private volatile boolean stopRequested = false;
    private volatile HttpURLConnection activeSseConn;
    private Thread sseThread;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver unlockReceiver;

    public static boolean isOnline() {
        return sOnline;
    }

    public static boolean isRunning() {
        return sRunning;
    }

    public static void ensureStarted(Context ctx) {
        Intent i = new Intent(ctx, DropReceiverService.class);
        i.setAction(ACTION_START);
        startSafely(ctx, i);
    }

    public static void triggerSyncNow(Context ctx) {
        Intent i = new Intent(ctx, DropReceiverService.class);
        i.setAction(ACTION_SYNC_NOW);
        startSafely(ctx, i);
    }

    public static void enqueueUploads(Context ctx, ArrayList<String> paths, ArrayList<String> names, ArrayList<String> mimes) {
        Intent i = new Intent(ctx, DropReceiverService.class);
        i.setAction(ACTION_UPLOAD_STAGED);
        i.putStringArrayListExtra(EXTRA_PATHS, paths);
        i.putStringArrayListExtra(EXTRA_NAMES, names);
        i.putStringArrayListExtra(EXTRA_MIMES, mimes);
        startSafely(ctx, i);
    }

    private static void startSafely(Context ctx, Intent i) {
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {
            try {
                ctx.startService(i);
            } catch (Exception ignored2) {
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        client = new QuickDropClient(this);
        createChannels();
        enterForeground("待命中 · 收到文件自动存入下载目录");
        sRunning = true;
        registerTriggers();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRequested = true;
            disconnectSse();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_UPLOAD_STAGED.equals(action) && intent != null) {
            ArrayList<String> paths = intent.getStringArrayListExtra(EXTRA_PATHS);
            ArrayList<String> names = intent.getStringArrayListExtra(EXTRA_NAMES);
            ArrayList<String> mimes = intent.getStringArrayListExtra(EXTRA_MIMES);
            if (paths != null && names != null && mimes != null) {
                workerPool.execute(() -> runUploads(paths, names, mimes));
            }
        }

        if (Prefs.isBackgroundEnabled(this)) {
            ensureSseRunning();
        }

        if (ACTION_SYNC_NOW.equals(action)) {
            workerPool.execute(() -> syncPending(true));
        }

        return Prefs.isBackgroundEnabled(this) ? START_STICKY : START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        // Android 15+ 前台服务超时安全兜底，避免系统强制崩溃
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        sRunning = false;
        sOnline = false;
        disconnectSse();
        unregisterTriggers();
        workerPool.shutdownNow();
        broadcastState();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;

        // 后台常驻通道：最低优先级，无声音、无震动、不弹窗，安静折叠在通知栏底部
        NotificationChannel bg = new NotificationChannel(CHANNEL_BG, "后台待命状态", NotificationManager.IMPORTANCE_MIN);
        bg.setShowBadge(false);
        bg.enableLights(false);
        bg.enableVibration(false);
        bg.setSound(null, null);
        nm.createNotificationChannel(bg);

        // 文件送达通道：清晰提醒，点通知即可打开文件
        NotificationChannel alert = new NotificationChannel(CHANNEL_ALERT, "收到文件提醒", NotificationManager.IMPORTANCE_HIGH);
        nm.createNotificationChannel(alert);
    }

    private void enterForeground(String text) {
        Notification n = buildBgNotification(text);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(FG_NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(FG_NOTIFY_ID, n);
        }
    }

    private Notification buildBgNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent syncIntent = new Intent(this, DropReceiverService.class).setAction(ACTION_SYNC_NOW);
        PendingIntent syncPi = PendingIntent.getService(this, 1, syncIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CHANNEL_BG)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("QuickDrop")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "立即拉取", syncPi).build())
                .build();
    }

    private void updateBgNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && sRunning) {
            nm.notify(FG_NOTIFY_ID, buildBgNotification(text));
        }
    }

    private void registerTriggers() {
        // 1. 网络切换监听（校园网 ↔ 5G 切换时立刻重连补拉）
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm != null) {
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        if (Prefs.isBackgroundEnabled(DropReceiverService.this)) {
                            disconnectSse();
                            workerPool.execute(() -> syncPending(false));
                        }
                    }
                };
                cm.registerDefaultNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {
        }

        // 2. 手机亮屏解锁兜底触发一次补拉（即使息屏曾被冻结也能解锁秒收）
        unlockReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Prefs.isBackgroundEnabled(DropReceiverService.this)) {
                    workerPool.execute(() -> syncPending(false));
                }
            }
        };
        IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(unlockReceiver, filter, RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(unlockReceiver, filter);
        }
    }

    private void unregisterTriggers() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm != null && networkCallback != null) {
                cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {
        }
        try {
            if (unlockReceiver != null) {
                unregisterReceiver(unlockReceiver);
            }
        } catch (Exception ignored) {
        }
    }

    private synchronized void ensureSseRunning() {
        if (sseThread != null && sseThread.isAlive()) {
            return;
        }
        stopRequested = false;
        sseThread = new Thread(this::sseLoop, "QuickDrop-SSE");
        sseThread.setDaemon(true);
        sseThread.start();
    }

    private void disconnectSse() {
        HttpURLConnection c = activeSseConn;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    private void sseLoop() {
        long backoffMs = 2_000;
        while (!stopRequested && Prefs.isBackgroundEnabled(this)) {
            HttpURLConnection conn = null;
            try {
                conn = client.openSseConnection();
                activeSseConn = conn;
                int code = conn.getResponseCode();
                if (code != 200) {
                    throw new IllegalStateException("SSE HTTP " + code);
                }

                sOnline = true;
                backoffMs = 2_000;
                updateBgNotification("在线待命中 · 收到文件自动落入下载目录");
                broadcastState();

                // 每次重连成功先补拉一次离线期间积压的文件
                workerPool.execute(() -> syncPending(false));

                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    String currentEvent = "drop";
                    while (!stopRequested && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            currentEvent = "drop";
                            continue;
                        }
                        if (line.startsWith("event: ")) {
                            currentEvent = line.substring(7).trim();
                            continue;
                        }
                        if (line.startsWith("data: ")) {
                            String json = line.substring(6).trim();
                            try {
                                JSONObject obj = new JSONObject(json);
                                if ("peer_lan".equals(currentEvent)) {
                                    QuickDropClient.updateCachedMacLan(obj);
                                } else if ("lan_offer".equals(currentEvent)) {
                                    QuickDropClient.LanOffer offer = QuickDropClient.LanOffer.fromJson(obj);
                                    if (!offer.offerId.isEmpty()) {
                                        workerPool.execute(() -> processLanOffer(offer));
                                    }
                                } else {
                                    QuickDropClient.DropItem item = QuickDropClient.DropItem.fromJson(obj);
                                    if (!item.id.isEmpty()) {
                                        workerPool.execute(() -> processOneDrop(item));
                                    }
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {
                    }
                }
                activeSseConn = null;
                sOnline = false;
                broadcastState();
            }

            if (stopRequested || !Prefs.isBackgroundEnabled(this)) {
                break;
            }
            updateBgNotification("网络波动，重连中…");
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException e) {
                break;
            }
            backoffMs = Math.min(backoffMs * 2, 30_000);
        }
    }

    private void syncPending(boolean userTriggered) {
        try {
            List<QuickDropClient.DropItem> items = client.fetchPending();
            if (items.isEmpty()) {
                if (userTriggered) {
                    showToast("没有待收的新文件");
                }
                maybeStopIfIdle();
                return;
            }
            for (QuickDropClient.DropItem item : items) {
                processOneDrop(item);
            }
        } catch (Exception e) {
            if (userTriggered) {
                showToast("拉取失败：" + e.getMessage());
            }
        }
        maybeStopIfIdle();
    }

    private void processOneDrop(QuickDropClient.DropItem item) {
        if (!inflightIds.add(item.id)) {
            return;
        }
        try {
            if (Prefs.isAcked(this, item.id)) {
                try {
                    client.ackDrop(item.id);
                } catch (Exception ignored) {
                }
                return;
            }

            QuickDropClient.SavedFile saved = client.downloadToDownloads(item);
            Prefs.markAcked(this, item.id);
            try {
                client.ackDrop(item.id);
            } catch (Exception ignored) {
            }

            Prefs.addHistory(this, "收到", saved.filename, saved.uri.toString(), saved.mime, item.size);
            broadcastState();
            notifyFileReceived(saved, false);
        } catch (Exception e) {
            notifySimple("接收失败：" + item.filename, String.valueOf(e.getMessage()));
        } finally {
            inflightIds.remove(item.id);
        }
    }

    private void processLanOffer(QuickDropClient.LanOffer offer) {
        String key = "lan_" + offer.offerId;
        if (!inflightIds.add(key)) {
            return;
        }
        try {
            QuickDropClient.SavedFile saved = client.downloadFromLanOffer(offer);
            if (saved != null) {
                Prefs.addHistory(this, "⚡局域网收到", saved.filename, saved.uri.toString(), saved.mime, offer.size);
                broadcastState();
                notifyFileReceived(saved, true);
            }
        } finally {
            inflightIds.remove(key);
        }
    }

    private void runUploads(List<String> paths, List<String> names, List<String> mimes) {
        int count = Math.min(paths.size(), Math.min(names.size(), mimes.size()));
        int ok = 0;
        int lanOk = 0;
        String lastName = "";
        for (int i = 0; i < count; i++) {
            File f = new File(paths.get(i));
            String name = names.get(i);
            String mime = mimes.get(i);
            try {
                if (!f.isFile()) continue;
                long fileLen = f.length();
                boolean usedLan = client.uploadFileToMac(f, name, mime);
                ok++;
                if (usedLan) lanOk++;
                lastName = name;
                Prefs.addHistory(this, usedLan ? "⚡局域网发出" : "发出", name, "", mime, fileLen);
                broadcastState();
            } catch (Exception e) {
                notifySimple("发送失败：" + name, String.valueOf(e.getMessage()));
            } finally {
                f.delete();
            }
        }
        if (ok > 0) {
            String msg = ok == 1 ? lastName : (lastName + " 等 " + ok + " 个文件");
            String title = lanOk > 0 ? "⚡ 局域网已发给电脑" : "已发给电脑";
            showToast(title + "：" + msg);
            notifySimple(title, msg);
        }
        maybeStopIfIdle();
    }

    private void maybeStopIfIdle() {
        if (!Prefs.isBackgroundEnabled(this) && inflightIds.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void notifyFileReceived(QuickDropClient.SavedFile saved, boolean viaLan) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;

        Intent viewIntent = new Intent(Intent.ACTION_VIEW);
        viewIntent.setDataAndType(saved.uri, saved.mime);
        viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(
                this,
                notifySeq.incrementAndGet(),
                viewIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        String title = viaLan ? "⚡ 局域网收到电脑文件（已存入下载）" : "已收到电脑文件（已存入下载）";
        Notification n = new Notification.Builder(this, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(saved.filename)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build();
        nm.notify(notifySeq.incrementAndGet(), n);
    }

    private void notifySimple(String title, String body) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        Notification n = new Notification.Builder(this, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .build();
        nm.notify(notifySeq.incrementAndGet(), n);
    }

    private void showToast(String msg) {
        mainHandler.post(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
    }

    private void broadcastState() {
        Intent i = new Intent(ACTION_STATE_CHANGED);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }
}
