# sp-gateway 技术说明（AI 交接文档）

> **本文用途**：让没有上下文的 AI 或工程师在 15 分钟内建立准确认知，能正确修改代码而不踩坑。
> 面向"改这个项目"而非"用这个项目"。使用方式见 `README.md`，运维细节见 `docs/使用手册.md`。
>
> **最后核对**：与 `main@9ff8879` 一致；161 个 `@Test` 全部通过。

---

## 0. 一句话定位

**配置驱动的 Oracle 存储过程调用中间件**。不是通用 HTTP 网关。

```text
POST /api/execute/{methodName}  →  查配置表  →  组装 SimpleJdbcCall  →  执行存储过程  →  格式化返回
```

接入新存储过程 = 配置表插两行，**不改代码、不发版**。这是项目存在的全部理由；
任何改动若破坏"配置驱动"这个前提，方向就错了。

---

## 1. 五条必须记住的约束

改动前先确认不违反以下任意一条，违反会引入线上事故：

| # | 约束 | 违反后果 |
|---|---|---|
| 1 | **实现只用 Java 8 语法** | 编译失败（项目 `maven.compiler.target=1.8`） |
| 2 | **Oracle 10g 兼容**：DDL 禁 `IDENTITY`、SQL 禁 `OFFSET/FETCH` | 10g 上建表或分页直接报错 |
| 3 | **`PARAM_NAME` 是过程真名，`API_NAME` 才是对外名** | JDBC 绑定错位，调用必然失败 |
| 4 | **改配置表后必须失效缓存**，否则改动不生效 | 表现为"库里改了没反应" |
| 5 | **配置台接口需登录**，业务接口不需要 | 误加拦截器会拦死业务调用 |

---

## 2. 技术栈与版本

| 组件 | 版本 | 说明 |
|---|---|---|
| Java | 1.8 | 硬约束，见 §1 |
| Spring Boot | 2.7.18 | 不升级（3.x 需 Java 17） |
| Oracle JDBC | `ojdbc6` 11.2.0.4 | **不能换 21c**：其最低支持 12.1，连不上 10g |
| orai18n | 11.2.0.4 | 字符集支持，随驱动同步 |
| Caffeine | Boot BOM 管理 | 有界缓存 |
| Micrometer + Prometheus | Boot BOM 管理 | 指标导出 |

**依赖原则**：只引入 Spring Boot 官方 starter 与 Caffeine。鉴权、口令哈希、PBKDF2
均自实现，不引入 Spring Security / BCrypt（保持依赖面最小）。

---

## 3. 代码结构（6451 行主代码 / 3526 行测试）

```text
com.sp.gateway
├── api/          对外 HTTP 接口（业务侧）
│   ├── SpExecuteController      存过执行入口 POST /api/execute/{methodName}
│   └── MetadataController       元数据查询 /api/metadata/**
├── executor/     ProcedureExecutor —— 唯一执行入口，见 §5
├── plan/         配置 → ExecutionPlan 的解析与模型
├── cache/        ExecutionPlanCache / CallInstanceCache / PlanEagerLoadRunner
├── metadata/     OracleMetadataService（查 ALL_ARGUMENTS，带单飞）
├── admin/        配置台后端（配置 CRUD、登录、用户管理）
├── security/     ClientAuthorizer（调用方）/ AdminUserService（登录）/ PasswordHasher
├── metrics/      GatewayMetrics（指标注册中心）
├── exception/    统一异常 + GlobalExceptionHandler（错误码映射）
└── support/      类型映射、参数转换、列名转驼峰等无状态工具
```

**分层约定**

- `api` / `admin` 只做 HTTP 适配，不写业务逻辑；
- 业务逻辑集中在 `executor` / `plan` / `cache`；
- `support` 全部为静态工具，无状态、不注入依赖。

---

## 4. 核心概念模型

### 4.1 三种"键"

理解这三个键是理解整个项目的前提：

| 概念 | 类 | 组成 | 何时用 |
|---|---|---|---|
| **配置键** `ConfigKey` | `plan/ConfigKey` | `(CLIENT_CODE, METHOD_NAME)`，用 `\u0000` 拼接 | 查配置表、做缓存外层键 |
| **计划版本** `version` | `ExecutionPlan.version` | `long`，失效时递增 | 组装缓存键，实现原子失效 |
| **缓存键** | 字符串拼接 | 计划：`client\0method\0version`<br>句柄：`client\0method\0timeout\0version` | 各自缓存的真实 key |

> ⚠️ `\u0000` 而非 `.`：`client="A_B", method="C"` 与 `client="A", method="B_C"` 用 `.` 会撞键。

### 4.2 多调用方回退

`ExecutionPlanResolver.resolve()` 的解析顺序（**这是最容易写错的地方**）：

```text
1. 精确查 (CLIENT_CODE='APP_A', METHOD_NAME)
2. 未命中 → 回退查 (CLIENT_CODE='*', METHOD_NAME)   ← 注意是 '*'，不是 NULL
3. 仍未命中 → 抛 ConfigResolutionException（→ HTTP 404）
4. 命中但 ENABLED='N' → 抛 ConfigResolutionException（→ HTTP 403）
```

回退后 `ExecutionPlan.resolvedClientCode` 记为 `'*'` 且 `fallbackToDefault=true`。
后续构建 `SimpleJdbcCall` 用 `resolvedClientCode`，因此"APP_A 回退"与"直接调 *"
**共享同一个句柄**——这是有意设计，避免重复编译。

### 4.3 参数双名（最关键的设计）

| 字段 | 用途 | 谁在用 |
|---|---|---|
| `PARAM_NAME` | 存储过程真实参数名 | JDBC 绑定、结果取值、错误码识别 |
| `API_NAME` | 对外字段名，**可空**（空则等于 `PARAM_NAME`） | HTTP 请求解析、响应键生成 |

数据流：

```text
请求 {"patientId": "M001"}
  → findParamDefByApiName 匹配 API_NAME
  → ParamTypeConverter 按 API_TYPE（缺省 SQL_TYPE）转换
  → 以 PARAM_NAME 作为 key 放入 MapSqlParameterSource   ← 必须是过程名
  → JDBC 执行
  → 驱动返回 Map（key 为 PARAM_NAME）
  → matchValue(raw, PARAM_NAME) 取值
  → 以 API_NAME 作为响应 key
```

> ⚠️ **两个方向的映射必须成对出现**。只改一半会导致"入参通、出参空"这类难查的 bug。

---

## 5. 执行主链路（ProcedureExecutor.execute）

理解这一个方法就理解了项目核心：

```java
1. planCache.get(client, method)            // 取计划（含单飞、版本、stale 兜底）
2. validateParams(plan, params)             // 按 API_NAME 校验必填；失败抛 ParamBindingException
3. toProcedureParams(plan, params)          // API 名 → 过程名 + 类型转换
4. properties.resolveQueryTimeoutSeconds()  // 三级查找超时
5. callCache.getOrBuild(...)                // 取/建 SimpleJdbcCall（键含 timeout + version）
6. if (txMode == SPRING) transactionTemplate.execute(...) else doExecute(...)
7. doExecute:
     call.execute(source)
     → checkReportedError(plan, raw)        // 过程回填错误码检查（见 §6）
     → organizeResult(plan, raw)            // 按 RESULT_MODE 组装
```

**关键不变量**

- `SimpleJdbcCall` 一旦构建完成即不可变，且线程安全，因此可缓存复用；
- 一个实例只对应一个存储过程签名，所以缓存键必须能唯一定位签名；
- 超时值参与缓存键：不同超时需不同 `JdbcTemplate`（`queryTimeout` 设在模板上）。

---

## 6. 错误处理的四个层次

这是项目里最容易漏判的部分。**按此顺序判断，不要只看 JDBC 是否抛异常**：

```text
① JDBC 抛异常             → SpExecutionException        → 500 SP_EXECUTION_ERROR
   其中 ORA-01013 或 SQLTimeoutException 额外记超时指标
② 过程正常返回但回填错误码  → SpProcedureReportedException → 500 SP_PROCEDURE_ERROR
③ 参数与计划不匹配         → ParamBindingException       → 400 BAD_REQUEST（带刷新提示）
④ 配置缺失/停用           → ConfigResolutionException  → 404 / 403
```

### 6.1 为什么要检查②（历史缺陷）

Oracle 过程常见写法会**吞掉异常**：

```sql
EXCEPTION WHEN OTHERS THEN
  O_ERR_CODE := SQLCODE;   -- 如 -1745
  O_ERR_MSG  := SQLERRM;
```

此时 `call.execute()` **正常返回**，JDBC 层看不出失败。旧实现在 `RESULT_MODE=CURSOR`
下只收集游标参数，把 `O_ERR_CODE` 丢弃，于是失败表现为
`{"code":"OK","data":{"curResult":[]}}`——调用方以为"查无数据"。

**修复要点**（改这块时必须保持）：

1. CURSOR 模式返回**所有非 IN 参数**，不只游标；
2. 按参数名识别错误码（`*ERR_CODE` / `*ERRCODE`）与错误信息（`*ERR_MSG`）；
3. 成功码集合可配（默认 `0`、`-1`），空值/null 恒为成功；
4. 开关 `detect-reported-error` 可关闭以兼容特殊过程。

> 错误码识别**同时看 `PARAM_NAME` 与 `API_NAME`**：过程侧约定用前者，但有人会按 API 名命名。

---

## 7. 缓存体系

两个缓存，职责不同，**失效必须成对**：

| 缓存 | 内容 | 键 | 上限配置 |
|---|---|---|---|
| `ExecutionPlanCache` | 配置快照 | `client\0method\0version` | `plan-cache-max-size`（2000） |
| `CallInstanceCache` | `SimpleJdbcCall` | `client\0method\0timeout\0version` | `call-cache-max-size`（512） |

### 7.1 为什么用版本号而不是 clear()

`clear()` 会让所有在途请求同时回源查库（击穿）。版本号方案：

```text
失效 = 递增该方法 version + 失效对应句柄
旧条目不再被命中，随 Caffeine 容量/过期自然回收
新版本由第一个请求加载，其余并发请求通过单飞共享
```

`refresh-strategy=clear` 保留旧行为，用于回滚。

### 7.2 单飞（single-flight）

同一 `(client, method, version)` 的并发未命中只触发一次 `resolver.resolve`，
其余线程等待同一个 `CompletableFuture`。领头失败时跟随者各自重试（不扩散风暴）。

`OracleMetadataService.queryArgs` 也有独立单飞，避免配置台并发查询打爆 `ALL_ARGUMENTS`。

### 7.3 失效的三个入口（调用时注意粒度）

| 方法 | 语义 | 用于 |
|---|---|---|
| `invalidate(client, method)` | 单个调用方 | 专属配置变更 |
| `invalidateMethodAcrossClients(method)` | 该方法所有调用方 | 公共配置（`*`）变更 |
| `invalidateAll()` | 全部 | 手动全量刷新 |

> ⚠️ 公共配置变更必须用第二个：无法预判哪些调用方会回退到它。

---

## 8. 两套鉴权（不要混淆）

| | 业务接口 `/api/execute/**` | 配置台 `/api/admin/**`、`/admin/**` |
|---|---|---|
| 机制 | `X-Client-Code` + 可选密钥 | 登录会话（Cookie / Bearer） |
| 实现 | `security/ClientAuthorizer` | `security/AdminAuthInterceptor` + `AdminUserService` |
| 开关 | `client-auth-mode = off/whitelist/secret` | 无开关，始终生效 |
| 不通过 | 401 `CLIENT_NOT_AUTHORIZED` | 接口 401 `NOT_LOGGED_IN`；页面 302 跳登录 |

**`client-auth-mode` 三档**

- `off`（默认）：不校验，依赖上游鉴权网关注入请求头；
- `whitelist`：调用方编码必须在显式白名单 ∪ 配置表出现过的 `CLIENT_CODE`；
- `secret`：在 whitelist 基础上校验 `X-Client-Secret`（常量时间比较）。

**配置台登录要点**

- 口令 `PBKDF2WithHmacSHA256` + 16 字节随机盐 + 12 万次迭代，只存派生值；
- 会话在**进程内存**（8 小时滑动过期）→ 多实例需粘性会话；
- 连续 5 次失败锁 10 分钟；改密/停用/删除会立即失效该用户会话；
- 审计日志独立 logger `SP_GATEWAY_AUDIT`，不记录密钥内容。

---

## 9. 数据库层

### 9.1 三张表 + 两个序列 + 一个触发器

| 对象 | 主键 | 要点 |
|---|---|---|
| `SP_METHOD_CONFIG` | `(CLIENT_CODE, METHOD_NAME)` | 方法映射主表 |
| `SP_PARAM_DEF` | `ID`（序列 + 触发器） | 复合外键关联主表；`API_NAME`/`API_TYPE` 可空 |
| `SP_ADMIN_USER` | `ID`（序列） | 配置台用户，口令不可逆 |
| `SEQ_SP_PARAM_DEF` / `SEQ_SP_ADMIN_USER` | — | 替代 12c 的 `IDENTITY` |
| `TRG_SP_PARAM_DEF_ID` | — | `BEFORE INSERT` 取序列；仅便利手写 INSERT，应用侧也显式写 `NEXTVAL` |

### 9.2 10g 兼容的三个具体规避

| 12c 特性 | 替代方案 | 代码位置 |
|---|---|---|
| `IDENTITY` 列 | 序列 + 显式 `NEXTVAL`（触发器仅便利手写 INSERT） | `MethodConfigService.insertParams`、`schema-sp-config.sql` |
| `OFFSET ? ROWS FETCH NEXT ?` | 两层 `ROWNUM` 包裹 | `MethodConfigService.list / listEffective` |
| 21c JDBC 驱动 | `ojdbc6 11.2.0.4` | `pom.xml` |

**分页的正确写法**（写错过一次，务必照抄）：

```sql
SELECT * FROM (
  SELECT t.*, ROWNUM AS SP_RN FROM (
    SELECT ... ORDER BY ...
  ) t WHERE ROWNUM <= ?      -- 上界（page*size）
) WHERE SP_RN > ?            -- 偏移（(page-1)*size）
```

> ⚠️ 不能写成 `WHERE ROWNUM > ? AND ROWNUM <= ?`：第一层过滤后 ROWNUM 重排，永远返回空集。
> 已用 `MethodConfigServicePagingTest` 锁死参数语义（`[上界, 偏移]`）。

### 9.3 插入参数的两种库结构

`insertParams` 运行期探测 `USER_SEQUENCES`，自适应：

```text
有 SEQ_SP_PARAM_DEF  → INSERT (ID, ...) VALUES (SEQ_SP_PARAM_DEF.NEXTVAL, ...)
无该序列（IDENTITY 库）→ INSERT (...) VALUES (...)     -- 交给自增
```

> ⚠️ 硬编码任一种都会让另一类库无法保存配置（曾因此线上回归）。

---

## 10. HTTP 接口清单

### 10.1 业务接口（无需登录）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/execute/{methodName}` | 执行；body `{"params":{...}}` 或扁平对象 |
| GET | `/api/metadata/args` | 查过程签名（辅助配置） |

### 10.2 配置台（需登录，前缀 `/api/admin`）

`config` 组：`GET /methods`、`GET /methods/{name}`、`POST /methods`、`PUT /methods/{name}`、
`DELETE /methods/{name}`、`POST /methods/{name}/toggle|copy|refresh`、
`GET /stats|clients|owners|packages|procedures|draft-params`、
`POST /preview-sql`、`GET /export-sql`、`POST /refresh-all`

`auth` 组：`POST /login`、`POST /logout`、`GET /me`、`POST /change-password`

`users` 组：`GET/POST /users`、`POST /users/{u}/password`、`POST /users/{u}/enabled`、`DELETE /users/{u}`

### 10.3 错误码总表（`GlobalExceptionHandler`）

| code | HTTP | 触发 |
|---|---|---|
| `SP_EXECUTION_ERROR` | 500 | JDBC 异常（含 ORA 码与 hint） |
| `SP_PROCEDURE_ERROR` | 500 | 过程回填错误码 |
| `METHOD_NOT_FOUND` | 404 | 配置不存在 |
| `METHOD_DISABLED` | 403 | 配置停用 |
| `BAD_REQUEST` | 400 | 参数/请求体问题 |
| `CLIENT_NOT_AUTHORIZED` | 401 | 调用方校验失败 |
| `NOT_LOGGED_IN` | 401 | 配置台未登录 |
| `CONFIG_CONFLICT` / `CONFIG_NOT_FOUND` | 409 / 404 | 配置台写操作 |

---

## 11. 配置项全景

`SpGatewayProperties`（前缀 `sp-gateway`）。**kebab-case 与驼峰对应**：
`plan-cache-max-size` ↔ `planCacheMaxSize`。

| 配置 | 默认 | 作用 | 改动注意 |
|---|---|---|---|
| `plan-cache-max-size` | 2000 | 计划缓存上限 | 小于活跃方法数会频繁淘汰 |
| `call-cache-max-size` | 512 | 句柄缓存上限 | 同上 |
| `plan-cache-ttl-seconds` | 0 | 计划过期秒数 | >0 会周期性回源 |
| `query-timeout-seconds` | 0 | 全局语句超时 | 0 = 不限，慎用非 0 |
| `method-query-timeouts` | 空 | 按 `client.method` 覆盖 | 键格式必须含 `.` |
| `refresh-strategy` | version | 失效策略 | `clear` 为旧行为 |
| `stale-while-revalidate-seconds` | 0 | 版本切换窗口复用旧值 | >0 才生效 |
| `client-auth-mode` | off | 调用方校验 | 见 §8 |
| `detect-reported-error` | true | 是否识别回填错误码 | 见 §6 |
| `success-error-codes` | `0,-1` | 视为成功的错误码 | 特殊成功约定需扩展 |
| `result-key-style` | camel | OUT 键名风格 | 配了 `API_NAME` 时该项不生效 |
| `single-flight-enabled` | true | 并发加载合并 | — |
| `metadata-warmup-enabled` | true | 启动异步预热 | 后台线程，不阻塞启动 |
| `eager-load` | false | 启动全量加载 | 方法多会拖慢启动 |
| `initialization-fail-timeout` | -1 | DB 不通是否启动失败 | -1 = 不失败 |

---

## 12. 指标（`/actuator/prometheus`）

Micrometer 命名自动转换：`sp.gateway.plan.cache.hits` → `sp_gateway_plan_cache_hits_total`。

| 指标 | 类型 | 用途 |
|---|---|---|
| `sp_gateway_plan_cache_hits_total` / `_misses_total` | Counter | 命中率 |
| `sp_gateway_plan_load_seconds` | Histogram | 加载耗时 P99 |
| `sp_gateway_plan_cache_size` / `_call_cache_size` | Gauge | 条目数是否触顶 |
| `sp_gateway_execution_timeouts_total{method}` | Counter | 哪些方法超时 |
| `sp_gateway_client_auth_rejects_total{client,reason}` | Counter | 疑似伪造 |
| `sp_gateway_plan_singleflight_joins_total` / `_inflight` | Counter/Gauge | 单飞效果 |
| `sp_gateway_metadata_warmup_success_total` / `_total` | Counter | 预热覆盖率 |
| `sp_gateway_plan_version_invalidations_total{method}` | Counter | 失效次数 |

---

## 13. 前端（配置台）

纯静态，无构建步骤：`static/admin/{index,login}.html` + `admin.js`(2468 行) + `pbkdf2.js`。

**状态机**：`state.mode ∈ {idle, create, edit}`；`state.current` 是工作副本，
`state.snapshot` 用于 dirty 判断（`JSON.stringify` 比较）。

**校验双份实现**：前端 `validate(m)` 与后端 `MethodConfigService.runValidation()`
规则必须保持一致（方法名字符集、参数名唯一、CURSOR 必须 OUT、DECLARED 不能空）。
改校验规则时**两边都要改**。

**请求函数三个前缀**（曾因此出过 404）：

```js
requestRaw(fullPath)      // 通用
request(path)             // /api/admin/config/*
adminRequest(path)        // /api/admin/users/*  ← 用户管理用这个
```

**登录页哈希计算器**：`pbkdf2.js` 是纯 JS 实现的 SHA-256/HMAC/PBKDF2，
**刻意不用 `crypto.subtle`**——它只在 HTTPS/localhost 可用，而实际访问是
`http://内网IP:8081`，用了会在真实环境静默失效。

---

## 14. 测试地图

161 个 `@Test`，27 个测试类。**按"改什么看哪个测试"索引**：

| 改动区域 | 对应测试 |
|---|---|
| 执行链路 / 参数映射 | `executor/ParamApiMappingTest`、`ProcedureExecutorReportedErrorTest`、`ProcedureExecutorTimeoutTest` |
| 缓存 / 失效 / 单飞 | `cache/ExecutionPlanCacheTest`、`ExecutionPlanVersionAndSingleFlightTest`、`CallInstanceCacheTimeoutTest` |
| 配置解析 / 回退 | `plan/ExecutionPlanResolverTest`、`ConfigKeyTest` |
| 分页 / 插入 / 导出 | `admin/service/MethodConfigServicePagingTest`、`MethodConfigServiceInsertParamsTest`、`ConfigSqlExporterOracle10gTest` |
| 配置校验 | `admin/service/MethodConfigServiceValidationTest`、`ParamApiMappingValidationTest` |
| 业务鉴权 | `security/ClientAuthorizerTest`、`api/SpExecuteControllerAuthTest` |
| 配置台登录 | `security/AdminAuthInterceptorTest`、`PasswordHasherTest`、`admin/AdminUserControllerRoutingTest` |
| 启动流程 | `cache/PlanEagerLoadRunnerNonBlockingTest`、`P0WiringSmokeTest` |

**测试风格**：不用 Spring 上下文（除 `P0WiringSmokeTest`），用 Mock + 手写 Fake
（如 `CountingResolver`），断言**契约**而非实现细节。例如分页测试断言 SQL 必须含
`ROWNUM` 且不含 `OFFSET`，而不是断言某个方法被调用。

---

## 15. 修改指南（常见任务）

### 新增一个配置项
1. `SpGatewayProperties` 加字段 + getter/setter（kebab-case 自动映射）；
2. `application.properties` 加默认值与注释；
3. 更新 `docs/使用手册.md` 配置表与 `README.md` 配置表；
4. 对应测试（至少覆盖默认值与边界）。

### 修改执行逻辑
1. 只改 `ProcedureExecutor` 的私有方法，保持 `execute()` 签名不变；
2. 注意 §6 的四层错误判断顺序；
3. 跑 `executor/*` 全部测试。

### 改数据库相关 SQL
1. 检查是否用到 10g 不支持的语法（§9.2）；
2. 若涉及插入，确认两种库结构都能工作（§9.3）；
3. 分页照抄 §9.2 的两层 ROWNUM 写法。

### 改配置台前端
1. 校验规则与后端同步（§13）；
2. 请求前缀选对（§13 三个函数）；
3. **必须在浏览器里点一遍**——历史上两次 404 都是接口测试通过但页面打不开。

---

## 16. 已知限制（不要误以为是 bug）

| 限制 | 原因 | 影响 |
|---|---|---|
| 配置台会话在内存 | 未引入分布式会话 | 多实例需粘性会话 |
| 单飞是进程内 | 未用分布式锁 | N 实例最多 N 次加载 |
| `RESULT_MODE=NONE` 无 OUT | 该模式不返回任何参数 | 过程回填的错误码不可见 |
| 错误码识别依赖命名 | 约定 `*_ERR_CODE` | 非约定命名按普通 OUT 返回 |
| 预热失败不重试 | 无恢复钩子 | 首次调用按需加载（功能正常） |
| 配置台无验证码 | 仅 5 次锁定 | 生产建议加网关层限流 |
| 10g `VARCHAR2` 按字节 | Oracle 行为 | 含中文配置需预留空间 |

---

## 17. 文档索引

| 文档 | 用途 |
|---|---|
| `README.md` | 面向使用者：快速开始、调用方式、运维 |
| **本文** `TECHNICAL.md` | 面向改代码者 / AI：架构、约束、坑 |
| `docs/使用手册.md` | 最完整：每项功能、异常排查、运维指南 |
| `docs/详细设计.md` | 设计取舍的原始推导 |
| `docs/sp-gateway 优化建议文档.md` | 历次优化的落地记录与实测证据（含踩坑复盘） |
| `db/*.sql` | 迁移与运维脚本，执行前先读头部注释 |

---

## 18. 十条最有价值的经验（来自实际踩坑）

1. **接口测试全绿 ≠ 功能可用**：两次 404（`/admin/` 与用户管理）都只在浏览器点击时暴露。
2. **写死序列会让另一类库崩**：参数插入必须按库结构自适应。
3. **ROWNUM 分页写法唯一正确**：`> ?` 放在外层，否则永远空集。
4. **过程回填错误码必须主动检查**：JDBC 不抛异常不等于成功。
5. **`crypto.subtle` 在 http+IP 下不可用**：自实现 PBKDF2 才可靠。
6. **改配置表必须刷缓存**：否则"改了没反应"，且很难联想到缓存。
7. **预热/加载不能占启动主线程**：数据库不可达时会拖死启动。
8. **`\u0000` 拼键**：避免 client/method 组合撞键。
9. **内存注释里的配置项必须真实现**：曾写过 `admin-init-password` 但代码里没有。
10. **固定盐脚本是安全债**：优先用随机盐的交互式方案。---

## 附录 A：功能清单（按模块）

> 每项标注**实现位置**与**验证方式**，便于 AI 定位与判断是否已覆盖。

### A1. 业务执行能力

| 功能 | 实现 | 验证 |
|---|---|---|
| 按方法名执行存储过程 | `SpExecuteController.execute` → `ProcedureExecutor.execute` | `SpExecuteControllerTest` |
| 请求体两种写法（`params` 包裹 / 扁平） | `extractParams` | 同上 |
| `{"params": null}` 视为无参数（不误当参数名） | `extractParams` 显式判断 | 同上 |
| 多调用方按 `X-Client-Code` 分流 | `ConfigKey.normalizeClient` | `ConfigKeyTest` |
| 调用方编码百分号解码（支持中文） | `decodeClientCode` | `SpExecuteControllerTest` |
| 专属配置缺失时回退 `'*'` | `ExecutionPlanResolver.resolve` | `ExecutionPlanResolverTest` |
| 停用方法拒绝执行（403） | 同上的 ENABLED 判断 | `ExecutionPlanResolverTest` |
| 入参按 `API_NAME` 接收、按 `PARAM_NAME` 绑定 | `toProcedureParams` | `ParamApiMappingTest` |
| 入参类型转换（NUMBER/DATE/CLOB 等） | `ParamTypeConverter` | `ParamTypeConverterTest` |
| 出参按 `API_NAME` 输出 | `organizeResult` + `apiKey` | `ParamApiMappingTest` |
| 游标列名转小驼峰 | `CamelCaseColumnMapRowMapper` | `CamelCaseColumnMapRowMapperTest` |
| CURSOR 模式返回全部 OUT 参数 | `organizeResult` 的 `isOutput` 判断 | `ProcedureExecutorReportedErrorTest` |
| 过程回填错误码被判为失败 | `checkReportedError` | 同上 |
| 语句级超时 | `resolveQueryTimeoutSeconds` + 独立 `JdbcTemplate` | `ProcedureExecutorTimeoutTest` |
| Spring 事务模式 | `transactionTemplate.execute` | — |

### A2. 配置管理

| 功能 | 实现 | 验证 |
|---|---|---|
| 列表分页（ROWNUM） | `MethodConfigService.list` | `MethodConfigServicePagingTest` |
| 按调用方看"实际生效"配置 | `listEffective`（CTE + 继承标记） | 同上 |
| 新建 / 更新 / 重命名 / 换调用方 | `save` | `MethodConfigServiceValidationTest` |
| 删除（含参数） | `delete` | — |
| 启用 / 停用 | `toggle` | — |
| 复制（跨调用方 / 同调用方新名） | `copy` | — |
| 统计概览 | `stats` / `stats(client)` | — |
| 保存时联动失效缓存 | `save/delete/toggle` 末尾调 `executor.invalidate` | `ExecutionPlanVersionAndSingleFlightTest` |
| 导出可重复执行 SQL | `ConfigSqlExporter` | `ConfigSqlExporterOracle10gTest` |
| 保存前预览 SQL | `preview-sql` | — |

### A3. 元数据辅助

| 功能 | 实现 | 验证 |
|---|---|---|
| 列出可见 schema | `OracleMetadataService.listOwners` | — |
| 列出包 / 过程 | `listPackages` / `listProcedures` | — |
| 由 `ALL_ARGUMENTS` 生成参数草稿 | `generateParamDraft` | — |
| `REF CURSOR` 归一为 `CURSOR` | `mapSqlType` | — |
| `IN/OUT` 归一为 `INOUT` | `mapDirection` | — |
| 重载检测（提示必须用 DECLARED） | `hasOverload` | — |
| 并发查询单飞 | `queryArgs` + `CompletableFuture` | `OracleMetadataServiceSingleFlightTest` |

### A4. 缓存与性能

| 功能 | 实现 | 验证 |
|---|---|---|
| 计划缓存有界（Caffeine） | `ExecutionPlanCache` 构造 | `ExecutionPlanCacheTest` |
| 句柄缓存有界 | `CallInstanceCache` 构造 | `CallInstanceCacheTimeoutTest` |
| 版本号原子失效 | `invalidate*` + `versionOf` | `ExecutionPlanVersionAndSingleFlightTest` |
| 两种失效策略可切 | `refresh-strategy` | 同上 |
| stale-while-revalidate | `findAnyVersion` + `refreshInBackground` | 同上 |
| 加载单飞 | `loadWithSingleFlight` | 同上 |
| 启动异步预热（不阻塞） | `PlanEagerLoadRunner`（daemon 线程池） | `PlanEagerLoadRunnerNonBlockingTest` |
| 启动全量预加载 | `eagerLoadAll` | — |

### A5. 安全

| 功能 | 实现 | 验证 |
|---|---|---|
| 调用方白名单校验 | `ClientAuthorizer` | `ClientAuthorizerTest` |
| 调用方共享密钥（常量时间比较） | 同上 | 同上 |
| 配置表不可用时退化只认显式白名单 | `isKnownClient` 异常分支 | 同上 |
| 配置台登录（Cookie + Bearer） | `AdminAuthInterceptor` | `AdminAuthInterceptorTest` |
| 口令 PBKDF2 哈希 | `PasswordHasher` | `PasswordHasherTest` |
| 失败计数与锁定 | `AdminUserService.login` | — |
| 改密/停用立即踢下线 | `resetPassword` / `setEnabled` | — |
| 审计日志 | logger `SP_GATEWAY_AUDIT` | 手工验证 |
| 登录页本地哈希计算器 | `static/admin/pbkdf2.js` | 与 Java 逐字节比对 |

### A6. 可观测性

| 功能 | 实现 |
|---|---|
| 缓存命中/未命中/加载耗时 | `GatewayMetrics` |
| 缓存条目数 Gauge | 同上 |
| 超时计数（按方法） | 同上 |
| 鉴权拒绝计数（按 client+reason） | 同上 |
| 单飞/预热/版本切换指标 | 同上 |
| Prometheus 端点 | `management.endpoints.web.exposure.include` |

### A7. 配置台前端

| 功能 | 实现 |
|---|---|
| 方法列表（搜索/筛选/分页） | `admin.js` `loadList` |
| 合并编辑（方法 + 参数同页） | `renderDetail` |
| 参数表拖动排序、批量重排 | `moveParam` / `numberPositions` |
| 从数据库读取参数（保留已填内容 + 写回身份字段） | `pullDraft` → `applyDraft` |
| 三种模式内嵌说明 | `modeSelector` + `MODE_DOC` |
| SQL 预览 / 导出 | `showPreview` / `exportAll` |
| 用户管理（增删改启停） | `openUserAdmin` |
| 登录 / 退出 / 当前用户 | `login.js`、顶栏 |

---

## 附录 B：状态流转图（文字版）

### B1. 一次调用

```text
HTTP POST /api/execute/getById   Header: X-Client-Code=APP_A
  │
  ├─ ClientAuthorizer.authorize       ← auth-mode=off 时直接放行
  │     └─ 拒绝 → 401 CLIENT_NOT_AUTHORIZED（不触达数据库）
  │
  ├─ ConfigKey.normalizeClient → ("APP_A", "getById")
  ├─ ExecutionPlanCache.get
  │     ├─ 命中（key 含当前 version）→ 返回
  │     └─ 未命中 → 单飞加载 resolver.resolve
  │            ├─ 查 APP_A 行 → 未命中查 '*' 行 → 都没有 → 404
  │            └─ 查参数定义 → 静态校验 → 返回 ExecutionPlan（带 version）
  │
  ├─ validateParams     （按 API_NAME 判必填）→ 缺失 → 400 + hint
  ├─ toProcedureParams  （API 名 → 过程名 + 类型转换）
  ├─ resolveQueryTimeoutSeconds（请求方 → 命中行 → 全局）
  ├─ CallInstanceCache.getOrBuild（key 含 timeout + version）
  │
  ├─ [txMode=SPRING] → TransactionTemplate.execute
  │
  ├─ SimpleJdbcCall.execute(source)
  │     ├─ 抛异常 → 超时判断 → SP_EXECUTION_ERROR
  │     └─ 正常返回 → checkReportedError
  │            └─ 错误码非成功 → SP_PROCEDURE_ERROR
  │
  └─ organizeResult（按 RESULT_MODE + API_NAME）→ 200 OK
```

### B2. 配置变更

```text
配置台保存 / 手工改库后刷新
  │
  ├─ 配置台路径：save() 内联调 executor.invalidate(client, method)
  │     且若 client='*' 额外调 invalidate(method)（跨调用方）
  │
  └─ invalidate 内部
        ├─ version：methodVersion++ ；callCache.invalidate(...)
        └─ clear  ：cache.invalidateAll()；callCache.invalidate(...)
```

---

## 附录 C：术语对照

| 中文 | 英文 / 代码 | 含义 |
|---|---|---|
| 调用方 | client / `CLIENT_CODE` | 请求来源标识，`*` 为公共 |
| 逻辑方法名 | method / `METHOD_NAME` | 对外暴露的方法标识 |
| 执行计划 | `ExecutionPlan` | 一行配置 + 参数列表的不可变快照 |
| 参数定义 | `ParamDefinition` | 单个参数的元数据 |
| 过程参数名 | `PARAM_NAME` / `procName` | 存储过程真实参数名 |
| 对外参数名 | `API_NAME` / `apiName` | HTTP 层字段名 |
| 绑定模式 | `BIND_MODE` | 参数从哪来 |
| 结果模式 | `RESULT_MODE` | 返回什么 |
| 事务模式 | `TRANSACTION_MODE` | 谁控制提交 |
| 句柄 | call / `SimpleJdbcCall` | 编译后的过程调用对象 |
| 单飞 | single-flight | 并发请求合并为一次加载 |
| 预热 | warm-up | 启动时提前加载 |
| 版本号 | version | 缓存失效用的代际标记 |
| 回填错误码 | reported error code | 过程通过 OUT 参数回报的 SQLCODE |

---

## 附录 D：快速自检清单

接手或大改前，按顺序确认：

```text
[ ] mvn -o test 全绿（161 个）
[ ] java -jar 能启动，/actuator/health = 200
[ ] 建表脚本已在目标库执行（4 表 + 2 序列）
[ ] 若从旧版本升级：执行过 migrate-param-api-name.sql 与 migrate-admin-user.sql
[ ] 配置台能登录（admin/admin，或已改密）
[ ] 一个已知方法能调通：POST /api/execute/{method}
[ ] /actuator/prometheus 能看到 sp_gateway_* 指标
```

改完后额外确认：

```text
[ ] 涉及 SQL 的改动：不含 IDENTITY / OFFSET-FETCH
[ ] 涉及参数绑定：PARAM_NAME 与 API_NAME 两个方向都通了
[ ] 涉及前端：在浏览器里实际点过（不只是接口测试）
[ ] 涉及配置项：README / 使用手册 / 本文三处同步
```