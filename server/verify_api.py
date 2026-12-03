#!/usr/bin/env python3
"""QuickDrop 服务端接口自测脚本（仅用 Python 标准库）。"""

import hashlib
import json
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request


def req(base: str, path: str, token: str = "", method: str = "GET", data: bytes = None, headers: dict = None):
    hdrs = {"User-Agent": "QuickDrop/1.0"}
    hdrs.update(headers or {})
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    r = urllib.request.Request(base + path, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(r, timeout=10) as resp:
            return resp.status, dict(resp.headers), resp.read()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read()


def main():
    base = sys.argv[1].rstrip("/")
    token = sys.argv[2]

    # 1. 健康检查
    code, _, body = req(base, "/health")
    assert code == 200 and json.loads(body)["ok"] is True, f"health failed: {code} {body}"

    # 2. 未鉴权必须返回 401
    code, _, _ = req(base, "/api/pending?device=mac")
    assert code == 401, f"expected 401, got {code}"

    # 3. 后台打开 SSE 监听 mac 设备，确认实时推送生效
    sse_events = []
    sse_ready = threading.Event()

    def listen_sse():
        r = urllib.request.Request(
            f"{base}/api/events?device=mac",
            headers={"Authorization": f"Bearer {token}", "User-Agent": "QuickDrop/1.0"},
        )
        with urllib.request.urlopen(r, timeout=15) as resp:
            for raw in resp:
                line = raw.decode("utf-8", errors="ignore").strip()
                if line == ": connected":
                    sse_ready.set()
                elif line.startswith("data: "):
                    sse_events.append(json.loads(line[6:]))
                    break

    t = threading.Thread(target=listen_sse, daemon=True)
    t.start()
    assert sse_ready.wait(5), "SSE did not connect in 5s"

    # 4. 错误 SHA-256 必须被拒绝
    payload = "你好 QuickDrop 测试内容 1234567890".encode("utf-8")
    good_sha = hashlib.sha256(payload).hexdigest()
    code, _, _ = req(
        base,
        "/api/upload?target=mac",
        token=token,
        method="POST",
        data=payload,
        headers={"X-Filename": urllib.parse.quote("测试文档.txt"), "X-Sha256": "0" * 64},
    )
    assert code == 400, f"bad sha should fail 400, got {code}"

    # 5. 正常直传 + SSE 秒收 + Range 断点续传 + 幂等 ACK
    code, _, body = req(
        base,
        "/api/upload?target=mac",
        token=token,
        method="POST",
        data=payload,
        headers={"X-Filename": urllib.parse.quote("数学作业 1.txt"), "X-Sha256": good_sha},
    )
    assert code == 201, f"direct upload failed: {code} {body}"
    item = json.loads(body)
    assert item["filename"] == "数学作业 1.txt" and item["sha256"] == good_sha

    t.join(timeout=5)
    assert len(sse_events) == 1 and sse_events[0]["id"] == item["id"], f"SSE mismatch: {sse_events}"

    # 测试 Range 断点下载后半段
    code, _, part = req(base, f"/api/files/{item['id']}", token=token, headers={"Range": "bytes=6-"})
    assert code == 206 and part == payload[6:], f"Range failed: {code} {part!r}"

    # 完整下载校验
    code, _, full = req(base, f"/api/files/{item['id']}", token=token)
    assert code == 200 and full == payload

    # 签收并验证幂等性
    code, _, b1 = req(base, f"/api/ack/{item['id']}", token=token, method="POST")
    assert code == 200 and json.loads(b1)["deleted"] is True
    code, _, b2 = req(base, f"/api/ack/{item['id']}", token=token, method="POST")
    assert code == 200 and json.loads(b2)["deleted"] is False

    # 6. 测试分片上传 + 合并校验
    big_data = b"A" * 1024 + b"B" * 2048 + b"C" * 512
    big_sha = hashlib.sha256(big_data).hexdigest()
    code, _, b_init = req(
        base,
        "/api/uploads/init",
        token=token,
        method="POST",
        data=json.dumps({"target": "phone", "filename": "大文件测试.bin", "size": len(big_data)}).encode(),
        headers={"Content-Type": "application/json"},
    )
    assert code == 201, f"chunk init failed: {code} {b_init}"
    uid = json.loads(b_init)["upload_id"]
    chunks = [big_data[:1024], big_data[1024:3072], big_data[3072:]]
    for idx, ch in enumerate(chunks):
        c, _, _ = req(base, f"/api/uploads/{uid}/part/{idx}", token=token, method="PUT", data=ch)
        assert c == 200, f"part {idx} failed: {c}"
    c, _, b_done = req(
        base,
        f"/api/uploads/{uid}/complete",
        token=token,
        method="POST",
        data=json.dumps({"parts": len(chunks), "sha256": big_sha}).encode(),
        headers={"Content-Type": "application/json"},
    )
    assert c == 201, f"complete failed: {c} {b_done}"
    item2 = json.loads(b_done)
    c, _, got = req(base, f"/api/files/{item2['id']}", token=token)
    assert c == 200 and got == big_data
    req(base, f"/api/ack/{item2['id']}", token=token, method="POST")

    # 确认两个信箱已空
    for dev in ("mac", "phone"):
        c, _, b = req(base, f"/api/pending?device={dev}", token=token)
        assert c == 200 and json.loads(b)["items"] == []

    print("ALL API TESTS PASSED!")


if __name__ == "__main__":
    main()
