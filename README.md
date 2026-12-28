# 银行交易对账与差错处理平台

基于 Java 17、Spring Boot、MyBatis 和 MySQL 的本地模拟项目。经办人上传内部交易流水和渠道账单，系统按业务日及交易号对账。双方金额和币种一致的流水通过匹配，其余流水生成差错。经办人提交处理意见，复核人确认关闭或退回补充，系统全程记录状态变化。

浏览器工作台覆盖账单导入、执行和重跑、批次历史、差错筛选、CSV 导出，以及经办和复核。页面内可直接下载两份模拟账单。顶部的「待办差错」汇总多个业务日中当前角色需要处理的记录。

## 工程结构

项目按业务能力分包，以一个 Spring Boot 应用打包。批次和差错共用数据库，对账成功状态与差错生成在同一个事务内提交。

```text
bank-reconciliation/
├── pom.xml
├── compose.yaml
├── deploy/                                内网部署与备份恢复
├── examples/                              模拟账单
├── scripts/                               本地演示
└── src/
    ├── main/
    │   ├── java/com/portfolio/reconciliation/
    │   │   ├── ReconciliationApplication.java
    │   │   ├── batch/                     账单导入和对账批次
    │   │   │   ├── api/                   批次 HTTP 接口
    │   │   │   ├── application/           用例编排、事务、仓储和读取接口
    │   │   │   ├── domain/                批次与账单模型、账单内容指纹
    │   │   │   └── infrastructure/        CSV 读取、MyBatis 适配
    │   │   ├── discrepancy/              差错、复核与审计
    │   │   │   ├── api/
    │   │   │   ├── application/
    │   │   │   ├── domain/
    │   │   │   └── infrastructure/
    │   │   ├── security/                 账号、角色、会话和 CSRF
    │   │   └── shared/                   通用异常、HTTP 错误转换和数据库探针
    │   └── resources/
    │       ├── application.yml
    │       ├── db/migration/              Flyway 迁移
    │       ├── mapper/                    按业务划分的 MyBatis SQL
    │       └── static/                    浏览器工作台
    └── test/java/                         单元、架构和 MySQL 集成测试
```

HTTP 层调用应用服务。应用服务定义仓储接口和事务边界，MyBatis 实现仓储接口。领域模型保存业务状态和规则，独立于 HTTP、Spring 和 MyBatis。架构测试会检查这些依赖方向，以及批次和差错的 Java 实现之间的隔离。

工程目录参考 [Maven 标准目录布局](https://maven.apache.org/guides/introduction/introduction-to-the-standard-directory-layout.html) 和 [Spring Boot 代码布局](https://docs.spring.io/spring-boot/reference/using/structuring-your-code.html)。金融场景的分包参考 [Apache Fineract 网银后端模块说明](https://github.com/apache/fineract-consumer-facing/blob/main/docs/consumer/architecture/modules.adoc)。

## 启动与演示

受控内网环境可使用 [内网部署与恢复](deploy/README.md) 中的独立 Compose 配置。该配置提供 HTTPS、个人账号、数据库网络隔离、健康探针与备份恢复命令。

### Docker Compose

首次运行需要 Docker Desktop 或 Docker Engine 与 Compose。复制 `.env.example` 为 `.env`，填入数据库、经办和复核三个本地密码。经办和复核密码必须不同。

```powershell
if (!(Test-Path -LiteralPath .env)) { Copy-Item .env.example .env }
# 编辑 .env 中的三个密码后启动
docker compose up -d --build --wait
```

打开 `http://127.0.0.1:<APP_PORT>`，使用 `operator` 或 `reviewer` 登录。默认只向本机公开 8080 和 3307。可在 `.env` 通过 `APP_PORT`、`DB_PORT` 修改映射。首次构建需要下载 Maven 依赖，网络需要镜像时可配置 `MAVEN_MIRROR_URL`。未手动停止的服务会随 Docker 恢复运行。使用 `docker compose stop` 停止服务，数据保存在 MySQL 命名卷中。

### 本机 Maven

需要 JDK 17 或 21、Maven 3.6.3 以上以及 MySQL 8.0 或 8.4。以下命令使用 PowerShell 7。

```powershell
$env:DB_PASSWORD = '<本地数据库密码>'
$env:OPERATOR_PASSWORD = '<本地经办密码>'
$env:REVIEWER_PASSWORD = '<本地复核密码>'
docker compose up -d --wait mysql
mvn spring-boot:run
```

尖括号中的值需要替换。经办和复核密码必须不同。使用已有 MySQL 时，先创建空数据库，设置 `DB_URL`、`DB_USERNAME` 和 `DB_PASSWORD`，然后直接启动应用。Flyway 启动时创建项目表。也可先执行 `mvn package`，再用 `java -jar target/bank-reconciliation-0.1.0-SNAPSHOT.jar` 启动。示例连接地址为 `jdbc:mysql://127.0.0.1:3307/bank_reconciliation?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`。

### 验收演示

1. 以经办员登录，选择一个新业务日。下载并上传两份样例，重复上传一次内部流水，验证返回原回执。在渠道账单栏误传内部样例，确认工作台提示新增 1 笔、缺少 1 笔、金额或币种变更 2 笔。重新上传渠道样例可取回原回执。
2. 执行对账并查看差错，样例应产生内部单边、渠道单边、金额不符和币种不符各一条。按交易号 `TX-002` 筛选，导出 CSV 应只包含该笔记录。
3. 经办员提交差错，复核员从「待办差错」直接打开记录，可以确认关闭，也可以写明理由退回。退回的记录回到经办员待办，复核关闭后从原批次打开详情核对完整历史。
4. 从批次历史打开该业务日，核对结果和执行次数。

也可以在 PowerShell 7 设置与运行中应用相同的经办和复核密码，再执行以下脚本。脚本会上传样例、重复导入、对账并完成一次提交和复核。同一业务日可重复执行。

```powershell
./scripts/demo.ps1 -BusinessDate 2026-12-04
```

样例预期有 4 条差错：一条内部单边、一条渠道单边、一条金额不符和一条币种不符。另有一笔正常匹配。

## API

浏览器使用个人账号和会话 cookie。本地演示账号为 `operator` 和 `reviewer`，演示脚本也可使用 HTTP Basic。内网配置从部署账号文件读取人员账号。写操作使用 `GET /api/csrf` 返回的头名称及 token，请求须保留会话 cookie。登录或退出后重新获取 token。

| 方法和路径 | 角色 | 行为 |
| --- | --- | --- |
| `GET /api/csrf` | 登录前后 | 获取写请求所需的 CSRF token |
| `POST /api/login` | 登录前 | 提交表单字段 `username` 和 `password`，成功后建立会话 |
| `POST /api/logout` | 两种角色 | 结束当前会话 |
| `GET /api/session` | 两种角色 | 查看当前身份和角色 |
| `GET /api/batches` | 两种角色 | 业务日倒序查询历史，可传 `before`、`status`、`limit` |
| `POST /api/batches/{date}/imports/{source}` | 经办 | Multipart 字段 `file`。首次 201，内容相同 200，内容冲突 409 并返回差异笔数 |
| `GET /api/batches/{date}` | 两种角色 | 查看批次状态和两个来源的导入记录 |
| `POST /api/batches/{date}/run` | 经办 | 两账齐备后执行或重跑。检查响应的 `status`。成功的批次返回原结果 |
| `GET /api/batches/{date}/discrepancies` | 两种角色 | 按 ID 分页，支持 `afterId`、`limit`、`kind`、`status`、`transactionId` |
| `GET /api/batches/{date}/discrepancies/summary` | 两种角色 | 批次差错状态与类型统计、是否全部结案及多币种精确资金敞口 |
| `GET /api/batches/{date}/discrepancies/export` | 两种角色 | 导出当前筛选条件的完整 CSV，支持 `kind`、`status`、`transactionId` |
| `GET /api/discrepancies/inbox` | 两种角色 | 经办员查待处理，复核员查待复核。支持 `businessDate`、`kind`、`transactionId` 筛选及游标翻页 |
| `GET /api/discrepancies/inbox/count` | 两种角色 | 查询当前角色的待办差错总数 |
| `GET /api/discrepancies/{id}` | 两种角色 | 查看差错详情与审计事件 |
| `POST /api/discrepancies/{id}/submit` | 经办 | 提交 `{"note":"处理说明"}`，从 OPEN 转到 IN_REVIEW |
| `POST /api/discrepancies/{id}/review` | 复核 | 提交 `{"note":"复核说明"}`，从 IN_REVIEW 转到 CLOSED |
| `POST /api/discrepancies/{id}/return` | 复核 | 提交 `{"note":"退回理由"}`，从 IN_REVIEW 转回 OPEN |
| `POST /api/discrepancies/bulk/submit` | 经办 | 批量提交 `{"ids":[...],"note":"..."}`（单次 1~100 条，原子事务，按 ID 升序加锁防死锁） |
| `POST /api/discrepancies/bulk/review` | 复核 | 批量复核关闭 `{"ids":[...],"note":"..."}`（单次 1~100 条，原子事务，逐条校验四眼复核） |
| `POST /api/discrepancies/bulk/return` | 复核 | 批量退回经办 `{"ids":[...],"note":"..."}`（单次 1~100 条，原子事务） |

日期格式为 `YYYY-MM-DD`，来源为 `INTERNAL` 或 `CHANNEL`。CSV 是 UTF-8，表头为 `transaction_id,amount,currency`。单文件上限 2 MB 或 20,000 条数据。交易号区分大小写，每个来源内必须唯一。金额非负，最多 17 位整数和 2 位小数，币种为 3 个大写字母。无交易的来源可上传只有表头的文件。本项目按两位小数处理模拟数据。

同一业务日、同一来源的文件内容冲突时，接口保留原账单并返回 `STATEMENT_CONFLICT`。响应中的 `differences` 以原账单为基准，`added` 为新文件独有的交易笔数，`missing` 为新文件缺少的交易笔数，`changed` 为同交易号下金额或币种变更的笔数，两项同时变化只计一笔。该摘要用于核对重传文件，与内部流水和渠道账单之间的对账差错分开计算。

数据库连接暂时不可用时，接口返回 HTTP 503 和 `DATABASE_UNAVAILABLE`。若写操作的响应中断或超时，恢复后先查询批次或差错的最新状态，再决定是否重试。

## 可靠性设计

- **重复导入**：CSV 先校验、按交易号排序并规范化金额，再计算 SHA-256。业务日和来源作为导入主键，账单行和导入记录同一事务。重复提交等价内容直接返回原回执。同业务日、同来源的不同内容返回冲突。
- **失败重跑**：批次行锁串行化同一业务日的导入和对账。批次只读已提交的两份账单，用关联查询生成差错。差错写入与成功标记放在同一个事务保存点内。数据库语句失败时回滚该段写入，再记录 FAILED。若服务在事务提交前中断，MySQL 回滚整个未提交事务，可以再次调用 run。已成功的批次再次执行时返回原结果，保留差错处理历史。
- **差错留痕**：状态变更与审计写入使用同一个数据库事务。行锁保护并发状态迁移，角色由登录身份决定。审计记录保存原状态、目标状态、操作人、备注和时间。
- **跨日期待办**：角色由登录信息确定，待办读取差错的当前状态。提交、退回和关闭后，下次查询会看到状态变化。队列按业务日期和差错 ID 排序，使用组合索引和游标翻页。同一业务日内按 ID 排序；处理过程中产生的新待办可以通过刷新回到首屏查看。
- **批量原子处理**：批量提交、复核与退回在单事务内按差错 ID 升序加行锁（防并发死锁），逐条执行状态和四眼复核校验并写入审计，任一条失败整批回滚。
- **全链路追踪与安全审计**：Nginx 透传 `X-Request-ID` 至应用 MDC 结构化日志与响应头，登录成功/失败与登出事件均记录脱敏安全审计日志。
- **项目范围**：单渠道、按日手动触发，差错关闭只更新业务工单状态。内网部署使用 HTTPS、安全响应头和按人员配置的账号，配套 `deploy/preflight.sh`、`deploy/db.sh` 与 `deploy/LAUNCH_CHECKLIST.md`。

## 验证

```powershell
mvn test

# 先准备专用的空 MySQL 测试库。集成测试会写入模拟记录并创建临时故障触发器。
$env:IT_DB_URL = 'jdbc:mysql://127.0.0.1:3306/bank_reconciliation_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:IT_DB_USERNAME = '<测试库用户>'
$env:IT_DB_PASSWORD = '<测试库密码>'
mvn verify -Pmysql-it
```

集成测试覆盖重复导入、不同内容冲突、并发导入与对账、四种差错分类、经办复核分权和审计。使用 MySQL 触发器验证三个失败点：

| 失败点 | 预期结果 |
| --- | --- |
| 导入第 501 笔时失败，第一组 500 笔已执行插入 | 第一组流水、导入回执和新批次一起回滚，相同文件可以重新导入 |
| 差错已生成，批次成功状态写入失败 | 差错全部回滚，批次显示 FAILED，再执行能生成完整差错 |
| 复核状态已更新，关闭审计写入失败 | 差错回到待复核，保留原有提交审计。重试后只新增一条关闭审计 |

测试库用户需拥有建表和触发器权限。
若本地测试 MySQL 开启二进制日志且普通用户建触发器时报 1419，可在专用测试实例由管理员执行 `SET GLOBAL log_bin_trust_function_creators = 1`，然后重跑集成测试。

浏览器验收使用单独的测试批次，运行后保留该批次以便核对。启动演示实例后，在另一个终端设置对应的经办和复核密码。需要 Node.js 与 npm。

```powershell
npm ci
npx playwright install chromium
$env:APP_URL = 'http://127.0.0.1:8080'
npm run test:browser
```

已安装 Chrome 时，也可以设置 `BROWSER_CHANNEL=chrome` 运行测试。脚本覆盖角色切换、重复导入、筛选导出、跨日期待办、退回重提、复核关闭与历史查询。
