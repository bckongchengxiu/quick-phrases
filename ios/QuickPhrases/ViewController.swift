import UIKit
import WebKit
import Photos
import UniformTypeIdentifiers

/// 快捷短语 iOS 壳：WKWebView 加载与 Android 共用的同一份 index.html
/// （工程引用 ../app/assets/index.html，不复制，避免两份分叉）。
/// JS 侧调用的 window.Android.* 由注入的垫片脚本映射到原生实现，
/// 接口与 Android 版 MainActivity.Bridge 一一对应。
class ViewController: UIViewController, WKScriptMessageHandler, WKNavigationDelegate,
                      WKUIDelegate, UIDocumentPickerDelegate {

    private var webView: WKWebView!
    private var snapshotTimer: Timer?

    // MARK: - localStorage 快照（防 WKWebView 本地文件 origin 存储被清）
    private var snapshotURL: URL {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return docs.appendingPathComponent("quickphrases-localstorage.json")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground

        let controller = WKUserContentController()
        controller.add(self, name: "bridge")
        // 1) 恢复 localStorage 快照（仅当当前为空时，避免覆盖更新的数据）
        if let restore = restoreScript() {
            controller.addUserScript(WKUserScript(source: restore,
                                                  injectionTime: .atDocumentStart,
                                                  forMainFrameOnly: true))
        }
        // 2) Android 桥垫片：把 window.Android.* 转发给原生
        controller.addUserScript(WKUserScript(source: Self.bridgeShim,
                                              injectionTime: .atDocumentStart,
                                              forMainFrameOnly: true))

        let config = WKWebViewConfiguration()
        config.userContentController = controller
        config.websiteDataStore = .default() // 持久化 localStorage

        webView = WKWebView(frame: .zero, configuration: config)
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = false
        webView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(webView)
        // 贴安全区，底部导航不被 Home 指示条遮挡
        NSLayoutConstraint.activate([
            webView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            webView.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor),
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])

        if let url = Bundle.main.url(forResource: "index", withExtension: "html") {
            webView.loadFileURL(url, allowingReadAccessTo: url.deletingLastPathComponent())
        }

        // 定时 + 退后台时快照 localStorage
        snapshotTimer = Timer.scheduledTimer(withTimeInterval: 15, repeats: true) { [weak self] _ in
            self?.takeSnapshot()
        }
        NotificationCenter.default.addObserver(
            self, selector: #selector(takeSnapshot),
            name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.addObserver(
            self, selector: #selector(takeSnapshot),
            name: UIApplication.didEnterBackgroundNotification, object: nil)
    }

    // MARK: - 桥垫片（注入 JS）
    // WKWebView 的 messageHandler 是异步的、不能同步返回值：
    // copy/openUrl/saveImage/exportBackup 先乐观返回 true，结果经页面已有的
    // __onSaveImage/__onExportDone 回调提示；paste 返回缓存值并异步刷新缓存
    // （首次点「从剪贴板粘贴」若为空，再点一次即可；原生拿到后也会自动填入输入框）。
    private static let bridgeShim = """
    (function(){
      if (window.Android) return;
      var cache = "";
      window.__onPasteboard = function(t){
        cache = t || "";
        var el = document.getElementById("ahText");
        if (el && !el.value && cache) el.value = cache;
      };
      function post(a){
        try { window.webkit.messageHandlers.bridge.postMessage(a); } catch(e) {}
      }
      window.Android = {
        copy: function(t){ cache = String(t); post({action:"copy", text:String(t)}); return true; },
        paste: function(){ post({action:"paste"}); return cache; },
        setEditing: function(on){},
        openUrl: function(u){ post({action:"openUrl", url:String(u)}); return true; },
        saveImage: function(src, name){
          post({action:"saveImage", src:String(src), name:String(name||"")}); return true;
        },
        exportBackup: function(json, name){
          post({action:"exportBackup", json:String(json), name:String(name||"backup.json")});
          return true;
        },
        importBackup: function(){ post({action:"importBackup"}); return true; },
        vibrate: function(ms){ post({action:"vibrate", ms:(ms|0)}); },
        exitApp: function(){ post({action:"exitApp"}); }
      };
    })();
    """

    // MARK: - 原生桥实现
    func userContentController(_ userContentController: WKUserContentController,
                               didReceive message: WKScriptMessage) {
        guard let body = message.body as? [String: Any],
              let action = body["action"] as? String else { return }
        switch action {
        case "copy":
            UIPasteboard.general.string = body["text"] as? String ?? ""
        case "paste":
            let text = UIPasteboard.general.string ?? ""
            evaluate("window.__onPasteboard && window.__onPasteboard(\(jsLiteral(text)))")
        case "openUrl":
            if let s = body["url"] as? String, let url = URL(string: s) {
                UIApplication.shared.open(url)
            }
        case "vibrate":
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
        case "saveImage":
            saveImage(dataURL: body["src"] as? String ?? "")
        case "exportBackup":
            exportBackup(json: body["json"] as? String ?? "",
                         filename: body["name"] as? String ?? "backup.json")
        case "importBackup":
            importBackup()
        case "exitApp":
            // iOS 不允许 App 主动退出，确认框关闭即可（与 Android 的差异）
            break
        default:
            break
        }
    }

    private func saveImage(dataURL: String) {
        guard let comma = dataURL.firstIndex(of: ","),
              let data = Data(base64Encoded: String(dataURL[dataURL.index(after: comma)...])),
              let image = UIImage(data: data) else {
            evaluate("window.__onSaveImage && window.__onSaveImage(false)")
            return
        }
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { [weak self] status in
            guard status == .authorized || status == .limited else {
                DispatchQueue.main.async {
                    self?.evaluate("window.__onSaveImage && window.__onSaveImage(false)")
                }
                return
            }
            PHPhotoLibrary.shared().performChanges({
                PHAssetChangeRequest.creationRequestForAsset(from: image)
            }) { success, _ in
                DispatchQueue.main.async {
                    self?.evaluate("window.__onSaveImage && window.__onSaveImage(\(success))")
                }
            }
        }
    }

    private func exportBackup(json: String, filename: String) {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(filename)
        do {
            try json.write(to: url, atomically: true, encoding: .utf8)
        } catch {
            evaluate("window.__onExportDone && window.__onExportDone(false)")
            return
        }
        // iOS 用系统分享面板导出（可存到「文件」、隔空投送、发微信等）
        let activity = UIActivityViewController(activityItems: [url], applicationActivities: nil)
        activity.completionWithItemsHandler = { [weak self] _, completed, _, _ in
            self?.evaluate("window.__onExportDone && window.__onExportDone(\(completed))")
        }
        if let pop = activity.popoverPresentationController {
            pop.sourceView = view
            pop.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 0, height: 0)
        }
        present(activity, animated: true)
    }

    private func importBackup() {
        let picker = UIDocumentPickerViewController(
            forOpeningContentTypes: [.json, .plainText], asCopy: true)
        picker.delegate = self
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController,
                        didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first,
              let text = try? String(contentsOf: url, encoding: .utf8) else {
            evaluate("window.__onImportBackup && window.__onImportBackup(\"\")")
            return
        }
        evaluate("window.__onImportBackup && window.__onImportBackup(\(jsLiteral(text)))")
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        evaluate("window.__onImportBackup && window.__onImportBackup(\"\")")
    }

    // MARK: - 导航：外链用系统浏览器打开（企业页等）
    func webView(_ webView: WKWebView,
                 decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if let url = navigationAction.request.url,
           let scheme = url.scheme?.lowercased(),
           scheme == "http" || scheme == "https" {
            UIApplication.shared.open(url)
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView,
                 createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction,
                 windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = navigationAction.request.url {
            UIApplication.shared.open(url)
        }
        return nil
    }
    // 照片选择：页面 <input type="file" accept="image/*" multiple>
    // 由 WKWebView 原生弹出系统照片选择器（PHPicker），无需额外桥代码。

    // MARK: - localStorage 快照
    private func restoreScript() -> String? {
        guard let data = try? Data(contentsOf: snapshotURL),
              let obj = try? JSONSerialization.jsonObject(with: data),
              obj is [String: Any],
              let normalized = try? JSONSerialization.data(withJSONObject: obj),
              let json = String(data: normalized, encoding: .utf8) else { return nil }
        return """
        (function(){try{
          if (localStorage.length === 0) {
            var d = \(json);
            for (var k in d) localStorage.setItem(k, d[k]);
          }
        }catch(e){}})();
        """
    }

    @objc private func takeSnapshot() {
        webView?.evaluateJavaScript("JSON.stringify(localStorage)") { [weak self] result, _ in
            guard let self = self, let json = result as? String,
                  json.count > 2 else { return }
            try? json.write(to: self.snapshotURL, atomically: true, encoding: .utf8)
        }
    }

    // MARK: - 工具
    private func evaluate(_ js: String) {
        webView?.evaluateJavaScript(js, completionHandler: nil)
    }

    /// 把 Swift 字符串编码成安全的 JS 字符串字面量
    private func jsLiteral(_ s: String) -> String {
        if let data = try? JSONSerialization.data(withJSONObject: [s]),
           let arr = String(data: data, encoding: .utf8),
           arr.count >= 2 {
            return String(arr.dropFirst().dropLast())
        }
        return "\"\""
    }
}
