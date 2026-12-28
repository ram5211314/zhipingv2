# 智聘云图

面向求职者、企业招聘人员和平台管理员的本机招聘演示。前端为 Vue 3，访问入口为 Spring Cloud Gateway，业务由 Java 21 和 Spring Boot 处理。Python FastAPI 提供应聘者专用的简历核对、技能匹配、只读查询与模拟面试。

## 体验

| 入口 | 演示账号 | 可操作范围 |
| --- | --- | --- |
| 应聘 PC / H5 | candidate | 首页、职位、公司、消息、简历、投递、求职辅助 |
| 招聘 PC | qinghe.hr / xinghe.hr | 工作台、用人审批、发布与管理职位、候选人、会话、日程 |
| 平台管理 PC | admin | 数据概览、用户、企业、职位审核、招聘会、举报、组织权限、系统管理 |

登录页可选演示账号，示例密码为 `demo-zhire`。所有账号、企业、面试和简历均为演示数据。访问根地址进入应聘首页，点击左上品牌返回当前端的首页。使用独立浏览器或隐私窗口打开第二个账号，可同时验证授权范围。H5 与 PC 共用接口，缩小浏览器窗口即可切换应聘端布局。

## 在 Linux 上用 Docker 运行

请先安装 Docker Engine 和 Compose 插件。在项目根目录执行 `bash deploy/start.sh`。首次启动自动生成数据库密码，默认仅供本机或 SSH 转发访问。详见[服务器规格、离线安装、访问和备份](docs/docker.md)。

## Windows 三种运行方式

三种模式共用网页端口 8090，任选一种启动。数据目录相互独立，切换模式后不会自动搬迁数据库。使用虚构数据，退出时按 Ctrl+C，等待窗口提示停止。首次启动可能需要约一分钟。

| 双击入口 | 所需本机程序 | 功能 |
| --- | --- | --- |
| start.cmd | Java 21、Python 3.12 及依赖 | H2 轻量演示、进程内会话和统计 |
| start-plus.cmd | 再安装 redis-server.exe 和 mongod.exe | H2、Redis 会话及登录限流、MongoDB 解析草稿 |
| start-full.cmd | 再安装 MySQL Server 8.0 及客户端 | 七个服务，独立 MySQL 和只读统计服务 |

增强启动器使用 Redis 16379、MongoDB 27027。七服务版另用 MySQL 13336 和统计服务 8092。各程序只监听本机。原有 6379、27017、3306 实例不会被复用。增强版数据、凭据和日志在 .local/plus 下，请勿上传。若程序不在默认目录，请分别设置 ZHIPING_REDIS_EXE、ZHIPING_MONGOD_EXE、ZHIPING_MYSQLD_EXE 指向本机可执行文件。MySQL 的 mysql.exe 应与 mysqld.exe 位于同一目录。

启用 Redis 时，会话空闲 30 分钟过期，登录按账号每分钟限 20 次，权限与停用状态仍按业务库核对。启用 MongoDB 时，最新解析结果供本人在 24 小时内找回，手工修改需确认后保存，正式版本已更新时拒绝覆盖。统计服务只能读取计算图表涉及的列，超时或离线时主服务使用相同的 SQL 计算。

## 在 Windows 上从源码构建

需要 Java 21、Maven 3.9、Node.js 22.12 或更高版本，以及 Python 3.12。确保 `java -version` 与 `mvn -v` 均显示 Java 21。首次构建从仓库根目录运行以下命令。

```powershell
python -m pip install -r ai/requirements.txt
npm.cmd --prefix web ci
npm.cmd --prefix web run build
mvn -f server/pom.xml clean package
mvn -f analytics/pom.xml clean package
mvn -f gateway/pom.xml clean package
python start.py
```

启动器依次管理本机 Java 服务、网关和 Python 服务。打包版网页由网关提供，地址为 [127.0.0.1:8090](http://127.0.0.1:8090/)。启动时需 8080、8090、8091 端口空闲。关闭前按 Ctrl+C。再次启动可双击 `start.cmd`。源码运行数据位于 `server/.local`，日志位于根目录 `.local`。修改网页后先重建 web，再重新打包 gateway。

开发界面时，启动服务后可在另一终端运行 `npm.cmd --prefix web run dev` 打开 [开发预览](http://127.0.0.1:5173/)。前端请求默认发到网关。如仅需调试 Java，可在启动 Vite 前设置 `ZHIPING_DIRECT=1` 直连 8080。

## 智能搜索

应聘 PC 和 H5 的「找职位」支持输入「页面加载提速」这样的工作描述。智能搜索先列出命中关键词的职位，再标记「语义补充」的结果。切换到「关键词」可直接对照。纯英文技术名按完整关键词搜索，城市、区域、学历、经验、类别、招聘渠道和企业条件仍生效。

Windows 语义检索版和 Linux 新镜像已带离线模型。源码版可在安装 Python 依赖后运行一次 `python ai/prepare_model.py`，从 Hugging Face 下载约 96 MB 的固定版本权重和词表并校验。已有文件可用 `ZHIPING_BGE_DIR` 指向文件所在目录。服务启动和查询都不会下载模型或调用付费接口。找不到模型时保留关键词搜索。

未启用 Elasticsearch 时，筛选后最多对 96 个公开岗位在 CPU 上计算相似度，超过上限自动回到关键词。启用后通过 Elasticsearch 向量索引查找候选，后台异步补齐新增职位，可能短时只查到关键词。只在临时演示环境运行 `tests/semantic-smoke.py`，它会发布职位、停用并恢复演示企业，Linux 验收还会暂时停止 AI 服务。

## 离线匹配

求职者保存在线简历后，在公开职位详情页选择「查看简历匹配依据」。匹配在本地运行，展示简历版本、技能原文行号和明确的任选或同时满足条件。求职者修改简历后需重新打开匹配面板。企业已收到的投递快照保持原样。

Java 与 Python 共用 `ai/skill-aliases.json`。从仓库根目录构建时保留该文件。Python 返回技能状态和行号，Java 核对登录账号、当前版本、职位状态及行号，在已保存的简历中取回对应原文。否定、学习意向及矛盾描述列为待核实。未提及表示缺少文字依据。现阶段按明确用词和别名查找，不对没有出现的经历进行推断。

运行 `python tests/matching_service.py` 检查离线规则，运行 `python tests/matching_eval.py` 查看固定虚构样本的技能状态、引用和完整词检索对照。端到端脚本 `tests/matching-smoke.py` 在临时 Actions 环境中验证跨账号、版本和下架行为，会修改演示简历和职位。

## 回归测试

构建后在仓库根目录运行 `node tests/workflow.mjs`。脚本启动单独的 Java 进程，用随机端口和临时内存库检查简历版本、重复投递、企业隔离、面试冲突、附件授权、职位审核和禁用账号。退出时关闭测试服务，演示数据不受影响。

## 职位搜索

电脑端和 H5 共用关键词查询。多个词可用空格分隔，例如 `frontend React`。推荐排序优先展示职位名称命中的岗位，可继续按城市、学历和招聘类型筛选。

Windows 默认直接查业务库。Linux 可运行 `bash deploy/start.sh --search`，启用单节点 Elasticsearch。审核、编辑、关闭和企业状态变更会在同一数据库事务中记录同步任务。索引只用于找候选职位，返回结果前会从业务库复核当前状态。搜索节点无法响应时，接口切回业务库。

## 附件与异步解析

Windows 默认保留数据库附件和同步解析。Linux 可以运行 `bash deploy/start.sh --tasks` 启用 SeaweedFS 的 S3 接口和 Kafka，或者用 `--full` 同时启用职位索引。上传后的对象只可通过授权接口读取。简历解析任务由 MySQL 保存，Kafka 消息只包含任务编号。求职者确认草稿时仍需校验正式简历版本。

## 数据与权限

默认使用 H2 文件库，启动时补齐演示数据。也可以单独创建空的 MySQL 8 库，使用只对该库有建表和读写权限的账号，配置环境变量 `SPRING_PROFILES_ACTIVE=mysql`、`ZHIPING_MYSQL_URL`、`ZHIPING_MYSQL_USER`、`ZHIPING_MYSQL_PASSWORD`。连接地址示例为 `jdbc:mysql://127.0.0.1:3306/zhiping?characterEncoding=UTF-8&connectionTimeZone=Asia/Shanghai`。两种配置各用独立数据库。

用户手动确认后写入简历版本与投递快照。HR 通过企业归属查询，跨企业访问被拒绝。审批、审核、进度、消息、面试、举报与管理操作由后端校验。系统设置中的公告、默认城市、平台名称和联系邮箱可公开读取，运营备注只对有系统权限的人员开放。

## 求职辅助

默认离线运行。附件支持带文字的 PDF、DOCX 和 UTF-8 文本，PDF 最多读取前 12 页。解析结果需本人核对保存。匹配依据来自简历原句，按技能词、否定和明确的任选条件核对。问答读取当前账号的投递与公开岗位。模拟面试提供三轮练习与回答反馈。

技能匹配始终离线。其他功能的真实模型建议为可选项。只在服务端设置 `DEEPSEEK_API_KEY` 并显式启用 `ZHIPING_DEEPSEEK=1` 后，Python 才会向 DeepSeek 官方接口发送限长的虚构演示材料。模型为 `deepseek-flash`，高峰时段按北京时间工作日 09:00–12:00、14:00–18:00 保守跳过，最多请求一次。试用前核对[官方费率与时段](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)。付费请求不属于默认验收。

## 架构范围

已实现四端网页、网关、Java 业务服务、独立统计服务、Python 服务、Redis、MongoDB 和 MySQL。轻量模式保留 H2。附件保存在业务库，通知和消息使用数据库与页面轮询。地图按演示区域筛选，企业认证采用虚构资料。运营统计依据演示库实际记录。

启用 Kafka 后，投递双方的站内通知由后台投递。同时启用搜索时，Kafka 会触发职位索引更新，数据库定期补查遗漏任务。

完整模式下，用户查询、企业查询、职位查询、简历查询、投递、招聘会、统计和通知服务分别注册到 Nacos。招聘会服务处理场次发布、开场、结束、报名和受权限保护的名单查询。投递服务处理简历提交、进度更新和双方列表查询，重复投递返回原编号。面试排期仍由主服务统一处理。简历服务按登录身份读取本人在线简历和附件清单，招聘方只读本企业收到的投递快照。附件下载由主服务核对归属。职位服务按当前企业和职位状态返回公开列表、详情及搜索匹配项，不读取用人申请编号和审核意见。统计服务负责平台数据概览和招聘工作台四项指标。企业范围由登录账号决定。主服务校验密码并管理会话，企业或账号停用时撤销相关会话。单个服务不可用时，主服务回查业务库，待发通知保留在 MySQL。旧版本升级后需重新登录。详见[部署与故障行为](docs/docker.md)。

[交付设计与目标架构](docs/decisions-delivery.md) 描述 32 个页面、六条数据流程、语义检索与服务边界。
