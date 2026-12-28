package com.gslhz.zcoderemote;

/**
 * 注入脚本第二段：接管页面打开新窗口的行为。
 *
 * Android WebView 对 window.open(url, '_blank', 'noopener,noreferrer') 经常直接
 * 返回 null（不触发 onCreateWindow），导致页面里的外链"点了没反应"。这里在页面
 * 侧把 window.open 和 target=_blank 的链接统一拦截，交给原生路由（应用内浏览器
 * 或系统应用），不再依赖 WebView 自身的弹窗机制。
 *
 * 首次注入发生在 onPageStarted，晚于页面自身建连但早于绝大多数用户点击；
 * 幂等标记防重复注入。结构参考 zcode-mobile-app 的注入式增强思路（MIT）。
 */
final class LinkHookJs {
    private LinkHookJs() {
    }

    static final String LINK_HOOK = "(function () {\n"
            + "  if (window.__zcodeLinkHook) { return; }\n"
            + "  var bridge = window.ZCodeNative;\n"
            + "  if (!bridge || typeof bridge.onOpenWindow !== 'function') { return; }\n"
            + "  window.__zcodeLinkHook = true;\n"
            + "  function openNative(url) {\n"
            + "    try { bridge.onOpenWindow(window.__zcodeBridgeToken, String(url)); } catch (e) {}\n"
            + "  }\n"
            + "  function makeStub() {\n"
            + "    var stub = {};\n"
            + "    Object.defineProperty(stub, 'location', {\n"
            + "      set: function (v) { openNative(typeof v === 'string' ? v : (v && v.href) || ''); },\n"
            + "      get: function () {\n"
            + "        return {\n"
            + "          href: 'about:blank',\n"
            + "          replace: function (u) { openNative(u); },\n"
            + "          assign: function (u) { openNative(u); }\n"
            + "        };\n"
            + "      }\n"
            + "    });\n"
            + "    stub.opener = null;\n"
            + "    stub.closed = false;\n"
            + "    stub.focus = function () {};\n"
            + "    stub.close = function () {};\n"
            + "    return stub;\n"
            + "  }\n"
            + "  try {\n"
            + "    var origOpen = window.open;\n"
            + "    window.open = function (url, target, features) {\n"
            + "      try {\n"
            + "        if (typeof url === 'string' && url) { openNative(url); }\n"
            + "        return makeStub();\n"
            + "      } catch (e) { try { return origOpen.apply(window, arguments); } catch (e2) { return null; } }\n"
            + "    };\n"
            + "    window.open.CONNECTING = 0; window.open.OPEN = 1; window.open.CLOSING = 2; window.open.CLOSED = 3;\n"
            + "  } catch (e) {}\n"
            + "  document.addEventListener('click', function (event) {\n"
            + "    var anchor = event.target && event.target.closest ? event.target.closest('a[href]') : null;\n"
            + "    if (!anchor || anchor.target !== '_blank') { return; }\n"
            + "    var href = typeof anchor.href === 'string' ? anchor.href : '';\n"
            + "    if (!href) { return; }\n"
            + "    if (href.indexOf('blob:') === 0 && window.ZCodeSaveBlob) {\n"
            + "      event.preventDefault();\n"
            + "      event.stopPropagation();\n"
            + "      window.ZCodeSaveBlob(href, '');\n"
            + "      return;\n"
            + "    }\n"
            + "    if (href.indexOf('https://') === 0 || href.indexOf('http://') === 0) {\n"
            + "      event.preventDefault();\n"
            + "      event.stopPropagation();\n"
            + "      openNative(href);\n"
            + "    }\n"
            + "  }, true);\n"
            + "})();\n";
}
