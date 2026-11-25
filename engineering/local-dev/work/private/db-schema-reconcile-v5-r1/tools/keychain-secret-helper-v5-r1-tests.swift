import Darwin
import Foundation

private let helper = "/tmp/aoo-db-keychain-helper-v5-r1/bin/keychain-secret-helper-v5-r1-test"

private func run(_ action: String, captureFD3: Bool = false) -> (Int32, Data) {
    var pipeFD = [Int32](repeating: -1, count: 2)
    if captureFD3 && pipe(&pipeFD) != 0 { return (125, Data()) }
    let pid = fork()
    if pid == 0 {
        if captureFD3 {
            close(pipeFD[0])
            if dup2(pipeFD[1], 3) < 0 { _exit(124) }
            close(pipeFD[1])
        } else {
            close(3)
        }
        execl(helper, helper, action, nil)
        _exit(123)
    }
    if captureFD3 { close(pipeFD[1]) }
    var bytes = Data()
    if captureFD3 {
        var buffer = [UInt8](repeating: 0, count: 128)
        while true {
            let count = read(pipeFD[0], &buffer, buffer.count)
            if count <= 0 { break }
            bytes.append(buffer, count: count)
        }
        close(pipeFD[0])
    }
    var status: Int32 = 0
    waitpid(pid, &status, 0)
    return (WIFEXITED(status) ? WEXITSTATUS(status) : 126, bytes)
}

private func require(_ condition: @autoclosure () -> Bool, _ code: Int32) {
    if !condition() { _ = run("delete"); exit(code) }
}

_ = run("delete")
let created = run("create")
require(created.0 == 0, 10)
let first = run("emit-fd", captureFD3: true)
require(first.0 == 0 && first.1.count == 64, 11)
let duplicate = run("create")
require(duplicate.0 != 0, 12)
let second = run("emit-fd", captureFD3: true)
require(second.0 == 0 && second.1 == first.1, 13)
let closed = run("emit-fd")
require(closed.0 != 0, 14)
require(run("delete").0 == 0, 15)
require(run("emit-fd", captureFD3: true).0 != 0, 16)
require(run("delete").0 != 0, 17)
exit(0)
