"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

function loadHelper(source, startMarker, endMarker, exportName) {
  const start = source.indexOf(startMarker);
  const end = source.indexOf(endMarker, start);
  assert.ok(start >= 0 && end > start, `missing ${exportName} helper block`);
  const sandbox = { URL, URLSearchParams };
  sandbox.global = sandbox;
  vm.runInNewContext(source.slice(start + startMarker.length, end), sandbox);
  return sandbox[exportName];
}

const chatSource = fs.readFileSync(path.join(__dirname, "chat.html"), "utf8");
const embedSource = fs.readFileSync(path.join(__dirname, "embed.js"), "utf8");
const chatSecurity = loadHelper(chatSource, "/* CHAT_SECURITY_HELPERS_START */", "/* CHAT_SECURITY_HELPERS_END */", "ChatSecurity");
const chatInitialization = loadHelper(chatSource, "/* CHAT_INITIALIZATION_HELPERS_START */", "/* CHAT_INITIALIZATION_HELPERS_END */", "ChatInitialization");
const mergeToolRecords = loadHelper(chatSource, "/* CHAT_MESSAGE_HELPERS_START */", "/* CHAT_MESSAGE_HELPERS_END */", "mergeToolRecords");
const restoreSandbox = { ChatSecurity: chatSecurity };
vm.runInNewContext(
  chatSource.slice(chatSource.indexOf("/* CHAT_MESSAGE_HELPERS_START */") + "/* CHAT_MESSAGE_HELPERS_START */".length,
    chatSource.indexOf("/* CHAT_MESSAGE_HELPERS_END */")),
  restoreSandbox
);
const createRestoredRunState = restoreSandbox.createRestoredRunState;
const embedSecurity = loadHelper(embedSource, "/* EMBED_SECURITY_HELPERS_START */", "/* EMBED_SECURITY_HELPERS_END */", "EmbedSecurity");

function loadHostBindings() {
  const startMarker = "/* CHAT_HOST_BINDINGS_START */";
  const endMarker = "/* CHAT_HOST_BINDINGS_END */";
  const start = chatSource.indexOf(startMarker);
  const end = chatSource.indexOf(endMarker, start);
  assert.ok(start >= 0 && end > start, "missing HostBindings helper block");
  const localStore = new Map();
  const sessionStore = new Map();
  const sandbox = { URL, URLSearchParams, console };
  sandbox.window = {
    location: { search: "", hash: "" },
    localStorage: {
      getItem(key) { return localStore.has(key) ? localStore.get(key) : null; },
      setItem(key, value) { localStore.set(key, String(value)); }
    },
    sessionStorage: {
      getItem(key) { return sessionStore.has(key) ? sessionStore.get(key) : null; },
      setItem(key, value) { sessionStore.set(key, String(value)); }
    },
    addEventListener() {},
    removeEventListener() {},
    matchMedia() { return { matches: false }; }
  };
  sandbox.document = { cookie: "", querySelectorAll() { return []; } };
  sandbox.global = sandbox.window;
  vm.runInNewContext(chatSource.slice(start + startMarker.length, end), sandbox);
  return { bindings: sandbox.HostBindings, localStore, sessionStore, window: sandbox.window, document: sandbox.document };
}

const hostBindings = loadHostBindings();
const HostBindings = hostBindings.bindings;

const approvalSandbox = {
  state: { currentRun: null },
  ChatSecurity: chatSecurity,
  normalizeApproval(value) { return value; },
  normalizeTool(value) { return value; },
  addSystemNote() {},
  publicRunSettings(settings) { return settings || {}; },
  updateMessageContent() {},
  renderMessages() {},
  updateComposer() {},
  postToParent() {}
};
vm.runInNewContext(
  chatSource.slice(chatSource.indexOf("      function eventType"), chatSource.indexOf("      function applyEventBatch")),
  approvalSandbox
);
const messageSandbox = {
  ChatSecurity: chatSecurity,
  mergeToolRecords,
  uid() { return "generated-id"; },
  now() { return new Date("2026-01-01T00:00:00Z"); }
};
vm.runInNewContext(
  chatSource.slice(chatSource.indexOf("      function normalizeTool"), chatSource.indexOf("      function eventType")),
  messageSandbox
);

test("embed nonce is cryptographically random and has no weak fallback", () => {
  let calls = 0;
  const crypto = {
    getRandomValues(bytes) {
      calls += 1;
      bytes.fill(7);
      return bytes;
    }
  };
  const nonce = embedSecurity.randomNonce(crypto);
  assert.equal(calls, 1);
  assert.match(nonce, /^[0-9a-f]{32}$/);
  assert.equal(embedSecurity.validNonce(nonce), true);
  assert.throws(() => embedSecurity.randomNonce(null), /secure browser context/);
});

test("embed URLs keep tokens only in the fragment and never in query parameters", () => {
  const url = new URL(embedSecurity.resolveChatUrl({
    chatUrl: "https://agent.example/chat.html?token=old_query_secret#token=fragment_secret&demo=1",
    token: "new_embed_secret",
    demo: true,
    apiBase: "https://agent.example/api/super-agent/v1"
  }, "https://app.example/page", "https://agent.example/chat.html"));
  assert.equal(url.searchParams.has("token"), false);
  assert.equal(url.searchParams.get("demo"), "1");
  assert.equal(url.searchParams.get("api-base"), "https://agent.example/api/super-agent/v1");
  assert.equal(new URLSearchParams(url.hash.slice(1)).get("token"), "new_embed_secret");
  assert.equal(url.hash.includes("demo"), false);
});

test("embed rejects non-HTTP chat URLs outside local demo mode", () => {
  assert.throws(() => embedSecurity.resolveChatUrl({ chatUrl: "javascript:alert(1)" }, "https://app.example/", "https://agent.example/chat.html"), /HTTP/);
  const local = embedSecurity.resolveChatUrl({ chatUrl: "chat.html", demo: true }, "file:///D:/demo/index.html", "file:///D:/demo/chat.html");
  assert.equal(new URL(local).protocol, "file:");
});

test("host and chat validate source, exact origin and nonce", () => {
  const source = {};
  const nonce = "0123456789abcdef0123456789abcdef";
  const message = { source: "super-agent-chat", version: 1, type: "super-agent:ready", nonce, payload: {} };
  const event = { source, origin: "https://agent.example", data: message };
  assert.equal(embedSecurity.isTrustedMessage(event, source, "https://agent.example", nonce), true);
  assert.equal(embedSecurity.isTrustedMessage({ ...event, source: {} }, source, "https://agent.example", nonce), false);
  assert.equal(embedSecurity.isTrustedMessage({ ...event, origin: "https://evil.example" }, source, "https://agent.example", nonce), false);
  assert.equal(embedSecurity.isTrustedMessage({ ...event, data: { ...message, nonce: "fedcba9876543210fedcba9876543210" } }, source, "https://agent.example", nonce), false);

  const parent = {};
  const init = {
    source: parent, origin: "https://app.example", data: {
      source: "super-agent-host", version: 1, type: "super-agent:init", nonce, payload: {}
    }
  };
  assert.equal(chatSecurity.canEstablishParent(init, parent, false), true);
  assert.equal(chatSecurity.canEstablishParent(init, parent, false, ["https://app.example"]), true);
  assert.equal(chatSecurity.canEstablishParent(init, parent, false, ["https://other.example"]), false);
  assert.equal(chatSecurity.canEstablishParent(init, parent, false, []), false);
  assert.equal(chatSecurity.parentOriginAllowed("https://app.example", ["https://app.example"]), true);
  assert.equal(chatSecurity.parentOriginAllowed("https://evil.example", ["https://app.example"]), false);
  assert.equal(chatSecurity.canEstablishParent({ ...init, origin: "null" }, parent, false), false);
  assert.equal(chatSecurity.canEstablishParent({ ...init, origin: "null" }, parent, true), true);
  assert.equal(chatSecurity.canEstablishParent({ ...init, data: { ...init.data, nonce: "short" } }, parent, false), false);
  const binding = { origin: init.origin, nonce };
  assert.equal(chatSecurity.isTrustedParentMessage(init, parent, binding, false), true);
  assert.equal(chatSecurity.isTrustedParentMessage({ ...init, source: {} }, parent, binding, false), false);
});

test("fragment credential is consumed once and stripped from URL history", () => {
  const replacements = [];
  const history = {
    state: { retained: true },
    replaceState(state, title, url) { replacements.push({ state, title, url }); }
  };
  const token = chatSecurity.consumeEmbedToken({
    hash: "#token=embed_secret&demo=1",
    search: "?token=query_secret&project_id=P100",
    pathname: "/super-agent/ui/chat.html"
  }, history);
  assert.equal(token, "embed_secret");
  assert.deepEqual(replacements, [{
    state: { retained: true }, title: "", url: "/super-agent/ui/chat.html?project_id=P100"
  }]);
  assert.equal(replacements[0].url.includes("secret"), false);
  assert.equal(replacements[0].url.includes("token"), false);
});

test("fragment cleanup fails closed without exposing the credential", () => {
  assert.throws(() => chatSecurity.consumeEmbedToken({
    hash: "#token=do_not_leak", search: "", pathname: "/chat.html"
  }, { replaceState() { throw new Error("blocked"); } }), (error) => {
    assert.equal(error.message.includes("do_not_leak"), false);
    return true;
  });
});

test("error redaction removes embed and access tokens", () => {
  const message = chatSecurity.redactSecrets("exchange failed for embed_secret and access_secret", ["embed_secret", "access_secret"]);
  assert.equal(message.includes("embed_secret"), false);
  assert.equal(message.includes("access_secret"), false);
  assert.match(message, /\[redacted\]/);
});

test("Markdown escapes raw HTML and rejects executable links", () => {
  const rendered = chatSecurity.renderMarkdown('<img src=x onerror="alert(1)"> [bad](javascript:alert(1)) [ok](https://example.com/docs)');
  assert.equal(rendered.includes("<img"), false);
  assert.equal(rendered.includes("javascript:"), false);
  assert.match(rendered, /&lt;img/);
  assert.match(rendered, /href="https:\/\/example\.com\/docs" target="_blank" rel="noopener noreferrer"/);
  assert.equal(chatSecurity.safeUrl("data:text/html,<script>"), null);
  assert.equal(chatSecurity.safeUrl("//evil.example/path"), null);
  assert.equal(chatSecurity.safeUrl("/safe/path", "https://agent.example/chat"), "/safe/path");
});

test("event cursor deduplicates replayed sequence numbers and event IDs", () => {
  const cursor = new chatSecurity.EventCursor();
  assert.equal(cursor.accept({ sequence: 1, eventId: "event-1" }), true);
  assert.equal(cursor.accept({ sequence: 1, eventId: "event-1" }), false);
  assert.equal(cursor.accept({ sequence: 2, eventId: "event-1" }), false);
  assert.equal(cursor.accept({ sequence: 2, eventId: "event-2" }), true);
  assert.equal(cursor.lastSequence, 2);
  cursor.advance(5);
  assert.equal(cursor.lastSequence, 5);
});

test("resize values are finite and bounded", () => {
  assert.equal(chatSecurity.boundedHeight(10), 320);
  assert.equal(chatSecurity.boundedHeight(5000), 1200);
  assert.equal(chatSecurity.boundedHeight(640.9), 640);
  assert.equal(chatSecurity.boundedHeight(Number.NaN), null);
  assert.equal(chatSecurity.boundedHeight(Number.POSITIVE_INFINITY), null);
  assert.equal(embedSecurity.boundedHeight(10), 320);
  assert.equal(embedSecurity.boundedHeight(5000), 1200);
});

test("real chat wiring binds server origins, queues early init and marks API requests", () => {
  assert.match(chatSource, /state\.realConnection && !ChatSecurity\.parentOriginAllowed\(event\.origin, state\.allowedParentOrigins\)/);
  assert.match(chatSource, /state\.pendingParentInit = event/);
  assert.match(chatSource, /function establishPendingParent\(\)/);
  assert.match(chatSource, /headers\["X-Super-Agent-Request"\] = "1"/);
  assert.match(chatSource, /file\.size > state\.uploadMaxBytes/);
  assert.doesNotMatch(chatSource, /file\.size > 10 \* 1024 \* 1024/);
});

test("embedded exchange binding locks agent, context and session", () => {
  assert.match(chatSource, /state\.boundEntryAgent = exchanged\.entryAgent/);
  assert.match(chatSource, /state\.boundContext = clone\(exchanged\.context\)/);
  assert.match(chatSource, /state\.boundSessionId = exchangedSessionId/);
  assert.match(chatSource, /function effectiveContext\(\)/);
  assert.match(chatSource, /return state\.boundContext \? mergeConfig\(state\.context, state\.boundContext\)/);
  assert.match(chatSource, /input\.disabled = Boolean\(state\.currentRun\) \|\| contextFieldBound\(field\)/);
  assert.match(chatSource, /if \(state\.boundEntryAgent && id !== state\.boundEntryAgent\)/);
  assert.match(chatSource, /if \(state\.boundSessionId && sessionId !== state\.boundSessionId\) return/);
  assert.match(chatSource, /var entryAgent = state\.boundEntryAgent \|\| state\.entryAgent/);
});

test("initialization precedence is configurable from low to high", () => {
  const config = {
    initialization: {
      precedence: ["defaults", "parent", "query", "local-storage", "config"],
      context: [{ id: "projectId", payloadKey: "project.id", type: "string", default: "default" }],
      query: { context: { project: "projectId" }, preferences: {} }
    },
    init: { context: { projectId: "config" }, model: "config-model" }
  };
  const params = new URLSearchParams("project=query&model=query-model");
  const stored = { context: { projectId: "stored" }, preferences: { model: "stored-model" } };
  const parent = { context: { projectId: "parent" }, settings: { model: "parent-model" } };
  const resolved = chatInitialization.resolve(config, params, parent, stored);
  assert.deepEqual(JSON.parse(JSON.stringify(resolved.context)), { project: { id: "config" } });
  assert.equal(resolved.preferences.model, "config-model");

  config.initialization.precedence = ["defaults", "config", "local-storage", "query", "parent"];
  const parentWins = chatInitialization.resolve(config, params, parent, stored);
  assert.deepEqual(JSON.parse(JSON.stringify(parentWins.context)), { project: { id: "parent" } });
  assert.equal(parentWins.preferences.model, "parent-model");
});

test("server initialization stays nested and does not leak schema into context", () => {
  const config = {
    models: [{ id: "default" }],
    initialization: {
      context: [{ id: "projectId", payloadKey: "project_id", default: "old" }]
    }
  };
  const merged = chatInitialization.serverConfig(config, {
    precedence: ["defaults", "config", "local-storage", "query", "parent"],
    context: [{ id: "projectId", payloadKey: "project_id", default: "P100" }],
    preferences: { model: { default: "default" } },
    query: { context: { project_id: "projectId" }, preferences: {} }
  });
  assert.deepEqual(Object.keys(merged).sort(), ["initialization", "models"]);
  assert.equal(merged.initialization.context[0].default, "P100");
  const resolved = chatInitialization.resolve(merged, new URLSearchParams(), null, {});
  assert.deepEqual(JSON.parse(JSON.stringify(resolved.context)), { project_id: "P100" });
});

test("context initialization preserves number boolean and json types", () => {
  const config = {
    initialization: {
      context: [
        { id: "count", payloadKey: "metrics.count", type: "number", default: 1 },
        { id: "enabled", payloadKey: "flags.enabled", type: "boolean", default: true },
        { id: "options", payloadKey: "options", type: "json", default: { fallback: true } }
      ],
      query: {
        context: { count: "count", enabled: "enabled", options: "options" },
        preferences: {}
      }
    }
  };
  const params = new URLSearchParams("count=42&enabled=false&options=%7B%22items%22%3A%5B1%2Ctrue%5D%7D");
  const resolved = chatInitialization.resolve(config, params, null, {});
  assert.deepEqual(JSON.parse(JSON.stringify(resolved.context)), {
    metrics: { count: 42 },
    flags: { enabled: false },
    options: { items: [1, true] }
  });

  const invalid = chatInitialization.resolve(config, new URLSearchParams("count=NaN&enabled=maybe&options=%7Bbad"), null, {});
  assert.deepEqual(JSON.parse(JSON.stringify(invalid.context)), {
    metrics: { count: 1 },
    flags: { enabled: true },
    options: { fallback: true }
  });
});

test("initialization rejects prototype pollution keys", () => {
  const malicious = JSON.parse('{"__proto__":{"polluted":true},"constructor":{"prototype":{"polluted":true}},"safe":"ok"}');
  const resolved = chatInitialization.resolve({ initialization: { context: [] } }, {}, { context: malicious }, {});
  assert.equal({}.polluted, undefined);
  assert.equal(Object.prototype.hasOwnProperty.call(resolved.context, "__proto__"), false);
  assert.equal(Object.prototype.hasOwnProperty.call(resolved.context, "constructor"), false);
  assert.equal(resolved.context.safe, "ok");
});

test("parent initialization cannot replace server configuration", () => {
  assert.doesNotMatch(chatSource, /state\.config = mergeConfig\(state\.config, payload\.initialization\)/);
  assert.match(chatSource, /function applyParentInitialization\(payload\)/);
  assert.match(chatSource, /applyParentInitialization\(payload\);/);
  assert.match(chatSource, /if \(state\.boundEntryAgent \|\| state\.boundContext \|\| state\.boundSessionId\) applyEmbedBinding\(\);/);
});

test("restored tool duplicates preserve terminal state", () => {
  const requested = { id: "call-1", name: "create", summary: "等待执行", status: "requested", input: { id: 1 } };
  const running = { ...requested, summary: "执行中", status: "running" };
  const completed = { ...requested, summary: "完成", status: "succeeded", output: { ok: true }, duration: 12 };
  for (const records of [[requested, running, completed], [completed, requested, running]]) {
    const merged = mergeToolRecords(records);
    assert.equal(merged.length, 1);
    assert.equal(merged[0].status, "succeeded");
    assert.equal(merged[0].summary, "完成");
    assert.deepEqual(JSON.parse(JSON.stringify(merged[0].output)), { ok: true });
    assert.equal(merged[0].duration, 12);
  }
  const failed = mergeToolRecords([completed, { ...requested, status: "failed", summary: "失败" }]);
  assert.equal(failed[0].status, "failed");
  assert.equal(failed[0].summary, "失败");
});

test("terminal run statuses normalize backend enum casing", () => {
  assert.equal(chatSecurity.normalizeStatus("WAITING_APPROVAL"), "waiting_approval");
  assert.equal(chatSecurity.isTerminalStatus("SUCCEEDED"), true);
  assert.equal(chatSecurity.isTerminalStatus("TIMED_OUT"), true);
  assert.equal(chatSecurity.isTerminalStatus("RUNNING"), false);
});

test("parallel approval decisions stay waiting until every approval resolves", () => {
  const runState = {
    id: "run-1",
    terminal: false,
    status: "running",
    cursor: new chatSecurity.EventCursor(),
    terminalNotified: new Set(),
    notifiedApprovals: new Set()
  };
  approvalSandbox.state.currentRun = runState;
  const assistant = { id: "message-1", approvals: [], tools: [] };
  const apply = approvalSandbox.applyRunEvent;
  const event = (sequence, data) => ({ sequence, eventId: `event-${sequence}`, type: data.type, data });

  apply(runState, assistant, event(1, {
    type: "tool.approval.requested", approvalId: "approval-1", tool: "power:api-create", toolCallId: "call-1"
  }));
  apply(runState, assistant, event(2, {
    type: "tool.approval.requested", approvalId: "approval-2", tool: "power:ui-create", toolCallId: "call-2"
  }));
  apply(runState, assistant, event(3, {
    type: "tool.approval.decided", approvalId: "approval-1", decision: "approved"
  }));
  assert.equal(assistant.approvals[0].status, "approved");
  assert.equal(assistant.approvals[1].status, "pending");
  assert.equal(runState.status, "waiting_approval");
  assert.equal(approvalSandbox.state.currentRun.status, "waiting_approval");

  apply(runState, assistant, event(4, {
    type: "tool.approval.decided", approvalId: "approval-2", decision: "rejected"
  }));
  assert.equal(assistant.approvals[1].status, "rejected");
  assert.equal(runState.status, "running");
});

test("failed terminal runs expire unresolved approval cards", () => {
  const runState = {
    id: "run-2",
    terminal: false,
    status: "running",
    cursor: new chatSecurity.EventCursor(),
    terminalNotified: new Set(),
    notifiedApprovals: new Set()
  };
  approvalSandbox.state.currentRun = runState;
  const assistant = {
    approvals: [{ id: "approval-1", status: "pending" }, { id: "approval-2", status: "approved" }]
  };
  assistant.approval = assistant.approvals[0];

  approvalSandbox.applyRunEvent(runState, assistant, {
    sequence: 1,
    eventId: "event-1",
    type: "run.failed",
    data: { message: "worker failed" }
  });
  assert.equal(runState.terminal, true);
  assert.equal(assistant.approvals[0].status, "expired");
  assert.equal(assistant.approvals[1].status, "approved");
});

test("restored terminal messages cannot reactivate pending approvals", () => {
  const messages = messageSandbox.normalizeMessages([{
    id: "assistant-run-1",
    role: "assistant",
    runId: "run-1",
    status: "TIMED_OUT",
    approvals: [{ id: "approval-1", status: "pending" }]
  }]);
  assert.equal(messages[0].runId, "run-1");
  assert.equal(messages[0].status, "timed_out");
  assert.equal(messages[0].approvals[0].status, "expired");
});

test("active runs restore from the server sequence without replaying rendered history", () => {
  const messages = messageSandbox.normalizeMessages([{
    id: "assistant-run-active",
    role: "assistant",
    runId: "run-active",
    sequence: 17,
    status: "WAITING_APPROVAL",
    content: "already rendered",
    runSettings: { model: "fast", context: { project_id: "P100" } }
  }]);
  const restored = createRestoredRunState(messages[0], {
    model: "default", thinking: "medium", authorizationMode: "controlled", context: {}
  });
  assert.equal(restored.id, "run-active");
  assert.equal(restored.status, "waiting_approval");
  assert.equal(restored.lastSequence, 17);
  assert.equal(restored.settings.model, "fast");
  assert.deepEqual(JSON.parse(JSON.stringify(restored.settings.context)), { project_id: "P100" });
  assert.equal(restored.cursor.accept({ sequence: 17, eventId: "old-event" }), false);
  assert.equal(restored.cursor.accept({ sequence: 18, eventId: "new-event" }), true);
  assert.equal(restored.assistant.content, "already rendered");
});

test("active run restoration fails closed for terminal or unversioned history", () => {
  assert.equal(createRestoredRunState({ runId: "run-1", runSequence: 2, status: "SUCCEEDED" }), null);
  assert.equal(createRestoredRunState({ runId: "run-1", status: "RUNNING" }), null);
  assert.equal(createRestoredRunState({ runId: "run-1", runSequence: -1, status: "RUNNING" }), null);
  assert.match(chatSource, /if \(active && active\.loaded && !active\.loadError\) restoreActiveRun\(active\);/);
});

test("chat shell keeps a live context panel without a status bar", () => {
  assert.match(chatSource, /<aside class="context-panel" id="contextPanel" data-testid="context-panel"/);
  assert.doesNotMatch(chatSource, /class="statusbar"/);
  assert.match(chatSource, /function renderContextPanel\(\)/);
  assert.match(chatSource, /dom\.contextToggle\.addEventListener\("click"/);
});

test("topbar defers environment and project labels to the composer footer", () => {
  const topbar = chatSource.slice(chatSource.indexOf('<header class="topbar">'), chatSource.indexOf('<div class="messages-scroll"'));
  assert.doesNotMatch(topbar, /id="demoBadge"/);
  assert.doesNotMatch(topbar, /id="contextChip"/);
  assert.doesNotMatch(topbar, /class="demo-badge"/);
  assert.match(topbar, /id="agentSelect"/);
});

test("context panel becomes a drawer on narrow viewports", () => {
  assert.match(chatSource, /@media \(max-width: 1100px\)/);
  assert.match(chatSource, /body\.context-open \.context-panel \{ transform: none; \}/);
  assert.match(chatSource, /if \(window\.innerWidth <= 1100\) setContextPanelOpen\(false\);/);
});

test("context status follows approval and run completion transitions", () => {
  assert.match(chatSource, /state\.currentRun\.status = "waiting_approval";\s+renderMessages\(\);/);
  assert.match(chatSource, /updateComposer\(\);\s+renderContextPanel\(\);\s+scrollToBottom\(true\);/);
});

test("model thinking and authorization controls stay visible in the composer", () => {
  const composer = chatSource.slice(chatSource.indexOf('<div class="composer-bottom">'), chatSource.indexOf('<div class="composer-foot">'));
  assert.match(composer, /class="composer-controls"/);
  assert.match(composer, /class="select-wrap"/);
  assert.match(composer, /class="select-chevron"/);
  assert.match(composer, /id="modelSelect"/);
  assert.match(composer, /id="thinkingSelect"/);
  assert.match(composer, /id="authorizationSelect"/);
  assert.doesNotMatch(composer, /id="modeButton"/);
  assert.match(chatSource, /@media \(max-width: 480px\)[\s\S]*?\.thinking-control \{ display: none; \}/);
});

test("composer exposes an add menu and a run scope footer", () => {
  const composer = chatSource.slice(chatSource.indexOf('<div class="composer-zone">'), chatSource.indexOf('</main>'));
  assert.match(composer, /id="plusButton"[^>]*aria-haspopup="menu"/);
  assert.match(composer, /<div class="composer-menu" id="composerMenu" role="menu" hidden>/);
  assert.match(composer, /id="menuAttach"/);
  assert.match(composer, /id="menuVoice"/);
  assert.match(composer, /id="menuContext"/);
  assert.match(composer, /<div class="composer-foot">/);
  assert.match(composer, /id="composerEnvLabel"/);
  assert.match(composer, /id="composerScopeLabel"/);
  assert.doesNotMatch(composer, /id="modeButton"/);
  assert.match(chatSource, /function setComposerMenu\(open\)/);
  assert.match(chatSource, /if \(!event\.target\.closest\("\.composer-plus-wrap"\)\) setComposerMenu\(false\);/);
  assert.match(chatSource, /if \(!featureEnabled\("attachments"\)\) state\.pendingFiles = \[\];\s+dom\.voice\.disabled = busy \|\| !canSend;\s+dom\.plus\.disabled = busy \|\| !canSend;\s+if \(busy\) setComposerMenu\(false\);/);
});

test("desktop session rail can collapse to an icon strip", () => {
  assert.match(chatSource, /id="railToggle"/);
  assert.match(chatSource, /body\.sidebar-collapsed \{ --sidebar-width: 68px; \}/);
  assert.match(chatSource, /classList\.toggle\("sidebar-collapsed"\)/);
  assert.match(chatSource, /body\.sidebar-collapsed \.rail-toggle svg \{ transform: rotate\(180deg\); \}/);
  assert.match(chatSource, /body\.sidebar-collapsed \.new-chat \{[^}]*width: 44px;[^}]*min-height: 44px;[^}]*margin: 0 auto 14px;/);
  assert.match(chatSource, /body\.sidebar-collapsed \.session-item \{[^}]*width: 44px;[^}]*min-height: 44px;[^}]*margin: 0 auto 6px;/);
});

test("host bindings normalize provider aliases and JSON paths", () => {
  const parsed = HostBindings.parse({ sourceType: "localstorage", key: "user_info", path: "nick_name", format: "json" });
  assert.equal(parsed.provider, "localStorage");
  assert.equal(parsed.locator, "user_info");
  assert.equal(parsed.path, "nick_name");
  assert.equal(parsed.format, "json");
  assert.equal(HostBindings.parse("cookie:ACCESS_TOKEN").provider, "cookie");
  assert.equal(HostBindings.parse({ read: "query:project_id" }).locator, "project_id");
  assert.equal(HostBindings.parse({ sourceType: "unknown", key: "x" }).provider, "unknown");
});

test("host bindings read JSON values, cookies and query parameters", () => {
  hostBindings.localStore.set("user_info", JSON.stringify({ nick_name: "张三", tenant_id: "t-1" }));
  assert.equal(HostBindings.read("localStorage:user_info#nick_name"), "张三");
  assert.equal(HostBindings.read({ sourceType: "localStorage", key: "user_info", path: "tenant_id", format: "json" }), "t-1");
  hostBindings.document.cookie = "ACCESS_TOKEN=abc%20123; theme=night";
  assert.equal(HostBindings.read("cookie:ACCESS_TOKEN"), "abc 123");
  hostBindings.window.location.search = "?project_id=P100&theme=dark";
  assert.equal(HostBindings.read("query:project_id"), "P100");
  assert.equal(HostBindings.read("localStorage:missing"), null);
});

test("host bindings reject unsafe JSON paths and missing values", () => {
  hostBindings.localStore.set("payload", JSON.stringify({ safe: 1 }));
  assert.equal(HostBindings.read("localStorage:payload#__proto__"), null);
  assert.equal(HostBindings.read("localStorage:payload#safe"), 1);
  assert.equal(HostBindings.missing(""), true);
  assert.equal(HostBindings.missing("x"), false);
});

test("host bindings write JSON paths back without destroying siblings", () => {
  hostBindings.localStore.set("prefs", JSON.stringify({ model: "fast", other: true }));
  assert.equal(HostBindings.write("localStorage:prefs#model", "deep"), true);
  assert.deepEqual(JSON.parse(hostBindings.localStore.get("prefs")), { model: "deep", other: true });
  assert.equal(HostBindings.write("localStorage:theme", "light"), true);
  assert.equal(hostBindings.localStore.get("theme"), "light");
});

test("request bindings send headers, query and body with templates", () => {
  hostBindings.localStore.set("access_token", "saa_test");
  hostBindings.localStore.set("user_info", JSON.stringify({ tenant_id: "tenant-a" }));
  const headers = {};
  HostBindings.applyHeaders([
    { name: "X-Tenant-Id", read: "localStorage:user_info#tenant_id" },
    { name: "X-Missing", read: "localStorage:missing" },
    { name: "Host", read: "const:evil" }
  ], headers);
  assert.equal(headers["X-Tenant-Id"], "tenant-a");
  assert.equal(Object.prototype.hasOwnProperty.call(headers, "X-Missing"), false);
  assert.equal(Object.prototype.hasOwnProperty.call(headers, "Host"), false);

  const target = { headers: {}, url: new URL("https://agent.example/api?existing=1"), body: {} };
  HostBindings.applySend({ in: "header", name: "ACCESS_TOKEN", template: "{value}" }, "saa_test", target);
  HostBindings.applySend({ in: "query", name: "token", template: "{value}" }, "saa_test", target);
  HostBindings.applySend({ in: "body", field: "accessToken" }, "saa_test", target);
  HostBindings.applySend({ in: "header", name: "X-Bad", template: "{value}" }, "evil\r\nInjected: 1", target);
  assert.equal(target.headers.ACCESS_TOKEN, "saa_test");
  assert.equal(target.url.searchParams.get("token"), "saa_test");
  assert.equal(target.url.searchParams.get("existing"), "1");
  assert.equal(target.body.accessToken, "saa_test");
  assert.equal(Object.prototype.hasOwnProperty.call(target.headers, "X-Bad"), false);
});

test("theme bindings map host values in both directions and support system mode", () => {
  const theme = {
    default: "dark",
    mode: "light-dark",
    values: { dark: ["dark", "night", "1"], light: ["light", "day", "0"] },
    writeValues: { dark: "night", light: "day" }
  };
  assert.equal(HostBindings.resolveTheme(theme, "night"), "dark");
  assert.equal(HostBindings.resolveTheme(theme, "day"), "light");
  assert.equal(HostBindings.resolveTheme(theme, "unknown"), "dark");
  assert.equal(HostBindings.themeWriteValue(theme, "dark"), "night");
  assert.equal(HostBindings.themeWriteValue(theme, "light"), "day");
  const systemTheme = Object.assign({}, theme, { mode: "system" });
  assert.equal(HostBindings.resolveTheme(systemTheme, "system", () => ({ matches: false })), "light");
  assert.equal(HostBindings.resolveTheme(systemTheme, "auto", () => ({ matches: true })), "dark");
});
