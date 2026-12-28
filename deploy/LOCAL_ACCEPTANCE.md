# 离线交付验收

以下步骤只在隔离节点执行。测试脚本自行生成模拟数据、测试凭据和随机 Compose 项目名。放行最终部署前，按 [上线检查清单](LAUNCH_CHECKLIST.md) 验收目标环境。

## 1. 校验压缩包与镜像

将压缩包与同名的 `.sha256` 文件放在同一目录。把示例中的 <版本> 替换为交付版本，再执行：

```bash
archive="bank-reconciliation-<版本>-linux-amd64.tar.gz"
sha256sum -c "$archive.sha256"
mkdir recon-package-check
tar -xzf "$archive" -C recon-package-check
cd recon-package-check
sha256sum -c files.sha256
cat manifest.json
docker image load --input images.tar
```

将 `manifest.json` 中的 `sourceCommit` 与交付报告核对。根据 `manifest.json` 中的标签检查镜像 ID，应用镜像同时检查源码提交标签。

```bash
set -a
. ./release.env
set +a
docker image inspect --format '{{ .Id }} {{ .Architecture }}' \
    "bank-reconciliation:$RECON_IMAGE_TAG" "$MYSQL_IMAGE" "$NGINX_IMAGE"
docker image inspect --format '{{ index .Config.Labels "org.opencontainers.image.revision" }}' \
    "bank-reconciliation:$RECON_IMAGE_TAG"
```

包内校验覆盖部署文件、验收脚本和镜像存档。密码、证书私钥和数据库内容由部署环境单独提供。

## 2. 执行离线演练

环境需要 Linux amd64、Docker 与 Compose、Bash、OpenSSL、GNU Coreutils 和 curl。使用 Docker 的本地镜像。测试不拉取镜像。HTTPS 探针只绑定到本机回环地址，选用空闲端口。

```bash
sudo --preserve-env=RECON_IMAGE_TAG,MYSQL_IMAGE,NGINX_IMAGE \
    env HTTPS_PORT=18460 bash scripts/test-production-deployment.sh
sudo --preserve-env=RECON_IMAGE_TAG,MYSQL_IMAGE,NGINX_IMAGE \
    bash scripts/test-restore-stress.sh
```

- 部署演练检查凭据权限、HTTPS、空库启动，以及校验值错误、SQL 中途失败、目标非空和应用仍在运行时的拒绝行为。通过后会核对恢复出的模拟批次、金额、差错审计与外键，并启动恢复库上的应用。
- 大文件演练默认生成 200000 行模拟审计记录。可通过 `RECON_STRESS_ROWS` 改为 100000 至 240000。每个 MySQL 容器限制为 2 CPU 和 1 GiB 内存，源库在恢复演练前销毁。为镜像和测试文件准备独立磁盘空间，建议至少留 4 GiB 可用空间。测试会强杀自己创建的 MySQL 容器和恢复进程，验证互斥、显式清理、自动重试与恢复后的行数和内容汇总。测试退出时会清理本次 Compose 项目和临时文件。
- 两个脚本都应以退出码 0 结束。故意触发的 MySQL 错误和拒绝信息是测试的一部分。以最后的通过输出和退出状态判断结果。

本地离线演练覆盖本包提交。远端 CI 只代表它实际运行过的提交。
