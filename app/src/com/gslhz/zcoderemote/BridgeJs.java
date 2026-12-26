package com.gslhz.zcoderemote;

/**
 * 注入到受信页面里的脚本。
 *
 * 官方远控页下载文件时用的是 blob: 链接，Android WebView 的 DownloadListener 对它无能为力，
 * 所以在页面里把 blob 读出来、分块交给原生的 {@link BlobBridge}。
 */
final class BridgeJs {
    private BridgeJs() {
    }

    static String quote(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '<':
                    sb.append("\\u003c");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    /** 每次 `onPageFinished` 注入；重复注入会被页面上的标记挡住。 */
    static final String BLOB_SAVER = "(function () {\n"
            + "  if (window.__zcodeBlobBridge) { return; }\n"
            + "  window.__zcodeBlobBridge = true;\n"
            + "  var bridge = window.ZCodeNative;\n"
            + "  if (!bridge) { return; }\n"
            + "  var CHUNK = 512 * 1024;\n"
            + "  function toBase64(buffer) {\n"
            + "    var bytes = new Uint8Array(buffer);\n"
            + "    var binary = '';\n"
            + "    for (var i = 0; i < bytes.length; i += 0x8000) {\n"
            + "      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));\n"
            + "    }\n"
            + "    return btoa(binary);\n"
            + "  }\n"
            + "  function readSlice(blob) {\n"
            + "    return new Promise(function (resolve, reject) {\n"
            + "      var reader = new FileReader();\n"
            + "      reader.onload = function () { resolve(reader.result); };\n"
            + "      reader.onerror = function () { reject(reader.error); };\n"
            + "      reader.readAsArrayBuffer(blob);\n"
            + "    });\n"
            + "  }\n"
            + "  // 供原生侧（window.open 的 blob 地址）调用\n"
            + "  window.ZCodeSaveBlob = function (url, name) {\n"
            + "    var id = Date.now().toString(36) + '-' + Math.random().toString(36).slice(2);\n"
            + "    if (!bridge.begin(window.__zcodeBridgeToken, id, name || '')) { return Promise.resolve(false); }\n"
            + "    return fetch(url).then(function (response) { return response.blob(); }).then(function (blob) {\n"
            + "      var size = blob.size;\n"
            + "      var offset = 0;\n"
            + "      function pump() {\n"
            + "        if (offset >= size) { bridge.finish(id, blob.type || ''); return; }\n"
            + "        return readSlice(blob.slice(offset, offset + CHUNK)).then(function (buffer) {\n"
            + "          bridge.chunk(id, toBase64(buffer));\n"
            + "          offset += CHUNK;\n"
            + "          return pump();\n"
            + "        });\n"
            + "      }\n"
            + "      return pump();\n"
            + "    }).catch(function (error) {\n"
            + "      bridge.abort(id);\n"
            + "      throw error;\n"
            + "    });\n"
            + "  };\n"
            + "  function shouldSave(anchor) {\n"
            + "    if (!anchor || typeof anchor.href !== 'string') { return false; }\n"
            + "    var href = anchor.href || '';\n"
            + "    // 只有新窗口走弹窗路径；_parent/_top 仍算本窗口导航\n"
            + "    if (anchor.target === '_blank') { return false; }\n"
            + "    return href.indexOf('blob:') === 0 || (anchor.hasAttribute('download') && href.indexOf('data:') === 0);\n"
            + "  }\n"
            + "  function nameOf(anchor) {\n"
            + "    var name = anchor.getAttribute('download') || '';\n"
            + "    // blob 链接没有可用的路径名，留空让原生按 MIME 起名\n"
            + "    if (!name && anchor.href.indexOf('blob:') !== 0) {\n"
            + "      try { name = decodeURIComponent(new URL(anchor.href).pathname.split('/').pop() || ''); } catch (e) { name = ''; }\n"
            + "    }\n"
            + "    return name;\n"
            + "  }\n"
            + "  document.addEventListener('click', function (event) {\n"
            + "    var anchor = event.target && event.target.closest ? event.target.closest('a[href]') : null;\n"
            + "    if (!shouldSave(anchor)) { return; }\n"
            + "    event.preventDefault();\n"
            + "    event.stopPropagation();\n"
            + "    window.ZCodeSaveBlob(anchor.href, nameOf(anchor));\n"
            + "  }, true);\n"
            + "  var nativeClick = HTMLAnchorElement.prototype.click;\n"
            + "  HTMLAnchorElement.prototype.click = function () {\n"
            + "    if (shouldSave(this)) { window.ZCodeSaveBlob(this.href, nameOf(this)); return; }\n"
            + "    return nativeClick.apply(this, arguments);\n"
            + "  };\n"
            + "})();\n";
}
