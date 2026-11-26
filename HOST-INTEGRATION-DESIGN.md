# Super Agent SDK 宿主接入（Host Integration）详细设计

> 文档状态：详细设计稿，待评审  
> 设计日期：2026-11-26  
> 关联文档：`DESIGN.md`  
> 配置版本：`integration.schema-version: 1`  
> 适用范围：Java/Spring Boot Starter、内置 Web Chat、iframe 嵌入；Python/Node 按同一协议对齐

---

## 1. 背景

### 1.1 问题

Super Agent SDK 的目标是让任意业务系统通过一份配置快速获得 Agent 能力。但宿主系统的数据布局各不相同：

- 主题的存储键、取值枚举和默认值各不相同；
- 用户昵称、头像、租户 ID 可能放在前端存储、状态管理、Cookie 或后端接口；
- Token 可能来自前端存储、HttpOnly Cookie、父窗口内存、URL fragment 或服务端会话；
- Token 传给后端的方式可能是标准 `Authorization`、自定义请求头、Cookie、query 或请求体字段；
- 有些系统根本没有登录（官网、文档站、数据大屏），只需要只读问答；
- 有些系统有 access token + refresh token，需要 401 刷新、单飞、轮换和跨标签同步。

SDK 不能假设宿主“应该”怎么存，而应该让宿主**声明**：

- 从哪里读（`read`）；
- 怎么带给 Agent 后端（`send`）；
- 用户修改后写回哪里（`write`）。

这就是本文的 **Host Integration Profile（宿主接入画像）**。

### 1.2 设计判断

1. **一个画像，三个方向**：`read`（宿主 → SDK）、`send`（SDK → 后端）、`write`（SDK → 宿主）。
2. **配置只描述位置，不描述值**：配置文件里永远不出现真实 token、密码、模型密钥。
3. **来源是封闭集合，不做通用表达式语言**：不使用 `eval`、不解析任意 JS，避免配置变成代码执行入口。
4. **无 Token 是一等场景**：不是异常分支，而是正式模式。
5. **服务端始终是身份权威**：前端 `user.id`、`X-User-Id` 只能用于展示或路由，不能用于鉴权。
6. **增量兼容**：embed token、bootstrap 模型列表等既有能力保留；旧 `initialization` 字段只作为迁移别名，最终统一到 `integration`。

---

## 2. 目标与非目标

### 2.1 目标

- 宿主通过一份 YAML/JSON 声明 token、用户、主题、模型偏好、业务上下文的来源和发送方式。
- 覆盖以下认证形态：
  - 无登录、纯只读问答；
  - 同源 HttpOnly Cookie + Spring Security；
  - 宿主 JWT + 自定义 Header；
  - 宿主 JWT + `Authorization: Bearer`；
  - HttpOnly access/refresh Cookie；
  - 跨域 iframe 一次性 embed token；
  - Vuex/Pinia 同上下文回调；
  - BFF 代理模式（浏览器只见 BFF，Agent 服务内网）。
- Token 缺失、过期、无效时都有明确 UI 状态和宿主事件。
- 支持 refresh token 的宿主托管和 SDK 托管两种策略。
- 主题支持 `light/dark/system`、多值映射、双向读写、跨标签同步。
- 用户信息支持展示字段和身份字段分离；身份始终由服务端解析。
- 服务端支持配置化 `ActorResolver`：`session / jwt / introspection / embed / none / custom`。
- 所有配置可校验、可诊断、可脱敏。

### 2.2 非目标

- 不实现通用模板引擎或脚本执行；`template` 只支持 `{value}`。
- 不读取 HttpOnly Cookie（浏览器不允许），也不尝试绕过。
- 不替宿主实现登录页、OAuth 跳转、短信验证码。
- 不把模型 provider 的 `base-url`、`api-key` 下发给浏览器。
- 不保证匿名模式下的强身份；匿名 ID 只用于数据隔离和限流。
- 不在 v1 支持任意跨域 `api:` 来源；默认只允许同源或显式白名单。
- 不承诺配置错误时“猜”出宿主意图；无法解析就按缺失处理并上报。

---

## 3. 术语

| 术语 | 含义 |
|---|---|
| Host Integration Profile | 宿主接入画像，`super-agent.integration` 的完整配置 |
| Binding | 一个字段的读写绑定：`read + send + write + default` |
| Provider | 读取来源，如 `localStorage`、`cookie`、`query`、`global` |
| Sink | 发送位置，如 `header`、`query`、`body`、`cookie` |
| Canonical Field | SDK 内部标准字段：`auth.token`、`user.name`、`theme`、`preferences.model` |
| Pre-auth Config | 调 bootstrap 之前就需要的配置：API base、token 来源、send 方式 |
| Post-auth Config | 登录后才能拿到的配置：模型列表、授权模式、能力开关 |
| Anonymous Mode | 无登录模式；服务端使用匿名 Actor 和只读策略 |
| Visitor | 匿名访问者；用签名 Cookie 或临时 ID 隔离会话 |
| Host-owned Refresh | 刷新由宿主完成，SDK 只发事件等待新 token |
| SDK-owned Refresh | SDK 按配置调用 refresh 接口并写回 token |
| Embed Mode | 跨域 iframe 使用一次性 token 换取内存访问令牌 |

---

## 4. 总体架构

### 4.1 数据流

```text
┌─────────────────────────────────────────────────────────────┐
│ 宿主应用（官网 / Vue / React / 大屏）                        │
│                                                             │
│  1. 注入 pre-auth 配置：                                      │
│     window.SUPER_AGENT_CONFIG / mount({ integration })       │
│     或 GET /api/super-agent/v1/client-config                 │
│                                                             │
│  2. 宿主数据：localStorage / Cookie / query / global /        │
│     postMessage / callback                                   │
└───────────────────────────┬─────────────────────────────────┘
                            │
                            ▼
┌─────────────────────────────────────────────────────────────┐
│ Super Agent Chat（iframe 或同上下文）                         │
│                                                             │
│  HostBindings.read()                                        │
│    ├─ AuthManager       token / refresh / 状态机             │
│    ├─ UserContext       展示字段                             │
│    ├─ ThemeManager      主题双向映射                         │
│    ├─ PreferenceManager 模型 / 思考等级 / 授权模式           │
│    └─ ContextResolver   项目 / 业务上下文                    │
│                                                             │
│  HostBindings.send()                                        │
│    └─ ApiClient         统一注入 header / query / body       │
└───────────────────────────┬─────────────────────────────────┘
                            │ HTTP / SSE
                            ▼
┌─────────────────────────────────────────────────────────────┐
│ Agent 后端（Spring Boot / Python / Node）                     │
│                                                             │
│  ConfigurableActorResolver                                  │
│    ├─ session         Spring Security / Servlet Session      │
│    ├─ jwt             JWKS 验签 + claims 映射                │
│    ├─ introspection   调宿主 introspection                   │
│    ├─ embed           现有 saa_ 一次性令牌                   │
│    ├─ none            匿名 Actor                             │
│    └─ custom          宿主自定义 Bean                        │
│                                                             │
│  ObjectAccessPolicy → SessionStore / BinaryStore / Runtime   │
└─────────────────────────────────────────────────────────────┘
```

### 4.2 Pre-auth 与 Post-auth

这是本设计必须明确的启动顺序：

```text
页面加载
  → 读取 pre-auth 配置（API base、auth.mode、token.read、send、theme）
  → 解析 token / 进入匿名模式 / 进入等待登录
  → GET /bootstrap（带 token 或 Cookie）
  → 应用 post-auth 配置（模型列表、授权模式、能力开关、用户展示兜底）
  → 进入可用状态
```

**规则：**

- `auth.token.read`、`send`、`api-base`、`theme.read` 必须能在 bootstrap 之前解析，否则会出现“没 token 就调不了 bootstrap，调不了 bootstrap 就不知道 token 在哪”的死锁。
- 因此这些配置只能来自：构建期注入、宿主 `mount` 参数、`window.SUPER_AGENT_CONFIG`、公开的 `client-config` 接口。
- 模型列表、授权模式、能力开关等 post-auth 信息由 `/bootstrap` 返回。
- Token 在 HttpOnly Cookie 中时没有死锁：浏览器自动带 Cookie，bootstrap 直接鉴权。

---

## 5. 配置模型

### 5.1 顶层结构

```yaml
super-agent:
  integration:
    schema-version: 1
    enabled: true

    client:        # 可安全下发到浏览器
      api-base: /api/super-agent/v1
      request: {}
      auth: {}
      user: {}
      theme: {}
      preferences: {}
      context: []
      headers: []

    server:        # 仅服务端可见，永不序列化到浏览器
      auth: {}
      anonymous: {}
      client-config: {}
```

`client` 与 `server` 的边界：

| 配置段 | 浏览器可见 | 说明 |
|---|---|---|
| `integration.client.*` | 是 | 只包含“位置”和非敏感默认值 |
| `integration.server.*` | 否 | 验签配置、JWKS、匿名策略、限流、密钥 |
| `super-agent.models.*.api-key` | 否 | 模型密钥永远不下发 |
| `super-agent.integration.client.auth.token.read` | 是 | 是位置，不是 token 值 |

### 5.2 通用 Binding

每个字段统一用以下结构表达：

```yaml
<field>:
  read: <source-uri>          # 从宿主读取
  send:                       # 发给 Agent 后端
    in: header                # header | query | body | cookie | none
    name: ACCESS_TOKEN        # header/query 名称
    field: token              # body 字段名
    template: "{value}"       # 只支持 {value}
    scope: all                # all | bootstrap | runs | sessions | attachments | events
    when: present             # present | always | authenticated
    encode: true
  write: <source-uri>         # 可选，写回宿主
  default: <any>              # 可选，默认值
  required: false             # 可选，缺失是否阻断
  secret: true                # 可选，日志/事件脱敏
```

简写形式（与 URI 形式等价）：

```yaml
<field>:
  source-type: localStorage   # localStorage | sessionStorage | cookie | query | hash
                              # global | meta | const | api | parent | callback | none
  key: access_token
  path: data.access_token     # 可选，JSON 路径
  format: raw                 # raw | json | csv | number | boolean | auto
```

简写会被归一化为 URI：

| 简写 | 归一化结果 |
|---|---|
| `source-type: localStorage, key: access_token` | `localStorage:access_token` |
| `source-type: localStorage, key: user_info, path: nick_name, format: json` | `localStorage:user_info#nick_name` |
| `source-type: cookie, key: XSRF-TOKEN` | `cookie:XSRF-TOKEN` |
| `source-type: query, key: project_id` | `query:project_id` |
| `source-type: global, key: __APP__.user.id` | `global:__APP__.user.id` |
| `source-type: const, key: dark` | `const:dark` |

### 5.3 Source URI 语法

```text
<provider>:<locator>[#<json-path>]
```

规则：

- `provider` 必须是封闭集合中的值；
- `locator` 对 `localStorage/sessionStorage/cookie/query/hash/meta` 是名称，对 `global` 是对象路径，对 `api` 是 URL，对 `const` 是常量；
- `#` 之后的 `json-path` 只支持点号路径和数字下标，例如 `data.user.name`、`items.0.id`；
- 路径段禁止 `__proto__`、`prototype`、`constructor`；
- 整个 URI 最大 2048 字符；
- 空字符串、`null`、`undefined` 视为缺失。

### 5.4 Provider 表

| Provider | 读取位置 | 是否异步 | 说明 |
|---|---|---|---|
| `localStorage` | `localStorage.getItem(key)` | 否 | 可配合 JSON 路径 |
| `sessionStorage` | `sessionStorage.getItem(key)` | 否 | 标签页级 |
| `cookie` | `document.cookie` | 否 | **读不到 HttpOnly** |
| `query` | `URLSearchParams` | 否 | 不建议放 token |
| `hash` | fragment | 否 | 适合一次性 token |
| `global` | `window` 对象路径 | 否 | 宿主可写 `window.__APP__` |
| `meta` | `<meta name=... content=...>` | 否 | 适合服务端渲染注入 |
| `const` | 配置常量 | 否 | 构建期值 |
| `api` | `GET url` 后取 JSON 路径 | 是 | 默认只允许同源；有超时和缓存 |
| `parent` | 父窗口 postMessage | 是 | iframe 场景，等待宿主推送 |
| `callback` | 宿主注册的 JS 回调 | 是 | 仅同上下文；iframe 不可用 |
| `none` | 永远缺失 | 否 | 显式声明不读取 |

补充约束：

- `cookie` Provider 只能读非 HttpOnly Cookie；HttpOnly 场景请用 `read: none` + `send.in: cookie`。
- `api` Provider 默认只允许同源相对路径；跨域必须进入 `allow-origins` 白名单，防止 SSRF/开放重定向。
- `parent` 和 `callback` 只能在宿主可控的上下文中使用；iframe 跨域时 `callback` 不可用。
- `const` 不允许放敏感值；它会被打包进前端资源。

### 5.5 Sink 表

| `send.in` | 行为 | 必填字段 |
|---|---|---|
| `header` | 写入请求头 | `name` |
| `query` | 追加到 URL query | `name` |
| `body` | 写入 JSON body 的顶层字段 | `field` |
| `cookie` | 不操作；浏览器自动发送同源 Cookie | 无 |
| `none` | 不发送 | 无 |

规则：

- `header` 名称必须符合 RFC 7230 token 规则；值中的 `\r`、`\n` 必须拒绝。
- 禁止覆盖保留头：`Host`、`Content-Length`、`Connection`、`Transfer-Encoding`、`Cookie`、`Set-Cookie`。
- `Authorization` 可以配置，但会在诊断中标记为敏感。
- `scope` 控制生效范围；默认 `all`。
- `when: present` 时值为空则跳过；`always` 时即使为空也发送；`authenticated` 仅在 token 有效时发送。
- `template` 只替换 `{value}`，例如 `"Bearer {value}"`；不解析其他占位符。

### 5.6 值映射与类型

```yaml
format: raw        # 原样字符串
format: json       # JSON.parse 后按 path 取值；解析失败视为缺失
format: csv        # 逗号分隔，去空格，返回数组
format: number     # Number(value)，NaN 视为缺失
format: boolean    # "true"/"1"/"yes" → true
format: auto       # 有 path 时按 json，否则 raw（默认）
```

主题等需要值映射的字段使用 `values` / `write-values`：

```yaml
values:
  dark: [dark, night, "1", "true"]
  light: [light, day, "0", "false"]
write-values:
  dark: dark
  light: light
```

### 5.7 校验规则

服务端启动时对 `integration.server` 和 `integration.client` 做完整校验；浏览器端对下发的 `client` 做二次校验。

必须失败的情况：

- 未知 provider；
- 非法 URI（长度超限、非法字符）；
- `header` sink 缺少 `name`；
- `body` sink 缺少 `field`；
- 覆盖保留头；
- JSON 路径包含危险段；
- `template` 包含 `{value}` 之外的占位符；
- `api` provider 使用跨域但不在白名单；
- `refresh.strategy: sdk` 但缺少 `endpoint`；
- `refresh.endpoint` 不是同源相对路径且不在白名单；
- `auth.mode: embed` 但未启用 `api.web`；
- 生产环境 `verify.type: none` 且未显式允许不安全模式。

浏览器端校验失败时：

- 该字段按缺失处理；
- 发送 `super-agent:config-invalid` 事件；
- 页面不崩溃，但禁用依赖该字段的功能。

### 5.8 优先级与合并

**配置定义优先级**（后者覆盖前者）：

```text
内置默认
→ 服务端 integration.client（通过 client-config / bootstrap 下发）
→ 宿主 window.SUPER_AGENT_CONFIG.integration
→ 宿主 mount / embed init 传入的 integration
```

**字段取值优先级**：

```text
运行时显式覆盖（宿主推送 / 用户操作）
→ read 绑定
→ default
→ bootstrap 兜底（仅 post-auth 字段）
→ 内置默认
```

合并规则：

- 对象深合并；
- 数组整体替换；
- `null` 表示显式清空；
- 未知字段在服务端报错，在浏览器端告警并忽略。

### 5.9 下发边界与脱敏

- `client` 段允许下发；`server` 段使用 `@JsonIgnore` 或单独的 DTO，永不进入 bootstrap/client-config。
- Token 值、refresh token、模型 api-key 永不进入配置响应。
- 诊断接口返回的 profile 必须经过 `AuditRedactor`：`secret: true` 的字段只显示 `<configured>` 或 `<missing>`。
- 前端错误信息使用现有 `redactSecrets`，任何解析出的 token 都加入敏感列表。

---

## 6. 认证接入

### 6.1 模式总览

```yaml
client:
  auth:
    mode: none | session | token | embed | custom
```

| 模式 | 典型场景 | Token 在哪 | 谁刷新 | 服务端 verify |
|---|---|---|---|---|
| `none` | 官网、文档站、数据展示 | 无 | 无 | `none` 或匿名 |
| `session` | Vue + Spring Boot 同源 | HttpOnly Cookie | 宿主/容器 | `session` |
| `token` | 宿主已有 JWT / 自建 token | localStorage / 内存 / 自定义头 | host 或 sdk | `jwt` / `introspection` |
| `embed` | 跨域 iframe | URL fragment → 内存 | 宿主重新签发 | `embed` |
| `custom` | 特殊网关 / BFF | 自定义 | 宿主 | `custom` |

### 6.2 `mode: none`：无登录、只读、匿名

这是官网、文档站、数据大屏的主场景。

```yaml
client:
  auth:
    mode: none
server:
  auth:
    verify:
      type: none
      allow-insecure: true   # production 明确允许匿名；否则启动失败
  anonymous:
    enabled: true
    tenant: public
    user: anonymous
    visitor-cookie: SA_VISITOR
    visitor-cookie-ttl: 30d
    allow-sessions: false
    allow-attachments: false
    allow-artifacts: false
    authorization-mode: read-only
    rate-limit: 20/m
```

行为：

- 不读取、不发送任何 token；
- 服务端返回匿名 Actor：`tenantId=public`，`userId=anon:<visitorId>`，`roles=[public]`；
- `bootstrap.user` 返回 `{ authenticated: false, id: "anon-...", tenantId: "public", name: "游客" }`；
- 能力开关：
  - `sessions=false`：不持久化历史；Run 不绑定 sessionId，UI 隐藏历史侧栏；
  - `attachments=false`：隐藏上传，服务端拒绝上传；
  - `artifacts=false`：隐藏产物下载；
  - `tools` 仅保留只读工具；写工具不注册；
  - `authorizationMode` 强制 `read-only`，即使前端篡改也会被服务端拒绝；
- 速率限制按 visitor/IP 生效；
- 不显示登录/退出入口，显示“游客模式”标识。

Visitor 隔离：

- 优先使用服务端签名的 HttpOnly Cookie：`v1.<随机>.<HMAC>`；
- Cookie 不可用时，允许前端生成 `sessionStorage` ID，并标记 `untrusted=true`；
- 匿名 ID 只用于会话隔离和限流，**不用于授权**；
- 跨域 iframe 中第三方 Cookie 可能被拦截，此时匿名会话只在当前 iframe 生命周期有效，不承诺跨刷新持久化。

是否允许匿名会话：

| 配置 | 行为 |
|---|---|
| `allow-sessions: false` | 每次对话临时 Run，不落历史；适合官网问答 |
| `allow-sessions: true` | 创建 visitor 级 Session；同一 visitor 可看历史；跨 visitor 严格隔离 |
| `allow-attachments: true` | 需要同时开启 sessions；附件绑定 visitor/session，设置配额和保留期 |

### 6.3 `mode: session`：HttpOnly Cookie

适合同源 Vue + Spring Boot，或 BFF 模式。

```yaml
client:
  auth:
    mode: session
    token:
      read: none
      send:
        in: cookie
  request:
    credentials: include
    csrf:
      enabled: true
      cookie: XSRF-TOKEN
      header: X-XSRF-TOKEN
server:
  auth:
    verify:
      type: session
```

行为：

- 前端不读 token，也读不到；
- `fetch` 带 `credentials: include`；
- 有 CSRF 配置时，从 Cookie 读 `XSRF-TOKEN`，写到 `X-XSRF-TOKEN` 头；
- 没有 CSRF Cookie 时，继续发送 `X-Super-Agent-Request: 1` 兼容现有过滤器；
- 服务端通过 `SecurityContextHolder` 或 `request.getUserPrincipal()` 解析 Actor；
- 未登录且 `anonymous.enabled=true` 时降级为匿名；否则返回 401。

注意：

- Spring Security 的默认 `XSRF-TOKEN` 是 Cookie，不是 HttpOnly；SDK 需要能读到它，这是设计允许的。
- 如果宿主使用自定义 CSRF 头名，通过 `request.csrf` 配置。
- 同源 iframe 可以直接复用该 Cookie；跨站 iframe 不要依赖第三方 Cookie，改用 `embed`。

### 6.4 `mode: token`：宿主 Token

这是最常见的“宿主已有登录系统”的场景。

```yaml
client:
  auth:
    mode: token
    token:
      read: localStorage:access_token
      required: true
      missing-policy: wait
      wait-timeout: 30s
      poll-interval: 2s
      persistence: host
      send:
        in: header
        name: ACCESS_TOKEN
        template: "{value}"
        scope: all
    expires-at:
      read: localStorage:token_expires_at
      format: epoch-ms
    on-unauthorized: refresh
server:
  auth:
    token:
      in: header
      name: ACCESS_TOKEN
    verify:
      type: jwt
      jwk-set-uri: https://id.example.com/.well-known/jwks.json
      issuer: https://id.example.com
      audience: super-agent
      algorithms: [RS256]
      clock-skew: 30s
    claims:
      user-id: sub
      tenant-id: tenant_id
      roles: roles
```

行为：

- SDK 从配置位置读取 token，按 `send` 注入每个请求；
- 服务端按配置从同一个位置读取 token 并验签；
- `persistence`：
  - `host`：token 由宿主管理，SDK 不写回；
  - `memory`：SDK 刷新后只放内存；
  - `localStorage` / `sessionStorage`：SDK 刷新后写回（不推荐，XSS 可见）；
  - `cookie`：token 在 Cookie 中，SDK 不读取值；
- `expires-at` 可用 epoch 毫秒、epoch 秒或 ISO 时间，提前 `refresh-before`（默认 60 秒）触发刷新；
- 没有 `expires-at` 时，依赖 401 触发刷新。

### 6.5 `mode: embed`：跨域 iframe

保留现有一次性令牌流程，并纳入 integration 配置。

```yaml
client:
  auth:
    mode: embed
    embed:
      token-fragment: token
      exchange-path: /embed-sessions/exchange
      access-token-header: Authorization
      access-token-template: "Bearer {value}"
server:
  auth:
    verify:
      type: embed
```

行为：

- 宿主后端调用 `POST /embed-sessions` 拿一次性 token；
- 宿主把 token 放 URL fragment：`chat.html#token=...`；
- Chat 启动时读取并清除 fragment；
- 调用 `exchange-path` 换取 `saa_` 访问令牌；
- 访问令牌只放内存，后续请求按配置发送；
- 不配置 refresh；令牌过期后由宿主重新签发 embed token；
- `verify.type: embed` 时服务端只接受 `saa_` 令牌，不接受宿主自定义 token。

### 6.6 `mode: custom`

用于 BFF、特殊网关或无法用上述模式描述的系统：

```yaml
client:
  auth:
    mode: custom
server:
  auth:
    verify:
      type: custom
      bean: myActorResolver
```

- 服务端使用宿主实现的 `ActorResolver` Bean；
- 客户端由宿主通过 `callback` 或 `parent` 推送 token；
- SDK 只负责注入 `send` 配置，不解释 token 语义。

### 6.7 Token 缺失策略

```yaml
auth:
  token:
    required: true
    missing-policy: wait | anonymous | fail
    wait-timeout: 30s
    poll-interval: 2s
```

| 策略 | 行为 | 适用 |
|---|---|---|
| `wait` | 显示“等待登录”，监听 storage/parent，定时重试；超时后发 `auth-missing` | 宿主异步初始化 token |
| `anonymous` | 满足匿名条件时降级；否则失败 | 可选登录的官网 |
| `fail` | 立即进入认证失败状态 | 强制登录的后台 |

`mode: none` 时忽略该配置。

等待期间：

- 禁用发送；
- 不清空已有会话 UI；
- 监听 `storage` 事件、`BroadcastChannel`、`super-agent:auth-update`；
- 超时后显示“未检测到登录状态”，并提供宿主事件让页面跳登录。

### 6.8 401 / 403 / 过期

```yaml
auth:
  on-unauthorized: refresh | reauth | fail
```

处理规则：

| 状态 | 行为 |
|---|---|
| 401 + 有 refresh + 未重试 | 触发刷新，成功后重放原请求一次 |
| 401 + 无 refresh | 发 `auth-expired`，进入等待或失败状态 |
| 401 + 刷新失败 | 发 `auth-failed`，不循环 |
| 403 | **不刷新**；发 `forbidden`，提示无权限 |
| 网络错误 | 不刷新；按普通网络错误重试 |
| 刷新接口本身 401 | 刷新失败，禁止递归刷新 |

禁止行为：

- 对 `/embed-sessions/exchange` 和 refresh 接口本身做 401 刷新；
- 短时间内重复刷新；
- 把 403 当过期处理；
- 刷新失败后无限重试。

### 6.9 Refresh Token 设计

```yaml
auth:
  refresh:
    strategy: none | host | sdk
    read: localStorage:refresh_token
    endpoint: /api/auth/refresh
    method: POST
    timeout: 10s
    wait-timeout: 30s
    retry: 1
    refresh-before: 60s
    send:
      in: body
      field: refresh_token
    headers:
      X-Requested-With: XMLHttpRequest
    response:
      token: data.access_token
      refresh-token: data.refresh_token
      expires-in: data.expires_in
    write:
      token: localStorage:access_token
      refresh-token: localStorage:refresh_token
    on-failure: reauth | fail | anonymous
```

#### `strategy: host`（推荐）

- SDK 只检测 401/过期；
- 发 `super-agent:auth-expired` 给宿主，payload 包含 `reason`、`retryable`；
- 宿主刷新后通过以下任一方式推新 token：
  - 写回原 storage key（SDK 监听 `storage` 事件）；
  - `postMessage({ type: "super-agent:auth-update", payload: { token, expiresAt } })`；
  - 刷新 HttpOnly Cookie 后，SDK 直接重试（不需要读到 token）；
- 等待超过 `wait-timeout` 后进入失败状态。

优点：不侵入宿主登录模块，尤其适合 refresh token 在 HttpOnly Cookie 中的场景。

#### `strategy: sdk`

- SDK 调用 `endpoint` 刷新；
- 必须同源相对路径，或进入 `allow-origins` 白名单；
- 支持 refresh token 在 body/header/query/cookie；
- 支持从响应中读取新 token、refresh token、过期时间；
- 支持写回 `write` 配置；
- 响应只设置 HttpOnly Cookie 时，`response.token: none`，SDK 只重试，不读取值；
- 单飞、排队、重放、轮换、跨标签锁见 6.10。

#### `strategy: none`

- 不刷新；
- 401 直接发 `auth-expired`；
- 适合短会话或宿主自行处理跳转。

### 6.10 并发、单飞与跨标签

**单飞（single-flight）**：

```text
请求 A 401 → 进入 REFRESHING → 发起 refresh
请求 B 401 → 发现 REFRESHING → 等待同一个 Promise
refresh 成功 → 更新 token → 重放 A、B 各一次
refresh 失败 → 所有等待者收到同一个错误
```

**请求排队**：

- token 状态为 `REFRESHING` 或 `WAITING` 时，新请求进入队列；
- 刷新成功后统一放行；
- 刷新失败后全部失败，避免雪崩。

**跨标签**：

- 优先 `BroadcastChannel("super-agent:auth")`；
- 消息只广播 `{ type: "refreshed", expiresAt }`，不广播 refresh token；
- 其他标签收到后重新读取 storage 或直接重试；
- 不支持 `BroadcastChannel` 时用 `storage` 事件；
- 用 localStorage 锁 `super-agent:auth-lock`（`{ owner, expiresAt }`）防止多标签同时刷新；
- 锁超时自动释放，避免死锁。

**刷新 token 轮换**：

- 响应返回新的 refresh token 时必须写回；
- 响应未返回时保留旧值；
- 写回失败不阻断本次请求，但记录告警。

### 6.11 认证状态机

```text
                  ┌─────────────┐
                  │   MISSING   │
                  └──────┬──────┘
                         │ host push / poll 成功
                         ▼
┌──────────┐  401/过期  ┌─────────────┐  成功  ┌─────────┐
│ ANONYMOUS│◄───────────│   EXPIRED   │───────►│  VALID  │
└──────────┘  降级       └──────┬──────┘        └────┬────┘
                               │ 失败                │ 401
                               ▼                     │
                        ┌─────────────┐              │
                        │   FAILED    │◄─────────────┘
                        └──────┬──────┘
                               │ host 重新登录
                               ▼
                        ┌─────────────┐
                        │   VALID     │
                        └─────────────┘
```

状态含义：

| 状态 | UI | 可发送 | 事件 |
|---|---|---|---|
| `MISSING` | 等待登录 | 否 | `auth-missing` |
| `VALID` | 正常 | 是 | — |
| `EXPIRED` | 登录已过期 / 刷新中 | 暂停 | `auth-expired` |
| `FAILED` | 认证失败，请重新登录 | 否 | `auth-failed` |
| `ANONYMOUS` | 游客模式 | 只读 | `anonymous` |

### 6.12 认证安全边界

- 前端解析出的用户 ID/租户 ID 只用于展示；服务端必须从 token/session 重新解析。
- `Authorization`、`ACCESS_TOKEN` 等敏感值不进入日志、错误信息、事件 payload。
- Token 不放在 query；必须放 query 时，诊断中标记高风险。
- localStorage 中的 token 对 XSS 可见；高安全场景优先 HttpOnly Cookie 或 BFF。
- refresh endpoint 默认只允许同源；跨域必须显式白名单，防止 token 被发到攻击者域名。
- 网关必须剥离客户端伪造的 `X-User-Id`、`X-Tenant-Id`、`X-Roles`，只信任网关注入。

---

## 7. 用户信息接入

### 7.1 身份与展示分离

| 类别 | 字段 | 来源 | 是否参与鉴权 |
|---|---|---|---|
| 身份 | `userId`、`tenantId`、`roles` | 服务端 token/session | 是 |
| 展示 | `name`、`avatar`、`email` | 宿主绑定或 bootstrap | 否 |

规则：

- `user.id`、`user.tenant-id`、`user.roles` 的宿主绑定只能用于展示和调试；
- 服务端不得使用这些值做授权；
- 如果宿主值与服务端值不一致，以服务端为准，并在诊断中记录差异；
- `roles` 只用于 UI 显隐，服务端权限以 token claims 为准。

### 7.2 配置

```yaml
client:
  user:
    display-source: host        # host | server
    id:
      read: localStorage:user_info#id
    name:
      read: localStorage:user_info#nick_name
    avatar:
      read: localStorage:user_info#avatar
    tenant-id:
      read: localStorage:user_info#tenant_id
    roles:
      read: localStorage:user_info#roles
      format: csv
    refresh-on-auth-change: true
```

`display-source`：

- `host`：优先用宿主绑定；缺失时用 bootstrap；
- `server`：优先用 bootstrap；宿主绑定仅作为离线兜底。

### 7.3 异步来源

```yaml
user:
  name:
    read: api:/api/me#data.nick_name
    refresh-on-auth-change: true
```

规则：

- `api` provider 必须有超时（默认 5 秒）和缓存（默认 60 秒）；
- 失败不阻断聊天，使用 bootstrap 或默认值；
- 不允许多个 `api` provider 串行阻塞启动；
- 响应缓存按 `tenantId/userId` 分区，避免串号。

### 7.4 展示安全

- `avatar` 只允许 `https:`、`data:image/`、`blob:`，禁止 `javascript:`；
- 名称渲染必须走 `textContent` 或转义；
- 邮箱、手机号默认不在 UI 展示，除非宿主显式开启；
- 用户信息不写入 localStorage（除非宿主自己管理），SDK 只读。

---

## 8. 主题接入

### 8.1 配置

```yaml
client:
  theme:
    read: localStorage:theme
    write: localStorage:theme
    default: dark
    mode: light-dark          # light-dark | system
    values:
      dark: [dark, night, "1", "true"]
      light: [light, day, "0", "false"]
      system: [system, auto]
    write-values:
      dark: dark
      light: light
      system: system
    listen: true
    persist: true
```

### 8.2 读取优先级

```text
用户本次手动切换（内存）
→ 宿主 read 值（映射后）
→ system（mode=system 且宿主值为 system/auto）
→ default
→ 内置 dark
```

- 未知宿主值：使用 `default`，不覆盖宿主原值；
- 空值：按缺失处理；
- `read` 未配置：SDK 使用自己的 `super-agent.preferences.theme`，保持现有行为。

### 8.3 写回

- 只在用户**主动切换**时写回，避免与宿主同步时产生回环；
- 写入值通过 `write-values` 映射回宿主格式；
- 写回失败不影响当前 UI，记录告警；
- `persist: false` 时只在内存生效，不写 localStorage。

### 8.4 同步与防闪烁

- 监听 `storage` 事件；同源跨标签会触发；
- 优先 `BroadcastChannel("super-agent:theme")`；
- 父窗口可通过 `super-agent:theme` 消息推送；
- iframe 首屏前宿主应先设置 `data-theme`，或 SDK 在 HTML 解析早期读取 localStorage；
- `data-theme` 设置在 `<html>`，同时维护 `color-scheme`；
- 严格 CSP 下，内联主题脚本需要哈希白名单，不能由 Nginx 动态改写。

### 8.5 `mode: system`

- 宿主值为 `system/auto` 时，使用 `matchMedia("(prefers-color-scheme: dark)")`；
- 系统主题变化时自动切换，除非用户已手动选择；
- 用户手动选择后，写回宿主具体值（`dark/light`），不再跟随系统；
- 提供“恢复跟随系统”操作时，写回 `system`。

---

## 9. 业务上下文与运行偏好

### 9.1 上下文

```yaml
client:
  context:
    - id: projectId
      label: 项目
      type: string
      payload-key: project_id
      read: query:project_id
      default: P100
      required: true
      pattern: "^[A-Za-z0-9_-]{1,64}$"
      send: run-context        # run-context | header | query
      sensitive: false
    - id: workspace
      label: 工作空间
      payload-key: workspace_id
      read: localStorage:host.workspace
      default: ws-default
      required: false
      send: run-context
```

规则：

- `send: run-context`：进入 Run 请求体的 `context` 字段（现有行为）；
- `send: header` / `query`：额外注入请求头或 query，适合网关路由；
- `payload-key` 支持点号路径，如 `project.id`；
- 客户端做第一层校验（required/pattern/enum），服务端必须再做一次；
- 上下文只用于业务路由和提示，不用于身份授权；
- 项目 ACL 必须在宿主业务层或 `ObjectAccessPolicy` 中校验，不能只相信 `projectId`。

### 9.2 运行偏好

模型、思考等级、授权模式也属于“宿主可能已有偏好”的字段：

```yaml
client:
  preferences:
    model:
      read: localStorage:agent_model
      write: localStorage:agent_model
      default: default
    thinking:
      read: localStorage:agent_thinking
      write: localStorage:agent_thinking
      default: medium
    authorization:
      read: localStorage:agent_authorization
      write: localStorage:agent_authorization
      default: controlled
```

规则：

- 可选值仍由 `/bootstrap` 下发；宿主绑定只提供“默认选择”；
- 宿主值不在服务端允许列表时，回退到服务端默认；
- `allow-request-override=false` 时，服务端忽略客户端选择；
- 用户切换后写回宿主 key，下次打开保持；
- 运行中锁定设置，修改只影响下一个 Run。

### 9.3 上下文与文件存储分区

当启用文件存储时，会话目录必须使用**服务端解析**的 `tenantId/userId/projectId`，不能直接使用前端传值：

```text
${root}/tenants/{tenantId}/users/{userId}/projects/{projectId}/sessions/{sessionId}/
```

- `projectId` 必须来自服务端校验后的业务上下文；
- 前端 `context.projectId` 只作为请求提示；
- 会话恢复时校验 project 一致性，跨 project 直接拒绝；
- 文件路径做白名单和 `normalize().startsWith(root)` 校验。

---

## 10. 通用请求头 / Query / Body

### 10.1 配置

```yaml
client:
  headers:
    - name: X-Tenant-Id
      read: localStorage:user_info#tenant_id
      when: present
      scope: all
      sensitive: false
    - name: X-Trace-Id
      read: global:__TRACE_ID__
      when: present
      scope: all
    - name: X-Client-Version
      read: const:web-1.0.0
      when: always
      scope: all
```

简写：

```yaml
client:
  headers:
    X-Tenant-Id: localStorage:user_info#tenant_id
    X-Trace-Id: global:__TRACE_ID__
```

### 10.2 规则

- 所有 `headers` 默认作用于全部 API 请求；
- `scope` 可限定 `bootstrap`、`runs`、`sessions`、`attachments`、`events`；
- 同名 header 后定义覆盖先定义；
- 保留头不可覆盖；
- header 值必须是字符串；数组/对象先 `JSON.stringify`；
- 值含 CRLF 直接拒绝该请求并上报配置错误；
- `sensitive: true` 的 header 在诊断和日志中显示为 `<redacted>`。

### 10.3 CSRF

```yaml
client:
  request:
    credentials: include
    csrf:
      enabled: true
      cookie: XSRF-TOKEN
      header: X-XSRF-TOKEN
      same-origin-only: true
```

- Cookie 认证 + 修改请求时需要 CSRF；
- 优先使用 Spring Security 标准 `XSRF-TOKEN` / `X-XSRF-TOKEN`；
- 没有 CSRF Cookie 时保留 `X-Super-Agent-Request: 1` 作为同源兼容；
- Bearer token 模式不受 CSRF 影响，但仍校验 Origin；
- 跨域 embed 使用 Bearer，不依赖 Cookie。

### 10.4 CORS

- `api.cors.allowed-origins` 必须是精确 Origin；
- `allow-credentials=true` 时禁止 `*`；
- 自定义 header 名（如 `ACCESS_TOKEN`）必须加入 `allowed-headers`；
- 预检请求不携带凭证；
- 跨域嵌入优先走 embed，不要强行开启第三方 Cookie。

---

## 11. 服务端设计

### 11.1 ActorResolver 选择

```text
宿主自定义 ActorResolver Bean
→ integration.server.auth.verify.type 对应的内置 Resolver
→ HeaderActorResolver（仅本地演示）
```

内置实现：

| `verify.type` | 实现 | 说明 |
|---|---|---|
| `none` | `AnonymousActorResolver` | 只允许匿名；生产需显式开关 |
| `session` | `SessionActorResolver` | 读取 SecurityContext / Principal |
| `jwt` | `JwtActorResolver` | JWKS 验签 + claims 映射 |
| `introspection` | `IntrospectionActorResolver` | 调宿主 introspection 接口 |
| `embed` | `EmbedActorResolver` | 复用 `EmbedSessionService.authenticate` |
| `custom` | 宿主 Bean | 完全自定义 |

### 11.2 服务端配置

```yaml
server:
  auth:
    token:
      in: header | query | cookie
      name: ACCESS_TOKEN
      prefix: ""
    verify:
      type: jwt
      jwk-set-uri: https://id.example.com/.well-known/jwks.json
      issuer: https://id.example.com
      audience: super-agent
      algorithms: [RS256]
      clock-skew: 30s
      jwks-cache-ttl: 10m
    claims:
      user-id: sub
      tenant-id: tenant_id
      roles: roles
      name: name
    anonymous:
      enabled: true
      tenant: public
      user: anonymous
      visitor-cookie: SA_VISITOR
      visitor-cookie-ttl: 30d
      allow-sessions: false
      allow-attachments: false
      allow-artifacts: false
      authorization-mode: read-only
      rate-limit: 20/m
    client-config:
      enabled: true
      path: /client-config
      allow-origins: [https://app.example.com]
```

### 11.3 JWT 校验

- 只接受配置的算法；
- 校验 `exp`、`nbf`、`iss`、`aud`；
- 允许 30 秒时钟偏移；
- JWKS 按 `jwks-cache-ttl` 缓存，按 `kid` 选择公钥；
- 不缓存原始 token；
- 验签失败统一返回 401，不透露具体原因；
- claims 缺失时拒绝，不回退到 header。

### 11.4 Introspection

- POST token 到宿主 introspection endpoint；
- 使用服务端凭证（Basic / 自定义 header），凭证来自密钥中心；
- 校验 `active=true`；
- 结果按 `min(exp, ttl)` 缓存；
- 超时失败按 401 处理（fail closed）；
- 不把 introspection 凭证写进日志。

### 11.5 Session

- 读取 `SecurityContextHolder` 或 `request.getUserPrincipal()`；
- 未认证且匿名开启时返回匿名 Actor；
- 认证信息完全由 Spring Security 管理，SDK 不读 Cookie 值；
- 需要宿主把角色映射为 SDK 的 `roles`，例如 `super-agent:admin`、`super-agent:approver`。

### 11.6 Embed

- 复用 `EmbedSessionService.authenticate`；
- 只接受 `saa_` 前缀；
- 忽略宿主自定义 token，避免双认证歧义；
- 入口 Agent、context、session 绑定继续由 embed credential 强制校验。

### 11.7 匿名 Actor 与 Visitor

- `tenantId=public`，`userId=anon:<visitorId>`，`roles=[public]`；
- `visitorId` 来自签名 Cookie 或前端临时 ID；
- `DefaultObjectAccessPolicy` 的同租户 + owner 规则天然隔离匿名会话；
- 匿名模式强制 `read-only`；
- 写操作、附件、产物按配置关闭；
- 按 visitor/IP 限流，防止刷模型。

### 11.8 错误语义

| 场景 | HTTP | code |
|---|---|---|
| 缺少 token | 401 | `AUTH_MISSING` |
| token 过期/无效 | 401 | `AUTH_EXPIRED` / `AUTH_FAILED` |
| 匿名被禁用 | 401 | `ANONYMOUS_DISABLED` |
| 无权限 | 403 | `TENANT_FORBIDDEN` |
| 配置错误 | 500 | `CONFIG_INVALID_BINDING` |
| client-config 来源不允许 | 403 | `CLIENT_CONFIG_ORIGIN_DENIED` |

- 错误响应不包含 token、claims 原文、验签细节；
- 401 可带 `WWW-Authenticate`，但前端不依赖它判断刷新；
- 前端按 `code` 和 `status` 决定刷新还是失败。

### 11.9 生产校验

`ProductionConfigurationValidator` 增加：

- 生产环境禁止 `verify.type: none`，除非 `allow-insecure: true`；
- `anonymous.enabled=true` 时必须配置限流；
- `cors.allowed-origins` 不得为 `*` + credentials；
- `client-config` 必须有 Origin 白名单；
- `token.in: query` 告警为高风险；
- `refresh.endpoint` 必须是相对路径或白名单；
- `request.csrf.enabled=false` + Cookie 认证时告警；
- 模型 api-key 不得写进 `client` 段（即使写了也不会下发，直接报错）。

---

## 12. 配置下发

### 12.1 来源

| 来源 | 时机 | 内容 | 安全 |
|---|---|---|---|
| `window.SUPER_AGENT_CONFIG.integration` | 页面加载前 | 宿主已知的 client 配置 | 前端可见 |
| `SuperAgentChat.mount({ integration })` | 挂载时 | 宿主覆盖配置 | 前端可见 |
| `GET /api/super-agent/v1/client-config` | 页面加载后、bootstrap 前 | 服务端 client 配置 | 公开、无凭证 |
| `GET /api/super-agent/v1/bootstrap` | 认证后 | post-auth 能力、用户兜底、模型列表 | 需认证或匿名 |
| `super-agent:init` postMessage | iframe 握手 | 宿主覆盖配置、上下文、主题 | Origin+nonce 校验 |

### 12.2 `/client-config`

响应示例：

```json
{
  "schemaVersion": 1,
  "apiBase": "/api/super-agent/v1",
  "auth": {
    "mode": "token",
    "token": {
      "read": "localStorage:access_token",
      "send": { "in": "header", "name": "ACCESS_TOKEN", "template": "{value}" }
    }
  },
  "theme": {
    "read": "localStorage:theme",
    "write": "localStorage:theme",
    "default": "dark",
    "values": {
      "dark": ["dark", "night", "1"],
      "light": ["light", "day", "0"]
    }
  }
}
```

规则：

- 只返回 `client` 段；
- `Cache-Control: no-store`；
- 只允许配置的 Host/Origin；
- 不使用 Cookie 认证；即使带 Cookie 也不返回用户信息；
- 版本不匹配时前端告警，不静默使用。

### 12.3 Bootstrap 增量

`/bootstrap` 增加：

```json
{
  "integration": {
    "schemaVersion": 1,
    "auth": { "mode": "token" },
    "anonymous": { "enabled": true }
  },
  "user": {
    "authenticated": true,
    "id": "u-1",
    "tenantId": "t-1",
    "name": "张三"
  },
  "capabilities": {
    "sessions": true,
    "attachments": true,
    "artifacts": true,
    "tools": true,
    "approvals": true,
    "history": true
  }
}
```

- `bootstrap` 不返回 token、refresh token、模型密钥；
- `user` 中只有服务端可信字段；
- 能力开关用于隐藏 UI，服务端仍必须强制执行。

### 12.4 版本与缓存

- `integration.schema-version` 当前为 `1`；
- 前端支持的最低/最高版本写入常量；
- 不兼容时显示“请升级 SDK/前端资源”；
- `chat.html` 使用 `no-cache` 或内容哈希文件名；
- `client-config` 使用 `no-store`，避免 token 位置配置被缓存过期。

---

## 13. 前端实现

### 13.1 模块划分

```text
HostBindings
  ├─ UriParser
  ├─ ProviderRegistry
  │   ├─ LocalStorageProvider
  │   ├─ SessionStorageProvider
  │   ├─ CookieProvider
  │   ├─ QueryProvider
  │   ├─ GlobalProvider
  │   ├─ MetaProvider
  │   ├─ ConstProvider
  │   ├─ ApiProvider
  │   ├─ ParentProvider
  │   └─ CallbackProvider
  ├─ PathResolver
  └─ Watcher

AuthManager
  ├─ token resolution
  ├─ expiry check
  ├─ refresh single-flight
  ├─ queue
  └─ state machine

ThemeManager
UserContext
PreferenceManager
ContextResolver
RequestBinder
Redactor
```

### 13.2 与现有代码的关系

| 现有位置 | 改造 |
|---|---|
| `web/chat.html` 的 `readPreference` / `writePreference` | 改为 `HostBindings.read/write`，保留 localStorage 兼容 |
| `web/chat.html` 的 `setTheme` | 增加值映射、写回、system 模式 |
| `web/chat.html` 的 `ApiClient` | 去掉硬编码 Bearer，改为 `RequestBinder` |
| `web/chat.html` 的 `connectReal` | 先解析 pre-auth 配置，再 bootstrap |
| `web/chat.html` 的 `applyServerCapabilities` | 应用 post-auth integration 和能力开关 |
| `web/embed.js` | mount options 增加 `integration`，随 init 下发 |
| `DEFAULT_CONFIG.initialization` | 保留；由 integration 编译生成等价默认值 |

### 13.3 请求处理流程

```text
ApiClient.request(path, options)
  → AuthManager.ensureValid()          // 必要时等待/刷新
  → RequestBinder.apply(headers, query, body)
  → fetch(baseUrl + path, { credentials })
  → 401? → AuthManager.onUnauthorized() → 重放一次
  → 403? → 直接报错，不刷新
  → 解析 SSE / JSON
```

`RequestBinder` 顺序：

```text
1. 内置头（Content-Type、Accept、X-Super-Agent-Request）
2. CSRF 头
3. integration.headers（按 scope 过滤）
4. auth.token.send
5. 调用方显式 header（最高优先级，但不可覆盖保留头）
```

### 13.4 UI 状态

| 状态 | 发送按钮 | 侧栏/历史 | 顶栏 | 提示 |
|---|---|---|---|---|
| `boot` | 禁用 | 骨架 | 连接中 | — |
| `waiting-auth` | 禁用 | 保留 | “等待登录” | “正在等待宿主登录状态” |
| `anonymous` | 可用 | 按能力 | “游客模式” | “当前为只读问答” |
| `valid` | 可用 | 可用 | 用户信息 | — |
| `expired` | 禁用 | 保留 | “登录已过期” | “正在刷新/请重新登录” |
| `failed` | 禁用 | 保留 | “认证失败” | 重试/登录按钮由宿主提供 |
| `offline` | 禁用 | 缓存 | “连接失败” | 重试 |

### 13.5 宿主事件

| 事件 | 触发 | payload |
|---|---|---|
| `super-agent:auth-missing` | 等待超时/无 token | `{ field, mode, retryable }` |
| `super-agent:auth-expired` | 401/过期 | `{ reason, retryable }` |
| `super-agent:auth-failed` | 刷新失败 | `{ reason, retryable }` |
| `super-agent:auth-updated` | SDK 刷新成功 | `{ expiresAt }`，不含 token |
| `super-agent:anonymous` | 进入匿名模式 | `{ reason }` |
| `super-agent:config-invalid` | 配置校验失败 | `{ field, code, message }` |
| `super-agent:theme-changed` | 用户切换主题 | `{ theme }` |
| `super-agent:forbidden` | 403 | `{ code, message }` |

宿主可回发：

| 消息 | 用途 |
|---|---|
| `super-agent:auth-update` | 推送新 token/过期时间 |
| `super-agent:theme` | 推送主题 |
| `super-agent:context` | 更新业务上下文 |
| `super-agent:run-settings` | 更新模型/思考/授权模式 |

### 13.6 等待与重试

- `wait` 策略默认每 2 秒检查一次，同时监听 storage；
- 指数退避上限 10 秒；
- 等待期间不建立 SSE；
- 超时后发事件，不自动跳转；
- 宿主重新登录后，通过 storage 或 `auth-update` 恢复；
- 页面恢复可见时立即重新检查一次。

---

## 14. 后端实现

### 14.1 配置类

新增：

```text
top.keiskei.superagent.sdk.core.SdkConfig.IntegrationConfig
  ├─ ClientConfig
  │   ├─ RequestConfig
  │   ├─ AuthConfig
  │   │   ├─ TokenBinding
  │   │   ├─ RefreshConfig
  │   │   └─ EmbedConfig
  │   ├─ UserConfig
  │   ├─ ThemeConfig
  │   ├─ PreferenceConfig
  │   ├─ ContextBinding
  │   └─ HeaderBinding
  └─ ServerConfig
      ├─ ServerAuthConfig
      │   ├─ TokenExtraction
      │   ├─ VerifyConfig
      │   └─ ClaimsMapping
      ├─ AnonymousConfig
      └─ ClientConfigEndpoint
```

要点：

- `ServerConfig` 标注 `@JsonIgnore`，不进入任何响应；
- `ClientConfig` 使用独立 DTO 序列化，避免误带服务端字段；
- 所有枚举使用字符串常量，未知值启动失败；
- URI 在编译期解析并缓存，不在每次请求时重新解析。

### 14.2 ActorResolver

新增 `ConfigurableActorResolver implements ActorResolver`：

```text
resolve(request):
  1. 按 server.auth.token 提取 token
  2. 按 verify.type 校验
  3. 按 claims 映射 Actor
  4. 失败时按 anonymous 配置返回匿名或抛 401
```

选择逻辑放在 `SuperAgentAutoConfiguration`：

- 宿主有 `ActorResolver` Bean → 使用宿主；
- 否则按 `integration.server.auth.verify.type` 创建；
- 未配置时保留现有 `HeaderActorResolver`，并在日志中标记为演示模式。

### 14.3 控制器

新增：

- `GET /api/super-agent/v1/client-config`：返回 client 段；
- `bootstrap` 增加 `integration`、`anonymous`、`capabilities.sessions/history`；
- 认证失败统一走 `SuperAgentErrorHandler`。

注意：

- `client-config` 不要求认证，但要校验 Origin；
- 不参与 `SuperAgentWebSecurityFilter` 的 CSRF 校验（GET）；
- `bootstrap` 在匿名模式下允许访问，返回只读能力。

### 14.4 Web 安全过滤器

调整：

- 保留 `X-Super-Agent-Request` 兼容；
- 支持配置的 CSRF Cookie/Header；
- 对 `client-config` 允许匿名 GET；
- 根据 `integration.server.anonymous` 放行匿名 bootstrap；
- CSP `connect-src` 继续包含 API 和允许的 Origin；
- `frame-ancestors` 使用 `api.web.allowed-origins`；
- 不因为匿名模式放宽上传/写接口。

### 14.5 诊断

诊断接口增加脱敏后的 integration 信息：

```json
{
  "authMode": "token",
  "tokenConfigured": true,
  "refreshStrategy": "host",
  "themeConfigured": true,
  "userFields": ["name", "avatar"],
  "anonymousEnabled": true,
  "serverVerify": "jwt",
  "warnings": ["token.in=query is high risk"]
}
```

不返回位置 URI 中的敏感片段，不返回 token 值。

### 14.6 文件存储分区

如果实现 `FileSessionStore` / `FileBinaryStore`：

- 目录必须使用服务端 Actor 和校验后的 projectId；
- 路径校验见 9.3；
- 匿名会话按 visitor 分区；
- 删除用户时递归删除对应目录；
- 多实例部署使用共享存储或退回 JDBC。

---

## 15. 安全设计

### 15.1 威胁与缓解

| 威胁 | 向量 | 缓解 |
|---|---|---|
| XSS 窃取 token | localStorage token | CSP、短时 token、HttpOnly Cookie、输出转义 |
| CSRF | Cookie 自动发送 | SameSite、CSRF token、Origin 校验 |
| Token 泄漏到日志 | 错误信息、调试日志 | 统一脱敏、禁止打印请求头 |
| Token 泄漏到 URL | query token、Referer | 禁止 query、fragment 及时清除、`Referrer-Policy` |
| Header 注入 | token 值含 CRLF | 拒绝 CR/LF、严格名称校验 |
| 原型污染 | JSON 路径 `__proto__` | 路径段黑名单 |
| SSRF | `api` provider 指向内网 | 默认同源、白名单、禁止私网地址 |
| 开放重定向 | refresh endpoint 被替换 | 相对路径默认、Origin 白名单 |
| 点击劫持 | 被恶意页面 iframe | `frame-ancestors` 白名单、`X-Frame-Options` 不全局 DENY |
| 第三方 Cookie 拦截 | 跨域 iframe | 使用 embed token，不依赖 Cookie |
| 伪造身份头 | 客户端传 `X-User-Id` | 网关剥离、服务端只信 token |
| 匿名刷模型 | 无登录接口 | 按 visitor/IP 限流、只读、关闭写工具 |
| 配置篡改 | 前端可改 client 配置 | 服务端二次校验、能力由 bootstrap 决定 |
| 越权访问项目 | 只相信 `context.projectId` | 服务端 project ACL、embed 绑定、文件分区 |

### 15.2 Token 存储取舍

| 存储 | XSS 风险 | CSRF 风险 | 跨域 | 推荐 |
|---|---|---|---|---|
| HttpOnly Cookie | 低 | 有，需要 CSRF | 第三方 Cookie 可能被拦 | 同源首选 |
| 内存 + 刷新 Cookie | 低 | 刷新接口需要 CSRF | 可用 | 高安全 SPA |
| localStorage | 高 | 无 | 可用 | 仅短时/低敏 |
| sessionStorage | 中 | 无 | 标签页级 | 临时会话 |
| URL fragment | 中（历史/截图） | 无 | 可用 | 仅一次性 embed |
| BFF 代理 | 最低 | 由 BFF 处理 | 无 | 高安全系统 |

### 15.3 CSP

- `connect-src` 必须包含 API base 与允许的跨域 Origin；
- `frame-ancestors` 必须是宿主 Origin 白名单；
- 严格模式下内联主题脚本/样式需要哈希；
- 不要让 Nginx 在响应中注入脚本或改写 HTML；
- 开发环境（Vite）与生产 CSP 分开配置。

### 15.4 日志与审计

- 请求头只记录白名单字段；
- `Authorization`、`ACCESS_TOKEN`、`Cookie`、`Set-Cookie` 永不记录；
- refresh 失败记录原因码，不记录 token；
- 匿名限流按 visitor/IP 计数，不记录原始 IP 到业务日志时可哈希；
- 诊断接口只返回 `<configured>/<missing>`。

---

## 16. 兼容与迁移

> 本节只说明已有项目如何迁移到 `integration`，不是可选配置方案。新接入必须直接使用 `integration`；旧字段仅作为兼容别名存在。

### 16.1 现有 `initialization` 映射

| 现有配置 | 新配置 |
|---|---|
| `initialization.context[].storageKey` | `context[].read: localStorage:<key>` |
| `initialization.context[].payloadKey` | `context[].payload-key` |
| `initialization.context[].default` | `context[].default` |
| `initialization.preferences.theme.storageKey` | `theme.read/write` |
| `initialization.preferences.theme.default` | `theme.default` |
| `initialization.preferences.model/thinking/authorization` | `preferences.*` |
| `initialization.query.context` | `context[].read: query:<name>` |
| `initialization.query.preferences` | `preferences.*.read: query:<name>` |
| `initialization.precedence` | 保留，作为运行时取值顺序 |

### 16.2 默认行为

没有 `integration` 配置时：

- 保持现有 embed 流程；
- 主题使用 `host.global.theme` / `super-agent.preferences.theme`；
- Token 只支持 embed 内存令牌；
- 不改变现有 API 和 UI；
- `StorageConfig` 默认仍是 `memory`。

### 16.3 版本

- `integration.schema-version: 1`；
- 与 `super-agent.schema-version` 独立；
- 新增字段向后兼容；
- 删除/重命名字段必须升 major，并提供迁移脚本；
- 前端对未知版本显示升级提示。

### 16.4 废弃策略

- `initialization.context[].storageKey` 保留为别名，内部转换为 `read`；
- 未来 major 版本移除；
- 诊断中提示“建议迁移到 integration”；
- 文档和示例优先展示新写法。

---

## 17. 测试策略

### 17.1 矩阵

认证模式 × Token 状态 × 刷新策略：

| 维度 | 取值 |
|---|---|
| 模式 | `none` / `session` / `token` / `embed` / `custom` |
| Token | 缺失 / 有效 / 过期 / 无效 / 即将过期 |
| 刷新 | `none` / `host` / `sdk` |
| 存储 | localStorage / sessionStorage / cookie / global / query / callback |
| 部署 | 同源 / 跨域 iframe / BFF |
| Cookie | HttpOnly / 非 HttpOnly / 第三方被拦 |
| 用户 | 同步 / 异步 api / 缺失 / 冲突 |
| 主题 | dark/light/system / 未知值 / 无绑定 |
| 匿名 | 关闭 / 只读 / 允许会话 / 允许附件 |

### 17.2 单元测试

- URI 解析与归一化；
- JSON 路径解析（含数组、危险段拒绝）；
- Cookie 解析；
- `format` 转换；
- `template` 只替换 `{value}`；
- header 名称/值校验；
- 主题值映射与写回；
- 认证状态机；
- 单飞与队列；
- 跨标签锁；
- 脱敏。

### 17.3 契约测试

- 配置 fixture → 归一化 profile 快照；
- 错误码稳定；
- `client`/`server` 序列化边界：`server` 永不出现；
- 旧 `initialization` → 新 profile 等价。

### 17.4 集成测试（Spring）

- MockMvc：匿名 bootstrap、匿名限流、匿名写接口拒绝；
- JWT：测试密钥、过期、错误 iss/aud、缺失 claims；
- Session：SecurityContext 注入；
- Introspection：mock endpoint、超时、active=false；
- Embed：一次性 token 交换、重放拒绝、Origin 校验；
- CSRF：Cookie 认证 + 缺失 CSRF token 拒绝；
- CORS：预检、credentials、自定义头；
- `client-config`：Origin 白名单、no-store、无 server 字段。

### 17.5 浏览器测试（Playwright）

仓库提供 `web/browser_smoke.py`，覆盖 demo、匿名、Token 自定义头、等待登录和 401 刷新：

```bash
python -m pip install playwright
playwright install chromium
python web/browser_smoke.py
```

- localStorage token → 请求头正确；
- HttpOnly Cookie → 请求自动带 Cookie，JS 读不到；
- token 缺失 → 等待状态 → host 写入后恢复；
- 401 → 刷新 → 重放一次；
- 刷新失败 → 事件 → 不循环；
- 主题切换 → 写回宿主 key；
- 宿主外部改主题 → 页面同步；
- iframe embed → exchange → 请求带 Bearer；
- 匿名模式 → 历史/上传隐藏；
- 跨标签刷新只发生一次。

### 17.6 安全测试

- 用户昵称 XSS payload；
- header 值 CRLF；
- JSON 路径 `__proto__`；
- `api` provider 指向 `127.0.0.1` / 私网；
- refresh endpoint 指向外域；
- token 出现在错误信息/日志/URL；
- `client-config` 跨域未授权；
- 伪造 `X-User-Id`；
- 第三方 Cookie 被拦截；
- 点击劫持。

---

## 18. 典型配置示例

### 18.1 官网：无登录、只读问答

```yaml
super-agent:
  integration:
    client:
      auth:
        mode: none
      theme:
        read: localStorage:theme
        write: localStorage:theme
        default: light
        values:
          dark: [dark]
          light: [light]
      context: []
    server:
      auth:
        verify:
          type: none
          allow-insecure: true
      anonymous:
        enabled: true
        tenant: public
        user: anonymous
        allow-sessions: false
        allow-attachments: false
        allow-artifacts: false
        authorization-mode: read-only
        rate-limit: 20/m
```

UI：游客标识、无历史、无上传、只读问答。

### 18.2 同源 Vue + Spring Security

```yaml
super-agent:
  integration:
    client:
      api-base: /api/super-agent/v1
      auth:
        mode: session
        token:
          read: none
          send:
            in: cookie
      request:
        credentials: include
        csrf:
          enabled: true
          cookie: XSRF-TOKEN
          header: X-XSRF-TOKEN
      user:
        display-source: server
      theme:
        read: localStorage:app_theme
        write: localStorage:app_theme
        values:
          dark: [dark]
          light: [light]
    server:
      auth:
        verify:
          type: session
      anonymous:
        enabled: false
```

### 18.3 宿主 JWT + 自定义 Header

```yaml
super-agent:
  integration:
    client:
      auth:
        mode: token
        token:
          read: localStorage:access_token
          required: true
          missing-policy: wait
          send:
            in: header
            name: ACCESS_TOKEN
            template: "{value}"
          persistence: host
        refresh:
          strategy: host
      user:
        name:
          read: localStorage:user_info#nick_name
        avatar:
          read: localStorage:user_info#avatar
      headers:
        X-Tenant-Id: localStorage:user_info#tenant_id
    server:
      auth:
        token:
          in: header
          name: ACCESS_TOKEN
        verify:
          type: jwt
          jwk-set-uri: https://id.example.com/.well-known/jwks.json
          issuer: https://id.example.com
          audience: super-agent
        claims:
          user-id: sub
          tenant-id: tenant_id
          roles: roles
```

### 18.4 HttpOnly Cookie + SDK 刷新

```yaml
super-agent:
  integration:
    client:
      auth:
        mode: session
        token:
          read: none
          send:
            in: cookie
          persistence: cookie
        refresh:
          strategy: sdk
          read: none
          endpoint: /api/auth/refresh
          method: POST
          send:
            in: cookie
          response:
            token: none
          write: {}
      request:
        credentials: include
        csrf:
          enabled: true
          cookie: XSRF-TOKEN
          header: X-XSRF-TOKEN
    server:
      auth:
        verify:
          type: session
```

说明：刷新由服务端设置新的 HttpOnly Cookie，SDK 只重试，不读取 token。

### 18.5 跨域 iframe Embed

```yaml
super-agent:
  integration:
    client:
      auth:
        mode: embed
        embed:
          token-fragment: token
          exchange-path: /embed-sessions/exchange
          access-token-header: Authorization
          access-token-template: "Bearer {value}"
    server:
      auth:
        verify:
          type: embed
      client-config:
        enabled: false
```

宿主后端签发 embed token，前端只负责交换，不接触宿主业务 token。

### 18.6 Vuex/Pinia 同上下文回调

```js
SuperAgentChat.mount("#agentChat", {
  integration: {
    client: {
      auth: {
        mode: "token",
        token: {
          read: "callback:getToken",
          send: { in: "header", name: "Authorization", template: "Bearer {value}" }
        }
      },
      theme: {
        read: "callback:getTheme",
        write: "callback:setTheme",
        values: { dark: ["dark"], light: ["light"] }
      },
      user: {
        name: { read: "callback:getUserName" }
      }
    }
  },
  callbacks: {
    getToken: () => store.state.auth.accessToken,
    getTheme: () => store.state.app.theme,
    setTheme: (value) => store.commit("app/setTheme", value),
    getUserName: () => store.state.user.nickName
  }
});
```

限制：`callback` 只能在同上下文使用，iframe 跨域不可用。

### 18.7 BFF 代理

```text
浏览器 --Cookie/CSRF--> 宿主 BFF --服务端凭证/内网 mTLS--> Agent Backend
```

```yaml
super-agent:
  integration:
    client:
      api-base: /bff/super-agent
      auth:
        mode: session
        token:
          read: none
          send:
            in: cookie
    server:
      auth:
        verify:
          type: session
```

BFF 负责把浏览器会话转换为内部服务凭证；Agent 后端不直接暴露公网。

---

## 19. 实施计划

### Phase 0：设计定稿（本文档）

- 评审配置模型、安全边界、无 Token 行为；
- 确认命名和默认值；
- 确认是否需要 `api` provider 进入 v1。

### Phase 1：读取与发送基础能力

- 新增 `IntegrationConfig` 配置类；
- `HostBindings` 支持 localStorage/sessionStorage/cookie/query/global/const；
- `RequestBinder` 支持 header/query/body/cookie；
- 主题双向映射；
- 用户展示字段；
- 上下文与运行偏好；
- 无 Token 匿名模式前后端；
- 等待/缺失/失败 UI 状态；
- `client-config` 接口；
- 单元测试与浏览器基础测试。

### Phase 2：Token 生命周期

- 认证状态机；
- 401 处理；
- `strategy: host`；
- `strategy: sdk`；
- 单飞、队列、重放；
- 跨标签锁与事件；
- 安全测试。

### Phase 3：服务端身份

- `ConfigurableActorResolver`；
- `jwt` / `session` / `introspection` / `embed` / `none`；
- claims 映射；
- 匿名 Visitor 与限流；
- 生产校验；
- 集成测试。

### Phase 4：完善与迁移

- `api` provider；
- 旧 `initialization` 兼容与诊断提示；
- 文档、示例、迁移指南；
- Python/Node 协议对齐；
- 性能与压力测试。

---

## 20. 风险与开放问题

| 问题 | 影响 | 建议 |
|---|---|---|
| 匿名模式是否默认开启 | 官网场景需要，后台场景不需要 | 默认关闭；示例中按场景开启 |
| `missing-policy` 默认值 | 影响首次体验 | 建议 `wait`；官网示例显式 `anonymous` |
| `api` provider 的 SSRF 风险 | 配置可指向内网 | v1 只允许同源/白名单；后续加私网拒绝 |
| refresh endpoint 跨域 | 可能泄露 token | 默认相对路径；跨域必须白名单 |
| localStorage token | XSS 可见 | 文档标注高风险；优先 HttpOnly/BFF |
| 匿名会话持久化 | 第三方 Cookie 被拦 | 同源用签名 Cookie；跨域只承诺 iframe 生命周期 |
| 配置复杂度 | 宿主学习成本 | 提供 6 个场景模板和诊断 |
| `callback` 与 iframe | 跨域不可用 | 文档明确；iframe 用 postMessage/storage |
| 多实例文件存储 | 本地盘不共享 | 生产用 JDBC/共享 PVC |
| 旧配置迁移 | 兼容成本 | 保留别名，内部转换，诊断提示 |

---

## 21. 验收清单

### 配置

- [ ] `integration.client` 可下发，`integration.server` 永不出现在响应中。
- [ ] URI 简写与完整写法等价。
- [ ] 未知 provider、保留头、危险路径在启动/加载时失败。
- [ ] `integration.schema-version` 不匹配时有明确提示。

### 认证

- [ ] 无 Token 模式可正常问答，写操作被服务端拒绝。
- [ ] Token 缺失时进入等待状态，宿主写入后自动恢复。
- [ ] `ACCESS_TOKEN` 自定义头与 `Authorization: Bearer` 都可用。
- [ ] HttpOnly Cookie 模式不读取 token，CSRF 正常。
- [ ] 跨域 embed 流程不回归，令牌只在内存。
- [ ] 401 刷新只发生一次，失败不循环。
- [ ] 跨标签同时 401 只刷新一次。
- [ ] 403 不触发刷新。

### 用户与主题

- [ ] 用户展示字段来自宿主绑定，身份字段来自服务端。
- [ ] 主题 dark/light/system 映射正确，写回宿主。
- [ ] 宿主外部改主题时页面同步。
- [ ] 未知主题值不覆盖宿主原值。

### 上下文与偏好

- [ ] 项目上下文通过 query/localStorage/global 读取。
- [ ] 模型/思考/授权偏好可预选，非法值回退服务端默认。
- [ ] 上下文只用于路由，不用于授权。

### 服务端

- [ ] `jwt` 验签、iss/aud/exp 校验。
- [ ] `session` 读取 SecurityContext。
- [ ] `introspection` 超时 fail closed。
- [ ] 匿名 Actor 按 visitor 隔离，限流生效。
- [ ] 网关剥离伪造身份头。
- [ ] 诊断接口脱敏。

### 安全

- [ ] token 不出现在日志、错误、事件、URL。
- [ ] header 值 CRLF 被拒绝。
- [ ] JSON 路径 `__proto__` 被拒绝。
- [ ] `api` provider 不能访问未授权内网。
- [ ] `client-config` Origin 白名单生效。
- [ ] `frame-ancestors` 只允许宿主 Origin。
- [ ] 匿名写工具、上传、产物按配置关闭。

### 测试与文档

- [ ] 单元/契约/集成/浏览器/安全测试覆盖矩阵。
- [ ] 6 个场景示例可运行。
- [ ] 旧 `initialization` 配置继续工作。
- [ ] 迁移指南和诊断说明完成。

---

## 22. 实现说明（当前版本）

以下是实现时确定的具体行为，属于最终方案的一部分：

- `super-agent.integration.enabled` 默认 `false`，接入是显式开启的；关闭时 `client-config` 返回 404，行为保持旧版 Embed/自定义 `ActorResolver` 不变。
- `token.send.template` 未配置时，`Authorization` 自动使用 `Bearer {value}`，其他 Header 使用 `{value}`；显式配置时以配置为准。
- `headers` 同时支持列表和 Map 简写；Map 简写会归一化为 `HeaderBinding`。
- `api` provider 默认只允许同源；跨域必须进入 `refresh.allow-origins` 或前端 `api` provider 的允许列表。当前支持认证、用户、主题、偏好和业务上下文的异步读取。
- `parent` provider 读取宿主通过 `super-agent:values` 或 `super-agent:init.payload.values` 推送的值；`super-agent:auth-update` 仍是最直接的 token 推送方式。
- 跨标签刷新使用 `BroadcastChannel("super-agent:auth")` + `localStorage` 锁；刷新成功后只广播“已刷新”信号，不广播 refresh token。
- `GET /client-config` 在未开启 integration 时返回 404；开启但未配置 `allow-origins` 时只允许同源。
- 会话/附件存储仍为 `memory`、`jdbc` 或自定义 `bean`；`FileSessionStore` / `FileBinaryStore` 属于设计第 14.6 节的后续可选实现，不在本版本默认启用。
- 生产校验要求：`verify.type=none` 必须显式 `allow-insecure=true`；Cookie 认证必须开启 CSRF；`client-config` 必须有 HTTPS Origin 白名单。
- 流式输出遵循 [STREAMING-PROTOCOL.md](STREAMING-PROTOCOL.md)：Canonical Event、SSE 默认、WebSocket/NDJSON/gRPC 可选，Python/Node 使用原生 async iterator，不围绕 Java 轮询模型妥协。