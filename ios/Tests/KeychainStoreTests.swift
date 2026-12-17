import Foundation
import Security
import XCTest

/// Keychain 读取结果的三态语义（P1-4）。
///
/// 守的是这样一条边界：**条目不存在**（errSecItemNotFound，可以创建新 key）
/// 与 **读取失败**（钥匙串被锁 / entitlement 缺失 / 其它非零 OSStatus）
/// 必须区分开。旧实现一律当成 nil，`migrate`/`loadDeviceKey` 会把
/// 「读失败」误判成「还没存过」，于是生成新的 device_key 去覆盖，
/// 甚至把明文 token 继续留在 UserDefaults 里。
final class KeychainStoreTests: XCTestCase {

    func testSuccessWithUTF8ReturnsFound() {
        let outcome = KeychainStore.classify(errSecSuccess, data: Data("token-abc".utf8))
        XCTAssertEqual(outcome, .found("token-abc"))
    }

    func testSuccessWithMissingOrEmptyDataIsCorrupted() {
        XCTAssertEqual(KeychainStore.classify(errSecSuccess, data: nil), .corrupted)
        XCTAssertEqual(KeychainStore.classify(errSecSuccess, data: Data()), .corrupted)
    }

    func testSuccessWithInvalidUTF8IsCorrupted() {
        // 0xFF 0xFE 不是合法 UTF-8
        let bad = Data([0xFF, 0xFE, 0xFD])
        XCTAssertEqual(KeychainStore.classify(errSecSuccess, data: bad), .corrupted)
    }

    func testItemNotFoundIsDistinctFromFailure() {
        XCTAssertEqual(KeychainStore.classify(errSecItemNotFound, data: nil), .notFound)
    }

    func testOtherOSStatusIsFailureWithSameStatus() {
        XCTAssertEqual(KeychainStore.classify(errSecInteractionNotAllowed, data: nil),
                       .failure(errSecInteractionNotAllowed))
        XCTAssertEqual(KeychainStore.classify(errSecNotAvailable, data: nil),
                       .failure(errSecNotAvailable))
        // 即使系统「顺手」给了数据，非零状态也不能被当成 found
        XCTAssertEqual(KeychainStore.classify(errSecAuthFailed, data: Data("x".utf8)),
                       .failure(errSecAuthFailed))
    }

    /// 写入空 token 必须被拒绝（坏值不能进钥匙串）。
    func testWriteRejectsEmptyValue() {
        XCTAssertThrowsError(try KeychainStore.write("", account: "litv.test.empty")) { error in
            guard case KeychainStore.Failure.badValue = error else {
                return XCTFail("空值应抛 badValue，实际: \(error)")
            }
        }
    }

    /// 不存在的 account 读取应为 notFound（不是失败）——这是允许生成新 key 的唯一情况。
    ///
    /// 注意：无宿主 App 的单元测试 bundle 没有 keychain-access-groups entitlement，
    /// 模拟器上 SecItemCopyMatching 会返回 errSecMissingEntitlement(-34018)。
    /// 此时必须 fail-closed 为 `.failure`，不能被当成“条目存在”或损坏。
    func testReadOutcomeOfMissingAccountIsNotFoundOrEntitlementUnavailable() {
        let account = "litv.test.missing." + UUID().uuidString
        switch KeychainStore.readOutcome(account) {
        case .notFound:
            break
        case .failure(errSecMissingEntitlement):
            break
        case let other:
            XCTFail("不存在的 account 应为 notFound；无 entitlement 时应为 failure(errSecMissingEntitlement)，实际: \(other)")
        }
    }
}
