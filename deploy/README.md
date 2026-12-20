# 内网部署与恢复

部署面向一台受管节点。浏览器通过 Nginx 的 HTTPS 入口访问应用。应用和 MySQL 使用两个内部网络，宿主机只发布 HTTPS 端口。默认绑定回环地址。面向内网用户时，把 `HTTPS_BIND` 设为目标主机对应的内网地址，并使用与访问域名匹配的组织证书。每个应用实例持有自己的登录会话，部署配置采用一个应用实例。

## 从离线发布包部署

发布包面向 Linux amd64 容器环境，包含应用、MySQL、Nginx 镜像和对应的部署配置。账号、密码、私钥和数据库文件在目标环境单独准备。

对照配套的 `.sha256` 文件校验压缩包，再解压到独立目录。PowerShell 7 可用 `Get-FileHash -Algorithm SHA256`。以下命令从解压后的目录执行。

```powershell
docker image load --input images.tar
```

导入镜像后，按下文准备凭据和人员账号。生成账号哈希时，使用 `release.env` 中的应用版本。使用原有 Compose 项目名升级时，先完成备份再停止旧的入口和应用。Linux 节点先执行 `bash deploy/preflight.sh --env-file release.env`，通过后启动：

```powershell
docker compose --env-file release.env -p bank-reconciliation-release -f deploy/compose.yaml up -d --no-build --pull never --wait
```

备份或恢复命令可加 `-EnvFile release.env` 使用本包的配置。包内容、镜像与隔离环境的验收见 [离线交付验收](LOCAL_ACCEPTANCE.md)。

维护者在干净的 Git 工作树构建对应提交的应用镜像后可打包。脚本核对镜像的源码提交标签，输出压缩包与 SHA-256 校验文件到 `target/release`。可用 `-OutputDirectory` 指定其他本地目录。

```powershell
$revision = git rev-parse HEAD
$version = "local-rc-$(git rev-parse --short HEAD)"
docker build --platform linux/amd64 --label "org.opencontainers.image.revision=$revision" -t "bank-reconciliation:$version" .
./deploy/export-release.ps1 -Version $version
```

## 准备发布

以下命令从仓库根目录执行。Docker Compose 负责构建和启动。备份与恢复脚本使用 PowerShell 7。

1. 创建受限的 `deploy/secrets` 目录，或将 `RECON_SECRETS_DIR` 设为已有的受限目录。将 TLS 证书链和私钥分别保存为 `tls-cert.pem` 和 `tls-key.pem`。
2. 将独立随机密码分别写入 `mysql-root`、`mysql-app` 和 `mysql-migrator`。文件只包含密码。应用与迁移密码使用 32 至 64 个十六进制字符。宿主目录权限应限制给部署者，允许相应容器用户读取被挂载的文件。
3. 选择本次镜像标签。源码部署时构建镜像，离线部署时导入镜像。在取得实际账号的密码后，通过标准输入生成 BCrypt 哈希。可使用 `Read-Host -MaskInput` 交互输入，每位人员用独立账号。

```powershell
$env:RECON_IMAGE_TAG = '2026.12.11-1'
docker compose -p bank-reconciliation-release -f deploy/compose.yaml build app
Read-Host -MaskInput '输入人员密码' | docker run --rm -i "bank-reconciliation:$env:RECON_IMAGE_TAG" --hash-password
```

将账号写入 UTF-8 `accounts` 文件。每行包含小写账号、唯一角色和生成的 BCrypt 哈希，三列用空格分隔。角色为 `OPERATOR` 或 `REVIEWER`，各至少配置一个账号。账号进入业务审计，离岗账号停用后保留原有标识的归属。调整账号文件后重建应用容器，使会话失效并重新读取账号。密码哈希、TLS 私钥和数据库凭据均保存在已受控的本地目录中。

## 启动与观测

```powershell
docker compose -p bank-reconciliation-release -f deploy/compose.yaml up -d --no-build --wait
docker compose -p bank-reconciliation-release -f deploy/compose.yaml ps -a
docker compose -p bank-reconciliation-release -f deploy/compose.yaml logs --tail 100 db-accounts migrate db-permissions app proxy
```

MySQL 就绪后，`db-accounts` 通过本地套接字创建缺失的数据库账号。之后依次执行 Flyway 迁移、应用表级授权，再启动业务应用和 HTTPS 入口。已有账号保留其密码，升级时继续使用原数据库凭据。业务应用容器持有应用数据库凭据和工作台账号文件。应用账号对批次和差错表可查询、新增和更新，对导入回执、原始流水和审计表只可查询和追加。应用和 Flyway 均通过加密连接访问 MySQL。

从内网客户端访问部署域名下的 `/healthz`，确认客户端信任证书且收到 HTTP 200，再用经办和复核账号验收。数据库不可达时，就绪探针返回 503，应用容器的存活探针 `/actuator/health/liveness` 仍返回 200。

### 旧版本升级

先构建新的发布镜像，再备份现有数据库。停止 HTTPS 入口和应用后，启动新版配置，按顺序完成迁移、权限收紧和服务启动。此顺序会清除旧应用连接池中的会话，并保留原库和现有审计记录。

```powershell
docker compose -p bank-reconciliation-release -f deploy/compose.yaml stop proxy app
docker compose -p bank-reconciliation-release -f deploy/compose.yaml up -d --no-build --wait
```

## 备份与恢复

在发布迁移前保存一次备份。日常备份由部署主机的作业调度按所需恢复点周期执行。备份期间避免运行架构迁移。备份目录应属于受限路径，将备份和账号、证书凭据分别存放在可恢复的受控位置。

```powershell
New-Item -ItemType Directory -Force deploy/backups | Out-Null
./deploy/db.ps1 backup deploy/backups/reconciliation-before-release.sql
```

备份会生成 SQL 和同名的 `.sha256` 校验文件，已有文件会保留。复制或重命名备份时保留这对文件，校验文件名使用「SQL 文件名 + `.sha256`」。

用独立 Compose 项目名启动一个空恢复库。恢复期间保持应用、迁移任务及其他写入程序停止。脚本复制 SQL 到本地临时目录，校验该副本后再导入。因此临时目录需预留至少一个 SQL 文件大小的空间。

```powershell
docker compose -p bank-reconciliation-recovery -f deploy/compose.yaml up -d --wait db
./deploy/db.ps1 restore-empty deploy/backups/reconciliation-before-release.sql -Project bank-reconciliation-recovery
```

恢复接受本项目的 InnoDB 逻辑备份。脚本使用临时数据库和限定写入权限的临时账号执行导入，检查必需表和存储引擎后一次性移入空的目标库。同一实例一次只允许一个恢复进程，`recon_recovery_control` 记录本次恢复创建的临时对象。恢复所在的 MySQL 实例需容纳一份完整的恢复数据。 [MySQL 表重命名说明](https://dev.mysql.com/doc/refman/8.4/en/rename-table.html)

MySQL 或恢复进程被强制终止后，在恢复实例重新就绪且应用仍停止的情况下，可重跑 `restore-empty`。脚本会先清理上次登记的临时对象。也可以先单独执行 `restore-cleanup`。若终止发生在表已移入目标库之后，目标已有完整表，重新导入会被拒绝，此时应核对已恢复的数据。`restore-cleanup` 只清理登记的对象，升级前旧脚本留下的临时对象需要核对来源后单独处理。保留内部记录数据库以支持重试。

```powershell
./deploy/db.ps1 restore-cleanup -Project bank-reconciliation-recovery
```

对来源可信且确实没有校验文件的旧备份，PowerShell 可显式加 `-AllowUnverified`，Bash 可加 `--allow-unverified`。只要存在校验文件，恢复就要求其格式与校验值均正确。

恢复库含版本记录。以匹配的发布镜像和独立 HTTPS 端口启动恢复应用，核对批次、差错状态和审计，再切换入口。恢复演练使用临时项目和临时端口。回退应用变更时配套使用旧版部署配置、已保存的镜像和兼容数据库版本。涉及数据库不兼容时，从发布前快照恢复到独立卷，保留原卷供核对。

数据库备份使用 InnoDB 一致性逻辑快照，默认复制应用库及 Flyway 迁移记录。账号文件、数据库凭据与 TLS 证书通过部署机的凭据备份恢复。 [MySQL 备份命令说明](https://dev.mysql.com/doc/refman/8.4/en/mysqldump.html)

## Linux 预检、备份恢复与上线手册

面向 Linux 生产节点，仓库配套提供以下脚本与手册（与 PowerShell 脚本等价）：

- 上线前运行预检，检查密钥权限、账号格式、TLS 证书，以及每个服务以自身身份读取挂载凭据的结果：
  ```bash
  bash deploy/preflight.sh
  ```
- 一致性逻辑备份（附带 `.sha256` 校验文件）与空库恢复：
  ```bash
  bash deploy/db.sh backup deploy/backups/reconciliation-before-release.sql
  bash deploy/db.sh restore-empty deploy/backups/reconciliation-before-release.sql --project bank-reconciliation-recovery
  bash deploy/db.sh restore-cleanup --project bank-reconciliation-recovery
  ```
  Linux 备份目录需要使用支持硬链接的文件系统，以便发布文件时防止覆盖同名备份。
- 完整上线检查清单、监控告警基线与应急回滚步骤见 [上线检查清单](LAUNCH_CHECKLIST.md)。

部署验收脚本使用模拟凭据验证 Linux 上的挂载权限、空库启动和 HTTPS 探针，并在独立库验证校验失败、导入中断和备份改名后的恢复。大文件和强制终止演练见 [离线交付验收](LOCAL_ACCEPTANCE.md)。复测前先构建应用镜像并加载 MySQL 和 Nginx 镜像。

```bash
RECON_IMAGE_TAG=ci-production docker compose -f deploy/compose.yaml build app
docker compose -f deploy/compose.yaml pull db proxy
sudo bash scripts/test-production-deployment.sh
```
