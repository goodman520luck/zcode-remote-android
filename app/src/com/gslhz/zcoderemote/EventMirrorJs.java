package com.gslhz.zcoderemote;

/**
 * 注入到受信页面的 WebSocket 镜像脚本。
 *
 * 结构参考 zcode-mobile-app 的 EventCaptureScript（MIT, Copyright (c) 2026 my-dlq），
 * 只保留 WebSocket 部分：包装页面后续创建的所有 WebSocket，把文本帧原样回传原生侧
 * 做事件解析。注入时机晚于页面自身建连时会漏掉最早几帧，由解析器的状态差分兜底。
 * 幂等标记防重复注入；桥对象由 addJavascriptInterface 在文档开始前就存在，无需等待。
 */
final class EventMirrorJs {
    private EventMirrorJs() {
    }

    static final String MIRROR = "(function () {\n"
            + "  if (window.__zcodeEventMirror) { return; }\n"
            + "  var bridge = window.ZCodeEvents;\n"
            + "  if (!bridge || typeof bridge.onFrame !== 'function') { return; }\n"
            + "  window.__zcodeEventMirror = true;\n"
            + "  var Orig = window.WebSocket;\n"
            + "  if (!Orig) { return; }\n"
            + "  var MAX_TEXT = 1048576;\n"
            + "  function forward(text) {\n"
            + "    try {\n"
            + "      if (typeof text === 'string' && text.length > 0 && text.length <= MAX_TEXT) { bridge.onFrame(window.__zcodeEventToken, text); }\n"
            + "    } catch (e) {}\n"
            + "  }\n"
            + "  function WSWrapped(url, protocols) {\n"
            + "    var ws = protocols !== undefined ? new Orig(url, protocols) : new Orig(url);\n"
            + "    ws.addEventListener('message', function (event) {\n"
            + "      var data = event.data;\n"
            + "      if (typeof data === 'string') { forward(data); return; }\n"
            + "      if (data && typeof data.text === 'function') { data.text().then(forward, function () {}); }\n"
            + "    });\n"
            + "    ws.addEventListener('close', function (event) {\n"
            + "      try { bridge.onClosed(String(event.code || ''), String(event.reason || '')); } catch (e) {}\n"
            + "    });\n"
            + "    return ws;\n"
            + "  }\n"
            + "  try {\n"
            + "    Object.setPrototypeOf(WSWrapped.prototype, Orig.prototype);\n"
            + "    WSWrapped.CONNECTING = Orig.CONNECTING;\n"
            + "    WSWrapped.OPEN = Orig.OPEN;\n"
            + "    WSWrapped.CLOSING = Orig.CLOSING;\n"
            + "    WSWrapped.CLOSED = Orig.CLOSED;\n"
            + "    window.WebSocket = WSWrapped;\n"
            + "  } catch (e) { window.WebSocket = Orig; }\n"
            + "})();\n";
}
