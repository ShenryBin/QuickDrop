import AppKit
import CryptoKit
import Darwin
import Foundation
import Network
import ServiceManagement
import SwiftUI
import UniformTypeIdentifiers

// MARK: - 配置与数据模型

struct AppConfig: Codable {
    var serverUrl: String
    var token: String
    var downloadDir: String

    enum CodingKeys: String, CodingKey {
        case serverUrl = "server_url"
        case token
        case downloadDir = "download_dir"
    }

    static var configDir: URL {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent(".config/quickdrop", isDirectory: true)
    }

    static var configFile: URL { configDir.appendingPathComponent("config.json") }
    static var ackedFile: URL { configDir.appendingPathComponent("acked.json") }
    static var historyFile: URL { configDir.appendingPathComponent("history.json") }

    static var empty: AppConfig {
        AppConfig(serverUrl: "", token: "", downloadDir: "~/Downloads")
    }

    var isConfigured: Bool {
        let u = serverUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let t = token.trimmingCharacters(in: .whitespacesAndNewlines)
        return !u.isEmpty && !t.isEmpty && t != "replace-with-your-token"
    }

    static func load() throws -> AppConfig {
        let data = try Data(contentsOf: configFile)
        return try JSONDecoder().decode(AppConfig.self, from: data)
    }

    static func save(_ config: AppConfig) throws {
        try FileManager.default.createDirectory(at: configDir, withIntermediateDirectories: true)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(config)
        try data.write(to: configFile, options: .atomic)
        // 收紧配置文件权限，避免本机其他用户读取访问密钥
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: configFile.path)
    }

    var resolvedDownloadDir: URL {
        let expanded = (downloadDir as NSString).expandingTildeInPath
        return URL(fileURLWithPath: expanded, isDirectory: true)
    }
}

struct DropItem: Codable {
    let id: String
    let target: String
    let filename: String
    let size: Int64
    let sha256: String
    let mime: String
    let createdAt: Double

    enum CodingKeys: String, CodingKey {
        case id, target, filename, size, sha256, mime
        case createdAt = "created_at"
    }
}

struct PendingResponse: Codable {
    let items: [DropItem]
}

struct ChunkInitResponse: Codable {
    let uploadId: String
    let chunkSize: Int

    enum CodingKeys: String, CodingKey {
        case uploadId = "upload_id"
        case chunkSize = "chunk_size"
    }
}

struct HistoryRecord: Codable, Identifiable {
    let id: String
    let direction: String // "in" = 来自手机, "out" = 发往手机
    let filename: String
    let sizeBytes: Int64
    let localPath: String?
    let timeText: String

    var localURL: URL? {
        guard let p = localPath, !p.isEmpty else { return nil }
        return URL(fileURLWithPath: p)
    }

    var sizeText: String {
        ByteCountFormatter.string(fromByteCount: sizeBytes, countStyle: .file)
    }
}

// MARK: - 工具函数

let CHUNK_THRESHOLD: Int64 = 20 * 1024 * 1024
let LAN_THRESHOLD: Int64 = 2 * 1024 * 1024 // >= 2 MB 优先尝试同局域网直传
let LAN_DEFAULT_PORT: UInt16 = 18421

/// 获取本机真实局域网 IPv4 地址列表（过滤虚拟/代理网卡，优先 en0 Wi-Fi）
func getLocalLANIPs() -> [String] {
    var ifaddr: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else { return [] }
    defer { freeifaddrs(ifaddr) }

    let skipPrefixes = ["lo", "utun", "awdl", "llw", "bridge", "gif", "stf", "anpi", "ap", "vmenet", "docker"]
    var preferred: [String] = []
    var others: [String] = []

    var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
    while let cur = ptr {
        let iface = cur.pointee
        ptr = iface.ifa_next
        guard let addr = iface.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) else { continue }
        let flags = Int32(iface.ifa_flags)
        if (flags & IFF_UP) == 0 || (flags & IFF_LOOPBACK) != 0 { continue }

        let name = String(cString: iface.ifa_name)
        if skipPrefixes.contains(where: { name.hasPrefix($0) }) { continue }

        var hostBuf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let res = getnameinfo(addr, socklen_t(addr.pointee.sa_len), &hostBuf, socklen_t(hostBuf.count), nil, 0, NI_NUMERICHOST)
        guard res == 0 else { continue }
        let ip = String(cString: hostBuf)

        // 只保留 RFC1918 私有局域网网段，排除 169.254.x.x 和 198.18.x.x 等虚拟/链路地址
        let parts = ip.split(separator: ".").compactMap { Int($0) }
        guard parts.count == 4 else { continue }
        let isPrivate = (parts[0] == 192 && parts[1] == 168)
            || (parts[0] == 10)
            || (parts[0] == 172 && parts[1] >= 16 && parts[1] <= 31)
        guard isPrivate else { continue }

        if name == "en0" {
            if !preferred.contains(ip) { preferred.append(ip) }
        } else {
            if !others.contains(ip) { others.append(ip) }
        }
    }
    return preferred + others
}

func logMsg(_ text: String) {
    let ts = ISO8601DateFormatter().string(from: Date())
    fputs("[\(ts)] \(text)\n", stderr)
}

func sha256OfFile(_ url: URL) throws -> String {
    let handle = try FileHandle(forReadingFrom: url)
    defer { try? handle.close() }
    var hasher = SHA256()
    while true {
        let chunk = try handle.read(upToCount: 512 * 1024) ?? Data()
        if chunk.isEmpty { break }
        hasher.update(data: chunk)
    }
    return hasher.finalize().map { String(format: "%02x", $0) }.joined()
}

/// 生成不与已有文件重名的落盘路径（如 foo.jpg -> foo (1).jpg）
func uniqueDestinationURL(in dir: URL, filename: String) -> URL {
    let fm = FileManager.default
    let safeName = filename.replacingOccurrences(of: "/", with: "_")
    let candidate = dir.appendingPathComponent(safeName)
    if !fm.fileExists(atPath: candidate.path) {
        return candidate
    }
    let ns = safeName as NSString
    let ext = ns.pathExtension
    let stem = ext.isEmpty ? safeName : ns.deletingPathExtension
    var idx = 1
    while true {
        let nextName = ext.isEmpty ? "\(stem) (\(idx))" : "\(stem) (\(idx)).\(ext)"
        let nextURL = dir.appendingPathComponent(nextName)
        if !fm.fileExists(atPath: nextURL.path) {
            return nextURL
        }
        idx += 1
    }
}

func sendSystemNotification(title: String, body: String) {
    let escapedTitle = title.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
    let escapedBody = body.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
    let proc = Process()
    proc.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
    proc.arguments = ["-e", "display notification \"\(escapedBody)\" with title \"\(escapedTitle)\""]
    try? proc.run()
}

// MARK: - 网络传输客户端

final class QuickDropClient {
    let config: AppConfig
    let session: URLSession

    init(config: AppConfig) {
        self.config = config
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 60
        cfg.timeoutIntervalForResource = 3600
        self.session = URLSession(configuration: cfg)
    }

    private func makeRequest(path: String, method: String = "GET") throws -> URLRequest {
        let base = config.serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard let url = URL(string: base + path) else {
            throw NSError(domain: "QuickDrop", code: 1, userInfo: [NSLocalizedDescriptionKey: "无效服务器地址"])
        }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.setValue("Bearer \(config.token)", forHTTPHeaderField: "Authorization")
        req.setValue("QuickDrop/1.0", forHTTPHeaderField: "User-Agent")
        return req
    }

    func fetchPending(device: String = "mac") async throws -> [DropItem] {
        let req = try makeRequest(path: "/api/pending?device=\(device)")
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, http.statusCode == 200 else {
            throw NSError(domain: "QuickDrop", code: 2, userInfo: [NSLocalizedDescriptionKey: "拉取待收列表失败"])
        }
        return try JSONDecoder().decode(PendingResponse.self, from: data).items
    }

    /// 供设置窗口「测试连接」按钮使用，返回精确错误提示
    func testConnection() async throws {
        let req = try makeRequest(path: "/api/pending?device=mac")
        let (_, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NSError(domain: "QuickDrop", code: -1, userInfo: [NSLocalizedDescriptionKey: "服务器无响应"])
        }
        if http.statusCode == 200 {
            return
        } else if http.statusCode == 401 || http.statusCode == 403 {
            throw NSError(domain: "QuickDrop", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: "访问密钥无效或被拒绝 (HTTP \(http.statusCode))"])
        } else {
            throw NSError(domain: "QuickDrop", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: "服务器返回异常状态 (HTTP \(http.statusCode))"])
        }
    }

    func ackDrop(id: String) async throws {
        let req = try makeRequest(path: "/api/ack/\(id)", method: "POST")
        let (_, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw NSError(domain: "QuickDrop", code: 3, userInfo: [NSLocalizedDescriptionKey: "签收确认失败"])
        }
    }

    func downloadAndSave(item: DropItem) async throws -> URL {
        let req = try makeRequest(path: "/api/files/\(item.id)")
        let (tempFile, resp) = try await session.download(for: req)
        defer { try? FileManager.default.removeItem(at: tempFile) }

        guard let http = resp as? HTTPURLResponse, http.statusCode == 200 else {
            throw NSError(domain: "QuickDrop", code: 4, userInfo: [NSLocalizedDescriptionKey: "下载失败"])
        }

        let actualSha = try sha256OfFile(tempFile)
        if !item.sha256.isEmpty && actualSha.lowercased() != item.sha256.lowercased() {
            throw NSError(domain: "QuickDrop", code: 5, userInfo: [NSLocalizedDescriptionKey: "文件完整性校验失败"])
        }

        let downloadDir = config.resolvedDownloadDir
        try FileManager.default.createDirectory(at: downloadDir, withIntermediateDirectories: true)

        let stagingLocal = downloadDir.appendingPathComponent(".quickdrop-\(item.id).part")
        try? FileManager.default.removeItem(at: stagingLocal)
        try FileManager.default.copyItem(at: tempFile, to: stagingLocal)

        let finalURL = uniqueDestinationURL(in: downloadDir, filename: item.filename)
        try FileManager.default.moveItem(at: stagingLocal, to: finalURL)
        return finalURL
    }

    func uploadFile(fileURL: URL, target: String = "phone") async throws -> DropItem {
        let attrs = try FileManager.default.attributesOfItem(atPath: fileURL.path)
        let fileSize = (attrs[.size] as? NSNumber)?.int64Value ?? 0
        let filename = fileURL.lastPathComponent
        let sha256 = try sha256OfFile(fileURL)

        if fileSize <= CHUNK_THRESHOLD {
            var req = try makeRequest(path: "/api/upload?target=\(target)", method: "POST")
            let encodedName = filename.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? filename
            req.setValue(encodedName, forHTTPHeaderField: "X-Filename")
            req.setValue(sha256, forHTTPHeaderField: "X-Sha256")
            req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            let (data, resp) = try await session.upload(for: req, fromFile: fileURL)
            guard let http = resp as? HTTPURLResponse, http.statusCode == 201 else {
                let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
                throw NSError(domain: "QuickDrop", code: code, userInfo: [NSLocalizedDescriptionKey: "上传失败 HTTP \(code)"])
            }
            return try JSONDecoder().decode(DropItem.self, from: data)
        }

        var initReq = try makeRequest(path: "/api/uploads/init", method: "POST")
        initReq.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let initBody: [String: Any] = [
            "target": target,
            "filename": filename,
            "size": fileSize,
            "mime": "application/octet-stream"
        ]
        initReq.httpBody = try JSONSerialization.data(withJSONObject: initBody)
        let (initData, initResp) = try await session.data(for: initReq)
        guard let initHttp = initResp as? HTTPURLResponse, initHttp.statusCode == 201 else {
            throw NSError(domain: "QuickDrop", code: 10, userInfo: [NSLocalizedDescriptionKey: "初始化分片上传失败"])
        }
        let initInfo = try JSONDecoder().decode(ChunkInitResponse.self, from: initData)

        let handle = try FileHandle(forReadingFrom: fileURL)
        defer { try? handle.close() }
        var partIndex = 0
        while true {
            let chunk = try handle.read(upToCount: initInfo.chunkSize) ?? Data()
            if chunk.isEmpty { break }
            var partReq = try makeRequest(path: "/api/uploads/\(initInfo.uploadId)/part/\(partIndex)", method: "PUT")
            partReq.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            let (_, partResp) = try await session.upload(for: partReq, from: chunk)
            guard let partHttp = partResp as? HTTPURLResponse, partHttp.statusCode == 200 else {
                throw NSError(domain: "QuickDrop", code: 11, userInfo: [NSLocalizedDescriptionKey: "上传第 \(partIndex + 1) 分片失败"])
            }
            partIndex += 1
        }

        var doneReq = try makeRequest(path: "/api/uploads/\(initInfo.uploadId)/complete", method: "POST")
        doneReq.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let doneBody: [String: Any] = ["parts": partIndex, "sha256": sha256]
        doneReq.httpBody = try JSONSerialization.data(withJSONObject: doneBody)
        let (doneData, doneResp) = try await session.data(for: doneReq)
        guard let doneHttp = doneResp as? HTTPURLResponse, doneHttp.statusCode == 201 else {
            throw NSError(domain: "QuickDrop", code: 12, userInfo: [NSLocalizedDescriptionKey: "合并分片失败"])
        }
        return try JSONDecoder().decode(DropItem.self, from: doneData)
    }

    /// 向 VPS 上报本机局域网地址和监听端口，供手机端缓存直连
    func registerLAN(ips: [String], port: UInt16) async {
        guard port > 0 else { return }
        do {
            var req = try makeRequest(path: "/api/lan/register", method: "POST")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            let body: [String: Any] = ["device": "mac", "ips": ips, "port": Int(port)]
            req.httpBody = try JSONSerialization.data(withJSONObject: body)
            _ = try await session.data(for: req)
        } catch {
            logMsg("上报局域网地址失败: \(error.localizedDescription)")
        }
    }

    /// 通过 VPS 向手机推送局域网直传邀约，返回手机是否在线收到
    func sendLANOffer(offerId: String, filename: String, size: Int64, sha256: String, ips: [String], port: UInt16) async -> Bool {
        do {
            var req = try makeRequest(path: "/api/lan/offer", method: "POST")
            req.timeoutInterval = 4
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            let body: [String: Any] = [
                "offer_id": offerId,
                "target": "phone",
                "filename": filename,
                "size": size,
                "sha256": sha256,
                "mime": "application/octet-stream",
                "ips": ips,
                "port": Int(port)
            ]
            req.httpBody = try JSONSerialization.data(withJSONObject: body)
            let (data, resp) = try await session.data(for: req)
            guard let http = resp as? HTTPURLResponse, http.statusCode == 200,
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let delivered = obj["delivered"] as? Bool else {
                return false
            }
            return delivered
        } catch {
            return false
        }
    }
}

// MARK: - 本地局域网极速直传服务（空闲时内核阻塞，零 CPU 占用）

final class LanOfferState {
    let id: String
    let fileURL: URL
    let filename: String
    let size: Int64
    let sha256: String

    private let lock = NSLock()
    private var _claimed = false
    private var _completed = false
    private var _failed = false

    let claimSem = DispatchSemaphore(value: 0)
    let doneSem = DispatchSemaphore(value: 0)

    init(id: String, fileURL: URL, filename: String, size: Int64, sha256: String) {
        self.id = id
        self.fileURL = fileURL
        self.filename = filename
        self.size = size
        self.sha256 = sha256
    }

    var isClaimed: Bool { lock.withLock { _claimed } }
    var isCompleted: Bool { lock.withLock { _completed } }

    func markClaimed() {
        let shouldSignal = lock.withLock { () -> Bool in
            if _claimed { return false }
            _claimed = true
            return true
        }
        if shouldSignal { claimSem.signal() }
    }

    func markCompleted() {
        let shouldSignal = lock.withLock { () -> Bool in
            if _completed { return false }
            _completed = true
            return true
        }
        if shouldSignal { doneSem.signal() }
    }

    func markFailed() {
        let shouldSignal = lock.withLock { () -> Bool in
            if _completed || _failed { return false }
            _failed = true
            return true
        }
        if shouldSignal { doneSem.signal() }
    }
}

final class LocalLANServer {
    private var token: String
    private var downloadDir: URL
    private let configLock = NSLock()

    private var listenFd: Int32 = -1
    private var isStopped = false
    private(set) var port: UInt16 = 0

    private var offers: [String: LanOfferState] = [:]
    private let offersLock = NSLock()

    var onReceivedFile: ((URL, Int64) -> Void)?

    init(token: String, downloadDir: URL) {
        self.token = token
        self.downloadDir = downloadDir
    }

    func updateConfig(token: String, downloadDir: URL) {
        configLock.withLock {
            self.token = token
            self.downloadDir = downloadDir
        }
    }

    private func currentToken() -> String {
        configLock.withLock { token }
    }

    private func currentDownloadDir() -> URL {
        configLock.withLock { downloadDir }
    }

    func registerOffer(id: String, fileURL: URL, filename: String, size: Int64, sha256: String) -> LanOfferState {
        let state = LanOfferState(id: id, fileURL: fileURL, filename: filename, size: size, sha256: sha256)
        offersLock.withLock { offers[id] = state }
        return state
    }

    func removeOffer(id: String) {
        offersLock.withLock { _ = offers.removeValue(forKey: id) }
    }

    private func getOffer(id: String) -> LanOfferState? {
        offersLock.withLock { offers[id] }
    }

    func start() {
        guard listenFd < 0 else { return }
        signal(SIGPIPE, SIG_IGN)

        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else {
            logMsg("创建局域网监听 socket 失败")
            return
        }

        var reuse: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))

        func tryBind(_ bindPort: UInt16) -> Bool {
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = bindPort.bigEndian
            addr.sin_addr = in_addr(s_addr: INADDR_ANY.bigEndian)
            return withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) == 0
                }
            }
        }

        // 优先绑定固定端口 18421，避免防火墙重复弹窗；若被占用则由系统分配随机端口
        if !tryBind(LAN_DEFAULT_PORT) && !tryBind(0) {
            Darwin.close(fd)
            logMsg("绑定局域网监听端口失败")
            return
        }

        guard Darwin.listen(fd, 16) == 0 else {
            Darwin.close(fd)
            logMsg("监听局域网端口失败")
            return
        }

        var boundAddr = sockaddr_in()
        var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let okName = withUnsafeMutablePointer(to: &boundAddr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.getsockname(fd, $0, &addrLen) == 0
            }
        }
        self.port = okName ? UInt16(bigEndian: boundAddr.sin_port) : LAN_DEFAULT_PORT
        self.listenFd = fd
        self.isStopped = false
        logMsg("局域网直传服务已监听端口 \(self.port)")

        DispatchQueue.global(qos: .utility).async { [weak self] in
            self?.acceptLoop(fd: fd)
        }
    }

    func stop() {
        isStopped = true
        if listenFd >= 0 {
            Darwin.shutdown(listenFd, SHUT_RDWR)
            Darwin.close(listenFd)
            listenFd = -1
        }
        port = 0
    }

    private func acceptLoop(fd: Int32) {
        while !isStopped {
            var clientAddr = sockaddr_in()
            var clientLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let clientFd = withUnsafeMutablePointer(to: &clientAddr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.accept(fd, $0, &clientLen)
                }
            }
            if clientFd < 0 {
                if isStopped { break }
                if errno == EINTR { continue }
                usleep(50_000)
                continue
            }
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.handleConnection(clientFd: clientFd)
            }
        }
    }

    private func handleConnection(clientFd: Int32) {
        defer { Darwin.close(clientFd) }

        var noSigPipe: Int32 = 1
        setsockopt(clientFd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
        var rcvTv = timeval(tv_sec: 30, tv_usec: 0)
        setsockopt(clientFd, SOL_SOCKET, SO_RCVTIMEO, &rcvTv, socklen_t(MemoryLayout<timeval>.size))
        var sndTv = timeval(tv_sec: 60, tv_usec: 0)
        setsockopt(clientFd, SOL_SOCKET, SO_SNDTIMEO, &sndTv, socklen_t(MemoryLayout<timeval>.size))

        guard let (headerText, leftover) = readHTTPHeaders(fd: clientFd) else {
            sendSimpleResponse(fd: clientFd, status: "400 Bad Request", body: #"{"error":"bad request"}"#)
            return
        }

        let lines = headerText.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else {
            sendSimpleResponse(fd: clientFd, status: "400 Bad Request", body: #"{"error":"bad request"}"#)
            return
        }
        let reqParts = requestLine.split(separator: " ")
        guard reqParts.count >= 2 else {
            sendSimpleResponse(fd: clientFd, status: "400 Bad Request", body: #"{"error":"bad request"}"#)
            return
        }
        let method = String(reqParts[0])
        let rawPath = String(reqParts[1])
        let path = rawPath.split(separator: "?").first.map(String.init) ?? rawPath

        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            if let colon = line.firstIndex(of: ":") {
                let key = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
                let val = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                headers[key] = val
            }
        }

        // 严格校验 Bearer Token
        let expectedAuth = "Bearer \(currentToken())"
        guard let auth = headers["authorization"], !currentToken().isEmpty, auth == expectedAuth else {
            sendSimpleResponse(fd: clientFd, status: "401 Unauthorized", body: #"{"error":"unauthorized"}"#)
            return
        }

        if method == "GET" && path == "/lan/ping" {
            sendSimpleResponse(fd: clientFd, status: "200 OK", body: #"{"ok":true}"#)
        } else if method == "POST" && path == "/lan/upload" {
            handleUpload(fd: clientFd, headers: headers, leftover: leftover)
        } else if method == "GET" && path.hasPrefix("/lan/file/") {
            let offerId = String(path.dropFirst("/lan/file/".count))
            handleDownloadOffer(fd: clientFd, offerId: offerId)
        } else if method == "POST" && path.hasPrefix("/lan/ack/") {
            let offerId = String(path.dropFirst("/lan/ack/".count))
            handleAckOffer(fd: clientFd, offerId: offerId)
        } else {
            sendSimpleResponse(fd: clientFd, status: "404 Not Found", body: #"{"error":"not found"}"#)
        }
    }

    private func readHTTPHeaders(fd: Int32) -> (String, Data)? {
        var buffer = Data()
        let delimiter = Data([0x0D, 0x0A, 0x0D, 0x0A]) // \r\n\r\n
        var chunk = [UInt8](repeating: 0, count: 4096)

        while buffer.count < 32 * 1024 {
            if let range = buffer.range(of: delimiter) {
                let headerData = buffer.subdata(in: 0..<range.lowerBound)
                let leftover = buffer.subdata(in: range.upperBound..<buffer.count)
                guard let headerStr = String(data: headerData, encoding: .utf8) else { return nil }
                return (headerStr, leftover)
            }
            let n = Darwin.recv(fd, &chunk, chunk.count, 0)
            if n <= 0 { return nil }
            buffer.append(chunk, count: n)
        }
        return nil
    }

    private func handleUpload(fd: Int32, headers: [String: String], leftover: Data) {
        guard let lenStr = headers["content-length"], let contentLength = Int64(lenStr), contentLength >= 0 else {
            sendSimpleResponse(fd: clientFdOr(fd), status: "411 Length Required", body: #"{"error":"missing content-length"}"#)
            return
        }
        let rawName = headers["x-filename"] ?? "drop_\(Int(Date().timeIntervalSince1970))"
        let decodedName = rawName.removingPercentEncoding ?? rawName
        let safeName = decodedName.replacingOccurrences(of: "/", with: "_").trimmingCharacters(in: .whitespacesAndNewlines)
        let filename = safeName.isEmpty ? "drop_\(Int(Date().timeIntervalSince1970))" : safeName
        let expectedSha = (headers["x-sha256"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        let dir = currentDownloadDir()
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            sendSimpleResponse(fd: fd, status: "500 Internal Server Error", body: #"{"error":"mkdir failed"}"#)
            return
        }

        let stagingURL = dir.appendingPathComponent(".quickdrop-lan-\(UUID().uuidString).part")
        FileManager.default.createFile(atPath: stagingURL.path, contents: nil)
        guard let handle = try? FileHandle(forWritingTo: stagingURL) else {
            try? FileManager.default.removeItem(at: stagingURL)
            sendSimpleResponse(fd: fd, status: "500 Internal Server Error", body: #"{"error":"open file failed"}"#)
            return
        }

        var hasher = SHA256()
        var written: Int64 = 0
        var ioFailed = false

        func writeBytes(_ data: Data) -> Bool {
            guard !data.isEmpty else { return true }
            do {
                try handle.write(contentsOf: data)
                hasher.update(data: data)
                written += Int64(data.count)
                return true
            } catch {
                return false
            }
        }

        if !leftover.isEmpty {
            let take = Int(min(Int64(leftover.count), contentLength))
            if !writeBytes(leftover.prefix(take)) {
                ioFailed = true
            }
        }

        var buf = [UInt8](repeating: 0, count: 256 * 1024)
        while !ioFailed && written < contentLength {
            let toRead = Int(min(Int64(buf.count), contentLength - written))
            let n = Darwin.recv(fd, &buf, toRead, 0)
            if n <= 0 {
                ioFailed = true
                break
            }
            let slice = Data(bytes: buf, count: n)
            if !writeBytes(slice) {
                ioFailed = true
                break
            }
        }

        try? handle.close()

        if ioFailed || written != contentLength {
            try? FileManager.default.removeItem(at: stagingURL)
            sendSimpleResponse(fd: fd, status: "400 Bad Request", body: #"{"error":"incomplete body"}"#)
            return
        }

        let actualSha = hasher.finalize().map { String(format: "%02x", $0) }.joined()
        if !expectedSha.isEmpty && actualSha != expectedSha {
            try? FileManager.default.removeItem(at: stagingURL)
            sendSimpleResponse(fd: fd, status: "400 Bad Request", body: #"{"error":"sha256 mismatch"}"#)
            return
        }

        let finalURL = uniqueDestinationURL(in: dir, filename: filename)
        do {
            try FileManager.default.moveItem(at: stagingURL, to: finalURL)
        } catch {
            try? FileManager.default.removeItem(at: stagingURL)
            sendSimpleResponse(fd: fd, status: "500 Internal Server Error", body: #"{"error":"move failed"}"#)
            return
        }

        sendSimpleResponse(fd: fd, status: "201 Created", body: #"{"ok":true}"#)
        logMsg("⚡ 局域网已收到文件: \(finalURL.path)")
        onReceivedFile?(finalURL, written)
    }

    private func clientFdOr(_ fd: Int32) -> Int32 { fd }

    private func handleDownloadOffer(fd: Int32, offerId: String) {
        guard let offer = getOffer(id: offerId) else {
            sendSimpleResponse(fd: fd, status: "404 Not Found", body: #"{"error":"offer not found"}"#)
            return
        }
        // 标记已被手机接管，通知发送协程取消 VPS 回退倒计时
        offer.markClaimed()

        guard let handle = try? FileHandle(forReadingFrom: offer.fileURL) else {
            offer.markFailed()
            sendSimpleResponse(fd: fd, status: "500 Internal Server Error", body: #"{"error":"open file failed"}"#)
            return
        }
        defer { try? handle.close() }

        let encodedName = offer.filename.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? offer.filename
        let header = "HTTP/1.1 200 OK\r\n"
            + "Content-Type: application/octet-stream\r\n"
            + "Content-Length: \(offer.size)\r\n"
            + "X-Sha256: \(offer.sha256)\r\n"
            + "X-Filename: \(encodedName)\r\n"
            + "Connection: close\r\n\r\n"

        guard let headerData = header.data(using: .utf8), sendAll(fd: fd, data: headerData) else {
            offer.markFailed()
            return
        }

        while true {
            guard let chunk = try? handle.read(upToCount: 256 * 1024), !chunk.isEmpty else {
                break
            }
            if !sendAll(fd: fd, data: chunk) {
                offer.markFailed()
                return
            }
        }
    }

    private func handleAckOffer(fd: Int32, offerId: String) {
        if let offer = getOffer(id: offerId) {
            offer.markCompleted()
        }
        sendSimpleResponse(fd: fd, status: "200 OK", body: #"{"ok":true}"#)
    }

    private func sendSimpleResponse(fd: Int32, status: String, body: String) {
        let bodyData = body.data(using: .utf8) ?? Data()
        let header = "HTTP/1.1 \(status)\r\n"
            + "Content-Type: application/json; charset=utf-8\r\n"
            + "Content-Length: \(bodyData.count)\r\n"
            + "Connection: close\r\n\r\n"
        if let hData = header.data(using: .utf8) {
            _ = sendAll(fd: fd, data: hData)
        }
        if !bodyData.isEmpty {
            _ = sendAll(fd: fd, data: bodyData)
        }
    }

    private func sendAll(fd: Int32, data: Data) -> Bool {
        return data.withUnsafeBytes { rawBuf -> Bool in
            guard let base = rawBuf.baseAddress else { return true }
            var totalSent = 0
            let totalLen = rawBuf.count
            while totalSent < totalLen {
                let n = Darwin.send(fd, base.advanced(by: totalSent), totalLen - totalSent, 0)
                if n <= 0 {
                    if errno == EINTR { continue }
                    return false
                }
                totalSent += n
            }
            return true
        }
    }
}

// MARK: - 已签收 ID 本地幂等缓存

final class AckStore {
    private var ids: [String] = []
    private let lock = NSLock()

    init() {
        if let data = try? Data(contentsOf: AppConfig.ackedFile),
           let loaded = try? JSONDecoder().decode([String].self, from: data) {
            ids = loaded
        }
    }

    func contains(_ id: String) -> Bool {
        lock.withLock { ids.contains(id) }
    }

    func record(_ id: String) {
        lock.withLock {
            if !ids.contains(id) {
                ids.append(id)
                if ids.count > 500 {
                    ids.removeFirst(ids.count - 500)
                }
                if let data = try? JSONEncoder().encode(ids) {
                    try? FileManager.default.createDirectory(at: AppConfig.configDir, withIntermediateDirectories: true)
                    try? data.write(to: AppConfig.ackedFile)
                }
            }
        }
    }
}

// MARK: - SSE 实时监听 + 心跳看门狗

final class SSEWatcher: NSObject, URLSessionDataDelegate {
    private let config: AppConfig
    private var session: URLSession!
    private var task: URLSessionDataTask?
    private var buffer = Data()
    private var currentEvent = "drop"
    private var lastActivity = Date()
    private var watchdogTimer: Timer?
    private var retryDelay: TimeInterval = 1.5
    private var isStopped = false

    var onStatusChange: ((Bool) -> Void)?
    var onDropEvent: ((DropItem) -> Void)?
    var onConnected: (() -> Void)?

    init(config: AppConfig) {
        self.config = config
        super.init()
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 60
        cfg.timeoutIntervalForResource = 0
        self.session = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
    }

    func start() {
        isStopped = false
        connect()
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.watchdogTimer?.invalidate()
            self.watchdogTimer = Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [weak self] _ in
                guard let self = self, !self.isStopped else { return }
                if Date().timeIntervalSince(self.lastActivity) > 45 {
                    logMsg("SSE 心跳超时，主动重连")
                    self.reconnectNow()
                }
            }
        }
    }

    func reconnectNow() {
        guard !isStopped else { return }
        task?.cancel()
        task = nil
        retryDelay = 1.5
        connect()
    }

    func stop() {
        isStopped = true
        watchdogTimer?.invalidate()
        task?.cancel()
        session.invalidateAndCancel()
    }

    private func connect() {
        guard !isStopped else { return }
        let base = config.serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard let url = URL(string: base + "/api/events?device=mac") else { return }
        var req = URLRequest(url: url)
        req.setValue("Bearer \(config.token)", forHTTPHeaderField: "Authorization")
        req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        req.setValue("QuickDrop/1.0", forHTTPHeaderField: "User-Agent")
        buffer.removeAll()
        lastActivity = Date()
        let t = session.dataTask(with: req)
        task = t
        t.resume()
    }

    private func scheduleReconnect() {
        guard !isStopped else { return }
        DispatchQueue.main.async { self.onStatusChange?(false) }
        let delay = retryDelay
        retryDelay = min(retryDelay * 1.8, 30)
        DispatchQueue.global().asyncAfter(deadline: .now() + delay) { [weak self] in
            self?.connect()
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        if let http = response as? HTTPURLResponse, http.statusCode == 200 {
            lastActivity = Date()
            retryDelay = 1.5
            DispatchQueue.main.async {
                self.onStatusChange?(true)
                self.onConnected?()
            }
            completionHandler(.allow)
        } else {
            completionHandler(.cancel)
            scheduleReconnect()
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lastActivity = Date()
        buffer.append(data)
        while let range = buffer.range(of: Data([0x0A])) {
            let lineData = buffer.subdata(in: 0..<range.lowerBound)
            buffer.removeSubrange(0..<range.upperBound)
            guard let line = String(data: lineData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) else {
                continue
            }
            if line.isEmpty {
                currentEvent = "drop"
            } else if line.hasPrefix("event: ") {
                currentEvent = String(line.dropFirst(7)).trimmingCharacters(in: .whitespaces)
            } else if line.hasPrefix("data: ") && currentEvent == "drop" {
                let jsonStr = String(line.dropFirst(6))
                if let payload = jsonStr.data(using: .utf8),
                   let item = try? JSONDecoder().decode(DropItem.self, from: payload) {
                    DispatchQueue.main.async { self.onDropEvent?(item) }
                }
            }
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let err = error as NSError?, err.code == NSURLErrorCancelled { return }
        logMsg("SSE 连接断开: \(error?.localizedDescription ?? "EOF")")
        scheduleReconnect()
    }
}

// MARK: - SwiftUI 响应式状态容器

@MainActor
final class AppState: ObservableObject {
    @Published var isOnline = false
    @Published var activeJobs = 0
    @Published var history: [HistoryRecord] = []
    @Published var toastText: String?
    @Published var isDropTargeted = false
    @Published var isZoneHover = false
    @Published var isPinHover = false
    @Published var hoveredRowId: String?
    @Published var isPinned = false

    var onPickFiles: (() -> Void)?
    var onSendURLs: (([URL]) -> Void)?
    var onCheckNow: (() -> Void)?
    var onOpenDownloads: (() -> Void)?
    var onRevealFile: ((URL) -> Void)?
    var onTogglePin: (() -> Void)?
    var onQuit: (() -> Void)?

    private var toastTimer: Timer?

    init() {
        loadHistory()
    }

    func loadHistory() {
        if let data = try? Data(contentsOf: AppConfig.historyFile),
           let items = try? JSONDecoder().decode([HistoryRecord].self, from: data) {
            history = items
        }
    }

    func addHistory(direction: String, filename: String, sizeBytes: Int64, url: URL?) {
        let df = DateFormatter()
        df.dateFormat = "HH:mm"
        let rec = HistoryRecord(
            id: UUID().uuidString,
            direction: direction,
            filename: filename,
            sizeBytes: sizeBytes,
            localPath: url?.path,
            timeText: df.string(from: Date())
        )
        history.insert(rec, at: 0)
        if history.count > 20 {
            history.removeLast(history.count - 20)
        }
        saveHistory()
    }

    func clearHistory() {
        history.removeAll()
        saveHistory()
    }

    func showToast(_ message: String) {
        toastText = message
        toastTimer?.invalidate()
        toastTimer = Timer.scheduledTimer(withTimeInterval: 3.0, repeats: false) { [weak self] _ in
            Task { @MainActor in
                withAnimation(.easeOut(duration: 0.2)) {
                    self?.toastText = nil
                }
            }
        }
    }

    private func saveHistory() {
        if let data = try? JSONEncoder().encode(history) {
            try? FileManager.default.createDirectory(at: AppConfig.configDir, withIntermediateDirectories: true)
            try? data.write(to: AppConfig.historyFile)
        }
    }
}

// MARK: - 原生毛玻璃 SwiftUI 浮窗界面

struct PopoverView: View {
    @ObservedObject var state: AppState

    // 统一使用 macOS 原生系统绿，与状态圆点保持一致
    private let nativeGreen = Color(nsColor: .systemGreen)

    var body: some View {
        VStack(spacing: 10) {
            headerBar
                .padding(.horizontal, 14)
                .padding(.top, 12)

            dropZone
                .padding(.horizontal, 12)
                .padding(.bottom, 12)
        }
        .frame(width: 248, height: 164)
    }

    private var headerBar: some View {
        HStack(spacing: 7) {
            Text("QuickDrop")
                .font(.system(size: 14, weight: .semibold))
                .tracking(-0.2)

            statusDot

            Spacer()

            // 用多层 opacity 叠化实现真正的逐帧渐变（避免 ShapeStyle 硬切）
            Button {
                state.onTogglePin?()
            } label: {
                ZStack {
                    Image(systemName: "pin")
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(.secondary)
                        .opacity((state.isPinned || state.isPinHover) ? 0 : 1)

                    Image(systemName: "pin")
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(nativeGreen)
                        .opacity((!state.isPinned && state.isPinHover) ? 1 : 0)

                    Image(systemName: "pin.fill")
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(nativeGreen)
                        .opacity(state.isPinned ? 1 : 0)
                }
                .frame(width: 24, height: 24)
                .contentShape(Rectangle())
                .animation(.easeInOut(duration: 0.26), value: state.isPinHover)
                .animation(.easeInOut(duration: 0.26), value: state.isPinned)
            }
            .buttonStyle(.plain)
            .focusable(false)
            .onHover { hovering in
                state.isPinHover = hovering
            }
            .help(state.isPinned ? "取消固定浮窗" : "固定浮窗")
        }
    }

    private var statusDot: some View {
        // 使用 macOS 原生系统语义色，无外发光，贴合系统原生指示灯质感
        let dotColor: Color = state.activeJobs > 0
            ? Color(nsColor: .systemBlue)
            : (state.isOnline ? Color(nsColor: .systemGreen) : Color(nsColor: .systemOrange))
        let tip: String = state.activeJobs > 0
            ? "传输中 (\(state.activeJobs))"
            : (state.isOnline ? "已连接" : "重连中")

        return Circle()
            .fill(dotColor)
            .overlay(
                Circle()
                    .strokeBorder(Color.black.opacity(0.18), lineWidth: 0.5)
            )
            .frame(width: 7.5, height: 7.5)
            .help(tip)
    }

    private var dropZone: some View {
        let isSuccess = !state.isDropTargeted && state.activeJobs == 0 && state.toastText != nil
        let isBusy = !state.isDropTargeted && state.activeJobs > 0

        let borderColor: Color = {
            if state.isDropTargeted { return nativeGreen.opacity(0.85) }
            if isSuccess { return nativeGreen.opacity(0.45) }
            if state.isZoneHover { return Color.primary.opacity(0.24) }
            return Color.primary.opacity(0.12)
        }()

        let fillColor: Color = {
            if state.isDropTargeted { return nativeGreen.opacity(0.12) }
            if isSuccess { return nativeGreen.opacity(0.07) }
            if state.isZoneHover { return Color.primary.opacity(0.075) }
            return Color.primary.opacity(0.045)
        }()

        let iconBg: Color = {
            if state.isDropTargeted || isSuccess { return nativeGreen.opacity(0.18) }
            if isBusy { return Color(nsColor: .systemBlue).opacity(0.16) }
            return Color.primary.opacity(0.075)
        }()

        let iconFg: Color = {
            if state.isDropTargeted || isSuccess { return nativeGreen }
            if isBusy { return Color(nsColor: .systemBlue) }
            return .primary
        }()

        let symbolName: String = {
            if state.isDropTargeted { return "arrow.down.doc.fill" }
            if isBusy { return "arrow.up" }
            if isSuccess { return "checkmark" }
            return "arrow.up"
        }()

        let titleText: String = {
            if state.isDropTargeted { return "松手发送" }
            if isBusy { return "发送中…" }
            if isSuccess { return "已发送" }
            return "拖入或点选"
        }()

        return Button {
            state.onPickFiles?()
        } label: {
            VStack(spacing: 10) {
                ZStack {
                    Circle()
                        .fill(iconBg)
                        .frame(width: 38, height: 38)
                        .overlay(
                            Circle()
                                .strokeBorder(iconFg.opacity(0.14), lineWidth: 0.75)
                        )
                    Image(systemName: symbolName)
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(iconFg)
                }

                Text(titleText)
                    .font(.system(size: 12.5, weight: .medium))
                    .foregroundStyle(state.isDropTargeted || isSuccess ? nativeGreen : .secondary)
                    .lineLimit(1)
            }
            .padding(.horizontal, 12)
            .frame(maxWidth: .infinity)
            .frame(height: 106)
            .background(fillColor, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(borderColor, lineWidth: state.isDropTargeted ? 1.5 : 1.0)
            )
            .scaleEffect(state.isDropTargeted ? 1.015 : 1.0)
            .animation(.easeOut(duration: 0.16), value: state.isDropTargeted)
            .animation(.easeOut(duration: 0.16), value: state.isZoneHover)
        }
        .buttonStyle(.plain)
        .focusable(false)
        .onHover { hovering in
            state.isZoneHover = hovering
        }
        .onDrop(of: [UTType.fileURL], isTargeted: $state.isDropTargeted) { providers in
            handleDropProviders(providers)
        }
    }

    private func handleDropProviders(_ providers: [NSItemProvider]) -> Bool {
        let group = DispatchGroup()
        var urls: [URL] = []
        let lock = NSLock()

        for provider in providers where provider.canLoadObject(ofClass: URL.self) {
            group.enter()
            _ = provider.loadObject(ofClass: URL.self) { url, _ in
                defer { group.leave() }
                if let url = url, url.isFileURL {
                    lock.withLock { urls.append(url) }
                }
            }
        }

        group.notify(queue: .main) {
            if !urls.isEmpty {
                state.onSendURLs?(urls)
            }
        }
        return !providers.isEmpty
    }
}

// MARK: - 原生设置窗口状态与界面

@MainActor
final class SettingsState: ObservableObject {
    @Published var serverUrl: String = ""
    @Published var token: String = ""
    @Published var showToken: Bool = false
    @Published var downloadDir: String = "~/Downloads"
    @Published var launchAtLogin: Bool = false
    @Published var isTesting: Bool = false
    @Published var statusMessage: String?
    @Published var statusIsError: Bool = false

    var onPickFolder: (() -> Void)?
    var onOpenFolder: (() -> Void)?
    var onCheckNow: (() -> Void)?
    var onTestConnection: (() -> Void)?
    var onSave: (() -> Void)?
    var onToggleLaunchAtLogin: ((Bool) -> Void)?
    var onQuit: (() -> Void)?

    func load(from config: AppConfig, launchAtLogin: Bool) {
        self.serverUrl = config.serverUrl
        self.token = config.token == "replace-with-your-token" ? "" : config.token
        self.downloadDir = config.downloadDir.isEmpty ? "~/Downloads" : config.downloadDir
        self.launchAtLogin = launchAtLogin
        self.statusMessage = nil
        self.statusIsError = false
    }

    func setStatus(_ message: String, isError: Bool) {
        statusMessage = message
        statusIsError = isError
    }
}

struct SettingsView: View {
    @ObservedObject var state: SettingsState

    var body: some View {
        VStack(spacing: 0) {
            Form {
                Section("服务连接") {
                    TextField("服务器地址", text: $state.serverUrl, prompt: Text("https://drop.example.com"))
                        .textFieldStyle(.roundedBorder)

                    HStack(spacing: 6) {
                        if state.showToken {
                            TextField("访问密钥", text: $state.token, prompt: Text("粘贴 64 位访问密钥"))
                                .textFieldStyle(.roundedBorder)
                        } else {
                            SecureField("访问密钥", text: $state.token, prompt: Text("粘贴 64 位访问密钥"))
                                .textFieldStyle(.roundedBorder)
                        }

                        Button {
                            state.showToken.toggle()
                        } label: {
                            Image(systemName: state.showToken ? "eye.slash" : "eye")
                                .font(.system(size: 12))
                                .foregroundStyle(.secondary)
                                .frame(width: 24, height: 22)
                        }
                        .buttonStyle(.plain)
                        .focusable(false)
                        .help(state.showToken ? "隐藏密钥" : "显示密钥")
                    }

                    HStack(spacing: 8) {
                        if state.isTesting {
                            ProgressView()
                                .controlSize(.small)
                            Text("正在测试连接…")
                                .font(.system(size: 12))
                                .foregroundStyle(.secondary)
                        } else if let msg = state.statusMessage {
                            Image(systemName: state.statusIsError ? "xmark.circle.fill" : "checkmark.circle.fill")
                                .font(.system(size: 12))
                                .foregroundStyle(state.statusIsError ? Color(nsColor: .systemRed) : Color(nsColor: .systemGreen))
                            Text(msg)
                                .font(.system(size: 12))
                                .foregroundStyle(state.statusIsError ? Color(nsColor: .systemRed) : .secondary)
                                .lineLimit(1)
                        }

                        Spacer()

                        Button("测试连接") {
                            state.onTestConnection?()
                        }
                        .disabled(state.isTesting)

                        Button("保存并重连") {
                            state.onSave?()
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(state.isTesting)
                    }
                    .padding(.top, 2)
                }

                Section("文件接收") {
                    HStack(spacing: 8) {
                        Text("保存目录")
                        Spacer()
                        Text(state.downloadDir)
                            .font(.system(size: 12))
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .frame(maxWidth: 190, alignment: .trailing)
                        Button("更改…") {
                            state.onPickFolder?()
                        }
                        Button("打开") {
                            state.onOpenFolder?()
                        }
                    }

                    HStack {
                        Text("待收队列")
                        Spacer()
                        Button("立即检查待收文件") {
                            state.onCheckNow?()
                        }
                    }
                }

                Section("通用") {
                    Toggle("开机自动启动", isOn: Binding(
                        get: { state.launchAtLogin },
                        set: { newValue in state.onToggleLaunchAtLogin?(newValue) }
                    ))
                }
            }
            .formStyle(.grouped)

            Divider()

            HStack {
                Text("QuickDrop")
                    .font(.system(size: 11.5, weight: .medium))
                    .foregroundStyle(.secondary)
                Spacer()
                Button("退出 QuickDrop") {
                    state.onQuit?()
                }
                .controlSize(.small)
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 10)
        }
        .frame(width: 470, height: 455)
    }
}

/// 点击窗口非输入区域时自动取消输入框焦点，避免蓝框一直停留
final class SettingsWindow: NSWindow {
    override func sendEvent(_ event: NSEvent) {
        if event.type == .leftMouseDown, let contentView = contentView {
            let point = contentView.convert(event.locationInWindow, from: nil)
            let hit = contentView.hitTest(point)
            let isTextInput = (hit is NSTextView) || (hit is NSTextField) || (hit?.superview is NSTextField)
            if !isTextInput {
                makeFirstResponder(nil)
            }
        }
        super.sendEvent(event)
    }
}

// MARK: - 菜单栏图标支持左键浮窗、右键菜单、直接拖放文件

final class StatusDragView: NSView {
    var onDropFiles: (([URL]) -> Void)?
    var onDragEntered: (() -> Void)?
    var onLeftClick: (() -> Void)?
    var onRightClick: ((NSEvent) -> Void)?

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        registerForDraggedTypes([.fileURL])
    }

    required init?(coder: NSCoder) { fatalError() }

    override func mouseDown(with event: NSEvent) {
        if event.modifierFlags.contains(.control) {
            onRightClick?(event)
        } else {
            onLeftClick?()
        }
    }

    override func rightMouseDown(with event: NSEvent) {
        onRightClick?(event)
    }

    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        // 拖着文件划过菜单栏图标时自动展开浮窗，方便直接松手或拖进投放区
        onDragEntered?()
        return .copy
    }

    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        guard let objs = sender.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL],
              !objs.isEmpty else {
            return false
        }
        onDropFiles?(objs)
        return true
    }
}

// MARK: - App 主控制器

final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem!
    private var popover: NSPopover!
    private var settingsWindow: NSWindow?
    private var config: AppConfig = .empty
    private var client: QuickDropClient?
    private var watcher: SSEWatcher?
    private var lanServer: LocalLANServer?
    private var lastReportedLANIPs: [String] = []
    private var appState: AppState!
    private var settingsState: SettingsState!
    private var clickOutsideMonitor: Any?

    private let ackStore = AckStore()
    private let pathMonitor = NWPathMonitor()
    private var inflightIds = Set<String>()
    private let inflightLock = NSLock()

    func applicationDidFinishLaunching(_ notification: Notification) {
        if let loaded = try? AppConfig.load() {
            config = loaded
        } else {
            config = .empty
        }

        Task { @MainActor in
            self.setupMainMenu()
            self.appState = AppState()
            self.settingsState = SettingsState()
            self.bindStateActions()
            self.bindSettingsActions()
            self.setupPopover()
            self.setupStatusBar()
            self.setupSystemObservers()

            if self.config.isConfigured {
                self.startNetworkServices(with: self.config)
            } else {
                // 首次启动未配置时自动弹出设置窗口，避免直接退出
                self.openSettingsWindow()
            }
        }
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        sendFilesToPhone(urls)
    }

    /// 为 LSUIElement 菜单栏应用补齐标准编辑快捷键，使设置窗口支持 Cmd+C/V/X/A/W
    @MainActor
    private func setupMainMenu() {
        let mainMenu = NSMenu()

        let appMenuItem = NSMenuItem()
        let appMenu = NSMenu()
        appMenu.addItem(withTitle: "关闭窗口", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        appMenu.addItem(withTitle: "退出 QuickDrop", action: #selector(menuQuit), keyEquivalent: "q")
        appMenuItem.submenu = appMenu
        mainMenu.addItem(appMenuItem)

        let editMenuItem = NSMenuItem()
        let editMenu = NSMenu(title: "编辑")
        editMenu.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
        editMenu.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        editMenu.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editMenuItem.submenu = editMenu
        mainMenu.addItem(editMenuItem)

        NSApp.mainMenu = mainMenu
    }

    @MainActor
    private func bindStateActions() {
        appState.onPickFiles = { [weak self] in self?.pickAndSendFiles() }
        appState.onSendURLs = { [weak self] urls in self?.sendFilesToPhone(urls) }
        appState.onCheckNow = { [weak self] in self?.manualCheckPending() }
        appState.onOpenDownloads = { [weak self] in self?.openDownloadDir() }
        appState.onRevealFile = { [weak self] url in
            if self?.appState.isPinned == false { self?.closePopover() }
            NSWorkspace.shared.activateFileViewerSelecting([url])
        }
        appState.onTogglePin = { [weak self] in self?.togglePin() }
        appState.onQuit = { [weak self] in self?.quitApp() }
    }

    @MainActor
    private func bindSettingsActions() {
        settingsState.onPickFolder = { [weak self] in self?.pickDownloadFolder() }
        settingsState.onOpenFolder = { [weak self] in self?.openDownloadDir() }
        settingsState.onCheckNow = { [weak self] in
            guard let self = self else { return }
            guard self.client != nil else {
                self.settingsState.setStatus("请先保存服务器配置", isError: true)
                return
            }
            self.manualCheckPending()
            self.settingsState.setStatus("已触发检查待收队列", isError: false)
        }
        settingsState.onTestConnection = { [weak self] in self?.testSettingsConnection() }
        settingsState.onSave = { [weak self] in self?.saveSettingsAndReconnect() }
        settingsState.onToggleLaunchAtLogin = { [weak self] enabled in self?.setLaunchAtLogin(enabled) }
        settingsState.onQuit = { [weak self] in self?.quitApp() }
    }

    @MainActor
    private func openSettingsWindow() {
        closePopover()
        let launchEnabled = (SMAppService.mainApp.status == .enabled)
        settingsState.load(from: config, launchAtLogin: launchEnabled)

        if let win = settingsWindow {
            NSApp.activate(ignoringOtherApps: true)
            win.makeKeyAndOrderFront(nil)
            win.makeFirstResponder(nil)
            return
        }

        let hosting = NSHostingController(rootView: SettingsView(state: settingsState))
        let win = SettingsWindow(contentViewController: hosting)
        win.title = "QuickDrop 设置"
        win.styleMask = [.titled, .closable, .miniaturizable]
        win.isReleasedWhenClosed = false
        win.center()
        settingsWindow = win

        NSApp.activate(ignoringOtherApps: true)
        win.makeKeyAndOrderFront(nil)
        win.makeFirstResponder(nil)
    }

    @MainActor
    private func pickDownloadFolder() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = false
        panel.prompt = "选择目录"
        panel.directoryURL = config.resolvedDownloadDir
        if panel.runModal() == .OK, let url = panel.url {
            let home = FileManager.default.homeDirectoryForCurrentUser.path
            let displayPath = url.path.hasPrefix(home) ? ("~" + url.path.dropFirst(home.count)) : url.path
            settingsState.downloadDir = displayPath
            config.downloadDir = displayPath
            try? AppConfig.save(config)
            if config.isConfigured {
                client = QuickDropClient(config: config)
                lanServer?.updateConfig(token: config.token, downloadDir: config.resolvedDownloadDir)
            }
            settingsState.setStatus("保存目录已更新", isError: false)
        }
    }

    @MainActor
    private func testSettingsConnection() {
        let urlStr = settingsState.serverUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let tokenStr = settingsState.token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !urlStr.isEmpty, !tokenStr.isEmpty else {
            settingsState.setStatus("请先填写服务器地址和访问密钥", isError: true)
            return
        }

        let candidate = AppConfig(serverUrl: urlStr, token: tokenStr, downloadDir: settingsState.downloadDir)
        let testClient = QuickDropClient(config: candidate)
        settingsState.isTesting = true
        settingsState.statusMessage = nil

        Task {
            do {
                try await testClient.testConnection()
                await MainActor.run {
                    self.settingsState.isTesting = false
                    self.settingsState.setStatus("连接成功，密钥有效", isError: false)
                }
            } catch {
                await MainActor.run {
                    self.settingsState.isTesting = false
                    self.settingsState.setStatus(error.localizedDescription, isError: true)
                }
            }
        }
    }

    @MainActor
    private func saveSettingsAndReconnect() {
        let urlStr = settingsState.serverUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let tokenStr = settingsState.token.trimmingCharacters(in: .whitespacesAndNewlines)
        let dirStr = settingsState.downloadDir.trimmingCharacters(in: .whitespacesAndNewlines)

        guard !urlStr.isEmpty, !tokenStr.isEmpty else {
            settingsState.setStatus("服务器地址和访问密钥不能为空", isError: true)
            return
        }

        let newConfig = AppConfig(
            serverUrl: urlStr,
            token: tokenStr,
            downloadDir: dirStr.isEmpty ? "~/Downloads" : dirStr
        )

        do {
            try AppConfig.save(newConfig)
            config = newConfig
            startNetworkServices(with: newConfig)
            settingsState.setStatus("已保存并重新连接", isError: false)
        } catch {
            settingsState.setStatus("保存失败：\(error.localizedDescription)", isError: true)
        }
    }

    @MainActor
    private func setLaunchAtLogin(_ enabled: Bool) {
        do {
            if enabled {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
            settingsState.launchAtLogin = (SMAppService.mainApp.status == .enabled)
        } catch {
            settingsState.launchAtLogin = (SMAppService.mainApp.status == .enabled)
            settingsState.setStatus("登录项切换失败：\(error.localizedDescription)", isError: true)
        }
    }

    @MainActor
    private func startNetworkServices(with cfg: AppConfig) {
        watcher?.stop()
        watcher = nil
        appState.isOnline = false
        updateIcon(isOnline: false, activeJobs: appState.activeJobs)

        client = QuickDropClient(config: cfg)

        // 启动或更新本地局域网直传服务（空闲时内核阻塞，零 CPU 占用）
        if let existing = lanServer {
            existing.updateConfig(token: cfg.token, downloadDir: cfg.resolvedDownloadDir)
        } else {
            let srv = LocalLANServer(token: cfg.token, downloadDir: cfg.resolvedDownloadDir)
            srv.onReceivedFile = { [weak self] savedURL, sizeBytes in
                guard let self = self else { return }
                Task { @MainActor in
                    self.appState.addHistory(direction: "in", filename: savedURL.lastPathComponent, sizeBytes: sizeBytes, url: savedURL)
                    self.appState.showToast("⚡ 局域网已收到 \(savedURL.lastPathComponent)")
                }
                sendSystemNotification(title: "QuickDrop ⚡ 局域网已收到文件", body: savedURL.lastPathComponent)
            }
            srv.start()
            lanServer = srv
        }

        let newWatcher = SSEWatcher(config: cfg)
        newWatcher.onStatusChange = { [weak self] online in
            Task { @MainActor in
                guard let self = self else { return }
                self.appState.isOnline = online
                self.updateIcon(isOnline: online, activeJobs: self.appState.activeJobs)
            }
        }
        newWatcher.onConnected = { [weak self] in
            self?.syncPendingDrops()
            self?.reportLANEndpoint(force: true)
        }
        newWatcher.onDropEvent = { [weak self] item in
            self?.handleIncomingDrop(item)
        }
        watcher = newWatcher
        newWatcher.start()
    }

    @MainActor
    private func setupPopover() {
        let size = NSSize(width: 248, height: 164)
        let hosting = NSHostingController(rootView: PopoverView(state: appState))
        hosting.preferredContentSize = size
        popover = NSPopover()
        popover.behavior = .transient
        popover.animates = true
        popover.contentSize = size
        popover.contentViewController = hosting
    }

    @MainActor
    private func setupStatusBar() {
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        if let button = statusItem.button {
            updateIcon(isOnline: false, activeJobs: 0)
            let dragView = StatusDragView(frame: button.bounds)
            dragView.autoresizingMask = [.width, .height]
            dragView.onDropFiles = { [weak self] urls in
                self?.sendFilesToPhone(urls)
            }
            dragView.onDragEntered = { [weak self] in
                Task { @MainActor in self?.openPopoverForDrag() }
            }
            dragView.onLeftClick = { [weak self] in
                Task { @MainActor in self?.togglePopover() }
            }
            dragView.onRightClick = { [weak self] event in
                Task { @MainActor in self?.showContextMenu(event: event) }
            }
            button.addSubview(dragView)
        }
    }

    @MainActor
    private func updateIcon(isOnline: Bool, activeJobs: Int) {
        guard let button = statusItem?.button else { return }
        let symbolName: String
        if activeJobs > 0 {
            symbolName = "arrow.triangle.2.circlepath"
        } else if isOnline {
            symbolName = "arrow.up.arrow.down.circle.fill"
        } else {
            symbolName = "exclamationmark.icloud"
        }
        if let img = NSImage(systemSymbolName: symbolName, accessibilityDescription: "QuickDrop") {
            img.isTemplate = true
            button.image = img
        }
    }

    @MainActor
    private func togglePin() {
        appState.isPinned.toggle()
        popover.behavior = appState.isPinned ? .applicationDefined : .transient
        if appState.isPinned {
            removeOutsideMonitor()
        } else if popover.isShown {
            installOutsideMonitor()
        }
    }

    @MainActor
    private func openPopoverForDrag() {
        guard let button = statusItem.button, !popover.isShown else { return }
        popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        popover.contentViewController?.view.window?.makeFirstResponder(nil)
        if !appState.isPinned {
            installOutsideMonitor()
        }
    }

    @MainActor
    private func installOutsideMonitor() {
        guard clickOutsideMonitor == nil else { return }
        clickOutsideMonitor = NSEvent.addGlobalMonitorForEvents(matching: [.leftMouseDown, .rightMouseDown]) { [weak self] _ in
            Task { @MainActor in
                guard let self = self, !self.appState.isPinned else { return }
                self.closePopover()
            }
        }
    }

    @MainActor
    private func removeOutsideMonitor() {
        if let monitor = clickOutsideMonitor {
            NSEvent.removeMonitor(monitor)
            clickOutsideMonitor = nil
        }
    }

    @MainActor
    private func togglePopover() {
        guard let button = statusItem.button else { return }
        if popover.isShown {
            closePopover()
        } else {
            NSApp.activate(ignoringOtherApps: true)
            popover.behavior = appState.isPinned ? .applicationDefined : .transient
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
            popover.contentViewController?.view.window?.makeFirstResponder(nil)
            if !appState.isPinned {
                installOutsideMonitor()
            }
        }
    }

    @MainActor
    private func closePopover() {
        popover?.performClose(nil)
        removeOutsideMonitor()
    }

    @MainActor
    private func showContextMenu(event: NSEvent) {
        closePopover()
        let menu = NSMenu()
        let sendItem = NSMenuItem(title: "发送文件给手机…", action: #selector(menuPickFiles), keyEquivalent: "")
        sendItem.target = self
        menu.addItem(sendItem)

        let checkItem = NSMenuItem(title: "立即检查待收文件", action: #selector(menuCheckPending), keyEquivalent: "")
        checkItem.target = self
        menu.addItem(checkItem)

        let openItem = NSMenuItem(title: "打开下载目录", action: #selector(menuOpenDownloads), keyEquivalent: "")
        openItem.target = self
        menu.addItem(openItem)

        menu.addItem(.separator())

        let settingsItem = NSMenuItem(title: "设置…", action: #selector(menuOpenSettings), keyEquivalent: ",")
        settingsItem.target = self
        menu.addItem(settingsItem)

        let quitItem = NSMenuItem(title: "退出 QuickDrop", action: #selector(menuQuit), keyEquivalent: "")
        quitItem.target = self
        menu.addItem(quitItem)

        if let button = statusItem.button {
            NSMenu.popUpContextMenu(menu, with: event, for: button)
        }
    }

    @objc private func menuPickFiles() { Task { @MainActor in pickAndSendFiles() } }
    @objc private func menuCheckPending() { manualCheckPending() }
    @objc private func menuOpenDownloads() { openDownloadDir() }
    @objc private func menuOpenSettings() { Task { @MainActor in openSettingsWindow() } }
    @objc private func menuQuit() { quitApp() }

    private func setupSystemObservers() {
        NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didWakeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            logMsg("系统唤醒，触发重连并补拉")
            self?.watcher?.reconnectNow()
        }

        var lastSatisfied = false
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let nowSatisfied = (path.status == .satisfied)
            if nowSatisfied && !lastSatisfied {
                logMsg("网络恢复，触发重连并补拉")
                DispatchQueue.main.async { self?.watcher?.reconnectNow() }
            }
            if nowSatisfied {
                // 切换 Wi-Fi 或连接手机热点后延迟 0.6s 等 DHCP 分配完成，再更新局域网 IP
                DispatchQueue.global().asyncAfter(deadline: .now() + 0.6) {
                    self?.reportLANEndpoint(force: false)
                }
            }
            lastSatisfied = nowSatisfied
        }
        pathMonitor.start(queue: DispatchQueue(label: "quickdrop.netmonitor"))
    }

    private func reportLANEndpoint(force: Bool) {
        guard let client = self.client, let srv = self.lanServer, srv.port > 0 else { return }
        let ips = getLocalLANIPs()
        if !force && ips == lastReportedLANIPs { return }
        lastReportedLANIPs = ips
        let port = srv.port
        logMsg("上报局域网地址: \(ips) 端口 \(port)")
        Task {
            await client.registerLAN(ips: ips, port: port)
        }
    }

    /// 大文件优先尝试通过局域网直传给手机：手机离线则 0ms 回退，不通则 1.5s 内无感回退 VPS
    private func trySendViaLAN(fileURL: URL, fileSize: Int64, client: QuickDropClient) async -> Bool {
        guard fileSize >= LAN_THRESHOLD, let srv = self.lanServer, srv.port > 0 else { return false }
        let ips = getLocalLANIPs()
        guard !ips.isEmpty else { return false }

        // 先顺手算 SHA-256，即使回退 VPS 也只是正常流程所需
        guard let sha256 = try? sha256OfFile(fileURL) else { return false }

        let offerId = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let filename = fileURL.lastPathComponent
        let offer = srv.registerOffer(id: offerId, fileURL: fileURL, filename: filename, size: fileSize, sha256: sha256)
        defer { srv.removeOffer(id: offerId) }

        let delivered = await client.sendLANOffer(
            offerId: offerId,
            filename: filename,
            size: fileSize,
            sha256: sha256,
            ips: ips,
            port: srv.port
        )
        guard delivered else {
            logMsg("手机当前未在线，直接走 VPS 上传: \(filename)")
            return false
        }

        // 阶段 1：最多等 1.5 秒看手机是否直连上来拉取
        let claimed = await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            DispatchQueue.global(qos: .userInitiated).async {
                let res = offer.claimSem.wait(timeout: .now() + 1.5)
                cont.resume(returning: res == .success && offer.isClaimed)
            }
        }
        guard claimed else {
            logMsg("局域网 1.5s 未建立直连，自动回退 VPS: \(filename)")
            return false
        }

        logMsg("⚡ 手机已连入局域网通道，开始直传: \(filename)")
        // 阶段 2：手机已在局域网拉取，等待手机校验落盘并回调 ack
        let completed = await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            DispatchQueue.global(qos: .userInitiated).async {
                let res = offer.doneSem.wait(timeout: .now() + 600)
                cont.resume(returning: res == .success && offer.isCompleted)
            }
        }
        if !completed {
            logMsg("局域网直传未完成，回退 VPS 补发: \(filename)")
        }
        return completed
    }

    private func syncPendingDrops() {
        guard let client = self.client else { return }
        Task {
            do {
                let items = try await client.fetchPending(device: "mac")
                for item in items {
                    self.handleIncomingDrop(item)
                }
            } catch {
                logMsg("补拉 pending 失败: \(error.localizedDescription)")
            }
        }
    }

    private func tryAcquireInflight(_ id: String) -> Bool {
        inflightLock.withLock {
            if inflightIds.contains(id) { return false }
            inflightIds.insert(id)
            return true
        }
    }

    private func releaseInflight(_ id: String) {
        inflightLock.withLock { _ = inflightIds.remove(id) }
    }

    private func handleIncomingDrop(_ item: DropItem) {
        guard let client = self.client else { return }
        guard tryAcquireInflight(item.id) else { return }
        Task {
            defer { self.releaseInflight(item.id) }

            if ackStore.contains(item.id) {
                try? await client.ackDrop(id: item.id)
                return
            }

            await MainActor.run {
                self.appState.activeJobs += 1
                self.updateIcon(isOnline: self.appState.isOnline, activeJobs: self.appState.activeJobs)
            }
            defer {
                Task { @MainActor in
                    self.appState.activeJobs = max(0, self.appState.activeJobs - 1)
                    self.updateIcon(isOnline: self.appState.isOnline, activeJobs: self.appState.activeJobs)
                }
            }

            do {
                let savedURL = try await client.downloadAndSave(item: item)
                ackStore.record(item.id)
                await MainActor.run {
                    self.appState.addHistory(direction: "in", filename: savedURL.lastPathComponent, sizeBytes: item.size, url: savedURL)
                    self.appState.showToast("已收到 \(savedURL.lastPathComponent)")
                }
                sendSystemNotification(title: "QuickDrop 已收到文件", body: savedURL.lastPathComponent)
                try? await client.ackDrop(id: item.id)
                logMsg("已落盘: \(savedURL.path)")
            } catch {
                logMsg("接收 \(item.filename) 失败: \(error.localizedDescription)")
                sendSystemNotification(title: "QuickDrop 接收失败", body: "\(item.filename)：\(error.localizedDescription)")
            }
        }
    }

    private func sendFilesToPhone(_ urls: [URL]) {
        guard let client = self.client else {
            Task { @MainActor in
                self.openSettingsWindow()
                self.settingsState.setStatus("请先填写服务器地址和访问密钥", isError: true)
            }
            return
        }
        let regularFiles = urls.filter { url in
            var isDir: ObjCBool = false
            return FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir) && !isDir.boolValue
        }
        guard !regularFiles.isEmpty else { return }

        Task {
            await MainActor.run {
                self.appState.activeJobs += regularFiles.count
                self.updateIcon(isOnline: self.appState.isOnline, activeJobs: self.appState.activeJobs)
            }
            var sentNames: [String] = []
            var lanCount = 0
            for url in regularFiles {
                do {
                    let attrs = try? FileManager.default.attributesOfItem(atPath: url.path)
                    let fSize = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
                    let sentByLan = await self.trySendViaLAN(fileURL: url, fileSize: fSize, client: client)
                    if sentByLan {
                        lanCount += 1
                    } else {
                        _ = try await client.uploadFile(fileURL: url, target: "phone")
                    }
                    sentNames.append(url.lastPathComponent)
                    await MainActor.run {
                        self.appState.addHistory(direction: "out", filename: url.lastPathComponent, sizeBytes: fSize, url: url)
                    }
                    logMsg(sentByLan ? "⚡ 局域网已发送给手机: \(url.lastPathComponent)" : "已发送给手机: \(url.lastPathComponent)")
                } catch {
                    logMsg("发送失败 \(url.lastPathComponent): \(error.localizedDescription)")
                    sendSystemNotification(title: "QuickDrop 发送失败", body: "\(url.lastPathComponent)：\(error.localizedDescription)")
                }
                await MainActor.run {
                    self.appState.activeJobs = max(0, self.appState.activeJobs - 1)
                    self.updateIcon(isOnline: self.appState.isOnline, activeJobs: self.appState.activeJobs)
                }
            }
            if !sentNames.isEmpty {
                let summary = sentNames.count == 1 ? sentNames[0] : "\(sentNames[0]) 等 \(sentNames.count) 个文件"
                let prefix = lanCount > 0 ? "⚡ 局域网已发往手机" : "已发往手机"
                await MainActor.run { self.appState.showToast("\(prefix)：\(summary)") }
                sendSystemNotification(title: prefix, body: summary)
            }
        }
    }

    @MainActor
    private func pickAndSendFiles() {
        closePopover()
        NSApp.activate(ignoringOtherApps: true)
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.prompt = "发给手机"
        if panel.runModal() == .OK {
            sendFilesToPhone(panel.urls)
        }
    }

    private func manualCheckPending() {
        watcher?.reconnectNow()
        syncPendingDrops()
    }

    private func openDownloadDir() {
        Task { @MainActor in closePopover() }
        NSWorkspace.shared.open(config.resolvedDownloadDir)
    }

    private func quitApp() {
        watcher?.stop()
        lanServer?.stop()
        NSApp.terminate(nil)
    }
}

// MARK: - 入口：--send 命令行模式与菜单栏浮窗模式共用同一二进制

let args = CommandLine.arguments
if args.count >= 3 && args[1] == "--send" {
    let targetFiles = args.dropFirst(2).map { URL(fileURLWithPath: $0) }
    let semaphore = DispatchSemaphore(value: 0)
    var exitCode: Int32 = 0
    Task {
        do {
            let config = try AppConfig.load()
            let client = QuickDropClient(config: config)
            var sent: [String] = []
            for fileURL in targetFiles {
                var isDir: ObjCBool = false
                guard FileManager.default.fileExists(atPath: fileURL.path, isDirectory: &isDir), !isDir.boolValue else {
                    continue
                }
                _ = try await client.uploadFile(fileURL: fileURL, target: "phone")
                sent.append(fileURL.lastPathComponent)
                print("OK: \(fileURL.lastPathComponent)")
            }
            if !sent.isEmpty {
                let summary = sent.count == 1 ? sent[0] : "\(sent[0]) 等 \(sent.count) 个文件"
                sendSystemNotification(title: "已发往手机", body: summary)
            }
        } catch {
            fputs("ERROR: \(error.localizedDescription)\n", stderr)
            sendSystemNotification(title: "QuickDrop 发送失败", body: error.localizedDescription)
            exitCode = 1
        }
        semaphore.signal()
    }
    semaphore.wait()
    exit(exitCode)
} else {
    let app = NSApplication.shared
    app.setActivationPolicy(.accessory)
    let delegate = AppDelegate()
    app.delegate = delegate
    app.run()
}
