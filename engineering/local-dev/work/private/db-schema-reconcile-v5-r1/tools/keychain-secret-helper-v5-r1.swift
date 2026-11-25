import Darwin
import Foundation
import Security

#if TEST_ITEM
private let itemService = "com.aoo.db-reconcile-v5-r1.backup.test"
private let itemAccount = "db-backup-clone-v5-r1-test"
#else
private let itemService = "com.aoo.db-reconcile-v5-r1.backup"
private let itemAccount = "db-backup-clone-v5-r1"
#endif

private let secretSize = 64

private enum Exit: Int32 {
    case usage = 64
    case randomFailure = 65
    case keychainFailure = 66
    case duplicate = 67
    case missing = 68
    case outputFailure = 69
}

private func disableCoreDumps() {
    var limit = rlimit(rlim_cur: 0, rlim_max: 0)
    _ = setrlimit(RLIMIT_CORE, &limit)
}

private func query(returnData: Bool = false) -> [CFString: Any] {
    var result: [CFString: Any] = [
        kSecClass: kSecClassGenericPassword,
        kSecAttrService: itemService,
        kSecAttrAccount: itemAccount,
        kSecAttrSynchronizable: kCFBooleanFalse as Any,
        kSecUseAuthenticationUI: kSecUseAuthenticationUIFail,
    ]
    if returnData {
        result[kSecReturnData] = kCFBooleanTrue
        result[kSecMatchLimit] = kSecMatchLimitOne
    }
    return result
}

private func wipe(_ pointer: UnsafeMutableRawPointer?, _ count: Int) {
    if let pointer { explicit_bzero(pointer, count) }
}

private func create() -> Int32 {
    let bytes = UnsafeMutableRawPointer.allocate(byteCount: secretSize, alignment: 16)
    defer {
        wipe(bytes, secretSize)
        bytes.deallocate()
    }
    guard SecRandomCopyBytes(kSecRandomDefault, secretSize, bytes) == errSecSuccess else {
        return Exit.randomFailure.rawValue
    }
    let data = CFDataCreate(kCFAllocatorDefault, bytes.assumingMemoryBound(to: UInt8.self), secretSize)!
    defer { wipe(UnsafeMutableRawPointer(mutating: CFDataGetBytePtr(data)), secretSize) }
    var attributes = query()
    attributes[kSecValueData] = data
    attributes[kSecAttrAccessible] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
    let status = SecItemAdd(attributes as CFDictionary, nil)
    if status == errSecDuplicateItem { return Exit.duplicate.rawValue }
    guard status == errSecSuccess else { return Exit.keychainFailure.rawValue }

    var copied: CFTypeRef?
    let verifyStatus = SecItemCopyMatching(query(returnData: true) as CFDictionary, &copied)
    guard verifyStatus == errSecSuccess, let verify = copied as? CFData,
          CFDataGetLength(verify) == secretSize else {
        _ = SecItemDelete(query() as CFDictionary)
        return Exit.keychainFailure.rawValue
    }
    wipe(UnsafeMutableRawPointer(mutating: CFDataGetBytePtr(verify)), secretSize)
    return 0
}

private func emitFD() -> Int32 {
    var copied: CFTypeRef?
    let status = SecItemCopyMatching(query(returnData: true) as CFDictionary, &copied)
    if status == errSecItemNotFound { return Exit.missing.rawValue }
    guard status == errSecSuccess, let data = copied as? CFData,
          CFDataGetLength(data) == secretSize else { return Exit.keychainFailure.rawValue }
    let pointer = UnsafeMutableRawPointer(mutating: CFDataGetBytePtr(data))
    defer { wipe(pointer, secretSize) }
    guard fcntl(3, F_GETFD) != -1 else { return Exit.outputFailure.rawValue }
    let written = Darwin.write(3, pointer, secretSize)
    guard written == secretSize else { return Exit.outputFailure.rawValue }
    return 0
}

private func delete() -> Int32 {
    let status = SecItemDelete(query() as CFDictionary)
    if status == errSecItemNotFound { return Exit.missing.rawValue }
    return status == errSecSuccess ? 0 : Exit.keychainFailure.rawValue
}

disableCoreDumps()
guard CommandLine.arguments.count == 2 else { exit(Exit.usage.rawValue) }
switch CommandLine.arguments[1] {
case "create": exit(create())
case "emit-fd": exit(emitFD())
case "delete": exit(delete())
default: exit(Exit.usage.rawValue)
}
