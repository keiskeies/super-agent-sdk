# Super Agent SDK 完整设计文档

> 文档状态：可评审设计稿  
> 设计日期：2026-11-24  
> 目标版本：v1.0  
> 首要落地场景：Spring Boot 测试平台；Java、Python、Node.js 三语言对等支持  
> 配置协议版本：`1.1`

## 1. 设计结论

你的想法可以落地，而且应该落地为一个“配置驱动的 Agent 装配与运行时”，而不是简单的提示词管理工具。

核心目标是：

> 普通应用引入 SDK 或 Spring Boot Starter，在一份配置中声明模型、主 Agent、模块子 Agent、Skills、MCP 和业务 Powers；SDK 自动完成校验、依赖解析、工具注册、权限收口、会话运行和 API 暴露。

但必须明确一条边界：**配置能够自动装配已经存在的能力，不能仅凭一段 `description` 凭空产生业务实现。** Powers 必须绑定到 HTTP 接口、Spring Bean、MCP 工具或工作流；Skills 是执行方法说明；MCP 是外部能力协议。SDK 负责把它们标准化并交给 Agent 使用。

本设计采用以下关键决策：

1. **协议优先，三语言对等。** Java、Python、Node.js 都提供一等 SDK；统一配置 Schema、任务/事件协议和一致性测试。各语言可原生嵌入，也可连接版本锁定的本地 Worker 或远程 Runtime。
2. **配置协议语言无关。** 使用 YAML 表达、JSON Schema 约束，内部编译为统一的 `CompiledAgentGraph`。Java、Python、Node.js 使用同一份配置和错误语义。
3. **主 Agent 是 Supervisor，子 Agent 是受约束的领域执行者。** 子 Agent 自动成为一种可路由工具，但拥有独立上下文、工具白名单、轮次和预算。
4. **配置只声明，宿主执行。** 模型不能直接访问数据库、文件、Shell 或业务服务；所有副作用通过 Tool Gateway 和权限策略执行。
5. **默认安全关闭。** 未显式启用的能力不注册；写操作默认审批；没有可用审批器时拒绝执行，而不是自动放行。
6. **生产接口和会话内嵌能力分开。** SDK 既可嵌入 Java/Python/Node 应用，也可通过统一 REST/SSE/WebSocket 服务暴露给前端或其他应用。
7. **核心能力对等，高级能力按矩阵开放。** 会话、工具、子 Agent、MCP、Skills、审批、取消和恢复必须在三语言行为一致；插件、扫描、特殊模型能力可以按 Provider 和宿主能力逐步开放，但必须明确返回 `UNSUPPORTED_CAPABILITY`，不能静默降级。

---

## 2. 需求理解与范围

### 2.1 用户原始需求

用户希望在自己的 API/UI 测试平台中配置类似以下内容：

- 多模型注册、模型别名选择、思考等级和授权模式；
- 一段主 Agent 提示词；
- 若干业务 Powers，例如创建测试流程；
- API 测试子 Agent；
- UI 测试子 Agent；
- 每个子 Agent 独立配置 Skills、MCP 和 Powers；
- 配置后自动注册主 Agent、子 Agent 和相关能力。

用户还希望支持 `npm/pip install` 或 Maven/Gradle 依赖方式。

### 2.2 目标能力

引入依赖并完成最少配置后，宿主应用应获得：

- 一个可运行的主 Agent；
- 按配置自动注册的模块子 Agent；
- 主子 Agent 的自动委派、结果汇总和终止控制；
- 统一模型适配、流式输出和用量统计；
- 业务工具自动生成 Schema 并暴露给模型；
- MCP 自动连接、工具发现和命名空间隔离；
- Skills 渐进式加载；
- 会话、事件流、取消、审批和恢复；
- 多租户身份传递、权限校验、审计和脱敏；
- Java/Spring Boot、Python、Node.js 的嵌入与 Worker 接入；
- Web Chat、iframe/自定义窗口和统一 REST/SSE/WebSocket；
- 可配置初始化参数、localStorage 和任意业务上下文字段；
- 配置诊断、能力图谱和启动失败原因。

### 2.3 非目标

v1 明确不包含：

- 不内置通用文件修改、Shell 执行或任意代码执行工具；
- 不自动下载并运行未经审核的远程 MCP、Skills 或插件；
- 不承诺仅靠 YAML 生成业务接口或完整 UI 自动化脚本；
- 不把数据库直接作为模型上下文的默认数据源；
- 不实现自有模型训练、向量数据库或模型推理服务；
- 不实现跨语言共享同一 JVM/Node/Python 进程；
- 不在 v1 实现完整插件市场和组织管理控制台；
- 不保证外部工具调用天然支持回滚，尤其是跨系统写操作。

### 2.4 成功标准

一个测试平台在不编写 Agent 编排代码的情况下，仅增加依赖、配置和可选工具接口，即可完成：

1. 启动时自动生成“1 个主 Agent + 2 个子 Agent”的能力图谱；
2. 用户输入“为项目 P100 创建登录 API 和对应 UI 测试流程”；
3. 主 Agent 将 API 工作委派给 `api-agent`，将 UI 工作委派给 `ui-agent`；
4. 子 Agent 只能访问各自被授权的 Powers、MCP 和 Skills；
5. 主 Agent 调用 `case-list-create` 汇总创建测试流程；
6. 每一步工具调用、审批、参数摘要、结果和用量可审计；
7. 任意写操作都经过业务身份校验，模型 API Key 不出现在上下文、日志或前端；
8. 超时、重复请求、子 Agent 失败和外部服务不可用均有明确行为。

---

## 3. 官方 SDK 调研结论

### 3.1 可借鉴的运行时形态

官方 Agent SDK 将应用接口与 Agent 运行时分开：应用负责任务输入、选项、事件消费和控制指令，运行时负责任务规划、模型通信、上下文、会话和工具执行。TypeScript/Python SDK 内置兼容 CLI，Java SDK 首次启动时下载、校验并缓存版本锁定的 CLI。SDK 与 CLI 默认通过本地双向通道通信。

这对本项目的启示是：

- 宿主 API 与 Agent 执行内核必须分离；
- 配置编译、模型调用、工具执行、权限判断不能混在 Controller 中；
- 启动初始化和任务执行必须分离，启动失败不能伪装成普通 Agent 回答；
- 消息事件和控制响应需要稳定关联 ID；
- 模型只提出工具调用，实际执行一定由运行时或宿主能力网关完成；
- 本地执行不代表模型数据没有离开本机，提示词和上下文仍会发送给模型服务。

### 3.2 值得吸收的产品能力

官方文档覆盖了以下生产级能力：

- 单次任务、多轮对话、异步消息流和增量输出；
- 工作目录、持久会话、恢复、派生和外置存储；
- 文件快照、检查点和记忆；
- 自定义工具、进程内/外部 MCP、Subagents、Skills 和 Plugins；
- 系统提示词、工具白名单、权限模式、审批和 Hooks；
- 模型选择、成本与用量；
- 错误分类、排障和语言 API 参考。

本项目吸收其能力分层，但不复制其认证、计费和托管 CLI 机制。

### 3.3 不能直接照搬的部分

- 官方模型服务、PAT、Service Account 和 Credits 体系属于特定平台，不是通用 SDK 的基础。
- Java 首次联网下载 CLI 不适合作为离线 Spring Boot 服务的默认交付方式。
- 官方三语言能力并不完全一致，不能通过薄包装承诺完全对等。
- 文件/命令工具发生在运行时所在环境，`cwd`、凭证和权限都属于应用安全边界。
- 检查点能够恢复本地文件，但不能自动撤销已经发生的外部 HTTP、数据库或 UI 操作。
- 用量信息可能缺失，缺失不等于 0；Token 不能直接换算平台 Credits，请求级与会话累计值也不能重复累加。
- Hooks 和诊断信息适合扩展与排障，但不能替代权限网关和审计存储。

### 3.4 官方多语言形态与差异

| 项目 | TypeScript | Python | Java |
|---|---|---|---|
| 官方包 | `@qodercn-ai/qodercn-agent-sdk` | `qodercn-agent-sdk` | `cn.qoder.sdk:qodercn-agent-sdk` |
| 安装 | npm | pip | Maven/Gradle |
| 最低环境 | Node.js 18+ | Python 3.10+ | JRE 8+ |
| 单次任务 | `query()` | `query()` | `QoderClient.query()` |
| 多轮会话 | 异步输入流 | `QoderSDKClient` | `openSession()` / `QoderSession` |
| 输出消费 | 异步消息迭代 | 异步消息流 | 游标拉取或回调消费 |
| CLI 运行时 | 包内兼容运行时 | 包内兼容运行时 | 首次下载并校验后缓存 |

官方已经明确标注的语言差异包括：Java 暂不提供 Plugins、Agent 定义、代码安全扫描和用量查询；Java 子进程默认只继承部分环境变量；TypeScript/Python 与 Java 的流式事件类型化程度不同。因此本设计不会承诺“三个包名相同，所以能力天然相同”，而是先统一配置协议和测试向量，再逐项开放语言能力。

### 3.5 设计上的差异化

| 维度 | 官方 SDK 的典型形态 | Super Agent SDK 的目标形态 |
|---|---|---|
| 接入方式 | 代码中构造 Options、工具和 Agent 定义 | 配置优先，代码作为可选扩展 |
| 配置模型 | 内联设置、文件设置和分散扩展 | 单一配置入口，编译为统一能力图谱 |
| 业务能力 | 通用工具和 MCP | Powers 作为一等业务能力，可绑定 HTTP/Bean/MCP |
| 子 Agent | 可复用 Agent 定义 | 配置化 Supervisor + 领域子 Agent |
| 权限 | 工具白名单和审批 | 能力交集、租户鉴权、参数级审批和审计 |
| 宿主集成 | 应用调用 SDK | SDK + Spring Boot Starter + REST/SSE |
| 跨语言 | 多语言 API，能力存在差异 | Java/Python/Node 核心对等，协议、测试和错误语义同版交付 |

---

## 4. 术语与边界

| 术语 | 定义 |
|---|---|
| Host Application | 引入 SDK 的普通服务，例如 Spring Boot 测试平台 |
| Runtime | Agent 执行内核，负责模型循环、工具调度和状态推进 |
| Supervisor | 主 Agent，理解目标、选择子 Agent、汇总结果 |
| Subagent | 领域子 Agent，拥有独立系统提示词、上下文和受限工具集 |
| Power | 对模型暴露的一项业务能力，是语义化工具，不是提示词 |
| Tool | 模型可调用的执行单元，可由 Power、MCP、内置能力或委派产生 |
| Skill | 可复用的任务方法说明和可选资源，不直接等于可执行工具 |
| MCP Server | 通过 Model Context Protocol 提供工具、资源和提示词的外部能力 |
| Tool Gateway | 工具注册、鉴权、审批、执行、脱敏和审计的统一入口 |
| Session | 跨多轮对话的逻辑会话 |
| Run | 一次用户输入触发的一轮完整执行 |
| Turn | 一次模型请求及其工具调用序列 |
| Step | Run 中的最小可观测推进单元 |
| Actor | 实际发起请求的租户、用户和服务身份 |
| CompiledAgentGraph | 配置校验后生成的不可变运行图谱 |

### 4.1 四类能力不要混淆

- **Power 回答“能做什么业务操作”。** 例如创建 API、创建 UI 元素。
- **Skill 回答“这类任务应该怎么做”。** 例如 API 测试设计方法。
- **MCP 回答“如何连接外部能力”。** 例如 Playwright 浏览器能力。
- **Subagent 回答“由哪个专业角色完成”。** 例如 API 测试专家。

一个子 Agent 可以同时使用三者。它们是正交能力，不是互相替代的配置字段。

---

## 5. 总体架构

```text
┌──────────────────────────────────────────────────────────────────────┐
│                        Host Application                              │
│  Spring Boot / Node.js / Python                                       │
│                                                                      │
│  Controller / UI / Job / Message Consumer                            │
│             │                                                        │
│             ▼                                                        │
│  ┌──────────────────────┐   ┌────────────────────────────────────┐  │
│  │ SuperAgentClient     │   │ Spring Boot Auto Configuration     │  │
│  │ Java / TS / Python API│   │ Properties + Beans + REST/SSE      │  │
│  └──────────┬───────────┘   └────────────────┬───────────────────┘  │
└─────────────┼───────────────────────────────┼────────────────────────┘
              └──────────────┬────────────────┘
                             ▼
┌──────────────────────────────────────────────────────────────────────┐
│                       Super Agent Runtime                            │
│                                                                      │
│  Config Loader → Validator → Resolver → Compiler → Config Fingerprint │
│                                             │                        │
│                                             ▼                        │
│                                  CompiledAgentGraph                  │
│                                             │                        │
│  ┌────────────────┐  ┌───────────────────┐  ┌────────────────────┐  │
│  │ Agent Supervisor│→│ Subagent Registry │→ │ Delegation Router  │  │
│  └───────┬────────┘  └─────────┬─────────┘  └─────────┬──────────┘  │
│          │                    │                      │                │
│          └────────────────────┼──────────────────────┘                │
│                               ▼                                       │
│  ┌────────────────────────────────────────────────────────────────┐  │
│  │ Agent Loop: Plan → Model → Tool Request → Policy → Execute      │  │
│  └────────────────────────────┬───────────────────────────────────┘  │
│                               ▼                                       │
│  ┌────────────────┐  ┌──────────────────┐  ┌──────────────────────┐  │
│  │ Context Manager│  │ Session/Event Log│  │ Memory/Retrieval     │  │
│  └────────────────┘  └──────────────────┘  └──────────────────────┘  │
│                               │                                       │
│  ┌────────────────────────────▼───────────────────────────────────┐  │
│  │                      Tool Gateway                              │  │
│  │  Registry / AuthZ / Approval / Timeout / Retry / Redaction      │  │
│  └──────┬─────────────────┬──────────────────┬────────────────────┘  │
│         │                 │                  │                       │
│  ┌──────▼──────┐  ┌───────▼────────┐  ┌──────▼───────────────────┐  │
│  │ModelProvider│  │PowerHandler   │  │MCP Client / Skill Loader │  │
│  └──────┬──────┘  └───────┬────────┘  └──────┬───────────────────┘  │
└─────────┼─────────────────┼──────────────────┼────────────────────────┘
          ▼                 ▼                  ▼
   OpenAI-compatible   HTTP / Spring Bean   stdio / HTTP / In-process
   Anthropic / local   existing business    Playwright / internal MCP
   custom SPI          services
```

### 5.1 部署与进程模型

Runtime 不绑定单一语言或单进程，支持四种等价部署方式：

| 模式 | Java | Python | Node.js | 适用场景 |
|---|---|---|---|---|
| `native` | JVM 进程内 | Python 进程内/异步任务 | Node.js 进程内 | 低延迟、同进程工具、Serverless |
| `local-worker` | stdio JSON-RPC | stdio JSON-RPC | stdio JSON-RPC | 语言隔离、依赖隔离、桌面/CI |
| `sidecar` | HTTP/SSE 或 WebSocket | 同左 | 同左 | 容器 Sidecar、独立扩缩容 |
| `remote` | mTLS/OAuth + HTTPS | 同左 | 同左 | 集中式 Runtime、多应用共享 |

部署配置：

```yaml
deployment:
  mode: sidecar
  transport: http-sse
  endpoint: http://127.0.0.1:8081
  callback:
    mode: websocket
    url: ws://127.0.0.1:8081/callback
    auth:
      type: mtls
```

`callback.mode` 支持 `in-process`、`websocket`、`webhook`。SSE 是单向事件流，不能承载 Runtime → Host 的工具回调；使用 SSE 时必须同时建立 WebSocket 控制通道或签名 Webhook。纯 SSE 且没有回调通道时，只能使用 Runtime 内部 HTTP/MCP 工具，不能注册宿主 Power，启动时应返回 `HOST_CALLBACK_REQUIRED`。

四种模式共享同一配置、任务、事件、错误和权限语义。切换部署模式不改变业务 API。

- `native` 适合 Spring Boot、FastAPI、Express、NestJS 等宿主；
- `local-worker` 只监听 stdin/stdout，不开放网络端口；
- `sidecar/remote` 使用 HTTP/SSE 或 WebSocket，必须认证、限流和租户隔离；
- Worker 版本与 SDK 锁定，启动时进行能力握手；
- Worker 不自动下载，镜像/Wheel/JAR 由部署流程提供；
- MCP Server 是独立能力，某些 MCP 仍需要自己的运行时，与 Agent Worker 无关。

### 5.2 三语言 SDK 形态

```text
Java SDK ─┐
Python SDK ─┼─→ 统一 Client Contract ─→ Native Runtime / Local Worker / Remote Runtime
Node SDK ─┘             │
                        └─→ Config / Task / Event / Tool / Error Protocol
```

三语言对外概念一致：

- `start()` 创建 Run；
- `stream()` 获取异步事件；
- `send()` 追加多轮输入；
- `cancel()` 取消；
- `approve()/reject()` 处理审批；
- `resume()` 恢复；
- `close()` 释放资源。

语言差异只体现在语法：

| 能力 | Java | Python | Node.js |
|---|---|---|---|
| 单次任务 | `client.query()` | `await client.query()` | `for await (const event of client.query())` |
| 多轮会话 | `openSession()` / `MessageStream` | `async with client.session()` | `AsyncIterable<AgentEvent>` |
| 事件消费 | 回调或流 | `async for` | `for await` |
| 工具注册 | `PowerHandler` | `@power` / callable | `power()` / handler |
| 取消 | `CancellationToken` | `asyncio.CancelledError` | `AbortSignal` |
| 配置 | YAML + `SuperAgentProperties` | YAML + Pydantic model | YAML + Zod/JSON Schema |

### 5.3 语言能力矩阵

| 能力 | Java | Python | Node.js |
|---|---|---|---|
| 配置编译、主子 Agent、工具循环 | 必需 | 必需 | 必需 |
| 多模型、思考等级、授权模式 | 必需 | 必需 | 必需 |
| 会话、SSE、审批、取消、恢复 | 必需 | 必需 | 必需 |
| HTTP Power、MCP、Skills | 必需 | 必需 | 必需 |
| Native 模式 | 必需 | 必需 | 必需 |
| Local Worker 模式 | 必需 | 必需 | 必需 |
| Spring Boot Starter | 必需 | 不适用 | 不适用 |
| FastAPI/ASGI 集成 | 不适用 | 必需 | 不适用 |
| Express/NestJS 集成 | 不适用 | 不适用 | 必需 |
| 插件、扫描等高级能力 | 按矩阵 | 按矩阵 | 按矩阵 |

“必需”表示 v1 核心契约；高级能力未实现时必须明确报错，不能返回看似成功的空结果。

### 5.4 语言无关 Client IDL

三语言 SDK 由同一 IDL 生成类型和契约测试：

```text
client.initialize(config, options) -> ClientCapabilities
client.query(request: TaskRequest, options: QueryOptions) -> EventStream
client.start(request: TaskRequest, options: QueryOptions) -> RunHandle
client.subscribe(runId, after, options) -> EventStream
client.send(sessionId, input: UserInput, options) -> RunHandle
client.cancel(runId, reason) -> CancelResult
client.approve(approvalId, actionHash, reason) -> ApprovalResult
client.reject(approvalId, reason) -> ApprovalResult
client.resume(sessionId, options) -> EventStream
client.getRun(runId) -> Run
client.getUsage(runId) -> Usage
client.close(options) -> CloseResult
```

`TaskRequest` 固定包含：

```text
entryAgent, sessionId?, message, context, model?, thinking?,
authorizationMode?, attachmentIds?, metadata?, idempotencyKey?
```

`QueryOptions` 固定包含：

```text
signal/cancelToken, timeout, lastSequence, includePartialMessages,
disconnectPolicy, maxEvents, observer
```

生成规则：

- 方法名、参数语义、返回事件和错误码一致；
- 语言包只提供符合语言习惯的 AsyncIterator、AsyncIterable、MessageStream 封装；
- `cancelToken/AbortSignal/CancellationToken` 都映射到统一取消传播；
- 结构化类型由 JSON Schema 生成，禁止手写后产生字段漂移；
- 未支持的方法返回 `UNSUPPORTED_CAPABILITY`，不能返回空流伪装成功。

---

## 6. 模块与依赖设计

### 6.1 建议工程模块

```text
super-agent-sdk/
├── spec/                         # YAML/JSON Schema、任务与事件协议、错误码
├── conformance/                  # 三语言一致性测试向量
├── runtime/
│   ├── runtime-java/            # Java Native Runtime
│   ├── runtime-python/          # Python Native Runtime
│   ├── runtime-node/             # Node.js Native Runtime
│   ├── runtime-worker/           # 可锁版本的本地 Worker
│   └── runtime-contract/         # 调度、状态机、权限、幂等语义
├── providers/
│   ├── model-openai/
│   ├── model-anthropic/
│   ├── mcp/
│   ├── skills/
│   └── storage/
├── sdk-java/                     # Java Client + Spring Boot Starter
├── sdk-python/                   # Python Client + FastAPI/ASGI 集成
├── sdk-node/                     # Node.js Client + Express/NestJS 集成
├── api/                          # 可选 REST/SSE/WebSocket 服务
├── web/                          # Web Chat 与嵌入脚本
└── testkit/                      # Mock 模型、工具与故障注入
```

### 6.2 依赖方向

- 各语言 SDK 依赖 `spec` 和对应 Runtime Client；
- Runtime Client 只依赖协议模型和最小网络库；
- 模型协议、MCP、存储都通过各语言 Provider SPI 接入；
- Java Runtime 不依赖 Spring，Spring Starter 单独依赖 Runtime；
- Python Runtime 不依赖 FastAPI，ASGI 集成单独发布；
- Node Runtime 不依赖 Express/NestJS，框架适配单独发布；
- `api` 不依赖具体 UI；
- `testkit` 不进入生产运行依赖。

### 6.3 建议发布坐标

坐标仅为设计建议，发布前需确认命名和仓库所有权：

```xml
<dependency>
    <groupId>top.keiskei.superagent.sdk</groupId>
    <artifactId>super-agent-spring-boot-starter</artifactId>
    <version>${super-agent.version}</version>
</dependency>
```

```kotlin
implementation("top.keiskei.superagent.sdk:super-agent-spring-boot-starter:${superAgentVersion}")
```

仅需要嵌入 API、不需要 Spring 时：

```xml
<dependency>
    <groupId>top.keiskei.superagent.sdk</groupId>
    <artifactId>super-agent-core</artifactId>
    <version>${super-agent.version}</version>
</dependency>
```

三语言发布坐标：

```bash
npm install @super-agent/sdk
pip install super-agent-sdk
```

```xml
<dependency>
    <groupId>top.keiskei.superagent.sdk</groupId>
    <artifactId>super-agent-core</artifactId>
    <version>${super-agent.version}</version>
</dependency>
```

- TypeScript：`@super-agent/sdk`，可选 `@super-agent/runtime`
- Python：`super-agent-sdk`，可选 `super-agent-runtime`
- Java Core：`top.keiskei.superagent.sdk:super-agent-core`
- Java Starter：`top.keiskei.superagent.sdk:super-agent-spring-boot-starter`
- Local Worker：各语言可选安装，版本必须与 SDK 锁定

#### 6.3.1 各语言代码命名约定（必读）

**Java（已定稿）**

- groupId：`top.keiskei.superagent.sdk`
- 根包：`top.keiskei.superagent.sdk`，分层子包：
  - Core：`top.keiskei.superagent.sdk.core`
  - Spring Boot Starter：`top.keiskei.superagent.sdk.spring`
  - Spring Cloud Starter：`top.keiskei.superagent.sdk.cloud`
  - Model Provider：`top.keiskei.superagent.sdk.model.*`（如 `model.openai`）
  - 示例：`top.keiskei.superagent.example` / `top.keiskei.superagent.cloudexample`
- 域名 `top.keiskei` 为组织统一命名空间；新增 Java 模块必须沿用该前缀，禁止回归到其他根包。

**Python / Node（设计约定，发布前确认）**

- Python 包名：`super-agent-sdk`（PyPI），导入名 `super_agent`（下划线，不带 `top.keiskei` 前缀，保留简短导入路径）；SDK 内部模块按 `core`/`model`/`flow` 分层，包命名规则在对应语言设计文档定稿后补充到本节。
- TypeScript 包名：`@super-agent/sdk`；导入路径按源码目录组织。
- 三语言在配置协议、事件流、消息模型上保持字段级一致；仅包名/坐标按语言约定不同，任何语言新增代码前先查本节，避免命名漂移。

### 6.4 运行环境

| 组件 | v1 建议 |
|---|---|
| Java Core | JDK 11+ |
| Spring Boot Starter | JDK 17+，Spring Boot 3.x |
| TypeScript SDK | Node.js 20+ |
| Python SDK | Python 3.10+ |
| 模型协议 | 必须支持工具调用；纯文本模型不能作为 Agent 模型 |
| MCP | 协议版本与服务器协商，不在配置中硬编码单一版本 |
| 默认存储 | 内存仅用于开发；生产必须配置持久化 |

---

## 7. 配置协议设计

### 7.1 配置来源与优先级

v1 支持以下来源：

1. SDK 内置默认值；
2. 宿主应用主配置中的 `super-agent` 节点；
3. 配置中显式 `imports` 的外部文件；
4. 当前 profile 覆盖；
5. 宿主编程式覆盖；
6. 单次请求中明确允许的运行时覆盖。

合并优先级从低到高。安全字段只能**收紧**，不能通过 profile 或请求覆盖扩大权限。

#### 配置合并规则

1. **imports 解析。** v1 只允许 `classpath:` 和 `file:` 路径，不允许远程 URL。路径先规范化并解析符号链接，再按“规范路径 + 内容哈希”检测循环；重复但非循环的 diamond import 只加载一次。最大深度 16、最大文件数 64，超出即失败。imports 低于当前文件，当前文件中的同字段覆盖 imports。
2. **Map。** 默认按键递归合并；新文件中的标量替换旧值。
3. **List。** 默认整体替换。只有非安全能力列表（`powers`、`skills`、`mcps`、`subagents`、`tools.allow`）可显式使用 `$merge: append|prepend|replace`；其他列表不允许隐式追加。
4. **安全规则。** `security.permissions.rules` 和 `security.data-policy.deny` 只允许追加，不允许删除或放宽；同一 `match` 的效果只能沿 `allow → ask → deny` 变严。`network.allow-hosts`、`allow-cidrs` 和 `tools.allow` 默认替换，但覆盖后的集合不得引入低优先级配置中不存在的允许项。`limits` 和上下文/输出上限只能取更小值。
5. **校验方式。** Compiler 分别保留低优先级配置和最终配置，对每个安全字段计算机化 diff；无法证明单调收紧时拒绝启动，并输出字段路径和两侧值。不能依赖人工判断“应该更安全”。
6. **请求覆盖白名单。** 单次请求只能降低步数、时间和输出上限，缩减工具集合，或从预先授权的模型别名、思考等级和授权模式中选择；不能修改权限规则、网络白名单、Secret、Handler 地址和系统提示词。

### 7.2 配置编译生命周期

```text
读取主配置并递归合并 imports
  → 对最终合并结果做结构与 JSON Schema 校验
  → 解析非 Secret 占位符
  → 解析 Secret 引用
  → 对解析后的最终值再次做类型与范围校验
  → 注册并检查 Power / Skill / MCP / ModelProvider
  → 校验 Agent 引用和图结构
  → 计算能力交集
  → 生成 CompiledAgentGraph
  → 计算配置指纹
  → 预热必要资源
  → 发布 Ready 状态
```

原则：

- 启动时发现结构错误立即失败；
- 必须先完成 imports 合并和最终结构校验，再访问 Secret，避免无效配置触发不必要的密钥读取；
- 外部 MCP 可以延迟连接，但连接失败必须能在诊断页看到；
- 模型健康检查默认不发送真实推理请求，避免启动消耗费用；
- 每次 Run 记录配置指纹，保证问题可复现；
- 配置中的 Secret 解析后只保存在受限对象中，不进入诊断输出。

### 7.3 完整配置示例

以下示例直接采用用户提出的 API/UI 测试平台场景，并对原始字段做规范化：

```yaml
super-agent:
  enabled: true
  schema-version: 1.1
  name: test-platform-agent
  default-entry-agent: supervisor

  models:
    default:
      provider: openai-compatible
      source: inline
      id: ${TEST_PLATFORM_MODEL_NAME}
      base-url: ${TEST_PLATFORM_MODEL_BASE_URL}
      api-key:
        secret-ref:
          provider: env
          key: TEST_PLATFORM_MODEL_API_KEY
      connect-timeout: 10s
      read-timeout: 120s
      sampling:
        temperature: 0.2
        top-p: 0.3
        max-output-tokens: 4096
      capabilities:
        tool-calling: true
        streaming: true
        thinking-levels: [off, low, medium, high]

    fast:
      extend: default
      id: ${TEST_PLATFORM_FAST_MODEL_NAME}
      sampling:
        temperature: 0.1
        max-output-tokens: 2048
      capabilities:
        thinking-levels: [off, low]

    deep:
      extend: default
      id: ${TEST_PLATFORM_DEEP_MODEL_NAME}
      sampling:
        temperature: 0.3
        max-output-tokens: 8192
      capabilities:
        thinking-levels: [medium, high]

  model-selection:
    default: default
    allow-request-override: true
    options: [default, fast, deep]

  thinking:
    default: medium
    allow-request-override: true
    options: [off, low, medium, high]

  failover:
    enabled: false
    routes:
      default: [fast]
      deep: [default]

  authorization:
    default: controlled
    allow-request-override: true
    modes:
      read-only:
        description: 只允许只读工具，拒绝所有写操作
      controlled:
        description: 写操作需要审批
      auto-approved:
        description: 预授权写操作，仅服务端角色和资源策略允许时生效

  agents:
    supervisor:
      description: 测试平台主 Agent，负责理解目标、委派模块任务和汇总结果
      is-entry: true
      prompt:
        mode: extend
        content: |
          你是测试平台的主 Agent。
          理解用户目标后，将 API 测试任务委派给 api-agent，
          将 UI 测试任务委派给 ui-agent。
          汇总子 Agent 的结果，并在业务操作完成后给出可验证的结论。
          不要编造接口、项目、测试用例或执行结果。
      subagents: [api-agent, ui-agent]
      powers: [case-list-create]
      tools:
        allow:
          - power:case-list-create
          - agent:api-agent
          - agent:ui-agent

  retrieval:
    enabled: false
    top-k: 5
    similarity-threshold: 0.3

  deployment:
    mode: native
    transport: in-process
    endpoint: null
    callback:
      mode: in-process
      url: null

  runtime:
    max-steps: 32
    timeout: 180s
    max-parallel-tool-calls: 3
    max-delegation-depth: 2
    idempotency-retention: 24h
    context:
      max-input-tokens: 24000
      compaction-threshold: 0.8

  storage:
    type: memory

  observability:
    tracing: true
    expose-internal-events: false

  security:
    network:
      allow-hosts: ["${TEST_PLATFORM_INTERNAL_HOST}", "${TEST_PLATFORM_MODEL_HOST}"]
      allow-cidrs: []
      allowed-ports: [443, 8080]
      deny-private-networks: true
      redirects: deny
    permissions:
      default: ask
      rules:
        - match:
            tools: ["power:case-list-create", "power:api-create", "power:ui-create"]
          effect: ask
        - match:
            tools: ["agent:api-agent", "agent:ui-agent"]
          effect: allow
    approval:
      timeout: 60s
      on-timeout: deny

  skills:
    api-testing:
      path: classpath:skills/api-testing/SKILL.md
      enabled: true

  mcps:
    playwright:
      enabled: true
      trust: trusted-preinstalled
      transport: stdio
      # 可执行文件由部署环境预安装并锁定版本，不在运行时临时下载。
      command: playwright-mcp
      args: []
      env:
        PLAYWRIGHT_MCP_OUTPUT_MODE: file
      startup-timeout: 20s
      request-timeout: 60s
      allowed-tools:
        - browser_navigate
        - browser_snapshot
        - browser_click
        - browser_type

  powers:
    api-create:
      description: 在指定项目中创建 API 测试定义
      input-schema:
        type: object
        additionalProperties: false
        required: [project-id, name]
        properties:
          project-id:
            type: string
            description: 项目 ID
          name:
            type: string
            description: 接口名称
          method:
            type: string
            enum: [GET, POST, PUT, PATCH, DELETE]
          path:
            type: string
      handler:
        type: http
        method: POST
        url: ${TEST_PLATFORM_INTERNAL_URL}/internal/agent-tools/api-create
        auth:
          type: service
          credential:
            secret-ref:
              provider: env
              key: TEST_PLATFORM_SERVICE_TOKEN
      policy:
        side-effect: write
        idempotent: true
        idempotency-scope: [project-id, name]
        approval: ask
        compensation: manual
        retry: on-transient
        timeout: 20s

    ui-create:
      description: 根据真实页面信息创建 UI 元素测试定义
      input-schema:
        type: object
        additionalProperties: false
        required: [project-id, name, page-url, selector]
        properties:
          project-id:
            type: string
          name:
            type: string
          page-url:
            type: string
            format: uri
          selector:
            type: string
      handler:
        type: http
        method: POST
        url: ${TEST_PLATFORM_INTERNAL_URL}/internal/agent-tools/ui-create
        auth:
          type: service
          credential:
            secret-ref:
              provider: env
              key: TEST_PLATFORM_SERVICE_TOKEN
      policy:
        side-effect: write
        idempotent: false
        approval: ask
        compensation: manual
        retry: never
        timeout: 20s

    case-list-create:
      description: 根据 API 与 UI 测试设计创建完整测试流程
      input-schema:
        type: object
        additionalProperties: false
        required: [project-id, api-list, ui-list]
        properties:
          project-id:
            type: string
            description: 项目 ID
          api-list:
            type: array
            description: 已创建的 API 测试列表
            items:
              type: object
              additionalProperties: false
          ui-list:
            type: array
            description: 已创建的 UI 测试列表
            items:
              type: object
              additionalProperties: false
      handler:
        type: http
        method: POST
        url: ${TEST_PLATFORM_INTERNAL_URL}/internal/agent-tools/case-list-create
        auth:
          type: service
          credential:
            secret-ref:
              provider: env
              key: TEST_PLATFORM_SERVICE_TOKEN
      policy:
        side-effect: write
        idempotent: true
        approval: ask
        compensation: manual
        retry: on-transient
        timeout: 20s

  subagents:
    api-agent:
      description: API 测试模块子 Agent，负责 API 创建、接口分析和 API 测试设计
      enabled: true
      model: inherit
      prompt:
        mode: replace
        content: |
          你是 API 测试专家。
          只处理 API 测试相关任务，验证项目权限和参数完整性。
          使用 api-testing Skill 设计测试，通过 api-create 创建结果。
          不要执行 UI 操作，不要声称执行了未调用的接口。
      skills: [api-testing]
      powers: [api-create]
      tools:
        allow: ["power:api-create"]
        deny: ["mcp:*", "agent:*"]
      limits:
        max-steps: 16
        timeout: 90s
        max-output-tokens: 2048
      context:
        mode: isolated
        memory-scope: [project]
      output-schema:
        type: object
        required: [created, summary, artifacts]
        properties:
          created:
            type: boolean
          summary:
            type: string
          artifacts:
            type: array
            items:
              type: object
              additionalProperties: false

    ui-agent:
      description: UI 测试模块子 Agent，负责 UI 元素识别、页面操作和 UI 测试设计
      enabled: true
      model: inherit
      prompt:
        mode: replace
        content: |
          你是 UI 测试专家。
          使用 Playwright MCP 检查页面并创建 UI 元素。
          必须基于真实页面快照和操作结果，不得猜测选择器。
      mcps: [playwright]
      powers: [ui-create]
      tools:
        allow: ["power:ui-create", "mcp:playwright/*"]
        deny: ["agent:*"]
      limits:
        max-steps: 20
        timeout: 120s
      context:
        mode: isolated
        memory-scope: [project]
      output-schema:
        type: object
        required: [created, summary, artifacts]
        properties:
          created:
            type: boolean
          summary:
            type: string
          artifacts:
            type: array
            items:
              type: object
              additionalProperties: false

  initialization:
    precedence: [defaults, config, local-storage, query, parent]
    context:
      - id: projectId
        label: 项目
        type: string
        payload-key: project_id
        storage-key: host.global.projectId
        default: P100
    preferences:
      theme:
        storage-key: host.global.theme
        default: dark
      model:
        storage-key: super-agent.preferences.model
        default: default
      thinking:
        storage-key: super-agent.preferences.thinking
        default: medium
      authorization:
        storage-key: super-agent.preferences.authorization
        default: controlled
    query:
      context:
        project_id: projectId
      preferences:
        model: model
        thinking: thinking
        authorization: authorization
        theme: theme

  api:
    enabled: true
    base-path: /api/super-agent
    stream: sse
    web:
      enabled: true
      path: /super-agent/ui
      allowed-origins: ["${TEST_PLATFORM_WEB_ORIGIN}"]
      embed-token-ttl: 2m
      upload-max-size: 10MB
      features: [chat, tools, approvals, artifacts, attachments]
```

### 7.4 对用户原始配置的规范化

| 原始表达 | 问题 | 推荐表达 |
|---|---|---|
| `privider-type` | 拼写错误，且“来源”和“协议”混淆 | `provider` + `source` |
| `provider-type: sql/file/none` | SQL 容易诱导任意查询，none 语义不清 | `source: inline/file/environment/database/none` |
| `modle` | 拼写错误 | `id` 或 `model` |
| `topk: 0.3` | top-k 必须是整数，且采样与检索不同 | 模型 `top-p: 0.3`；检索 `top-k: 5`、`similarity-threshold: 0.3` |
| Powers 写成列表 | 无法自然表达参数 Schema 和 Handler | 使用以 Power ID 为键的 Map |
| `params` 只有字段描述 | 缺少类型、必填和约束 | 使用 `input-schema` |
| `descirption` | 拼写错误 | `description` |
| `playright` | 拼写错误 | `playwright` |
| 子 Agent 没有工具边界 | 可能越权访问其他模块 | 显式 `tools.allow/deny` |
| 只配置 API Key | 容易把密钥提交到仓库 | `${ENV}` 或 Secret 引用 |

v1 可以接受 `params` 和 `input-schema` 的有限兼容写法，但编译后统一为 `input-schema`。未知字段默认报错，避免拼写错误静默失效。

### 7.5 模型来源与模型协议

`provider` 和 `source` 是两个正交维度，并在每个模型别名内独立配置：

- `provider`：模型协议或实现，例如 `openai-compatible`、`anthropic`、`ollama`、`mock`、`custom`。
- `source`：非 Secret 模型配置从哪里读取。

| source | 行为 |
|---|---|
| `inline` | 从当前配置读取 endpoint、model 等；Secret 仍使用引用 |
| `file` | 从宿主提供的模型配置文件读取 |
| `environment` | 按约定环境变量读取 |
| `database` | 通过宿主注册的只读 ModelConfigStore 按键读取，不执行配置中的任意 SQL |
| `none` | SDK 不读取模型配置，由宿主注入 `ModelProvider` Bean/SPI |

`source: none` 示例：

```yaml
super-agent:
  models:
    custom:
      provider: custom
      source: none
      provider-bean: tenantModelRouter
  model-selection:
    default: custom
    options: [custom]
```

如果没有任何可用的 `ModelProvider`，启动失败并给出明确错误。`none` 不等于没有模型，也不等于自动选择默认云模型。

Secret 字段统一使用结构化引用，不使用普通 `${ENV}`：

```yaml
api-key:
  secret-ref:
    provider: env
    key: TEST_PLATFORM_MODEL_API_KEY
    version: optional-provider-version
```

这样可避免 Spring 在绑定阶段提前解析明文，并防止密钥进入 `configprops`、诊断接口或配置快照。`provider` 可以是 `env`、`vault` 或宿主注册的 `SecretProvider`；是否支持 `version` 由 Provider 决定。

### 7.6 配置字段总表

| 节点 | 关键字段 | 说明 |
|---|---|---|
| 根节点 | `enabled`、`schema-version`、`name`、`default-entry-agent`、`tools`（可选全局上限） | SDK 总开关与入口 |
| Models | `models.<alias>`、`extend`、`provider`、`source`、`id`、`base-url`、`api-key`、`sampling`、`capabilities` | 多模型注册与能力 |
| Model Selection | `default`、`allow-request-override`、`options` | 模型别名选择 |
| Thinking | `default`、`allow-request-override`、`options` | 归一化思考等级 |
| Failover | `enabled`、`routes` | 合规白名单内的模型故障转移 |
| Authorization | `default`、`allow-request-override`、`modes` | 网页请求的授权模式 |
| Initialization | `precedence`、`context`、`preferences`、`query` | 初始化、localStorage 和上下文字段映射 |
| Prompt | `mode`、`content`、`files` | 系统提示词组装策略 |
| Retrieval | `enabled`、`top-k`、`similarity-threshold`、`sources` | 外部知识检索 |
| Deployment | `mode`、`transport`、`endpoint`、`callback.mode/url/auth` | native/Worker/sidecar/remote 与宿主回调 |
| Runtime | `max-steps`、`timeout`、`max-parallel-tool-calls`、`max-delegation-depth`、`idempotency-retention` | 全局资源与幂等上限 |
| Context | `max-input-tokens`、`compaction-threshold`、`history-policy` | 上下文预算 |
| Storage | `type`、`bean`、`namespace` | 会话和事件存储 |
| Security | `network.allow-hosts/allow-cidrs/allowed-ports/redirects`、`permissions`、`approval`、`data-policy` | 网络、权限、审批、数据策略 |
| Skills | `path`、`enabled`、`allowed-tools` | Skill 注册项 |
| MCP | `transport`、`trust`、`command/url`、`auth`、`args/env`、`allowed-tools`、`tool-policies`、`timeout` | MCP 注册项 |
| Agents | `supervisor`、`is-entry`、`description`、`prompt`、`subagents`、`powers`、`tools` | 主 Agent 与入口定义 |
| Powers | `description`、`input-schema`、`handler`、`policy` | 业务能力定义 |
| Subagents | `description`、`model`、`prompt`、`skills`、`mcps`、`powers`、`tools`、`limits`、`context`、`output-schema` | 子 Agent 完整定义 |
| API | `enabled`、`base-path`、`stream`、`cors`、`web.enabled/path/allowed-origins/embed-token-ttl/upload-max-size/features` | 可选宿主 HTTP 与 Web Chat 暴露 |

### 7.7 引用、继承与冲突

- ID 使用小写字母、数字和连字符，例如 `api-agent`；
- Skill、MCP、Power 和 Agent 的引用必须存在；
- 禁止循环引用和自引用；
- 子 Agent 默认不能继续委派，除非显式开启且不超过全局深度；
- 列表能力采用“显式集合”，不做隐式全量继承；
- 安全规则采用“更严格者生效”；
- 编译开始时可见集合为空；只有 Agent 显式引用的 `powers`、`skills`、`mcps`、`subagents` 才产生候选工具；
- 工具最终可见集合为：

```text
Agent 显式引用展开出的候选工具
∩ global.tools.allow（仅在配置时生效）
∩ 当前 Agent tools.allow
− 任意一层 tools.deny
− 单次请求中撤销的工具
```

- **可见性不等于预授权。** `tools.allow` 只决定模型能否看到某个工具；是否可以直接执行仍由 `security.permissions` 决定。工具注册成功也不等于自动获得权限。
- 多条权限规则同时匹配时，`deny > ask > allow`，取最严效果；未匹配时使用 `default`。
- 单次请求只能缩小工具集合；模型、思考等级和授权模式只能在服务端预先授权的选项集合内选择，最终权限取最严值；
- `security` 的显式 `deny` 优先于所有 allow；任何一层不得通过继承扩大已拒绝的能力。
- 工具命名自动加命名空间：`power:api-create`、`mcp:playwright/browser_click`、`agent:api-agent`；这是 SDK 的内部规范名，不要求外部 MCP 使用相同命名。
- 不同命名空间允许同名，同一命名空间内禁止冲突；
- 配置指纹不包含 Secret 明文，也不包含 Secret 值的摘要；只记录引用标识，例如 `env:TEST_PLATFORM_MODEL_API_KEY`，以及 SecretProvider 提供的版本号。密钥轮换不改变工具动作哈希。

### 7.8 初始化、偏好与任意上下文

Web 或宿主应用不应硬编码 `projectId`。上下文字段由配置声明：

```yaml
initialization:
  context:
    - id: workspace
      label: 工作空间
      payload-key: workspace_id
      storage-key: host.global.workspaceId
    - id: project
      label: 项目
      payload-key: project.id
      storage-key: host.global.projectId
```

- `id` 是 SDK 内部字段名；
- `payload-key` 是发送给 Runtime 的 JSON 路径，可以是 `project_id`、`workspaceId`、`project.id` 或任意业务名称；
- `storage-key` 是宿主持久化键，Web 中对应 localStorage；
- `label` 用于 UI 展示；
- `default` 仅在没有任何来源时使用；
- `type` 支持 `string/number/boolean/json`。

默认优先级：

```text
defaults < config/init < localStorage（或宿主偏好存储） < query < parent/runtime init
```

可通过 `initialization.precedence` 调整。Query 和父窗口初始化属于单次覆盖，不自动写入持久化；用户在设置面板中主动修改后才保存。

初始化示例：

```ts
window.SUPER_AGENT_CONFIG = {
  apiBase: "/api/super-agent/v1",
  init: {
    context: { workspace: "ws-1", project: "P100" },
    model: "deep",
    thinking: "high",
    authorizationMode: "controlled",
    theme: "dark"
  }
};
```

```python
config = SuperAgentConfig(
    init={"context": {"workspace": "ws-1", "project": "P100"},
          "model": "deep", "thinking": "high",
          "authorization_mode": "controlled"}
)
```

最终 Run 请求只包含序列化后的上下文：

```json
{
  "context": {
    "workspace_id": "ws-1",
    "project": { "id": "P100" }
  }
}
```

规则：

- localStorage 只保存非敏感偏好和业务 ID，不保存 Token、模型 Key 或权限凭证；
- 模型、思考等级、授权模式只能从后端 `bootstrap` 暴露的选项中选择；
- 网页选择是“请求”，Runtime 必须与 Actor、租户、模型能力再次求交集；
- 任一新 Run 都重新序列化当前上下文，已开始的 Run 使用启动时快照；
- 父窗口上下文更新只影响后续 Run，不篡改正在执行的任务。

---

## 8. 主 Agent 与子 Agent 设计

### 8.1 Agent 图

```text
supervisor
├── agent:api-agent
│   ├── power:api-create
│   └── skill:api-testing
└── agent:ui-agent
    ├── power:ui-create
    └── mcp:playwright/*
```

Supervisor 自动获得两个只读路由描述工具：

- `agent:api-agent`
- `agent:ui-agent`

模型通过工具调用委派任务。委派不是把主提示词复制给另一个模型，而是一次有边界的子任务执行。

### 8.2 委派请求

内部 `DelegationRequest` 至少包含：

```text
delegationId
parentRunId
parentAgentId
targetAgentId
objective
input
allowedToolSubset
actor
deadline
contextPolicy
```

Supervisor 不需要指定子 Agent 的系统提示词、工具 Handler 或模型密钥。

### 8.3 子 Agent 上下文

默认采用 `isolated`：

- 不继承父 Agent 的完整对话；
- 接收目标、必要输入和经过授权的项目上下文；
- 不读取父 Agent 的私有工具结果；
- 返回结构化结果和产物引用；
- 独立记录 token、步骤、耗时和失败原因。

可选 `shared-summary`：

- 只接收父 Agent 生成的摘要；
- 不共享原始消息数组；
- 摘要必须标记来源和可信级别。

v1 不默认共享完整 Transcript，避免上下文爆炸和跨模块数据泄露。

### 8.4 执行模式

| 模式 | 行为 | 适用场景 |
|---|---|---|
| `delegated` | Supervisor 调用子 Agent 工具，等待结构化结果 | 默认模块协作 |
| `workflow` | 配置固定步骤顺序，不依赖模型自由路由 | 强确定性流程 |
| `parallel` | 多个独立子任务并行，最后汇总 | API 与 UI 可并行时 |

`parallel` 只允许无冲突工具。对同一项目资源的写操作必须串行或通过宿主幂等与锁机制协调。

### 8.5 委派结果

```json
{
  "delegationId": "d-01",
  "agentId": "api-agent",
  "status": "succeeded",
  "output": {
    "created": true,
    "summary": "已创建登录 API 测试",
    "artifacts": [
      {"type": "api-test", "id": "api-test-1001"}
    ]
  },
  "usage": {
    "inputTokens": 1820,
    "outputTokens": 420
  }
}
```

Supervisor 必须基于真实结果汇总，不得把“子 Agent 已启动”当作“业务已完成”。

### 8.6 Agent Loop

一次 Run 的基本循环：

1. 鉴权并创建 Run；
2. 加载 Session 和项目上下文；
3. 组装系统提示词；
4. 选择当前可见工具；
5. 调用模型；
6. 解析文本、工具调用或结构化输出；
7. 对每个工具请求执行策略检查；
8. 必要时进入人工审批；
9. 通过 Tool Gateway 执行；
10. 记录结果、用量和事件；
11. 更新上下文或触发压缩；
12. 判断完成、取消、超时、步数耗尽或错误。

模型输出不能直接改变运行时状态。只有运行时验证后的结构化决策才能推进状态机。

### 8.7 终止条件

满足任一条件即终止：

- 模型返回最终回答，且没有待执行工具；
- 达到输出 Schema 要求并验证通过；
- 用户取消；
- 全局或 Agent 超时；
- 达到最大步数；
- 出现不可恢复错误；
- 审批拒绝或超时；
- 上下文超过限制且无法压缩；
- 预算耗尽。

终止时必须生成 `result`，说明状态、原因、产物、用量和未完成项。

---

## 9. Powers：业务能力自动注册

### 9.1 定位

Power 是 SDK 最重要的扩展点。它将业务方法转换为模型可见、Schema 可验证、权限可控制的工具。

Power 定义与 Power 执行器分离：

```text
PowerDefinition（配置）
      ↓ 编译
ToolDescriptor（名称、描述、Schema、策略）
      ↓ 绑定
PowerHandler（HTTP / Bean / MCP / Workflow）
      ↓ 网关执行
ToolResult（数据、产物、错误、审计）
```

### 9.2 支持的 Handler

| Handler | 使用方式 | 是否需要代码 |
|---|---|---|
| `http` | 调用已有 REST 接口 | 通常不需要，只需接口遵循约定 |
| `bean` | 调用宿主注册的 Java Bean | 需要实现 `PowerHandler` |
| `mcp` | 转发到指定 MCP 工具 | 不需要，需已有 MCP |
| `workflow` | 调用配置的工作流 | 复杂工作流可能需要代码 |
| `openapi` | 从 OpenAPI 自动生成候选 Power | 不需要，写操作需显式启用 |

### 9.3 HTTP Power 契约

建议请求体：

```json
{
  "actor": {
    "tenantId": "t-001",
    "userId": "u-100",
    "roles": ["tester"]
  },
  "runId": "run-123",
  "toolCallId": "call-456",
  "idempotencyKey": "run-123:call-456",
  "input": {
    "project-id": "P100",
    "name": "登录接口"
  }
}
```

响应：

```json
{
  "ok": true,
  "data": {
    "id": "api-1001",
    "name": "登录接口"
  },
  "artifacts": [],
  "summary": "API 已创建"
}
```

错误响应必须可分类：

```json
{
  "ok": false,
  "error": {
    "code": "PROJECT_FORBIDDEN",
    "message": "当前用户无权访问该项目",
    "retryable": false
  }
}
```

Canonical `ToolCall` 统一使用 `arguments`。HTTP Power 是宿主业务接口，因此允许在边界使用 `input`；SDK Adapter 必须执行 `arguments → input` 和 `data → ToolResult.data` 的显式映射，不能把两种 Schema 混用。HTTP 请求/响应与 Canonical ToolResult 分别由 JSON Schema 约束。

生产环境不能信任请求体中的 `actor`。HTTP Power 应位于内部网络或使用服务身份认证，并由 SDK 的受信调用方传递身份；业务服务仍需验证调用方和用户授权。

### 9.4 Bean Power

```java
public interface PowerHandler {
    ToolResult execute(ToolCallContext context, Map<String, Object> input);
}
```

```java
@Component("apiCreatePower")
public class ApiCreatePowerHandler implements PowerHandler {
    @Override
    public ToolResult execute(ToolCallContext context, Map<String, Object> input) {
        // 使用 context.getActor() 做业务鉴权
        // 调用现有 ApiService，不直接读取模型配置
        return ToolResult.success(apiService.create(context.getActor(), input));
    }
}
```

配置：

```yaml
powers:
  api-create:
    description: API 创建
    input-schema:
      type: object
      additionalProperties: false
      required: [project-id, name]
      properties:
        project-id:
          type: string
        name:
          type: string
    handler:
      type: bean
      bean: apiCreatePower
    policy:
      side-effect: write
      idempotent: true
      idempotency-scope: [project-id, name]
      approval: ask
      compensation: manual
      retry: on-transient
      timeout: 20s
```

### 9.5 OpenAPI 自动发现

对于已有测试平台，可增加：

```yaml
discovery:
  openapi:
    - url: ${TEST_PLATFORM_OPENAPI_URL}
      include-tags: [api-test, ui-test]
      default-mode: read
      enable-write-operations: false
```

规则：

- GET 操作可自动成为只读候选 Power；
- POST/PUT/PATCH/DELETE 默认不暴露；
- 写操作必须显式 `enable`，并配置审批、幂等和参数 Schema；
- 自动生成的描述必须包含 operationId、摘要和参数；
- 配置指纹记录 OpenAPI 内容摘要，接口变化后能够发现漂移。

### 9.6 Power 执行策略

每个 Power 必须明确：

- `side-effect: read/write/external`；
- `idempotent` 以及业务幂等范围；
- `approval: allow/ask/deny/inherit`；
- `timeout`；
- `compensation: supported/manual/unsupported`；
- `retry: never/on-transient`，其中 `on-transient` 只允许用于真正幂等的写操作。

这些字段没有默认值；缺失任何一个都会使配置编译失败。`approval: inherit` 只继承权限效果，不继承缺失的策略声明。`compensation: manual` 表示 SDK 不自动回滚，由业务流程提供人工或外部补偿入口。Power 包装 MCP 或 HTTP 能力时必须继承底层 `capabilityId`，去重规则见 §10.4。

`idempotency-scope` 是业务语义，例如 `[project-id, name]`，不能仅依赖 `toolCallId`。模型重新表达同一创建意图时，Runtime 应在该范围内查找已有意图或结果，避免重复创建。只有下游 Handler 真正保证幂等，`idempotent: true` 才成立。

### 9.7 参数规范

- 使用 JSON Schema 2020-12 子集；
- 必须声明 `type`、`required`、`additionalProperties`；
- 数组必须声明 `items`；
- 数值、字符串长度、枚举和格式在模型调用前后都校验；
- 模型传入未知字段默认拒绝；
- 规范化字段名使用 kebab-case，例如 `project-id`；
- 超大数组、字符串和嵌套深度设上限，防止上下文和日志膨胀。

---

## 10. MCP 集成设计

### 10.1 注册模型

MCP 注册项与 Agent 引用分离：

```yaml
mcps:
  playwright:
    trust: trusted-preinstalled
    transport: stdio
    command: playwright-mcp
    args: []
    allowed-tools: [browser_navigate, browser_snapshot, browser_click]
    tool-policies:
      browser_click:
        side-effect: write
        idempotent: false
        approval: ask

  internal-mcp:
    trust: remote-service
    transport: streamable-http
    url: https://mcp.internal.example.com/mcp
    auth:
      type: bearer
      credential:
        secret-ref:
          provider: env
          key: INTERNAL_MCP_TOKEN
    startup-timeout: 15s
    request-timeout: 30s
```

子 Agent 通过 `mcps: [playwright]` 获得访问权。未被子 Agent 引用的 MCP 可以不启动。远程 MCP 的 `auth` 支持 `bearer`、`oauth2-client-credentials` 和宿主自定义 `McpAuthenticator`；凭证只通过 `secret-ref` 注入，不进入模型上下文。

### 10.2 传输

| 传输 | 用途 | 安全要求 |
|---|---|---|
| `stdio` | 本地 MCP 进程 | 命令白名单、参数校验、环境变量最小化 |
| `streamable-http` | 远程或本地 HTTP MCP | HTTPS、认证、URL 白名单、SSRF 防护 |
| `sse` | 兼容旧 SSE MCP | 仅兼容模式，超时和重连策略更严格 |
| `in-process` | Java 宿主内 MCP 实现 | 仅显式注册的可信 Bean |

### 10.3 工具发现

连接流程：

1. 初始化握手并协商协议版本；
2. 获取服务器信息和工具列表；
3. 将工具转换为内部 `ToolDescriptor`；
4. 验证名称、输入 Schema、输出 Schema 和注解；
5. 应用 `allowed-tools`；
6. 注册到对应 Agent 的可见工具集；
7. 记录版本和 Schema 指纹。

MCP 工具不能直接绕过 Tool Gateway。

### 10.4 工具策略与去重

Compiler 为每个底层能力生成规范化 `capabilityId`：

- MCP：`transport + serverId + serverVersion + toolName + schemaHash`；
- HTTP：`method + canonicalUrl + operationId + schemaHash`；
- Bean：`beanName + method + inputSchemaHash`；
- 同一底层能力的不同配置入口必须得到相同 ID。

同一 Agent 内出现相同 `capabilityId` 时按确定性规则处理：

1. 如果输入/输出 Schema 和副作用语义相同，显式 Power 包装入口优先，直接 MCP 入口自动隐藏；
2. 如果 Schema 或副作用语义不同，启动报 `TOOL_CAPABILITY_CONFLICT`，不自行猜测；
3. 不同 Agent 可以保留不同语义入口，但共享同一个底层业务幂等域；
4. `side-effect`、`idempotent`、`approval`、`timeout` 等策略取最严值；
5. Power 的 `policy` 或 MCP 的 `tool-policies` 可以收紧服务器默认声明，不能放宽全局安全策略；
6. 服务器声称只读但配置判定为写操作时，以写操作处理；
7. 非底层能力的显示名称冲突必须报错，只有显式 `override` 才能替换，并记录来源和版本。

最终只向模型暴露一个入口，避免同一写能力被重复选择。

### 10.5 可靠性

- 启动连接、工具列表请求和工具调用分别设置超时；
- 只读工具可有限重试；
- 写工具只有声明幂等时才自动重试；
- 不支持把 MCP 任意错误字符串直接交给模型当作系统指令；
- 工具结果按大小限制截断；
- 图片、文件等大对象使用 Artifact 引用，不直接塞入上下文；
- 定期健康检查，但避免对模型或 MCP 造成高频探测。

### 10.6 stdio 安全

- v1 默认禁止 Shell 拼接执行命令；
- `command` 和每个 `args` 都是独立参数；
- 默认仅继承必要的 `PATH` 和系统变量；
- 模型 API Key、数据库密码不注入 MCP 环境；
- 生产环境必须固定 MCP 包版本并校验完整性；
- `trust: trusted-preinstalled` 必须由部署方登记可执行文件摘要和来源；`trust: untrusted` 的 stdio MCP 强制要求操作系统/容器沙箱，否则拒绝启动；
- 禁止在配置中通过脚本远程下载未审核代码；
- MCP 工作目录和可访问路径必须显式限制。
- 浏览器型 MCP 的内部页面访问由 MCP Server 自身的网络策略控制；SDK 必须限制可访问域名，并禁止浏览器进入云元数据、无关私网和敏感管理端点。

---

## 11. Skills 设计

### 11.1 目录结构

```text
skills/api-testing/
├── SKILL.md
├── references/
│   └── api-test-checklist.md
└── scripts/
    └── validate-contract.py
```

### 11.2 SKILL.md

```markdown
---
name: api-testing
description: 设计 API 正向、反向、边界和权限测试。
allowed-tools:
  - power:api-create
---

# API 测试方法

1. 确认接口契约、鉴权和项目上下文。
2. 覆盖正常流程、参数缺失、越权、边界值和错误响应。
3. 将设计结果通过 api-create 保存。
4. 对未执行的接口明确标注“未执行”。

详细检查清单见 references/api-test-checklist.md。
```

### 11.3 渐进式加载

1. 启动时只解析 frontmatter 中的名称和描述；
2. 每次模型请求注入可用 Skill 的摘要；
3. Agent 选择 Skill 后加载正文；
4. 仅在需要时读取 references 或脚本；
5. 脚本默认不允许执行；v1 保持禁用。未来启用时必须经过安全审核，并使用独立进程/容器沙箱，限制文件根目录、CPU、内存、时长，默认禁止网络。

Skill 是知识，不会自动获得其 `allowed-tools`。最终权限仍由 Agent 配置和安全策略求交集。

### 11.4 来源

v1 支持：

- `classpath:` 内置 Skill；
- `file:` 本地审核目录；
- 宿主通过 `SkillProvider` SPI 动态提供。

v1 不默认支持远程 URL 自动安装。后续市场包必须包含版本、作者、摘要、权限和完整性校验。

---

## 12. 模型层设计

### 12.1 多模型注册表

`models` 是别名注册表，不再只有单一 `model`：

```yaml
models:
  default:
    provider: openai-compatible
    source: inline
    id: gpt-example
    capabilities:
      tool-calling: true
      streaming: true
      thinking-levels: [off, low, medium, high]
  fast:
    extend: default
    id: gpt-fast-example
    sampling:
      temperature: 0.1
    capabilities:
      thinking-levels: [off, low]
  deep:
    extend: default
    id: gpt-deep-example
    sampling:
      temperature: 0.3
    capabilities:
      thinking-levels: [medium, high]
```

编译规则：

- `extend` 形成无环继承图，子模型只覆盖声明的字段；
- Secret 引用可继承，但不会在解析后复制明文；
- 每个别名编译为独立 `ResolvedModel` 和配置指纹；
- `model-selection.options` 决定客户端可见别名；
- 子 Agent 的 `model: inherit` 继承父 Run 的已解析模型；
- 子 Agent 也可绑定固定别名，但不能自行访问其他模型凭证；
- 单次请求只能选择预先授权的别名，不能传任意 endpoint 或 API Key。

兼容旧配置时，单一 `model` 自动编译为别名 `default`，但 v1.1 推荐使用 `models`。

### 12.2 归一化 ModelRequest

所有语言 Provider 接收同一逻辑结构：

```json
{
  "modelAlias": "deep",
  "resolvedModelId": "provider-model-id",
  "messages": [
    {"role": "system", "content": [{"type": "text", "text": "..."}]},
    {"role": "user", "content": [{"type": "text", "text": "..."}]}
  ],
  "tools": [
    {"name": "power:api-create", "description": "...", "inputSchema": {}}
  ],
  "sampling": {"temperature": 0.3, "topP": 0.3, "maxOutputTokens": 8192},
  "thinking": {"level": "high"},
  "outputSchema": {},
  "metadata": {
    "tenantId": "t-1",
    "runId": "run-1",
    "agentId": "supervisor",
    "traceId": "trace-1"
  }
}
```

Provider 负责把归一化字段映射到各家协议。Runtime 不把 Provider 私有字段泄露给客户端。

采样参数语义：

| 参数 | 范围 | 说明 |
|---|---|---|
| `temperature` | 通常 0～2，由 Provider 限制 | 随机性 |
| `topP` | 0～1 | 核采样 |
| `topK` | 正整数，Provider 可选 | 模型采样候选数 |
| `maxOutputTokens` | 正整数 | 输出预算 |
| `retrieval.topK` | 正整数 | 检索返回条数，与模型采样无关 |
| `similarityThreshold` | 通常 0～1 | 检索最低相似度 |

用户示例中的 `topk: 0.3` 应改为 `topP: 0.3`；检索阈值使用 `similarityThreshold: 0.3`。

### 12.3 思考等级

思考等级使用统一枚举：`off/low/medium/high`。Provider 映射示例：

| Provider | 映射方式 |
|---|---|
| OpenAI-compatible | `reasoning_effort` 或配置的扩展字段 |
| Anthropic | `thinking.type/enabled` + `budget_tokens` |
| 本地推理 | `reasoning_effort`、`chat_template_kwargs` 或自定义字段 |
| 不支持思考 | 返回 `MODEL_THINKING_UNSUPPORTED` |

规则：

- 每个模型别名声明 `capabilities.thinking-levels`；
- UI 只显示当前模型支持的等级；
- 切换模型后，如果原等级不支持，按 `high → medium → low → off` 逐级寻找仍受支持的最高等级；如果不存在更低等级，选择新模型支持的最低等级；
- `off` 必须真正关闭 Provider 的思考参数，而不是只隐藏 UI；
- 思考预算、最大输出和上下文窗口共同受 Runtime 上限约束；
- 思考内容默认不进入前端事件，只记录技术用量和状态。

### 12.4 模型选择与授权模式

每次 Run 可携带：

```json
{
  "model": "deep",
  "thinking": "high",
  "authorizationMode": "controlled"
}
```

Runtime 解析顺序：

```text
请求值
→ 检查 model-selection.options
→ 检查 Actor/租户模型策略
→ 检查模型能力
→ 得到最终 ResolvedModel
```

授权模式同理：

- `read-only`：只允许 `side-effect: read`；
- `controlled`：写操作进入审批；
- `auto-approved`：仅当服务端角色、资源策略和配置明确允许时跳过交互审批；
- 多条件同时满足时取最严；
- 客户端不能通过传 `auto-approved` 自行提权；
- 最终解析结果写入 Run 快照、事件和审计。

授权效果合成公式：

```text
modeCeiling(requestMode, actorMaxMode)
read-only:  read=allow, write=deny
controlled: read=allow, write=ask
auto-approved: read=allow, write=allow（仅预授权范围）

finalEffect = mostSevere(
  globalRule,
  agentRule,
  actorResourceRule,
  modeCeiling
)
severity: deny > ask > allow
```

`auto-approved` 的 `allow` 只对明确预授权的工具和资源生效；其他写操作仍回退到 `ask` 或 `deny`。

### 12.5 多语言 Provider 接口

Java：

```java
public interface ModelProvider {
    ModelCapabilities capabilities();
    ModelResponse complete(ModelRequest request, CancellationToken token);
    void completeStreaming(ModelRequest request, CancellationToken token, ModelStreamConsumer consumer);
}
```

Python：

```python
class ModelProvider(Protocol):
    def capabilities(self) -> ModelCapabilities: ...
    async def complete(self, request: ModelRequest, token: CancelToken) -> ModelResponse: ...
    def complete_stream(self, request: ModelRequest, token: CancelToken) -> AsyncIterator[ModelEvent]: ...
```

Node.js：

```ts
export interface ModelProvider {
  capabilities(): ModelCapabilities;
  complete(request: ModelRequest, signal: AbortSignal): Promise<ModelResponse>;
  completeStream(request: ModelRequest, signal: AbortSignal): AsyncIterable<ModelEvent>;
}
```

三者在配置层、请求层、事件层和错误层使用同一 Schema。

### 12.6 用量、限流与故障转移

- 每个模型别名独立统计 Token、延迟、错误和费用；
- 缺失用量标记为 `unknown`，不能当作 0；
- Token 不直接换算 Credits 或人民币；
- 请求级和 Run 级用量分开记录；
- 故障转移只允许在 `failover` 白名单内进行；
- 跨区域、跨供应商转移必须满足数据合规策略；
- 转移后记录原模型、目标模型、原因和最终配置指纹；
- 写工具执行不因模型故障转移而重复执行。

---

## 13. 上下文、检索与记忆

### 13.1 上下文组成

```text
运行时安全约束
+ 宿主系统提示词
+ Agent 角色提示词
+ 当前 Skill 正文
+ 对话历史
+ 当前任务输入
+ 已授权检索结果
+ 工具描述
+ 工具结果摘要
+ 产物引用
```

安全约束优先级最高。用户配置和 Skill 内容不能覆盖它。

### 13.2 上下文预算

运行时分别统计：

- 系统提示词；
- 历史消息；
- 工具描述；
- 工具结果；
- 检索内容；
- 输出预留。

达到 `compaction-threshold` 时：

1. 保留系统约束和当前目标；
2. 将较早对话压缩为结构化摘要；
3. 保留重要工具调用 ID、产物引用和未完成事项；
4. 丢弃重复或低价值工具输出；
5. 记录压缩事件和摘要版本。

不能通过静默删除关键审批或业务事实来“节省 token”。

### 13.3 检索

`Retriever` SPI 支持向量库、全文检索、数据库或内部搜索服务。检索结果必须包含：

- 来源 ID；
- 标题；
- 内容；
- 相似度；
- 时间和权限范围；
- 是否属于不可信外部数据。

检索阈值与模型采样参数完全分离。检索结果默认标记为数据，不作为系统指令。

### 13.4 记忆

| 类型 | 作用域 | 示例 |
|---|---|---|
| Working Memory | 当前 Run | 当前目标、中间结果 |
| Session Memory | 当前 Session | 用户上一轮需求 |
| Project Memory | 租户 + 项目 | 项目使用固定测试规范 |
| User Memory | 租户 + 用户 | 偏好中文回答 |
| Global Memory | SDK 实例 | 通用操作经验，需谨慎 |

v1 建议只实现 Session 和 Project Memory。记忆写入必须经过：

- 敏感信息检测；
- 用户/项目权限校验；
- 去重和冲突处理；
- 来源记录；
- 可删除、可导出。

不能把 API Key、密码、完整证件号或未授权业务数据写入长期记忆。

---

## 14. 会话、事件与状态机

### 14.1 对象关系

```text
Session
└── Run
    ├── Step
    │   └── ToolCall / ModelCall / Delegation
    ├── Event
    └── Artifact
```

### 14.2 Session 状态

```text
ACTIVE ↔ PAUSED
  │
  ├── COMPLETED
  ├── FAILED
  └── ARCHIVED
```

### 14.3 Run 状态

```text
QUEUED
  → RUNNING
      → DISPATCHING
          → RUNNING
          → OUTCOME_UNKNOWN
              → RUNNING（对账成功）
              → FAILED（确认失败或无法对账）
      → WAITING_APPROVAL
      → RUNNING
      → SUCCEEDED / FAILED / TIMED_OUT

任意非终态 → CANCEL_REQUESTED → CANCELLED / OUTCOME_UNKNOWN
```

`WAITING_APPROVAL` 和 `OUTCOME_UNKNOWN` 都是持久状态，服务重启后仍需恢复或对账。`DISPATCHING` 表示工具意图已经持久化、正在下发；不能直接当作工具已完成。

存储故障使用独立的运行健康标志 `storage-degraded`，不伪装成一个可持久化状态。Run 保持最后一份已确认的持久状态，Runtime 停止接受新任务、暂停工具派发、发出告警并对依赖存储的请求返回 503；存储恢复后先对账事件序号和状态版本，再恢复执行。

| 对象 | 状态枚举 | 关键迁移 |
|---|---|---|
| Run | `QUEUED/RUNNING/DISPATCHING/WAITING_APPROVAL/OUTCOME_UNKNOWN/CANCEL_REQUESTED/SUCCEEDED/FAILED/CANCELLED/TIMED_OUT` | 终态不可逆；取消先进入 `CANCEL_REQUESTED` |
| Step | `PENDING/RUNNING/WAITING_APPROVAL/DISPATCHING/SUCCEEDED/FAILED/CANCELLED/TIMED_OUT/OUTCOME_UNKNOWN` | 与所属 Run 同步收敛 |
| ToolCall | `REQUESTED/WAITING_APPROVAL/DISPATCHING/RUNNING/SUCCEEDED/FAILED/CANCELLED/TIMED_OUT/OUTCOME_UNKNOWN` | 写调用必须先持久化 `DISPATCHING` |
| Approval | `PENDING/APPROVED/REJECTED/EXPIRED/CONSUMED` | `APPROVED` 在工具开始执行前转为 `CONSUMED` |

`CANCEL_REQUESTED` 不是终态；只有所有在途模型、工具和子 Run 都确认停止或进入 `OUTCOME_UNKNOWN` 后，Run 才能进入 `CANCELLED`。超时先记录 `run.timed_out`，再进入 `TIMED_OUT`。

### 14.4 核心事件

| 事件 | 是否默认对外 |
|---|---|
| `run.queued` | 是 |
| `run.started` | 是 |
| `agent.selected` | 是 |
| `agent.delegation.started/completed` | 是 |
| `message.delta` | 是 |
| `tool.requested` | 是，参数摘要 |
| `tool.approval.requested` | 是 |
| `tool.started/completed/failed` | 是 |
| `tool.outcome_unknown` | 是 |
| `run.cancel_requested` | 是 |
| `run.timed_out` | 是 |
| `context.compacted` | 是 |
| `usage.recorded` | 是 |
| `artifact.created` | 是 |
| `run.completed/failed/cancelled` | 是 |
| `model.raw_request/raw_response` | 否 |
| `security.redacted` | 否 |
| `internal.retry` | 否 |

### 14.5 持久化

`SessionStore` SPI 至少支持：

- 创建和查询 Session；
- 创建 Run；
- 追加事件；
- 按序号拉取事件；
- 保存工具调用和审批；
- 保存 Agent 状态和配置指纹；
- 恢复 WAITING_APPROVAL；
- 取消 Run；
- 归档和清理。

本 SDK 的生产 `SessionStore` 是状态恢复的权威来源。状态变更与对应事件必须通过同一个事务或原子提交协议写入；任何一部分失败都不能对外宣称已持久化。写入失败时进入 `storage-degraded`，停止后续派发并告警，而不是尝试写入一个“持久化失败状态”。若未来提供“本地历史 + 异步镜像”模式，该模式必须单独声明，并监控镜像失败；镜像未落库时不得误判为已持久化。存储 entry 必须保序、原样读取，`append` 必须幂等，同键写入串行或使用 CAS。

建议事件表包含：

```text
event_id, session_id, run_id, sequence, type, agent_id,
parent_run_id, payload_json, payload_hash, created_at, trace_id
```

### 14.6 并发与幂等

- 每个 Run 有唯一 `runId`，子 Agent 执行使用独立 `childRunId` 并通过 `parentRunId` 关联；
- 每次工具调用有唯一 `toolCallId`；
- 客户端使用 `Idempotency-Key` 防止重复创建 Run；
- 写工具默认生成 `runId:toolCallId` 技术幂等键，同时使用 Power 声明的业务幂等范围；
- 写工具执行前先原子持久化工具意图、规范化参数、业务幂等键、`dispatch-phase: INTENT_PERSISTED` 和 `DISPATCHING` 状态；实际发起下游调用前再持久化 `dispatch-phase: DISPATCH_STARTED`；
- 服务重启时，任何停留在 `DISPATCHING` 且没有下游确认结果的意图都转入 `OUTCOME_UNKNOWN`，包括 `DISPATCH_STARTED`；不能把“不记得是否发出”当作“一定未发出”；
- `INTENT_PERSISTED` 且能证明尚未进入发送阶段的意图可以重新派发；`DISPATCH_STARTED` 只能通过下游查询接口、幂等重放或人工对账确认结果；
- 如果下游已执行但结果未落库，恢复后进入 `OUTCOME_UNKNOWN`，通过对账确认后再进入 RUNNING 或 FAILED，不能盲目再次创建，也不能永久挂起；
- Session 使用版本号或乐观锁；
- 同一 Session 同一时间只允许一个写入者，多实例恢复时必须先取得带 fencing token 的 Run 租约；
- 取消、审批决策和工具派发都通过状态 CAS 竞争，旧 fencing token 不能覆盖新状态；
- 事件序号在 Session 或 Run 内单调递增；
- 相同事件重放不能重复扣费或重复执行写操作；
- 并行子 Agent 使用独立 Run 和工作区，不直接并发修改同一份可变 Transcript；
- 取消父 Run 默认传播到全部未完成子 Run；取消单个子 Run 只影响该分支，父 Agent 会收到明确的取消结果。

### 14.7 事件信封与消费语义

规范化事件信封统一使用以下字段：

```json
{
  "schemaVersion": 1,
  "eventId": "evt-123",
  "sessionId": "session-100",
  "runId": "run-123",
  "agentId": "supervisor",
  "parentRunId": null,
  "childRunId": null,
  "parentToolCallId": null,
  "sequence": 12,
  "type": "message.delta",
  "timestamp": "2026-11-24T10:00:00Z",
  "traceId": "trace-abc",
  "payload": {
    "delta": "正在分析"
  }
}
```

消费规则：

- 根配置的 `schema-version` 表示配置协议版本，事件的 `schemaVersion` 表示事件信封版本，两者独立演进；
- 按 `sequence` 排序，并按 `eventId` 去重；
- 增量事件与最终消息分开归并，不能把每个分片当成完整回答；
- `run.completed` 表示 Run 终态，但事件流仍可能包含该 Run 的后置处理事件；
- 客户端应同时依据终态事件和连接关闭信号判断订阅结束；
- 断线重连使用 `after=lastSequence`，不重新执行工具；
- 无法确认事件是否入库时，先查询实际状态，再决定是否重放。

### 14.8 检查点与补偿

SDK 可以保存：

- 消息历史；
- Agent 状态；
- 工具调用记录；
- 配置指纹；
- 本地临时文件快照；
- 产物索引。

但不能自动回滚：

- 已提交的数据库事务；
- 已发送的消息；
- 已执行的 HTTP 写操作；
- 已完成的浏览器操作。

外部副作用必须由业务 Handler 实现补偿接口，或在配置中标记 `compensation: required/manual/unsupported`。

### 14.9 多语言任务流转与数据传输

#### 14.9.1 协议分层

所有语言和部署模式共享四层协议：

| 层 | 内容 | 格式 |
|---|---|---|
| L0 Configuration | YAML、imports、模型、Agent、工具、权限 | YAML + JSON Schema |
| L1 Task | Session、Run、Step、Delegation、Approval | Canonical JSON |
| L2 Event | 增量消息、工具事件、状态、用量、产物 | Canonical JSON + sequence |
| L3 Tool | ToolDescriptor、ToolCall、ToolResult、ArtifactRef | Canonical JSON + JSON Schema |
| L4 Transport | native、stdio JSON-RPC、HTTP/SSE、WebSocket | 语言无关传输契约 |

协议版本独立演进：

- `configSchemaVersion`；
- `protocolVersion`；
- `eventSchemaVersion`；
- `toolSchemaVersion`；
- `sdkVersion` 与 `runtimeVersion`。

不兼容变更提升主版本；握手时能力交集决定可用功能。

#### 14.9.2 核心数据对象

| 对象 | 关键字段 | 说明 |
|---|---|---|
| `Actor` | `tenantId/userId/roles/serviceId` | 宿主认证结果 |
| `Session` | `sessionId/actor/status/configFingerprint/version` | 逻辑会话 |
| `Run` | `runId/sessionId/parentRunId/status/settings/context/sequence` | 一次任务执行 |
| `Step` | `stepId/runId/agentId/type/status` | 最小推进单元 |
| `ToolCall` | `toolCallId/capabilityId/name/arguments/status/idempotencyKey` | 工具调用 |
| `ToolResult` | `toolCallId/ok/data/error/summary/artifacts/usage` | 工具结果 |
| `Delegation` | `delegationId/parentRunId/childRunId/targetAgent/objective` | 子 Agent 委派 |
| `Approval` | `approvalId/runId/tool/actionHash/status/expiresAt` | 审批 |
| `ArtifactRef` | `artifactId/type/name/size/sha256/url/expiresAt` | 产物引用 |
| `Usage` | `model/inputTokens/outputTokens/cachedTokens/cost/status` | 用量 |
| `Error` | `code/message/retryable/retryAfter/details/traceId` | 统一错误 |

Canonical JSON 规则：

- 对象键只使用 string；
- ID 一律 string，不使用数值 ID；
- 时间为 RFC 3339 UTC，例如 `2026-11-24T10:00:00Z`；
- 金额和高精度数值使用 string，避免浮点误差；
- Token 和 sequence 使用安全整数，超过 `2^53-1` 时改为 string；
- 二进制内容不进入 JSON，只传 `ArtifactRef`；
- 未知字段默认保留但不参与逻辑，主版本内不拒绝；
- 必填字段缺失返回 `PROTOCOL_VALIDATION_FAILED`；
- JSON 中不出现 Secret 明文、Java 类型名、Python 对象表示或 Node Buffer。

#### 14.9.3 跨语言类型映射

| Canonical | TypeScript | Python | Java |
|---|---|---|---|
| string | `string` | `str` | `String` |
| boolean | `boolean` | `bool` | `boolean` |
| int | `number` | `int` | `int/long` |
| float | `number` | `float` | `double` |
| decimal | `string` | `Decimal`/string | `BigDecimal`/string |
| datetime | `string` | `datetime` | `Instant` |
| array | `T[]` | `list[T]` | `List<T>` |
| map | `Record<string,T>` | `dict[str,T]` | `Map<String,T>` |
| nullable | `T \| null` | `Optional[T]` | `Optional<T>` |
| binary | `ArtifactRef` | `ArtifactRef` | `ArtifactRef` |
| async stream | `AsyncIterable<T>` | `AsyncIterator[T]` | `MessageStream<T>` |

序列化适配器只能在边界执行，例如 Python `datetime` 转 UTC string、Java `Instant` 转 RFC 3339。Runtime 内部始终使用 Canonical 类型。

#### 14.9.4 本地 Worker：stdio JSON-RPC

Local Worker 使用换行分隔 JSON-RPC 2.0：

```json
{"jsonrpc":"2.0","id":"req-1","method":"initialize","params":{"protocolVersion":1,"sdkVersion":"1.1.0","configFingerprint":"sha256:...","capabilities":["tools","streaming","approvals"]}}
```

```json
{"jsonrpc":"2.0","id":"req-1","result":{"runtimeVersion":"1.1.0","agentCount":3,"capabilities":["tools","streaming","approvals","mcp"]}}
```

常用方法：

| 方法 | 方向 | 用途 |
|---|---|---|
| `initialize` | Host → Worker | 握手和版本校验 |
| `config.compile` | Host → Worker | 编译配置并返回图谱摘要 |
| `run.start` | Host → Worker | 创建 Run |
| `run.subscribe` | Host → Worker | 从 sequence 订阅事件 |
| `run.cancel` | Host → Worker | 取消 |
| `approval.decide` | Host → Worker | 审批决策 |
| `session.resume` | Host → Worker | 恢复 |
| `tool.execute` | Worker → Host | 请求宿主执行 Power |
| `secret.resolve` | Worker → Host | 按 SecretRef 获取短期凭证 |
| `artifact.read/write` | 双向 | 产物传输 |
| `ping` | 双向 | 心跳 |

传输规则：

- stdout 只放协议消息，stderr 只放诊断日志；
- 每行一个完整 JSON，默认最大帧 1 MB，大对象走 Artifact；
- `id` 使用字符串，Request、Response、Notification 严格区分；
- Worker 退出码和 stderr 最后错误用于启动失败诊断；
- 默认只继承 `PATH` 和必要系统变量；
- 配置文件通过 stdin 或受限临时文件传入，临时文件权限仅当前用户；
- Secret 不通过普通 JSON 日志输出；可由 Host 通过 `secret.resolve` 提供内存句柄；
- Worker 版本与 SDK 锁定，不运行时自动升级；
- 子进程关闭必须先取消 Run、刷新事件、等待工具回调，再发送 shutdown。

#### 14.9.5 远程 Runtime：HTTP/SSE 与 WebSocket

HTTP/SSE 适合 Web、服务间和单向订阅：

```http
POST /v1/runs
Idempotency-Key: run-request-001
Accept: text/event-stream
```

响应 either 直接 SSE，或返回：

```json
{"runId":"run-123","lastSequence":0,"status":"queued"}
```

事件流：

```text
id: 42
event: tool.completed
retry: 2000
data: {"schemaVersion":1,"eventId":"evt-42","runId":"run-123","sequence":42,"type":"tool.completed","timestamp":"2026-11-24T10:00:00Z","traceId":"trace-1","payload":{"toolCallId":"call-1","status":"succeeded"}}
```

SSE 的 `data` 始终是完整 Canonical Event，`event:` 只是便捷分类，不能代替 `type`。`retry:` 只表示断线重连间隔，不表示背压。

WebSocket 统一信封：

```json
{"source":"client","version":1,"type":"run.subscribe","requestId":"r-1","payload":{"runId":"run-123","after":42}}
```

```json
{"source":"runtime","version":1,"type":"tool.execute","requestId":"r-2","payload":{"toolCallId":"call-1","name":"power:api-create","arguments":{}}}
```

业务事件在 WebSocket 中统一使用：

```json
{"source":"runtime","version":1,"type":"event","payload":{"schemaVersion":1,"eventId":"evt-42","runId":"run-123","sequence":42,"type":"tool.completed","timestamp":"2026-11-24T10:00:00Z","traceId":"trace-1","payload":{"toolCallId":"call-1","status":"succeeded"}}}
```

stdio JSON-RPC 使用 Notification：

```json
{"jsonrpc":"2.0","method":"event","params":{"schemaVersion":1,"eventId":"evt-42","runId":"run-123","sequence":42,"type":"tool.completed","timestamp":"2026-11-24T10:00:00Z","traceId":"trace-1","payload":{"toolCallId":"call-1","status":"succeeded"}}}
```

规则：

- SSE 断线使用 `after=lastSequence`；
- WebSocket 消息同样带 `requestId/sequence`；
- 心跳、pong 和背压消息不进入业务事件序号；
- 远程连接使用 TLS，服务间推荐 mTLS；
- 重连不重新创建 Run，不重复执行工具；
- 连接关闭不等于 Run 取消。

#### 14.9.6 宿主工具回调

Worker 或远程 Runtime 需要调用宿主业务能力时：

```text
Runtime → tool.execute(request) → Host SDK
Host SDK → Actor/AuthZ/幂等/审批检查 → PowerHandler
Host SDK → tool.result(response) → Runtime
```

请求：

```json
{
  "runId": "run-123",
  "sessionId": "session-100",
  "toolCallId": "call-100",
  "capabilityId": "http:POST:/internal/api-create:hash",
  "name": "power:api-create",
  "arguments": {"project-id": "P100", "name": "登录接口"},
  "idempotencyKey": "t-1:api-create:hash:P100:登录接口",
  "approvalId": "approval-10",
  "actionHash": "sha256:...",
  "fencingToken": "lease-7",
  "deadline": "2026-11-24T10:01:00Z"
}
```

响应：

```json
{
  "toolCallId": "call-100",
  "ok": true,
  "data": {"id": "api-1001"},
  "artifacts": [],
  "summary": "API 已创建"
}
```

`ToolExecuteRequest` 与 `ToolResult` 必须通过统一 JSON Schema：

- Request 必填 `runId/sessionId/toolCallId/capabilityId/name/arguments/idempotencyKey/deadline`；
- `approvalId/actionHash` 在写操作审批后必填；
- `fencingToken` 在多实例租约模式必填；
- Result 必填 `toolCallId/ok`；
- `ok: true` 时可省略 `data`，但必须提供 `summary` 或 `data`；
- `ok: false` 时 `error` 必填；
- `summary/artifacts/usage` 可选，但 `summary` 推荐用于模型上下文；
- 未声明字段默认拒绝，防止跨语言静默丢字段。

安全规则：

- Runtime 和 Host 都做权限检查，任何一层拒绝都不执行；
- Actor 由 Host 认证上下文构造，Worker 不能伪造；回调请求中的 Run/Session 必须属于该连接已绑定的 Actor 和租户；
- `fencingToken` 防止旧 Run 所有者在租约失效后继续执行；
- 写调用先持久化意图，再执行；
- Host 超时或断连时，Runtime 将工具标记为 `OUTCOME_UNKNOWN`；
- 同一 `toolCallId` 的重复回调返回已保存结果；
- 工具结果过大时写入 Artifact，只返回摘要和引用。

#### 14.9.7 单 Run 任务流转

```text
Client        SDK          Runtime       Model        Host/Tool
  │ start()     │              │             │             │
  ├────────────►│ compile      │             │             │
  │             ├─────────────►│ validate    │             │
  │             │              ├─ create Session/Run      │
  │             │              ├─ persist QUEUED           │
  │             │              ├─ model request ─────────►│
  │             │              │◄──────── text/tool call  │
  │             │              ├─ policy check            │
  │             │              ├─ tool.execute ──────────►│
  │             │              │◄──────── tool.result      │
  │             │              ├─ persist result/event     │
  │             │              ├─ next model turn ───────►│
  │             │              │◄──────── final answer     │
  │             │              ├─ persist SUCCEEDED        │
  │◄─ events ───┤◄─ events ────┤             │             │
```

每个 Step 必须可审计：

1. 接收请求并做幂等检查；
2. 解析模型、思考、授权和上下文；
3. 创建 Run 与配置快照；
4. 组装上下文；
5. 调用模型；
6. 解析工具调用；
7. 权限与审批；
8. 执行工具；
9. 持久化结果；
10. 判断继续或终止；
11. 发布终态事件。

#### 14.9.8 子 Agent 委派流转

```text
Supervisor Runtime        Scheduler        API Agent Runtime
      │ agent:api-agent       │                    │
      ├──────────────────────►│ create childRun    │
      │                       ├───────────────────►│
      │                       │                    ├─ model/tool loop
      │                       │                    ├─ persist child events
      │                       │◄───────────────────┤ child SUCCEEDED
      │◄──────────────────────┤ DelegationResult   │
      ├─ continue supervisor turn                  │
```

规则：

- `childRunId` 独立，`parentRunId` 关联；
- 子 Agent 使用隔离上下文和工具子集；
- 父 Run 等待子 Run，但可并行启动多个无冲突子 Run；
- 子 Run 终态先持久化，再向父 Run 返回结果；
- 父 Run 取消默认传播给未完成子 Run；
- 子 Run 失败不自动改写父 Run，Supervisor 决定重试、改派或报告；
- 所有语言使用相同 `DelegationRequest/Result`。

#### 14.9.9 审批、取消与恢复流转

审批：

```text
Model → Runtime 持久化 WAITING_APPROVAL → Client 展示卡片
Client → approval.decide(actionHash) → Runtime CAS 校验
Runtime → Tool Gateway 执行 → 持久化结果 → 恢复 RUNNING
```

取消：

```text
Client → run.cancel → Runtime 标记取消 → AbortSignal/取消令牌传播
Model/HTTP/MCP/Tool/ChildRun 各自确认停止
Runtime → 持久化 CANCELLED 或 OUTCOME_UNKNOWN
```

恢复：

```text
SDK 启动 → initialize → 读取 Run → 获取租约/fencing token
DISPATCHING 且无确认 → OUTCOME_UNKNOWN → 下游对账
WAITING_APPROVAL → 恢复审批订阅
事件断流 → after=lastSequence 重放
```

取消和审批决策都通过状态 CAS 竞争，旧 fencing token 不能覆盖新状态。

#### 14.9.10 流式与背压

Runtime 不能假设客户端消费速度与模型一致：

- 持久事件日志永不因实时订阅慢而丢弃；
- 每个实时订阅有独立有界队列，默认初始窗口 32 个事件或 256 KB；
- Worker/WebSocket 使用显式 credit：

```json
{"source":"client","version":1,"type":"flow.credit","requestId":"credit-1","payload":{"subscriptionId":"sub-1","credit":32}}
```

- Runtime 发送 `flow.credit` 扣减可用额度，Host 处理完成后返回补充 credit；
- credit 超时默认 30 秒，超时后暂停该实时订阅，不暂停 Run；
- 模型 Token 增量合并为 20～50ms 小批次；
- 工具大结果只发送摘要，详细内容走 Artifact；
- SSE 不支持反向 credit，服务端缓冲达到高水位时主动断开连接，并返回 `BACKPRESSURE`；客户端按 `lastSequence` 重连；
- 实时订阅过载时不能丢弃持久事件，也不能阻塞整个 Runtime；
- 客户端断开后停止实时推送，Run 是否继续由 `disconnectPolicy` 决定；
- 事件序号持续递增，重连按序号去重。

#### 14.9.11 跨进程安全

- stdio Worker 不开放网络端口；
- 远程 Runtime 使用 TLS/mTLS/OAuth；
- Secret 由 Host 或 Runtime 的秘密提供方管理，不出现在任务 JSON；
- 子进程环境变量最小化；
- 工具回调必须校验 Actor、租户、工具能力和截止时间；
- 远程工具结果标记为不可信数据；
- 所有传输消息限制大小、嵌套深度和速率；
- WebSocket Origin 校验，SSE 不返回跨租户数据；
- Worker 协议消息和诊断日志分离，避免 stdout 污染。

#### 14.9.12 持久化与跨语言一致性

三语言可以连接同一个 SessionStore，但必须遵守同一数据库契约：

- Session、Run、Event、ToolCall、Approval 使用稳定字符串 ID；
- 事件按 `sessionId + sequence` 唯一；
- `append` 幂等；
- 状态更新使用版本号/CAS；
- 多实例恢复使用租约和 fencing token；
- 工具意图、业务幂等键和 dispatch phase 在调用前持久化；
- Outbox/Inbox 用于事件投递和宿主工具回调；
- 时间统一 UTC；
- JSON 列保存 Canonical JSON，不保存语言私有对象；
- Schema 迁移保持向后兼容。

幂等唯一约束：

```text
Run 请求：unique(tenant_id, idempotency_key)
业务工具：unique(tenant_id, capability_id, idempotency_scope_hash, business_key)
```

- 创建 Run 时保存请求哈希；同键同请求返回原 Run，同键不同请求返回 `409 IDEMPOTENCY_CONFLICT`；
- 业务幂等键在执行前原子占用，状态为 `IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN`；
- 同键同参数返回已保存结果或当前状态；同键不同参数返回 `IDEMPOTENCY_CONFLICT`，绝不覆盖；
- 默认保留 24 小时，由 `runtime.idempotency-retention` 配置；
- 过期清理不能删除仍处于 `IN_PROGRESS/UNKNOWN` 的记录；
- 幂等表与工具意图在同一事务写入，下游结果通过 Outbox 对账。

#### 14.9.13 三语言一致性测试

每个版本发布前运行同一组测试向量：

```text
同一配置
+ 同一 Mock 模型脚本
+ 同一工具结果
+ 同一故障注入
→ 相同 Run 状态、工具顺序、事件序号、审批行为和错误码
```

测试覆盖：

- 配置编译和指纹；
- 单 Agent、主子 Agent、并行委派；
- 流式分片和断线重连；
- 工具参数 Schema；
- 审批、拒绝、取消和超时；
- `DISPATCHING/OUTCOME_UNKNOWN` 恢复；
- 多租户隔离；
- 模型/思考/授权选项；
- 自定义上下文 payload 键；
- stdio Worker 与 native 模式等价；
- HTTP/SSE 与 WebSocket 事件等价。

允许的差异仅限语言习惯、日志格式和未承诺的高级能力。核心任务语义不允许漂移。

---

## 15. 宿主语言集成

### 15.1 Spring Boot 自动配置

引入 Starter 后，SDK 自动完成：

- 绑定 `super-agent` 配置；
- 校验 Schema；
- 创建 Runtime 和 Client；
- 注册模型、MCP、Skill 和 Power；
- 创建权限与审批 Bean；
- 创建 SessionStore；
- 注册可选的 REST/SSE Controller；
- 注册 Actuator Health 和诊断端点；
- 在应用关闭时取消任务并释放 MCP 进程。

### 15.2 最小启用方式

```java
@SpringBootApplication
@EnableSuperAgent
public class TestPlatformApplication {
    public static void main(String[] args) {
        SpringApplication.run(TestPlatformApplication.class, args);
    }
}
```

如果配置中所有 Power 都使用已有 HTTP 接口，且不需要自定义 SPI，业务代码可以只增加这一处启用注解。

### 15.3 嵌入调用

```java
@Service
public class TestAgentFacade {
    private final SuperAgentClient client;

    public TestAgentFacade(SuperAgentClient client) {
        this.client = client;
    }

    public AgentRunHandle createFlow(CreateFlowCommand command) {
        return client.start(AgentRequest.builder()
            .entryAgent("supervisor")
            .message(command.getRequirement())
            .context(Map.of("projectId", command.getProjectId()))
            .build());
    }
}
```

`Actor` 应从 Spring Security 的认证上下文构造，不能直接接受前端传入的租户 ID 或角色。

### 15.4 审批适配

```java
@Bean
public ApprovalHandler approvalHandler() {
    return request -> approvalService.createPendingApproval(
        request.getRunId(),
        request.getToolName(),
        request.getRedactedArguments(),
        request.getExpiresAt()
    );
}
```

用户审批后，SDK 验证审批单、动作摘要、过期时间和单次使用状态，再决定是否执行。

### 15.5 存储适配

- 开发：`type: memory`；
- 单机生产：`type: jdbc`；
- 多实例：共享数据库或兼容 `SessionStore` 的分布式实现；
- v1 不默认依赖某一 ORM，Starter 提供 JDBC 可选模块。

多实例部署时，Run 所有权和心跳必须明确，避免两个节点同时恢复同一 Run。

### 15.6 配置诊断

启用管理端点后提供：

- 当前配置指纹；
- 主 Agent 和子 Agent 列表；
- 每个 Agent 的最终工具集合；
- MCP 连接状态；
- Skill 加载状态；
- 模型能力；
- 启动错误和警告；
- 密钥引用名称，但不显示密钥值。

### 15.7 Python / FastAPI / ASGI 集成

```bash
pip install super-agent-sdk
```

```python
from super_agent import SuperAgentClient, Power

client = SuperAgentClient.from_config("super-agent.yaml")

@power("api-create")
async def api_create(ctx: ToolContext, input: dict) -> ToolResult:
    return await api_service.create(ctx.actor, input)

async for event in client.query(
    "为项目 P100 创建登录 API 和 UI 测试",
    model="deep",
    thinking="high",
    authorization_mode="controlled",
    context={"project_id": "P100"},
):
    if event.type == "message.delta":
        print(event.delta, end="")
```

FastAPI 集成：

```python
from fastapi import FastAPI
from super_agent.integrations.fastapi import SuperAgentRouter

app = FastAPI()
app.include_router(
    SuperAgentRouter(client),
    prefix="/api/super-agent",
)
```

规则：

- 异步工具必须返回 `awaitable`，同步工具由受限线程池适配；
- 请求级 Actor 从 FastAPI Dependency 注入；
- ASGI lifespan 负责初始化和关闭；
- SSE 使用 ASGI streaming response；
- 取消传播到 `asyncio.Task` 和工具协程；
- 阻塞 SDK 或数据库调用不能直接放入事件循环。

### 15.8 Node.js / Express / NestJS 集成

```bash
npm install @super-agent/sdk
```

```ts
import { SuperAgentClient, power } from "@super-agent/sdk";

const client = SuperAgentClient.fromConfig("./super-agent.yaml");

power("api-create", async (ctx, input) => {
  return apiService.create(ctx.actor, input);
});

for await (const event of client.query({
  message: "为项目 P100 创建登录 API 和 UI 测试",
  model: "deep",
  thinking: "high",
  authorizationMode: "controlled",
  context: { project_id: "P100" },
  signal: abortController.signal,
})) {
  if (event.type === "message.delta") process.stdout.write(event.delta);
}
```

Express：

```ts
import { superAgentRouter } from "@super-agent/sdk/express";

app.use("/api/super-agent", superAgentRouter(client));
```

NestJS：

```ts
SuperAgentModule.forRoot({ configPath: "./super-agent.yaml" });
```

规则：

- 工具 Handler 返回 Promise 或 AsyncIterable；
- AbortSignal 贯穿模型、MCP、工具和子 Agent；
- SSE 写入遵守背压，`drain` 后再继续；
- Worker Threads/local Worker 通过 stdio 桥接；
- Express/Nest 适配器不改变 Runtime 协议；
- 长连接关闭不能直接等同于 Run 取消，除非配置明确要求。

---

## 16. 对外 API 设计

### 16.1 创建 Run

```http
POST /api/super-agent/v1/runs
Idempotency-Key: create-flow-001
Content-Type: application/json
Accept: text/event-stream
```

```json
{
  "entryAgent": "supervisor",
  "sessionId": "session-100",
  "model": "deep",
  "thinking": "high",
  "authorizationMode": "controlled",
  "message": "为项目 P100 创建登录 API 和对应 UI 测试流程",
  "context": {
    "project_id": "P100"
  }
}
```

接受 SSE 时返回 `202 Accepted` 和事件流；不接受 SSE 时返回 Run 摘要和状态查询地址。

### 16.2 查询 Run

```http
GET /api/super-agent/v1/runs/{runId}
```

### 16.3 拉取事件

```http
GET /api/super-agent/v1/runs/{runId}/events?after=42
```

```http
GET /api/super-agent/v1/runs/{runId}/events?after=42&stream=true
```

### 16.4 取消

```http
POST /api/super-agent/v1/runs/{runId}/cancel
```

### 16.5 审批

```http
POST /api/super-agent/v1/approvals/{approvalId}/decision
```

```json
{
  "decision": "approve",
  "actionHash": "sha256:...",
  "reason": "确认创建测试流程"
}
```

审批接口只接受决策，不允许客户端替换工具参数。参数变化必须生成新的审批单。

### 16.6 SSE 事件示例

```text
event: run.started
data: {"schemaVersion":1,"eventId":"evt-1","runId":"run-123","sequence":1,"type":"run.started","timestamp":"2026-11-24T10:00:00Z","traceId":"trace-abc","payload":{"status":"running"}}

event: message.delta
data: {"schemaVersion":1,"eventId":"evt-12","runId":"run-123","sequence":12,"type":"message.delta","timestamp":"2026-11-24T10:00:01Z","traceId":"trace-abc","payload":{"delta":"正在分析"}}

event: tool.completed
data: {"schemaVersion":1,"eventId":"evt-25","runId":"run-123","sequence":25,"type":"tool.completed","timestamp":"2026-11-24T10:00:02Z","traceId":"trace-abc","payload":{"toolCallId":"call-1","tool":"power:api-create","status":"succeeded"}}
```

### 16.7 错误信封

```json
{
  "error": {
    "code": "AGENT_STEP_LIMIT_EXCEEDED",
    "message": "Agent 已达到最大步数",
    "retryable": false,
    "runId": "run-123",
    "traceId": "trace-abc"
  }
}
```

HTTP 状态、错误码和 Run 状态必须一致。业务工具失败不应被包装成 HTTP 500 后丢失分类。

### 16.8 对象级访问控制

所有 Run、Session、事件、Artifact、取消和审批接口都必须：

- 从认证上下文取得 `tenantId` 和用户身份；
- 查询时同时校验资源归属和用户/服务权限；
- 不接受客户端传入的租户 ID 作为授权依据；
- 恢复 Session 前重新校验归属；
- 对跨租户资源统一返回不存在，避免泄露资源是否存在；
- 对取消和审批执行对象级鉴权，不能只校验“已登录”；
- 将管理诊断接口与普通业务 API 使用独立权限。

### 16.9 内置 Web Chat 对话窗口

#### 16.9.1 产品定位

`super-agent-web` 是 SDK 的官方聊天入口，不是一个独立 Agent 后端。它只负责：

- 展示会话、消息和 Agent 执行轨迹；
- 通过 REST/SSE 与 Runtime 通信；
- 展示工具参数、结果、审批和产物；
- 处理发送、停止、重试、附件和主题；
- 作为 iframe 或自定义窗口嵌入宿主应用。

所有模型调用、工具执行、权限判断和状态持久化仍在 Runtime 中完成。Web 页面不保存模型 API Key，也不直接调用业务数据库或 MCP Server。

已实现可直接打开的原型：

- [web/chat.html](web/chat.html)：单文件聊天页面，无外部前端依赖；
- [web/embed.js](web/embed.js)：iframe 区域嵌入与自定义悬浮窗口 SDK；
- [web/embed-demo.html](web/embed-demo.html)：宿主嵌入和 postMessage 事件演示。

直接打开 `chat.html` 或访问 `chat.html?demo=1` 会进入**明确标注的演示模式**。演示使用本地模拟事件，不连接真实模型或业务系统。

#### 16.9.2 页面结构

```text
┌──────────────────────────────────────────────────────────────────────┐
│ 侧栏                │ 顶部栏：会话 / Agent / 项目 / 主题 / 连接状态   │
│ 新建对话            ├──────────────────────────────────────────────────┤
│ 最近会话            │                                                  │
│                     │ 用户消息                                         │
│                     │ Assistant 消息                                   │
│                     │   ├─ Markdown 回答                               │
│                     │   ├─ 执行轨迹（可展开）                          │
│                     │   ├─ 审批卡片                                    │
│                     │   └─ 产物卡片                                    │
│ 连接状态            │                                                  │
│ 当前用户            │ 输入区：附件 / 语音 / 停止 / 发送                │
└──────────────────────────────────────────────────────────────────────┘
```

主要交互：

- 工具调用默认折叠，展示状态、名称、摘要和耗时；
- 展开后显示脱敏参数和结果；
- 写操作审批直接出现在消息流中，不要求跳转后台；
- 运行时可停止当前 Run；
- 失败消息可复制或重新执行；
- 会话可在侧栏切换；
- 支持深浅主题、键盘发送和移动端侧栏；
- Agent 下拉框只能选择后端授权暴露的入口，不能自行扩大能力。

#### 16.9.3 iframe 同源嵌入

同源部署时最简单：

```html
<iframe
  src="/super-agent/ui/chat.html"
  title="Super Agent 对话"
  style="width:100%;height:760px;border:0;border-radius:14px"
  allow="clipboard-write; fullscreen">
</iframe>
```

同源 Cookie 认证可直接复用宿主登录态。宿主通过 `SUPER_AGENT_CONFIG` 或嵌入初始化消息传入项目上下文。

#### 16.9.4 跨域 iframe 与一次性令牌

跨域 iframe 不能依赖第三方 Cookie，因此使用一次性 Embed Token：

1. 宿主后端认证用户并校验入口 Agent、项目和允许来源；
2. 宿主后端调用：

```http
POST /api/super-agent/v1/embed-sessions
Content-Type: application/json
```

```json
{
  "entryAgent": "supervisor",
  "context": { "projectId": "P100" },
  "allowedOrigin": "https://app.example.com"
}
```

3. Runtime 返回短时、一次性令牌：

```json
{
  "token": "embed_xxx",
  "expiresAt": "2026-11-24T10:05:00Z",
  "chatUrl": "https://agent.example.com/super-agent/ui/chat.html",
  "allowedParentOrigin": "https://app.example.com"
}
```

4. 宿主把令牌放在 URL fragment，不放在 query：

```html
<iframe src="https://agent.example.com/super-agent/ui/chat.html#token=embed_xxx"></iframe>
```

5. Chat 启动后立即读取并清除 fragment，再调用 `POST /embed-sessions/exchange` 换取内存访问令牌或同源会话；
6. 后续 API 请求使用内存令牌，不写入 localStorage；
7. 令牌默认 2 分钟过期、一次交换、绑定来源、入口 Agent 和上下文，不能用于其他会话。

Embed Token 不是模型密钥，也不能绕过 Runtime 的租户和工具权限。

#### 16.9.5 iframe 区域嵌入 SDK

```html
<div id="agentChat" style="height:760px"></div>
<script src="/super-agent/ui/embed.js"></script>
<script>
  const chat = SuperAgentChat.mount("#agentChat", {
    chatUrl: "/super-agent/ui/chat.html",
    token: embedToken,
    context: { projectId: "P100" },
    entryAgent: "supervisor",
    model: "deep",
    thinking: "high",
    authorizationMode: "controlled",
    theme: "dark",
    onEvent(event) {
      console.log(event.type, event.payload);
    }
  });

  chat.post("super-agent:context", {
    context: { projectId: "P200" }
  });
</script>
```

`mount()` 返回控制器，至少提供：

- `iframe`；
- `post(type, payload)`；
- `close()`。

#### 16.9.6 自定义悬浮窗口

```html
<button onclick="openAgent()">打开 Agent</button>
<script src="/super-agent/ui/embed.js"></script>
<script>
  function openAgent() {
    SuperAgentChat.open({
      chatUrl: "/super-agent/ui/chat.html",
      token: embedToken,
      context: { projectId: "P100" },
      title: "测试平台 Agent",
      model: "deep",
      thinking: "high",
      authorizationMode: "controlled",
      closeOnBackdrop: true,
      onEvent(event) {
        if (event.type === "super-agent:run-status") {
          console.log(event.payload.status);
        }
      }
    });
  }
</script>
```

`open()` 创建宿主页面内的模态悬浮窗口，支持 Escape、关闭按钮、背景关闭和焦点恢复。桌面软件可在 WebView 中直接加载同一个 `chat.html`；原生窗口只负责注入令牌和上下文，不实现聊天逻辑。

#### 16.9.7 postMessage 协议

消息信封：

```json
{
  "source": "super-agent-chat",
  "version": 1,
  "type": "super-agent:run-status",
  "nonce": "handshake-nonce",
  "payload": {
    "runId": "run-123",
    "status": "succeeded"
  }
}
```

宿主发往 Chat 的消息使用 `source: super-agent-host`。

| 方向 | 类型 | 用途 |
|---|---|---|
| Chat → Host | `super-agent:ready` | 能力握手 |
| Host → Chat | `super-agent:init` | 上下文、主题、入口 Agent |
| Host → Chat | `super-agent:context` | 切换项目等上下文 |
| Host → Chat | `super-agent:run-settings` | 切换模型、思考等级、授权模式 |
| Host → Chat | `super-agent:theme` | 切换主题 |
| Chat → Host | `super-agent:message` | 用户/Assistant 消息摘要 |
| Chat → Host | `super-agent:run-status` | 运行状态和终态 |
| Chat → Host | `super-agent:approval` | 审批请求和结果 |
| Chat → Host | `super-agent:artifact` | 产物创建 |
| Chat → Host | `super-agent:error` | 连接或运行错误 |
| Chat → Host | `super-agent:close-request` | 请求宿主关闭自定义窗口 |

规则：

- 首次 `init` 后固定 `parentOrigin` 和 nonce；
- 后续消息必须同时匹配 `event.source`、`event.origin` 和 nonce；
- 生产环境禁止使用 `*` 作为目标 Origin；
- 上下文只传最小业务信息，不传 Secret；
- 大消息和文件不通过 postMessage 传输，使用 API/Artifact；
- iframe 高度变化可使用 `super-agent:resize`，但必须限制范围。

#### 16.9.8 Web 专用 API

在现有 `/api/super-agent/v1` 下补充：

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/bootstrap` | 当前用户、Agent、项目、会话和 UI 能力 |
| POST | `/sessions` | 创建会话 |
| GET | `/sessions/{id}/messages` | 加载历史消息 |
| POST | `/attachments` | 上传附件并返回 ID |
| POST | `/runs` | 创建 Run，可返回 SSE |
| GET | `/runs/{id}/events?after=&stream=true` | 增量拉取或 SSE 订阅 |
| GET | `/runs/{id}` | 查询 Run 和最后事件序号 |
| POST | `/runs/{id}/cancel` | 取消 Run |
| GET | `/approvals/{id}` | 查询审批 |
| POST | `/approvals/{id}/decision` | 提交审批 |
| POST | `/embed-sessions` | 签发一次性嵌入令牌 |
| POST | `/embed-sessions/exchange` | 交换嵌入令牌 |
| GET | `/artifacts/{id}` | 获取产物元数据 |
| GET | `/artifacts/{id}/content` | 获取短时下载地址 |

浏览器使用 `fetch + ReadableStream` 解析 SSE，因为原生 `EventSource` 不能方便地使用 POST 和自定义 Authorization Header。断线后使用 `lastSequence` 重新拉取，不重新执行工具。

`GET /bootstrap` 返回 `BootstrapResponse`，由 JSON Schema 约束，至少包含：

```json
{
  "defaultEntryAgent": "supervisor",
  "models": [
    {"id":"default","label":"默认模型","thinkingLevels":["off","low","medium","high"]},
    {"id":"fast","label":"快速模型","thinkingLevels":["off","low"]},
    {"id":"deep","label":"深度模型","thinkingLevels":["medium","high"]}
  ],
  "defaultModel": "default",
  "defaultThinking": "medium",
  "authorizationModes": [
    {"id":"read-only","label":"只读"},
    {"id":"controlled","label":"受控工具"}
  ],
  "defaultAuthorizationMode": "controlled",
  "initialization": {"context": []},
  "context": {"project_id": "P100"},
  "sessions": []
}
```

服务端返回的模型和授权选项是网页可见集合，Runtime 仍会在每次 Run 再校验一次。

#### 16.9.9 事件到界面映射

| Runtime 事件 | UI 行为 |
|---|---|
| `run.started` | 禁用输入、显示停止按钮 |
| `message.delta` | 增量更新 Assistant 文本 |
| `tool.requested/started` | 新增或更新执行轨迹 |
| `tool.completed/failed` | 更新工具状态和结果 |
| `tool.approval.requested` | 在消息流中插入审批卡片 |
| `agent.delegation.started/completed` | 显示子 Agent 委派节点 |
| `artifact.created` | 显示产物卡片 |
| `usage.recorded` | 更新非敏感用量信息 |
| `run.completed` | 恢复输入、展示最终结果 |
| `run.failed/cancelled/timed_out` | 展示原因和重试入口 |

UI 状态机：

```text
idle → sending → running ↔ waiting_approval → succeeded
                     │
                     ├→ failed
                     └→ cancelled
```

网络中断与 Run 失败分开显示。SSE 断开不等于任务失败，应先查询 Run 实际状态。

#### 16.9.10 安全渲染与上传

- Markdown 先转义 HTML，再应用受限语法；
- 禁止原始 HTML、脚本、事件属性和任意 iframe；
- 链接只允许 `http/https` 与安全相对路径，并设置 `noopener noreferrer`；
- 工具参数和结果使用文本节点展示；
- 附件默认限制 10 MB，服务端再次校验类型、大小和病毒/恶意内容；
- 附件 ID 与租户、Session 绑定，上传后不能跨会话引用；
- 产物通过短时下载地址访问，不使用永久公开 URL；
- 前端事件不包含模型原始请求、内部推理、Secret 或未脱敏参数。

#### 16.9.11 CSP、嵌入来源与桌面 WebView

生产响应头示例：

```http
Content-Security-Policy:
  default-src 'self';
  script-src 'self';
  style-src 'self';
  img-src 'self' data: blob:;
  connect-src 'self';
  font-src 'self';
  frame-ancestors 'self' https://app.example.com;
  base-uri 'none';
  form-action 'self'
```

当前原型为单文件零依赖，使用内联 script/style，便于直接打开；生产构建应拆出静态资源或使用 nonce/hash，再启用严格 CSP。嵌入场景不能再设置 `X-Frame-Options: DENY`，应由 `frame-ancestors` 精确控制来源。

桌面 WebView：

- 使用系统 WebView/Electron BrowserWindow 加载 Chat URL；
- 通过一次性 fragment 令牌交换内存凭证；
- 禁用不受控导航和新窗口；
- 文件下载使用宿主受控目录；
- 原生关闭窗口前调用取消并通知 Runtime；
- 不把模型 Key 写入原生配置文件。

#### 16.9.12 可访问性与响应式

- 所有图标按钮提供 `aria-label`；
- 工具折叠使用原生 `details/summary`；
- 输入支持 Enter 发送、Shift+Enter 换行和中文输入法组合态；
- 审批按钮可通过键盘操作；
- 消息区使用合理 `aria-live`，避免每个 Token 都触发全文朗读；
- 尊重 `prefers-reduced-motion`；
- 760px 以下切换为移动端侧栏；
- 自定义窗口提供 `role=dialog`、`aria-modal` 和焦点恢复。

#### 16.9.13 可观测性与验收

Web 侧只记录非敏感指标：

- 页面加载、SSE 连接和重连；
- 消息发送和 Run 终态；
- 工具卡片展开；
- 审批等待和提交；
- 附件上传；
- 前端错误和 API 错误码。

验收项：

- [ ] iframe 同源嵌入可复用登录态；
- [ ] 跨域一次性令牌不出现在 query、日志和 localStorage；
- [ ] 自定义窗口可打开、关闭并恢复焦点；
- [ ] postMessage 校验来源和 nonce；
- [ ] 流式文本、工具状态、审批、取消和产物实时更新；
- [ ] 拒绝审批后不执行写工具；
- [ ] SSE 重连不重复调用工具；
- [ ] Markdown 和工具结果不能注入 HTML；
- [ ] 移动端无横向溢出；
- [ ] 真实后端适配完成契约测试后才能在页面关闭“演示数据”标识。

#### 16.9.14 运行设置、初始化与 localStorage

Web Chat 顶部的“运行设置”面板包含：

- 模型别名：`default/fast/deep` 等，由 `models` 和后端 `bootstrap` 共同决定；
- 思考等级：只显示当前模型支持的 `off/low/medium/high`；
- 授权模式：`read-only/controlled/auto-approved` 等；
- 动态上下文字段：标签、输入类型、payload 路径和 localStorage 键都由配置生成。

初始化顺序：

```text
配置默认值
→ window.SUPER_AGENT_CONFIG / embed init
→ localStorage 或宿主偏好存储
→ URL query
→ parent postMessage init
→ 用户在设置面板中的主动修改
```

Query 示例：

```text
/super-agent/ui/chat.html?demo=1&workspace_id=ws-1&project_id=P100&model=deep&thinking=high&authorization=controlled&theme=dark
```

Query 参数名不是固定约定，必须由 `initialization.query` 映射。上下文 payload 键也不固定：

```yaml
initialization:
  context:
    - id: workspace
      label: 工作空间
      payload-key: workspace_id
      storage-key: host.global.workspaceId
    - id: project
      label: 项目
      payload-key: project.id
      storage-key: host.global.projectId
```

发送消息时，Chat 将当前设置和上下文作为 Run 快照发送：

```json
{
  "model": "deep",
  "thinking": "high",
  "authorizationMode": "controlled",
  "context": {
    "workspace_id": "ws-1",
    "project": { "id": "P100" }
  }
}
```

规则：

- localStorage 只保存主题、模型偏好、思考等级、授权偏好和非敏感上下文 ID；
- Token、API Key、审批凭证不进入 localStorage；
- `bootstrap` 返回的授权选项优先于网页本地配置；
- 运行中锁定设置，当前 Run 使用启动快照，修改只影响下一 Run；
- `read-only` 在演示模式中会阻止写工具，生产模式由 Runtime 强制执行；
- `auto-approved` 只有服务端明确允许时才生效；
- 模型切换后，不支持的思考等级自动回退到合法值；
- 任意业务标识都可以通过 `payload-key` 映射，不要求使用 `projectId` 或 `project_id`。

原型验证记录（2026-11-24）：

- 真实浏览器视口 716×776，页面可见、无横向溢出、无控制台错误；
- 已验证工具展开、Markdown 渲染、主题切换、新建会话和移动端侧栏；
- 已验证模拟流式输出、批准后继续、拒绝后停止以及运行中取消；
- 已验证 iframe 握手、项目上下文从 P100 切换到 P200；
- 已验证模型、思考等级、授权模式切换及 localStorage 恢复；
- 已验证自定义 payload 键 `project_id`、Query 初始化和父窗口运行设置覆盖；
- 已验证只读模式阻止写操作、自动授权模式跳过演示审批；
- 已验证自定义悬浮窗口打开、关闭和事件回传；
- 真实模型、Spring Boot API、跨域 Embed Token 和 SSE 重连尚未连接后端验证，不能视为已完成生产集成。

#### 16.9.15 宿主接入画像（最终方案）

本节之前的 `initialization`、`localStorage` 和 Embed Token 描述是兼容层，仍然可用，但不再是新接入的推荐方式。

最终方案见 [HOST-INTEGRATION-DESIGN.md](HOST-INTEGRATION-DESIGN.md)，核心变化：

- 用 `super-agent.integration` 统一声明 `auth/user/theme/preferences/context/headers` 的 `read / send / write`；
- 支持无 Token 匿名只读模式，以及 Cookie、自定义 Header、Bearer、跨域 Embed 五种认证形态；
- 支持 refresh token 的宿主托管和 SDK 托管、401 单飞刷新和跨标签同步；
- 新增公开的 `GET /client-config`，在 bootstrap 之前下发非敏感接入配置；
- 服务端使用配置化 `ActorResolver`（`session/jwt/introspection/embed/none/custom`），身份不再依赖客户端自报 Header；
- 旧的 `initialization.context[].storageKey`、`initialization.preferences.*` 仅作为迁移别名，内部转换为 `integration`。

流式输出的最终方案见 [STREAMING-PROTOCOL.md](STREAMING-PROTOCOL.md)：Canonical Event + Transport Adapter（SSE/NDJSON/WebSocket/gRPC）+ Format Adapter，Java/Python/Node 均为一等实现。

---

## 17. 权限与安全

### 17.1 安全边界

```text
外部用户
  → 宿主认证
  → Actor 构造
  → Agent 入口授权
  → 工具可见性
  → 参数校验
  → 业务数据权限
  → 副作用审批
  → Tool Gateway 执行
  → 输出脱敏与审计
```

任何一层都不能省略。

### 17.2 权限效果

- `allow`：直接允许；
- `ask`：进入审批；
- `deny`：拒绝；
- 未匹配：使用 `default`；
- 默认 `default: ask`；
- 子 Agent 权限不得宽于父 Agent 和全局策略；
- 请求级工具集合只能收紧；授权模式可以从 Actor 已授权的模式集合中选择，但 `auto-approved` 必须由服务端角色和资源策略明确预授权，不能视为客户端提权；
- 最终执行权限取“请求模式、Actor 最大权限、全局策略、Agent 策略”的最严交集。

### 17.3 审批动作绑定

审批单绑定：

- Actor；
- Run；
- Agent；
- 工具名；
- 规范化参数哈希；
- 目标资源；
- 过期时间；
- 配置指纹；
- 单次使用状态。

防止“批准一个动作，执行另一个动作”。

审批人必须是宿主认证用户，并同时满足：

- 与请求租户一致；
- 同时拥有该工具的审批角色和目标资源的审批角色；两者是 AND 关系，可由宿主角色组合满足，不能只满足其中之一；
- 没有被配置为禁止审批自己的请求；
- 在职责分离策略要求时，不能与发起者为同一人；
- 只能批准审批单中已经绑定的动作，不能修改工具参数。

审批接口本身也需要对象级鉴权。跨租户审批统一按资源不存在处理。

### 17.4 数据安全

- Secret 只从环境变量、Vault 或 SecretProvider 获取；
- Secret 字段统一使用结构化 `secret-ref`，不使用普通 `${ENV}`，防止宿主提前解析并暴露到配置属性中；
- 禁止在 YAML 中提交明文长期密钥；
- 模型上下文只包含完成任务所需的最小数据；
- 工具结果和日志自动脱敏；
- 外部检索、网页、MCP 返回内容标记为不可信数据；
- 提示词注入不能改变权限策略；
- 对高敏感字段启用禁止外发策略；
- 前端事件不包含模型原始请求、内部链式推理和 Secret。

### 17.5 网络安全

以下规则覆盖模型、MCP、HTTP Power、OpenAPI 发现、Retriever 和所有其他出站入口：

- `security.network` 是统一出站策略：默认拒绝，只有 `allow-hosts` 或 `allow-cidrs` 明确允许的目标才能连接；端口必须命中 `allowed-ports`；
- 远程模型和 MCP 默认 HTTPS；
- HTTP 仅允许显式开发白名单；
- 禁止访问 loopback、私网和云元数据地址，除非显式允许；
- DNS 解析结果必须经过 IP 策略校验，并将已验证地址绑定到本次连接，避免检查后切换；
- 每个新连接和重定向都重新校验目标，默认禁止跨域重定向；
- 校验重定向后的协议、主机、端口和 IP；
- 防护 DNS rebinding；
- 限制响应大小、连接数、重定向次数和超时；
- stdio MCP 使用最小环境变量和工作目录；
- Bean Power 是宿主信任边界内的代码，SDK 不声称能沙箱化任意 Bean；生产只允许部署方审核过的 Bean，其出站请求必须经过统一受控 Client，禁止自行创建不受控连接；
- Skill 脚本在 v1 默认禁用。若未来启用，必须使用独立进程/容器沙箱，限制文件根目录、CPU、内存、时长并默认禁止网络；
- 不可信 stdio MCP 在生产必须由操作系统或容器强制沙箱；仅靠命令白名单不能限制子进程网络，可信预装 MCP 也必须在部署清单中声明其信任级别；
- 浏览器型 MCP 的页面访问由 MCP Server 自身的网络策略控制，并纳入同一域名和私网审批策略；
- 出站目标变更必须能在审计中追溯到配置来源。

### 17.6 多租户

- Session、Run、Memory、Artifact 全部带 `tenantId`；
- 查询必须附带租户条件；
- 缓存键包含租户；
- 工具执行重新验证资源归属；
- 模型 Key 可以按租户路由，但不能交给模型；
- 跨租户委派默认禁止；
- 管理接口与业务接口权限分离。

### 17.7 审计

审计事件至少包含：

- 谁发起；
- 使用哪个 Agent 和配置版本；
- 调用了什么工具；
- 参数脱敏摘要；
- 审批人；
- 执行结果；
- 耗时和用量；
- 关联的业务资源 ID；
- Trace ID。

审计日志应追加写入，不能由 Agent 修改。

### 17.8 资源与滥用控制

- 按租户限制活跃 Run、队列长度、模型请求速率和工具并发；
- 按租户和用户设置 Token、费用和运行时长预算；
- 对模型和 MCP 实施背压、熔断和有限退避；
- 配置全局和租户级 Kill Switch，可立即停止接收新任务或取消全部任务；
- 长任务必须分页消费事件并及时落库，避免内存队列无限增长；
- 用量字段缺失时标记为 `unknown`，不能当作 0；
- 费用以 Provider 的实际计费字段为准，Token 只能作为技术指标，不能随意换算为 Credits 或人民币；
- 请求级用量与会话累计用量分开统计，不能重复累加。

---

## 18. 错误、重试与可靠性

### 18.1 错误分类

| 错误码 | 含义 | 默认可重试 |
|---|---|---|
| `CONFIG_SCHEMA_INVALID` | 配置格式错误 | 否 |
| `AUTH_FAILED` | 认证失败 | 否 |
| `TOKEN_EXPIRED` | 访问令牌过期 | 刷新或重新认证 |
| `TENANT_FORBIDDEN` | 租户或资源越权 | 否 |
| `SESSION_NOT_FOUND` | 会话不存在或不可见 | 否 |
| `RUN_NOT_FOUND` | Run 不存在或不可见 | 否 |
| `RUN_STATE_CONFLICT` | Run 当前状态不接受该操作 | 否 |
| `TENANT_QUOTA_EXCEEDED` | 租户配额或预算耗尽 | 等待配额恢复 |
| `CONFIG_REFERENCE_NOT_FOUND` | 引用的能力不存在 | 否 |
| `CONFIG_SECURITY_OVERLAY_INVALID` | 安全覆盖无法证明单调收紧 | 否 |
| `AGENT_GRAPH_CYCLE` | Agent 图存在环 | 否 |
| `TOOL_CAPABILITY_CONFLICT` | 同一底层能力的 Schema 或副作用冲突 | 否 |
| `MODEL_AUTH_FAILED` | 模型认证失败 | 否 |
| `MODEL_RATE_LIMITED` | 模型限流 | 是，有限退避 |
| `MODEL_TIMEOUT` | 模型超时 | 视情况 |
| `MODEL_TOOL_CALLING_UNSUPPORTED` | 模型不支持工具调用 | 否 |
| `MODEL_THINKING_UNSUPPORTED` | 模型不支持所选思考等级 | 否 |
| `PROTOCOL_VERSION_UNSUPPORTED` | SDK 与 Runtime 协议版本不兼容 | 否 |
| `UNSUPPORTED_CAPABILITY` | 当前语言/部署模式不支持该能力 | 否 |
| `PROTOCOL_VALIDATION_FAILED` | 协议字段或 Schema 不合法 | 否 |
| `TRANSPORT_ERROR` | 底层连接、帧或传输错误 | 视错误类型 |
| `BACKPRESSURE` | 实时订阅超过消费窗口 | 信用恢复或重连 |
| `IDEMPOTENCY_CONFLICT` | 相同幂等键对应不同请求或参数 | 否 |
| `HOST_CALLBACK_REQUIRED` | 当前传输无法调用宿主 Power | 否 |
| `TOOL_NOT_FOUND` | 工具不存在 | 否 |
| `TOOL_ARGUMENT_INVALID` | 工具参数错误 | 可由模型修正一次 |
| `TOOL_PERMISSION_DENIED` | 权限拒绝 | 否 |
| `APPROVAL_TIMEOUT` | 审批超时 | 否 |
| `TOOL_EXECUTION_FAILED` | 工具执行失败 | 取决于错误 |
| `MCP_CONNECTION_FAILED` | MCP 连接失败 | 有限重试 |
| `SESSION_STORE_UNAVAILABLE` | 会话存储不可用，已进入 storage-degraded | 存储恢复后对账 |
| `TOOL_OUTCOME_UNKNOWN` | 工具结果不确定，需要对账 | 禁止盲目重试 |
| `CONTEXT_LIMIT_EXCEEDED` | 上下文超限 | 压缩后重试 |
| `AGENT_STEP_LIMIT_EXCEEDED` | 步数耗尽 | 否 |
| `RUN_TIMEOUT` | Run 超时 | 否 |
| `INTERNAL_ERROR` | 未预期内部错误 | 否 |

### 18.2 重试原则

- 模型限流和网络错误使用指数退避加抖动；
- 写工具只有幂等才自动重试；
- 参数错误交给模型修正，但最多一次；
- 权限拒绝不重试；
- 重试次数、等待时间和原始错误必须记录；
- 不能让子 Agent 无限重试父 Agent 已失败的任务。

### 18.3 降级

- 单个可选 MCP 失败时，可以禁用该 MCP 并继续，但必须告知模型能力缺失；
- 核心模型不可用时 Run 失败，不能伪造成功；
- 子 Agent 失败时 Supervisor 可以重试、改派或报告未完成；
- 不能把 UI Agent 失败伪装成 API 测试成功；
- 输出 Schema 不满足时最多修复一次，否则失败并保留原始结果。

### 18.4 取消

取消需要传播到：

- 当前模型 HTTP 请求；
- 当前工具调用；
- 子 Agent；
- MCP stdio 进程；
- 等待中的审批。

取消是尽力而为，不保证撤销已经完成的副作用。Run 最终状态必须说明是否有未确认的外部操作。

### 18.5 跨语言错误映射

线上错误使用统一信封：

```json
{
  "error": {
    "code": "TOOL_OUTCOME_UNKNOWN",
    "message": "工具结果不确定，需要对账",
    "retryable": false,
    "retryAfter": null,
    "runId": "run-123",
    "toolCallId": "call-100",
    "traceId": "trace-abc",
    "details": {}
  }
}
```

语言映射：

| 语言 | 类型 | 取消 |
|---|---|---|
| Java | `SuperAgentException` | `CancellationException` |
| Python | `SuperAgentError` | `asyncio.CancelledError` |
| Node.js | `AgentError` | `AbortError` |

HTTP 映射：

| HTTP | 典型错误码 |
|---|---|
| 400 | `PROTOCOL_VALIDATION_FAILED`、`TOOL_ARGUMENT_INVALID` |
| 401 | `AUTH_FAILED`、`TOKEN_EXPIRED` |
| 403 | `TOOL_PERMISSION_DENIED`、`TENANT_FORBIDDEN` |
| 404 | `SESSION_NOT_FOUND`、`RUN_NOT_FOUND`、跨租户资源 |
| 409 | `IDEMPOTENCY_CONFLICT`、`RUN_STATE_CONFLICT` |
| 422 | `MODEL_TOOL_CALLING_UNSUPPORTED`、`MODEL_THINKING_UNSUPPORTED` |
| 429 | `MODEL_RATE_LIMITED`、`TENANT_QUOTA_EXCEEDED`、`BACKPRESSURE`（实时订阅，附 `Retry-After`） |
| 500 | `INTERNAL_ERROR` |
| 503 | `SESSION_STORE_UNAVAILABLE`、`MCP_CONNECTION_FAILED` |
| 504 | `MODEL_TIMEOUT`、`RUN_TIMEOUT` |

规则：

- `error.code` 是稳定机器码，不随语言变化；
- `message` 仅用于展示，可本地化；
- HTTP/gRPC/Worker 传输错误包装为 `TRANSPORT_ERROR`，保留 cause；
- 协议版本不兼容返回 `PROTOCOL_VERSION_UNSUPPORTED`；
- Schema 不一致返回 `PROTOCOL_VALIDATION_FAILED`；
- 能力不支持返回 `UNSUPPORTED_CAPABILITY`；
- 取消不是普通失败，不触发自动重试；
- `retryable` 由 Runtime 根据错误类别和幂等性决定，客户端不能自行把写工具改为可重试；
- 三语言断言使用相同错误码和 Run 终态。

---

## 19. 可观测性

### 19.1 Trace

统一 Trace 结构：

```text
traceId
└── runId
    ├── supervisor span
    ├── model span
    ├── tool span
    └── delegation span
        └── subagent run
```

父子 Span 通过 `parentRunId` 和 `delegationId` 关联。

### 19.2 指标

- Run 创建、成功、失败、取消和超时数量；
- Run 与工具 P50/P95/P99 延迟；
- 模型请求次数、输入/输出 Token、延迟和错误；
- 每个 Agent 的步骤、委派和 Token；
- 工具成功率、权限拒绝和审批等待时间；
- MCP 连接状态和工具延迟；
- 上下文压缩次数；
- SessionStore 写入失败；
- 活跃 Run 和并发上限。

### 19.3 日志

结构化日志字段：

```text
timestamp, level, traceId, runId, sessionId, tenantId,
agentId, eventType, toolName, durationMs, configFingerprint,
errorCode, redacted
```

禁止记录：

- API Key、Token、Cookie；
- 完整 Authorization Header；
- 未脱敏工具参数；
- 完整模型请求；
- 用户密码和敏感业务数据。

### 19.4 调试

开发环境可以提供：

- 配置编译追踪；
- 工具选择原因；
- 上下文构成；
- Skill 加载来源；
- MCP Schema；
- 模拟模型响应；
- 事件重放。

生产环境默认关闭原始调试信息。

---

## 20. 测试策略

### 20.1 单元测试

- YAML 解析和未知字段；
- 占位符与 Secret 引用；
- 配置合并和优先级；
- 引用解析、环检测和能力交集；
- Power Schema 校验；
- 提示词组装顺序；
- 上下文预算和压缩；
- 状态机迁移；
- 权限规则和审批动作哈希；
- 错误分类和重试。

### 20.2 契约测试

- 每个模型 Provider 使用固定请求/响应夹具；
- 工具调用、流式分片、超时和限流；
- MCP 初始化、工具发现和结果映射；
- HTTP Power 请求/响应；
- SessionStore 并发和幂等；
- SSE 事件序号和重连。

### 20.3 集成测试

- Spring Boot 上下文自动装配；
- FastAPI/ASGI 集成与异步取消；
- Express/NestJS 集成与 AbortSignal 传播；
- Bean Power、Python callable Power、Node handler Power；
- native 与 local-worker 模式等价；
- 本地 Mock MCP；
- 临时 stdio MCP；
- JDBC SessionStore；
- 审批后恢复；
- 服务重启后取消或恢复；
- 多租户隔离；
- Secret 不出现在日志和诊断中。

### 20.4 端到端场景

测试平台示例：

1. 创建两个子 Agent；
2. 主 Agent 收到复合任务；
3. API Agent 使用 Skill 和 `api-create`；
4. UI Agent 使用 Playwright 和 `ui-create`；
5. 主 Agent 调用 `case-list-create`；
6. 所有写操作经过审批；
7. 返回结构化结果；
8. 校验事件、审计、Token 和配置指纹；
9. 重复请求不重复创建业务资源；
10. 取消 UI 子任务不影响已完成的 API 子任务。

### 20.5 一致性测试

为 Java、Python、Node.js 三语言建立同一组语言无关测试向量：

```text
同一配置 + 同一 Mock 模型脚本 + 同一工具结果
→ 必须产生相同状态迁移、工具调用序列和规范化事件
```

允许文本Token统计等平台差异，但配置语义、安全判断和业务状态不能漂移。

---

## 21. 扩展 SPI

### 21.1 核心 SPI

| SPI | 用途 |
|---|---|
| `ModelProvider` | 新模型协议或动态模型路由 |
| `PowerHandler` | 业务工具执行 |
| `McpTransport` | 新 MCP 传输 |
| `SkillProvider` | 动态 Skill 来源 |
| `SessionStore` | 持久化 |
| `MemoryStore` | 长期记忆 |
| `Retriever` | 知识检索 |
| `ApprovalHandler` | 人工审批 |
| `SecretProvider` | Vault/密钥系统 |
| `ArtifactStore` | 文件和产物 |
| `CompensationHandler` | 外部写操作的人工或自动补偿 |
| `AuthorizationPolicy` | 业务资源鉴权 |
| `Observer` | 日志、指标和审计 |

### 21.2 扩展注册

Java 支持三种方式：

1. Spring Bean；
2. Java `ServiceLoader`；
3. 配置指定 Bean 名称。

扩展注册必须带：

- 唯一 ID；
- 版本；
- 能力声明；
- 所需权限；
- 健康检查；
- 关闭钩子。

### 21.3 扩展隔离

- 工具 Handler 异常不能导致 Runtime 状态损坏；
- 插件不能修改系统提示词和安全策略；
- 扩展只能访问声明的能力；
- 外部代码必须设置超时；
- 动态加载默认关闭。

---

## 22. 版本、兼容与迁移

### 22.1 版本策略

- 配置 Schema 使用独立主版本；
- SDK API 使用语义化版本；
- 模型 Provider、MCP 协议和存储 Schema 分别记录版本；
- 每次 Run 保存 SDK 版本、配置 Schema 和配置指纹；
- 不兼容变更只在新主版本发生。

### 22.2 配置兼容

- v1 拒绝未知字段；
- 废弃字段先给警告并自动迁移一个版本周期；
- 不静默改变权限默认值；
- 不静默把 `ask` 改成 `allow`；
- 配置迁移工具输出 diff 和新指纹。

### 22.3 从官方 SDK 或自研脚本迁移

建议步骤：

1. 列出现有 Agent 提示词、工具和会话逻辑；
2. 将工具迁移为 Power 或 MCP；
3. 将角色拆分为 Supervisor 和 Subagents；
4. 将权限和审批迁移到 `security`；
5. 将会话存储切换到 `SessionStore`；
6. 使用 Mock 模型回放固定任务；
7. 对比工具调用序列和业务结果；
8. 小流量灰度，再切换真实模型。

### 22.4 回滚

- 保留上一版本配置和编译产物；
- Run 创建后不中途切换配置；
- 新配置只影响新 Run；
- 旧 Session 恢复时使用原配置版本或显式迁移；
- 数据库结构变更保持向后兼容。

---

## 23. 实施路线

以下周期为初步估算。Java、Python、Node.js 应作为并行产品轨道推进，而不是先完成 Java 再补包装层。

### 阶段 0：协议与三语言骨架（2～3 周）

- 固化配置、任务、事件、工具和错误 Schema；
- 建立 Java/Python/Node SDK 骨架；
- 实现配置编译器和能力握手；
- 建立 Mock 模型与故障注入；
- 建立共享一致性测试向量；
- 输出能力图谱和协议诊断。

里程碑：同一配置在三种语言中生成相同 `CompiledAgentGraph` 和错误码。

### 阶段 1：参考 Runtime 与 Worker 协议（4～6 周）

- 优先实现 Node.js Reference Runtime；
- 多模型注册、思考等级、授权模式；
- 单 Agent 工具循环和流式事件；
- stdio JSON-RPC Worker；
- Host 工具回调；
- HTTP/SSE 与 WebSocket 传输；
- 基础权限、幂等和审计。

里程碑：Node、Python、Java Client 都能通过同一 Worker 协议完成一次真实工具调用。

### 阶段 2：三语言 Native Runtime（6～8 周，可并行）

- Java Native Runtime 与 Spring Boot Starter；
- Python Native Runtime 与 FastAPI/ASGI 集成；
- Node.js Native Runtime 与 Express/NestJS 集成；
- 统一 SessionStore 契约；
- 初始化、localStorage/宿主偏好和任意上下文映射；
- 三语言核心 API 对等。

里程碑：三种语言在 native 模式下通过同一组单 Agent 一致性测试。

### 阶段 3：多 Agent、会话与恢复（5～7 周）

- Supervisor 委派和子 Agent 隔离；
- Session/Run/Step 状态机；
- 审批、取消、超时和恢复；
- 并行工具与冲突控制；
- `DISPATCHING/OUTCOME_UNKNOWN` 对账；
- 租约、fencing token 和 Outbox/Inbox；
- 断线重放与背压。

里程碑：三语言使用 Mock 模型跑通主子 Agent、审批、取消和重启恢复。

### 阶段 4：扩展与 Web Chat（5～7 周）

- MCP stdio/HTTP/进程内；
- Skill 渐进加载；
- OpenAPI 发现；
- Retriever、Memory 和 ArtifactStore；
- Web Chat 运行设置、iframe 和自定义窗口；
- Embed Token、CSP 和安全渲染；
- Playwright MCP 与 API Skill 实测。

里程碑：三语言宿主都能把完整对话窗口嵌入现有产品。

### 阶段 5：生产化与生态（持续）

- JDBC/PostgreSQL/MySQL 等共享存储；
- 多租户、组织模型路由和额度；
- 压测、故障演练和安全审计；
- Skill/MCP 审核与版本市场；
- 管理控制台和工作流可视化；
- 高级 Provider 与可选插件能力。

里程碑：核心任务语义在三语言、native/Worker/remote 三种模式下通过发布门禁。

---

## 24. 验收清单

### 24.1 配置装配

- [ ] 一份 YAML 可声明模型、主 Agent、子 Agent、Skills、MCP 和 Powers；
- [ ] 拼写错误和未知字段在启动时明确报错；
- [ ] 不存在的引用和循环 Agent 图被拒绝；
- [ ] 自动生成每个 Agent 的最终工具白名单；
- [ ] 每个 Run 可追溯配置指纹；
- [ ] Secret 不出现在诊断和日志中。

### 24.2 多 Agent

- [ ] 主 Agent 可以委派 API 和 UI 子 Agent；
- [ ] 子 Agent 默认使用隔离上下文；
- [ ] 子 Agent 不能使用未授权工具；
- [ ] 委派深度和步数可限制；
- [ ] 子 Agent 返回结构化结果；
- [ ] 父子任务和用量可关联。

### 24.3 工具与扩展

- [ ] Power 参数在调用前后都经过 Schema 校验；
- [ ] HTTP、Bean、MCP Handler 可互换；
- [ ] MCP 工具通过统一网关执行；
- [ ] Skill 按需加载正文和资源；
- [ ] OpenAPI 写操作默认不暴露；
- [ ] 大结果使用 Artifact 或截断策略。

### 24.4 安全

- [ ] 默认拒绝未注册能力；
- [ ] 写操作默认审批；
- [ ] 无审批器时审批请求失败关闭；
- [ ] Actor 来自宿主认证；
- [ ] 工具执行重新检查业务资源权限；
- [ ] 多租户数据、缓存和记忆隔离；
- [ ] 审批人同时具备工具与目标资源审批权限；
- [ ] 外部内容不能覆盖系统安全约束；
- [ ] 所有出站入口执行统一 DNS/IP/端口/重定向策略；
- [ ] 审计包含动作哈希和审批人。

### 24.5 可靠性

- [ ] 重复请求不会重复创建 Run 或业务资源；
- [ ] 写工具非幂等时不自动重试；
- [ ] 服务重启后可恢复审批；
- [ ] `DISPATCHING` 意图重启后进入对账，不盲目重复下发；
- [ ] 存储不可用时进入 `storage-degraded` 并停止派发，恢复后先对账；
- [ ] 取消能传播到模型、工具、MCP 和子 Agent；
- [ ] 外部副作用不会被错误标记为已回滚；
- [ ] 所有终止状态都有明确 result。

### 24.6 多语言与宿主集成

- [ ] Java、Python、Node.js 使用同一配置编译出相同能力图谱；
- [ ] 三语言核心任务状态、事件序号和错误码一致；
- [ ] Maven/Gradle、pip、npm 均可引入 SDK；
- [ ] Spring Boot、FastAPI/ASGI、Express/NestJS 提供适配器；
- [ ] native、local-worker、remote 模式语义一致；
- [ ] 多模型、思考等级、授权模式可请求且由服务端收口；
- [ ] 初始化参数、localStorage 和任意 payload 上下文字段可配置；
- [ ] REST/SSE/WebSocket 与 stdio JSON-RPC 契约一致；
- [ ] Web Chat 支持 iframe 与自定义窗口嵌入；
- [ ] 跨域 Embed Token 一次性交换且不进入 localStorage；
- [ ] 优雅关闭时取消任务并释放资源。

---

## 25. 风险与决策记录

### 25.1 主要风险

| 风险 | 影响 | 应对 |
|---|---|---|
| 配置能力看似万能 | 用户误以为无需业务实现 | 文档和诊断明确 Power Handler 边界 |
| 子 Agent 上下文膨胀 | 高成本、效果下降 | 默认隔离、摘要、工具预算 |
| 工具权限绕过 | 数据泄露或越权 | 统一网关、Actor、能力交集 |
| MCP/技能供应链 | 恶意代码或数据外泄 | 默认不远程安装、固定版本、审核 |
| 非幂等重试 | 重复业务写入 | 幂等键、写工具禁自动重试 |
| 跨系统回滚误解 | 状态不一致 | 补偿接口和明确未回滚标记 |
| 模型协议差异 | 行为不稳定 | Provider 能力矩阵和契约测试 |
| 多实例恢复竞争 | 重复执行 | Run 租约、心跳和所有权 |
| 三语言重复实现 | 能力漂移、维护成本高 | 协议优先、共享测试向量、Worker 模式兜底、发布门禁 |

### 25.2 已采用默认值

- Java、Python、Node.js 核心 SDK 对等，协议和一致性测试先行；
- 支持 native、local-worker、sidecar、remote 四种部署模式；
- 默认 Supervisor + 隔离子 Agent；
- 默认工具权限 `ask`；
- 默认不启用文件、Shell 和远程自动安装；
- 默认持久化不启用内存存储以外的隐式行为；
- 默认不暴露内部原始模型事件；
- 默认子 Agent 不允许继续委派；
- 默认写工具不自动重试；
- 默认模型请求不继承业务数据库凭证。

### 25.3 后续需要产品决策的事项

这些事项不阻塞当前设计，但实现前应确认：

1. 三语言并行开发的团队投入、Reference Runtime 选型和发布节奏；
2. 是否需要组织级模型 Key 路由和额度管理；
3. SessionStore 首发支持哪些数据库；
4. 是否需要内置向量检索，还是只提供 SPI；
5. Skill/MCP 是否建立私有市场；
6. REST/SSE 是否作为独立服务发布；
7. 审批是否提供默认 Web UI；
8. 是否需要工作流可视化编排器。

---

## 26. 官方文档索引

以下为本次设计参考的官方 Agent SDK 文档区全部 28 篇页面，阅读日期为 2026-11-24。

### 快速开始

- [概述](https://docs.qoder.cn/cli/sdk/overview)
- [快速开始](https://docs.qoder.cn/cli/sdk/quick-start)
- [应用集成](https://docs.qoder.cn/cli/sdk/integration-scenarios)

### 核心概念

- [工作原理](https://docs.qoder.cn/cli/sdk/how-it-works)
- [SDK 认证](https://docs.qoder.cn/cli/sdk/authentication)

### 对话与会话

- [多轮对话](https://docs.qoder.cn/cli/sdk/multi-turn-conversation)
- [流式输出](https://docs.qoder.cn/cli/sdk/streaming-output)
- [会话控制](https://docs.qoder.cn/cli/sdk/session-control)
- [外置会话存储](https://docs.qoder.cn/cli/sdk/session-storage)
- [文件快照与回滚](https://docs.qoder.cn/cli/sdk/checkpoint)
- [记忆](https://docs.qoder.cn/cli/sdk/memory)

### 工具与扩展

- [系统提示词](https://docs.qoder.cn/cli/sdk/system-prompt)
- [Tools](https://docs.qoder.cn/cli/sdk/tools)
- [MCP 集成](https://docs.qoder.cn/cli/sdk/mcp)
- [Subagents](https://docs.qoder.cn/cli/sdk/agents)
- [Skills](https://docs.qoder.cn/cli/sdk/skills)
- [Plugins](https://docs.qoder.cn/cli/sdk/plugins)

### 控制与安全

- [权限控制](https://docs.qoder.cn/cli/sdk/permissions)
- [安全扫描](https://docs.qoder.cn/cli/sdk/security-scan)
- [Hooks](https://docs.qoder.cn/cli/sdk/hooks)
- [模型选择](https://docs.qoder.cn/cli/sdk/model-policy)
- [成本和用量](https://docs.qoder.cn/cli/sdk/cost-usage)

### 参考

- [问题排查](https://docs.qoder.cn/cli/sdk/troubleshooting)
- [错误处理与错误码](https://docs.qoder.cn/cli/sdk/errors)
- [SDK References](https://docs.qoder.cn/cli/sdk/references)
- [SDK References - TypeScript](https://docs.qoder.cn/cli/sdk/references-typescript)
- [SDK References - Python](https://docs.qoder.cn/cli/sdk/references-python)
- [SDK References - Java](https://docs.qoder.cn/cli/sdk/references-java)

---

## 27. 最终建议

你的产品定位不应是“另一个能调用大模型的 SDK”，而应是：

> **面向普通业务软件的 Agent 装配层：用一份配置连接模型、角色、知识、MCP 和业务能力，用统一运行时保证多 Agent 协作、安全、会话和可观测性。**

对当前测试平台，合理的落地顺序是：

1. 先固化配置、任务、事件、工具和错误协议，并建立三语言一致性测试；
2. 实现一个 Reference Runtime 和本地 Worker，让三种 Client 尽早共用真实执行链路；
3. 并行交付 Java/Spring Boot、Python/FastAPI、Node.js/Express/NestJS 的核心 SDK；
4. 完成多模型、模型选择、思考等级、授权模式和灵活初始化；
5. 实现 Supervisor + API/UI 子 Agent、会话、审批、取消和恢复；
6. 接入 Playwright MCP、API Skill 和业务 Powers；
7. 交付 Web Chat、iframe/自定义窗口嵌入及 REST/SSE/WebSocket；
8. 用真实测试平台跑通闭环，并在三语言、native/Worker/remote 模式下执行发布门禁。

这样既能满足“引入依赖 + 配置文件即可装配”的体验，又不会把配置系统做成不可维护的提示词拼接器，也不会把 Agent 运行时做成缺乏安全边界或只对 Java 有效的工具执行器。
