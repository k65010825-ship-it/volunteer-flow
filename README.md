<div align="center">

<h1>VolunteerFlow</h1>

<p><strong>面向多组织的志愿活动报名、候补递补与通知协同平台</strong></p>

<p>支持岗位级独立招募规则、限时递补名额预留、组织级自定义 RBAC 与高并发一致性保障</p>

<p>
  <img src="https://img.shields.io/badge/Java-17-ED8B00?style=flat-square&logo=openjdk&logoColor=white" alt="Java 17" />
  <img src="https://img.shields.io/badge/Spring_Boot-3.5-6DB33F?style=flat-square&logo=springboot&logoColor=white" alt="Spring Boot 3.5" />
  <img src="https://img.shields.io/badge/Vue-3.5-4FC08D?style=flat-square&logo=vuedotjs&logoColor=white" alt="Vue 3.5" />
  <img src="https://img.shields.io/badge/TypeScript-5.9-3178C6?style=flat-square&logo=typescript&logoColor=white" alt="TypeScript 5.9" />
  <img src="https://img.shields.io/badge/MySQL-8-4479A1?style=flat-square&logo=mysql&logoColor=white" alt="MySQL 8" />
  <img src="https://img.shields.io/badge/Redis-Cache_%26_RateLimit-DC382D?style=flat-square&logo=redis&logoColor=white" alt="Redis Cache and Rate Limit" />
  <img src="https://img.shields.io/badge/Kafka-Outbox-231F20?style=flat-square&logo=apachekafka&logoColor=white" alt="Kafka Outbox" />
  <img src="https://img.shields.io/badge/Docker_Compose-Ready-2496ED?style=flat-square&logo=docker&logoColor=white" alt="Docker Compose Ready" />
</p>

<p>
  <a href="#项目简介">项目简介</a> ·
  <a href="#核心特性">核心特性</a> ·
  <a href="#核心业务流程与状态机">业务流程</a> ·
  <a href="#核心工程设计">工程设计</a> ·
  <a href="#真实环境压测亮点">压测实测</a> ·
  <a href="#系统架构与技术栈">系统架构</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#文档导航">文档导航</a>
</p>

</div>

<p align="center">
  <img src="docs/design/stage-1-mobile-concept.png" alt="VolunteerFlow 移动端概念预览" width="640" />
  <br />
  <sub>移动端活动发现与岗位报名界面概念预览</sub>
</p>

---

## 项目简介

在高校及社团的多组织志愿服务中，活动信息与候补名单往往分散在群聊和表格里；一旦正式成员临时退出，负责人不得不私聊逐个联系替补，递补顺序、时限与结果均缺乏透明度。

**VolunteerFlow** 以**组织**为权限边界、以**岗位**为一级招募单元，提供完整的报名、审核、候补与限时递补协同闭环：

- **先到先得岗位（`FIRST_COME`）**：有空位即录取，满员自动进入有序候补队列，名额释放后按序发放限时递补邀请。
- **人工审核岗位（`REVIEW`）**：提交后先进入待审核状态，由管理员审核录取、拒绝或纳入无序候选池，按需择优发起递补。
- **名额预留与状态同步**：递补邀请有效期间临时保留名额防止重复分配，接受后才转为正式成员；拒绝或超时自动释放名额并继续流转；结果通过站内通知实时同步，活动到期后自动终态归档。

## 核心特性

### 成员端

- **账号与多端会话**：支持用户名和密码注册、登录与多设备独立会话。可在「我的资料」中修改姓名与联系方式（用户名、学号和平台身份只读）；后端仅从登录主体识别用户，不接受客户端指定用户 ID 或角色。
- **安全改密与即时下线**：修改密码需验证当前密码，新密码长度 12–72 字符且 UTF-8 编码不超过 72 字节；成功后撤销该用户全部刷新会话并递增凭据版本，旧 JWT 立即失效，所有设备需重新登录（更新资料不影响凭据版本）；注册、登录与改密的 BCrypt 运算均在数据库事务与行锁外执行，避免高并发耗尽连接池。
- **组织接入与活动浏览**：凭邀请码幂等加入组织，在移动端或桌面端浏览已发布活动与岗位详情。
- **两层报名表**：一次填报活动公共问题与岗位专属问题。
- **实时状态与限时递补**：查看审核、录取、候补名次和邀请倒计时；支持接受/拒绝限时递补邀请、主动取消报名与查阅站内通知。

### 管理端

- **组织与自定义 RBAC**：创建/停用组织，签发/停用邀请码（原文仅在创建响应中展示一次，数据库仅存 SHA-256 摘要），管理成员单角色分配与组织级自定义角色权限组合。
- **活动草稿箱与全生命周期**：从服务端分页加载草稿（不再依赖浏览器 `localStorage`），仅本组织持有 `activity:create` 权限的成员可读写；发布前可编辑岗位人数、报名方式、服务时间与集合地点（支持清空可选字段），或执行逻辑删除（`DELETED` 状态，不物理删除岗位及历史问题，原岗位名仍受唯一约束保护）。支持活动发布、变更、提前结束、取消与到期自动归档。
- **岗位级招募与名额流转**：单活动配置多个岗位及独立招募规则；审核申请、管理无序候选池、查看先到先得有序候补队列，并处理限时递补与名额流转。
- **审计与可观测**：提供组织级只读操作审计日志分页检索与安全变更摘要，记录关键授权变更及活动/岗位操作。

### 当前非目标（Scope Boundaries）

以下能力不在当前版本范围内：

- 支付、收费和退款。
- 现场签到与考勤功能（已通过 `V12__remove_checkin_feature.sql` 彻底移除）。
- 自动信用分、封禁或缺席处罚。
- 微服务拆分。
- 聊天室与 AI 功能（聊天室、未读摘要、活动变更识别和资料问答计划在核心版本稳定后独立设计）。

## 核心业务流程与状态机

```mermaid
flowchart TD
    A["登录并加入组织"] --> B["活动和岗位发布"]
    B --> C["选择岗位并提交答案"]
    C --> D{"报名方式"}
    D -->|"先到先得且有空位"| E["CONFIRMED 正式录取"]
    D -->|"先到先得且满员"| F["WAITLISTED 有序候补"]
    D -->|"人工审核"| G["PENDING_REVIEW 待审核"]
    G --> H{"审核结果"}
    H --> E
    H --> I["WAITLISTED 人工候选池"]
    H --> J["REJECTED 拒绝"]
    E --> K["取消后释放名额"]
    K --> L["PENDING 限时递补邀请"]
    F --> L
    I -->|"管理员选择"| L
    L -->|"接受"| E
    L -->|"拒绝或超时"| M["释放保留名额并继续处理"]
    E --> N["活动结束与状态归档"]
```

每个活动可配置多个志愿岗位，各岗位独立维护人数、报名模式、问题与候补规则。例如：

```text
新生开学典礼
├─ 礼仪岗：10 人，人工审核
├─ 疏导岗：20 人，先到先得
└─ 讲解岗：8 人，人工审核
```

> [!NOTE]
> **单活动单岗位约束**：同一成员在同一活动中只能报名一个岗位。如需换岗，必须先取消原报名，再重新报名新岗位；新岗位不继承原来的候补顺序。

## 核心工程设计

### 1. 岗位级招募模型

岗位是活动中的一级业务实体，每个岗位独立维护：

- 招募人数与报名模式（`FIRST_COME` 先到先得 / `REVIEW` 人工审核）。
- 岗位说明、服务时间与集合地点。
- 岗位专属报名问题。
- 有序候补队列或无序候选池。
- 递补邀请确认时限。

### 2. 候补队列与名额预留

- 先到先得岗位按不可修改的候补序号自动递补。
- 人工审核岗位使用无固定顺序的候选池，由管理员挑选递补成员；邀请被拒绝或过期后，向组织内持有 `registration:promote` 权限的有效管理员发送待处理通知。
- 递补邀请默认有效 2 小时，可配置范围为 30 分钟至 12 小时。
- 处于 `PENDING` 状态的待确认邀请会暂时占用岗位名额，防止同一名额被重复分配。
- 拒绝或超时后释放保留名额，先到先得岗位自动推进至下一位候补成员。

### 3. 组织级单角色自定义 RBAC

- 平台预置稳定的权限编码，每个组织可自行配置角色和权限组合。
- 每名成员在同一个组织内仅拥有一个角色。
- 创建组织时自动初始化「组织负责人」「活动管理员」和「普通成员」三个基础角色。
- 负责人角色始终拥有全部组织权限，且组织必须至少保留一名有效负责人；组织停用后拦截后续组织级授权与邀请码新加入。
- 所有关键授权变更均沿组织锁串行化并写入审计日志。

### 4. 并发正确性与分层解耦

- **MySQL 8 为唯一事实来源**：通过事务、活动 `FOR SHARE` 共享锁 + 岗位行锁、唯一约束与状态条件更新，确保零超卖、不重复报名、邀请不可重复接受或过期后接受，以及客户端重试幂等。结合 `RegistrationSubmissionExecutor` 将 Redis 表单加载与不可变问题校验移出 `@Transactional` 事务外，并对报名答案执行 `insertBatch` 批量写入，大幅缩短持锁临界区。
- **Redis 承担缓存与限流辅助**：用于活动详情与表单缓存（Singleflight + 3s 超时降级防击穿，空值占位防穿透）以及 Redis+Lua 两级令牌桶限流（含注册接口限流与登录 IP 超限短路防连坐），不作为最终数据正确性的唯一保证；Redis 未启动不影响基础服务启动。
- **Kafka + Transactional Outbox 异步解耦**：Kafka 不进入报名主事务，仅在业务事务内写入 `outbox_event` 表，由后台任务异步按 `messageKey` 分波保序投递，配合幂等消费与补偿任务保障通知链路解耦。

### 5. 账号安全、时区约定与草稿发布边界

- 采用 JWT 访问令牌（响应体返回）+ `HttpOnly` 刷新令牌轮换机制，按 `family_id` 维护令牌家族：每次刷新保留旧记录 `replaced_at` 并签发同家族新令牌；若检测到已替换的旧令牌被重放，则在独立提交语义下立即撤销整条令牌家族后再返回 `401`。注册、登录、刷新接口均受限流保护，且 BCrypt 均在短数据库事务外完成。
- **全链路 UTC 时间约定**：MySQL（`connectionTimeZone=UTC` + `UTC_TIMESTAMP(6)`）、后端 `Clock.systemUTC()` 与 REST API 统一使用 UTC；前端在展示与 `<input type="datetime-local">` 编辑边界自动与浏览器本地时区双向换算（审计日志筛选项除外，界面已显式标注 UTC）。
- **多实例任务与可观测性隔离**：递补邀请过期扫描（`PromotionExpiryJob`）与 Outbox 认领/清理均采用短事务 `READ_COMMITTED` + `FOR UPDATE SKIP LOCKED` 租约抢占；容器部署下可通过 `MANAGEMENT_SERVER_PORT=8081` 拆分内网管理端口供 Prometheus 免 JWT 抓取，外网 Nginx 仅放行 `/actuator/health*`（其余 `/actuator` 返回 `404`）。
- 活动发布时，前端要求至少有一个有效岗位且活动、岗位、问题的未保存编辑均已处理完毕；后端按「先锁活动、再锁岗位」顺序复核草稿状态，已发布活动禁止调用草稿岗位修改接口。

## 真实环境压测亮点

压测在隔离的真实 **MySQL 8**（`volunteer_flow_bench_*`）、**Redis**（`DB 3` / `DB 4`）与临时单节点 KRaft **Kafka 3.9.1**（`192.168.40.144:19092`，3 分区/Topic，测完即删）环境中完成，压测前后原库 `volunteer_flow` 快照零改动（26 张表 / 约 275 行 / 112 个用户），对比基线 `9f5fd85` 与优化后版本：

| 测试场景 | 关键指标 | 优化前 (`9f5fd85`) | 优化后 | 提升 / 效果 |
|---|---|---:|---:|---|
| **多岗位并发报名**<br />（4 岗×20 名额×5 题，200 并发） | 总耗时 / 吞吐 / P95 | `13,888 ms` / `14.42 TPS` / `13,227 ms` | **`5,069 ms`** / **`39.45 TPS`** / **`4,886 ms`** | 耗时 **`-63.5%`**、吞吐 **`2.74×`**、`Com_insert` **`-44.4%`**，0 超卖且候补连续 |
| **单热门岗位强竞争**<br />（1 岗×20 名额，100 并发） | 总耗时 / 吞吐 | `8,219 ms` / `12.19 TPS` | **`4,942 ms`** / **`20.30 TPS`** | 耗时 **`-39.9%`**、吞吐 **`1.67×`**，0 超卖且候补 1..80 严格连续 |
| **热点冷缓存击穿**<br />（100 并发读未缓存活动） | 总耗时 / 吞吐 / 回源 | `456 ms` / `219.80 TPS` / 全回源 | **`236 ms`** / **`424.78 TPS`** / **`1 次`** | 耗时 **`-48.3%`**、吞吐 **`1.93×`**，活动回源 **`-99%`**（Prometheus 实测） |
| **非法 ID 缓存穿透**<br />（200 次不存在 ID，并发 20） | 总耗时 / P50 / 回源 | `409 ms` / `38.62 ms` / `200 次` | **`284 ms`** / **`18.91 ms`** / **`1 次`** | 耗时 **`-30.5%`**、P50 **`-51.0%`**，非法 ID 回源 **`-99.5%`** |
| **两级令牌桶限流与安全加固**<br />（Redis+Lua / RBAC） | 跨窗口突发 / 键污染 / 鉴权 | 放行 `10` / 键 `6→7` / 普通用户 `/metrics` `200` | 放行 **`6`** / 键 **`5→5`** / 普通用户 **`403`** | 突发 **`-40%`**；注册 15 连发放行 `5` 拒 `10×429`；登录 IP 短路防连坐；Actuator 收敛至 `PLATFORM_ADMIN` |
| **Outbox 批处理与 UTC 对齐**<br />（真实 MySQL 8 SQL） | 500 条写入 / 100 条回写 | `1,079 ms` / `267 ms` | **`331 ms`** / **`105 ms`** | `insertBatch` **`3.26×`**、`CASE WHEN` **`2.54×`**（中位数 `2.88×`）；统一 `connectionTimeZone=UTC` 与 `UTC_TIMESTAMP(6)` |
| **Kafka 多活动报名全链路**<br />（K1：4 活动×50 人，200 并发） | HTTP / Relay Span / E2E Span | `9,811 ms` / `12.42/s` / `16,636 ms` | **`6,078 ms`** / **`29.48/s`** / **`9,485 ms`** | HTTP **`-38.0%`**、Relay **`2.37×`**、`Com_update` **`-61.0%`**；修复压测发现的 Outbox InnoDB 死锁（`READ_COMMITTED` + `FORCE INDEX (PRIMARY)`）后 **0×5xx** |
| **Kafka 突发积压排空**<br />（K2：10 活动变更，500 条/10 Key） | Relay Wall / Span 吞吐 / `Com_update` | `24,311 ms` / `28.39/s` / `515.67` | **`7,696 ms`** / **`81.78/s`** / **`20`** | Relay **`3.16×`**（Span **`2.88×`**）、Actuator 实测 5 批×100 条 **`92.4/s`**、`Com_update` **`-96.1%`**、100% 单分区保序 |
| **Kafka 单 Key 扇出与保序**<br />（K3：单活动 200 人变更） | HTTP 写入 / Relay Span / `Com_update` | `1,073 ms` / `29.62/s` / `203` | **`304 ms`** / **`44.34/s`** / **`5`** | HTTP **`3.53×`**、Relay **`1.50×`**、`Com_update` **`-97.5%`**；单 Key 单分区且 offset 严格递增 |
| **Kafka 幂等 / DLT / 断连恢复**<br />（K4–K6：重放 / 畸形 / 停机） | 去重 / 死信隔离 / 零重启恢复 | — | **`+50` 去重** / **`+1` 入 DLT** / **`6.69s` 恢复** | 停机期间 `readiness=200 UP`、10/10 报名 `201`、`event-pipeline=503 DOWN`；重启后自动 `PUBLISHED` + `consumed=10` + `notification=10`、`totalLag=0` |

> [!NOTE]
> **压测边界说明**：两轮压测分别在隔离的真实 MySQL 8 + Redis 与临时单节点 KRaft `apache/kafka:3.9.1` 容器中完成，**验证了真实端到端 Kafka 吞吐、分波保序、重复幂等、畸形入 `.DLT` 与 `docker stop/start` 故障恢复**，并在 K1 首次压测中抓出并修复了 `OutboxClaimService` 的真实 InnoDB 死锁（`876/876` 单测与全量 K1–K6 复测通过）。但单节点 KRaft 容器不等同生产多 Broker HA 集群，`deploy/stage5/` 针对原恢复库的正式维护窗口验收仍为独立门禁；此外 JWT 鉴权与组织成员关系刻意直查 MySQL 以保证改密/撤权即时生效。完整数据、死锁复盘与复现脚本见[真实 MySQL + Redis 对比压测报告](docs/reports/2026-12-28-real-mysql-redis-benchmark.md)和[真实 Kafka 端到端压测与容错验证报告](docs/reports/2026-12-30-real-kafka-e2e-benchmark.md)。

## 系统架构与技术栈

```mermaid
flowchart TB
    Browser["浏览器（桌面 / 移动）"]

    subgraph Edge["入口与静态资源层"]
        Vite["Vite 开发服务器（/api 代理）"]
        Nginx["Nginx（静态资源 + /api 反代）"]
    end

    subgraph App["后端模块化单体"]
        API["Spring Boot 3.5 / Java 17"]
    end

    subgraph Data["数据存储与异步层"]
        DB[("MySQL 8（事实来源）")]
        Redis[("Redis（缓存 / 两级令牌桶）")]
        Kafka[("Kafka（Outbox 异步事件）")]
    end

    Browser --> Vite
    Browser --> Nginx
    Vite -->|"开发环境 /api"| API
    Nginx -->|"部署环境 /api"| API
    API --> DB
    API -.->|"活动详情与表单缓存 / 限流"| Redis
    API -.->|"Transactional Outbox 投递"| Kafka
```

| 层级 | 技术选型 |
|---|---|
| 后端 | Java 17、Spring Boot 3.5、Spring Security 6、OAuth2 Resource Server |
| 数据访问 | MyBatis-Plus 3.5、自定义 Mapper SQL、Flyway（`V1`–`V13`） |
| 前端 | Vue 3.5、TypeScript 5.9、Vite 7.3、Vue Router 5、Pinia 4、Axios |
| 数据库 | MySQL 8 |
| 工程增强 | Redis（缓存 / Lua 两级令牌桶）、Kafka、Transactional Outbox |
| 部署 | Docker Compose、Nginx |
| 测试与压测 | JUnit 5、Testcontainers、Vitest、Playwright、k6、Node.js 原生对比压测脚本 |
| 监控与可观测 | Actuator、Micrometer、Prometheus、Grafana |

后端按业务领域划分为清晰的模块化单体结构：

```text
backend/src/main/java/com/volunteerflow/
├─ auth/            # 注册、登录、JWT/刷新令牌轮换、资料与改密
├─ organization/    # 组织管理、邀请码与成员关系
├─ rbac/            # 权限目录、组织级单角色与自定义角色
├─ activity/        # 活动草稿/发布/变更/归档、岗位与两层问题
├─ registration/    # 报名抢占、审核、有序候补/候选池、限时递补
├─ notification/    # 站内通知、Outbox 消费与已读管理
├─ audit/           # 组织操作审计日志与安全快照投影
└─ infrastructure/  # 安全配置、Redis 缓存与限流、Kafka/Outbox、Web 异常
```

常规 CRUD、分页和条件查询使用 MyBatis-Plus；报名抢占、容量统计、候补递补以及 `SELECT ... FOR SHARE` / `SELECT ... FOR UPDATE` 使用明确的自定义 SQL。Flyway 是数据库结构变更的唯一入口。

## 快速开始

### 环境要求

| 组件 | 版本要求 | 说明 |
|---|---|---|
| JDK | 17 | 后端编译与运行 |
| Node.js | ≥ 22.13.0 | 前端构建与 Playwright E2E wrapper 要求 |
| MySQL | 8.x | 必需，应用唯一事实来源 |
| Redis | 6+ / 7+ | 可选（未启动不阻塞应用启动，依赖健康组会报告 `DOWN`） |
| Docker & Compose | Compose v2 | 仅容器部署及可选 `stage5-integration` 集成测试需要 |

### 本地开发

1. **准备数据库与配置**

   创建 MySQL 数据库 `volunteer_flow`。参考 [backend/.env.example](backend/.env.example) 在运行环境中设置变量，或创建已被 Git 忽略的 `backend/config/application-local.yml`。必填关键项包括 `DB_USERNAME`、`DB_PASSWORD`、至少 32 字节标准 Base64 编码的 `JWT_SECRET`，以及启用限流时至少 32 字节的 `RATE_LIMIT_KEY_SECRET`。

   如需在空库首次初始化平台管理员，需同时设置全部 5 个 `BOOTSTRAP_ADMIN_*` 变量（全部留空会跳过，仅填部分会拒绝启动）。

2. **启动后端**

   在 IntelliJ IDEA 中打开 `backend/pom.xml` 运行 `com.volunteerflow.VolunteerFlowApplication`，或在终端执行（默认端口 `8080`，启动时 Flyway 自动执行迁移）：

   ```powershell
   cd backend
   .\mvnw.cmd spring-boot:run
   ```

3. **启动前端**

   ```powershell
   cd frontend
   npm install
   npm run dev
   ```

   打开 `http://localhost:5173`，Vite 开发服务器会自动将 `/api` 与 `/actuator` 代理到后端（可通过环境变量 `VOLUNTEERFLOW_API_TARGET` 覆盖目标地址）。

4. **检查健康状态**

   - 就绪探针：`http://localhost:8080/actuator/health/readiness`
   - 依赖状态：`http://localhost:8080/actuator/health/dependencies`

更多后端 IDEA 启动说明与认证细节见 [backend/README.md](backend/README.md)。

### Docker Compose 演示部署

复制配置模板并确认该文件被 Git 忽略，然后填写外部可达的 MySQL / Redis 地址、真实端口、标准 Base64 JWT 密钥及明确的 Flyway 策略：

```powershell
Copy-Item deploy/.env.example deploy/.env
git check-ignore deploy/.env

# 静默校验配置（不会打印渲染后的敏感环境变量）
.\deploy\run-stage3-stack.ps1 -Action Config -ComposeEnvFile "deploy/.env"

# 构建并启动 backend 与 frontend-nginx（默认对外端口 APP_PORT=8088）
.\deploy\run-stage3-stack.ps1 -Action Up -ComposeEnvFile "deploy/.env"
.\deploy\run-stage3-stack.ps1 -Action Ps -ComposeEnvFile "deploy/.env"
```

> [!WARNING]
> **部署安全与迁移边界**
> - `deploy/` 仅管理 `backend` 与 `frontend-nginx` 两个服务，**不会创建或管理 MySQL**。
> - `deploy/.env.example` 中的 `SPRING_FLYWAY_ENABLED=false` 仅适用于已核对结构与 `flyway_schema_history` 的恢复库，**全新数据库不能直接沿用该值**。
> - 所有 Compose 操作请统一通过 `deploy/run-stage3-stack.ps1` 执行，以隔离调用者进程中的同名环境变量；不要执行会回显明文凭据的 `docker compose config`。
> - E2E wrapper 当前要求 Windows PowerShell、Java 17、Node.js 22.13.0 或更高版本、npm 和 Chromium，并保证 Compose 与 Maven fixture 使用同一份环境文件。完整部署、停止与回滚步骤见[阶段 3 演示部署操作手册](docs/operations/stage-3-demo-deployment.md)。

### 回归测试与校验

```powershell
# 后端单元测试与构建（默认无 Docker 依赖）
cd backend
.\mvnw.cmd clean verify

# 可选：Kafka / Outbox Testcontainers 集成测试（需要 Docker 环境）
.\mvnw.cmd -Pstage5-integration verify
```

```powershell
# 前端单元测试、类型检查与生产构建
cd frontend
npm test
npm run typecheck
npm run build
```

## 核心 API 概览

- 业务接口统一前缀 `/api/v1`，成功响应使用 `ApiResponse`，业务与参数错误遵循 `ProblemDetail`（附带 `code` 与 `requestId`）。
- 请求追踪通过 `X-Request-Id` 透传或生成，关联响应头与后端日志。
- 除匿名接口（注册、登录、刷新）外默认要求 `Authorization: Bearer <access-token>`；刷新令牌仅通过 `HttpOnly` Cookie 轮换。
- Nginx 对外仅暴露 `/api` 与 `/actuator/health`（反代至内网管理端口 `8081`），其余 `/actuator/*` 入口返回 `404`；应用主端口 `8080` 上的 `metrics` / `prometheus` 仍仅限 `PLATFORM_ADMIN` 访问，内网管理端口 `8081` 仅供集群内健康探针与 Prometheus 免 JWT 抓取。

<details>
<summary>展开查看主要 REST API 清单</summary>

| 业务域 | 方法与路径 | 说明 |
|---|---|---|
| **认证与账号** | `POST /api/v1/auth/register` / `/login` / `/refresh` / `/logout` | 注册、登录、刷新令牌轮换与登出 |
| | `GET /api/v1/auth/me` | 获取当前登录用户信息 |
| | `PUT /api/v1/auth/me` | 更新当前用户姓名与联系方式 |
| | `POST /api/v1/auth/password` | 修改密码并撤销旧会话（返回 `204` 并清除刷新 Cookie） |
| **组织与邀请码** | `POST /api/v1/organizations`、`GET /api/v1/organizations`、`GET /api/v1/organizations/{id}` | 创建与查询组织 |
| | `POST /api/v1/organizations/{id}/deactivation` | 停用组织 |
| | `POST /api/v1/organizations/{id}/invitations`、`POST .../invitations/{inviteId}/deactivation` | 创建与停用邀请码 |
| | `POST /api/v1/organization-memberships` | 凭邀请码幂等加入组织 |
| **成员与自定义 RBAC** | `GET /api/v1/organizations/{id}/members`、`PATCH .../members/{memberId}/role` | 分页查询成员与单角色分配 |
| | `GET /api/v1/organizations/{id}/permissions`、`GET .../access` | 查询权限目录与当前访问权限 |
| | `GET/POST /api/v1/organizations/{id}/roles`、`PUT/DELETE .../roles/{roleId}` | 组织自定义角色生命周期管理 |
| | `GET/PUT /api/v1/organizations/{id}/roles/{roleId}/permissions`、`POST .../deactivation` | 角色权限配置与停用 |
| **活动、草稿与岗位** | `POST /api/v1/organizations/{orgId}/activities`、`GET .../activities` | 创建活动草稿、分页浏览已发布活动 |
| | `GET /api/v1/organizations/{orgId}/activity-drafts?page=1&size=20` | 组织草稿分页（按更新时间与 ID 倒序） |
| | `GET /api/v1/activities/{id}/draft` | 专用草稿详情读取 |
| | `PUT /api/v1/activities/{id}`、`POST .../positions`、`PUT/DELETE /api/v1/positions/{positionId}/draft` | 草稿编辑、新增岗位与逻辑删除岗位 |
| | `POST /api/v1/activities/{id}/publication` / `/cancellation` / `/changes` / `/completion` | 活动发布、取消、变更与提前结束 |
| | `POST /api/v1/positions/{positionId}/publication` / `/changes` | 岗位发布与变更 |
| | `GET /api/v1/activities/{id}`、`GET .../management` | 成员端活动详情与管理端视图 |
| **两层表单问题** | `GET/POST /api/v1/activities/{activityId}/questions`、`PUT/DELETE .../{questionId}` | 活动公共问题配置 |
| | `GET/POST /api/v1/positions/{positionId}/questions`、`PUT/DELETE .../{questionId}` | 岗位专属问题配置 |
| | `GET /api/v1/activities/{activityId}/registration-form` | 获取完整报名表单 |
| **报名、候补与递补** | `POST /api/v1/activities/{activityId}/registrations` | 提交岗位报名与两层答案 |
| | `GET /api/v1/users/me/registrations`、`GET /api/v1/registrations/{registrationId}` | 查询我的报名与单条详情 |
| | `POST /api/v1/registrations/{registrationId}/cancellation` | 成员主动取消报名 |
| | `GET /api/v1/positions/{positionId}/registrations` | 管理端查看岗位报名、候补队列或候选池 |
| | `POST /api/v1/registrations/{registrationId}/review-decisions` | 人工审核决定（录取 / 候选池 / 拒绝） |
| | `POST /api/v1/registrations/{registrationId}/promotion-offers` | 管理员向候选池成员发起限时递补邀请 |
| | `POST /api/v1/promotion-offers/{offerId}/responses` | 成员接受或拒绝限时递补邀请 |
| **通知与审计** | `GET /api/v1/users/me/notifications`、`GET .../unread-count` | 站内通知列表与未读计数 |
| | `POST /api/v1/notifications/{id}/read`、`POST /api/v1/users/me/notifications/read-all` | 单条已读与全部已读 |
| | `GET /api/v1/organizations/{orgId}/audit-logs` | 组织只读操作审计日志分页检索 |

</details>

## 项目结构

```text
VolunteerFlow/
├─ backend/                # Java 17 / Spring Boot 3.5 后端工程
│  ├─ config/              # 本地忽略配置目录（application-local.yml）
│  └─ src/
│     ├─ main/             # 业务模块源码与 Flyway 迁移脚本（V1–V13）
│     ├─ test/             # 单元测试
│     └─ integration-test/ # 可选 stage5-integration 容器集成测试
├─ frontend/               # Vue 3.5 + TypeScript + Vite 前端工程
├─ deploy/                 # Compose 部署配置、Nginx、验收与升级工具
│  ├─ acceptance/          # 隔离库与升级校验脚本
│  ├─ stage4d/             # 阶段 4D 部署与压测编排
│  └─ stage5/              # 阶段 5 Kafka / Outbox 静态验收工具链
├─ loadtest/
│  ├─ real-benchmark/      # 隔离真实 MySQL/Redis 与 Kafka 端到端 Before/After 对比压测脚本
│  └─ stage4d/             # k6 压测场景与公共脚本
├─ docs/
│  ├─ design/              # 界面设计素材
│  ├─ operations/          # 运行、部署与验收操作手册
│  ├─ presentation/        # 项目设计演示文稿
│  ├─ reports/             # 验收报告与验证证据
│  └─ specs/               # 正式设计规格
├─ .dockerignore
├─ .gitattributes
├─ .gitignore
└─ README.md
```

> [!NOTE]
> 源码、部署配置、k6 与真实对比压测脚本、正式设计规格及验收报告保留在 Git 仓库中。以下内容仅保存在本地并由 `.gitignore` 排除：`.superpowers/`、`docs/superpowers/` 开发过程记录、`.worktrees/` 工作副本、`PROJECT_CONTEXT.md`、`career-artifacts/`、`output/` 私有输出，以及 IDE 配置、构建产物、依赖缓存、覆盖率/E2E 报告、日志与真实 `.env` 凭据文件。

## 开发路线

| 阶段 | 主要目标 | 当前状态 |
|---|---|---|
| 阶段 0 | 前后端工程脚手架、Flyway 数据库迁移、统一错误响应与健康检查 | 已完成 |
| 阶段 1 | 认证、组织、邀请码、组织级单角色自定义 RBAC、活动与多岗位 | 已完成 |
| 阶段 2 | 两层报名表、先到先得/人工审核模式、候补队列/候选池、限时递补与审计 | 已完成 |
| 阶段 3 | 站内通知、Nginx 反向代理与容器化演示部署 | 已完成 |
| 阶段 4 | Redis 缓存、两级令牌桶限流与真实 MySQL/Redis 并发压测 | 已完成 |
| 阶段 5 | Kafka、Transactional Outbox、幂等消费与补偿任务 | 代码与静态工具链就绪（待获批窗口实机 Kafka 验收） |
| 阶段 6 | 自动化测试、监控、备份恢复与工程持续加固 | 持续加固中 |

## 文档导航

### 运行、部署与验收手册

| 文档 | 说明 |
|---|---|
| [backend/README.md](backend/README.md) | 后端 IDEA 启动说明、模块划分与认证约定 |
| [stage-3-demo-deployment.md](docs/operations/stage-3-demo-deployment.md) | 阶段 3 演示部署、安全边界、停止与回滚手册 |
| [stage-4-redis.md](docs/operations/stage-4-redis.md) | 阶段 4B–4C Redis 缓存与限流操作手册 |
| [stage-4d-live-load-test.md](docs/operations/stage-4d-live-load-test.md) | 阶段 4D 真实部署与压测操作手册 |
| [stage-5-kafka-outbox.md](docs/operations/stage-5-kafka-outbox.md) | 阶段 5 Kafka / Outbox 操作手册（静态工具链，待实机迁移与故障恢复验收） |
| [isolated-core-acceptance.md](docs/operations/isolated-core-acceptance.md) | 隔离核心链路验收操作说明 |
| [recovered-v9-v10-upgrade.md](docs/operations/recovered-v9-v10-upgrade.md) | 恢复库 V9 → V10 升级操作说明 |
| [input-validation-boundaries.md](docs/operations/input-validation-boundaries.md) | 输入校验边界参考 |

### 压测与验收报告

| 文档 | 说明 |
|---|---|
| [2026-12-30-real-kafka-e2e-benchmark.md](docs/reports/2026-12-30-real-kafka-e2e-benchmark.md) | 真实 Kafka 3.9.1 端到端对比压测、死锁修复与容错验证报告 |
| [2026-12-28-real-mysql-redis-benchmark.md](docs/reports/2026-12-28-real-mysql-redis-benchmark.md) | 真实 MySQL 8 + Redis 隔离对比压测报告（Before vs After） |
| [2026-10-24-account-drafts-live-acceptance.md](docs/reports/2026-10-24-account-drafts-live-acceptance.md) | 个人账号与草稿管理实机验收报告 |
| [2026-10-24-original-db-upgrade-offline-reliability.md](docs/reports/2026-10-24-original-db-upgrade-offline-reliability.md) | 原库升级与离线可靠性验证报告 |
| [2026-10-23-backend-completion.md](docs/reports/2026-10-23-backend-completion.md) | 后端核心缺口交付与回归报告 |
| [2026-10-17-stage-4d-live-load-test.md](docs/reports/2026-10-17-stage-4d-live-load-test.md) | 阶段 4D 真实部署与压测报告 |
| [stage-4d-report-template.md](docs/reports/stage-4d-report-template.md) | 阶段 4D 实测报告模板 |

### 设计规格与演示材料

| 文档 | 说明 |
|---|---|
| [2026-09-14-volunteerflow-revised-design.md](docs/specs/2026-09-14-volunteerflow-revised-design.md) | 修订版完整设计规格 |
| [2026-10-23-core-list-pagination.md](docs/specs/2026-10-23-core-list-pagination.md) | 核心列表数据库分页规格 |
| [2026-08-06-campus-volunteer-platform-design.md](docs/specs/2026-08-06-campus-volunteer-platform-design.md) | 早期设计规格 |
| [VolunteerFlow校园志愿活动平台完整设计.pptx](docs/presentation/VolunteerFlow校园志愿活动平台完整设计.pptx) | 项目设计演示文稿 |

## 开发约定

- 所有数据库结构修改必须新增 Flyway 迁移脚本，禁止手工修改共享数据库。
- 密码、令牌、数据库凭据及其他密钥不得提交到 Git。
- 后端必须独立执行鉴权，不能依赖前端隐藏按钮进行权限控制。
- 业务查询必须同时限定当前用户、组织和资源归属。
- 核心业务数据通过状态停用、逻辑删除或取消流转，不物理删除。
- 关键业务修改需同步补充自动化测试与相关文档。
