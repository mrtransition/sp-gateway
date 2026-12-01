<div align="center">

# sp-gateway

**配置驱动的 Oracle 存储过程调用网关**

把「逻辑方法名 → 存储过程」的映射从 Java 代码搬到配置表，实现存储过程接入零代码化。

[![Java](https://img.shields.io/badge/Java-1.8+-blue.svg)](https://www.oracle.com/java/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-2.7.18-6DB33F.svg)](https://spring.io/projects/spring-boot)
[![Oracle](https://img.shields.io/badge/Oracle-10g%20R2%2B-red.svg)](https://www.oracle.com/database/)
[![License](https://img.shields.io/badge/License-AGPL--3.0-orange.svg)](LICENSE)
[![Tests](https://img.shields.io/badge/Tests-161%20passing-brightgreen.svg)](#测试)

</div>

---

## 目录

- [这个项目解决什么问题](#这个项目解决什么问题)
- [核心能力](#核心能力)
- [快速开始](#快速开始)
- [调用方式](#调用方式)
- [配置表模型](#配置表模型)
- [配置台](#配置台)
- [参数名映射](#参数名映射)
- [运维](#运维)
- [项目结构](#项目结构)
- [测试](#测试)
- [已知限制](#已知限制)
- [文档](#文档)
- [许可](#许可)

---

## 这个项目解决什么问题

传统做法里，接入一个 Oracle 存储过程要走完整链路：写 DAO、声明参数、编译、发版。过程改一个参数，就要再走一遍。

`sp-gateway` 把这条链路压成一次配置：

```text
POST /api/execute/syncOrder
{"params": {"orderId": 3023, "status": "1"}}
        ↓
X-Client-Code 决定用哪套配置
        ↓
查配置表 → 组装调用 → 执行存储过程
        ↓
统一格式化返回
```

接入新过程 = 在配置表插两行（方法映射 + 参数定义），**不写代码、不发版**。

它不是一个通用 HTTP 网关，而是**专门为 Oracle 存储过程设计的调用中间件**。

---

## 核心能力

| 能力 | 说明 |
|---|---|
| **配置驱动** | 方法名、过程、参数、结果模式全在 `SP_METHOD_CONFIG` / `SP_PARAM_DEF` 中维护 |
| **多调用方隔离** | 同一方法名可为不同调用方各配一份；`CLIENT_CODE='*'` 为公共默认，缺失时自动回退 |
| **参数名解耦** | `API_NAME` 把对外字段名与存储过程参数名分开，改过程不影响调用方契约 |
| **两种绑定模式** | `METADATA` 由驱动自动发现签名；`DECLARED` 显式声明，支持重载过程 |
| **三种结果模式** | `CURSOR` 返回游标、`OUT_PARAMS` 返回标量、`NONE` 仅执行 |
| **错误可见** | 识别过程 `WHEN OTHERS` 回填的错误码，避免失败被伪装成"空结果" |
| **可视化配置台** | 内置 Web 界面，含登录、参数草稿生成、SQL 预览与导出 |
| **缓存治理** | 有界缓存、命中率指标、版本号原子失效、单飞加载 |
| **语句级超时** | 按方法配置超时，慢过程不长期占用连接与线程 |
| **可观测** | `/actuator/prometheus` 暴露缓存、超时、鉴权等指标 |---

## 快速开始

### 环境要求

- **JDK** 1.8+
- **Oracle** 10g R2 (10.2.0.5) 及以上
- **Maven** 3.6+（仅构建时需要）

> 兼容 10g 是有意为之：DDL 不使用 `IDENTITY` 列、分页不使用 `OFFSET/FETCH`、
> 驱动固定为 `ojdbc6 11.2.0.4`。21c 驱动官方最低只支持 12.1，无法连接 10g。

### 1. 建表

```bash
sqlplus <user>/<pwd>@<host>:1521/<service> @src/main/resources/schema-sp-config.sql
```

创建 3 张表 + 2 个序列 + 1 个触发器：

| 对象 | 用途 |
|---|---|
| `SP_METHOD_CONFIG` | 方法映射主表，主键 `(CLIENT_CODE, METHOD_NAME)` |
| `SP_PARAM_DEF` | 参数定义表，复合外键关联主表 |
| `SP_ADMIN_USER` | 配置台登录用户（口令仅存 PBKDF2 派生值） |
| `SEQ_SP_PARAM_DEF` / `SEQ_SP_ADMIN_USER` | 主键序列（替代 12c 的 IDENTITY） |
| `TRG_SP_PARAM_DEF_ID` | 从序列取 `SP_PARAM_DEF.ID`，便于手写 INSERT |

### 2. 配置连接

```properties
# config/application-local.properties（已 gitignore），或环境变量注入
spring.datasource.url=jdbc:oracle:thin:@<host>:1521/<service>
spring.datasource.username=<user>
spring.datasource.password=<password>
```

也可用环境变量：`SP_DB_URL` / `SP_DB_USER` / `SP_DB_PASSWORD`。

### 3. 启动

```bash
mvn clean package -DskipTests
java -jar target/sp-gateway-1.0.0.jar
```

看到 `Started SpGatewayApplication` 即为成功，默认端口 `8081`。

> 数据库暂时不可达也能启动（`initialization-fail-timeout=-1`），
> 此时 `/actuator/health` 返回 `DOWN`，库恢复后自动建连。

### 4. 配置一个方法

**方式 A：配置台（推荐）**

访问 `http://<host>:8081/admin/`，用首次自动创建的 **admin / admin** 登录（立即改密）。

**方式 B：直接写表**

```sql
INSERT INTO SP_METHOD_CONFIG
  (CLIENT_CODE, METHOD_NAME, SCHEMA_NAME, PACKAGE_NAME, PROCEDURE_NAME,
   BIND_MODE, RESULT_MODE, TRANSACTION_MODE, ENABLED, REMARK)
VALUES
  ('*', 'syncOrder', 'DSIP', 'PKG_ORDER', 'SYNC_ORDER',
   'DECLARED', 'CURSOR', 'NONE', 'Y', '订单同步');

INSERT INTO SP_PARAM_DEF
  (CLIENT_CODE, METHOD_NAME, PARAM_NAME, PARAM_DIRECTION, SQL_TYPE, POSITION, REQUIRED)
VALUES
  ('*', 'syncOrder', 'P_ORDER_ID', 'IN',  'NUMBER', 1, 'Y'),
  ('*', 'syncOrder', 'P_STATUS',   'IN',  'VARCHAR2', 2, 'Y'),
  ('*', 'syncOrder', 'P_RESULT',   'OUT', 'CURSOR', 3, 'N');
COMMIT;
```

### 5. 调用

```bash
curl -X POST http://localhost:8081/api/execute/syncOrder \
  -H 'Content-Type: application/json' \
  -d '{"params":{"P_ORDER_ID":3023,"P_STATUS":"1"}}'
```

```json
{
  "code": "OK",
  "method": "syncOrder",
  "costMs": 42,
  "data": { "pResult": [{ "orderId": 3023, "status": "1" }] }
}
```

> **改完配置表要刷新缓存**：`curl -X POST http://localhost:8081/actuator/sp-refresh/syncOrder`
> 用配置台保存则自动刷新。---

## 调用方式

### 请求

```http
POST /api/execute/{methodName}
Content-Type: application/json
X-Client-Code: APP_A          # 可选，缺省按 '*' 公共配置

{"params": { ... }}
```

请求体支持两种写法，等价：

```json
{"params": {"patientId": "M000880354"}}
{"patientId": "M000880354"}
```

### 响应

成功：

```json
{"code":"OK","method":"getById","client":"APP_A","costMs":85,
 "data":{"rows":[...],"errCode":"0","errMsg":"成功"}}
```

失败统一返回结构化错误，按类型区分 `code`：

| `code` | HTTP | 含义 |
|---|---|---|
| `SP_EXECUTION_ERROR` | 500 | JDBC 执行失败，带 `oraCode` 与排查 `hint` |
| `SP_PROCEDURE_ERROR` | 500 | 过程正常返回但回填了错误码 |
| `METHOD_NOT_FOUND` | 404 | 未找到匹配配置 |
| `METHOD_DISABLED` | 403 | 方法已停用 |
| `BAD_REQUEST` | 400 | 参数缺失/类型不匹配 |
| `CLIENT_NOT_AUTHORIZED` | 401 | 调用方未通过身份校验 |

### X-Client-Code

| 场景 | 行为 |
|---|---|
| 不传 | 使用 `'*'` 公共配置，与单调用方时代完全一致 |
| 传专属编码 | 优先用该调用方配置；无专属行则回退公共配置 |
| 编码大小写 | 不敏感，服务端统一转大写 |
| 含中文 | 需 UTF-8 百分号编码（HTTP 头只能 ASCII） |

---

## 配置表模型

### SP_METHOD_CONFIG

| 字段 | 说明 |
|---|---|
| `CLIENT_CODE` | 调用方编码，`*` 为公共默认；复合主键之一 |
| `METHOD_NAME` | 对外逻辑方法名；复合主键之二 |
| `SCHEMA_NAME` | 过程所属 schema，空则用连接用户 |
| `PACKAGE_NAME` | 包名，空表示独立过程 |
| `PROCEDURE_NAME` | 过程名 |
| `BIND_MODE` | `METADATA` / `DECLARED` |
| `RESULT_MODE` | `CURSOR` / `OUT_PARAMS` / `NONE` |
| `TRANSACTION_MODE` | `NONE`（过程自管）/ `SPRING`（网关托管） |
| `ENABLED` | `Y` / `N` |
| `REMARK` | 备注 |

### SP_PARAM_DEF

| 字段 | 说明 |
|---|---|
| `PARAM_NAME` | **存储过程真实参数名**（JDBC 绑定用） |
| `API_NAME` | **对外参数名**（可空，空则同 `PARAM_NAME`） |
| `PARAM_DIRECTION` | `IN` / `OUT` / `INOUT` |
| `SQL_TYPE` | 过程参数类型 |
| `API_TYPE` | 对外类型（可空，空则同 `SQL_TYPE`），仅用于请求值转换 |
| `POSITION` | 位置序号 |
| `REQUIRED` | 是否必填（仅对 IN 有效） |

### 三种模式怎么选

| 模式 | 适合 | 不适合 | 注意 |
|---|---|---|---|
| `BIND_MODE=METADATA` | 签名稳定、非重载、快速接入 | 重载过程 | 首次调用会读 `ALL_ARGUMENTS` |
| `BIND_MODE=DECLARED` | 重载过程、需精确控制顺序 | 参数未配全 | 必须列全所有参数 |
| `RESULT_MODE=CURSOR` | 查询类，返回多行 | 只有标量返回 | 必须有 OUT CURSOR 参数 |
| `RESULT_MODE=OUT_PARAMS` | 返回状态码/总数等标量 | 需要多行数据 | 游标不会被展开 |
| `RESULT_MODE=NONE` | 纯写入、批处理 | 需要感知成功与否 | 看不到 OUT 参数，含错误码 |
| `TRANSACTION_MODE=NONE` | 过程内自己 COMMIT | 需整体回滚 | 过程没 COMMIT 可能"调了没生效" |
| `TRANSACTION_MODE=SPRING` | 网关侧保证原子性 | 过程内写 COMMIT | 过程自提交会让 Spring 无法回滚 |

> 配置台里这三项都有内嵌说明，鼠标不用离开页面。---

## 配置台

访问 `http://<host>:8081/admin/`（需登录）。

| 能力 | 说明 |
|---|---|
| 方法列表 | 按方法名/包名/过程名搜索，按调用方与启停状态筛选 |
| 多调用方视图 | 显示该调用方**实际生效**的配置，继承自公共配置的行会标记 |
| 合并编辑 | 方法字段与参数表同页编辑，一个事务内写入 |
| 参数草稿 | 填 Owner/包名/过程名，读 `ALL_ARGUMENTS` 生成参数；导入时同时写回三个身份字段，并保留已填的对外名 |
| SQL 预览/导出 | 保存前看将执行的 SQL；一键导出可重复执行的脚本 |
| 用户管理 | 新建用户、重置密码、启用停用、删除 |
| 密码哈希计算器 | 忘记密码时在登录页本地生成可写库的哈希 |

**首次登录**：用户表为空时自动创建 `admin / admin`，登录后立即改密。

**保护范围**：`/api/admin/**` 与 `/admin/**` 需要登录；`/api/execute/**` 与 `/actuator/**` 不受影响。

---

## 参数名映射

### 为什么需要

原实现要求 API 入参名**必须**等于过程参数名，导致：

1. 外部字段命名被数据库实现绑定，过程改名即破坏调用方；
2. 同一过程无法对不同调用方暴露不同字段名；
3. 出参只能沿用 `O_ERR_CODE`、`CUR_RESULT` 这类过程命名。

### 怎么用

```sql
-- 对外用 patientId，过程侧仍是 P_PATIENT_ID
INSERT INTO SP_PARAM_DEF
  (CLIENT_CODE, METHOD_NAME, PARAM_NAME, API_NAME, PARAM_DIRECTION, SQL_TYPE, POSITION, REQUIRED)
VALUES
  ('WECHAT_MP', 'getById', 'P_PATIENT_ID', 'patientId', 'IN',  'VARCHAR2', 1, 'Y'),
  ('WECHAT_MP', 'getById', 'CUR_RESULT',   'rows',      'OUT', 'CURSOR',   2, 'N'),
  ('WECHAT_MP', 'getById', 'O_ERR_CODE',   'errCode',   'OUT', 'VARCHAR2', 3, 'N');
```

调用方只需面对 `patientId` / `rows` / `errCode`，过程参数名不再暴露：

```json
{"code":"OK","data":{"rows":[...],"errCode":"0"}}
```

**参数隔离**：同一过程可给不同调用方配不同对外名

```sql
('WECHAT_MP', 'getById', 'P_PATIENT_ID', 'patientId', ...)
('HIS',       'getById', 'P_PATIENT_ID', 'PAT_ID',    ...)
```

### 规则

- `API_NAME` 留空 = 与 `PARAM_NAME` 相同（存量配置零迁移）；
- 配置了 `API_NAME` 就**原样输出**，不被 `result-key-style` 二次改写（配置即契约）；
- 校验：对外名不得重复、不得等于另一参数的过程名、`API_TYPE` 不能是 `CURSOR`。

### 升级既有库

```bash
sqlplus <user>/<pwd> @db/migrate-param-api-name.sql   # 仅新增两列，可空
sqlplus <user>/<pwd> @db/migrate-admin-user.sql       # 新增登录用户表
```

---

## 运维

### 刷新缓存

配置表是缓存快照，**手工改库后必须刷新**：

```bash
curl -X POST http://localhost:8081/actuator/sp-refresh/{methodName}   # 单个
curl -X POST http://localhost:8081/actuator/sp-refresh                # 全部
```

通过配置台保存会自动失效，无需手动。

> 典型症状：库里配了 `patientId`，调用却报缺 `P_PATIENT_ID` → 就是忘了刷新。
> 报错响应里的 `hint` 会提示这一点。

### 主要配置

| 配置项 | 默认 | 说明 |
|---|---|---|
| `plan-cache-max-size` | 2000 | 执行计划缓存条数上限 |
| `call-cache-max-size` | 512 | `SimpleJdbcCall` 缓存条数上限 |
| `query-timeout-seconds` | 0 | 语句级超时（0=不限制） |
| `method-query-timeouts[client.method]` | — | 按方法覆盖超时 |
| `refresh-strategy` | version | `version` 清版本不击穿；`clear` 旧行为 |
| `client-auth-mode` | off | `off` / `whitelist` / `secret` |
| `detect-reported-error` | true | 是否把过程回填错误码判为失败 |
| `result-key-style` | camel | `camel` / `original` |
| `metadata-warmup-enabled` | true | 启动异步预热 METADATA 方法 |

完整清单见 [使用手册](docs/使用手册.md)。

### 指标

```bash
curl -s http://localhost:8081/actuator/prometheus | grep sp_gateway
```

| 指标 | 说明 |
|---|---|
| `sp_gateway_plan_cache_hits_total` / `_misses_total` | 计划缓存命中/未命中 |
| `sp_gateway_plan_load_seconds` | 计划加载耗时直方图 |
| `sp_gateway_plan_cache_size` / `call_cache_size` | 缓存条目数 |
| `sp_gateway_execution_timeouts_total{method}` | 语句级超时 |
| `sp_gateway_client_auth_rejects_total{client,reason}` | 调用方鉴权拒绝 |
| `sp_gateway_metadata_warmup_success_total` / `_total` | 预热覆盖率 |

### 重置 admin 密码

**能登录**：配置台「用户」→ 改密。

**忘记密码**：打开登录页 → 「密码忘记？生成重置用哈希值」→ 输入新密码 → 执行生成的 SQL。

> 计算在浏览器本地完成，盐随机，不上传任何数据。
> 兜底脚本 `db/reset-admin-password.sql` 使用**固定盐**，仅在无法打开登录页时使用，用完立刻改密。---

## 项目结构

```text
sp-gateway/
├── src/main/java/com/sp/gateway/
│   ├── api/            # 对外接口：执行入口、元数据查询
│   ├── executor/       # 存储过程执行、参数翻译、结果整理
│   ├── plan/           # 执行计划解析与模型
│   ├── cache/          # 计划缓存、句柄缓存、启动预热
│   ├── metadata/       # ALL_ARGUMENTS 查询（单飞）
│   ├── admin/          # 配置台后端：配置 CRUD、登录、用户管理
│   ├── security/       # 调用方鉴权、配置台登录、口令哈希
│   ├── metrics/        # Micrometer 指标
│   ├── exception/      # 统一异常与错误响应
│   └── support/        # 类型映射、参数转换、行映射
├── src/main/resources/
│   ├── schema-sp-config.sql      # 建表脚本
│   ├── application.properties    # 默认配置
│   └── static/admin/             # 配置台前端（无构建步骤）
├── db/                           # 迁移与运维脚本
└── docs/                         # 使用手册、详细设计、优化建议
```

前端是纯静态文件（无 npm、无打包），随 jar 一起发布。

---

## 测试

```bash
mvn test
```

**161 个测试全部通过**，覆盖关键契约而非只测 happy path：

| 关注点 | 举例 |
|---|---|
| 参数映射 | 入参按 API 名翻译为过程名、出参用 API 名、不被 camel 改写 |
| 错误可见性 | 过程回填 `-1745` → `SP_PROCEDURE_ERROR`；普通 ORA 错误不计为超时 |
| 缓存失效 | 刷新只递增版本不清空、并发未命中只加载一次 |
| 兼容性 | 分页 SQL 必须含 `ROWNUM` 且不含 `OFFSET`；导出脚本不写死序列 |
| 安全 | 伪造调用方在进入执行前被拒（`verify(never())`）、口令哈希与盐校验 |
| 路由契约 | 按前端实际调用路径断言，防止前后端前缀不一致 |

---

## 已知限制

- **多实例部署**：配置台会话与计划单飞都在进程内存，需要粘性会话；
- **`RESULT_MODE=NONE`** 不返回 OUT 参数，过程回填的错误码不可见；
- **错误码识别**依赖参数命名约定（`*_ERR_CODE` / `*_ERR_MSG`），非约定命名会作为普通 OUT 返回；
- **10g 的 `VARCHAR2`** 默认按字节计长，含中文的配置需预留空间；
- **配置台**未做验证码与密码复杂度策略（仅要求 ≥6 位）。

---

## 文档

| 文档 | 内容 |
|---|---|
| [技术说明（TECHNICAL.md）](docs/TECHNICAL.md) | **改代码/AI 交接先看这份**：架构、约束、执行链路、易错点 |
| [使用手册](docs/使用手册.md) | 完整配置说明、API 参考、异常排查、运维指南 |
| [详细设计](docs/详细设计.md) | 执行链路、缓存设计、关键取舍 |
| [服务方案](docs/服务方案.md) | 架构定位与适用场景 |
| [优化建议文档](docs/sp-gateway%20优化建议文档.md) | 历次优化的落地记录与验证证据 |
| [数据库配置说明](src/main/resources/schema-sp-config.sql) | 建表脚本内附字段注释 |

---

## 许可

[GNU AGPL-3.0](LICENSE)

---

<div align="center">
<sub>配置驱动 · 零代码接入 · 为 Oracle 存储过程而生</sub>
</div>