import Foundation
import Security

/// Keychain 封装：设备 bearer token / device_key 这类凭据**只能**放这里。
///
/// 为什么必须这么做（AGENTS §3/§6）：
///   UserDefaults 就是一个明文 plist。设备被取证、或从备份里恢复一份，
///   里面的 bearer token 就能被直接读走并顶替这台设备。
///   Android 端早就走了 Keystore（`data/SecureTokenStore.kt`），iOS 必须对齐。
///
/// 失败语义（与 Android SecureTokenStore 一致）：**视为未登录，绝不回退明文**。
/// 宁可让用户重新批准一次，也不要把凭据写到不安全的地方。
enum KeychainStore {

    enum Failure: Error {
        /// Keychain 返回的 OSStatus。不往外打日志：里面不含凭据，但没必要外泄。
        case osStatus(OSStatus)
        case badValue
    }

    /// 一次读取的三种结果。关键区别：**条目不存在**（正常，可以创建）
    /// 与 **读取失败**（系统钥匙串不可用/被锁/entitlement 缺失等，必须 fail-closed）。
    /// 旧实现把两者都当成 nil，导致失败时 migrate/loadDeviceKey 会生成新
    /// device_key 并尝试覆盖，甚至把用户踢成新设备。
    enum ReadOutcome: Equatable {
        case found(String)
        case notFound
        case failure(OSStatus)
        /// 条目存在但数据不是合法非空 UTF-8 字符串，按损坏处理（fail-closed）。
        case corrupted
    }

    /// 服务名从 bundle id 派生，不写死业务名，也不含任何本机信息。
    private static var service: String {
        (Bundle.main.bundleIdentifier ?? "litv") + ".credentials"
    }

    private static func query(_ account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }

    /// 把 `SecItemCopyMatching` 的返回值映射为三态结果（纯函数，便于单测）。
    static func classify(_ status: OSStatus, data: Data?) -> ReadOutcome {
        switch status {
        case errSecSuccess:
            guard let data = data,
                  let text = String(data: data, encoding: .utf8),
                  !text.isEmpty else {
                return .corrupted
            }
            return .found(text)
        case errSecItemNotFound:
            return .notFound
        default:
            return .failure(status)
        }
    }

    /// 读取并保留失败语义。**不要**用它判断"没有条目"而直接生成新 key。
    static func readOutcome(_ account: String) -> ReadOutcome {
        var q = query(account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &item)
        return classify(status, data: item as? Data)
    }

    /// 兼容入口：只在「条目不存在」时返回 nil；读取失败也返回 nil，
    /// 但需要区分失败调用方必须改用 `readOutcome`。
    static func read(_ account: String) -> String? {
        if case .found(let value) = readOutcome(account) { return value }
        return nil
    }

    /// 写入（已存在则更新）。
    ///
    /// 可访问性选 `AfterFirstUnlockThisDeviceOnly`：
    ///   - AfterFirstUnlock：被系统以后台方式唤起时也能读（播放常驻场景需要）；
    ///   - ThisDeviceOnly：不同步 iCloud 钥匙串，也不随备份迁到别的设备。
    ///     对「设备绑定 token」这是正确语义——它只对这台设备有效。
    static func write(_ value: String, account: String) throws {
        guard let data = value.data(using: .utf8), !data.isEmpty else {
            throw Failure.badValue
        }
        let base = query(account)
        let attrs: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let updated = SecItemUpdate(base as CFDictionary, attrs as CFDictionary)
        if updated == errSecSuccess { return }
        guard updated == errSecItemNotFound else { throw Failure.osStatus(updated) }

        var add = base
        for (k, v) in attrs { add[k] = v }
        let added = SecItemAdd(add as CFDictionary, nil)
        guard added == errSecSuccess else { throw Failure.osStatus(added) }
    }

    /// 删除。条目本来就不存在也算成功。
    static func delete(_ account: String) {
        SecItemDelete(query(account) as CFDictionary)
    }

    /// 迁移结果。调用方必须能区分「确实没有」与「读失败」。
    enum MigrationOutcome {
        case value(String)
        case missing
        case unavailable
    }

    /// 一次性迁移：UserDefaults（旧的明文位置）→ Keychain。
    ///
    /// 语义：
    ///   · Keychain 已有值：删掉旧明文键并返回该值；
    ///   · 读取 Keychain 失败：**不改任何东西、不生成、不覆盖**，返回 unavailable；
    ///   · Keychain 确实没有：有旧值就尝试写入；**写入失败也会删除旧明文 token**
    ///     （要求：迁移写失败不保留明文 token），返回 unavailable；
    ///   · 没有旧值：missing。
    static func migrateOutcome(account: String, legacyKey: String) -> MigrationOutcome {
        let legacy = UserDefaults.standard.string(forKey: legacyKey) ?? ""
        switch readOutcome(account) {
        case .found(let existing):
            if !legacy.isEmpty { UserDefaults.standard.removeObject(forKey: legacyKey) }
            return .value(existing)
        case .failure, .corrupted:
            // 读失败：fail-closed，不写、不删、不生成。
            return .unavailable
        case .notFound:
            guard !legacy.isEmpty else { return .missing }
            do {
                try write(legacy, account: account)
                UserDefaults.standard.removeObject(forKey: legacyKey)
                return .value(legacy)
            } catch {
                // 写失败不能把明文继续留在 UserDefaults 里。
                UserDefaults.standard.removeObject(forKey: legacyKey)
                return .unavailable
            }
        }
    }

    /// 兼容旧签名：失败与不存在都返回 nil，调用方按未登录处理。
    static func migrate(account: String, legacyKey: String) -> String? {
        if case .value(let v) = migrateOutcome(account: account, legacyKey: legacyKey) { return v }
        return nil
    }
}

/// token / device_key 的业务封装：读取时顺带迁移，写入失败即视为未登录。
///
/// 放在这里而不是塞进 Session，是为了让「凭据怎么存」只有一处实现，
/// Session 只管状态。
enum CredentialStore {

    static let tokenAccount = "device-token"
    static let deviceKeyAccount = "device-key"

    /// 旧的明文键名（历史遗留，迁移后会被删除）
    static let legacyTokenKey = "token"
    static let legacyDeviceKeyKey = "deviceKey"

    // ---------------------------------------------------------------- token

    /// 读 token：Keychain 优先；没有则尝试从旧 UserDefaults 迁移一次。
    static func loadToken() -> String {
        switch KeychainStore.migrateOutcome(account: tokenAccount, legacyKey: legacyTokenKey) {
        case .value(let v): return v
        case .missing, .unavailable: return ""
        }
    }

    /// 写 token。返回 false 表示**没能存进安全存储**，调用方必须当作未登录处理。
    static func saveToken(_ value: String) -> Bool {
        if value.isEmpty {
            clearToken()
            return true
        }
        do {
            try KeychainStore.write(value, account: tokenAccount)
            UserDefaults.standard.removeObject(forKey: legacyTokenKey)
            return true
        } catch {
            // Keychain 不可用（缺少 entitlement、系统密钥库损坏等）。
            // 不打印错误细节，也不回退 UserDefaults。
            return false
        }
    }

    static func clearToken() {
        KeychainStore.delete(tokenAccount)
        UserDefaults.standard.removeObject(forKey: legacyTokenKey)
    }

    // ---------------------------------------------------------------- device_key

    /// 进程内缓存。
    ///
    /// 为什么必须有：Keychain 写失败时如果每次调用都重新生成 UUID，
    /// **同一次运行里**两次取 deviceKey 就会得到两个不同的值 ——
    /// 服务端会看到一串 pending 设备，等 register 的
    /// `ErrDeviceKeyConflict` 上线后还会直接 409。
    /// 所以"生成一次、本次运行内恒定"是硬要求，写失败也不能破。
    private static var cachedDeviceKey: String?

    /// 设备标识：存 Keychain，重装/清数据后**不变**（AGENTS §3 要求）。
    ///
    /// 返回 nil 表示 Keychain 读取失败（fail-closed）：**不生成新 key、不写盘**，
    /// 让注册明确失败，而不是悄悄换一台"新设备"覆盖原身份。
    ///
    /// 只有明确 `notFound` 时才生成新 UUID 并尽力落盘；写失败仍返回本次运行内
    /// 稳定的值（否则 App 连注册都做不了），且不导致身份抖动（见 cachedDeviceKey）。
    ///
    /// 注意：解绑/清 token **绝不**调用这里删 device-key，
    /// 否则重新绑定会被服务端当成一台新设备，又要重新审批。
    static func loadDeviceKey() -> String? {
        if let cached = cachedDeviceKey { return cached }
        let value: String
        switch KeychainStore.migrateOutcome(account: deviceKeyAccount,
                                            legacyKey: legacyDeviceKeyKey) {
        case .value(let existing):
            value = existing
        case .unavailable:
            return nil
        case .missing:
            let fresh = UUID().uuidString.replacingOccurrences(of: "-", with: "")
            // 只在首次生成时尝试落盘；失败不影响本次运行内的稳定性
            try? KeychainStore.write(fresh, account: deviceKeyAccount)
            value = fresh
        }
        cachedDeviceKey = value
        return value
    }

    /// 测试用：清空进程内 device_key 缓存。
    static func resetCachedDeviceKeyForTesting() {
        cachedDeviceKey = nil
    }
}
