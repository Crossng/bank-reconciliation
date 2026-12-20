# 生产上线检查清单与应急回滚手册

本文档面向受控内网 Linux 生产环境发布，涵盖上线前预检、发布验收、监控基线与回滚流程。

## 1. 上线前预检

1. 准备受限凭据目录并构建或导入发布镜像。默认目录为 `deploy/secrets`，也可通过 `RECON_SECRETS_DIR` 指定宿主绝对路径。目录权限设为 `700` 或 `750`。常规 Linux 环境可将 `accounts`、`mysql-app`、`mysql-migrator` 设为 `10001:10001` 和 `600`，将 `mysql-root` 与 TLS 私钥设为 `root:root` 和 `600`。
2. 以能读取目标凭据的部署管理员身份执行预检。脚本会使用各服务的发布镜像、容器身份和实际挂载路径验证可读性：
   ```bash
   bash deploy/preflight.sh
   ```
   使用离线发布包时加上 `--env-file release.env`。
3. 升级已有环境前，先执行一次逻辑一致性备份并核对 `.sha256` 校验文件（脚本默认生成 `600` 权限备份文件）：
   ```bash
   bash deploy/db.sh backup "deploy/backups/pre-release-$(date +%Y%m%d-%H%M%S).sql"
   ```
4. 核对包内清单的源码提交与验收记录。单元测试、ArchUnit、MySQL 集成测试和浏览器验收应与待发布提交对应。离线包的本地演练见 [离线交付验收](LOCAL_ACCEPTANCE.md)。

## 2. 发布与启动

1. 升级场景先停止入口和应用，防止旧连接池写入：
   ```bash
   docker compose -p bank-reconciliation-release -f deploy/compose.yaml stop proxy app
   ```
2. 按依赖顺序启动数据库、创建缺失的数据库账号、执行 Flyway 迁移和表级授权，再启动应用与 HTTPS 入口：
   ```bash
   docker compose -p bank-reconciliation-release -f deploy/compose.yaml up -d --no-build --wait
   ```
3. 检查容器状态与启动日志：
   ```bash
   docker compose -p bank-reconciliation-release -f deploy/compose.yaml ps -a
   docker compose -p bank-reconciliation-release -f deploy/compose.yaml logs --tail 100 db-accounts migrate db-permissions app proxy
   ```

## 3. 上线后冒烟验收

1. 从内网客户端验证 HTTPS 证书链与就绪探针返回 HTTP 200，且响应头包含 `X-Request-ID`、`Strict-Transport-Security`、`X-Content-Type-Options: nosniff`：
   ```bash
   curl -fsS -D - -o /dev/null https://<部署域名>/healthz
   ```
   （探针端点同时支持 `GET` 与 `HEAD`。）
2. 确认 `/actuator` 与 `/actuator/health/readiness` 经外部代理返回 404。
3. 使用真实经办员与复核员账号分别登录，检查：
   - 登录日志中出现 `event=LOGIN_SUCCESS` 且携带与 Nginx 一致的 `requestId`。
   - 经办员可导入、对账、查看多币种汇总敞口与批量提交；复核员可从待办角标进入筛选、批量复核或退回。

## 4. 监控与告警基线

- **存活与就绪**：持续探测 `https://<部署域名>/healthz`，连续 2 次非 200 触发告警。
- **日志关键字**：采集 `app` 结构化日志，重点监控 `level=ERROR`、`DATABASE_WRITE_FAILED`、`event=LOGIN_FAILURE`（短时高频失败触发暴力破解告警）。
- **备份任务**：通过宿主 `cron` 每日业务日终结案后执行 `deploy/db.sh backup`，定期在隔离项目名下演练 `restore-empty`。

## 5. 应急回滚

1. 若仅应用层异常且数据库迁移向后兼容：停止 `proxy` 与 `app`，切换 `RECON_IMAGE_TAG` 回上一稳定镜像标签并重新启动。
2. 若涉及数据结构回退：停止 `proxy` 与 `app`，使用独立项目名与恢复端口按 `deploy/db.sh restore-empty` 从发布前备份恢复并核对审计记录后切换流量，保留原卷供排障取证。
