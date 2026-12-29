# 智聘云图 · Linux 单机部署

本包供个人演示和受控试用。四端共用一个地址。默认模式的演示账号可进入管理端，请只使用虚构数据，并保持私有访问。服务器可按下方步骤独立配置 HTTPS 和账号。默认不开启在线大模型，Python 容器只在内部网络中运行。

## 服务器选择

| 用途 | vCPU | 内存 | SSD | 建议公网带宽 |
| --- | ---: | ---: | ---: | ---: |
| 七服务演示，优先导入已构建镜像 | 4 | 8 GB | 50 GB | 3–5 Mbps |
| 多人试用或经常从源码构建 | 8 | 16 GB | 80 GB | 5–10 Mbps |

这些数字是预估，未做并发容量测试。七个容器的内存上限合计 4352 MiB，另需给 Linux、Docker 与文件缓存留空间。镜像构建也会占用内存。无需 GPU。数据库保存简历附件，磁盘预算应计入附件增长和异机备份。

建议选择 x86_64 的 Ubuntu Server 24.04 LTS。安装 [Docker Engine 和 Compose 插件](https://docs.docker.com/engine/install/ubuntu/)，建议 Engine 28 以上及近期 Compose。运行下列命令确认当前用户可以访问 Docker。

```bash
docker version
docker compose version
uname -m
```

## 首次安装

将包上传至服务器并完整解压，进入能看到 compose.yaml 的目录。离线包包含 images.tar.gz 和校验文件。源码包需要服务器能访问 Docker Hub、Ubuntu 软件源、Maven Central、npm 和 PyPI。使用同一条启动命令，脚本会自动选择方式。

```bash
bash deploy/start.sh
docker compose ps
curl -fsS http://127.0.0.1:8090/ | head
```

启动脚本会首次生成 .env，包含随机数据库密码和内部服务令牌。请保密、备份，不要上传仓库。端口冲突时只修改 .env 中的 WEB_PORT，再执行 docker compose up -d --no-build --pull never --wait。已有数据库卷不会因修改 .env 自动改密码。保留同一项目名 zhipingv2 和同一份 .env。

## 服务器 HTTPS 与独立账号

本机 Windows 启动器和默认 Docker 演示方式不变。受控模式沿用同一个网关和 127.0.0.1 绑定，只接受 HTTPS。预先准备与访问主机名匹配的 PEM 证书链和对应的无口令私钥。发行包不含证书。测试环境使用临时签发的证书，不能直接用于真实域名。请使用单机 Linux、OpenSSL 和同一部署用户操作。

在新的离线包目录运行以下两条命令，将路径改成自己的文件。已有演示实例要先备份，停止原网关并保留数据卷及 .env，更新到配套版本后按原模式启动。示例使用完整模式，七服务版去掉 --full。首次转换会替换四个账号的密码、撤销旧会话并禁止该库切回演示模式。演示数据依然保留。

```bash
bash deploy/https.sh /path/to/fullchain.pem /path/to/privkey.pem
bash deploy/start.sh --https --full
```

- 证书与私钥不匹配、证书已过期或已有 .private 目录时，首次配置命令会拒绝执行。脚本把证书和私钥复制到 .private，网关只读挂载这两个文件。目录权限 700。私钥和账号文件均为 640，通过独立文件挂载提供给相应服务。请限制部署用户和 Docker 的访问权限，单独加密保管 .env 与 .private。
- 在服务器私有终端查看 .private/accounts。应聘者 candidate、两家企业 qinghe.hr 与 xinghe.hr、管理员 admin 各有一个独立随机密码。只把对应的一行安全交给本人。不要粘贴到聊天、日志或截图。三个用于展示投递的样本账号无法登录。账号停用状态和角色权限依然生效。
- 使用证书对应的主机名和 WEB_PORT 访问。通过 SSH 转发时，访问端的主机名也要与证书相符并信任签发机构。网关内部检查只确认容器回环地址上的 HTTPS 服务存活。对外验证必须检查证书链与主机名。建议演示和受控环境使用不同的主机名。HTTPS 响应启用了有效期一天的 HSTS。
- 在同一目录执行 `bash deploy/rotate.sh candidate` 可更换指定账号的密码。脚本会短暂重建主服务，成功后该账号需要重新登录，其他账号仍使用原密码。若重建失败，请检查主服务和 .private/accounts，再按原模式重新启动，确认成功后再向用户分发新密码。
- 证书到期前应更换 .private 中的证书和匹配的私钥，保持原文件权限和所属组，并执行 `docker compose up -d --no-deps --force-recreate --wait gateway` 重新挂载。受控模式将组合配置保存在 .env，运维时请避免外部 COMPOSE_FILE 覆盖它。恢复副本要先按恢复脚本最后的提示选定项目及端口。
- 受控备份标明了 HTTPS 模式，不含私钥或账户密码文件。在新目录先执行 `bash deploy/https.sh` 并提供目标证书链和私钥，再执行恢复脚本，目标账号使用新目录生成的密码。请勿将备份内容、运行目录或私钥放入发行包。

## 启用 Elasticsearch

在 Linux 上运行 `bash deploy/start.sh --search` 可启用职位索引。搜索容器只加入内部网络，端口不映射到宿主机。该模式增加 1152 MiB 容器内存上限，Windows 启动器继续使用数据库搜索。已有搜索镜像时直接复用，源码构建首次启用时还需能访问 Elastic 镜像仓库。

使用 `docker compose -f compose.yaml -f compose.search.yaml ps` 查看状态。搜索节点停机时仍可从业务库检索。岗位变更积压在 MySQL，节点恢复后自动继续。索引可从业务库重建，备份仍以 MySQL 为准。

### 离线中文向量检索

从源码构建 AI 镜像时需能访问 Hugging Face，构建脚本只下载指定版本的 BAAI/bge-small-zh-v1.5 权重与词表，校验 SHA-256 后打包。镜像内含模型说明和许可。导入预构建包后，服务运行不需要连接模型仓库。CPU 推理复用 AI 容器，保持 512 MiB 内存上限。

启动时会给既有职位索引补充字段并重建公开数据。重建期间可以从业务库搜索。职位变更后关键词先可用，向量稍后补齐。AI 容器暂不可用时，网页提示回退到关键词。恢复后后台会再次检查缺少向量的职位。新版索引只存公开岗位数据。若需回滚，先备份业务库并使用与旧版匹配的搜索数据卷，避免旧映射和新字段混用。

### 只读问答

网关通过 Java 主服务向内网 AI 容器请求工具规划和回答编排。沿用现有内部令牌与服务网络，无需新端口或额外数据库。默认容器只使用本地规则。求职者可从消息页打开助手并核对出处。停用 AI 容器期间仍可直接打开投递页和职位页。恢复后重新提问即可。不要在有真实数据的实例运行会创建虚构记录和暂停服务的验收脚本。

### 按简历推荐职位

沿用现有 Java、FastAPI、业务数据库和可选 Elasticsearch。升级时一起更新网页、主服务和 AI 镜像，不新增端口或数据库表。演示包默认离线，不需要模型密钥。只对已保存的本人在线简历开放。可通过「我的简历 → 按简历找职位」体验，点击引文查看原文所在行。

- Elasticsearch 可用时使用公开职位向量索引，索引异常时保留技能检索。本机未配置索引时，最多对 96 条筛选结果计算本地向量，超过后只按技能召回。
- AI 服务停机时，已生成的报告仍可核验引用。新报告缺少核对服务时无法生成，普通搜索与投递可继续。服务重启后点击「离线重算」。
- 验收脚本 `tests/recommendations-smoke.py --docker` 只在临时 Linux Actions 环境中使用，会创建临时数据、更新职位并短时停止 AI 服务。勿在业务环境执行。避免记录推荐请求、内部核对载荷和返回的简历内容。

### 私人模拟面试

沿用 AI 容器中的 LangGraph 与应用数据库，不增加容器或开放端口。更新时请先备份数据，并一起更新网页、Java 主服务和 AI 镜像。启动时自动创建 `interview_practice` 表。旧版浏览器内存中的练习无法迁移。答案和报告随数据库一起备份，备份文件需按简历同等方式限制访问。

登录求职账号，从「我的投递」展开一条记录进入练习。三题分别最多追问一次。暂时停止 AI 后可以重读进度，但无法新建练习或推进题目。恢复后重试原回答即可。面试仅运行本地规则，关闭外部链路追踪。GitHub Actions 在临时环境运行 `tests/interview-smoke.py --docker`，会创建虚构数据并短暂停止 AI，不能在业务实例上执行。

## 启用附件存储和异步解析

`bash deploy/start.sh --tasks` 启用 SeaweedFS 和 Kafka。需要同时启用职位搜索时使用 `bash deploy/start.sh --full`。两项服务均不映射宿主机端口，容器内存上限分别为 512 MiB 和 768 MiB。Kafka 使用单节点 KRaft。

MySQL 存储附件元数据、正式简历和解析任务。旧 BLOB 仍可读取，新附件存入 `zhipingv2_attachments-data`。请用本版部署脚本和配套 server 镜像一起备份数据库与附件。

指定运维命令的 `COMPOSE_FILE` 为 `compose.yaml:compose.tasks.yaml`。保留原十容器模式时使用 `compose.yaml:compose.search.yaml:compose.tasks.yaml`。Kafka 停机期间，已确认接收的任务仍在 MySQL 排队。恢复后补发，消费者按任务状态跳过重复消息。

启用 Kafka 时，站内通知与业务操作在同一事务写入 `notice_tasks`。消费者在一个事务内投递通知并删除任务，重复消息无法再次写入。职位变更仍由 `job_index_tasks` 保存，Kafka 触发批量刷新，另有 15 秒一次的定时补查。简历附件解析最多执行三次，结果保留 24 小时，正式简历版本改变后不能确认旧结果。消息中不携带附件、简历正文或通知内容。

首次选择模式后，后续维护请使用相同的 Compose 配置。关闭对象存储会使已迁移到对象存储的附件暂时无法读取。停用 Kafka 会暂停队列中尚未处理的通知及解析，重新启用后可继续处理。

## 用户、企业、职位、简历、统计、通知服务与 Nacos

完整模式共 18 个容器。在十容器模式基础上增加独立用户、企业、职位、简历、投递、招聘会和通知服务（各限 448 MiB）和单节点 Nacos（限 896 MiB）。Windows 和七服务模式仍由主服务处理身份、企业、职位、简历、投递、招聘会和通知。完整模式在维护终端执行以下命令。每次打开新终端时重新设置 COMPOSE_FILE。

```bash
export COMPOSE_FILE=compose.yaml:compose.search.yaml:compose.tasks.yaml:compose.discovery.yaml
bash deploy/start.sh --full
docker compose ps
```

完整模式下 MySQL 的连接上限为 60。单实例主服务连接池上限为 8，八个独立服务各为 4，合计最多 40。应用最少保留 10 个空闲连接。剩余容量用于健康检查、备份及维护。增加服务副本时需要重新计算总量。

通知服务可单独运行 `mvn -f notifications/pom.xml package` 构建。专用账号 zhiping_notice 仅能读取和删除待发任务、读取和插入通知、更新已读字段。主服务从登录会话取得账号编号，使用内部令牌访问通知接口。单条已读操作按账号过滤，全部已读与聊天消息仍在主服务的同一事务中修改。

通知服务通过 Nacos 3 的客户端 API 注册并续约。主服务每 3 秒获取健康实例，仅接受与专用网络别名匹配的地址。注册中心不可用时缓存最多保留 10 秒。独立服务无法访问时，历史通知与已读操作回退到同一 MySQL，新通知保留在任务表，恢复后按任务编号补发。登录后查询 /api/workspace，noticeSource 为 notifications-service 表示独立读取，为 database 表示数据库读取。

八个独立服务共用 discovery 目录下的注册代码。统计服务可在仓库根目录运行 `mvn -f analytics/pom.xml package` 单独构建。完整模式从 Nacos 获取 zhiping-analytics 的健康实例，七服务模式继续使用固定内网地址，Windows 轻量版直接在主服务计算。

管理端的 stats.source 和招聘端的 recruiterStats.source 分别表示统计来源。analytics-service 代表独立服务，database 代表主服务查询数据库。两个服务各自维护发现缓存。统计服务不可用时，通知仍能独立投递。恢复后主服务自动切回。统计账号仅获授权读取聚合所需的列，不能读取简历正文及面试地点。更新原有部署请按原模式重新执行启动脚本，补充统计账号的只读列权限。

用户、企业两个只读服务可在仓库根目录分别执行 `mvn -f users/pom.xml package` 和 `mvn -f companies/pom.xml package` 构建。启动脚本为每个服务配置独立的内部令牌和 MySQL 只读列权限。用户服务不读取密码，企业服务不读取认证意见。管理端企业审核明细由主服务校验权限后查询。

职位查询服务可用 `mvn -f jobs/pom.xml package` 构建。首次升级到此版时，保留原有 .env 和数据卷，运行 `bash deploy/start.sh --full` 补齐 JOBS_TOKEN 和 JOBS_PASSWORD 并创建只读账号 zhiping_jobs。服务仅在容器内网监听 8096。它可以读取职位展示字段与企业状态，不能读取审核意见、用人申请编号、简历或投递。

成功访问 `/api/jobs`、`/api/jobs/{id}`、`/api/jobs/search` 时，响应头 `X-Job-Source` 表示公开职位数据由谁查询。值为 `jobs-service` 时使用独立服务，为 `database` 时由主服务运行同一份查询。搜索响应体的 `source` 单独表示候选编号来自 Elasticsearch 还是数据库。职位服务停机不会关闭搜索引擎，搜索引擎停机也不会跳过职位可见性检查。

简历查询服务可在根目录执行 `mvn -f resumes/pom.xml package` 构建。保留旧 .env 和数据卷，执行 `bash deploy/start.sh --full` 自动补齐 RESUMES_TOKEN、RESUMES_PASSWORD 和只读账号 zhiping_resumes。8097 端口只在容器内网使用。数据库授权仅限 resumes、resume_files、applications、jobs 和 companies 中查询所需的列。简历查询服务不持有对象存储凭据，也无权读取附件字节和对象标识。

`GET /api/resume` 和 `GET /api/recruiter/applications` 的响应头 `X-Resume-Source` 表示简历或投递快照的来源。求职者工作台的 `resumeFilesSource` 表示附件清单来源。值为 `resumes-service` 时由独立服务查询，`database` 表示主服务直接查询。简历相关响应要求浏览器不缓存。服务中断、超时或返回归属不符时，主服务丢弃本次查询结果并按原登录范围重查。内部明确拒绝请求时返回 503，避免绕开拒绝。恢复后下一次服务发现会重新启用独立查询。

投递服务可在根目录执行 `mvn -f applications/pom.xml package` 构建。完整模式启动脚本补齐 `APPLICATIONS_TOKEN` 和 `APPLICATIONS_PASSWORD`。内网端口为 8098。数据库账号 `zhiping_applications` 只能查询指定列、写入投递及对应事件、待发通知、审计记录，更新权限仅限投递的状态和更新时间。账号不能读取投递快照正文、密码哈希或附件字节。

投递提交、本人投递列表、企业申请人列表和进度更新的响应头 `X-Application-Source` 为 `applications-service` 或 `database`。企业列表支持 `status` 和 `job_id` 联合筛选。投递服务停机时主服务在同一业务库处理请求，简历快照仍可独立查询。服务恢复并重新发现后自动切回。内部令牌不匹配时返回 503，业务拒绝按原状态码返回。重复提交不会覆盖之前的快照。安排面试仍走主服务的日历事务。

招聘会服务可在仓库根目录执行 `mvn -f fairs/pom.xml package` 构建。执行 `bash deploy/start.sh --full` 时保留原数据卷和 .env，启动脚本补齐 `FAIRS_TOKEN` 和 `FAIRS_PASSWORD`。主服务初始化 `fair_operations` 后，脚本为 `zhiping_fairs` 授予指定表和字段的权限。仅通过内网 `fairs-rpc:8099` 调用。该账号可维护参会企业关系，不能删除场次、报名或审计记录。

检查 `GET /api/workspace` 的 `fairSource` 以及 `POST /api/actions/fair` 和 `POST /api/actions/join` 的 `X-Fair-Source`。正常为 `fairs-service`，停机或超时后为 `database`。恢复后自动切回。内部鉴权失败不会触发数据库重试。可以用虚构场次验证停机期间发布和报名，恢复后人数及名单应保持一致。

检查招聘账号的 /api/workspace 返回值。identitySource 为 users-service 表示用户查询走独立服务，companySource 为 companies-service 表示公开企业目录走独立服务，database 表示直接查询业务库。服务停机时，主服务仍须逐次校验账号状态、会话版本、企业归属和企业状态。没有缓存授权结果。账号或企业停用后，恢复启用也需要重新登录。升级前的旧会话没有角色和企业标记，升级后首次访问需重新登录。

此单机演示仅在隔离的 registry 网络上开放 Nacos，未启用客户端 API 鉴权。不要发布 Nacos 或内部业务服务端口。多租户或不可信网络需要单独配置注册中心鉴权及加密通信。

## 从个人电脑访问

在自己电脑的终端运行下方命令，替换用户名和服务器地址。保持窗口打开，在浏览器访问 [本地转发入口](http://127.0.0.1:18090/)。如果改过 WEB_PORT，请把命令中最后一个端口也改掉。

```bash
ssh -N -L 127.0.0.1:18090:127.0.0.1:8090 用户名@服务器地址
```

云防火墙仅放行自己来源地址需要的 SSH 端口。无需向公网开放 8090、8080、8091 或 3306。网关采用 [Docker 的回环端口绑定](https://docs.docker.com/engine/network/port-publishing/)。多人试用可各自使用授权 SSH 访问或私有 VPN。公开上线前应先取消演示快捷登录、更换所有演示账号、设置独立权限、配置域名和 HTTPS、完善访问控制并演练备份恢复。

仅演示模式可在登录页选择应聘者 candidate、招聘人员 qinghe.hr 或 xinghe.hr、平台管理 admin。演示密码为 demo-zhire。受控模式下填写独立账号和密码。窄屏使用应聘 H5。

## 运行监控与请求追踪

在运行项目的目录中使用 Python 3.10 或更新版本。下列脚本使用标准库，按需读取近期日志，无需新增容器和端口。Linux 默认读取当前 Compose 项目，先切到相应项目和组合配置。恢复副本请使用恢复脚本打印的环境变量。报告应保存到私有目录，不要放进网站静态目录或上传到仓库。

```bash
python3 deploy/report.py --minutes 15 --output observability.html
python3 deploy/observe.py --minutes 5 --errors
python3 deploy/observe.py --minutes 5 --watch 15
python3 deploy/observe.py --minutes 5 --prometheus > observability.prom
```

在浏览器打开生成的 HTML，勾选「仅看错误请求」，展开一条请求可查看编号、调用顺序、耗时和状态码。首页按网关请求统计，各服务的入站、出站事件分列。同一请求可能有多条记录，不能把它们相加作为访问人数。报告优先显示异常，最多展示 50 个网关请求，每个请求最多展示 20 条记录。容器状态、重启次数、CPU 和内存是生成时的采样，历史故障需结合事件时间判断。

Windows 轻量版在解压目录执行以下命令。增强和七服务版把 `.local` 换为 `.local/plus/logs`。本地报告只统计请求日志，不采集 Docker 资源。

```powershell
python deploy/report.py --log-dir .local --minutes 15 --output observability.html
python deploy/observe.py --log-dir .local --errors
```

### 按请求编号排查

从网页错误提示或浏览器网络面板的响应头 `X-Request-Id` 复制完整编号，替换下面的示例。网关每次都生成新编号。独立业务服务、FastAPI 和简历解析任务沿用这个编号。Elasticsearch 在主服务侧记录调用结果。普通定时任务和批量通知没有与原始网页请求逐一关联。

```bash
python3 deploy/observe.py --minutes 15 --trace 01234567-89ab-4def-8123-456789abcdef
python3 deploy/observe.py --minutes 5 --json --check --max-5xx 0 --max-call-failures 0
```

若网关返回 503，依次检查同编号的 server 入站事件、出站目标和下游入站事件。出站 502 且原因 unavailable 表示调用未能正常完成，检查相应容器状态及网络。出站 504 表示超时。下游未收到请求时通常没有对应的入站记录。服务恢复后可使用新请求编号单独检查，原故障仍会保留在历史窗口内。

- `--check` 通过时退出码为 0。超过允许的 5xx 或出站 4xx、5xx 次数时返回 1。无样本、采集失败或日志窗口截断等无法判定的情况返回 2。阈值按事件数计算，已知超限优先返回 1。可接入定时任务，当前没有配置外部通知渠道。
- 请求速率按所选窗口总秒数计算。错误率包括 4xx 和 5xx。P95 按实际耗时排序后取第 95 百分位。默认慢请求为至少 1000 毫秒，可用 `--slow-ms` 调整。Prometheus 文本为窗口快照，使用 gauge 类型，耗时单位为秒，不会自行启动 Prometheus。
- 默认读取最近 5 分钟，HTML 默认 15 分钟。每个容器最多取末尾 5000 行，本地每文件读取最后 8 MiB，最多 64 个文件和 50000 条事件。窗口最多 24 小时，日志轮转、容器删除或采集截断会影响结果。工作台和职位接口也会接收内部健康检查，请求量包含这些探测。
- 新增的 `ZP_HTTP` 事件只记录时间、随机编号、服务、方向、方法、路由模板、状态码、耗时、目标和原因分类。排查时只提供编号及必要信息。原始应用日志、报告和备份仍应限制访问。不要复制会话、密钥或简历内容到工单。

## 运行和备份

- gateway 提供四端静态资源与 API 路由，仅映射 127.0.0.1:8090。
- server 通过内部网络访问 MySQL 8.4 和 ai。数据库保存在命名卷 zhipingv2_db-data。
- ai 使用本地规则解析、匹配、问答和模拟面试。无需外部密钥。
- redis 存储登录会话和限流计数。mongo 保存 24 小时内的解析草稿，只有 ai 可以访问。analytics 用只读列权限计算平台概览，服务不可用时由 server 计算。备份不包含 Redis 登录会话和 MongoDB 临时草稿。MySQL 中的异步任务及尚未过期的解析结果会随业务库备份。
- 七个容器均有健康检查及日志轮转。首次启动可能需要几分钟。

```bash
docker compose ps
docker compose logs --tail=80 gateway server ai
docker stats --no-stream
bash deploy/backup.sh
```

### 创建和保管备份

在部署目录执行上面的备份命令，保持 db、server 和已启用的 objects 运行。脚本从运行中的主服务识别模式，成功后输出一个 `backups/zhiping-*` 目录。目录内含部署模式、压缩的 MySQL 业务库、附件引用清单和 SHA-256 校验值。有外部附件时另含 `objects.zip`，只收录数据库已引用的文件。旧版内嵌附件保存在 SQL 中。原来单独导出的 SQL 不能直接交给新脚本恢复。

应用为每次上传生成新对象名，提交后不覆盖原件。脚本在 InnoDB 一致性导出前后比对引用清单，发现变动会中止，请在低峰重试。备份期间不要手动修改存储桶、清理对象或变更表结构。附件通过同版本 server 镜像中的独立命令逐个读取，不开放新端口。请使用 Linux 本地 Docker 和当前用户可读写的部署目录。未完成的临时目录不能用于恢复。

备份含账号密码哈希、简历及面试记录，默认未加密。请将整个目录加密后异机保存，另行保管校验清单和原环境的 .env。校验值能发现文件损坏，无法证明备份来源。只恢复可信备份。离线镜像包不含数据、凭据或备份。

### 恢复到新环境

在独立目录解压同版本 Linux 离线包，准备足够的磁盘空间并复制完整的备份目录。新目录没有 .env 时会生成新的内部凭据。使用未占用的端口和全新的项目名。以下示例假设复制过来的备份目录名为 snapshot。

```bash
bash deploy/restore.sh snapshot zprestore-drill01 18090
```

脚本先检查文件、校验值和目标资源。它仅接受以 `zprestore-` 开头的新项目，拒绝复用原来的卷。先启动空数据库和所需的对象存储，再导入 SQL、核对投递归属和附件清单、回写对象并逐个下载比对。通过后才按备份模式启动全部服务。搜索索引从业务库重建，待处理任务通过新 Kafka 继续执行。恢复失败时保留新项目便于排查，请先检查原因，再用新的项目名重试。不要对原项目执行带 `-v` 的停止命令。

访问 `http://127.0.0.1:18090` 重新登录，核对备份时的简历、申请进度和原件，再用另一家企业验证无法下载。用已审核职位检查检索恢复。后续管理该副本时，在独立终端执行脚本最后打印的 export 命令，再使用 `docker compose ps` 或 `docker compose down`。保留该目录的 .env 和项目名。切换真实入口和处理备份时间点之后的增量数据需要另行安排。

## 全量 HTTPS 版更新与回退

从账号配置版更新到请求监控版时，请先读[更新和回退操作手册](rollout.md)。在原服务目录执行新版更新工具，保留原 `.env`、`.private`、数据卷和 Compose 文件。独立的应用更新包只包含 11 个应用镜像，不能用于首次安装。

更新工具会先校验镜像包，再停止网关、备份数据库与附件，最后切换应用。停机期间请关闭外部流量。健康检查失败时尝试自动回退，验收发现问题可主动回退。若数据库变更不兼容，请按上一节用独立副本恢复并核对数据。

日常停止并保留数据可使用 `docker compose down`。已有镜像再次启动可运行 `docker compose up -d --no-build --pull never --wait`。不要用旧发行包的配置文件覆盖已固定版本的镜像引用。

## 自行构建离线包

在 Linux x86_64 上使用源码包运行 `bash deploy/start.sh`，验证页面后执行 `bash deploy/export.sh`。完整模式请先执行上方三条命令，再在同一终端运行 `bash deploy/export.sh`。release 目录包含镜像、启动、备份和恢复脚本及 Compose 配置。导出镜像不会带走数据卷和 .env。GitHub Actions 通过重建及故障测试后提供完整包。
