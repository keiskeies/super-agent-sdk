(function (global) {
  "use strict";

  var script = document.currentScript;
  var defaultChatUrl = new URL("chat.html", script.src).href;
  var instances = new WeakMap();

  /* EMBED_SECURITY_HELPERS_START */
  var EmbedSecurity = (function () {
    function randomNonce(crypto) {
      crypto = crypto || global.crypto;
      if (!crypto || typeof crypto.getRandomValues !== "function") {
        throw new Error("SuperAgentChat requires a secure browser context for postMessage nonces");
      }
      var bytes = new Uint8Array(16);
      crypto.getRandomValues(bytes);
      return Array.from(bytes, function (value) { return value.toString(16).padStart(2, "0"); }).join("");
    }
    function validNonce(value) {
      return typeof value === "string" && /^[A-Za-z0-9_-]{16,256}$/.test(value);
    }
    function resolveChatUrl(options, baseHref, fallbackUrl) {
      var url = new URL(options.chatUrl || fallbackUrl, baseHref);
      var localFileDemo = url.protocol === "file:" && Boolean(options.demo) && new URL(baseHref).protocol === "file:";
      if (!/^https?:$/.test(url.protocol) && !localFileDemo) throw new Error("SuperAgentChat chatUrl must use HTTP(S)");
      var query = new URLSearchParams(url.search);
      var fragment = new URLSearchParams(url.hash.replace(/^#/, ""));
      var fragmentToken = fragment.get("token");
      fragment.forEach(function (value, key) {
        if (key !== "token" && !query.has(key)) query.set(key, value);
      });
      ["token", "access_token", "embed_token"].forEach(function (key) { query.delete(key); });
      if (options.demo) query.set("demo", "1");
      if (options.apiBase) query.set("api-base", options.apiBase);
      url.search = query.toString();
      url.hash = "";
      var token = options.token || fragmentToken;
      if (token) {
        if (typeof token !== "string") throw new Error("SuperAgentChat token must be a string");
        var credentials = new URLSearchParams();
        credentials.set("token", token);
        url.hash = credentials.toString();
      }
      return url.href;
    }
    function isTrustedMessage(event, iframeWindow, expectedOrigin, nonce) {
      var data = event && event.data;
      return Boolean(event && iframeWindow && event.source === iframeWindow && event.origin === expectedOrigin &&
        data && data.source === "super-agent-chat" && data.version === 1 && validNonce(nonce) && data.nonce === nonce);
    }
    function boundedHeight(value, minimum, maximum) {
      if (typeof value !== "number" || !Number.isFinite(value)) return null;
      return Math.floor(Math.max(minimum == null ? 320 : minimum, Math.min(maximum == null ? 1200 : maximum, value)));
    }
    return { randomNonce: randomNonce, validNonce: validNonce, resolveChatUrl: resolveChatUrl, isTrustedMessage: isTrustedMessage, boundedHeight: boundedHeight };
  })();
  /* EMBED_SECURITY_HELPERS_END */

  function emit(controller, type, payload) {
    var detail = { type: type, payload: payload || {} };
    if (controller.options.onEvent) controller.options.onEvent(detail);
    if (controller.target && controller.target.dispatchEvent) {
      controller.target.dispatchEvent(new CustomEvent("super-agent-chat", { detail: detail }));
    }
  }

  function create(options, target) {
    options = Object.assign({ theme: "dark", context: {} }, options || {});
    var chatUrl = EmbedSecurity.resolveChatUrl(options, global.location.href, defaultChatUrl);
    var expectedOrigin = new URL(chatUrl).origin;
    var localFileDemo = expectedOrigin === "null" && Boolean(options.demo) && global.location.protocol === "file:";
    if (expectedOrigin === "null" && !localFileDemo) throw new Error("SuperAgentChat requires an HTTP(S) chat origin");
    var targetOrigin = localFileDemo ? "*" : expectedOrigin;
    var iframe = document.createElement("iframe");
    var nonce = EmbedSecurity.randomNonce();
    var ready = false;
    var initialized = false;
    var closed = false;
    var pending = [];
    var knownTypes = {
      "super-agent:ready": true,
      "super-agent:resize": true,
      "super-agent:message": true,
      "super-agent:run-status": true,
      "super-agent:approval": true,
      "super-agent:artifact": true,
      "super-agent:error": true,
      "super-agent:close-request": true,
      "super-agent:context": true,
      "super-agent:run-settings": true
    };

    iframe.title = options.title || "Super Agent 对话窗口";
    iframe.setAttribute("allow", "clipboard-write; fullscreen");
    iframe.setAttribute("referrerpolicy", "no-referrer");
    iframe.style.border = "0";
    iframe.style.display = "block";
    iframe.style.width = "100%";
    iframe.style.height = "100%";
    iframe.style.background = "#0d1110";

    function envelope(type, payload) {
      return { source: "super-agent-host", version: 1, type: type, nonce: nonce, payload: payload || {} };
    }
    function send(message) {
      if (!closed && iframe.contentWindow) iframe.contentWindow.postMessage(message, targetOrigin);
    }
    function sendInit() {
      if (closed || initialized) return;
      initialized = true;
      send(envelope("super-agent:init", {
        context: options.context || {},
        theme: options.theme || "dark",
        demo: Boolean(options.demo),
        entryAgent: options.entryAgent || "supervisor",
        settings: {
          model: options.model,
          thinking: options.thinking,
          authorizationMode: options.authorizationMode
        },
        integration: options.integration || null,
        initialization: options.initialization || null
      }));
    }

    var controller = {
      iframe: iframe,
      options: options,
      target: target || null,
      post: function (type, payload) {
        if (closed) return;
        var message = envelope(type, payload);
        if (ready) send(message);
        else pending.push(message);
      },
      close: function () {
        if (closed) return;
        closed = true;
        global.removeEventListener("message", onMessage);
        iframe.remove();
        emit(controller, "closed", {});
      }
    };

    function onMessage(event) {
      if (closed || !EmbedSecurity.isTrustedMessage(event, iframe.contentWindow, expectedOrigin, nonce)) return;
      var data = event.data;
      if (!Object.prototype.hasOwnProperty.call(knownTypes, data.type)) return;
      if (!ready) {
        if (data.type !== "super-agent:ready") return;
        ready = true;
        while (pending.length) send(pending.shift());
        emit(controller, data.type, data.payload || {});
        return;
      }
      if (data.type === "super-agent:ready") return;
      if (data.type === "super-agent:resize" && typeof data.payload.height === "number" && options.autoResize) {
        var height = EmbedSecurity.boundedHeight(data.payload.height, 320, 1200);
        if (height != null) iframe.style.height = height + "px";
      }
      emit(controller, data.type, data.payload || {});
    }

    iframe.addEventListener("load", sendInit);
    global.addEventListener("message", onMessage);
    instances.set(iframe, controller);
    iframe.src = chatUrl;
    return controller;
  }

  function mount(target, options) {
    var element = typeof target === "string" ? document.querySelector(target) : target;
    if (!element) throw new Error("SuperAgentChat.mount: target not found");
    var controller = create(options, element);
    element.appendChild(controller.iframe);
    return controller;
  }

  function open(options) {
    options = Object.assign({ theme: "dark", context: {} }, options || {});
    var previousFocus = document.activeElement;
    var overlay = document.createElement("div");
    var panel = document.createElement("section");
    var closeButton = document.createElement("button");
    var controller;

    overlay.className = "super-agent-chat-overlay";
    panel.className = "super-agent-chat-panel";
    panel.setAttribute("role", "dialog");
    panel.setAttribute("aria-modal", "true");
    panel.setAttribute("aria-label", "Super Agent 对话");
    closeButton.className = "super-agent-chat-close";
    closeButton.type = "button";
    closeButton.setAttribute("aria-label", "关闭对话窗口");
    closeButton.textContent = "×";

    overlay.style.cssText = "position:fixed;inset:0;z-index:2147483000;display:grid;place-items:center;padding:16px;background:rgba(3,8,6,.72);backdrop-filter:blur(8px);font-family:Inter,system-ui,-apple-system,Segoe UI,sans-serif;";
    panel.style.cssText = "position:relative;width:min(940px,calc(100vw - 32px));height:min(860px,calc(100vh - 32px));overflow:hidden;border:1px solid #2a3730;border-radius:18px;background:#0d1110;box-shadow:0 30px 100px rgba(0,0,0,.55);";
    closeButton.style.cssText = "position:absolute;right:12px;top:12px;z-index:5;width:32px;height:32px;border:1px solid #33443a;border-radius:9px;background:#152019;color:#d8e7dd;cursor:pointer;font-size:20px;line-height:1;";
    panel.appendChild(closeButton);
    overlay.appendChild(panel);
    document.body.appendChild(overlay);

    controller = create(options, overlay);
    panel.appendChild(controller.iframe);
    var originalClose = controller.close;
    var closed = false;
    var baseEmit = controller.options.onEvent;
    function onKeyDown(event) {
      if (event.key === "Escape") controller.close();
    }
    controller.options.onEvent = function (detail) {
      if (detail.type === "super-agent:close-request") {
        controller.close();
        return;
      }
      if (detail.type === "closed") {
        closed = true;
        document.removeEventListener("keydown", onKeyDown);
      }
      if (baseEmit) baseEmit(detail);
    };
    controller.close = function () {
      if (closed) return;
      originalClose();
      overlay.remove();
      if (previousFocus && previousFocus.focus) previousFocus.focus();
    };
    closeButton.addEventListener("click", controller.close);
    overlay.addEventListener("click", function (event) {
      if (event.target === overlay && options.closeOnBackdrop !== false) controller.close();
    });
    document.addEventListener("keydown", onKeyDown);
    setTimeout(function () { closeButton.focus(); }, 0);
    return controller;
  }

  global.SuperAgentChat = {
    mount: mount,
    open: open,
    version: "1.0.0"
  };
})(window);
