# changE

一个健身记录 + 知识库问答的 **多用户 Web 应用**：浏览器打开即用，记录训练 / 饮食 / 身体数据，
上传自己的文档（体检报告、训练笔记、截图）做检索增强，再让智能体用自然语言帮你记、帮你查。

- **记录**：训练（组 / 组类型 / 主观状态）、饮食、身体数据
- **分析**：可点选的人体图（2D + 3D，按肌群与子部位上色）、进步曲线
- **知识库**：分片直传 MinIO → Tika/OCR 解析 → 混合分块 → DashScope 向量化 → ES 检索
  （BM25 + kNN + 原生 RRF；老版本 ES 自动回退到应用侧 RRF）
- **智能体**：接 OpenAI 兼容的大模型，用自然语言记录、拍照识别饮食；P5 起为 **WebSocket 流式**
  多会话对话（会话侧栏 / 逐字输出 / 停止 / 参考来源 / 工具状态），并能调 `search_knowledge`
  检索你的知识库；模型由管理员在「设置」里统一配置（普通用户只读）；非流式 `/api/agent/chat` 保留作降级
- **账号**：邮箱验证码注册 / 登录 / 双 token（access 内存 + refresh httpOnly cookie）/ 重置密码；
  每条数据按 `user_id` 隔离
- **数据**：每次写入记 `change_log`（`origin=agent` 的改动可追溯；面向用户的「撤销上一步」已在 P8 移除）

> 2026-12-11 起 `main` 是 Web 版。桌面端（Tauri 2 + 本地 SQLite）已归档到 `desktop` 分支，
> 不再在 `main` 上分发安装包。

---

## 当前进度

| 阶段 | 内容 | 状态 |
|---|---|---|
| P0 | 桌面端归档、前端改浏览器直连、Docker Compose 骨架 | 完成 |
| P1 | 认证：注册 / 登录 / 双 token / 刷新 / 重置 | 完成 |
| P1.5 | 多用户隔离（14 张表里的 8 张加 `user_id`，读路径逐条过滤） | 完成 |
| P3 | 文件上传：分片预签名直传 + MinIO 合并 + Tika/OCR 解析 + 混合分块 | 完成 |
| P4 | RAG 检索：DashScope embedding + ES 双路 + RRF + 调试接口 + `/kb` 页面 | 完成 |
| P5 | 智能体 + WebSocket 流式 + `search_knowledge` 工具 + 管理员统一模型配置 | 完成（2026-12-17；真机 E2E 见 [`docs/2026-12-17-P5交接与真机验证.md`](docs/2026-12-17-P5交接与真机验证.md)） |
| P6 | 部署收尾：MySQL profile + MySQL 版迁移、真机验证、备份、部署文档 | 完成（2026-12-21；报告见 [`docs/2026-12-21-P6完成报告.md`](docs/2026-12-21-P6完成报告.md)） |
| P7 | 前端视觉改版（液态玻璃侧栏 / 渐进展示）+ 独立登录页 + 智能体增改工具（21 个） | 完成（2026-12-22；报告见 [docs/2026-12-22-P7前端改版与智能体工具.md](docs/2026-12-22-P7前端改版与智能体工具.md)） |
| P8 | 五项反馈修复（滚动归零 / 动作可点看做法 / 选区对比 / 删撤销上一步）+ 联网搜索按钮+web_search 工具 + 文件对话（png/jpg/pdf/docx/txt…） | 完成（2026-12-22；报告见 [docs/2026-12-22-P8-问题修复与联网搜索文件对话.md](docs/2026-12-22-P8-问题修复与联网搜索文件对话.md)） |
| P9 | 上线前完善（对标 Hevy / Strong / MyFitnessPal 等）：每日营养目标 + 今日/饮食进度、训练页组间休息计时器 + 本次训练摘要、进步曲线个人纪录（PR）、健康检查加固、移动端横向溢出修复 | 完成（2026-12-25；报告见 [docs/2026-12-25-P9-上线前完善与对标参考.md](docs/2026-12-25-P9-上线前完善与对标参考.md)） |

**P6 已完成的事**（2026-12-21，全部在本地真机 MySQL 8.4 + ES 8.10.4+IK + MinIO + Redis 上验证）：

1. **MySQL 运行时**：`application-mysql.yml`（`SPRING_PROFILES_ACTIVE=mysql`）换上 MySQL 方言、
   Hikari 连接池、Flyway `db/migration-mysql`（V1–V17，与 SQLite 版语义逐条对齐）；compose 的 `app`
   已设 profile 并显式打开 `CHANGE_REDIS_ENABLED=true`（默认 false 是桌面端形态，不设的话生产 Redis 不会生效）。
2. **真机抓出并修掉的方言差异**（SQLite 测试测不到，详见报告）：`last_insert_rowid()` × 5 →
   JDBC `RETURN_GENERATED_KEYS`；`pragma_table_info` → JDBC 元数据；`exercise.instructions` /
   `instructions_zh` 长文本 → `@JdbcTypeCode(LONGVARCHAR)` + `TEXT`；派生表缺别名；
   `java.sql.Date` 被当 String 强转（`last-performance` / `progress` / `body-map`）；`BIT(1)` 读成 Boolean、
   `DATETIME` 读成空格分隔字符串（统一经 `SqlReads` 归一成 ISO）；MySQL 下「立即备份」改用 `deploy/backup.sh`。
3. **自动化**：`MySqlProfileIT`（`*IT` 类，默认不收集；`CHANGE_MYSQL_TEST=1` 才启用）；
   全量 SQLite 回归 **637 通过 / 0 失败 / 1 skip**；前端 474 通过 + `vue-tsc` 0 错。
4. **备份**：`deploy/backup.sh` 的 mysqldump 真机演练过——导出 540 KB、恢复到临时库后
   exercise 876 / app_user 9 / change_log 3636 / kb_document 2 行全部对上。

**上线前仍需人工确认的**（属于服务器侧，不在仓库里）：
1. 服务器装 ES 8.15 + IK 分词插件；`.env` 里填 `MINIO_PUBLIC_ENDPOINT`。
2. `/ws/agent` 的 token 在查询串里，`deploy/nginx.conf` 已对 `/ws/` 关闭 access_log 并保留 Upgrade；
   自写 Nginx 要照做。
3. 监控：没有接告警平台，至少加一个 `/actuator/health` 的定时探测（见部署文档第 7 节）。

---

## 技术栈

| 层 | 选型 |
|---|---|
| 前端 | Vue 3 + TypeScript + Vite + Pinia + Vue Router（暖米色 `#f4f2ed` + 铜色 `#b5893f`） |
| 后端 | Spring Boot 3.5（Java 21）+ Spring Data JPA + Spring Security + Flyway |
| 认证 | 手写 JWT（jjwt）+ Redis refresh rotation + 邮箱验证码 |
| 知识库 | MinIO（分片直传 / `composeObject`）+ Tika/POI 解析 + 视觉模型 OCR + DashScope embedding |
| 检索 | Elasticsearch 8.15：`dense_vector` kNN + BM25 + 原生 RRF retriever（低版本自动回退） |
| 智能体 | 手写 tool-call 循环（OpenAI 兼容协议），不引 Spring AI / LangChain4j |
| 部署 | 单台 2 核 4 GB ECS + Docker Compose + Nginx（HTTPS） |

**为什么 Agent / RAG 不引框架**：智能体工具会直接写库且要求可撤销，框架的记忆/工具抽象不认识
`change_log`；检索的权限过滤（`user_id = 我 OR visibility = PUBLIC`）也要和查询在同一步完成。
代价是 tool-call 循环、RRF 回退、ES 请求体都得自己写——换来的是每一层行为都能被测试钉住。

**为什么 embedding 模型不能随便换**：`text-embedding-v3` 是 1024 维；换模型意味着维度变化、全部文档重洗
（ES mapping 与 `embedding_model` 字段就是为将来迁移留的）。

---

## 本地开发

需要 **JDK 21+**、Maven 3.9+、Node 20+、pnpm。后端测试用 SQLite（不需要起数据库）。

```powershell
# 后端：跑测试（全量约 2 分钟）
powershell -File scripts/mvn-locked.ps1 clean test

# 后端：只编译打包
cd backend
mvn -B -q -DskipTests package

# 前端
cd frontend
$env:Path = 'E:\npm-global;' + $env:Path    # 本机 pnpm 的安装位置
pnpm install
pnpm test
pnpm dev                                    # 只起 Vite（/api 代理需自己配，或构建 dist 走 Nginx）
```

多 agent 并行开发时用 `scripts/mvn-locked.ps1` 代替直接 `mvn`：后端测试共用 `backend/target/data/*.db`，
两个 Maven 同时跑会互相踩。脚本用 `.mvn-lock` 目录做互斥（已在 `.gitignore`）。

### 本地联调（MySQL / Redis / ES / MinIO）

`docker-compose.dev.yml` 起一套**端口偏移过的**开发栈（避开同机 PaiSmart 的 3306/6379/9200/9092/9000）：

| 组件 | 本栈端口 |
|---|---|
| MySQL | 3308 |
| Redis | 6380 |
| Elasticsearch | 9201（8.10.4 + 从 PaiSmart 复制的 IK 插件） |
| MinIO | 9100 / 控制台 9101 |
| Kafka | 9094（默认不启也没关系，文档处理走 `@Async`） |

起停命令、内存注意事项与**用 MySQL profile 连 dev 栈**的方式见
[`docs/本地开发环境.md`](docs/本地开发环境.md)。知识库需要填 `DASHSCOPE_API_KEY`（embedding + OCR）；
不填时检索会降级为纯 BM25、图片文档会标 `FAILED` 并说明原因。

> dev ES 是 8.10.4（`retriever` 是 8.14 才引入的）：第一次检索会收到 400，日志打一条 WARN 后
> **粘性回退**到 BM25 + kNN + 应用侧 RRF；生产 8.15 走原生 RRF。

### 测试

```
后端   637 条               powershell -File scripts/mvn-locked.ps1 clean test
       （Redis 在跑：0 失败 / 1 跳过；Redis 不在：8 条 JwtServiceTest + 1 条原有跳过）
       MySQL 真机专项（`*IT`，默认不收集；需本地 MySQL 8）：CHANGE_MYSQL_TEST=1 mvn -o test -Dtest=MySqlProfileIT
前端   474 通过             cd frontend; pnpm test
       类型检查             cd frontend; pnpm exec vue-tsc --noEmit
       构建                 cd frontend; pnpm build
```

知识库 + 智能体相关覆盖：分块/解析/OCR/embedding/ES 请求形状/原生 RRF 与回退/上传全链路
（假外部服务）/双用户隔离/删除与失败重试/前端分片直传与轮询；P5 的 SSE 流式解析（工具调用分片累积、
取消、错误）、`search_knowledge` 工具与用户隔离、流式对话编排（事件顺序/停止/失败部分落库/工具轮耗尽）、
WebSocket 握手鉴权与停止/并发（真 Tomcat 端口）、会话 CRUD 与越权、管理员配置分权；前端 WS 流式渲染、
会话侧栏、停止与历史「已停止」、安全 Markdown 渲染（含 XSS 用例）、参考来源、降级（含新对话先建会话）、
设置页分权等。

**真机联调**（P3/P4/P5 都已在本地 dev 栈跑通）：起停步骤、WSL 空闲自动关机的 keepalive 技巧、
P5 的 REST/WS 契约与真机验证记录见 [`docs/2026-12-17-P5交接与真机验证.md`](docs/2026-12-17-P5交接与真机验证.md)。
`frontend/vite.config.ts` 已配好本地代理：`/api`、`/ws`（WebSocket，`ws: true`）→ 8080，
`/change-kb` → 9100 且 `changeOrigin: false`（分片直传要保留 Host 才能过 MinIO 预签名）。

---

## 目录

```
backend/    Spring Boot：领域服务、Flyway 迁移、知识库流水线、智能体工具
frontend/   Vue 3 应用（Vite）
deploy/     Dockerfile、nginx.conf、备份脚本
docs/       需求分析、接口文档、部署手册、交接报告
scripts/    构建/发布/部署脚本、mvn-locked.ps1
```

---

## 部署

目标是一台阿里云 2 核 4 GB ECS + 一套 `docker-compose.yml`（Nginx / app / MySQL / Redis / ES / MinIO；
Kafka 收进 `--profile mq` 默认不启）。步骤、内存核算、Swap、HTTPS、备份与故障对照表见
[`docs/部署到阿里云.md`](docs/部署到阿里云.md)。

MySQL 运行时已就绪：`SPRING_PROFILES_ACTIVE=mysql` + `db/migration-mysql`（V1–V17），
compose 已配好；本地真机验证记录与上线前仍要人工做的事见
[`docs/2026-12-21-P6完成报告.md`](docs/2026-12-21-P6完成报告.md)。
桌面安装包与自动更新属于 `desktop` 分支，相关内容已从本 README 移除。

---

## 数据与许可

**代码是 [MIT](LICENSE)**：随便用、改、再分发，保留版权声明即可。

但**不是整个仓库一个许可** —— 下面这些第三方数据与模型各有各的：

| 资产 | 来源 | 许可 |
|---|---|---|
| 动作库（876 个动作、英文做法） | [free-exercise-db](https://github.com/yuhonas/free-exercise-db) | Unlicense |
| 动作中文做法（871 条） | 本项目机器翻译，**未经人工审校** | 同本项目 |
| 3D 肌肉模型 | [Z-Anatomy](https://github.com/Z-Anatomy/Models-of-human-anatomy) | **CC BY-SA 4.0** |
| 3D 皮肤 | [BodyParts3D](https://dbarchive.biosciencedbc.jp/en/bodyparts3d/) | **CC BY 4.0** |
| 2D 人体图 SVG | 见 `docs/` 里的署名记录 | 见该记录 |

**3D 资产是 CC BY-SA 4.0**：模型本体（以及我们对它的修改）继续按 CC BY-SA 分发，应用代码不受影响。
署名见应用内的「关于与致谢」页。决策过程记录在
[`docs/2026-10-21-3D模型来源与许可.md`](docs/2026-10-21-3D模型来源与许可.md)。

---

## 它不做什么

- 不做训练建议。界面上的「本周容量参考区间」只是**提醒的比较基准**，不是医学建议，也不是处方。
- 不做多租户组织架构（团队 / 空间 / 层级权限）：只有「一个人一个账号 + 公共内容」。
- 不做社交 / 排行榜 / 付费会员。
- 不做知识库协作编辑：个人库只有本人能读写；公共库由管理员维护。
- 不做医疗级的隐私承诺：管理员**看不到**别人的私有库，但部署者仍拥有服务器与数据库。
