// Mac Keychain helper (generic password, service "play-tracker"). No packages.
//   swift tools/keychain.swift set <account>      value from stdin (never argv)
//   swift tools/keychain.swift get <account>      value to stdout, no trailing newline
//   swift tools/keychain.swift delete <account>
import Foundation
import Security

let service = "play-tracker"

func fail(_ msg: String, _ code: Int32 = 1) -> Never {
  FileHandle.standardError.write(Data((msg + "\n").utf8))
  exit(code)
}

let args = CommandLine.arguments
guard args.count == 3 else { fail("usage: keychain.swift set|get|delete <account>", 2) }
let cmd = args[1]
let account = args[2]
let base: [String: Any] = [
  kSecClass as String: kSecClassGenericPassword,
  kSecAttrService as String: service,
  kSecAttrAccount as String: account,
]

switch cmd {
case "set":
  var data = FileHandle.standardInput.readDataToEndOfFile()
  while let last = data.last, last == 10 || last == 13 { data.removeLast() }
  guard !data.isEmpty else { fail("keychain: empty value on stdin") }
  var status = SecItemUpdate(base as CFDictionary, [kSecValueData as String: data] as CFDictionary)
  if status == errSecItemNotFound {
    var add = base
    add[kSecValueData as String] = data
    status = SecItemAdd(add as CFDictionary, nil)
  }
  guard status == errSecSuccess else { fail("keychain: set failed (OSStatus \(status))") }
case "get":
  var q = base
  q[kSecReturnData as String] = true
  q[kSecMatchLimit as String] = kSecMatchLimitOne
  var out: CFTypeRef?
  let status = SecItemCopyMatching(q as CFDictionary, &out)
  guard status == errSecSuccess, let data = out as? Data else { fail("keychain: get failed (OSStatus \(status))") }
  FileHandle.standardOutput.write(data)
case "delete":
  let status = SecItemDelete(base as CFDictionary)
  guard status == errSecSuccess || status == errSecItemNotFound else { fail("keychain: delete failed (OSStatus \(status))") }
default:
  fail("usage: keychain.swift set|get|delete <account>", 2)
}
