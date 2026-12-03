// The Tidal/Qobuz (Mornye/zarz) Cloudflare check in a window of Laya's own, as the 04pril iOS fork
// does it (IosLosslessVerify): a WKWebView whose traffic goes through the app VPN's loopback SOCKS5
// proxy (WKWebsiteDataStore.proxyConfigurations, macOS 14+), with failover to a direct connection
// turned off. The check in Safari ran outside the tunnel while the session was asked for through
// it, and the broker refused the grant ("Network changed during verification").
//
// The page hands its grant back by navigating to mornye://session-grant?grant=… or by posting it to
// window.MornyeGrant; both are caught here and passed to Kotlin (DesktopWebCheck) as a string.

import AppKit
import Foundation
import Network
import WebKit

public typealias LayaWebCheckCallback = @convention(c) (UnsafePointer<CChar>?) -> Void

private let callbackPrefix = "mornye://"
private let safariAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"

private final class CheckController: NSObject, WKNavigationDelegate, WKScriptMessageHandler, NSWindowDelegate {
    let window: NSWindow
    let webView: WKWebView
    var callback: LayaWebCheckCallback?
    var finished = false

    init(webView: WKWebView, title: String, callback: LayaWebCheckCallback?) {
        self.webView = webView
        self.callback = callback
        window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 520, height: 760),
            styleMask: [.titled, .closable, .resizable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        super.init()
        window.title = title
        window.isReleasedWhenClosed = false
        window.contentView = webView
        window.delegate = self
        window.center()
        webView.navigationDelegate = self
    }

    private func finish(_ value: String) {
        guard !finished else { return }
        finished = true
        value.withCString { callback?($0) }
        callback = nil
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "mornyeGrant")
        window.delegate = nil
        window.close()
        current = nil
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let url = action.request.url?.absoluteString ?? ""
        if url.hasPrefix("http://") || url.hasPrefix("https://") || url.hasPrefix("about:") || url.hasPrefix("blob:") {
            decisionHandler(.allow)
        } else {
            decisionHandler(.cancel)
            finish(url)
        }
    }

    // A server redirect to the app scheme can surface only as a failed load.
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        let failing = (error as NSError).userInfo[NSURLErrorFailingURLStringErrorKey] as? String
        if let failing, failing.hasPrefix(callbackPrefix) { finish(failing) }
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        if let body = message.body as? String { finish(body) }
    }

    func windowWillClose(_ notification: Notification) {
        // Closed by the listener: an empty answer.
        finish("")
    }
}

private var current: CheckController?

@_cdecl("laya_webcheck_supported")
public func laya_webcheck_supported() -> Bool {
    if #available(macOS 14.0, *) { return true }
    return false
}

/// Opens [url] in a check window. [proxyPort] > 0 sends every request through the authenticated
/// SOCKS5 proxy on 127.0.0.1 (no failover); 0 connects directly. Answers once on [callback]: the
/// grant or callback URL, or an empty string when the window was closed. False when it could not open.
@_cdecl("laya_webcheck_open")
public func laya_webcheck_open(
    _ url: UnsafePointer<CChar>?,
    _ proxyPort: Int32,
    _ user: UnsafePointer<CChar>?,
    _ pass: UnsafePointer<CChar>?,
    _ title: UnsafePointer<CChar>?,
    _ callback: LayaWebCheckCallback?
) -> Bool {
    guard #available(macOS 14.0, *), let url, let target = URL(string: String(cString: url)) else { return false }
    let user = user.map { String(cString: $0) } ?? ""
    let pass = pass.map { String(cString: $0) } ?? ""
    let title = title.map { String(cString: $0) } ?? "Laya"
    var opened = false
    let work = {
        current?.window.close()
        let store = WKWebsiteDataStore.nonPersistent()
        if proxyPort > 0, let port = NWEndpoint.Port(rawValue: UInt16(proxyPort)) {
            var proxy = ProxyConfiguration(socksv5Proxy: .hostPort(host: "127.0.0.1", port: port))
            proxy.applyCredential(username: user, password: pass)
            proxy.allowFailover = false
            store.proxyConfigurations = [proxy]
            // Refuse to open rather than check outside the tunnel.
            guard store.proxyConfigurations.count == 1, store.proxyConfigurations.first?.allowFailover == false else { return }
        }
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = store
        let webView = WKWebView(frame: .zero, configuration: configuration)
        webView.customUserAgent = safariAgent
        let controller = CheckController(webView: webView, title: title, callback: callback)
        configuration.userContentController.add(controller, name: "mornyeGrant")
        configuration.userContentController.addUserScript(WKUserScript(
            source: "window.MornyeGrant={postMessage:function(m){window.webkit.messageHandlers.mornyeGrant.postMessage(String(m))}};",
            injectionTime: .atDocumentStart,
            forMainFrameOnly: true
        ))
        current = controller
        webView.load(URLRequest(url: target))
        NSApp.activate(ignoringOtherApps: true)
        controller.window.makeKeyAndOrderFront(nil)
        opened = true
    }
    if Thread.isMainThread { work() } else { DispatchQueue.main.sync(execute: work) }
    return opened
}

@_cdecl("laya_webcheck_close")
public func laya_webcheck_close() {
    let work: () -> Void = { current?.window.close() }
    if Thread.isMainThread { work() } else { DispatchQueue.main.async(execute: work) }
}
