## 8. 配置台（可视化管理界面）

配置表的手写 SQL 容易出错：参数顺序错一位、`RESULT_MODE=CURSOR` 却没有 OUT CURSOR 参数、改完配置忘了刷新缓存。配置台把 `SP_METHOD_CONFIG` 与 `SP_PARAM_DEF` 合成一次编辑，所有写入走同一套校验与事务。

### 8.1 打开方式

服务启动后访问：

```
http://<host>:8081/admin/index.html
```

它是一个纯静态页面，随 jar 一起发布，不需要单独部署前端，也不依赖外网资源。

### 8.2 主要能力

| 能力 | 说明 |
|---|---|
| 方法列表 | 按方法名 / 包名 / 过程名搜索，按调用方、启用状态筛选，支持分页；列表项可直接启用或停用 |
| 多调用方 | 同一方法名可为不同调用方各配一份；按调用方查看时，回退自公共配置的行标记为「继承」，可一键「创建专属配置」 |
| 合并编辑 | 方法主表字段与参数表在同一页编辑，保存时在一个事务内写入并整体替换参数 |
| 实时校验 | 与后端 `MethodConfigService` 同规则：方法名字符集、参数名重复、CURSOR 必须 OUT、`RESULT_MODE=CURSOR` 必须有 OUT CURSOR 参数、`DECLARED` 模式不能没有参数 |
| 参数表操作 | 拖动排序、批量重排位置、方向与类型联动（填 `CURSOR` 自动改为 OUT）、空行保存时自动忽略 |
| 从字典生成 | 填 Owner / 包名 / 过程名，直接读 `ALL_ARGUMENTS` 生成参数草稿，`REF CURSOR` 自动归一为 `CURSOR`；检测到 `OVERLOAD` 会提示必须用 DECLARED |
| SQL 预览与导出 | 保存前可预览将执行的 SQL；一键导出全部配置为可重复执行的脚本，便于纳入 Git |
| 缓存自动刷新 | 保存、复制、删除、启用/停用后自动清理对应方法的执行计划缓存，不需要再手工调刷新端点 |

> 继承行（回退自 `*` 公共配置）的列表启停按钮不可用、删除按钮不显示：这两项操作只有切到公共配置或先创建专属配置才有明确作用对象。打开继承行直接保存，会新建该调用方的专属配置。

### 8.3 接口一览

所有接口前缀 `/api/admin/config`，响应统一为 `{"code","message","data"}`。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/methods?clientCode=&effective=&keyword=&enabled=&page=&size=` | 分页查询；`effective=true` 返回该调用方实际生效配置（含继承） |
| GET | `/methods/{methodName}?clientCode=` | 方法详情；无专属行时返回公共配置并标记 `fallback=true` |
| GET | `/stats?clientCode=` | 概览统计；传调用方时按实际生效配置统计 |
| GET | `/clients` | 已配置的调用方列表 |
| POST | `/methods` | 新建方法（含参数） |
| PUT | `/methods/{methodName}?clientCode=` | 保存方法；`methodName`/`clientCode` 变更时迁移参数 |
| DELETE | `/methods/{methodName}?clientCode=` | 删除方法及其参数 |
| POST | `/methods/{methodName}/toggle?clientCode=` | 启用/停用，body: `{"enabled":false}` |
| POST | `/methods/{methodName}/copy?clientCode=` | 复制，body: `{"newMethodName":"...","targetClientCode":"APP_A"}` |
| POST | `/methods/{methodName}/refresh` | 只刷新该方法的缓存（跨调用方） |
| POST | `/refresh-all` | 刷新全部缓存 |
| GET | `/owners` | 可见 schema 列表 |
| GET | `/packages?owner=` | 指定 schema 下的包 |
| GET | `/procedures?owner=&packageName=` | 包内过程；不传包名则列独立过程 |
| GET | `/draft-params?owner=&packageName=&procedure=` | 生成参数草稿；独立过程可不传包名 |
| POST | `/preview-sql` | 传入未保存的表单，返回将执行的 SQL |
| GET | `/export-sql?methodName=&clientCode=` | 导出 SQL 脚本；不传方法名则导出全部（含所有调用方） |

错误响应使用标准状态码：`400` 参数校验失败、`404` 方法不存在、`409` 方法名冲突。

### 8.4 多调用方（同一方法名，多个用户名）

配置表主键是 `(CLIENT_CODE, METHOD_NAME)`，`CLIENT_CODE='*'` 为公共默认配置，因此同一方法名可以为每个调用方各配一份。

**解析顺序（精确优先，缺省回退）**

```
请求头 X-Client-Code
  ├─ 有专属配置 → 用它
  ├─ 没有专属配置 → 回退到 '*' 公共配置
  └─ '*' 也没有 → 404 METHOD_NOT_FOUND
```

- 请求头由接入层鉴权网关注入，不要由前端直接传；不传按 `'*'` 处理，编码大小写不敏感。
- HTTP 头值必须是 ASCII：中文编码请用 UTF-8 百分号编码（`公众号` → `%E5%85%AC%E4%BC%97%E5%8F%B7`），服务端会自动解码；推荐直接使用 ASCII 编码。
- 专属行停用只影响该调用方；停用/不存在分别返回 `403 METHOD_DISABLED` / `404 METHOD_NOT_FOUND`。
- 修改公共行会影响所有回退到它的调用方；只想影响一个调用方时先创建专属配置。
- 缓存键是 `(CLIENT_CODE, METHOD_NAME)` 复合键（`\u0000` 分隔）；不能用裸方法名做键，否则不同调用方会静默复用同一份执行计划。

### 8.5 建议的使用顺序

1. 新建 → 填方法名、Schema、包名、过程名；
2. 在参数区点「从数据库读取参数」，用字典生成草稿（重载过程会提示改用 DECLARED）；
3. 核对参数方向与类型，必要时拖动排序；
4. 点「预览 SQL」确认写入内容；
5. 保存。缓存会自动刷新，接口立即可用。

> 配置台写入的是生产配置表，请在生产环境加访问控制（反向代理鉴权或内网限制），或只在测试环境开放 `/api/admin/**`。

---

> AI生成
