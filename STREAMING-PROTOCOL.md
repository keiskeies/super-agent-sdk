# Super Agent 流式协议（Streaming Protocol）

> 文档状态：详细设计稿，待评审  
> 设计日期：2026-11-26  
> 协议版本：`streamingProtocolVersion: 1`  
> 事件信封版本：`schemaVersion: 2`（兼容 `1`）  
> 适用范围：Java / Python / Node.js 三语言 SDK、Web Chat、iframe 嵌入、服务间流式订阅  
> 关联文档：`DESIGN.md`、`HOST-INTEGRATION-DESIGN.md`

---

## 1. 设计结论

流式能力拆成三层，协议层不绑定任何语言或传输：

```text
Agent Runtime（Java / Python / Node）
  └─ Event Bus + Replay Store
       └─ StreamSession
            ├─ SSE Adapter
            ├─ NDJSON Adapter
            ├─ WebSocket Adapter
            └─ gRPC Adapter
```

```text
客户端（Web / Python / Node / 其他）
  └─ StreamClient
       ├─ SseTransport
       ├─ NdjsonTransport
       ├─ WebSocketTransport
       └─ GrpcTransport
  └─ EventNormalizer
       ├─ canonical
       ├─ openai-responses
       ├─ anthropic-messages
       ├─ vercel-ai-sdk
       └─ ag-ui
```

核心决策：

1. **Canonical Event 是唯一内部事件模型。**  
   所有语言、所有传输最终都产生同一种事件信封。
2. **传输与格式解耦。**  
   SSE、NDJSON、WebSocket、gRPC 只负责分帧；OpenAI、Anthropic、Vercel AI SDK、AG-UI 只负责格式映射。
3. **Python/Node SDK 是一等公民。**  
   它们用各自最自然的方式暴露流：Python `async for`、Node `for await`、Java `Publisher/Flux`；HTTP/SSE 只是一个 adapter，不是 SDK 的核心 API。
4. **浏览器默认 SSE，WebSocket 可选。**  
   SSE 是 LLM 流式的事实标准，支持 Header/Cookie、代理成熟；WebSocket 用于双向控制、审批和低延迟场景，不作为默认。
5. **断线按 `after=lastSequence` 重放，永不重跑工具。**  
   实时推送和持久事件解耦；连接断开不等于 Run 失败。
6. **服务端事件驱动，不做每连接轮询。**  
   当前 Java 的 `SseEmitter + 100ms 轮询` 属于待替换的实现细节，不是协议。
7. **格式适配不追求“互相模拟”。**  
   每种语言/生态输出自己最擅长的格式；跨生态通过 Normalizer 映射到 Canonical Event。

---

## 2. 目标与非目标

### 2.1 目标

- 定义语言无关的事件信封、事件类型、序号、去重和重放语义。
- 定义 SSE、NDJSON、WebSocket、gRPC 四种传输契约。
- 定义 OpenAI Responses、Anthropic Messages、Vercel AI SDK、AG-UI 等格式的映射规则。
- 让 Web Chat、Python SDK、Node SDK、Java SDK 都能使用同一套事件语义。
- 支持断线重连、事件重放、背压、终态、心跳和鉴权。
- 支持多实例部署：任一实例都能从共享存储重放事件。
- 为跨语言 conformance 测试提供 fixture 和断言标准。

### 2.2 非目标

- 不把某一家模型厂商的流式格式作为内部协议。
- 不要求 Python/Node 模仿 Java 的线程模型或 `SseEmitter`。
- 不要求浏览器直接解析 OpenAI/Anthropic 原始事件；由服务端或 Normalizer 转换。
- 不通过重连重新执行工具；重连只重放事件。
- 不在 URL query 中传递长期访问令牌。
- 不把 WebSocket 作为唯一传输；纯服务端推送场景优先 SSE。
- 不在 v1 实现客户端到运行时的全双工工具回调；工具回调仍由宿主/Runtime 通道完成。

---

## 3. 术语

| 术语 | 含义 |
|---|---|
| Canonical Event | 统一事件信封，所有传输和格式最终归一化到它 |
| Event Bus | Runtime 内部事件发布总线，负责追加事件并唤醒订阅者 |
| Replay Store | 持久事件存储，支持按 `runId + after` 重放 |
| StreamSession | 一次流式订阅的会话，负责游标、背压、终态和清理 |
| Transport | 分帧方式：SSE、NDJSON、WebSocket、gRPC |
| Format Adapter | 事件格式转换：canonical、OpenAI、Anthropic、AI SDK、AG-UI |
| StreamClient | 客户端统一流接口，屏蔽 Transport 差异 |
| Transport Item | 事件、心跳、控制帧、错误、关闭信号 |
| Resync | 游标早于保留窗口时，客户端重新拉取快照并恢复 |
| Backpressure | 消费过慢时服务端主动断开或延迟推进，不丢持久事件 |
| Terminal Event | `run.completed/failed/cancelled/timed_out` |

---

## 4. 分层架构

### 4.1 服务端分层

```text
AgentRuntime
  │ append(type, payload)
  ▼
Event Bus
  │ 分配 sequence、持久化、通知
  ▼
Replay Store（共享存储）
  │ eventsAfter(runId, after)
  ▼
StreamSession
  │ 订阅游标 + 缓冲 + 背压
  ▼
Transport Writer
  ├─ SSE Writer
  ├─ NDJSON Writer
  ├─ WebSocket Writer
  └─ gRPC Writer
  ▼
Format Adapter（可选）
  └─ canonical / openai / anthropic / ai-sdk / ag-ui
```

### 4.2 客户端分层

```text
UI / SDK Consumer
  ▲
StreamClient
  ├─ Transport（连接、重连、分帧）
  └─ Normalizer（外部格式 → Canonical）
  ▲
Transport Item
  ├─ event
  ├─ heartbeat
  ├─ control
  ├─ error
  └─ closed
```

### 4.3 职责边界

| 层 | 负责 | 不负责 |
|---|---|---|
| Runtime | 产生业务事件 | 分帧、HTTP、WebSocket |
| Event Bus | 序号、持久化、通知 | 客户端连接管理 |
| StreamSession | 游标、重放、背压 | 事件格式映射 |
| Transport | 分帧、连接、心跳 | 业务语义 |
| Format Adapter | 字段映射 | 重放、鉴权 |
| StreamClient | 连接、重连、去重 | 业务渲染 |
| UI | 批处理渲染、交互 | 事件存储 |

---

## 5. Canonical Event

### 5.1 信封

```json
{
  "schemaVersion": 2,
  "eventId": "evt_01J8Z9K3M4N5P6Q7R8S9T0",
  "runId": "run_01J8Z9K3M4N5P6Q7R8S9T0",
  "sessionId": "ses_01J8Z9K3M4N5P6Q7R8S9T0",
  "agentId": "supervisor",
  "parentRunId": null,
  "childRunId": null,
  "parentToolCallId": null,
  "sequence": 42,
  "type": "message.delta",
  "timestamp": "2026-11-26T09:00:00.123Z",
  "traceId": "trace_01J8Z9K3",
  "payload": {
    "agentId": "supervisor",
    "delta": "正在分析"
  },
  "payloadHash": "sha256:..."
}
```

### 5.2 字段

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `schemaVersion` | int | 是 | 事件信封版本，当前 `2`；实现必须兼容 `1` |
| `eventId` | string | 是 | 全局唯一、稳定；重放不变 |
| `runId` | string | 是 | Run ID |
| `sessionId` | string | 否 | 会话 ID |
| `agentId` | string | 否 | 产生事件的 Agent |
| `parentRunId` | string/null | 否 | 父 Run |
| `childRunId` | string/null | 否 | 子 Run |
| `parentToolCallId` | string/null | 否 | 父工具调用 |
| `sequence` | int64 | 是 | 同一 Run 内单调递增，从 1 开始 |
| `type` | string | 是 | 事件类型 |
| `timestamp` | string | 是 | RFC 3339 UTC |
| `traceId` | string | 否 | 链路追踪 |
| `payload` | object | 是 | 业务载荷，已脱敏 |
| `payloadHash` | string | 否 | 载荷哈希，用于审计/去重 |

约束：

- `sequence` 在同一 `runId` 内严格递增；不要求连续，但 `after` 语义按数值比较。
- `eventId` 在重放、跨传输、跨实例时必须保持一致。
- `payload` 必须是 JSON object，序列化后不超过配置上限（默认 256 KiB）。
- 事件在持久化前完成脱敏；流式响应不得返回未脱敏字段。
- 客户端不得依赖对象字段顺序。

### 5.3 JSON Schema

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "https://super-agent.dev/schemas/agent-event.v1.json",
  "type": "object",
  "required": ["schemaVersion", "eventId", "runId", "sequence", "type", "timestamp", "payload"],
  "properties": {
    "schemaVersion": { "enum": [1, 2] },
    "eventId": { "type": "string", "minLength": 1, "maxLength": 128 },
    "runId": { "type": "string", "minLength": 1, "maxLength": 128 },
    "sessionId": { "type": ["string", "null"], "maxLength": 128 },
    "agentId": { "type": ["string", "null"], "maxLength": 128 },
    "parentRunId": { "type": ["string", "null"], "maxLength": 128 },
    "childRunId": { "type": ["string", "null"], "maxLength": 128 },
    "parentToolCallId": { "type": ["string", "null"], "maxLength": 128 },
    "sequence": { "type": "integer", "minimum": 1 },
    "type": { "type": "string", "minLength": 1, "maxLength": 128 },
    "timestamp": { "type": "string", "format": "date-time" },
    "traceId": { "type": ["string", "null"], "maxLength": 128 },
    "payload": { "type": "object" },
    "payloadHash": { "type": ["string", "null"], "maxLength": 128 }
  },
  "additionalProperties": false
}
```

---

## 6. 事件类型注册表

### 6.1 Run 生命周期

| 类型 | 终态 | payload 必填 | 说明 |
|---|---|---|---|
| `run.queued` | 否 | `status` | 已入队 |
| `run.started` | 否 | `agentId` | Run 开始/恢复 |
| `run.resumed` | 否 | `agentId` | 从检查点恢复 |
| `run.cancel_requested` | 否 | — | 收到取消请求 |
| `run.completed` | 是 | `content` | 成功完成 |
| `run.failed` | 是 | `code`、`message` | 失败；可附 `error` 对象 |
| `run.cancelled` | 是 | — | 已取消 |
| `run.timed_out` | 是 | `code`、`message` | 超时；可附 `error` 对象 |
| `run.outcome_unknown` | 是 | `code`、`message` | 结果未知，需要人工对账 |

`run.failed` / `run.timed_out` / `run.outcome_unknown` 的当前运行时载荷：

```json
{
  "agentId": "supervisor",
  "code": "MODEL_TIMEOUT",
  "message": "模型请求超时"
}
```

实现可以额外提供统一的 `error` 对象：

```json
{
  "agentId": "supervisor",
  "code": "MODEL_TIMEOUT",
  "message": "模型请求超时",
  "error": {
    "code": "MODEL_TIMEOUT",
    "message": "模型请求超时",
    "retryable": true,
    "details": {}
  }
}
```

客户端按 `payload.error || payload` 读取 `code/message/retryable`。

### 6.2 消息

| 类型 | payload 必填 | 说明 |
|---|---|---|
| `message.delta` | `delta` | 增量文本 |
| `message.completed` | `content` | 完整消息（可选） |

`message.delta`：

```json
{
  "agentId": "supervisor",
  "messageId": "msg_01J8Z9",
  "delta": "正在分析"
}
```

`message.completed`：

```json
{
  "agentId": "supervisor",
  "messageId": "msg_01J8Z9",
  "content": "完整回答"
}
```

说明：

- 当前 Java Runtime 以 `message.delta` + `run.completed.payload.content` 表达最终文本；`message.completed` 是可选事件，支持它的实现必须保证 `content` 为完整文本。
- 客户端必须同时处理两种方式：`message.delta` 累积；`message.completed` 或 `run.completed.content` 覆盖。

### 6.3 工具

| 类型 | payload 必填 | 说明 |
|---|---|---|
| `tool.requested` | `toolCallId`、`tool` | 模型请求调用工具 |
| `tool.started` | `toolCallId`、`tool` | 工具开始执行 |
| `tool.completed` | `toolCallId`、`tool`、`status` | 工具成功 |
| `tool.failed` | `toolCallId`、`tool`、`status` | 工具失败；可附 `error` |
| `tool.outcome_unknown` | `toolCallId` | 工具结果未知 |
| `tool.reconciled` | `toolCallId`、`status` | 结果对账后更新 |

`tool.completed`：

```json
{
  "toolCallId": "call_01J8Z9",
  "tool": "power:api-create",
  "status": "succeeded",
  "summary": "创建登录 API 测试",
  "output": {},
  "durationMs": 1200
}
```

`tool.failed`：

```json
{
  "toolCallId": "call_01J8Z9",
  "tool": "power:api-create",
  "status": "failed",
  "summary": "接口返回 500",
  "output": {},
  "error": {
    "code": "TOOL_EXECUTION_FAILED",
    "message": "接口返回 500",
    "retryable": true
  }
}
```

`tool.failed` 的 `error` 是可选增强字段；当前运行时至少提供 `status`、`summary`、`output`，客户端应优先读取 `error`，缺失时回退到 `summary`。

### 6.4 审批

| 类型 | payload 必填 | 说明 |
|---|---|---|
| `tool.approval.requested` | `approvalId`、`toolCallId`、`tool`、`actionHash` | 等待审批 |
| `tool.approval.decided` | `approvalId`、`status` | 审批结果 |
| `approval.updated` | `approvalId`、`status` | 通用更新（可选） |

`tool.approval.requested`：

```json
{
  "approvalId": "apr_01J8Z9",
  "toolCallId": "call_01J8Z9",
  "tool": "power:api-create",
  "actionHash": "sha256:...",
  "arguments": {},
  "expiresAt": "2026-11-26T09:05:00Z",
  "requestedBy": "supervisor",
  "resourceType": "api-test",
  "resourceId": "api-100",
  "agentId": "supervisor"
}
```

`tool.approval.decided`：

```json
{
  "approvalId": "apr_01J8Z9",
  "toolCallId": "call_01J8Z9",
  "tool": "power:api-create",
  "decision": "approved",
  "approver": {},
  "reason": "确认创建测试流程",
  "status": "approved"
}
```

`decision` 是当前运行时的必填字段；`status` 是可选别名。客户端按 `status || decision` 归一化。

### 6.5 产物与用量

| 类型 | payload 必填 | 说明 |
|---|---|---|
| `artifact.created` | `artifactId`、`name`、`mimeType` | 产物生成 |
| `usage.recorded` | usage 字段 | 用量记录 |
| `model.usage` | usage 字段 | 单次模型用量 |
| `model.failover` | `from`、`to` | 模型故障转移 |

`artifact.created`：

```json
{
  "artifactId": "art_01J8Z9",
  "name": "login-flow.json",
  "mimeType": "application/json",
  "type": "application/json",
  "size": 2048,
  "sha256": "...",
  "expiresAt": "2026-12-26T09:00:00Z",
  "toolCallId": "call_01J8Z9",
  "artifact": {}
}
```

`mimeType` 是当前运行时的字段；`type` 是兼容别名。

### 6.6 委派

| 类型 | payload 必填 | 说明 |
|---|---|---|
| `agent.delegation.started` | `childRunId`、`targetAgent` | 子 Agent 开始 |
| `agent.delegation.completed` | `childRunId`、`targetAgent` | 子 Agent 完成 |
| `agent.delegation.failed` | `childRunId`、`targetAgent`、`error` | 子 Agent 失败 |

### 6.7 控制帧（不是 AgentEvent）

控制帧只存在于传输层，不写入 Replay Store：

| 控制帧 | 说明 |
|---|---|
| `heartbeat` | 保活 |
| `stream.error` | 流级错误 |
| `stream.overflow` | 背压溢出，即将断开 |
| `stream.resync_required` | 游标早于保留窗口 |
| `stream.closed` | 正常或异常关闭 |

### 6.8 公开事件与内部事件

- 只有公开事件进入客户端流。
- `security.*`、`tool.authorization`、内部审计事件默认不公开。
- `tool.*` 依赖 `tools` feature；`tool.approval.*` 依赖 `approvals`；`artifact.created` 依赖 `artifacts`。
- 服务端在持久化前脱敏，在发送前再次按 feature/权限过滤。

---

## 7. 序号、去重与重放

### 7.1 序号

- `sequence` 在同一 `runId` 内由 Event Bus 原子分配。
- 多实例部署时，序号分配和事件追加必须在同一事务/原子操作中完成。
- 事件重放时 `sequence` 不变。
- `sequence` 的用途：
  - 客户端游标；
  - 断线重连的 `after`；
  - 去重；
  - 排序。

### 7.2 去重

客户端必须同时按以下规则去重：

```text
if sequence <= lastAppliedSequence: skip
if eventId already seen: skip
```

- 以 `sequence` 为主，`eventId` 为辅。
- `eventId` 集合可以只保留最近 N 条（例如 4096），避免长会话内存无限增长。

### 7.3 重放

```http
GET /api/super-agent/v1/runs/{runId}/events?after=42
```

- `after` 为**排他**游标：只返回 `sequence > after`。
- 默认按 `sequence` 升序返回。
- 分页大小由服务端限制（默认 256，最大 1000）；返回多页时客户端继续拉取直到无更多事件或收到终态。
- 重放事件必须是完整 Canonical Event，不能只返回增量文本。

### 7.4 保留窗口与 Resync

- Replay Store 按配置保留事件（默认 24h）。
- 如果 `after` 早于最早可重放序号，返回：

```http
410 Gone
Content-Type: application/json
```

```json
{
  "error": {
    "code": "RESYNC_REQUIRED",
    "message": "Event cursor is outside the retention window",
    "retryable": false,
    "earliestSequence": 1200,
    "snapshotUrl": "/api/super-agent/v1/runs/run-123"
  }
}
```

- 客户端收到 `RESYNC_REQUIRED` 后：
  1. 拉取 Run 快照；
  2. 拉取会话消息（如果需要展示历史）；
  3. 以快照 `lastSequence` 重新订阅；
  4. 不重跑 Run。

### 7.5 终态

- `run.completed`、`run.failed`、`run.cancelled`、`run.timed_out`、`run.outcome_unknown` 是终态事件。
- 终态事件之后服务端应关闭流；不再发送业务事件。
- 客户端同时依据：
  - 终态事件；
  - 连接正常关闭；
  - Run 快照状态；
  
  三者判断结束，不能只依赖连接关闭。

---

## 8. 传输契约

### 8.1 通用规则

所有传输共享：

- 认证：与宿主接入协议一致（Cookie / Bearer / 自定义 Header / embed token）。
- 租户与 Run 所有权校验：订阅前校验，重放时再次校验。
- 游标：`after`。
- 终态：终态事件后关闭。
- 心跳：默认 15s，可配置。
- 背压：慢消费者断开，不丢持久事件。
- 错误：JSON 错误信封。
- 版本：`streamingProtocolVersion: 1`。

### 8.2 协商

客户端读取 `/bootstrap`：

```json
{
  "streaming": {
    "protocolVersion": 1,
    "transports": ["websocket", "sse", "ndjson"],
    "preferred": "sse",
    "formats": ["canonical", "openai-responses", "anthropic-messages", "vercel-ai-sdk", "ag-ui"],
    "defaultFormat": "canonical",
    "replay": true,
    "heartbeatSeconds": 15
  }
}
```

选择规则：

- 浏览器默认 `sse`。
- 需要双向控制且服务端声明 `websocket` 时，可选 `websocket`。
- 代理限制 SSE 时，可降级 `ndjson`。
- 服务间可显式使用 `grpc`。
- `format` 默认 `canonical`；跨生态调用方可显式指定。

参数与 Accept 约定：

| 请求 | 结果 |
|---|---|
| `?transport=sse` | SSE |
| `?stream=true` | 兼容别名，等价 `transport=sse` |
| `?transport=ndjson` | NDJSON |
| `Accept: text/event-stream` | SSE |
| `Accept: application/x-ndjson` | NDJSON |
| `Accept: application/json` | 批量 JSON，不建立流 |

`transport` 与 `Accept` 冲突时以显式 `transport` 为准。

### 8.3 SSE

#### 请求

```http
GET /api/super-agent/v1/runs/{runId}/events?after=42&stream=true&format=canonical
Accept: text/event-stream
Authorization: Bearer ...
```

也支持 `POST /runs` 直接返回 SSE：

```http
POST /api/super-agent/v1/runs
Accept: text/event-stream
Idempotency-Key: run-request-001
```

#### 响应头

```text
Content-Type: text/event-stream; charset=utf-8
Cache-Control: no-cache, no-transform
Connection: keep-alive
X-Accel-Buffering: no
```

#### 帧

```text
id: 42
event: message.delta
retry: 2000
data: {"schemaVersion":2,"eventId":"evt-42","runId":"run-123","sequence":42,"type":"message.delta","timestamp":"2026-11-26T09:00:01Z","traceId":"trace-abc","payload":{"delta":"正在分析"}}

```

规则：

- `id` 使用 `sequence` 的十进制字符串。
- `event` 使用事件类型，仅作便捷分类；客户端必须读取 `data.type`，不能只依赖 `event:`。
- `data` 是完整 Canonical Event JSON，建议单行；多行 `data:` 允许，客户端用 `\n` 拼接。
- `[DONE]` 不是协议必需；若格式适配器发送，客户端必须忽略。
- 心跳为注释：

```text
: heartbeat

```

- `retry` 表示建议重连间隔，不表示背压。
- 终态事件后服务端发送正常结束并关闭连接。
- 初始 401/403/404/410 使用普通 JSON 错误响应。
- 流中不可恢复错误：

```text
event: stream.error
data: {"error":{"code":"BACKPRESSURE","message":"...","retryable":true}}

```

随后关闭连接。

#### 代理要求

- 关闭缓冲：`proxy_buffering off`、`X-Accel-Buffering: no`。
- 关闭压缩：`gzip off` 或对 `text/event-stream` 不压缩。
- 读超时大于心跳间隔。
- HTTP/1.1 keep-alive 或 HTTP/2 均可。

### 8.4 NDJSON

#### 请求

```http
GET /api/super-agent/v1/runs/{runId}/events?after=42&stream=true&transport=ndjson
Accept: application/x-ndjson
```

#### 响应头

```text
Content-Type: application/x-ndjson; charset=utf-8
Cache-Control: no-cache, no-transform
X-Accel-Buffering: no
```

#### 帧

每行一个 JSON 对象，行尾 `\n`，立即 flush：

```json
{"schemaVersion":2,"eventId":"evt-42","runId":"run-123","sequence":42,"type":"message.delta","timestamp":"2026-11-26T09:00:01Z","payload":{"delta":"正在分析"}}
```

控制帧：

```json
{"$control":"heartbeat","timestamp":"2026-11-26T09:00:15Z"}
{"$control":"error","error":{"code":"BACKPRESSURE","message":"...","retryable":true}}
{"$control":"resync_required","earliestSequence":1200,"snapshotUrl":"/api/super-agent/v1/runs/run-123"}
{"$control":"closed","reason":"completed"}
```

规则：

- 事件帧和 `$control` 帧不会混淆：事件帧没有 `$control` 字段。
- 不允许把多个 JSON 拼在一行。
- 不允许压缩。
- 空行可忽略，但心跳必须使用控制帧。

### 8.5 WebSocket

#### 连接

```text
wss://agent.example.com/api/super-agent/v1/stream
```

认证方式（按优先级）：

1. 同源 Cookie；
2. 一次性 stream ticket：`POST /api/super-agent/v1/stream-tickets` 获取；
3. 首消息认证。

不允许把长期 access token 放在 URL query。

#### Ticket

```http
POST /api/super-agent/v1/stream-tickets
Content-Type: application/json
Authorization: Bearer ...
```

```json
{
  "runId": "run-123",
  "after": 42
}
```

```json
{
  "ticket": "st_...",
  "expiresAt": "2026-11-26T09:01:00Z",
  "allowedRunId": "run-123",
  "allowedOrigin": "https://app.example.com"
}
```

Ticket 一次性、短时、绑定 Run 和 Origin。

#### 消息

客户端订阅：

```json
{
  "type": "stream.subscribe",
  "requestId": "sub-1",
  "runId": "run-123",
  "after": 42,
  "format": "canonical"
}
```

服务端确认：

```json
{
  "type": "stream.ready",
  "requestId": "sub-1",
  "runId": "run-123",
  "lastSequence": 42,
  "format": "canonical"
}
```

事件：

```json
{
  "type": "stream.event",
  "requestId": "sub-1",
  "event": { "schemaVersion": 2, "sequence": 43, "...": "..." }
}
```

心跳：

```json
{ "type": "stream.heartbeat", "timestamp": "2026-11-26T09:00:15Z" }
```

错误与关闭：

```json
{ "type": "stream.error", "requestId": "sub-1", "error": { "code": "BACKPRESSURE", "message": "...", "retryable": true } }
```

```json
{ "type": "stream.closed", "requestId": "sub-1", "reason": "completed" }
```

取消订阅：

```json
{ "type": "stream.unsubscribe", "requestId": "sub-1" }
```

#### 关闭码

| 码 | 含义 |
|---|---|
| `1000` | 正常关闭 |
| `1013` | 背压，请重连 |
| `4401` | 未认证 |
| `4403` | 无权限 |
| `4404` | Run 不存在 |
| `4429` | 订阅频率超限 |

#### 规则

- Origin 必须校验。
- 一个连接可以订阅多个 Run，但每个 Run 独立 `requestId`。
- 重连后重新 `stream.subscribe`，带最新 `after`。
- 不重跑工具。
- 服务端对慢消费者发送 `stream.error` 后关闭（1013）。

### 8.6 gRPC

服务间可选：

```proto
syntax = "proto3";

package superagent.stream.v1;

service AgentStream {
  rpc Subscribe(SubscribeRequest) returns (stream AgentEvent);
}

message SubscribeRequest {
  string run_id = 1;
  int64 after = 2;
  string format = 3;
}

message AgentEvent {
  int32 schema_version = 1;
  string event_id = 2;
  string run_id = 3;
  string session_id = 4;
  string agent_id = 5;
  int64 sequence = 6;
  string type = 7;
  string timestamp = 8;
  string trace_id = 9;
  google.protobuf.Struct payload = 10;
}
```

- 使用 mTLS 或服务凭证。
- 元数据携带 `after` 和授权信息。
- 不面向浏览器。

### 8.7 POST 直接返回 SSE

```http
POST /api/super-agent/v1/runs
Accept: text/event-stream
```

- 适用于低延迟场景。
- 必须支持 `Idempotency-Key`。
- 客户端在首条 `run.started` 中获取 `runId`。
- 如果连接在 `run.started` 前断开，客户端必须通过 `Idempotency-Key` 查询状态，不能盲目重提交。

---

## 9. 格式适配

### 9.1 原则

- `format=canonical` 是默认，无损。
- 外部格式可能丢失 `eventId/sequence/traceId`；适配器应在传输层补回。
- 外部格式只用于对外兼容，不作为内部存储格式。
- 任何格式适配都不能改变业务语义。

### 9.2 OpenAI Responses

| OpenAI 事件 | Canonical |
|---|---|
| `response.created` | `run.started` |
| `response.output_text.delta` | `message.delta`，`delta` |
| `response.output_item.added`（function_call） | `tool.requested` |
| `response.function_call_arguments.delta` | `tool.arguments.delta`（扩展） |
| `response.output_item.done`（function_call） | `tool.completed` 或 `tool.failed` |
| `response.completed` | `run.completed`，含 `usage` |
| `response.failed` | `run.failed` |
| `error` | `stream.error` |

### 9.3 Anthropic Messages

| Anthropic 事件 | Canonical |
|---|---|
| `message_start` | `run.started` |
| `content_block_start`（text） | `message.delta` 起点 |
| `content_block_start`（tool_use） | `tool.requested` |
| `content_block_delta`（`text_delta`） | `message.delta` |
| `content_block_delta`（`input_json_delta`） | `tool.arguments.delta`（扩展） |
| `content_block_stop` | `message.completed` 或 `tool.started` |
| `message_delta` | `usage.recorded` |
| `message_stop` | `run.completed` |
| `error` | `stream.error` |

### 9.4 Vercel AI SDK

| AI SDK 事件 | Canonical |
|---|---|
| `start` | `run.started` |
| `text-start` | `message.delta` 起点 |
| `text-delta` | `message.delta` |
| `text-end` | `message.completed` |
| `tool-input-start` | `tool.requested` |
| `tool-input-available` | `tool.started` |
| `tool-output-available` | `tool.completed` |
| `tool-output-error` | `tool.failed` |
| `finish` | `run.completed` |
| `error` | `stream.error` |

### 9.5 AG-UI

| AG-UI 事件 | Canonical |
|---|---|
| `RUN_STARTED` | `run.started` |
| `TEXT_MESSAGE_START` | `message.delta` 起点 |
| `TEXT_MESSAGE_CONTENT` | `message.delta` |
| `TEXT_MESSAGE_END` | `message.completed` |
| `TOOL_CALL_START` | `tool.requested` |
| `TOOL_CALL_ARGS` | `tool.arguments.delta`（扩展） |
| `TOOL_CALL_END` | `tool.started` |
| `TOOL_CALL_RESULT` | `tool.completed` |
| `RUN_FINISHED` | `run.completed` |
| `RUN_ERROR` | `run.failed` |

### 9.6 LangGraph / MCP / A2A

- LangGraph `astream_events` / `messages`：映射到 `message.delta`、`tool.*`、`run.*`。
- MCP Streamable HTTP：JSON-RPC notification 映射到 `tool.*`；不把 MCP 协议直接暴露给 UI。
- A2A：Task/Artifact 流映射到 `run.*`、`artifact.created`。

### 9.7 扩展事件

- 未知事件类型必须保留为 Canonical Event，允许客户端忽略。
- 不得把未知事件直接透传成 UI 可执行操作。
- 扩展事件命名使用 `vendor.feature.action`，并在 `payload` 中带 `vendor` 字段。

---

## 10. 客户端 StreamClient

### 10.1 接口

```ts
interface StreamClient {
  connect(options: {
    runId: string;
    after: number;
    transport?: "auto" | "sse" | "ndjson" | "websocket" | "grpc";
    format?: "canonical" | "openai-responses" | "anthropic-messages" | "vercel-ai-sdk" | "ag-ui";
    signal?: AbortSignal;
  }): AsyncIterable<StreamItem>;
}

type StreamItem =
  | { kind: "event"; event: CanonicalEvent }
  | { kind: "heartbeat"; timestamp: string }
  | { kind: "control"; control: ControlFrame }
  | { kind: "error"; error: StreamError }
  | { kind: "closed"; reason: string };
```

Python 对应：

```python
async for item in client.stream(run_id, after=last_sequence):
    ...
```

Node 对应：

```ts
for await (const item of client.stream(runId, { after })) {
  ...
}
```

### 10.2 状态机

```text
IDLE → CONNECTING → STREAMING → CLOSED
                │         │
                │         ├─ 断线 → RECONNECTING → STREAMING
                │         ├─ 410 → RESYNCING → STREAMING
                │         └─ 终态 → CLOSED
                └─ 401 → AUTH_REFRESHING → CONNECTING
```

状态：

| 状态 | 行为 |
|---|---|
| `CONNECTING` | 建立传输，发送 `after` |
| `STREAMING` | 消费事件，更新游标 |
| `RECONNECTING` | 指数退避，保留游标 |
| `RESYNCING` | 拉快照，重建游标 |
| `AUTH_REFRESHING` | 刷新 token 后重连 |
| `CLOSED` | 终态或主动关闭 |

### 10.3 重连算法

```text
after = snapshot.lastSequence or 0
seenTerminal = false

loop:
  connect(after)
  for item in stream:
    if event:
      if event.sequence <= after: continue
      if seen(event.eventId): continue
      apply(event)
      after = event.sequence
      if terminal(event): seenTerminal = true
  if seenTerminal: break
  snapshot = GET /runs/{id}
  if terminal(snapshot.status): 
    replay events after
    break
  sleep(backoff)
```

规则：

- 重连只拉事件，不重跑工具。
- `after` 必须来自最后成功应用的事件。
- 收到 `RESYNC_REQUIRED` 时先拉快照，不盲目从 0 重放。
- 收到 401 时先走宿主接入的刷新流程，再重连。
- 收到 403/404 时停止重连并显示错误。
- 终态事件后不再重连。

### 10.4 UI 渲染

- 事件消费与渲染解耦：
  - `message.delta` 只追加到内存 buffer；
  - 每 50ms 或 `requestAnimationFrame` flush 一次；
  - 流式期间渲染纯文本，终态再渲染 Markdown；
  - 只更新受影响的消息/DOM 节点；
  - 用户不在底部时不自动滚动；
  - 工具/审批/产物按 ID 局部更新，不重建整个消息列表。
- `aria-live` 使用 `polite`，避免每个 Token 触发朗读。
- 尊重 `prefers-reduced-motion`。

### 10.5 错误

| 状态 | 行为 |
|---|---|
| 401 | 刷新/重新登录后重连 |
| 403 | 停止，显示无权限 |
| 404 | 停止，Run 不存在 |
| 410 | Resync |
| 429 | 退避重连 |
| 5xx | 退避重连 |
| `BACKPRESSURE` | 立即重连，带最新 `after` |
| 网络断开 | 指数退避，先查快照 |

---

## 11. 服务端 StreamSession

### 11.1 Event Bus

- Runtime 产生事件时调用 `append(runId, type, payload)`。
- Event Bus 负责：
  - 分配 `sequence`；
  - 生成 `eventId`；
  - 持久化到 Replay Store；
  - 通知该 Run 的活跃 StreamSession。
- 持久化成功后才通知；通知失败不影响已入库事件。

### 11.2 Replay Store

- 支持 `eventsAfter(runId, after, limit)`。
- 事件按 `sequence` 索引。
- 多实例共享同一存储（JDBC/Redis/对象存储 + 索引）。
- 保留策略：
  - 默认 24h；
  - 超过保留窗口返回 `RESYNC_REQUIRED`；
  - 归档不删除审计记录。

### 11.3 StreamSession

每个订阅维护：

```text
runId
after
transport
format
buffer
state
lastHeartbeat
```

行为：

- 连接时先重放 `after` 之后的事件。
- 重放完成后切换到实时推送。
- 实时推送与重放之间不能出现空洞：
  - 先订阅事件总线，再重放，再按 `sequence` 去重合并；
  - 或持有读锁完成“取快照 + 订阅”。
- 终态事件发送后关闭。
- 客户端断开时释放资源。

### 11.4 事件驱动，不轮询

服务端必须：

- 事件追加时唤醒对应 Run 的 StreamSession；
- 空闲时不查库；
- 多实例通过共享通知（Postgres `LISTEN/NOTIFY`、Redis Pub/Sub、消息队列）唤醒；
- 轮询只作为兜底，间隔 ≥ 500ms，并带退避。

禁止：

- 每个连接一个线程 + `Thread.sleep(100)` 的固定轮询；
- 每连接固定 10 QPS 的数据库查询；
- 无界线程池。

### 11.5 背压

- 每个 StreamSession 设置：
  - `maxBufferedEvents`（默认 512）；
  - `maxBufferedBytes`（默认 4 MiB）。
- 超过阈值：
  - 发送 `stream.overflow` / `BACKPRESSURE`；
  - 关闭连接（WS 1013 / SSE 正常关闭后客户端重连）；
  - 不丢弃已持久化事件；
  - 不阻塞 Runtime。
- 慢消费者不能拖垮其他订阅。

### 11.6 多实例

- Run 和事件必须共享存储。
- 任意实例都能：
  - 查询 Run 快照；
  - 按 `after` 重放；
  - 订阅实时事件（通过共享通知）。
- 不支持“只存在进程内存”的事件流用于多实例。
- 本地内存只作为缓存，不作为唯一来源。

### 11.7 保留与清理

- 终态 Run 的事件按保留策略归档。
- 删除前确保：
  - 审计要求满足；
  - 会话历史已归档；
  - 客户端可通过快照恢复。
- 清理任务不能阻塞 Event Bus。

### 11.8 可观测性

指标：

- 活跃 StreamSession 数；
- 每个 Run 的订阅数；
- 重放事件数/延迟；
- 心跳发送数；
- 背压断开次数；
- 重连次数；
- Resync 次数；
- 事件追加到推送的延迟；
- 各 transport 的错误率。

日志：

- 不记录 token、payload 明文、完整事件内容；
- 记录 `runId`、`sequence`、`type`、`transport`、`errorCode`；
- traceId 贯通 Runtime、StreamSession、Transport。

---

## 12. 安全

- 认证与宿主接入协议一致：Cookie / Bearer / 自定义 Header / embed token。
- WebSocket：
  - 同源 Cookie 优先；
  - 跨域使用一次性 ticket；
  - 不允许长期 token 放 query；
  - 校验 Origin。
- 订阅前校验：
  - Actor 是否可访问 Run；
  - 租户是否一致；
  - embed session 是否绑定该 Run/Session。
- 重放同样校验权限。
- 事件脱敏：
  - 持久化前脱敏；
  - 发送前再次按 feature/权限过滤；
  - `security.*` 等内部事件不公开。
- 限制：
  - 事件大小；
  - JSON 嵌套深度；
  - 每租户订阅数；
  - 每连接订阅数；
  - 重放频率。
- 不返回跨租户数据。
- SSE 不返回 `Set-Cookie`；WebSocket 不在握手响应中泄露内部信息。

---

## 13. 配置

```yaml
super-agent:
  streaming:
    enabled: true
    protocol-version: 1
    transports: [websocket, sse, ndjson]
    preferred: sse
    format: canonical
    formats: [canonical, openai-responses, anthropic-messages, vercel-ai-sdk, ag-ui]
    heartbeat: 15s
    idle-timeout: 10m
    replay:
      enabled: true
      retention: 24h
      max-events-per-batch: 256
      max-events-per-response: 1000
    backpressure:
      max-buffered-events: 512
      max-buffered-bytes: 4MB
      disconnect-on-overflow: true
    sse:
      enabled: true
      retry: 2s
      heartbeat: 15s
    ndjson:
      enabled: true
    websocket:
      enabled: false
      path: /stream
      ticket-path: /stream-tickets
      auth: cookie | ticket | first-message
      ticket-ttl: 60s
    grpc:
      enabled: false
```

兼容映射：

- 旧的 `super-agent.api.stream: sse` 等价于 `streaming.transports: [sse]`。
- 旧的 `GET /runs/{id}/events?stream=true` 继续可用。
- 旧的 `Accept: text/event-stream` 继续可用。

`/bootstrap` 返回 `streaming` 能力，客户端按能力选择。

---

## 14. 语言实现指南

### 14.1 Java

- 内部事件：`Flow.Publisher<AgentEvent>` 或事件总线。
- SSE：WebFlux `Flux<ServerSentEvent<AgentEvent>>`，或异步 Servlet `SseEmitter`。
- 线程：
  - 虚拟线程（Java 21）或异步 Servlet；
  - 不使用每连接线程 + 固定轮询。
- 多实例：
  - 共享 SessionStore/ReplayStore；
  - `LISTEN/NOTIFY`、Redis、消息队列通知。
- 背压：Reactive Streams `request(n)` 或显式缓冲上限。
- 对外 API：
  - `Publisher<AgentEvent> stream(runId, after)`；
  - SSE/NDJSON/WS 作为 adapter。

### 14.2 Python

- 内部：`AsyncIterator[AgentEvent]`。
- 缓冲：`asyncio.Queue(maxsize=...)`，满时断开或等待。
- HTTP：
  - FastAPI/Starlette `StreamingResponse`；
  - 或 `sse-starlette`；
  - `Content-Type`、`Cache-Control`、`X-Accel-Buffering` 按协议设置。
- 序列化：`orjson`。
- 事件模型：Pydantic v2。
- WebSocket：`websockets` / FastAPI WebSocket。
- 部署：Uvicorn/Granian，关闭 SSE 压缩。
- 对外 API：

```python
async for event in client.stream(run_id, after=last_sequence):
    ...
```

### 14.3 Node.js

- 内部：`AsyncIterable<AgentEvent>` / `ReadableStream`。
- 缓冲：`ReadableStream` 的 `highWaterMark`，或 `await drain`。
- HTTP：
  - Hono `streamSSE`；
  - Express/Fastify `reply.raw`；
  - 设置 SSE/NDJSON 头并逐帧 flush。
- 解析外部流：`eventsource-parser`。
- WebSocket：`ws` / `uWebSockets.js`。
- 对外 API：

```ts
for await (const event of client.stream(runId, { after: lastSequence })) {
  ...
}
```

### 14.4 共同要求

- 事件模型用 JSON Schema/类型定义，三语言一致。
- 不允许把 HTTP 细节泄露到 SDK 公共 API；HTTP 只是 `HttpTransport` adapter。
- 三语言都必须支持：
  - `after` 重放；
  - 终态；
  - 去重；
  - 心跳；
  - 背压；
  - 错误码。
- 三语言 conformance fixture 必须一致。

---

## 15. 兼容与迁移

- `AgentEvent` 现有字段与 Canonical Event 一一对应；当前 Runtime 使用 `schemaVersion: 2`，实现必须兼容 `schemaVersion: 1`。
- 现有 REST 端点保留：
  - `POST /runs`
  - `GET /runs/{id}`
  - `GET /runs/{id}/events?after=`
  - `GET /runs/{id}/events?after=&stream=true`
- 新增可选参数：
  - `transport=sse|ndjson`
  - `format=canonical|...`
- 现有 Web Chat 的 `parseEventStream` 迁移为 `SseTransport`，行为不变。
- 旧的 `api.stream: sse` 映射到新配置。
- `streamingProtocolVersion` 与 `schemaVersion` 独立演进。
- 新增事件类型必须向后兼容；删除/重命名必须升 major。

---

## 16. 测试与 Conformance

### 16.1 Fixture

提供语言无关 fixture：

```text
fixtures/
  stream-basic.jsonl
  stream-tool-approval.jsonl
  stream-artifact.jsonl
  stream-terminal-failure.jsonl
  stream-disconnect.jsonl
```

每个 fixture 是一组 Canonical Event，按 `sequence` 排序。

### 16.2 跨传输一致性

同一 fixture 分别通过：

- SSE
- NDJSON
- WebSocket
- gRPC（如启用）

回放，断言：

- 事件数量一致；
- `eventId/sequence/type/payload` 一致；
- 终态一致；
- 客户端最终状态一致。

### 16.3 断线与重放

- 在每个 `sequence` 位置断开，重连后不丢事件、不重复应用。
- `after` 早于保留窗口 → `RESYNC_REQUIRED`。
- 慢消费者 → `BACKPRESSURE` → 重连成功。
- 终态后重连 → 立即结束，不重新执行。

### 16.4 工具幂等

- 断线重连不得重复触发工具。
- 重放只返回历史事件。
- 审批状态在重连后正确恢复。

### 16.5 格式适配

- OpenAI/Anthropic/AI SDK/AG-UI fixture → Canonical；
- 断言 `message.delta`、`tool.*`、`run.completed` 映射正确；
- 断言不丢失 `runId/sequence`。

### 16.6 安全

- 未授权订阅被拒绝；
- 跨租户重放被拒绝；
- WebSocket Origin 校验；
- ticket 过期/重放失败；
- token 不出现在 URL；
- 事件脱敏；
- 事件大小/深度限制。

### 16.7 浏览器

- SSE 流式渲染；
- 断线重连；
- 401 刷新后重连；
- 背压重连；
- 不重复工具；
- 滚动/批处理/终态渲染。

---

## 17. 实施计划

### Phase 0：协议定稿（本文档）

- 确认 Canonical Event、传输契约、格式映射、配置和测试矩阵。

### Phase 1：Canonical Event + Replay + SSE

- Java Event Bus、Replay Store、StreamSession；
- 去掉每连接 100ms 轮询；
- SSE adapter；
- 前端 `StreamClient` + `SseTransport`；
- 前端 delta 批处理和局部渲染。

### Phase 2：NDJSON + WebSocket + Ticket

- NDJSON adapter；
- WebSocket adapter、ticket 认证、Origin 校验；
- 前端 `NdjsonTransport` / `WebSocketTransport`；
- 背压和关闭码。

### Phase 3：格式适配

- OpenAI Responses；
- Anthropic Messages；
- Vercel AI SDK；
- AG-UI；
- 扩展事件注册。

### Phase 4：Python/Node SDK

- Python `async for` + `AsyncIterator`；
- Node `for await` + `ReadableStream`；
- 各自实现 SSE/NDJSON/WS adapter；
- 与 Java 共用 fixture 和 conformance 测试。

### Phase 5：多实例与可观测性

- 共享通知；
- 指标、追踪、背压阈值；
- Resync 和保留策略。

---

## 18. 验收清单

### 协议

- [ ] Canonical Event JSON Schema 通过校验。
- [ ] 事件类型和 payload 注册表完整。
- [ ] `after` 重放语义明确。
- [ ] 终态、心跳、控制帧、错误帧明确。

### 传输

- [ ] SSE 分帧、心跳、代理配置、错误关闭符合契约。
- [ ] NDJSON 一行一帧、控制帧、flush 符合契约。
- [ ] WebSocket ticket、订阅、关闭码、Origin 校验符合契约。
- [ ] gRPC（如启用）与 Canonical Event 等价。

### 客户端

- [ ] 断线重连不丢事件、不重复应用。
- [ ] 不重跑工具。
- [ ] 401 刷新后可恢复。
- [ ] 410 可 Resync。
- [ ] UI 批处理渲染，长回答不卡顿。

### 服务端

- [ ] 事件追加时推送，空闲不轮询。
- [ ] 多实例可重放和实时订阅。
- [ ] 背压不丢持久事件。
- [ ] 终态后关闭。
- [ ] 保留窗口和 Resync。

### 多语言

- [ ] Java/Python/Node 通过同一 fixture。
- [ ] 三语言流式 API 均为原生 async iterator / Publisher。
- [ ] 三语言 SDK 公共 API 不绑定 HTTP 细节。
- [ ] 格式适配在服务端完成，客户端只消费 Canonical Event。

### 安全

- [ ] 订阅和重放均校验 Actor/租户/Run。
- [ ] WebSocket ticket 一次性、短时、绑定 Origin。
- [ ] token 不出现在 URL。
- [ ] 事件脱敏、大小限制、速率限制。

---

## 19. 已确定决策

| 决策 | 结论 |
|---|---|
| 内部事件模型 | Canonical Event |
| 浏览器默认传输 | SSE |
| 双向控制传输 | WebSocket（可选） |
| 受限代理传输 | NDJSON |
| 服务间传输 | gRPC（可选） |
| 外部格式 | 通过 Format Adapter 映射 |
| 重连语义 | `after=lastSequence` 重放 |
| 工具执行 | 重连不重跑 |
| 多实例 | 共享 Replay Store + 通知 |
| Java 轮询 | 替换为事件驱动推送 |
| Python/Node API | 原生 async iterator / ReadableStream |
| 协议版本 | `streamingProtocolVersion: 1` |
| 事件信封 | `schemaVersion: 2`（兼容 1） |