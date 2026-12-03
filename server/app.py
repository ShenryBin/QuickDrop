#!/usr/bin/env python3
"""QuickDrop 极简异步文件中转服务端。

设计要点：
- 单次投递队列模型（to-mac / to-phone），签收即删，不做文件夹同步
- 流式写入磁盘 + SHA-256 完整性校验 + 原子发布，绝不露出半截文件
- 支持小文件单次直传，也支持 20 MB 分片上传以绕过 Cloudflare 100 MB 单请求上限
- 通过 SSE 长连接向在线设备秒推通知，辅以 25 秒心跳和 /api/pending 断线补拉
"""

import asyncio
import hashlib
import hmac
import json
import mimetypes
import os
import re
import secrets
import shutil
import sqlite3
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Dict, Optional, Set

from aiohttp import web

# 允许的目标设备标识
VALID_DEVICES = {"mac", "phone"}
CHUNK_READ_SIZE = 256 * 1024  # 流式读写块大小：256 KB
DEFAULT_CHUNK_SIZE = 20 * 1024 * 1024  # 分片建议大小：20 MB（远低于 Cloudflare 100 MB 上限）
SSE_HEARTBEAT_SEC = 25
CLEANUP_INTERVAL_SEC = 600
STAGING_TTL_SEC = 6 * 3600

# 环境变量配置
AUTH_TOKEN = os.environ.get("QUICKDROP_TOKEN", "").strip()
DATA_DIR = Path(os.environ.get("QUICKDROP_DATA_DIR", "/data"))
MAX_FILE_BYTES = int(os.environ.get("QUICKDROP_MAX_FILE_MB", "1024")) * 1024 * 1024
MAX_TOTAL_BYTES = int(os.environ.get("QUICKDROP_MAX_TOTAL_MB", "2048")) * 1024 * 1024
EXPIRE_DAYS = int(os.environ.get("QUICKDROP_EXPIRE_DAYS", "7"))
LISTEN_HOST = os.environ.get("QUICKDROP_HOST", "0.0.0.0")
LISTEN_PORT = int(os.environ.get("QUICKDROP_PORT", "18420"))

BLOBS_DIR = DATA_DIR / "blobs"
STAGING_DIR = DATA_DIR / "staging"
DB_PATH = DATA_DIR / "drops.db"

# 每个设备对应的 SSE 订阅队列集合
SUBSCRIBERS: Dict[str, Set[asyncio.Queue]] = {dev: set() for dev in VALID_DEVICES}
# 设备最近上报的局域网地址（仅内存态，用于同局域网大文件直连信令）
LAN_PEERS: Dict[str, dict] = {}
LAN_PEER_TTL_SEC = 600


def init_storage() -> sqlite3.Connection:
    """初始化存储目录和 SQLite 元数据库。"""
    BLOBS_DIR.mkdir(parents=True, exist_ok=True)
    STAGING_DIR.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS drops (
            id TEXT PRIMARY KEY,
            target TEXT NOT NULL,
            filename TEXT NOT NULL,
            size INTEGER NOT NULL,
            sha256 TEXT NOT NULL,
            mime TEXT NOT NULL,
            created_at REAL NOT NULL,
            expires_at REAL NOT NULL
        )
        """
    )
    conn.execute("CREATE INDEX IF NOT EXISTS idx_drops_target_time ON drops(target, created_at)")
    conn.commit()
    return conn


def get_dir_size(path: Path) -> int:
    """统计目录当前占用的总字节数。"""
    total = 0
    if not path.exists():
        return 0
    for root, _, files in os.walk(path):
        for name in files:
            try:
                total += (Path(root) / name).stat().st_size
            except OSError:
                pass
    return total


def sanitize_filename(raw_name: str, mime: str = "") -> str:
    """清洗文件名，防止路径穿越和非法字符，并在缺省时按 MIME 自动生成名称。"""
    name = urllib.parse.unquote(raw_name or "").strip()
    # 只取最后一段文件名，剥离任意路径前缀
    name = name.replace("\\", "/").split("/")[-1]
    # 剔除控制字符和常见跨平台非法字符
    name = re.sub(r'[\x00-\x1f\x7f<>:"|?*]', "_", name).strip(" .")
    if not name or name in {".", ".."}:
        ext = mimetypes.guess_extension((mime or "").split(";")[0].strip()) or ""
        if ext == ".jpe":
            ext = ".jpg"
        name = f"drop_{time.strftime('%Y%m%d_%H%M%S')}{ext}"
    # 限制长度避免文件系统报错
    if len(name.encode("utf-8")) > 200:
        stem, dot, ext = name.rpartition(".")
        if dot and len(ext) <= 16:
            name = stem[:60] + "." + ext
        else:
            name = name[:60]
    return name


def check_auth(request: web.Request) -> bool:
    """恒定时间校验 Bearer Token 或查询参数 token。"""
    if not AUTH_TOKEN:
        return False
    auth_header = request.headers.get("Authorization", "")
    token = ""
    if auth_header.startswith("Bearer "):
        token = auth_header[7:].strip()
    elif "token" in request.query:
        token = request.query.get("token", "").strip()
    return bool(token) and hmac.compare_digest(token, AUTH_TOKEN)


@web.middleware
async def auth_middleware(request: web.Request, handler):
    """统一鉴权中间件：/health 与应急网页入口放行，所有 /api/* 强制校验 Token。"""
    if request.path.startswith("/api/"):
        if not check_auth(request):
            return web.json_response({"error": "unauthorized"}, status=401)
    return await handler(request)


def row_to_dict(row: sqlite3.Row) -> dict:
    return {
        "id": row["id"],
        "target": row["target"],
        "filename": row["filename"],
        "size": row["size"],
        "sha256": row["sha256"],
        "mime": row["mime"],
        "created_at": row["created_at"],
        "expires_at": row["expires_at"],
    }


def notify_event(target: str, event_name: str, data: dict) -> int:
    """向指定设备的所有活跃 SSE 订阅者广播指定事件，返回成功投递的连接数。"""
    payload = f"event: {event_name}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"
    dead = []
    delivered = 0
    for queue in list(SUBSCRIBERS.get(target, ())):
        try:
            queue.put_nowait(payload)
            delivered += 1
        except asyncio.QueueFull:
            # 队列满说明该连接已卡死，标记移除，设备重连后会走 /api/pending 补拉
            dead.append(queue)
    for queue in dead:
        SUBSCRIBERS[target].discard(queue)
    return delivered


def notify_device(target: str, item: dict) -> None:
    """向指定设备的所有活跃 SSE 订阅者广播新投递件。"""
    notify_event(target, "drop", item)


def _is_valid_lan_ip(ip: str) -> bool:
    """只接受标准 IPv4 字面量，避免把异常字符串透传给客户端。"""
    return bool(re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", ip))


async def handle_lan_register(request: web.Request) -> web.Response:
    """设备上报本机局域网 IPv4 列表与监听端口，并通知对端缓存。"""
    try:
        body = await request.json()
    except Exception:
        return web.json_response({"error": "invalid json"}, status=400)

    device = str(body.get("device", "")).strip()
    if device not in VALID_DEVICES:
        return web.json_response({"error": "invalid device"}, status=400)

    raw_ips = body.get("ips", [])
    if not isinstance(raw_ips, list):
        return web.json_response({"error": "invalid ips"}, status=400)
    ips = [str(x).strip() for x in raw_ips if _is_valid_lan_ip(str(x).strip())][:8]

    try:
        port = int(body.get("port", 0))
    except (TypeError, ValueError):
        return web.json_response({"error": "invalid port"}, status=400)
    if port < 0 or port > 65535:
        return web.json_response({"error": "invalid port"}, status=400)

    info = {
        "device": device,
        "ips": ips,
        "port": port,
        "updated_at": time.time(),
    }
    LAN_PEERS[device] = info

    # 广播给另一端，方便其内存缓存，发送大文件时免去一次查询
    peer = "phone" if device == "mac" else "mac"
    notify_event(peer, "peer_lan", info)
    return web.json_response({"ok": True, "peer": info})


async def handle_lan_peer(request: web.Request) -> web.Response:
    """查询目标设备最近上报的局域网地址及在线状态。"""
    device = request.query.get("device", "").strip()
    if device not in VALID_DEVICES:
        return web.json_response({"error": "invalid device"}, status=400)

    info = LAN_PEERS.get(device)
    now = time.time()
    online = len(SUBSCRIBERS.get(device, ())) > 0
    if not info or (now - info.get("updated_at", 0) > LAN_PEER_TTL_SEC and not online):
        return web.json_response({"device": device, "ips": [], "port": 0, "online": online})
    return web.json_response({
        "device": device,
        "ips": info.get("ips", []),
        "port": info.get("port", 0),
        "online": online,
        "updated_at": info.get("updated_at", 0),
    })


async def handle_lan_offer(request: web.Request) -> web.Response:
    """发送端发起局域网直传邀约：仅在目标端 SSE 在线时转发，离线则立刻返回 delivered=False。"""
    try:
        body = await request.json()
    except Exception:
        return web.json_response({"error": "invalid json"}, status=400)

    target = str(body.get("target", "")).strip()
    if target not in VALID_DEVICES:
        return web.json_response({"error": "invalid target"}, status=400)

    offer_id = str(body.get("offer_id", "")).strip()
    if not re.fullmatch(r"[0-9a-fA-F-]{8,64}", offer_id):
        return web.json_response({"error": "invalid offer_id"}, status=400)

    raw_ips = body.get("ips", [])
    ips = [str(x).strip() for x in raw_ips if _is_valid_lan_ip(str(x).strip())][:8] if isinstance(raw_ips, list) else []
    try:
        port = int(body.get("port", 0))
    except (TypeError, ValueError):
        port = 0
    if not ips or port <= 0 or port > 65535:
        return web.json_response({"error": "invalid lan endpoint"}, status=400)

    offer = {
        "offer_id": offer_id,
        "filename": sanitize_filename(str(body.get("filename", "")), str(body.get("mime", ""))),
        "size": int(body.get("size", 0)),
        "sha256": str(body.get("sha256", "")).strip().lower(),
        "mime": str(body.get("mime", "application/octet-stream")).split(";")[0].strip(),
        "ips": ips,
        "port": port,
    }
    delivered = notify_event(target, "lan_offer", offer)
    return web.json_response({"delivered": delivered > 0, "subscribers": delivered})


def publish_drop(
    conn: sqlite3.Connection,
    temp_file: Path,
    target: str,
    filename: str,
    size: int,
    sha256_hex: str,
    mime: str,
) -> dict:
    """原子发布一个已校验完成的投递件并推送 SSE 事件。"""
    drop_id = uuid.uuid4().hex
    now = time.time()
    expires_at = now + EXPIRE_DAYS * 86400
    final_path = BLOBS_DIR / drop_id
    os.replace(temp_file, final_path)

    conn.execute(
        """
        INSERT INTO drops (id, target, filename, size, sha256, mime, created_at, expires_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """,
        (drop_id, target, filename, size, sha256_hex, mime, now, expires_at),
    )
    conn.commit()

    item = {
        "id": drop_id,
        "target": target,
        "filename": filename,
        "size": size,
        "sha256": sha256_hex,
        "mime": mime,
        "created_at": now,
        "expires_at": expires_at,
    }
    notify_device(target, item)
    return item


async def handle_health(_request: web.Request) -> web.Response:
    return web.json_response({"ok": True})


async def handle_direct_upload(request: web.Request) -> web.Response:
    """单请求流式直传接口，适合 20 MB 以内的常规图片和文档。"""
    target = request.query.get("target", "").strip()
    if target not in VALID_DEVICES:
        return web.json_response({"error": "invalid target"}, status=400)

    # 先检查总空间上限，避免写满 VPS 磁盘
    used_bytes = get_dir_size(BLOBS_DIR) + get_dir_size(STAGING_DIR)
    if used_bytes >= MAX_TOTAL_BYTES:
        return web.json_response({"error": "storage quota exceeded"}, status=507)

    mime = request.headers.get("Content-Type", "application/octet-stream").split(";")[0].strip()
    filename = sanitize_filename(request.headers.get("X-Filename", ""), mime)
    expected_sha = request.headers.get("X-Sha256", "").strip().lower()

    temp_file = STAGING_DIR / f"direct_{uuid.uuid4().hex}.tmp"
    hasher = hashlib.sha256()
    total_written = 0

    try:
        with open(temp_file, "wb") as f:
            async for chunk in request.content.iter_chunked(CHUNK_READ_SIZE):
                total_written += len(chunk)
                if total_written > MAX_FILE_BYTES:
                    raise web.HTTPRequestEntityTooLarge(max_size=MAX_FILE_BYTES, actual_size=total_written)
                if used_bytes + total_written > MAX_TOTAL_BYTES:
                    raise web.HTTPInsufficientStorage(text="storage quota exceeded")
                f.write(chunk)
                hasher.update(chunk)
    except Exception:
        temp_file.unlink(missing_ok=True)
        raise

    actual_sha = hasher.hexdigest()
    if expected_sha and expected_sha != actual_sha:
        temp_file.unlink(missing_ok=True)
        return web.json_response(
            {"error": "sha256 mismatch", "expected": expected_sha, "actual": actual_sha},
            status=400,
        )

    item = publish_drop(request.app["db"], temp_file, target, filename, total_written, actual_sha, mime)
    return web.json_response(item, status=201)


async def handle_chunk_init(request: web.Request) -> web.Response:
    """初始化分片上传任务，用于突破 Cloudflare 100 MB 限制及断点续传。"""
    try:
        body = await request.json()
    except Exception:
        return web.json_response({"error": "invalid json"}, status=400)

    target = str(body.get("target", "")).strip()
    if target not in VALID_DEVICES:
        return web.json_response({"error": "invalid target"}, status=400)

    size = int(body.get("size", 0))
    if size < 0 or size > MAX_FILE_BYTES:
        return web.json_response({"error": "file too large"}, status=413)

    used_bytes = get_dir_size(BLOBS_DIR) + get_dir_size(STAGING_DIR)
    if used_bytes + size > MAX_TOTAL_BYTES:
        return web.json_response({"error": "storage quota exceeded"}, status=507)

    mime = str(body.get("mime", "application/octet-stream")).split(";")[0].strip()
    filename = sanitize_filename(str(body.get("filename", "")), mime)

    upload_id = uuid.uuid4().hex
    stage_dir = STAGING_DIR / upload_id
    stage_dir.mkdir(parents=True, exist_ok=True)
    meta = {
        "upload_id": upload_id,
        "target": target,
        "filename": filename,
        "size": size,
        "mime": mime,
        "created_at": time.time(),
    }
    (stage_dir / "meta.json").write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")
    return web.json_response({"upload_id": upload_id, "chunk_size": DEFAULT_CHUNK_SIZE}, status=201)


async def handle_chunk_part(request: web.Request) -> web.Response:
    """接收单个分片，可幂等重试覆盖。"""
    upload_id = request.match_info["upload_id"]
    if not re.fullmatch(r"[0-9a-f]{32}", upload_id):
        return web.json_response({"error": "invalid upload_id"}, status=400)
    try:
        index = int(request.match_info["index"])
        if index < 0 or index > 10000:
            raise ValueError
    except ValueError:
        return web.json_response({"error": "invalid part index"}, status=400)

    stage_dir = STAGING_DIR / upload_id
    if not (stage_dir / "meta.json").is_file():
        return web.json_response({"error": "upload not found"}, status=404)

    part_tmp = stage_dir / f"part_{index:05d}.tmp"
    part_final = stage_dir / f"part_{index:05d}"
    received = 0
    try:
        with open(part_tmp, "wb") as f:
            async for chunk in request.content.iter_chunked(CHUNK_READ_SIZE):
                received += len(chunk)
                if received > 95 * 1024 * 1024:
                    raise web.HTTPRequestEntityTooLarge(max_size=95 * 1024 * 1024, actual_size=received)
                f.write(chunk)
        os.replace(part_tmp, part_final)
    except Exception:
        part_tmp.unlink(missing_ok=True)
        raise

    return web.json_response({"index": index, "received": received})


async def handle_chunk_complete(request: web.Request) -> web.Response:
    """按序合并分片、校验 SHA-256 并原子发布到目标设备信箱。"""
    upload_id = request.match_info["upload_id"]
    if not re.fullmatch(r"[0-9a-f]{32}", upload_id):
        return web.json_response({"error": "invalid upload_id"}, status=400)

    stage_dir = STAGING_DIR / upload_id
    meta_path = stage_dir / "meta.json"
    if not meta_path.is_file():
        return web.json_response({"error": "upload not found"}, status=404)

    try:
        body = await request.json()
    except Exception:
        return web.json_response({"error": "invalid json"}, status=400)

    parts_count = int(body.get("parts", 0))
    expected_sha = str(body.get("sha256", "")).strip().lower()
    if parts_count <= 0:
        return web.json_response({"error": "invalid parts count"}, status=400)

    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    for i in range(parts_count):
        if not (stage_dir / f"part_{i:05d}").is_file():
            return web.json_response({"error": f"missing part {i}"}, status=400)

    merged_tmp = stage_dir / "merged.tmp"
    hasher = hashlib.sha256()
    total_size = 0

    def _merge_sync() -> tuple[int, str]:
        nonlocal total_size
        with open(merged_tmp, "wb") as out:
            for i in range(parts_count):
                part_path = stage_dir / f"part_{i:05d}"
                with open(part_path, "rb") as inp:
                    while True:
                        buf = inp.read(CHUNK_READ_SIZE)
                        if not buf:
                            break
                        out.write(buf)
                        hasher.update(buf)
                        total_size += len(buf)
        return total_size, hasher.hexdigest()

    # 合并大文件放到线程池执行，避免阻塞事件循环中的 SSE 心跳
    total_size, actual_sha = await asyncio.to_thread(_merge_sync)

    if total_size > MAX_FILE_BYTES:
        merged_tmp.unlink(missing_ok=True)
        return web.json_response({"error": "file too large"}, status=413)

    if expected_sha and expected_sha != actual_sha:
        merged_tmp.unlink(missing_ok=True)
        return web.json_response(
            {"error": "sha256 mismatch", "expected": expected_sha, "actual": actual_sha},
            status=400,
        )

    item = publish_drop(
        request.app["db"],
        merged_tmp,
        meta["target"],
        meta["filename"],
        total_size,
        actual_sha,
        meta["mime"],
    )
    shutil.rmtree(stage_dir, ignore_errors=True)
    return web.json_response(item, status=201)


async def handle_pending(request: web.Request) -> web.Response:
    """获取指定设备当前待签收的文件列表（按时间升序）。"""
    device = request.query.get("device", "").strip()
    if device not in VALID_DEVICES:
        return web.json_response({"error": "invalid device"}, status=400)

    now = time.time()
    rows = request.app["db"].execute(
        "SELECT * FROM drops WHERE target = ? AND expires_at > ? ORDER BY created_at ASC",
        (device, now),
    ).fetchall()
    return web.json_response({"items": [row_to_dict(r) for r in rows]})


async def handle_events(request: web.Request) -> web.StreamResponse:
    """SSE 实时事件流，供客户端在线秒收文件。"""
    device = request.query.get("device", "").strip()
    if device not in VALID_DEVICES:
        return web.json_response({"error": "invalid device"}, status=400)

    resp = web.StreamResponse(
        status=200,
        headers={
            "Content-Type": "text/event-stream; charset=utf-8",
            "Cache-Control": "no-cache, no-transform",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )
    await resp.prepare(request)
    await resp.write(b": connected\n\n")

    queue: asyncio.Queue = asyncio.Queue(maxsize=64)
    SUBSCRIBERS[device].add(queue)
    # 连接建立时把对端已登记的局域网信息同步一次，减少发送前的额外查询
    peer = "mac" if device == "phone" else "phone"
    peer_info = LAN_PEERS.get(peer)
    if peer_info and peer_info.get("ips") and peer_info.get("port", 0) > 0:
        init_payload = f"event: peer_lan\ndata: {json.dumps(peer_info, ensure_ascii=False)}\n\n"
        try:
            queue.put_nowait(init_payload)
        except asyncio.QueueFull:
            pass
    try:
        while True:
            try:
                msg = await asyncio.wait_for(queue.get(), timeout=SSE_HEARTBEAT_SEC)
                await resp.write(msg.encode("utf-8"))
            except asyncio.TimeoutError:
                await resp.write(b": ping\n\n")
    except (asyncio.CancelledError, ConnectionResetError, BrokenPipeError):
        pass
    finally:
        SUBSCRIBERS[device].discard(queue)
    return resp


async def handle_download(request: web.Request) -> web.StreamResponse:
    """流式下载投递文件，支持标准 HTTP Range 断点续传。"""
    drop_id = request.match_info["drop_id"]
    if not re.fullmatch(r"[0-9a-f]{32}", drop_id):
        return web.json_response({"error": "invalid id"}, status=400)

    row = request.app["db"].execute("SELECT * FROM drops WHERE id = ?", (drop_id,)).fetchone()
    blob_path = BLOBS_DIR / drop_id
    if not row or not blob_path.is_file():
        return web.json_response({"error": "not found"}, status=404)

    file_size = blob_path.stat().st_size
    start = 0
    end = file_size - 1
    status = 200

    range_header = request.headers.get("Range", "").strip()
    if range_header.startswith("bytes="):
        match = re.fullmatch(r"bytes=(\d*)-(\d*)", range_header)
        if match:
            s_str, e_str = match.groups()
            if s_str:
                start = int(s_str)
                end = int(e_str) if e_str else file_size - 1
            elif e_str:
                suffix = int(e_str)
                start = max(0, file_size - suffix)
                end = file_size - 1
            if start >= file_size or start > end:
                return web.Response(status=416, headers={"Content-Range": f"bytes */{file_size}"})
            end = min(end, file_size - 1)
            status = 206

    content_length = (end - start + 1) if file_size > 0 else 0
    encoded_name = urllib.parse.quote(row["filename"], safe="")
    headers = {
        "Content-Type": row["mime"] or "application/octet-stream",
        "Content-Length": str(content_length),
        "Accept-Ranges": "bytes",
        "X-Sha256": row["sha256"],
        "X-Filename": encoded_name,
        "Content-Disposition": f"attachment; filename*=UTF-8''{encoded_name}",
    }
    if status == 206:
        headers["Content-Range"] = f"bytes {start}-{end}/{file_size}"

    resp = web.StreamResponse(status=status, headers=headers)
    await resp.prepare(request)

    if content_length == 0:
        return resp

    remaining = content_length
    with open(blob_path, "rb") as f:
        f.seek(start)
        while remaining > 0:
            chunk = f.read(min(CHUNK_READ_SIZE, remaining))
            if not chunk:
                break
            await resp.write(chunk)
            remaining -= len(chunk)

    return resp


async def handle_ack(request: web.Request) -> web.Response:
    """幂等签收确认：删除暂存文件本体和元数据记录。"""
    drop_id = request.match_info["drop_id"]
    if not re.fullmatch(r"[0-9a-f]{32}", drop_id):
        return web.json_response({"error": "invalid id"}, status=400)

    conn: sqlite3.Connection = request.app["db"]
    cur = conn.execute("DELETE FROM drops WHERE id = ?", (drop_id,))
    conn.commit()
    blob_path = BLOBS_DIR / drop_id
    existed_blob = blob_path.exists()
    blob_path.unlink(missing_ok=True)
    return web.json_response({"ok": True, "deleted": cur.rowcount > 0 or existed_blob})


async def cleanup_loop(app: web.Application) -> None:
    """后台定期清理超时未签收文件和废弃分片目录。"""
    conn: sqlite3.Connection = app["db"]
    while True:
        try:
            now = time.time()
            expired = conn.execute("SELECT id FROM drops WHERE expires_at <= ?", (now,)).fetchall()
            for row in expired:
                (BLOBS_DIR / row["id"]).unlink(missing_ok=True)
                conn.execute("DELETE FROM drops WHERE id = ?", (row["id"],))
            if expired:
                conn.commit()

            # 清理孤立的 staging 临时文件/分片目录
            for entry in STAGING_DIR.iterdir():
                try:
                    age = now - entry.stat().st_mtime
                    if age > STAGING_TTL_SEC:
                        if entry.is_dir():
                            shutil.rmtree(entry, ignore_errors=True)
                        else:
                            entry.unlink(missing_ok=True)
                except OSError:
                    pass
        except asyncio.CancelledError:
            break
        except Exception as exc:
            print(f"[cleanup] error: {exc}", flush=True)
        await asyncio.sleep(CLEANUP_INTERVAL_SEC)


EMERGENCY_HTML = """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>QuickDrop 应急中转</title>
<style>
  body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; max-width: 560px; margin: 24px auto; padding: 0 16px; color: #1c1c1e; background: #f5f5f7; }
  .card { background: #fff; border-radius: 14px; padding: 18px; margin-bottom: 16px; box-shadow: 0 1px 4px rgba(0,0,0,.06); }
  h2 { margin: 0 0 12px; font-size: 18px; }
  input, select, button { font-size: 15px; padding: 10px 12px; border-radius: 10px; border: 1px solid #d1d1d6; box-sizing: border-box; }
  input[type=password], input[type=file], select { width: 100%; margin-bottom: 10px; }
  button { background: #007aff; color: #fff; border: none; cursor: pointer; font-weight: 600; }
  button.sec { background: #e5e5ea; color: #1c1c1e; }
  .row { display: flex; gap: 8px; align-items: center; }
  .item { display: flex; justify-content: space-between; align-items: center; padding: 10px 0; border-top: 1px solid #eee; gap: 10px; }
  .meta { font-size: 12px; color: #6e6e73; }
  #log { font-size: 13px; color: #007aff; min-height: 20px; margin-top: 8px; }
</style>
</head>
<body>
  <div class="card">
    <h2>QuickDrop 应急收发</h2>
    <input id="token" type="password" placeholder="粘贴访问密钥，自动记住在本浏览器">
    <div class="row">
      <select id="target">
        <option value="mac">发给 Mac（落入 ~/Downloads）</option>
        <option value="phone">发给手机（落入 Download）</option>
      </select>
    </div>
    <input id="files" type="file" multiple>
    <div class="row">
      <button onclick="sendFiles()" style="flex:1">发送文件</button>
      <button class="sec" onclick="refreshAll()">刷新待收</button>
    </div>
    <div id="log"></div>
  </div>
  <div class="card">
    <h2>待签收队列</h2>
    <div id="list" class="meta">填好密钥后点“刷新待收”查看</div>
  </div>
<script>
const tokEl = document.getElementById('token');
tokEl.value = localStorage.getItem('qd_token') || '';
tokEl.addEventListener('change', () => localStorage.setItem('qd_token', tokEl.value.trim()));
const log = (m) => document.getElementById('log').textContent = m;
const authHeaders = () => ({ 'Authorization': 'Bearer ' + tokEl.value.trim() });

async function uploadOne(file, target) {
  const CHUNK = 20 * 1024 * 1024;
  if (file.size <= CHUNK) {
    const r = await fetch('/api/upload?target=' + encodeURIComponent(target), {
      method: 'POST',
      headers: { ...authHeaders(), 'X-Filename': encodeURIComponent(file.name), 'Content-Type': file.type || 'application/octet-stream' },
      body: file
    });
    if (!r.ok) throw new Error('上传失败 ' + r.status);
    return;
  }
  const initRes = await fetch('/api/uploads/init', {
    method: 'POST',
    headers: { ...authHeaders(), 'Content-Type': 'application/json' },
    body: JSON.stringify({ target, filename: file.name, size: file.size, mime: file.type || 'application/octet-stream' })
  });
  if (!initRes.ok) throw new Error('初始化失败 ' + initRes.status);
  const { upload_id, chunk_size } = await initRes.json();
  const total = Math.ceil(file.size / chunk_size);
  for (let i = 0; i < total; i++) {
    log(`分片上传 ${file.name} (${i + 1}/${total})...`);
    const slice = file.slice(i * chunk_size, (i + 1) * chunk_size);
    const pr = await fetch(`/api/uploads/${upload_id}/part/${i}`, { method: 'PUT', headers: authHeaders(), body: slice });
    if (!pr.ok) throw new Error('分片失败 ' + pr.status);
  }
  const cr = await fetch(`/api/uploads/${upload_id}/complete`, {
    method: 'POST',
    headers: { ...authHeaders(), 'Content-Type': 'application/json' },
    body: JSON.stringify({ parts: total })
  });
  if (!cr.ok) throw new Error('合并失败 ' + cr.status);
}

async function sendFiles() {
  localStorage.setItem('qd_token', tokEl.value.trim());
  const files = document.getElementById('files').files;
  const target = document.getElementById('target').value;
  if (!files.length) return log('请先选择文件');
  try {
    for (const f of files) {
      log('正在发送 ' + f.name + '...');
      await uploadOne(f, target);
    }
    log('全部发送成功');
    document.getElementById('files').value = '';
    refreshAll();
  } catch (e) { log(e.message); }
}

async function refreshAll() {
  localStorage.setItem('qd_token', tokEl.value.trim());
  const listEl = document.getElementById('list');
  listEl.innerHTML = '';
  for (const dev of ['mac', 'phone']) {
    const r = await fetch('/api/pending?device=' + dev, { headers: authHeaders() });
    if (!r.ok) { listEl.textContent = '鉴权失败或请求出错：' + r.status; return; }
    const { items } = await r.json();
    for (const it of items) {
      const div = document.createElement('div');
      div.className = 'item';
      const mb = (it.size / 1024 / 1024).toFixed(2);
      const info = document.createElement('div');
      const title = document.createElement('div');
      title.textContent = it.filename;
      const meta = document.createElement('div');
      meta.className = 'meta';
      meta.textContent = `发给 ${dev} · ${mb} MB`;
      info.append(title, meta);
      div.append(info);
      const btns = document.createElement('div');
      btns.className = 'row';
      const dl = document.createElement('button');
      dl.textContent = '下载';
      dl.onclick = () => { window.open('/api/files/' + it.id + '?token=' + encodeURIComponent(tokEl.value.trim())); };
      const ack = document.createElement('button');
      ack.className = 'sec';
      ack.textContent = '签收删';
      ack.onclick = async () => { await fetch('/api/ack/' + it.id, { method: 'POST', headers: authHeaders() }); refreshAll(); };
      btns.append(dl, ack);
      div.append(btns);
      listEl.append(div);
    }
  }
  if (!listEl.children.length) listEl.textContent = '当前信箱为空';
}
</script>
</body>
</html>
"""


async def handle_index(_request: web.Request) -> web.Response:
    return web.Response(text=EMERGENCY_HTML, content_type="text/html", charset="utf-8")


async def on_startup(app: web.Application) -> None:
    app["cleanup_task"] = asyncio.create_task(cleanup_loop(app))


async def on_cleanup(app: web.Application) -> None:
    task: Optional[asyncio.Task] = app.get("cleanup_task")
    if task:
        task.cancel()
        try:
            await task
        except asyncio.CancelledError:
            pass
    app["db"].close()


def load_or_create_token() -> str:
    """加载访问密钥：优先环境变量，其次持久化文件 /data/.token，都不存在则自动生成。"""
    env_token = os.environ.get("QUICKDROP_TOKEN", "").strip()
    if env_token:
        return env_token

    DATA_DIR.mkdir(parents=True, exist_ok=True)
    token_file = DATA_DIR / ".token"
    if token_file.is_file():
        saved = token_file.read_text(encoding="utf-8").strip()
        if saved:
            print(f"[QuickDrop] 已从 {token_file} 加载访问密钥", flush=True)
            return saved

    generated = secrets.token_hex(32)
    token_file.write_text(generated + "\n", encoding="utf-8")
    try:
        os.chmod(token_file, 0o600)
    except OSError:
        pass
    print("=" * 64, flush=True)
    print(f"[QuickDrop] 首次启动已自动生成访问密钥并保存至 {token_file}：", flush=True)
    print(f"QUICKDROP_TOKEN={generated}", flush=True)
    print("请将该密钥填入 macOS 与 Android 客户端设置中。", flush=True)
    print("=" * 64, flush=True)
    return generated


def create_app() -> web.Application:
    global AUTH_TOKEN
    AUTH_TOKEN = load_or_create_token()
    app = web.Application(middlewares=[auth_middleware], client_max_size=0)
    app["db"] = init_storage()
    app.on_startup.append(on_startup)
    app.on_cleanup.append(on_cleanup)
    app.add_routes(
        [
            web.get("/", handle_index),
            web.get("/health", handle_health),
            web.post("/api/upload", handle_direct_upload),
            web.post("/api/uploads/init", handle_chunk_init),
            web.put("/api/uploads/{upload_id}/part/{index}", handle_chunk_part),
            web.post("/api/uploads/{upload_id}/complete", handle_chunk_complete),
            web.get("/api/pending", handle_pending),
            web.get("/api/events", handle_events),
            web.get("/api/files/{drop_id}", handle_download),
            web.post("/api/ack/{drop_id}", handle_ack),
            web.post("/api/lan/register", handle_lan_register),
            web.get("/api/lan/peer", handle_lan_peer),
            web.post("/api/lan/offer", handle_lan_offer),
        ]
    )
    return app


if __name__ == "__main__":
    web.run_app(create_app(), host=LISTEN_HOST, port=LISTEN_PORT, access_log=None)
