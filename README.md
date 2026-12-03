# QuickDrop

自托管的极简异步单次文件投递工具，专为 **macOS ↔ Android** 跨网互传设计。

**不是文件夹同步，也不是网盘**——你在一端主动选择文件点击发送，文件经由你自己的 VPS 暂存并推送，自动落入另一端的系统下载目录，签收后自动清空暂存，之后双方删改互不相干。

## 为什么做 QuickDrop？

常见的局域网/P2P 传文件工具在校园网隔离、手机流量 CGNAT 以及 Android 后台冻结机制下经常断连或要求手机常驻前台。QuickDrop 采用**异步双信箱暂存转发**模型，从根源上绕开这些问题：

```text
[Android 系统分享 / 选文件] ──上传──▶ VPS 信箱 (to-mac)   ──SSE 秒推──▶ Mac ~/Downloads  ──签收删除
[Mac 拖放 / 访达右键发送]   ──上传──▶ VPS 信箱 (to-phone) ──自动拉取──▶ 手机 Download     ──签收删除
```

## 核心特性

- **零外部依赖，极致轻量**
  - **VPS 服务端**（`server/`）：Python `aiohttp` + SQLite，Docker 内存限制 128 MB，内置应急收发网页。
  - **macOS 原生菜单栏 App**（`mac/`）：纯 Swift + SwiftUI 毛玻璃浮窗，支持拖文件划过菜单栏图标自动弹浮窗、图钉固定浮窗、访达右键「发给手机」与命令行 `send-phone`。
  - **Android 极简原生 App**（`android/`）：纯 Java 原生实现，APK 仅 ~85 KB，接入系统分享菜单「发给电脑」、通过 `MediaStore.Downloads` 落盘让微信/相册秒见、提供静音后台自动收件与下拉通知栏「收电脑文件」快捷磁贴。
- **工程可靠性**
  - **防半截文件**：状态机原子发布 + 上传/下载双向 SHA-256 校验 + 临时文件原子重命名。
  - **大文件支持**：≤ 20 MB 单次直传，> 20 MB 自动按 20 MB 分片上传，轻松绕过 Cloudflare 免费版 100 MB 单请求限制，下载支持 HTTP Range 断点续传。
  - **断线恢复与幂等签收**：25 秒 SSE 心跳看门狗、系统休眠唤醒与网络切换自动重连补拉、本地签收缓存防重复、同名文件自动递增防覆盖。
  - **空间护栏**：单文件上限、暂存总容量上限、超时未签收自动清理。

---

## 快速部署

### 1. 部署 VPS 服务端

```bash
cd server
cp .env.example .env
# 生成一把随机 64 位访问密钥写入 .env
printf 'QUICKDROP_TOKEN=%s\n' "$(openssl rand -hex 32)" > .env
chmod 600 .env
docker compose up -d --build
```

服务默认监听 `127.0.0.1:18420`。建议通过 **Cloudflare Tunnel**、**Caddy** 或 **Nginx** 反代为 HTTPS 域名（例如 `https://drop.example.com`）。

Cloudflare Tunnel 路由示例（`/etc/cloudflared/config.yml`）：

```yaml
ingress:
  - hostname: drop.example.com
    service: http://127.0.0.1:18420
  - service: http_status:404
```

Nginx 反代注意关闭 SSE 缓冲：

```nginx
location / {
    proxy_pass http://127.0.0.1:18420;
    proxy_http_version 1.1;
    proxy_buffering off;
    client_max_body_size 100m;
}
```

### 2. 编译安装 macOS 端

在仓库根目录准备本地配置（均已被 `.gitignore` 忽略）：

```bash
echo "https://drop.example.com" | sed 's/^/QUICKDROP_URL=/' > .env.local
echo "<你的 QUICKDROP_TOKEN>" > .token
chmod 600 .env.local .token

./mac/build.sh
open -a /Applications/QuickDrop.app
```

安装完成后可直接使用：
- 拖文件划过右上角菜单栏图标自动弹浮窗松手发送，或点击浮窗右上角图钉固定窗口连续拖入；
- 访达选中文件，右键「快速操作 → 发给手机」；
- 终端命令 `send-phone <文件...>`；
- 如需开机自启，在「系统设置 → 通用 → 登录项 → 登录时打开」中添加 `/Applications/QuickDrop.app`。

### 3. 编译安装 Android 端

要求：JDK 17 + Android SDK（compileSdk 35，minSdk 29 / Android 10+）。

```bash
cd android
# 编译时会自动读取上级目录的 .env.local 与 .token 注入默认配置（也可装机后在 App 右上角设置里填写）
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

首次打开 App 建议授予通知权限并放行电池优化；日常可在任意 App 分享菜单选择 **「发给电脑」**，也可在下拉控制中心添加 **「收电脑文件」** 快捷磁贴。

---

## 目录结构

```text
QuickDrop/
├── server/          # VPS 异步中转队列服务端（Docker + aiohttp + SQLite）
├── mac/             # macOS 原生菜单栏毛玻璃 App + 图标生成器 + 访达右键脚本
└── android/         # Android 极简原生 App（系统分享 + 静音后台 + 快捷磁贴）
```

## License

[MIT](LICENSE)
