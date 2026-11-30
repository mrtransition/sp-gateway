# sp-gateway 优化建议文档

**文档性质**：独立优化建议 + P0 落地记录  
**适用项目**：`https://github.com/mrtransition/sp-gateway.git`  
**文档版本**：v1.11（P0/P1 已实施；Oracle 10g；参数名映射；配置台登录；登录页哈希计算器）  
**说明**：第 2–8 章为基于项目结构分析的优化建议；第 9 章记录 P0 落地、第 10 章记录错误可见性缺陷修复、
第 11 章记录 P1 落地、第 12 章记录 Oracle 10g 兼容性改造、第 13 章记录启动预热缺陷修复；
P2–P3 仍为待实施建议。
已实施部分请以当前代码分支为准。

---

## 1. 文档摘要

`sp-gateway` 的定位不是通用 HTTP 网关，而是**配置驱动的 Oracle 存储过程调用中间件**。其核心价值在于将“逻辑方法名 → 存储过程包”的映射关系从 Java 代码剥离到配置表，实现存储过程接入与变更的零代码或低代码化。

当前架构的核心执行路径可概括为：

```text
请求携带 X-Client-Code
  → ExecutionPlanResolver 解析配置
  → 查询/命中 ExecutionPlan 缓存
  → 构建/复用 SimpleJdbcCall
  → ProcedureExecutor 执行存储过程
  → 结果映射与返回
```

优化不应推翻“配置驱动”的架构选择，而应围绕三条主线展开：

1. **降低单次调用的固定开销**：元数据查询、计划解析、`SimpleJdbcCall` 构建与缓存。
2. **保障缓存与配置的一致性**：避免配置变更导致缓存击穿、旧签名静默执行等问题。
3. **补齐生产级网关治理能力**：超时、熔断、调用方身份兜底、可观测性与结果集管控。

---

## 2. 现状评估

### 2.1 已有合理设计

- `ExecutionPlan` 与 `SimpleJdbcCall` 实例分离缓存，缓存键为 `(clientCode, methodName)`，方向正确。
- 支持通过 `X-Client-Code` 区分调用方配置，具备多租户/多调用方隔离雏形。
- 提供 `SpRefreshEndpoint` 等刷新入口，具备配置热更新意识。
- 使用 `SimpleJdbcCall` 封装 Oracle 存储过程调用，降低了 JDBC 样板代码复杂度。

### 2.2 主要风险点

| 风险域 | 现状风险 |
|---|---|
| 缓存 | 若无界缓存长期增长，存在内存泄漏风险；刷新时 `clear()` 可能造成缓存击穿 |
| 元数据 | 冷启动或缓存未命中时集中查询 `ALL_ARGUMENTS`，可能造成数据库压力尖峰 |
| 执行 | `SimpleJdbcCall` 缺少语句级超时控制，慢过程可能拖垮执行线程池 |
| 一致性 | 配置变更后若未主动失效 `SimpleJdbcCall` 缓存，可能出现“配置已改、执行走旧签名” |
| 安全 | `X-Client-Code` 是隐式授权点，若网关直接暴露，存在伪造调用方编码风险 |
| 可观测性 | 缺少按方法维度的缓存命中率、加载耗时、执行耗时、错误类型与结果行数指标 |
| 结果集 | 大游标全量加载到内存再序列化，存在 OOM 风险 |

---

## 3. 优化原则

1. **不推翻配置驱动架构**：优化目标是让配置驱动更确定、更可观测、更有韧性。
2. **优先消除关键路径隐式开销**：缓存、元数据、`SimpleJdbcCall` 构建是重点。
3. **缓存变更要温和**：避免简单 `clear()`，采用版本号或 stale-while-revalidate。
4. **治理能力网关化**：超时、熔断、调用方身份兜底应成为网关层基础能力。
5. **指标先行**：没有指标就无法判断优化是否生效。

---

## 4. 优化建议清单

### 4.1 P0：立即可做（✅ 已实施，详见第 9 章）

#### P0-1 缓存有界化（✅ 已实施）

**问题**：`CallInstanceCache` 若为无界 `ConcurrentHashMap`，在 `(clientCode, methodName)` 组合长期增长时存在内存泄漏风险。

**建议**：
- 迁移至 Caffeine，设置 `maximumSize` 与 `expireAfterAccess`。
- 缓存键保持 `(clientCode, methodName)`，必要时附加计划版本号。
- 对缓存项设置合理的权重或上限，防止单调用方大量方法挤占内存。

**验收**：压测或长稳运行后，缓存条目数不超过配置上限；无持续增长趋势。

#### P0-2 暴露缓存核心指标（✅ 已实施）

**问题**：缺少命中率与加载耗时数据，无法判断缓存是否真正生效。

**建议**：至少暴露以下指标：
- `sp_gateway_plan_cache_hits_total`
- `sp_gateway_plan_cache_misses_total`
- `sp_gateway_plan_load_seconds`（直方图）
- `sp_gateway_call_cache_size`

**验收**：可通过 Actuator/Prometheus 观察缓存命中率与加载耗时 P99。

#### P0-3 为存储过程调用设置语句级超时（✅ 已实施）

**问题**：`SimpleJdbcCall` 本身不提供语句级超时控制，慢过程可能长期占用执行线程与数据库连接。

**建议**：
- 通过 `JdbcTemplate` 或 `CallableStatement.setQueryTimeout` 设置每次调用的 `queryTimeout`。
- 超时时间可按 `(clientCode, methodName)` 配置，默认值保守设置。
- 超时异常应记录方法维度指标与结构化日志。

**验收**：模拟慢存储过程时，调用在配置超时时间内返回失败，线程池与连接池不被长期占用。

---

### 4.2 P1：短期重点（✅ 已实施，详见第 11 章）

#### P1-1 缓存失效原子化，避免击穿（✅ 已实施）

**问题**：`SpRefreshEndpoint` 若直接 `cache.clear()`，会造成瞬间缓存击穿，所有请求同时回源查库。

**建议**：
- 引入**计划版本号**：配置变更时生成新版本，缓存键附带版本，实现原子替换而非简单清除。
- 或采用 **stale-while-revalidate**：旧缓存标记为 stale，请求可短暂使用旧值，后台异步重建新计划并原子替换。
- 配置变更事件中必须主动失效对应 `SimpleJdbcCall` 缓存，防止旧签名静默执行。

**验收**：刷新配置时，缓存命中率不出现断崖式下跌；无“配置已改、执行走旧签名”问题。

#### P1-2 调用方身份兜底校验（✅ 已实施）

**问题**：`X-Client-Code` 决定使用哪套配置，是隐式授权点。若 `sp-gateway` 被直接暴露，攻击者可伪造该头访问其他调用方专属存储过程。

**建议**：
- 若部署环境能保证上游鉴权网关强制注入，则维持现状并补充部署约束说明。
- 否则在 `sp-gateway` 内部增加**调用方编码白名单校验**或**共享密钥验证**作为兜底。
- 至少增加配置项控制是否启用兜底校验。

**验收**：伪造 `X-Client-Code` 的请求在未授权时被拒绝，并记录审计日志。

#### P1-3 元数据查询单飞与预热（✅ 已实施）

**问题**：`OracleMetadataService` 在缓存未命中时查询 `ALL_ARGUMENTS`。冷启动或首批请求集中触发时，可能造成数据库压力尖峰。

**建议**：
- 对元数据查询加**本地锁 + 单飞（single-flight）**，避免并发重复查询同一方法。
- 应用启动时对已知 `METADATA` 模式方法进行**异步批量预热**。
- 预热失败不影响启动，但需记录指标与日志。

**验收**：冷启动后首批并发请求不会产生重复元数据查询风暴；预热覆盖率可观测。

---

### 4.3 P2：中期增强

#### P2-1 简易熔断与降级

**问题**：频繁超时的存储过程会持续冲击数据库与执行线程池。

**建议**：
- 对 `(clientCode, methodName)` 维度实现简易熔断：连续 N 次超时或失败后，在冷却窗口内直接返回“服务暂时不可用”。
- 熔断状态与恢复事件暴露指标。
- 熔断阈值可配置，默认保守。

**验收**：模拟持续超时方法时，网关在阈值后快速失败，数据库连接池压力下降。

#### P2-2 结构化阶段日志与 traceId

**问题**：当前难以将“一次调用慢”定位到具体阶段。

**建议**：
- 请求入口生成 `traceId`，写入响应头如 `X-Sp-Trace-Id`。
- 在关键节点打印结构化阶段日志：配置解析、计划缓存查找、元数据查询、JDBC 执行、结果映射。
- 日志中包含 `clientCode`、`methodName`、`traceId`、阶段耗时。

**验收**：任意慢调用可通过 `traceId` 定位到具体阶段与耗时。

#### P2-3 按方法维度暴露执行指标

**建议**：暴露以下指标，按 `clientCode`、`methodName` 打标签：
- `sp_gateway_execution_duration_seconds`（直方图）
- `sp_gateway_execution_errors_total`（按错误类型）
- `sp_gateway_result_rows`（结果行数分布）

**验收**：可直接回答“哪个存储过程调用最慢/最容易出错/返回结果最大”。

---

### 4.4 P3：长期完善

#### P3-1 结果集大小管控

**问题**：存储过程返回的 `CURSOR` 可能非常大，全量 `List` 化存在 OOM 风险。

**建议**：
- 记录并监控结果行数。
- 对超过阈值的游标提供**流式返回**或强制分页配置。
- 结果行数阈值可按方法配置。

**验收**：大游标调用不会导致网关 OOM；结果行数指标可观测。

#### P3-2 参数类型兼容性预检

**问题**：`DECLARED` 模式下参数类型与 `SQL_TYPE` 由配置表定义。配置错误可能在执行时抛出难以排查的 JDBC 异常。

**建议**：
- 在计划加载阶段做轻量类型兼容性预检。
- 将错误提前到配置生效时刻，而非首次调用时刻。
- 预检失败时拒绝加载该计划并记录明确错误信息。

**验收**：错误配置在生效阶段即被拒绝，并给出可读错误原因。

#### P3-3 连接池与执行线程池匹配校验

**建议**：
- 确认 HikariCP `maximumPoolSize` 与网关并发执行线程数匹配。
- 若使用自定义线程池执行存储过程调用，线程池大小不应超过数据库连接池可用连接数。
- 启动时输出配置校验日志或指标。

**验收**：高并发下线程不会在获取连接处长时间阻塞，P99 延迟可控。

---

## 5. 实施路线图

| 阶段 | 时间建议 | 主要内容 | 交付物 |
|---|---|---|---|
| 第一阶段 | 1–2 周 | P0：缓存有界化、缓存指标、语句级超时 ✅ **已完成** | 缓存上限配置、Prometheus 指标、超时配置（见第 9 章） |
| 第二阶段 | 2–4 周 | P1：原子失效、调用方兜底、元数据单飞/预热 ✅ **已完成** | 计划版本号、白名单/密钥校验、单飞锁与预热任务（见第 11 章） |
| 第三阶段 | 4–6 周 | P2：熔断、traceId、方法维度指标 | 熔断器、结构化日志、执行指标面板 |
| 第四阶段 | 6 周以后 | P3：结果集管控、类型预检、连接池匹配 | 流式/分页选项、预检报告、启动校验 |

---

## 6. 验收指标建议

| 指标 | 目标 |
|---|---|
| 计划缓存命中率 | 稳定运行后 > 90%（视调用分布调整） |
| 计划加载耗时 P99 | 不超过配置阈值，且可观测 |
| 慢调用定位时间 | 通过 `traceId` 在分钟级定位到阶段 |
| 配置刷新期间错误率 | 不因缓存清除出现明显尖峰 |
| 超时调用对连接池影响 | 慢过程不会长期占用连接 |
| 伪造 `X-Client-Code` | 未授权时被拒绝并审计 |
| 大游标调用 | 不导致 OOM，结果行数可观测 |

---

## 7. 风险与注意事项

1. **缓存版本化需兼容现有刷新入口**：引入计划版本号时，需保证 `SpRefreshEndpoint` 行为向后兼容。
2. **超时时间不宜过短**：存储过程可能存在合理长耗时，默认值应结合业务基线设定。
3. **熔断需避免误伤**：阈值与冷却窗口应可配置，初期建议只观察不强制降级。
4. **调用方兜底校验可能影响现有调用方**：应通过配置开关灰度启用。
5. **结果集流式返回涉及 API 契约变更**：需评估调用方兼容性，优先以监控和阈值告警过渡。
6. **所有优化应以指标验证**：避免“凭感觉优化”，每个阶段应有前后对比数据。

---

## 8. 结论

`sp-gateway` 的配置驱动存储过程调用架构在特定场景下具有合理性和实用价值。当前最值得投入的优化不是重构架构，而是：

1. **让缓存有界、可观测、可原子替换**；
2. **让存储过程调用具备超时与熔断护栏**；
3. **让调用方身份与配置隔离具备兜底安全**；
4. **让慢调用与异常可按方法维度诊断**。

建议按 P0 → P1 → P2 → P3 分阶段推进，每个阶段以指标验收，确保优化可度量、可回滚、可持续。
---

## 9. P0 落地记录与缺陷修复（v1.2）

本章记录 P0 三项建议的实际实施内容、配置变更与验证证据，以及实施过程中发现并修复的
「过程回填错误码被吞掉」缺陷（9.7）。P0 之外的内容保持建议状态。

### 9.1 变更总览

| 建议项 | 落地实现 | 主要代码 |
|---|---|---|
| P0-1 缓存有界化 | `ExecutionPlanCache` / `CallInstanceCache` 由无界 `ConcurrentHashMap` 改为 Caffeine（`maximumSize` + 可选 `expireAfterAccess`/`expireAfterWrite`）；TTL 由整表定时清除改为逐条过期 | `cache/ExecutionPlanCache.java`、`cache/CallInstanceCache.java` |
| P0-2 暴露缓存指标 | 新增 `GatewayMetrics`，注册命中/未命中计数、加载耗时直方图、两个缓存的条目数 Gauge；引入 `micrometer-registry-prometheus` 并暴露 `/actuator/prometheus` | `metrics/GatewayMetrics.java`、`pom.xml`、`application.properties` |
| P0-3 语句级超时 | 按 `(调用方, 方法)` 解析超时秒数，用带 `setQueryTimeout` 的 `JdbcTemplate` 构建 `SimpleJdbcCall`；超时归因（ORA-01013 / `SQLTimeoutException`）记指标与结构化告警 | `ProcedureExecutor.java`、`CallInstanceCache.java`、`SpGatewayProperties.java` |

依赖变更（`pom.xml`）：

```xml
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
<dependency>
    <groupId>com.github.ben-manes.caffeine</groupId>
    <artifactId>caffeine</artifactId>
</dependency>
```

两者版本均由 Spring Boot 2.7.18 BOM 管理（micrometer 1.9.17 / caffeine 2.9.3），不额外指定版本。

### 9.2 P0-1：缓存有界化

**实施要点**

- `ExecutionPlanCache`：`Caffeine.maximumSize(plan-cache-max-size)`；`plan-cache-ttl-seconds > 0` 时
  追加 `expireAfterWrite`。过期/淘汰（`RemovalCause.wasEvicted()`）时连带失效该方法的
  `SimpleJdbcCall`，避免"新计划 + 旧句柄"。
- `CallInstanceCache`：`maximumSize(call-cache-max-size)`；`call-cache-expire-seconds > 0` 时追加
  `expireAfterAccess`。缓存键为 `CLIENT_CODE \u0000 METHOD_NAME \u0000 TIMEOUT_SECONDS`。
- 键结构支持带前缀失效：`invalidate(client, method)` 按前缀清理，`invalidateMethodAcrossClients(method)`
  解析键中的方法名段清理，与原有的"方法名级别刷新"语义保持一致。

**新增配置**

```properties
sp-gateway.plan-cache-max-size=2000
sp-gateway.call-cache-max-size=512
sp-gateway.call-cache-expire-seconds=0   # 0 = 不按访问时间过期，仅受 maximumSize 约束
```

**验收对照**：条目数不超过配置上限 ✅（`ExecutionPlanCacheTest.maxSizeBoundsCacheEntries`
在 `maximumSize=3` 下写入 50 个键，断言实际条目数 ≤ 3）。

### 9.3 P0-2：缓存核心指标

**暴露的指标**（`/actuator/prometheus`）：

| 建议指标 | 实际指标名 | 类型 |
|---|---|---|
| `sp_gateway_plan_cache_hits_total` | `sp_gateway_plan_cache_hits_total` | Counter |
| `sp_gateway_plan_cache_misses_total` | `sp_gateway_plan_cache_misses_total` | Counter |
| `sp_gateway_plan_load_seconds` | `sp_gateway_plan_load_seconds`（含 `le` 分桶） | Histogram |
| `sp_gateway_call_cache_size` | `sp_gateway_call_cache_size` | Gauge |
| （补充） | `sp_gateway_plan_cache_size` | Gauge |
| （补充，服务 P0-3） | `sp_gateway_execution_timeouts_total{method}` | Counter |

实现注意点：

- Counter/Timer 通过 `Builder` + `description` 注册，Gauge 使用 `strongReference(true)`，
  避免目标被回收后指标静默变成 NaN。
- 加载耗时只在缓存未命中路径记录，热路径仅一次 `getIfPresent` + 一次计数自增。
- Prometheus 导出显式声明 `management.metrics.export.prometheus.enabled=true`：
  实测部分环境会把 `management.metrics.export.defaults.enabled` 置为 false，导致只装配
  `simpleMeterRegistry`、`/actuator/prometheus` 不可用。

**验收对照**：可通过 Actuator/Prometheus 观察命中率与加载耗时 P99 ✅
（应用实测抓取结果，见 9.5）。

### 9.4 P0-3：语句级超时

**实施要点**

- 新增 `sp-gateway.query-timeout-seconds`（全局默认）与 `sp-gateway.method-query-timeouts`
  （按 `调用方.方法名` 覆盖）。
- 超时下沉到 JDBC 层：`CallInstanceCache` 按超时值维护 `JdbcTemplate`（`setQueryTimeout`），
  用它构建 `SimpleJdbcCall`。Spring 的 `JdbcTemplate` 会在 `applyStatementSettings` 阶段把
  queryTimeout 设置到 `CallableStatement`，无需手写 `CallableStatementCreator`。
- 超时参与缓存键，因此同一方法的不同超时配置各有独立句柄；超时 0 直接复用原
  `procedureJdbcTemplate`，未配置时行为与改造前完全一致。
- 超时归因：`ORA-01013` 或 `SQLTimeoutException` → 记 `sp_gateway_execution_timeouts_total{method}`
  并打印 WARN（含 client / method / procedure / 超时秒数）；其他错误不计为超时，避免把人工
  `KILL SESSION` 误判为超时。

**解析顺序**：请求调用方键 → 实际命中配置行（含回退到 `*`）键 → 全局默认。
调用方编码大小写不敏感；非法覆盖值（非数字、≤0）回退到全局默认。

**验收对照**：慢过程在配置超时内返回失败 ✅
（用 Oracle 12.2 + ojdbc8 21.9 实测，`setQueryTimeout(1)` 的查询在约 2.0 s 后以
`SQLTimeoutException` / `errorCode=1013` / `sqlState=72000` 返回，与代码的两条判定分支一致）。

### 9.5 验证记录

**构建与测试**：`mvn -o test` → `Tests run: 69, Failures: 0, Errors: 0`。

新增测试覆盖：

| 测试类 | 覆盖点 |
|---|---|
| `cache/ExecutionPlanCacheTest` | 命中不重复解析、命中/未命中/加载耗时计数、`maximumSize` 生效、跨调用方失效 |
| `cache/CallInstanceCacheTimeoutTest` | 超时落到 `JdbcTemplate.getQueryTimeout()`、相同超时复用实例、前缀失效与跨调用方失效 |
| `config/SpGatewayPropertiesTimeoutTest` | 超时解析顺序、大小写归一、非法值回退、默认上限值 |
| `executor/ProcedureExecutorTimeoutTest` | ORA-01013 计入超时指标、普通 ORA 错误不计为超时、正常路径不受影响 |
| `P0WiringSmokeTest` | Spring 上下文装配 Caffeine/Micrometer/Prometheus，`scrape()` 文本含全部 P0 指标名 |

**真实运行验证**（连接测试库 Oracle 12c，端口 18101）：

```text
GET /actuator/prometheus
# HELP sp_gateway_plan_cache_hits_total 执行计划缓存命中次数
# TYPE sp_gateway_plan_cache_hits_total counter
sp_gateway_plan_cache_hits_total{application="sp-gateway",} 1.0
# HELP sp_gateway_plan_cache_misses_total 执行计划缓存未命中次数
# TYPE sp_gateway_plan_cache_misses_total counter
sp_gateway_plan_cache_misses_total{application="sp-gateway",} 1.0
# HELP sp_gateway_plan_cache_size 执行计划缓存条目数
# TYPE sp_gateway_plan_cache_size gauge
sp_gateway_plan_cache_size{application="sp-gateway",} 1.0
# HELP sp_gateway_call_cache_size SimpleJdbcCall 实例缓存条目数
# TYPE sp_gateway_call_cache_size gauge
sp_gateway_call_cache_size{application="sp-gateway",} 0.0
```

首次调用未命中、第二次调用命中，Gauge 随缓存建立而变化，说明指标真实反映缓存行为。

超时构建日志：

```text
Built SimpleJdbcCall for method [getById], procedure [PKG_PAT_MASTER_INDEX.p_get_by_id], queryTimeout=2s
```

以 `--sp-gateway.query-timeout-seconds=2` 启动时该值为 `2s`；未配置超时时为 `0s`，
且不修改 `JdbcTemplate.getQueryTimeout()` 的默认 `-1`。

方法级覆盖同样生效（`--sp-gateway.query-timeout-seconds=1` 且
`--sp-gateway.method-query-timeouts[GONGZHONGHAO.getById]=7`）：

```text
Built SimpleJdbcCall for method [getById], procedure [PKG_PAT_MASTER_INDEX.p_get_by_id], queryTimeout=7s
```

说明"请求调用方键优先于全局默认"的解析顺序在真实运行中生效。

**刷新端点回归**（改造后语义与返回格式不变）：

```text
POST /actuator/sp-refresh/getById  → {"refreshed":"getById"}
POST /actuator/sp-refresh          → {"refreshed":"ALL"}
刷新后 sp_gateway_plan_cache_size = 0，sp_gateway_call_cache_size = 0
```

### 9.6 行为兼容性与已知限制

**兼容性**

- 未设置任何超时配置时，`SimpleJdbcCall` 使用原 `procedureJdbcTemplate`，调用行为与改造前一致。
- 刷新端点 `POST /actuator/sp-refresh[/{methodName}]` 的语义与返回格式未变。
- `SimpleJdbcCall` 缓存键在原有 `client\0method` 之后追加 `\0timeout` 段。未配置超时时该段恒为 `0`，
  所有请求仍共用同一个实例，行为与改造前等价；仅当某方法配置了超时才会衍生出额外条目。
- 配置表结构与 DDL 无变更，无需数据库迁移。

**已知限制（属于 P1/P2/P3 范围，本次未做）**

- 刷新仍是"方法名级别清除"而非版本号原子替换，一次 `invalidateAll` 仍会让后续请求集中回源
  （P1-1）。TTL 已改为逐条过期，不再周期性整体击穿。
- 未对元数据查询加单飞/预热覆盖率指标（P1-3）。
- `X-Client-Code` 仍无兜底校验（P1-2），部署上仍需依赖上游鉴权网关。
- 超大游标仍全量 `List` 化（P3-1）；本次只在计划加载路径记录了耗时，尚未按方法记录结果行数。
- `sp_gateway_execution_timeouts_total` 的 `method` 标签会随方法数增长，方法数量极大时需评估
  指标基数（P2-3 一并处理）。
- 未按方法维度记录执行耗时/错误/结果行数（P2-3 / P3-1）；过程回填错误的指标化见 10.7。

> P0 之外另修复了一个功能缺陷「过程回填错误码被吞掉」，见第 10 章。

---

## 10. 缺陷修复：过程回填错误码被吞掉（v1.2）

本节记录一个**与 P0 无关、但危害更大的功能缺陷**：存储过程执行失败时，调用方看不到任何错误。

### 10.1 现象

`getById`（`RESULT_MODE=CURSOR`）查一个不存在的患者，返回：

```json
{"code": "OK", "method": "getById", "client": "GONGZHONGHAO",
 "costMs": 957, "data": {"curResult": []}}
```

`queryPage` 在过程内部报 `ORA-01745: 无效的主机/绑定变量名` 时，返回同样是 `OK` + 空游标，
日志里也没有任何 WARN/ERROR。这类失败是**瞬态**的（同一条过程在库侧恢复后即可正常返回），
因此更难靠"结果为空"察觉——这恰恰是必须显式识别错误码的原因。

### 10.2 根因（两个独立缺陷叠加）

**缺陷 A：CURSOR 模式丢弃非游标 OUT 参数**

`ProcedureExecutor.organizeResult` 在 `RESULT_MODE=CURSOR` 分支里只收集
`Direction.OUT && isCursorType(sqlType)` 的参数：

```java
// 修复前
case CURSOR:
    for (ParamDefinition p : plan.getParams()) {
        if (p.getDirection() == Direction.OUT
                && SqlTypeMapper.isCursorType(p.getSqlType())) {   // ← 只留游标
            ...
        }
    }
```

配置里明明声明了 `O_ERR_CODE`、`O_ERR_MSG`（实测 `SP_PARAM_DEF` 中 position 3、4），
但它们在返回结果整理阶段被直接跳过，**响应里根本没有这两个字段**。

**缺陷 B：从不检查过程回填的错误码**

Oracle 过程的典型写法会吞掉异常：

```sql
EXCEPTION WHEN OTHERS THEN
  O_ERR_CODE := SQLCODE;   -- 例如 -1745
  O_ERR_MSG  := SQLERRM;   -- 例如 ORA-01745: 无效的主机/绑定变量名
```

此时 `call.execute()` 正常返回、不抛异常，`doExecute` 的 `catch` 不会进入，
网关于是按"成功"组装响应。

### 10.3 实测证据

用 JDBC 直连同一套库、同一条过程，打印全部 OUT 参数（`OutProbe`）。

**故障发生时段**（数据侧异常，过程内部被 `WHEN OTHERS` 捕获）：

```text
--- queryPage (MEDREC) ---
  pid=  total=3211666 O_ERR_CODE=[-1745] O_ERR_MSG=[ORA-01745: 无效的主机/绑定变量名] rows=0
  pid=X total=0       O_ERR_CODE=[-1745] O_ERR_MSG=[ORA-01745: 无效的主机/绑定变量名] rows=0
```

**同时刻网关响应**（同一参数）：

```text
POST /api/execute/queryPage  →  {"code":"OK","data":{"curResult":[]}}
```

结论清晰：**过程确实失败并回填了错误码，网关只是没有把它带出来。**

**库侧恢复后的同一探测**（说明该失败是瞬态，过程本身正常）：

```text
  pid= total=3211666 O_ERR_CODE=[0] O_ERR_MSG=[成功] rows=20
```

因此这个缺陷的实际危害是：**任何一次瞬态的过程内失败，都会静默变成"空结果"**，
调用方无从区分"确实没有数据"和"查询出错"。

### 10.4 修复内容

| 文件 | 改动 |
|---|---|
| `executor/ProcedureExecutor.java` | ① `CURSOR` 分支改为返回所有非 IN 参数（游标 + 全部 OUT 标量）；② 新增 `checkReportedError`，按参数名识别 `ERR_CODE`/`ERR_MSG` 并按 `success-error-codes` 判定；③ `catch` 中透传 `SpProcedureReportedException`，不被统一包装覆盖 |
| `exception/SpProcedureReportedException.java` | 新增：携带 `reportedCode`（原始值）与 `oraCode`（绝对值） |
| `exception/GlobalExceptionHandler.java` | 新增 `SP_PROCEDURE_ERROR` 响应（HTTP 500），含排查提示 |
| `config/SpGatewayProperties.java` | 新增 `detect-reported-error`、`success-error-codes`、`isReportedSuccess(...)` |

**错误码参数名识别规则**（大小写、下划线不敏感，允许 `O_`/`P_` 前缀）：

- 错误码：以 `ERRCODE` 或 `ERRORCODE` 结尾；
- 错误信息：以 `ERRMSG` / `ERRMESSAGE` / `ERRORMSG` / `ERRORMESSAGE` 结尾。

**成功判定**：`null`、空串、以及 `sp-gateway.success-error-codes`（默认 `0,-1`）中的值。

### 10.5 修复后行为（实测）

过程回填非成功错误码 → 明确的失败响应（用故障时段的实测报文）：

```json
{
  "code": "SP_PROCEDURE_ERROR",
  "method": "queryPage",
  "procedure": "MEDREC.PKG_PAT_MASTER_INDEX.p_query_page",
  "schema": "MEDREC",
  "reportedCode": "-1745",
  "oraCode": 1745,
  "message": "ORA-01745: 无效的主机/绑定变量名",
  "hint": "存储过程已正常返回，但通过 OUT 参数回填了错误码。这类失败不会抛 JDBC 异常，需按 ORA 错误码排查过程内部逻辑。"
}
```

HTTP 状态码为 `500`（与 `SP_EXECUTION_ERROR` 一致）。

正常调用与"确实查无数据"两种情况仍返回 `OK`，但能看到错误码，可与失败区分：

```json
// 正常有数据
{"code":"OK","data":{"curResult":[{...}],"oErrCode":"0","oErrMsg":"成功"}}

// 确实查无此人（过程回填成功码）
{"code":"OK","data":{"curResult":[],"oErrCode":"0","oErrMsg":"成功"}}
```

关闭检测（`detect-reported-error=false`）时回到不抛异常的行为，但错误码仍随 `data` 返回：

```json
{"code":"OK","data":{"oErrCode":"-1006","oErrMsg":"ORA-01006: 绑定变量不存在"}}
```

### 10.6 验证记录

`mvn -o test` → **75 个测试全部通过**（新增 6 个）：

| 测试 | 覆盖点 |
|---|---|
| `cursorModeKeepsScalarOutParams` | CURSOR 模式返回 `oErrCode`/`oErrMsg`（缺陷 A） |
| `reportedErrorCodeFailsTheCall` | `-1745` → `SP_PROCEDURE_ERROR`，`oraCode=1745`（缺陷 B） |
| `successCodesAreConfigurableAndEmptyMeansSuccess` | 自定义成功码、空串/null 视为成功 |
| `detectionCanBeDisabledForBackwardCompatibility` | 开关关闭时回到旧行为且错误码仍可见 |
| `outParamsModeStillReturnsAllOutValues` | OUT_PARAMS 模式未回归 |
| `originalKeyStyleKeepsParameterNamesWhenReported` | `result-key-style=original` 下键名为原始大写 |

端到端实测（真实 Oracle 12c，3 种客户端配置）：

| 场景 | 修复前 | 修复后 |
|---|---|---|
| `getById` 正常有数据 | `OK`，只有 `curResult` | `OK`，`curResult` + `oErrCode=0` + `oErrMsg=成功` |
| `getById` 查无此人 | `OK`，`curResult=[]`（无法区分成功/失败） | `OK`，`curResult=[]` + `oErrCode=0`（明确是"无数据"） |
| `queryPage` 过程内 ORA-01745 | `OK`，`curResult=[]`（错误完全丢失） | `500 SP_PROCEDURE_ERROR`，`reportedCode=-1745`、`oraCode=1745`、`message=ORA-01745...` |
| `detect-reported-error=false` | — | `OK`，但 `data.oErrCode=-1006` 仍可见 |

> `queryPage` 的 ORA-01745 是数据侧瞬态故障，库侧恢复后再测即正常返回 20 行；上表"修复后"
> 一行取自故障时段与构造场景的实测结果。

### 10.7 兼容性与风险

**兼容性影响（需关注）**

- `RESULT_MODE=CURSOR` 的响应体**新增了非游标 OUT 字段**（如 `oErrCode`、`oErrMsg`、`oTotal`）。
  只按 `data.curResult` 取值的调用方不受影响；若调用方做了"响应字段数量/白名单"校验，需同步调整。
- 非成功错误码由 `OK` 变为 `500 SP_PROCEDURE_ERROR`，**这是行为变更**。
  如有过程用 `-1`、`'S'`、`'Y'` 等自定义值表示成功，必须先加入 `success-error-codes`，
  否则正常调用会被判为失败。也可用 `detect-reported-error=false` 灰度关闭。

**遗留限制**

- 错误码识别依赖参数命名约定。若过程把错误码命名为 `V_RET`、`OUT_FLAG` 等非约定名，
  不会被自动识别（但会作为普通 OUT 字段返回，仍可见）。
- `RESULT_MODE=NONE` 不返回任何 OUT 参数，因此该模式下错误码依然不可见；
  需要错误可见的过程应改用 `OUT_PARAMS` 或 `CURSOR`。
- 未把"过程回填错误"计入独立的执行错误指标（P2-3 方法维度指标时一并处理）。

---

## 11. P1 落地记录（v1.3）

本章记录 P1 三项建议的实施内容、配置项与验证证据。P1 之外的 P2/P3 仍为建议状态。

### 11.1 变更总览

| 建议项 | 落地实现 | 主要代码 |
|---|---|---|
| P1-1 缓存失效原子化 | 引入**计划版本号**：缓存键与 `SimpleJdbcCall` 键都附带版本；刷新只递增版本 + 失效句柄，不清空缓存。可选 stale-while-revalidate | `cache/ExecutionPlanCache.java`、`cache/CallInstanceCache.java`、`plan/ExecutionPlan.java` |
| P1-2 调用方身份兜底 | 新增 `ClientAuthorizer`：`off` / `whitelist` / `secret` 三档，拒绝写入独立审计 logger 与指标 | `security/ClientAuthorizer.java`、`config/ClientAuthConfig.java`、`api/SpExecuteController.java` |
| P1-3 元数据单飞与预热 | 计划加载单飞 + `OracleMetadataService` 查询单飞 + 启动异步预热 METADATA 方法 | `cache/ExecutionPlanCache.java`、`metadata/OracleMetadataService.java`、`cache/PlanEagerLoadRunner.java` |

新增配置：

```properties
# P1-1
sp-gateway.refresh-strategy=version
sp-gateway.stale-while-revalidate-seconds=0

# P1-2
sp-gateway.client-auth-mode=off
sp-gateway.client-whitelist-from-config=true
sp-gateway.client-secret-header=X-Client-Secret

# P1-3
sp-gateway.single-flight-enabled=true
sp-gateway.metadata-warmup-enabled=true
sp-gateway.metadata-warmup-threads=2
```

### 11.2 P1-1：缓存失效原子化

**为什么原实现会击穿**：刷新走 `cache.clear()` + `callCache.invalidateAll()`，
清空后所有在途请求同时回源查配置表，命中率瞬间归零。

**当前实现**

- 缓存键：`CLIENT_CODE \0 METHOD_NAME \0 VERSION`。
  方法级版本 `AtomicLong` 与全局代际共同参与，保证"批量失效后尚未建立版本号的键"也会换新键。
- `invalidate(client, method)`：只递增该方法版本 + 失效对应句柄，**不清除缓存条目**。
- `invalidateMethodAcrossClients(method)`：递增该方法名下所有已登记版本 + 全局代际，
  未枚举到的调用方下次访问自动落到新版本。
- `invalidateAll()`：先清句柄，再递增全局代际与所有方法版本（仍是 O(方法数) 的轻量操作，不查库）。
- `SimpleJdbcCall` 键追加 `planVersion` 段：配置变更后新计划必然拿到新句柄，
  彻底消除"配置已改、执行走旧签名"。
- 旧条目随 Caffeine 的 `maximumSize` / `expireAfterWrite` 自然淘汰，不做同步清理。
- 可选 stale-while-revalidate：`stale-while-revalidate-seconds > 0` 时，
  版本刚切换且新版本尚未加载完成，先返回旧版本并后台重建。

**验收对照**（真实运行，端口 18120）

连续刷新 3 次期间**没有任何回源**：

```text
刷新前 hits/misses: 5.0/2.0
刷新 3 次后:        5.0/2.0        ← misses 未增加，说明没有击穿
刷新后再调 3 次:    7.0/3.0        ← 只有首次回源，其余命中新版本
sp_gateway_plan_version_invalidations_total{method="getById"} 3.0
```

### 11.3 P1-2：调用方身份兜底校验

**三档模式**

| 模式 | 行为 | 适用 |
|---|---|---|
| `off`（默认） | 不校验，完全兼容改造前 | 部署在上游鉴权网关之后，由网关强制注入 `X-Client-Code` |
| `whitelist` | 只接受显式白名单 ∪ 配置表中出现过的 `CLIENT_CODE` | 网关可被内网直接访问 |
| `secret` | 在 whitelist 基础上要求 `X-Client-Secret` 与配置一致 | 网关暴露面较大 |

**实现要点**

- 校验发生在 `SpExecuteController` 进入 `ProcedureExecutor` **之前**：未授权请求不会触达存储过程。
- 拒绝返回 `401 CLIENT_NOT_AUTHORIZED`，且不区分"方法不存在"与"无权访问"，避免越权探测。
- 密钥比较使用 `MessageDigest.isEqual`（常量时间），避免时序侧信道。
- 审计日志走独立 logger `SP_GATEWAY_AUDIT`（ALLOW/DENY 都留痕），**不记录密钥内容**。
- 白名单来源：显式配置 + 配置表 `SELECT DISTINCT CLIENT_CODE`（30 秒缓存）；
  配置表不可用时**退化为只认显式白名单**，既不静默放行也不整体拒绝。
- 公共配置 `*` 不属于越权面（不指向任何调用方专属过程），secret 模式下仍要求密钥。
- 模式配置笔误按 `off` 处理，避免一个拼写错误导致全站拒绝。

**验收对照**（`--sp-gateway.client-auth-mode=secret --sp-gateway.client-whitelist=GONGZHONGHAO --sp-gateway.client-secrets[GONGZHONGHAO]=s3cr3t`）

```text
1) X-Client-Code: FAKE_CLIENT                       → 401 unknown_client
2) X-Client-Code: GONGZHONGHAO（无密钥）             → 401 secret_missing
3) X-Client-Code: GONGZHONGHAO + Secret: wrong      → 401 secret_mismatch
4) X-Client-Code: GONGZHONGHAO + Secret: s3cr3t     → 200 OK
```

审计日志：

```text
SP_GATEWAY_AUDIT : client-auth DENY mode=secret client=FAKE_CLIENT method=getById reason=unknown_client
SP_GATEWAY_AUDIT : client-auth DENY mode=secret client=GONGZHONGHAO method=getById reason=secret_missing
SP_GATEWAY_AUDIT : client-auth ALLOW mode=secret client=GONGZHONGHAO method=getById
```

指标：

```text
sp_gateway_client_auth_rejects_total{client="FAKE_CLIENT",reason="unknown_client"} 1.0
sp_gateway_client_auth_rejects_total{client="GONGZHONGHAO",reason="secret_missing"} 1.0
sp_gateway_client_auth_rejects_total{client="GONGZHONGHAO",reason="secret_mismatch"} 1.0
```

### 11.4 P1-3：元数据单飞与预热

**单飞覆盖两处**

1. **计划加载**（`ExecutionPlanCache`）：键为 `client \0 method \0 version`，
   并发未命中只有一个线程真正 `resolver.resolve`，其余等待同一 `CompletableFuture`。
   领头线程失败时跟随者各自重试一次，不把瞬时异常扩散成风暴。
2. **元数据查询**（`OracleMetadataService.queryArgs`）：键为 `owner \0 package \0 procedure`，
   并发查询同一签名只打一次 `ALL_ARGUMENTS`。

**预热**

- `PlanEagerLoadRunner` 在启动后对 `ENABLED='Y' AND BIND_MODE='METADATA'` 的方法异步批量建立计划。
  这些方法首次执行需要读 `ALL_ARGUMENTS`，预热可消除冷启动尖峰。
- 线程池大小 `metadata-warmup-threads`（默认 2）；最多等待 60 秒，超时不阻断启动。
- 单条失败只记 WARN，不影响其他方法与启动流程。
- 覆盖率可观测：`sp_gateway_metadata_warmup_success_total` / `sp_gateway_metadata_warmup_total`。

**验收对照**

启动日志与指标：

```text
Metadata warm-up finished: 2/2 methods
sp_gateway_metadata_warmup_success_total 2.0
sp_gateway_metadata_warmup_total         2.0
sp_gateway_plan_cache_size               2.0
```

预热后连续 5 次调用全部命中（misses 保持为预热产生的 2 次）：

```text
sp_gateway_plan_cache_hits_total   5.0
sp_gateway_plan_cache_misses_total 2.0
```

单飞（清版本后并发 20 个请求）：

```text
misses 增量 = 4.0 - 3.0 = 1        ← 20 个并发请求只回源 1 次
```

### 11.5 验证记录

`mvn -o test` → **98 个测试全部通过**（P1 新增 23 个）：

| 测试类 | 覆盖点 |
|---|---|
| `cache/ExecutionPlanVersionAndSingleFlightTest`（5） | 版本递增而非清空、clear 策略保留、16 并发只加载 1 次、关闭单飞后不再合并、stale 回退 + 后台重建 |
| `security/ClientAuthorizerTest`（8） | off 放行、白名单拒绝并计数、配置表来源、库故障退化、secret 四种分支、未配密钥拒绝、模式笔误回退、大小写归一 |
| `api/SpExecuteControllerAuthTest`（7） | 伪造/缺密钥/错密钥均在执行前拦截（`verify(never())`）、正确密钥放行、`*` 需密钥、off 模式兼容、拒绝计数 |
| `metadata/OracleMetadataServiceSingleFlightTest`（3） | 12 并发只查 1 次、不同签名不合并、失败不污染单飞状态 |

### 11.6 兼容性与已知限制

**兼容性**

- `refresh-strategy` 默认 `version`，`/actuator/sp-refresh` 与配置台刷新的**返回格式不变**，
  只是内部不再整体清空缓存；需要旧行为时设 `refresh-strategy=clear` 即可回滚。
- `client-auth-mode` 默认 `off`，未配置时行为与改造前完全一致（无新增必填头）。
- 预热默认开启，但只处理 METADATA 模式且失败不阻断启动；
  如需完全关闭启动预热，设 `metadata-warmup-enabled=false`。
- `ExecutionPlan` 新增 `version` 字段与 `withVersion()`，保留旧构造器，`ExecutionPlanResolver` 无需改动。

**已知限制**

- 版本策略下旧条目会短暂残留（等待容量/过期淘汰），
  `sp_gateway_plan_cache_size` 在频繁刷新后可能略高于活跃方法数，属预期行为。
- `secret` 模式的密钥以明文配置在 properties 中，建议通过环境变量注入；
  尚未支持密钥轮换（同一调用方只能配一个密钥）。
- 单飞基于进程内 `ConcurrentHashMap` + `CompletableFuture`，
  **多实例部署时每个实例各自单飞**，不跨节点共享（跨节点需分布式锁，属 P2/P3 范围）。
- 预热会建立 `SimpleJdbcCall`，因此预热方法与 eager-load 共用 `call-cache-max-size` 上限；
  方法数量超过上限时早先的句柄会被淘汰（仅是冷启动收益下降，不影响正确性）。
- `whitelist` 模式下"配置表里出现过的调用方"即可访问，粒度是调用方而非方法；
  方法级授权不在本轮范围。

---

## 12. 兼容性改造：Oracle 10g 及以上（v1.4）

本轮目标是把运行基线从「Oracle 12c+」下调到「Oracle 10g 及以上」。
这不是优化项，而是**部署约束变更**，需要消除代码与 DDL 中 11g 之后才引入的语法。

### 12.1 阻塞点清单

| # | 位置 | 12c+ 专有特性 | 影响 |
|---|---|---|---|
| 1 | `schema-sp-config.sql` | `NUMBER GENERATED BY DEFAULT AS IDENTITY`（IDENTITY 列） | 10g 建表直接报 ORA-00907，配置表根本建不出来 |
| 2 | `MethodConfigService.list` | `OFFSET ? ROWS FETCH NEXT ? ROWS ONLY` | 10g 报 ORA-00933，配置台列表无法分页，页面不可用 |
| 3 | `MethodConfigService.listEffective` | 同上 | API 500，`/api/admin/config/methods?effective=true` 不可用 |
| 4 | `pom.xml` | `ojdbc8 21.9.0.0` | 21c 驱动官方认证最低服务端为 **12.1**，连接 10g 不在支持范围 |
| 5 | `ConfigSqlExporter` | 参数 `INSERT` 不带 `ID` | 依赖 IDENTITY 自动生成；10g 下主键为 NOT NULL，导出脚本执行即失败 |

其中 #1、#2 是**硬阻断**（10g 上功能完全不可用），#4 是**连接层阻断**，#5 是隐性数据缺陷。

### 12.2 改造内容

**① DDL：序列 + 触发器替代 IDENTITY**

```sql
CREATE SEQUENCE SEQ_SP_PARAM_DEF START WITH 1 INCREMENT BY 1 NOCACHE NOCYCLE;

CREATE TABLE SP_PARAM_DEF (
    ID NUMBER NOT NULL,
    ...
);

CREATE OR REPLACE TRIGGER TRG_SP_PARAM_DEF_ID
    BEFORE INSERT ON SP_PARAM_DEF FOR EACH ROW
BEGIN
    IF :NEW.ID IS NULL THEN
        SELECT SEQ_SP_PARAM_DEF.NEXTVAL INTO :NEW.ID FROM DUAL;
    END IF;
END;
/
```

脚本体只建对象、不删对象（避免误执行清空生产配置），
重跑用的 `DROP` 语句以注释形式给出。

**② 分页：两层 ROWNUM 包裹**

```sql
SELECT * FROM (
  SELECT t.*, ROWNUM AS SP_RN FROM (
    SELECT ... FROM SP_METHOD_CONFIG m WHERE ... ORDER BY ...
  ) t WHERE ROWNUM <= ?          -- 上界
) WHERE SP_RN > ?                -- 偏移
```

参数顺序为 `[上界, 偏移]`（即 `page*size`、`(page-1)*size`），
筛选条件参数仍排在这两个之前。

> ⚠️ 特意没有写成 `WHERE ROWNUM > ? AND ROWNUM <= ?`：ROWNUM 在第一层过滤后
> 会重新从 1 开始计数，那种写法永远返回空集合。这是 ROWNUM 分页最常见的坑，
> 已用单元测试固定住参数语义。

**③ 驱动降到 11.2**

```xml
<dependency>
    <groupId>com.oracle.database.jdbc</groupId>
    <artifactId>ojdbc6</artifactId>
    <version>11.2.0.4</version>
</dependency>
<dependency>
    <groupId>com.oracle.database.nls</groupId>
    <artifactId>orai18n</artifactId>
    <version>11.2.0.4</version>
</dependency>
```

理由：11.2 驱动是覆盖 10g（10.2.0.5+）的最后一代；19c/21c 驱动官方最低支持 12.1。
项目对驱动的 API 依赖面极小——只用到 `oracle.jdbc.OracleTypes.CURSOR`，
`ojdbc6` 同样提供，无需改代码。`orai18n` 同步降级以保持字符集支持一致。

**④ 应用侧插入显式取序列**

`MethodConfigService.insertParams` 与 `ConfigSqlExporter` 都改为
`INSERT INTO SP_PARAM_DEF (ID, ...) VALUES (SEQ_SP_PARAM_DEF.NEXTVAL, ...)`。

这样即使部署账号**没有 `CREATE TRIGGER` 权限**（触发器未建），应用与导出脚本仍能正常工作；
触发器只是为手写 `INSERT` 提供便利，不是必需项。

### 12.3 兼容性核查

**已确认不受影响**（这些特性 9i/10g 就已提供）：

| 用法 | 引入版本 | 位置 |
|---|---|---|
| `WITH`（CTE） | 9i R2 | `MethodConfigService.listEffective / stats` |
| `MERGE INTO` | 9i | `ConfigSqlExporter` |
| `SYS_REFCURSOR` / `OracleTypes.CURSOR` | 9i | `SqlTypeMapper`、`CallInstanceCache` |
| `ALL_ARGUMENTS` / `ALL_OBJECTS` / `ALL_PROCEDURES` | 8i | `OracleMetadataService` |
| `NVL` / `DECODE` / `DUAL` | 8i | 多处 |

**标识符长度**：所有对象名均 ≤ 30 字符，满足 10g 的 30 字节上限
（11g R2 才放宽到 30→128）。最长的 `PK_SP_METHOD_CONFIG`（19）、`TRG_SP_PARAM_DEF_ID`（19）均安全。

### 12.4 验证记录

`mvn -o test` → **108 个测试全部通过**（本轮新增 10 个）：

| 测试类 | 覆盖点 |
|---|---|
| `MethodConfigServicePagingTest`（4） | 生成 SQL 必须含 `ROWNUM` 且**不含** `OFFSET`/`FETCH NEXT`；参数为 `[上界, 偏移]`；首页偏移为 0；筛选参数排在分页参数之前；生效配置列表同样改造 |
| `ConfigSqlExporterOracle10gTest`（3） | 导出脚本参数 `INSERT` 带 `ID` 与 `SEQ_SP_PARAM_DEF.NEXTVAL`；不含 `IDENTITY`；单方法导出同样正确 |
| `MethodConfigServiceInsertParamsTest`（3） | 插入显式取序列、占位符为 7 个（ID 不占位）、`POSITION` 缺省按序号补、`REQUIRED` 映射 Y/N |

**驱动实测**：应用以 `ojdbc6 11.2.0.4` 启动成功，日志确认驱动来自该 jar：

```text
at oracle.jdbc.driver.T4CConnection.logon(T4CConnection.java:489) ~[ojdbc6-11.2.0.4.jar:11.2.0.4.0]
Started SpGatewayApplication in 3.185 seconds
```

依赖树确认只有一个 Oracle 驱动：

```text
+- com.oracle.database.jdbc:ojdbc6:jar:11.2.0.4:compile
+- com.oracle.database.nls:orai18n:jar:11.2.0.4:compile
```

**分页行为实测**（H2 Oracle 兼容模式，与 Oracle 的 ROWNUM 语义一致，25 行数据）：

```text
page=1 size=10 rows=10 (expect 10) first=M001 last=M010 OK
page=2 size=10 rows=10 (expect 10) first=M011 last=M020 OK
page=3 size=10 rows= 5 (expect  5) first=M021 last=M025 OK
page=4 size=10 rows= 0 (expect  0) OK
page=1 size=25 rows=25 (expect 25) OK
page=1 size=100 rows=25 (expect 25) OK
错误写法 WHERE ROWNUM > ? AND ROWNUM <= ? 返回行数=0（证明不能这样写）
```

覆盖了首页、中间页、末页不足一页、越界页、恰好整页、页大小超总量六种边界，
首末行的连续性也正确（无重复、无遗漏）。

> ⚠️ **本轮验证的取证缺口**：测试库（内网 Oracle 实例）在改造期间不可达，
> 因此「DDL 在真实 10g 库执行成功」「分页 SQL 在真实 10g 实例返回正确行」
> 这两项**未做真机端到端实测**，只做了语法层、单元层与 H2 语义层验证。
> 上线前请务必在目标 10g 实例上执行一次：`schema-sp-config.sql` → 配置台列表翻页 → 导出脚本回灌。

### 12.5 风险与注意事项

1. **驱动降级的取舍**：11.2 驱动不支持 12c 之后的部分新特性（如 JSON、`VECTOR`、长标识符）。
   本项目未使用这些特性，但若未来需要，将无法同时兼容 10g 与 12c+ 新特性。
   官方对 10g 服务端的支持早已终止，仅建议用于必须保留 10g 的存量环境。
2. **10g 无 `VARCHAR2` 语义差异**：10g 默认 `VARCHAR2(n)` 按**字节**计长，
   `METHOD_NAME VARCHAR2(100)` 在 ZHS16GBK 下约可存 50 个汉字。含中文配置请预留空间。
3. **10g 的 `ALL_ARGUMENTS` 字段**：`OVERLOAD`、`IN_OUT`、`DATA_TYPE`、`TYPE_OWNER`、`TYPE_NAME`
   自 8i 起即存在，METADATA 模式与参数草稿功能不受影响。
4. **未验证项**：Oracle 10g 的 `SYS_REFCURSOR` 通过 `SimpleJdbcCall.returningResultSet`
   返回时，结果集键名大小写在不同驱动版本下可能不同。
   现有代码已做**大小写不敏感匹配**兜底（`ProcedureExecutor.matchValue`），
   但建议在真实 10g 上跑通一次游标返回后再切换流量。
5. **降级不可回退到 21c 驱动**：若目标库确定是 12c+，改用 `ojdbc8` 更高版本即可，
   但需同步确认 `IDENTITY`/`OFFSET-FETCH` 的移除不会带来额外影响（当前两者均已不依赖）。

---

## 13. 缺陷修复：启动预热阻塞与服务不可用（v1.5）

### 13.1 现象

数据库主机不可达时启动，日志出现满屏 ERROR，并且启动被拖住约 30 秒：

```text
ERROR com.zaxxer.hikari.pool.HikariPool : SpGatewayHikariPool - Exception during pool initialization.
java.sql.SQLRecoverableException: IO 错误: The Network Adapter could not establish the connection
  ...
Caused by: java.net.ConnectException: Connection timed out: connect
  ...
        at com.sp.gateway.cache.ExecutionPlanCache.warmUpMetadataMethods(ExecutionPlanCache.java:363)
        at com.sp.gateway.cache.PlanEagerLoadRunner.run(PlanEagerLoadRunner.java:50)
        at org.springframework.boot.SpringApplication.callRunner(SpringApplication.java:756)
```

### 13.2 根因

这是**两个独立问题叠加**，都与"数据库不可达"这个外部条件无关——代码本身放大了故障表现：

**① P1-3 预热在 Spring 启动主线程里同步执行**

`PlanEagerLoadRunner.implements ApplicationRunner` 的 `run()` 直接调用
`planCache.warmUpMetadataMethods(...)`，而后者会先用 `jdbcTemplate.queryForList`
查 METADATA 方法清单。数据库不可达时，这次查询要等 Hikari 的
`connection-timeout`（默认 30s）才抛异常，于是：

- 启动被阻塞 30 秒（`SpringApplication.callRunner` 是同步的）；
- 预热是**可选增强项**，却成了启动的关键路径。

**② 未配置 `initialization-fail-timeout`，Hikari 采用 fail-fast**

默认值为 1（毫秒），表示"初始化时尝试建连，失败即抛异常"。于是数据库不可达时
`HikariPool.checkFailFast` 直接抛 `SQLTransientConnectionException`，
日志里是一条完整 ERROR 堆栈，看上去像"应用启动失败"，实际服务可以正常起。

### 13.3 修复内容

| 文件 | 改动 |
|---|---|
| `cache/PlanEagerLoadRunner.java` | 预热改为**独立 daemon 线程池**执行，`run()` 立即返回；捕获 `Throwable`，失败只输出一行 WARN；实现 `DisposableBean` 在停机时终止线程 |
| `application.properties` | 增加 `spring.datasource.hikari.initialization-fail-timeout=-1`，启动不校验连接，数据库不通也能启动 |

关键点：预热仍会尝试，只是**不再占用启动主线程**，也不会把异常冒泡成启动失败。
日志中的嵌套异常只保留首行（`describe()`），避免刷屏。

### 13.4 修复前后对比（实测，数据库不可达）

| 指标 | 修复前 | 修复后 |
|---|---|---|
| 启动耗时 | 阻塞 ≥30s | **3.4s** |
| 日志 ERROR 行数 | 满屏堆栈 | **0** |
| 预热失败表现 | 阻塞主线程后抛异常 | 后台线程单行 WARN |
| `/actuator/health` | 无响应 | `503 {"status":"DOWN"}`（语义正确） |

修复后的启动日志：

```text
Started SpGatewayApplication in 3.425 seconds
WARN [ootstrap-warmup] Metadata warm-up query failed: Failed to obtain JDBC Connection;
     nested exception is java.sql.SQLTransientConnectionException: ...
```

注意时间戳：`Started` 在前、WARN 在后，证明预热不再阻塞启动。

### 13.5 验证记录

`mvn -o test` → **111 个测试全部通过**（本轮新增 3 个）：

| 测试 | 覆盖点 |
|---|---|
| `runReturnsImmediatelyEvenWhenDatabaseIsSlow` | 数据库查询耗时 2s 时，`run()` 仍 <1s 返回（不阻塞启动） |
| `warmUpFailureDoesNotPropagateOutOfRunner` | 预热失败不抛出到启动流程 |
| `destroyTerminatesBackgroundThread` | 停机能及时终止后台线程，不留悬挂线程 |

### 13.6 运维说明

- **数据库不通时服务可启动**是有意设计：DB 晚于应用启动、网络抖动、主备切换时，
  服务不必反复重启等待。此时 `health=DOWN`，用探活告警而非启动失败来表达。
- **若希望快速失败**（如容器编排里需要 "DB 没起来就别启动"），
  设 `spring.datasource.hikari.initialization-fail-timeout=1`。
- **`Connection timed out` 的排查顺序**：`ping host` → `telnet host 1521` →
  核对 `spring.datasource.url` 的 host/端口/service name → 检查防火墙、安全组、VPN。

### 13.7 已知限制

- 预热失败后**不会自动重试**：数据库恢复后，执行计划在首次调用时按需加载
  （功能不受影响，只是首个请求会慢一些）。如需恢复即预热，属 P2 "健康检查触发预热"范围。
- `initialization-fail-timeout=-1` 意味着**配置错误的 URL 也不会在启动时暴露**，
  只会在首次访问时报错。CI/部署流水线若需要配置校验，应显式设为正数或增加启动自检。

---

## 14. 功能扩展：参数名映射与隔离（v1.6）

### 14.1 需求

原实现要求 API 入参名 **必须** 等于存储过程参数名，带来三个问题：

1. 外部字段命名被数据库实现绑定，过程改名即破坏调用方；
2. 同一过程无法对不同调用方暴露不同字段名；
3. 出参只能沿用过程参数原始风格（`O_ERR_CODE`、`CUR_RESULT`），API 契约不统一。

目标：在 `SP_PARAM_DEF` 上增加映射，实现**调用方隔离**与**出入参形式统一**。

### 14.2 设计

新增两列，**可空**，留空即沿用原行为：

| 列 | 含义 | 留空语义 |
|---|---|---|
| `API_NAME` | 对外参数名（HTTP 请求/响应） | 与 `PARAM_NAME` 相同 |
| `API_TYPE` | 对外类型（仅用于请求值转换） | 与 `SQL_TYPE` 相同 |

**`PARAM_NAME` 的角色没有变**：它仍是存储过程真实参数名，JDBC 绑定、结果取值、
错误码识别（`O_ERR_CODE` 约定）全部继续用它。这样改造面最小、风险可控。

数据流：

```text
请求 params[apiName]
  → 按 API_NAME 匹配定义
  → 按 API_TYPE（缺省 SQL_TYPE）转换
  → 以 PARAM_NAME 绑定给 JDBC
  → 驱动返回（键为 PARAM_NAME）
  → 按 API_NAME 组装响应
```

### 14.3 实现要点

| 文件 | 改动 |
|---|---|
| `plan/ParamDefinition.java` | 新增 `procName`/`apiName`/`apiType`，保留旧构造器；`getApiName()` 缺失时回退过程名 |
| `plan/ExecutionPlanResolver.java` | 查询多取 `API_NAME`、`API_TYPE` 两列 |
| `executor/ProcedureExecutor.java` | `toProcedureParams()` 做入参翻译；`organizeResult()` 输出用 API 名；校验与报错改用 API 名 |
| `admin/dto/ParamDef*.java` | 增加 `apiName`/`apiType` 字段 |
| `admin/service/MethodConfigService.java` | 读写新列；新增校验（重复/冲突/CURSOR/长度） |
| `admin/service/ConfigSqlExporter.java` | 导出脚本带 API 列 |
| `admin/admin.js` / `admin.css` | 参数表新增「对外参数名」「对外类型」两列 |

**两个关键决策**

1. **配置了 `API_NAME` 就原样输出**，不再被 `result-key-style` 改写。
   理由：配置即契约。若再套 camel 规则，配 `TOTAL` 会变 `total`、配 `totalCount`
   会保持不变，行为不可预期。未配置时仍沿用旧的 camel/original 规则，保证存量不变。

2. **METADATA 模式也做前置必填校验**。
   原本只有 DECLARED 校验必填；实测 METADATA 缺参时 Spring 抛
   `Required input parameter 'P_PATIENT_ID' is missing`——**procedure 参数名泄漏给调用方**。
   改为按 API 名前置拦截后，报错只含 `patientId`。

### 14.4 校验规则

| 规则 | 原因 |
|---|---|
| `API_NAME` 不得重复（大小写不敏感） | 请求/响应键冲突 |
| `API_NAME` 不得等于**另一个**参数的 `PARAM_NAME` | 入参翻译歧义 |
| `API_TYPE` 不能是 `CURSOR` | 无法序列化为 JSON |
| 长度 ≤ 100 / 50 | 列宽一致 |

### 14.5 验证记录

`mvn -o test` → **133 个测试全部通过**（本轮新增 16 个）：

| 测试 | 覆盖点 |
|---|---|
| `ParamApiMappingTest`（8） | 入参按 API 名翻译为过程名绑定、按 API_TYPE 转换、出参用 API 名、API 名不被 camel 改写、缺参报 API 名、OUT 不参与绑定、未声明键透传 |
| `ParamApiMappingValidationTest`（8） | 留空/空白归一、重复拒绝、跨名冲突拒绝、CURSOR 类型拒绝、超长拒绝、trim |

**真实库端到端验证**（Oracle 12c，`SPGW` schema）：

1. 执行 `db/migrate-param-api-name.sql` → `API_NAME`/`API_TYPE` 两列就绪，存量 18 行全为 NULL；
2. 为 `GONGZHONGHAO.getById` 配置映射后调用：

   ```text
   入参 {"patientId":"1"}  →  code=OK  data keys=['rows','errCode','errMsg']
   进程参数名 CUR_RESULT / O_ERR_CODE 完全未出现在响应中
   ```

3. 继续用旧过程名 `P_PATIENT_ID` 传参 → 仍然成功（存量兼容）；
4. 缺失参数 → `Missing required IN parameter [patientId]`（报 API 名）；
5. `apiType=NUMBER` 传 `abc` → `BAD_REQUEST ... 参数 [patientId]`，**在网关侧拦截**，未落到库触发 ORA-01722；
6. 移除映射后 → 响应键回到 `curResult`/`oErrCode`/`oErrMsg`，证明"未配置即沿用旧行为"；
7. 导出脚本 → 含 `API_NAME` 列与映射值，不含 ID 列。

### 14.6 同时修复的回归缺陷

端到端验证时暴露了上一轮（v1.4 Oracle 10g 改造）引入的真实回归：

**问题**：把参数插入写死成 `INSERT ... VALUES (SEQ_SP_PARAM_DEF.NEXTVAL, ...)`，
但存量库是按 12c DDL 建的——`ID` 是 **IDENTITY 列**，根本没有 `SEQ_SP_PARAM_DEF` 序列，
保存配置直接 `ORA-02289: 序列不存在`。

**修复**：运行期探测（`USER_SEQUENCES`，结果缓存），两种结构自适应：

```text
有 SEQ_SP_PARAM_DEF → INSERT (ID, ...) VALUES (SEQ_SP_PARAM_DEF.NEXTVAL, ...)
无该序列（IDENTITY） → INSERT (...) VALUES (...)            -- 交给 IDENTITY
```

**导出脚本**同步改为**不写 ID 列**：12c 库由 IDENTITY 生成，10g 库由
`TRG_SP_PARAM_DEF_ID` 触发器取值，一份脚本同时适用两类库。

**教训**：上一轮的单元测试只断言了"参数个数"，没断言"SQL 占位符个数与参数个数一致"，
因此漏掉了 `9 列 8 占位符` 的错配。本轮已补 `placeholderCount()` 断言，把两者绑死。

### 14.7 兼容性

- `API_NAME`/`API_TYPE` 可空，**存量配置零迁移成本**；
- 未配置映射时，调用、响应、报错全部与改造前一致；
- 继续以过程名传参仍可用（未在配置中声明的键原样透传）；
- 升级已建表的库需执行一次 `db/migrate-param-api-name.sql`（仅新增两列）；
- 新建库直接跑 `schema-sp-config.sql`（已含新列）。

### 14.8 已知限制

- 映射粒度是 **(调用方, 方法, 参数)**，不支持同一调用方内运行时切换字段名；
- `API_TYPE` 只影响**请求值转换**，不改变过程侧声明类型；若两者语义冲突（如都把日期当字符串），
  仍以过程声明为准；
- 出参键名由 `API_NAME` 决定，**不做嵌套结构映射**（如把 `O_TOTAL` 映射到 `data.page.total`）；
- 配置台目前是平铺两列编辑，参数很多时表格较宽（`min-width: 760px`，窄屏需横向滚动）。

---

## 15. 可用性改进：参数不匹配时提示刷新缓存（v1.7）

### 15.1 触发场景（线上真实反馈）

```json
POST /api/execute/getById
{"params": {"patientId": "M000880354"}}

→ {"code":"BAD_REQUEST","message":"Missing required IN parameter [P_PATIENT_ID] for method [getById]"}
```

而库里配置是对的：

```sql
SELECT ... FROM SP_PARAM_DEF WHERE METHOD_NAME='getById';
-- 173  getById  P_PATIENT_ID  IN  VARCHAR2  1  Y  GONGZHONGHAO  patientId
```

**根因**：手工 `UPDATE SP_PARAM_DEF` 后未刷新缓存。网关缓存的是 `ExecutionPlan` 只读快照，
改库不会自动感知，仍按旧的"无 API 名"计划校验，于是报出过程参数名 `P_PATIENT_ID`。

验证：调用 `POST /actuator/sp-refresh/getById` 后，同一请求立即返回 `OK`。

### 15.2 这不是代码缺陷，但报错信息不足

配置表是"运行时配置"，直接改库是合理的运维操作；问题在于报错**完全没有指向缓存**，
使用者只能靠自己想到"是不是没刷新"。因此加一条针对性提示，而不改变任何运行行为。

（曾评估另两种方案：定时轮询配置表自动对齐——会掩盖操作事故且增加常态查询；
保持现状——排错成本高。最终选择"只在报错中提示"这一零风险方案。）

### 15.3 改动

| 文件 | 改动 |
|---|---|
| `exception/ParamBindingException.java` | 新增，继承 `IllegalArgumentException`，附带统一 HINT 文案 |
| `exception/GlobalExceptionHandler.java` | 新增该异常的处理器，响应加 `hint`；`ORA-01008` 的 hint 同步补充刷新提示 |
| `executor/ProcedureExecutor.java` | 缺必填参数、参数类型转换失败改为抛 `ParamBindingException` |

响应示例：

```json
{
  "code": "BAD_REQUEST",
  "message": "Missing required IN parameter [patientId] for method [getById]",
  "hint": "若刚修改过 SP_PARAM_DEF / SP_METHOD_CONFIG，请刷新网关缓存后重试：POST /actuator/sp-refresh/{methodName} 或 POST /actuator/sp-refresh（全部）；通过配置台保存则无需手动刷新。"
}
```

**边界控制**：新建专用异常类型而不是给所有 `BAD_REQUEST` 加 hint。
百分号编码错误、JSON 非法等 400 与缓存无关，加提示反而误导排查。

### 15.4 验证

`mvn -o test` → **137 个测试通过**（新增 4 个，`ParamBindingHintTest`）：

| 测试 | 覆盖点 |
|---|---|
| `missingParamResponseCarriesRefreshHint` | 缺参响应带 `hint`，且 `message` 只含 `patientId`、不含 `P_PATIENT_ID` |
| `hintIsNotAttachedToPlainBadRequest` | 普通 400（编码错误）不带 `hint` |
| `hintTextMentionsBothRefreshForms` | 提示同时给出单个/全部刷新方式 |
| `successfulCallHasNoHint` | 成功响应无多余字段 |

真实实例验证：

```text
缺参  → 400 + hint（含 sp-refresh）
正常  → 200 {"code":"OK", ... "data":{"rows":[...]}}
```

### 15.5 运维建议

- 手工改配置表后的标准动作：**改库 → 刷新 → 重试**；
- 优先使用配置台（`/admin/`）改配置，它在保存事务内自动失效缓存；
- 频繁手工改库的环境可开启 `plan-cache-ttl-seconds`（如 300），让计划自然过期，
  但这只是兜底，不能替代显式刷新（TTL 到期会造成一次回源）。

---

## 16. 配置台增强（v1.8）

三项需求均来自实际使用反馈，改动集中在配置台（`/admin/`）与其后端接口。

### 16.1 需求 1：读取参数时写入身份字段、保留已填内容

**问题**：原实现点「从数据库读取参数」后有两个缺点：

- Owner / 包名 / 过程名只用于查询，**不会写回表单**，用户还要手工再填一遍；
- 参数表被**整体替换**，之前填好的对外参数名、对外类型全部丢失。

**改动**（`admin.js` 的 `applyDraft`）：

| 项 | 行为 |
|---|---|
| 身份字段 | 导入后把 Owner → `schemaName`、包名 → `packageName`、过程名 → `procedureName` 写回表单 |
| 同名参数 | **保留**用户已填的 `apiName` / `apiType`，其余（方向、类型、位置、必填）以数据库为准 |
| 页面独有的行 | 数据库里没有、但页面上已存在的参数，**保留在末尾**并在确认框中列出，避免误删 |
| 撤销 | 快照包含 `schemaName`/`packageName`/`procedureName`，撤销时一并回滚 |

确认框会明确列出"Owner / 包名 / 过程名将被写入"以及每个参数是否保留了对外的名字，
使用者点确定前就能看到影响范围。

### 16.2 需求 2：三种模式的内嵌说明

**问题**：`BIND_MODE`、`RESULT_MODE`、`TRANSACTION_MODE` 原来只有一行短提示
（如"DECLARED 需列全参数"），选错要看文档。

**改动**：新增 `modeSelector()` + `MODE_DOC`，每个选项在选中时就地展开说明卡：

```text
CURSOR
做什么：把 OUT 的 SYS_REFCURSOR 转成 JSON 数组返回。非游标的 OUT 参数
        （如 O_ERR_CODE）也会一并返回，不会被丢弃。
适合：  查询类过程，用游标返回多行结果
不适合：过程只返回标量，或没有 OUT CURSOR 参数
注意：  必须至少配一个 OUT CURSOR 参数，否则保存会被拦截。
```

覆盖 6 个选项：`METADATA` / `DECLARED`、`CURSOR` / `OUT_PARAMS` / `NONE`、
`NONE(事务)` / `SPRING`。事务模式的 `NONE` 与结果模式的 `NONE` 语义不同，
用 `NONE-tx` 单独写了文档，避免歧义。

布局从三列 `grid-3` 改为纵向 `mode-panel`——说明卡需要整行宽度才不挤。

### 16.3 需求 3：配置台登录

**新增表 `SP_ADMIN_USER`**（`db/migrate-admin-user.sql`，同时并入 `schema-sp-config.sql`）：

```sql
USERNAME, DISPLAY_NAME, PWD_HASH, SALT, HASH_ALGO, ITERATIONS,
ENABLED, FAIL_COUNT, LOCKED_UNTIL, LAST_LOGIN_AT, CREATED_AT, UPDATED_AT
```

**安全设计**

| 项 | 做法 | 理由 |
|---|---|---|
| 口令存储 | PBKDF2-HMAC-SHA256 + 16 字节随机盐，12 万次迭代 | 不可逆；不引入额外依赖（BCrypt 需加库） |
| 迭代次数 | 随记录存 `ITERATIONS` | 将来提高强度时旧记录仍能校验，无需强制重置 |
| 比较方式 | `MessageDigest.isEqual` 常量时间 | 避免时序侧信道 |
| 会话载体 | `HttpOnly` Cookie（8 小时）+ 滑动续期 | JS 读不到令牌，降低 XSS 风险 |
| 暴力破解 | 连续 5 次失败锁定 10 分钟 | 锁定状态在库里，重启不丢 |
| 口令变更 | 重置/停用/删除后**立即失效该用户现有会话** | 避免"改了密码旧会话还能用" |
| 审计 | 独立 logger `SP_GATEWAY_AUDIT`，记录 ALLOW/DENY 与原因 | 便于接入日志平台告警 |

**保护范围**（`AdminSecurityConfig`）

| 路径 | 是否需登录 |
|---|---|
| `/api/admin/**`（配置读写、导出、用户管理） | ✅ |
| `/admin/**`（配置台页面） | ✅（`login.html`、`admin.css/js` 除外） |
| `/api/execute/**`（业务调用） | ❌ 仍由 `X-Client-Code` + `client-auth-mode` 保护 |
| `/actuator/**`（运维） | ❌ |

未登录时：接口返回 `401 {"code":"NOT_LOGGED_IN"}`，页面 302 到登录页并带 `?next=` 便于回跳。

### 16.4 实现过程中发现并修复的问题

**`/admin/` 登录后 404**。配置台是 `static/admin/index.html`，Spring Boot 默认把 `/admin/`
映射到该文件；但加入拦截器后这个默认行为不再生效，登录成功跳 `/admin/` 会落到
Whitelabel 404（实际访问 `/admin/index.html` 才 200）。

修复：新增 `AdminPageConfig` 显式注册 `/admin` 与 `/admin/` → `/admin/index.html`；
同时把登录后的默认跳转目标改为 `/admin/index.html`。

> 这个问题只有在真实浏览器里点一遍才会暴露——接口层测试全绿，但用户看到的 404 页。
> 记录在此提醒：UI 改动必须做一次"点击级"验证。

### 16.5 验证记录

`mvn -o test` → **151 个测试通过**（本轮新增 14 个）：

| 测试类 | 覆盖点 |
|---|---|
| `PasswordHasherTest`（8） | 同盐同密码结果一致 / 不同盐结果不同 / 派生值不含明文 / 正确与错误密码 / 篡改哈希 / 非法入参安全失败 / 迭代次数生效 |
| `AdminAuthInterceptorTest`（6） | 无会话接口 401 JSON / 页面 302 / OPTIONS 放行 / 有效会话挂载当前用户 / Bearer 头解析 / 空白 Cookie 忽略 |

**真实环境端到端**（Oracle 12c，浏览器实操）：

```text
未登录 /api/admin/config/methods      → 401 NOT_LOGGED_IN
未登录 /admin/                         → 302 /admin/login.html
未登录 /api/execute/getById            → 200（不受影响）
admin/admin 登录                        → 200 + Set-Cookie
登录后 /admin/                          → 302 /admin/index.html → 200
导入 ALL_ARGUMENTS 草稿                 → 表单写入 MEDREC / PKG_PAT_MASTER_INDEX / P_GET_BY_ID，
                                        参数表 4 行，模式说明卡正常渲染
```

### 16.6 兼容性与注意事项

- **升级需建表**：已部署环境执行 `db/migrate-admin-user.sql`；不建表时网关主功能
  （`/api/execute`）不受影响，但配置台无法登录（表缺失会记录告警）。
- **默认口令必须改**：首次启动自动创建 `admin/admin`，密码强度仅用于首次进入。
- **多实例部署**：会话存在进程内存，多实例需粘性会话或改用共享存储（未实现）。
- **配置台静态资源**：`login.js` 需随 jar 一起发布（已在 `static/admin/`）。
- **不做的事**：未引入验证码、未做密码复杂度策略（仅要求 ≥6 位）、未做会话在库持久化。

---

## 17. 缺陷修复：用户管理 404（v1.9）

### 17.1 现象

登录配置台后点击顶栏「用户」按钮：

```text
配置台用户
加载用户失败：Not Found
```

### 17.2 根因

前端 `request()` 统一拼接配置接口前缀：

```js
var API = '/api/admin/config';
function request(path, options) {
  return fetch(API + path, ...);   // → /api/admin/config + /users
}
```

但用户管理接口在 `/api/admin/users`，认证接口在 `/api/admin/auth`，与配置前缀是**平级**的两个
命名空间。于是 `request('/users')` 实际请求了 `/api/admin/config/users` —— 该路径不存在，返回 404。

对照组：`/api/admin/users`（直接 curl）返回 200 且数据正常，说明后端无问题，纯属前端路径拼接错误。

### 17.3 修复

把请求能力拆成三层，避免"一个前缀函数被到处借用"：

| 函数 | 前缀 | 用途 |
|---|---|---|
| `requestRaw(fullPath, opts)` | 无 | 通用：完整路径、401 跳登录、统一解包 |
| `request(path, opts)` | `/api/admin/config` | 配置类接口（方法、参数、导出、预览） |
| `adminRequest(path, opts)` | `/api/admin` | 用户管理 `/users/**` 等非配置管理接口 |

用户管理 5 个调用点（列表、新建、改密、启停、删除）全部改为 `adminRequest`。
认证相关（`/api/admin/auth/login|logout|me`）本来就使用完整路径的 `fetch`，未受影响。

### 17.4 顺带修正的 UI 瑕疵

用户弹窗右上角的关闭按钮原来复用了 `ICON.err`（圆圈叹号），视觉上像"出错了"。
新增 `ICON.close`（标准 ×），并补上 `title`。

### 17.5 验证记录

`mvn -o test` → **158 个测试通过**（本轮新增 7 个）。

新增 `AdminUserControllerRoutingTest`（7 个）刻意按**前端实际会用的路径**逐个断言：

| 测试 | 断言路径 |
|---|---|
| `listUsersIsServedAtApiAdminUsers` | `GET /api/admin/users` |
| `createUserIsServedAtApiAdminUsers` | `POST /api/admin/users` |
| `resetPasswordRoute` | `POST /api/admin/users/{u}/password` |
| `toggleRoute` | `POST /api/admin/users/{u}/enabled` |
| `deleteRoute` | `DELETE /api/admin/users/{u}` |
| `loginRouteIsUnderAuthNotConfig` | `POST /api/admin/auth/login`（确认不在 config 前缀下） |
| `apiResponseShapeIsStable` | `{code,message,data}` 字段名不漂移 |

**真实浏览器验证**：登录 → 点「用户」→ 弹窗正常列出 `ADMIN / 管理员 / 启用 / 2026-11-30 16:00`，
右侧「改密 / 停用 / 删除」可用，关闭按钮为 ×，无任何报错。

### 17.6 教训

这个 bug 与第 16.4 节的 `/admin/` 404 属于同一类：**后端接口测试全绿，但前端点进去就是 404**。
共同原因是我把"接口存在"当成了"功能可用"，没有在真实浏览器里点一遍。

因此本轮补的 `AdminUserControllerRoutingTest` 特意按前端调用路径写断言，而不是按 Controller 的
`@RequestMapping` 反推——一旦有人改了映射或前端前缀，测试会立刻失败。

---

## 18. 运维补充：重置 admin 密码（v1.10）

### 18.1 问题

配置台加了登录后，"忘记密码怎么办"成为必须回答的运维问题。
实际存在一个**死锁场景**：唯一管理员忘记密码时，所有重置接口（
`/api/admin/users/{u}/password`、`/api/admin/auth/change-password`）都需要登录，
于是彻底进不去。

### 18.2 为什么不能只给一条 SQL

口令用 PBKDF2-HMAC-SHA256（12 万次迭代 + 随机盐）派生：

```java
PBEKeySpec(raw, salt, iterations, 256) → SecretKeyFactory("PBKDF2WithHmacSHA256")
```

Oracle **没有内置 PBKDF2-HMAC-SHA256**，无法在 SQL 里现场派生。
若强行用 `DBMS_CRYPTO` 近似实现，会因算法细节（HMAC 构造、块序、编码）差异
导致算出的哈希与 Java 不一致——表面上"已重置"，登录仍然失败，比不重置更迷惑。

### 18.3 三种途径（均已实测）

| 场景 | 做法 | 验证 |
|---|---|---|
| A. 还能登录 | 配置台「用户」→ 改密；或 `POST /api/admin/users/ADMIN/password`；改自己用 `/auth/change-password`（需旧密码） | 接口测试覆盖 |
| B. 完全忘记 | 执行 `db/reset-admin-password.sql`：写入**预先算好**的固定盐哈希，把口令重置为 `admin` | **实测：重置后 `admin` 登录 200；错误口令仍 401** |
| C. 用户表混乱 | `DELETE FROM SP_ADMIN_USER; COMMIT;` 后重启，`ensureDefaultUser()` 因表为空重建 `admin/admin` | 逻辑路径明确 |

**途径 B 的原理**：盐与哈希不是运行时算的，而是「口令 `admin` + 盐 `spgw-admin-reset`
+ 12 万次迭代」预先算出的常量，直接写库即可，网关校验时能对上。

```sql
UPDATE SP_ADMIN_USER
   SET PWD_HASH='c8gId4a29jAR+wS34tB+bHnRdhdmyoFVhJq6AkhrTiI=',
       SALT='c3Bndy1hZG1pbi1yZXNldA==', HASH_ALGO='PBKDF2WithHmacSHA256',
       ITERATIONS=120000, FAIL_COUNT=0, LOCKED_UNTIL=NULL, UPDATED_AT=SYSDATE
 WHERE USERNAME='ADMIN';
COMMIT;
```

**只被锁定**（连续 5 次输错）不需要改密，清锁定即可：

```sql
UPDATE SP_ADMIN_USER SET FAIL_COUNT=0, LOCKED_UNTIL=NULL WHERE USERNAME='ADMIN';
```

### 18.4 安全权衡（必须知情）

途径 B 使用**固定盐**，因此：

- `db/reset-admin-password.sql` 一旦泄露，任何人都能把 `ADMIN` 重置为 `admin`；
- 该脚本只应留在有权限的运维仓库，不要提交到公开代码库；
- 重置后**必须立即改密**——改密会生成新的随机盐，此脚本随即失效。

这是"可恢复性"与"安全性"的取舍：没有固定盐就无法在离线状态下恢复。
若更看重安全，可改为临时启用一个受网络限制的 bootstrap 专用账号，
用完即删（属后续增强，当前未实现）。

### 18.5 顺带修正的文档错误

检查中发现代码注释写着「可通过 `sp-gateway.admin-init-password` 覆盖初始口令」，
但该配置项**实际并未实现**（全仓库无任何读取点）。已在注释中删除这句误导性说明，
改为指向本文的重置方法。文档承诺必须能在代码里找到对应实现，否则比不写更有害。

---

## 19. 配置台增强：登录页哈希计算器（v1.11）

### 19.1 动机

第 18 章给出的应急恢复方案依赖一个**固定盐**脚本，安全上存在明确缺陷：
脚本随仓库公开，任何人都能用它把 `ADMIN` 重置为 `admin`。

本轮改为：让使用者在**浏览器本地**用自己的密码算出哈希，盐每次随机，
既解决"忘记密码"，也消除了固定盐的风险。同时不再是"改密码要会写代码"。

### 19.2 关键技术决策：不用 Web Crypto

直觉做法是 `crypto.subtle.deriveBits({name:'PBKDF2',...})`。但
**`crypto.subtle` 只在安全上下文（HTTPS 或 localhost/127.0.0.1）可用**，
而配置台实际是以 `http://<内网IP>:8081` 访问的——此时 `crypto.subtle` 为 `undefined`。

若直接用，功能在真实部署环境里会**静默失效**（点按钮报错或无反应），
而在开发机的 localhost 上却一切正常，属于典型的"本地通过、上线就坏"。

因此自实现 `pbkdf2.js`（纯 JS 的 SHA-256 / HMAC / PBKDF2 / Base64），
不依赖安全上下文。盐仍用 `crypto.getRandomValues`（不受该限制）。

### 19.3 正确性验证（这是本功能的核心风险）

自实现加密算法最大的风险是"算出来的值和 Java 不一致"——那样生成的哈希
写进库后**根本无法登录**，而且很难察觉原因。

验证分三层：

**① SHA-256 已知向量**

```text
sha256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad  ✓
sha256("")    = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  ✓
```

**② 与 Java `SecretKeyFactory` 逐组比对**（5 组：普通口令、含特殊字符、
含中文、单字符、40 字符长口令）——全部逐字节一致：

```text
OK  pw="admin"        c8gId4a29jAR+wS34tB+bHnRdhdmyoFVhJq6AkhrTiI=
OK  pw="P@ssw0rd"     z76PI2Q6afmqubdSzh9Bu/i+idEu2CTUI7ibE4CPbYs=
OK  pw="中文密码123"   i72S2vzdXquPgB0E5N5j9uK5eHF+Sn8DxUb2mYaYUWk=
OK  pw="a"            4D0/mczE6I7rqJDFovgBwIdevMsNyCn6yozSQm7Lma4=
OK  pw=40 字符         IOwaQOWX2GstKFNEBjIXC8MZdbBDO6RshLJWEWg/crU=
```

**③ 端到端**：用浏览器生成的哈希写入 `SP_ADMIN_USER`，再用新密码调
`POST /api/admin/auth/login` → 返回 `200 {"code":"OK"}`。
（随后已把测试库口令恢复为 `admin`。）

### 19.4 实现

| 文件 | 内容 |
|---|---|
| `static/admin/pbkdf2.js` | 纯 JS SHA-256 / HMAC / PBKDF2 / Base64 / UTF-8；预计算 ipad/opad 优化迭代 |
| `static/admin/login.html` | 登录卡下方「密码忘记？生成重置用哈希值」展开面板 |
| `static/admin/login.js` | 计算、生成 SQL、复制；迭代期间先渲染"计算中"再同步计算 |
| `static/admin/admin.css` | 面板样式，与登录卡同宽（420px）纵向堆叠 |

**安全设计**

- 计算全程在本地完成，不发起任何网络请求（口令不出浏览器）；
- 盐默认 16 字节随机（`crypto.getRandomValues`），持久化在本页输入框，不写入 cookie/localStorage；
- 计算器入口在**登录页**（未登录可用），但不暴露任何服务端能力。

### 19.5 顺带修复的两个问题

**① `pbkdf2.js` 被登录拦截器挡住（302）**

新增的静态资源默认落在拦截范围内，导致 `<script>` 加载被重定向，
`window.SpPbkdf2` 为 `undefined`，功能直接不可用。已在
`AdminSecurityConfig` 的 `excludePathPatterns` 中放行。

**② 盐格式错误导致登录返回 500**

手工输入的盐若不是 4 的倍数长度，JDK 抛
`Last unit does not have enough valid bits`，被包装成 500 内部错误，
使用者会误以为"服务坏了"。

- `PasswordHasher.decodeSalt()` 增加校验，给出可读原因（"长度不是 4 的倍数"）；
- `matches()` 捕获该异常并返回 `false`——库里的盐损坏应判为"密码不对"，
  而不是让登录入口报 500。

### 19.6 验证记录

`mvn -o test` → **161 个测试通过**（本轮新增 3 个）：

| 测试 | 覆盖点 |
|---|---|
| `invalidSaltLengthGivesReadableError` | 盐长度非法 → 可读错误而非 JDK 内部异常 |
| `invalidSaltMakesLoginFailRatherThanThrow` | 盐损坏时 `matches` 返回 false（登录报"密码错误"而非 500） |
| `randomSaltIsAlwaysValidBase64` | 50 次随机盐长度均为 4 的倍数且可正确往返 |

**浏览器实操**：登录页 → 展开计算器 → 输入新密码 → 计算（约 560ms）→
生成的 `PWD_HASH`/`SALT` 与 Java 一致 → 写库后新密码登录 200。

### 19.7 使用建议

- **日常改密**：登录后在「用户」里改，走服务端随机盐，无需用本工具；
- **忘记密码**：优先用本工具生成（盐随机、无固定值泄露风险）；
- **无法打开登录页**时才用 `db/reset-admin-password.sql`（固定盐，用完立刻改密）。

### 19.8 已知限制

- 计算是同步的，12 万次迭代约 0.5～1 秒，期间主线程阻塞（已先渲染"计算中"提示）；
- 低端设备或提高迭代次数后耗时会线性增长，暂未改为 Web Worker；
- 不校验口令复杂度（仅要求非空），与登录/改密接口保持一致；
- 生成的是 `UPDATE` 语句，需由有 `SP_ADMIN_USER` 写权限的账号执行。
