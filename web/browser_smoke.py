"""Browser smoke tests for the host integration profile.

Requires Python Playwright with Chromium installed:

    python -m pip install playwright
    playwright install chromium
    python web/browser_smoke.py
"""

import json
import threading
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from playwright.sync_api import sync_playwright


ROOT = Path(__file__).resolve().parent


def bootstrap_payload(anonymous=False, sessions=True):
    return {
        "defaultEntryAgent": "supervisor",
        "entryAgents": [{"id": "supervisor", "label": "Supervisor"}],
        "models": [{"id": "default", "label": "Default", "thinkingLevels": ["off", "low", "medium", "high"]}],
        "defaultModel": "default",
        "defaultThinking": "medium",
        "authorizationModes": ([{"id": "read-only", "label": "Read only"}]
                               if anonymous else [{"id": "controlled", "label": "Controlled"}]),
        "defaultAuthorizationMode": "read-only" if anonymous else "controlled",
        "agentCount": 1,
        "features": (["chat", "tools"] if anonymous else ["chat", "tools", "attachments", "artifacts"]),
        "allowedParentOrigins": [],
        "initialization": {
            "precedence": ["defaults"],
            "context": [],
            "preferences": {},
            "query": {"context": {}, "preferences": {}}
        },
        "context": {},
        "preferences": {},
        "user": ({"authenticated": False, "id": "anon-1", "tenantId": "public", "name": "Guest"}
                 if anonymous else {"authenticated": True, "id": "u-1", "tenantId": "t-1"}),
        "capabilities": {
            "chat": True, "tools": True, "approvals": True,
            "attachments": not anonymous, "artifacts": not anonymous,
            "sse": True, "sessions": sessions, "history": sessions
        },
        "sessions": [],
        "activeSessionId": None,
        "uploadMaxSize": 10485760
    }


def integration_script(mode, extra=""):
    return """
      window.SUPER_AGENT_CONFIG = { integration: {
        apiBase: window.location.origin + '/api/super-agent/v1',
        auth: { mode: '%s' %s },
        theme: { read: 'localStorage:theme', write: 'localStorage:theme', default: 'dark',
                 values: { dark: ['dark'], light: ['light'] } },
        context: [], headers: []
      } };
    """ % (mode, extra)


def json_route(route, body, status=200):
    route.fulfill(status=status, content_type="application/json", body=json.dumps(body))


def check(name, condition, detail=""):
    if condition:
        print("PASS " + name)
        return True
    print("FAIL " + name + (" " + detail if detail else ""))
    return False


def run(port):
    failures = []
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(headless=True)

        # Demo mode still renders without integration configuration.
        context = browser.new_context(viewport={"width": 1280, "height": 800})
        page = context.new_page()
        errors = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto("http://127.0.0.1:%d/chat.html?demo=1" % port, wait_until="networkidle")
        page.wait_for_timeout(400)
        failures.append(check("demo renders", not errors and page.locator("#composerInput").is_enabled(), repr(errors)))
        context.close()

        # Anonymous mode: no token, read-only, no sessions or attachments.
        context = browser.new_context(viewport={"width": 1280, "height": 800})
        page = context.new_page()
        page.add_init_script(integration_script("none"))
        page.route("**/api/super-agent/v1/bootstrap",
                   lambda route: json_route(route, bootstrap_payload(anonymous=True, sessions=False)))
        page.goto("http://127.0.0.1:%d/chat.html" % port, wait_until="networkidle")
        page.wait_for_timeout(400)
        failures.append(check("anonymous subtitle", "游客模式" in page.locator("#conversationSub").inner_text()))
        failures.append(check("anonymous hides history", page.locator("#newChatButton").is_hidden()))
        failures.append(check("anonymous disables upload", page.locator("#attachButton").is_disabled()))
        failures.append(check("anonymous can ask", page.locator("#composerInput").is_enabled()))
        context.close()

        # Token mode: custom header is applied to bootstrap.
        context = browser.new_context(viewport={"width": 1280, "height": 800})
        page = context.new_page()
        captured = {}
        page.add_init_script("localStorage.setItem('access_token', 'host-token');" +
                             integration_script("token", ", token: { read: 'localStorage:access_token', "
                                                "missingPolicy: 'fail', send: { in: 'header', name: 'ACCESS_TOKEN' } }"))
        def token_bootstrap(route):
            captured.update(route.request.headers)
            json_route(route, bootstrap_payload())
        page.route("**/api/super-agent/v1/bootstrap", token_bootstrap)
        page.goto("http://127.0.0.1:%d/chat.html" % port, wait_until="networkidle")
        page.wait_for_timeout(400)
        failures.append(check("token header", captured.get("access_token") == "host-token", str(captured)))
        failures.append(check("token can send", page.locator("#composerInput").is_enabled()))
        context.close()

        # Token wait: bootstrap is deferred until the host writes the token.
        context = browser.new_context(viewport={"width": 1280, "height": 800})
        page = context.new_page()
        calls = []
        page.add_init_script(integration_script("token", ", token: { read: 'localStorage:access_token', "
                                                "missingPolicy: 'wait', waitTimeout: '5s', pollInterval: '150ms', "
                                                "send: { in: 'header', name: 'ACCESS_TOKEN' } }"))
        def wait_bootstrap(route):
            calls.append(dict(route.request.headers))
            json_route(route, bootstrap_payload())
        page.route("**/api/super-agent/v1/bootstrap", wait_bootstrap)
        page.goto("http://127.0.0.1:%d/chat.html" % port, wait_until="networkidle")
        page.wait_for_timeout(400)
        failures.append(check("waiting defers bootstrap", len(calls) == 0, str(len(calls))))
        failures.append(check("waiting disables send", page.locator("#composerInput").is_disabled()))
        page.evaluate("localStorage.setItem('access_token', 'late-token')")
        page.wait_for_timeout(900)
        failures.append(check("waiting recovers", len(calls) == 1 and calls[0].get("access_token") == "late-token",
                              str(calls)))
        context.close()

        # 401 refresh: one refresh, one retried bootstrap, persisted token.
        context = browser.new_context(viewport={"width": 1280, "height": 800})
        page = context.new_page()
        counts = {"bootstrap": 0, "refresh": 0}
        page.add_init_script("localStorage.setItem('access_token', 'old-token');"
                             "localStorage.setItem('refresh_token', 'refresh-1');"
                             "localStorage.removeItem('super-agent:auth-lock');" +
                             integration_script("token", ", token: { read: 'localStorage:access_token', "
                                                "missingPolicy: 'fail', send: { in: 'header', name: 'Authorization', "
                                                "template: 'Bearer {value}' } }, refresh: { strategy: 'sdk', "
                                                "read: 'localStorage:refresh_token', endpoint: '/api/auth/refresh', "
                                                "send: { in: 'body', field: 'refresh_token' }, "
                                                "response: { token: 'data.access_token' }, "
                                                "write: { token: 'localStorage:access_token' } }"))
        def refresh_bootstrap(route):
            counts["bootstrap"] += 1
            if route.request.headers.get("authorization") == "Bearer new-token":
                json_route(route, bootstrap_payload())
            else:
                json_route(route, {"error": {"code": "AUTH_EXPIRED", "message": "expired"}}, 401)
        def refresh_route(route):
            counts["refresh"] += 1
            json_route(route, {"data": {"access_token": "new-token"}})
        page.route("**/api/super-agent/v1/bootstrap", refresh_bootstrap)
        page.route("**/api/auth/refresh", refresh_route)
        page.goto("http://127.0.0.1:%d/chat.html" % port, wait_until="networkidle")
        page.wait_for_timeout(900)
        failures.append(check("refresh retries once", counts["bootstrap"] == 2 and counts["refresh"] == 1, str(counts)))
        failures.append(check("refresh persists token",
                              page.evaluate("localStorage.getItem('access_token')") == "new-token"))
        failures.append(check("refresh re-enables send", page.locator("#composerInput").is_enabled()))
        context.close()

        browser.close()
    return failures


def main():
    handler = lambda *args, **kwargs: SimpleHTTPRequestHandler(*args, directory=str(ROOT), **kwargs)
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        failures = run(server.server_address[1])
    finally:
        server.shutdown()
        server.server_close()
    if not all(failures):
        raise SystemExit(1)


if __name__ == "__main__":
    main()