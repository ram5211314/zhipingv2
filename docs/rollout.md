# Linux 全量 HTTPS 版更新与回退

仅面向在同一目录运行的智聘云图全量 HTTPS 部署。已知起点为账号配置版 `0ff7807`，目标为加入请求监控的版本。本次数据库变更新增 `parse_request_traces` 表，旧版仍可读写业务数据。其他版本须先在独立副本演练双向兼容性。工具不会判断任意 SQL 迁移能否回退。删除列、修改字段含义、切换凭据、变更中间件或 Compose 配置时不要使用此流程。

## 维护前

1. 安排停机窗口，暂停外部流量和写入，确认没有并行部署或改密。使用原部署用户和 Docker 上下文。保留原版离线包、原目录、数据库卷和所有本机镜像，暂停镜像清理。独立保存原 `.env`、`.private` 与可恢复的备份，限制访问。自动备份覆盖 MySQL 和附件，不包含 Redis、MongoDB、Kafka 或密钥。
2. 从同一提交的 Linux rollout 成功运行下载 `zhipingv2-https-app-update`，核对 GitHub 记录的压缩包 SHA-256，再解压到原安装目录之外的私人目录。只使用可信来源的脚本和镜像。它包含 11 个应用，不包含数据库等 7 个基础服务，首次安装请使用完整发行包。
3. 进入原安装目录，确认 `docker compose ps` 中 18 个服务正常。恢复副本沿用恢复时的项目名、端口和组合配置。普通安装请使用新的终端，让 Compose 从原 `.env` 读取配置。检查磁盘可容纳新旧镜像和备份。需要 Linux、Python 3.10 以上、Docker Compose v2 和原版备份脚本。

## 切换

从运行日志中 **Prepare the application-only offline update** 步骤复制 `UPDATE MANIFEST SHA256` 后的 64 位摘要。不要使用故障注入步骤的摘要。假设解压目录为 `/srv/zhiping-update`，在原服务目录执行以下命令。

```bash
UPDATE=/srv/zhiping-update
read -r -p '输入已核对的更新清单 SHA-256 ' DIGEST
python3 "$UPDATE/rollout.py" apply "$UPDATE" "$DIGEST"
```

工具核对清单、镜像包、Compose 布局和当前实例，给应用镜像按实际 ID 加标签。停止网关后生成并验证备份，更新原目录 `compose.yaml` 和 `compose.discovery.yaml` 的应用镜像引用。只重建应用，保持数据卷、端口、证书和账号配置。先等主服务与下游应用健康，再启动网关并通过 HTTPS 检查工作台。期间旧服务可能继续处理异步任务。请保持外部入口关闭直到人工验收完毕。

- 退出码 0 表示操作成功。检查域名和证书信任、独立账号、原会话、本人简历、附件、跨企业权限、职位搜索和 Kafka 任务。确认通过后再放开流量。日常重启在原目录使用 `docker compose up -d --no-build --pull never`，不要覆盖原配置文件或清理按 ID 固定的镜像。
- 退出码 1 表示目标切换失败且已自动恢复原应用。核对 `AUTO-ROLLBACK verified` 和业务状态。保存故障日志，暂缓重试。
- 退出码 2 表示操作被拒或状态未能确认。核对控制台提示、`docker compose ps -a` 和私有日志。若存在 `.rollout/pending.json`，保持停机，确认旧版仍兼容当前数据且没有其他维护进程，再执行恢复命令。不要删除状态文件。

## 主动回退与中断恢复

已升级成功但业务验收失败时，用下列命令回到上一次切换前的应用版本。它会再次备份并校验当前镜像，不覆盖升级后的业务写入。只保留最近一次成功切换记录。

```bash
python3 /srv/zhiping-update/rollout.py rollback
```

只有中断留下 `.rollout/pending.json` 时，才用下列命令恢复切换前的应用。工具会核对原项目目录、Compose 布局及 7 个基础容器的 ID 和就绪状态。若基础容器已经重新创建，请先核对项目、挂载卷及备份，避免向错误的实例写入。恢复成功后重新进行业务检查。

```bash
python3 /srv/zhiping-update/rollout.py recover
```

数据库损坏或存在不兼容变更时，停止写入并按部署说明在新项目、新卷和独立端口恢复备份，核对备份之后的增量写入，再决定流量切换。不要对现有卷执行清空或直接覆盖。
