package com.henry.quickdrop;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 透明分享入口：响应系统分享菜单的“发给电脑”，把文件快速暂存到本地缓存后交由后台服务静默上传。
 */
public final class ShareSendActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handleIntent(getIntent());
    }

    private void handleIntent(Intent intent) {
        if (intent == null) {
            finish();
            return;
        }
        String action = intent.getAction();
        List<Uri> uris = new ArrayList<>();

        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = getParcelableUri(intent, Intent.EXTRA_STREAM);
            if (u != null) {
                uris.add(u);
            } else {
                String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
                if (sharedText != null && !sharedText.isEmpty()) {
                    sendTextAsFile(sharedText);
                    return;
                }
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = getParcelableUriList(intent, Intent.EXTRA_STREAM);
            if (list != null) {
                uris.addAll(list);
            }
        }

        if (uris.isEmpty()) {
            Toast.makeText(this, "未找到可发送的文件", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        Toast.makeText(this, "正在发给电脑（" + uris.size() + " 个文件）…", Toast.LENGTH_SHORT).show();

        // 在调用 finish() 之前先在后台把 Uri 读入缓存，确保不丢失系统临时读取授权
        new Thread(() -> {
            ArrayList<String> paths = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            ArrayList<String> mimes = new ArrayList<>();
            for (Uri uri : uris) {
                try {
                    QuickDropClient.StagedUpload staged = QuickDropClient.stageUriToCache(this, uri);
                    paths.add(staged.localPath);
                    names.add(staged.filename);
                    mimes.add(staged.mime);
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(getApplicationContext(), "读取文件失败：" + e.getMessage(), Toast.LENGTH_SHORT).show());
                }
            }
            if (!paths.isEmpty()) {
                DropReceiverService.enqueueUploads(getApplicationContext(), paths, names, mimes);
            }
            runOnUiThread(this::finish);
        }).start();
    }

    private void sendTextAsFile(String text) {
        new Thread(() -> {
            try {
                File outbox = new File(getCacheDir(), "outbox");
                if (!outbox.exists()) outbox.mkdirs();
                File f = new File(outbox, UUID.randomUUID().toString() + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(text.getBytes(StandardCharsets.UTF_8));
                }
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                ArrayList<String> paths = new ArrayList<>();
                ArrayList<String> names = new ArrayList<>();
                ArrayList<String> mimes = new ArrayList<>();
                paths.add(f.getAbsolutePath());
                names.add("text_" + stamp + ".txt");
                mimes.add("text/plain");
                DropReceiverService.enqueueUploads(getApplicationContext(), paths, names, mimes);
                runOnUiThread(() -> Toast.makeText(getApplicationContext(), "正在发送文本给电脑…", Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(getApplicationContext(), "发送失败：" + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
            runOnUiThread(this::finish);
        }).start();
    }

    @SuppressWarnings("deprecation")
    private static Uri getParcelableUri(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(key, Uri.class);
        }
        return intent.getParcelableExtra(key);
    }

    @SuppressWarnings("deprecation")
    private static ArrayList<Uri> getParcelableUriList(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableArrayListExtra(key, Uri.class);
        }
        return intent.getParcelableArrayListExtra(key);
    }
}
