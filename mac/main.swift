import AppKit
import CryptoKit
import Foundation
import Network
import SwiftUI
import UniformTypeIdentifiers

// MARK: - 配置与数据模型

struct AppConfig: Codable {
    let serverUrl: String
    let token: String
    let downloadDir: String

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

    static func load() throws -> AppConfig {
        let data = try Data(contentsOf: configFile)
        return try JSONDecoder().decode(AppConfig.self, from: data)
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
            if let line = String(data: lineData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines),
               line.hasPrefix("data: ") {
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

    private let accentMint = Color(red: 0.16, green: 0.72, blue: 0.54)

    var body: some View {
        VStack(spacing: 0) {
            headerBar
                .padding(.horizontal, 16)
                .padding(.top, 14)
                .padding(.bottom, 12)

            dropZone
                .padding(.horizontal, 14)
                .padding(.bottom, 12)

            if let toast = state.toastText {
                HStack(spacing: 6) {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(accentMint)
                    Text(toast)
                        .font(.system(size: 11.5, weight: .medium))
                        .lineLimit(1)
                    Spacer()
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(accentMint.opacity(0.12), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                .padding(.horizontal, 14)
                .padding(.bottom, 10)
                .transition(.opacity.combined(with: .move(edge: .top)))
            }

            Divider().opacity(0.45)

            historySection

            Divider().opacity(0.45)

            footerBar
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
        }
        .frame(width: 320)
    }

    private var headerBar: some View {
        HStack(spacing: 8) {
            Text("QuickDrop")
                .font(.system(size: 15, weight: .semibold))
                .tracking(-0.2)

            statusBadge

            Spacer()

            toolbarIconButton(
                symbol: state.isPinned ? "pin.fill" : "pin",
                help: state.isPinned ? "取消固定浮窗" : "固定浮窗（方便连续拖入文件）",
                active: state.isPinned
            ) {
                state.onTogglePin?()
            }

            toolbarIconButton(symbol: "arrow.clockwise", help: "立即检查待收文件") {
                state.onCheckNow?()
                state.showToast("已检查待收队列")
            }

            toolbarIconButton(symbol: "folder", help: "打开下载目录") {
                state.onOpenDownloads?()
            }
        }
    }

    private var statusBadge: some View {
        let dotColor: Color = state.activeJobs > 0
            ? Color.blue
            : (state.isOnline ? accentMint : Color.orange)
        let label: String = state.activeJobs > 0
            ? "传输中 \(state.activeJobs)"
            : (state.isOnline ? "在线" : "重连中")

        return HStack(spacing: 5) {
            Circle()
                .fill(dotColor)
                .frame(width: 6.5, height: 6.5)
            Text(label)
                .font(.system(size: 11, weight: .medium))
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 3.5)
        .background(Color.primary.opacity(0.06), in: Capsule())
    }

    private func toolbarIconButton(symbol: String, help: String, active: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(active ? accentMint : .secondary)
                .frame(width: 26, height: 26)
                .background(
                    active ? accentMint.opacity(0.16) : Color.primary.opacity(0.05),
                    in: RoundedRectangle(cornerRadius: 7, style: .continuous)
                )
        }
        .buttonStyle(.plain)
        .focusable(false)
        .help(help)
    }

    private var dropZone: some View {
        let borderColor = state.isDropTargeted
            ? accentMint
            : (state.isZoneHover ? Color.primary.opacity(0.32) : Color.primary.opacity(0.16))
        let fillColor = state.isDropTargeted
            ? accentMint.opacity(0.11)
            : (state.isZoneHover ? Color.primary.opacity(0.055) : Color.primary.opacity(0.03))

        return Button {
            state.onPickFiles?()
        } label: {
            VStack(spacing: 7) {
                ZStack {
                    Circle()
                        .fill(state.isDropTargeted ? accentMint.opacity(0.2) : Color.primary.opacity(0.08))
                        .frame(width: 34, height: 34)
                    Image(systemName: state.isDropTargeted ? "arrow.down.doc.fill" : "arrow.up")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(state.isDropTargeted ? accentMint : .primary)
                }

                Text(state.isDropTargeted ? "松手立即发给手机" : "拖入文件发给手机")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(.primary)

                Text("或点击选择文件 · 支持多选与大文件")
                    .font(.system(size: 11))
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity)
            .frame(height: 108)
            .background(fillColor, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(style: StrokeStyle(lineWidth: 1.2, dash: [5, 4]))
                    .foregroundStyle(borderColor)
            )
            .scaleEffect(state.isDropTargeted ? 1.015 : 1.0)
            .animation(.easeOut(duration: 0.16), value: state.isDropTargeted)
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

    private var historySection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text("最近记录")
                    .font(.system(size: 11.5, weight: .semibold))
                    .foregroundStyle(.secondary)
                Spacer()
                if !state.history.isEmpty {
                    Button("清空") {
                        state.clearHistory()
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 11))
                    .foregroundStyle(.tertiary)
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 10)

            if state.history.isEmpty {
                VStack(spacing: 6) {
                    Image(systemName: "tray")
                        .font(.system(size: 18, weight: .light))
                        .foregroundStyle(.tertiary)
                    Text("手机分享「发给电脑」后自动落入下载目录")
                        .font(.system(size: 11.5))
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 24)
            } else {
                ScrollView {
                    LazyVStack(spacing: 2) {
                        ForEach(state.history.prefix(12)) { rec in
                            historyRow(rec)
                        }
                    }
                    .padding(.horizontal, 8)
                    .padding(.bottom, 8)
                }
                .frame(maxHeight: 224)
            }
        }
    }

    private func historyRow(_ rec: HistoryRecord) -> some View {
        let isIncoming = rec.direction == "in"
        let isHovered = state.hoveredRowId == rec.id
        let canReveal = rec.localURL.map { FileManager.default.fileExists(atPath: $0.path) } ?? false

        return Button {
            if let url = rec.localURL, canReveal {
                state.onRevealFile?(url)
            }
        } label: {
            HStack(spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(isIncoming ? accentMint.opacity(0.14) : Color.primary.opacity(0.08))
                        .frame(width: 28, height: 28)
                    Image(systemName: isIncoming ? "arrow.down" : "arrow.up")
                        .font(.system(size: 11.5, weight: .semibold))
                        .foregroundStyle(isIncoming ? accentMint : .primary)
                }

                VStack(alignment: .leading, spacing: 2) {
                    Text(rec.filename)
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                        .truncationMode(.middle)

                    let dirLabel = isIncoming ? "来自手机" : "发往手机"
                    Text("\(dirLabel) · \(rec.sizeText) · \(rec.timeText)")
                        .font(.system(size: 10.5))
                        .foregroundStyle(.secondary)
                }

                Spacer(minLength: 4)

                if canReveal {
                    Image(systemName: "arrow.up.right.square")
                        .font(.system(size: 11.5))
                        .foregroundStyle(isHovered ? .primary : .tertiary)
                }
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 6)
            .background(
                isHovered ? Color.primary.opacity(0.06) : Color.clear,
                in: RoundedRectangle(cornerRadius: 8, style: .continuous)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { h in
            state.hoveredRowId = h ? rec.id : (state.hoveredRowId == rec.id ? nil : state.hoveredRowId)
        }
    }

    private var footerBar: some View {
        HStack {
            Text("自动保存至 ~/Downloads")
                .font(.system(size: 11))
                .foregroundStyle(.tertiary)
            Spacer()
            Button("退出") {
                state.onQuit?()
            }
            .buttonStyle(.plain)
            .font(.system(size: 11.5, weight: .medium))
            .foregroundStyle(.secondary)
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
    private var config: AppConfig!
    private var client: QuickDropClient!
    private var watcher: SSEWatcher!
    private var appState: AppState!
    private var clickOutsideMonitor: Any?

    private let ackStore = AckStore()
    private let pathMonitor = NWPathMonitor()
    private var inflightIds = Set<String>()
    private let inflightLock = NSLock()

    func applicationDidFinishLaunching(_ notification: Notification) {
        do {
            config = try AppConfig.load()
        } catch {
            sendSystemNotification(title: "QuickDrop 配置缺失", body: "请检查 ~/.config/quickdrop/config.json")
            NSApp.terminate(nil)
            return
        }

        client = QuickDropClient(config: config)
        Task { @MainActor in
            self.appState = AppState()
            self.bindStateActions()
            self.setupPopover()
            self.setupStatusBar()
            self.setupWatcher()
            self.setupSystemObservers()
        }
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        sendFilesToPhone(urls)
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
    private func setupPopover() {
        popover = NSPopover()
        popover.behavior = .transient
        popover.animates = true
        popover.contentViewController = NSHostingController(rootView: PopoverView(state: appState))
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
    @objc private func menuQuit() { quitApp() }

    private func setupWatcher() {
        watcher = SSEWatcher(config: config)
        watcher.onStatusChange = { [weak self] online in
            Task { @MainActor in
                guard let self = self else { return }
                self.appState.isOnline = online
                self.updateIcon(isOnline: online, activeJobs: self.appState.activeJobs)
            }
        }
        watcher.onConnected = { [weak self] in
            self?.syncPendingDrops()
        }
        watcher.onDropEvent = { [weak self] item in
            self?.handleIncomingDrop(item)
        }
        watcher.start()
    }

    private func setupSystemObservers() {
        NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didWakeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            logMsg("系统唤醒，触发重连并补拉")
            self?.watcher.reconnectNow()
        }

        var lastSatisfied = false
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let nowSatisfied = (path.status == .satisfied)
            if nowSatisfied && !lastSatisfied {
                logMsg("网络恢复，触发重连并补拉")
                DispatchQueue.main.async { self?.watcher.reconnectNow() }
            }
            lastSatisfied = nowSatisfied
        }
        pathMonitor.start(queue: DispatchQueue(label: "quickdrop.netmonitor"))
    }

    private func syncPendingDrops() {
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
            for url in regularFiles {
                do {
                    let attrs = try? FileManager.default.attributesOfItem(atPath: url.path)
                    let fSize = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
                    _ = try await client.uploadFile(fileURL: url, target: "phone")
                    sentNames.append(url.lastPathComponent)
                    await MainActor.run {
                        self.appState.addHistory(direction: "out", filename: url.lastPathComponent, sizeBytes: fSize, url: url)
                    }
                    logMsg("已发送给手机: \(url.lastPathComponent)")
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
                await MainActor.run { self.appState.showToast("已发往手机：\(summary)") }
                sendSystemNotification(title: "已发往手机", body: summary)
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
        watcher.reconnectNow()
        syncPendingDrops()
    }

    private func openDownloadDir() {
        Task { @MainActor in closePopover() }
        NSWorkspace.shared.open(config.resolvedDownloadDir)
    }

    private func quitApp() {
        watcher.stop()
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
