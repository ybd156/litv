import Foundation
import os

/// 统一日志入口。
///
/// AGENTS §6：Release 构建不能带详细 HTTP 日志，也不能输出 token / 签名 URL。
/// 这里把调试级日志用 `#if DEBUG` 在 Release 编译期裁掉，只保留低频的状态/错误日志，
/// 且所有调用点只传非敏感描述（不打印地址、请求头、token）。
enum LITVLog {
    private static let subsystem = "com.litv.app"
    static let app = Logger(subsystem: subsystem, category: "app")
    static let epg = Logger(subsystem: subsystem, category: "epg")
    static let channel = Logger(subsystem: subsystem, category: "channel")
    static let player = Logger(subsystem: subsystem, category: "player")

    /// 调试细节：Release 下整段裁掉。
    @inline(__always)
    static func debug(_ logger: Logger, _ message: @autoclosure @escaping () -> String) {
        #if DEBUG
        logger.debug("\(message(), privacy: .public)")
        #endif
    }

    static func info(_ logger: Logger, _ message: @autoclosure @escaping () -> String) {
        logger.info("\(message(), privacy: .public)")
    }

    static func error(_ logger: Logger, _ message: @autoclosure @escaping () -> String) {
        logger.error("\(message(), privacy: .public)")
    }
}
