// EA app (formerly Origin) sign-in for the SHIELD's EA source. No packages.
//   swift tools/auth-ea.swift              opens an EA sign-in window; tick "Remember me"
//   swift tools/auth-ea.swift --no-push    keep it in the Keychain only (push later with:
//                                          swift tools/keychain.swift get ea.session | tools/push-secret ea.session)
//
// After sign-in it reads the accounts.ea.com cookies the EA source needs (sid, remid, _nx_mpcid) from the window's private,
// in-memory cookie store, checks them once against EA's token endpoint (the same read-only call the source makes), applies any
// cookie EA rotates in that reply, then stores the JSON in the Mac Keychain (service "play-tracker", account "ea.session") and
// pipes it to tools/push-secret ea.session. Values are never printed, logged or put on a command line.
// The SHIELD keeps the session alive by saving EA's rotated cookies on each run; run this again when the report says EA needs a new sign-in.
import AppKit
import Foundation
import Security
import WebKit

let signInURL = URL(string: "https://accounts.ea.com/connect/auth?client_id=DX_DROP_JS_WEB_APP&response_type=token&redirect_uri=https%3A%2F%2Fwww.ea.com%2Fstatic-pages%2Fauth.html")!
let tokenURL = URL(string: "https://accounts.ea.com/connect/auth?client_id=ORIGIN_JS_SDK&response_type=token&redirect_uri=nucleus:rest&prompt=none")!
let userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
let names = ["sid", "remid", "_nx_mpcid"]
let account = "ea.session"
let push = !CommandLine.arguments.contains("--no-push")
let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()

func say(_ msg: String) { FileHandle.standardError.write(Data(("auth-ea: " + msg + "\n").utf8)) }
func fail(_ msg: String) -> Never { say(msg); exit(1) }

func keychainSet(_ value: String) -> Bool {
  let base: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "play-tracker", kSecAttrAccount as String: account]
  let data = Data(value.utf8)
  var status = SecItemUpdate(base as CFDictionary, [kSecValueData as String: data] as CFDictionary)
  if status == errSecItemNotFound {
    var add = base
    add[kSecValueData as String] = data
    status = SecItemAdd(add as CFDictionary, nil)
  }
  return status == errSecSuccess
}

func pushSecret(_ value: String) -> Bool {
  let p = Process()
  p.executableURL = root.appendingPathComponent("tools/push-secret")
  p.arguments = [account]
  let pipe = Pipe()
  p.standardInput = pipe
  p.standardOutput = FileHandle.nullDevice
  p.standardError = FileHandle.nullDevice
  do { try p.run() } catch { return false }
  pipe.fileHandleForWriting.write(Data(value.utf8))
  try? pipe.fileHandleForWriting.close()
  p.waitUntilExit()
  return p.terminationStatus == 0
}

/// One token request with these cookies. Returns the cookies with EA's rotations applied, or nil if EA refused them.
func verify(_ jar: [String: String]) -> [String: String]? {
  let config = URLSessionConfiguration.ephemeral
  config.httpCookieStorage = nil
  config.httpShouldSetCookies = false
  var req = URLRequest(url: tokenURL)
  req.setValue(names.compactMap { n in jar[n].map { "\(n)=\($0)" } }.joined(separator: "; "), forHTTPHeaderField: "Cookie")
  req.setValue("application/json", forHTTPHeaderField: "Accept")
  req.setValue(userAgent, forHTTPHeaderField: "User-Agent")
  let done = DispatchSemaphore(value: 0)
  var result: [String: String]? = nil
  URLSession(configuration: config).dataTask(with: req) { data, response, _ in
    defer { done.signal() }
    guard let http = response as? HTTPURLResponse, http.statusCode == 200, let data,
          let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
          let token = json["access_token"] as? String, !token.isEmpty else { return }
    var next = jar
    let fields = http.allHeaderFields.reduce(into: [String: String]()) { if let k = $1.key as? String, let v = $1.value as? String { $0[k] = v } }
    for c in HTTPCookie.cookies(withResponseHeaderFields: fields, for: tokenURL) where names.contains(c.name) && !c.value.isEmpty {
      if let exp = c.expiresDate, exp <= Date() { continue }
      next[c.name] = c.value
    }
    result = next
  }.resume()
  done.wait()
  return result
}

final class SignIn: NSObject, WKNavigationDelegate, NSWindowDelegate {
  let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 520, height: 760), styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
  let web: WKWebView
  var finished = false

  override init() {
    let config = WKWebViewConfiguration()
    config.websiteDataStore = .nonPersistent()
    web = WKWebView(frame: .zero, configuration: config)
    super.init()
    web.customUserAgent = userAgent
    web.navigationDelegate = self
    window.title = "Sign in to EA (tick Remember me)"
    window.contentView = web
    window.delegate = self
    window.center()
    window.makeKeyAndOrderFront(nil)
    web.load(URLRequest(url: signInURL))
  }

  func windowWillClose(_ notification: Notification) { if !finished { fail("window closed before sign-in finished; nothing stored") } }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { check() }

  func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
    decisionHandler(.allow)
    // The sign-in ends with a redirect to ea.com carrying an access token in the fragment: treat that as done.
    if let host = action.request.url?.host, host == "www.ea.com" { DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { self.check() } }
  }

  func check() {
    guard !finished else { return }
    web.configuration.websiteDataStore.httpCookieStore.getAllCookies { cookies in
      var jar = [String: String]()
      for c in cookies where (c.domain == "accounts.ea.com" || c.domain == ".accounts.ea.com" || c.domain == ".ea.com") && names.contains(c.name) && !c.value.isEmpty {
        jar[c.name] = c.value
      }
      guard jar["sid"] != nil, self.web.url?.host == "www.ea.com" else { return }
      self.finished = true
      self.window.orderOut(nil)
      if jar["remid"] == nil { say("warning: no remember-me cookie (was Remember me ticked?); the session may last only hours") }
      DispatchQueue.global().async { self.store(jar) }
    }
  }

  func store(_ jar: [String: String]) {
    guard let checked = verify(jar) else { fail("EA did not accept the new sign-in; nothing stored. Try again") }
    let json = String(data: try! JSONSerialization.data(withJSONObject: checked, options: [.sortedKeys]), encoding: .utf8)!
    let kc = keychainSet(json)
    say("keychain store: \(kc ? "succeeded" : "FAILED")")
    var pushed = true
    if push {
      pushed = pushSecret(json)
      say("push to SHIELD: \(pushed ? "succeeded (open the app on the TV, or wait for the next hourly job)" : "FAILED (is ANDROID_SERIAL set and the SHIELD reachable?)")")
    }
    if !kc && !(push && pushed) { fail("the session could not be stored anywhere; sign in again") }
    exit(push && !pushed ? 1 : 0)
  }
}

let app = NSApplication.shared
app.setActivationPolicy(.regular)
let signIn = SignIn()
app.activate(ignoringOtherApps: true)
app.run()
