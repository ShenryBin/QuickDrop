# QuickDrop

自托管的极简异步单次文件投递工具，专为 **macOS ↔ Android** 跨网互传设计。

**不是文件夹同步，也不是网盘**——你在一端主动选择文件点击发送，文件经由你自己的 VPS 暂存并推送，自动落入另一端的系统下载目录，签收后自动清空暂存，之后双方删改互不相干。

## 为什么做 QuickDrop？

常见的局域网/P2P 传文件工具在校园网隔离、手机流量 CGNAT 以及 Android 后台冻结机制下经常断连或要求手机常驻前台。QuickDrop 采用**基于自建服务器的异步存储转发（Store-and-Forward）**，从根源上绕开这些问题：

```text
[Android 系统分享 / 选图 / 选文件] ──上传──▶ VPS 待收队列 (to-mac)   ──SSE 秒推──▶ Mac ~/Downloads  ──签收删除
[Mac 拖放 / 访达右键 / send-phone] ──上传──▶ VPS 待收队列 (to-phone) ──自动拉取──▶ 手机 Download     ──签收删除
```

## 核心特性

- **零外部依赖，极致轻量**
  - **VPS 服务端**（`server/`）：Python `aiohttp` + SQLite，Docker 内存限制 128 MB，支持一行命令开箱即用，内置应急收发网页。
  - **macOS 原生菜单栏 App**（`mac/`）：纯 Swift + SwiftUI 毛玻璃极简发件浮窗，支持拖文件划过菜单栏图标自动弹浮窗、图钉固定浮窗、原生设置窗口、访达右键「发给手机」与命令行 `send-phone`。
  - **Android 极简原生 App**（`android/`）：纯 Java 原生实现，APK 约 99 KB，支持「图片」「文件」双入口直达原生照片选择器与系统文件管理、接入系统分享菜单「发给电脑」、通过 `MediaStore.Downloads` 落盘让微信/相册秒见、静音后台自动收件与下拉快捷磁贴。
- **工程可靠性**
  - **防半截文件**：状态机原子发布 + 上传/下载双向 SHA-256 校验 + 临时文件原子重命名。
  - **大文件支持**：≤ 20 MB 单次直传，> 20 MB 自动按 20 MB 分片上传，轻松绕过 Cloudflare 免费版 100 MB 单请求限制，下载支持 HTTP Range 断点续传。
  - **断线恢复与幂等签收**：25 秒 SSE 心跳看门狗、系统休眠唤醒与网络切换自动重连补拉、本地签收缓存防重复、同名文件自动递增防覆盖。
  - **空间护栏**：单文件上限、暂存总容量上限、超时未签收自动清理。

---

## 快速部署

### 1. 服务端 Docker 一键部署

支持 `linux/amd64` 与 `linux/arm64` 双架构预构建镜像，**无需 clone 仓库，无需手动生成密钥**。

#### 方式 A：一行 `docker run`（最快）

```bash
docker run -d --name quickdrop --restart unless-stopped \
  -p 127.0.0.1:18420:18420 \
  -v quickdrop-data:/data \
  --memory 128m \
  ghcr.io/shenrybin/quickdrop:latest

# 查看首次启动自动生成的 64 位访问密钥
docker logs quickdrop
```

> 如需自行指定密钥，可在命令中加上 `-e QUICKDROP_TOKEN=<你的密钥>`。未指定时会自动生成并持久化保存在 `/data/.token`，重启容器不会改变。

#### 方式 B：一键 `docker compose`

```bash
mkdir -p quickdrop && cd quickdrop
curl -fsSLO https://raw.githubusercontent.com/ShenryBin/QuickDrop/main/server/docker-compose.yml
docker compose up -d && docker compose logs
```

#### 配置 HTTPS 入口

服务默认监听 `127.0.0.1:18420`，建议通过 **Cloudflare Tunnel**、**Caddy** 或 **Nginx** 反代为 HTTPS 域名（例如 `https://drop.example.com`）：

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

### 2. 安装客户端

直接前往 [Releases](https://github.com/ShenryBin/QuickDrop/releases) 下载对应平台的最新安装包：

- **macOS**：下载 `QuickDrop-v*-macos.zip`，解压后将 `QuickDrop.app` 拖入 `/Applications` 打开。首次运行会自动弹出设置窗口，填入你的服务器地址与访问密钥并点击「测试连接 → 保存并重连」即可。平时右键菜单栏图标 →「设置…」可随时修改配置或开关开机自启。
- **Android**：下载 `QuickDrop-v*-android.apk` 安装，点右上角齿轮打开设置抽屉填入服务器地址与访问密钥即可。建议授予通知权限并放行电池优化，日常也可在任意 App 分享菜单点「发给电脑」直接发送。

---

## 从源码编译

### macOS 端

```bash
./mac/build.sh
open -a /Applications/QuickDrop.app
```

同时会安装访达右键「快速操作 → 发给手机」与终端命令 `send-phone <文件...>`。

### Android 端

要求 JDK 17 + Android SDK（`compileSdk 35`，`minSdk 29`）：

```bash
cd android
./gradlew assembleDebug -PpublicRelease=true
adb install app/build/outputs/apk/debug/app-debug.apk
```

---

## 目录结构

```text
QuickDrop/
├── server/          # VPS 异步中转队列服务端（Docker + aiohttp + SQLite）
├── mac/             # macOS 原生菜单栏毛玻璃 App + 设置窗口 + 访达右键脚本
└── android/         # Android 极简原生 App（照片/文件双入口 + 系统分享 + 静音后台）
```

## 社区致谢

感谢 [LINUX DO](https://linux.do/) 社区真诚、友善、团结、专业的开源交流氛围，欢迎各位佬友体验交流与提建议。

## License

[MIT](LICENSE)
