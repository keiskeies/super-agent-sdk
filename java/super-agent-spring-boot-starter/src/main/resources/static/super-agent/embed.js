(function (global) {
  "use strict";

  var script = document.currentScript;
  var defaultChatUrl = new URL("chat.html", script.src).href;
  var instances = new WeakMap();
  var sequence = 0;

  function nextId(prefix) {
    sequence += 1;
    return prefix + "-" + Date.now().toString(36) + "-" + sequence;
  }

  function randomNonce() {
    if (global.crypto && global.crypto.getRandomValues) {
      var bytes = new Uint8Array(16);
      global.crypto.getRandomValues(bytes);
      return Array.from(bytes, function (value) {
        return value.toString(16).padStart(2, "0");
      }).join("");
    }
    return nextId("nonce");
  }

  function resolveChatUrl(options) {
    var value = options.chatUrl || defaultChatUrl;
    var url = new URL(value, global.location.href);
    var params = new URLSearchParams();
    if (options.demo) params.set("demo", "1");
    if (options.apiBase) params.set("api-base", options.apiBase);
    if (options.token) params.set("token", options.token);
    if (params.toString()) url.hash = params.toString();
    return url.href;
  }

  function emit(controller, type, payload) {
    var detail = { type: type, payload: payload || {} };
    if (controller.options.onEvent) controller.options.onEvent(detail);
    if (controller.target && controller.target.dispatchEvent) {
      controller.target.dispatchEvent(new CustomEvent("super-agent-chat", { detail: detail }));
    }
  }

  function create(options, target) {
    options = Object.assign({ theme: "dark", context: {} }, options || {});
    var chatUrl = resolveChatUrl(options);
    var expectedOrigin = new URL(chatUrl).origin;
    var iframe = document.createElement("iframe");
    var nonce = randomNonce();
    var ready = false;
    var closed = false;
    var pending = [];

    iframe.src = chatUrl;
    iframe.title = options.title || "Super Agent 对话窗口";
    iframe.setAttribute("allow", "clipboard-write; fullscreen");
    iframe.setAttribute("referrerpolicy", "no-referrer");
    iframe.style.border = "0";
    iframe.style.display = "block";
    iframe.style.width = "100%";
    iframe.style.height = "100%";
    iframe.style.background = "#0d1110";

    var controller = {
      iframe: iframe,
      options: options,
      target: target || null,
      post: function (type, payload) {
        var envelope = {
          source: "super-agent-host",
          version: 1,
          type: type,
          nonce: nonce,
          payload: payload || {}
        };
        if (ready && !closed) {
          iframe.contentWindow.postMessage(envelope, expectedOrigin);
        } else {
          pending.push(envelope);
        }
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
      if (closed || event.source !== iframe.contentWindow || event.origin !== expectedOrigin) return;
      var data = event.data;
      if (!data || data.source !== "super-agent-chat" || data.version !== 1) return;
      if (data.type === "super-agent:ready") {
        ready = true;
        controller.post("super-agent:init", {
          context: options.context || {},
          theme: options.theme || "dark",
          demo: Boolean(options.demo),
          entryAgent: options.entryAgent || "supervisor",
          settings: {
            model: options.model,
            thinking: options.thinking,
            authorizationMode: options.authorizationMode
          },
          initialization: options.initialization || null
        });
        while (pending.length) {
          iframe.contentWindow.postMessage(pending.shift(), expectedOrigin);
        }
      }
      if (data.type === "super-agent:resize") {
        if (typeof data.payload.height === "number" && options.autoResize) {
          iframe.style.height = Math.max(320, Math.min(1200, data.payload.height)) + "px";
        }
      }
      emit(controller, data.type, data.payload || {});
    }

    global.addEventListener("message", onMessage);
    instances.set(iframe, controller);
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
