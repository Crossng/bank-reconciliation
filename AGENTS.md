# 项目开发约定

- 业务模块按功能分包。模块内 `api` 处理 HTTP，`application` 编排用例、定义仓储接口并控制事务，`domain` 管业务模型和规则，`infrastructure` 实现 CSV 和持久化适配。
- 领域层只依赖 JDK 和领域类型。应用层依赖仓储接口。MyBatis Mapper 和 SQL 分别放在模块的 `infrastructure/persistence` 和 `src/main/resources/mapper/<模块>`。
- 批次和差错模块的 Java 实现各自独立。批次通过本模块的 SQL 生成差错行，并与批次结果一起提交。
- 使用 Java 17 兼容语法。金额使用 BigDecimal 和 MySQL DECIMAL，禁止用浮点数表示账务金额。
- 幂等键、唯一约束、状态转换和事务边界属于业务契约。改动时同时检查重试、并发和失败回滚。
- Flyway 已发布迁移只读。结构变更通过新增版本迁移完成。
- 新增持久化表时同步核对 `deploy/mysql/apply-runtime-grants.sh`。导入流水与审计表对应用账号只允许查询和追加。
- 本地演示通过环境变量注入凭据。内网部署使用挂载的凭据文件。样例和测试只用模拟账单。
- 对账、权限与审计的改动运行单元、架构和 MySQL 集成测试。接口契约有变更时更新 README 和演示脚本。
- 工作台使用 Spring Boot 静态资源。浏览器展示金额时使用 API 返回的十进制文本，避免浮点精度损失。界面变更运行浏览器验收。
