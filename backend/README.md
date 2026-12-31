# VolunteerFlow 后端

基于 Java 17、Spring Boot 3.5、Spring Security 6、MyBatis-Plus 3.5、MySQL 8、Flyway（`V1`–`V13`）、Redis 与 Spring Kafka（Transactional Outbox）的模块化单体后端服务。项目总览、架构图、压测数据与完整部署说明见根目录 [README.md](../README.md)。

## 本地运行（IDEA / 命令行）

1. 用 IntelliJ IDEA 打开本目录的 `pom.xml`，项目 SDK 选择 **Java 17**，等待 Maven 导入完成。
2. 创建 MySQL 8 数据库 `volunteer_flow`，并为应用账号授予建表与读写权限（应用连接统一强制使用 `connectionTimeZone=UTC` 与 `UTC_TIMESTAMP(6)`）。
3. 参考 [.env.example](.env.example) 在运行配置中设置 `DB_*`、`REDIS_*`、`JWT_SECRET`（至少 32 字节标准 Base64）与 `RATE_LIMIT_KEY_SECRET`（启用限流时至少 32 字节），或创建已被 Git 忽略且不会打入 JAR 的 `backend/config/application-local.yml`。
4. 启动 `com.volunteerflow.VolunteerFlowApplication`（或在终端执行 `.\mvnw.cmd spring-boot:run`，默认监听 `8080`）。启动时 Flyway 自动执行 `src/main/resources/db/migration` 下的 `V1`–`V13` 迁移。
5. 使用以下健康检查端点确认服务状态：
   - 就绪探针：`http://localhost:8080/actuator/health/readiness`（`readinessState,db`）
   - 依赖检查：`http://localhost:8080/actuator/health/dependencies`（`db,redis`）
   - 事件链路：`http://localhost:8080/actuator/health/event-pipeline`（`eventPipeline`）

**数据存储边界**：数据库采用逻辑引用，不创建物理外键，跨组织与引用完整性由 Service 事务校验。`V12__remove_checkin_feature.sql` 已移除历史签到与考勤表及相关权限。常规 CRUD 与分页使用 MyBatis-Plus，报名抢占、候补递补与行锁（`SELECT ... FOR SHARE` / `SELECT ... FOR UPDATE`）使用明确的自定义 SQL。

## 模块划分

代码位于 `src/main/java/com/volunteerflow/`，按业务领域划分为 8 个顶层包：

| 模块 | 职责说明 |
|---|---|
| `auth` | 注册、登录、JWT/刷新令牌轮换、个人资料与改密（递增凭据版本使旧 JWT 立即失效） |
| `organization` | 组织生命周期、邀请码（数据库仅存 SHA-256 摘要）与成员管理 |
| `rbac` | 权限目录、组织级单角色分配、自定义角色与负责人保护 |
| `activity` | 活动草稿箱/发布/变更/提前结束/到期自动归档、多岗位与两层报名问题 |
| `registration` | 先到先得/人工审核报名、有序候补/无序候选池、限时递补邀请与名额预留 |
| `notification` | 站内通知、Outbox 异步消费与已读管理 |
| `audit` | 组织只读操作审计日志与安全变更快照投影 |
| `infrastructure` | 安全鉴权、Redis 缓存与限流、Kafka/Outbox、Web 异常与可观测性配置 |

## 接口与安全约定

- 业务 API 统一使用 `/api/v1` 前缀；成功响应封装为 `ApiResponse`，业务与参数校验错误遵循 `ProblemDetail`（附带 `code` 与 `requestId`）。
- 请求追踪 ID 通过 `X-Request-Id` 透传或生成，关联响应头与日志 MDC。
- 注册、登录、刷新接口匿名可访问，其余业务接口默认要求 `Authorization: Bearer <access-token>`。
- 访问令牌仅通过响应体返回；刷新令牌仅写入 `HttpOnly` Cookie 并按 `family_id` 令牌家族轮换（保留 `replaced_at`）：重放已替换旧令牌会在返回 `401` 前提交整条家族撤销。注册、登录与刷新接口均受限流保护，且 BCrypt 运算均在数据库事务和行锁外完成。
- **Actuator 权限与端口边界**：本地默认单端口下，`metrics` 与 `prometheus` 仅允许 `PLATFORM_ADMIN` 访问（普通用户返回 `403`）；容器部署开启 `MANAGEMENT_SERVER_PORT=8081` 后，内网管理端口仅供健康探针与 Prometheus 免 JWT 抓取（应用主端口仍校验 `PLATFORM_ADMIN`）。完整 REST API 清单见根目录 [README.md](../README.md#核心-api-概览)。

## Redis 与 Kafka 边界

- **Redis**：Key 统一采用 `volunteerflow:{environment}:{module}:{business-key}`。承担活动详情/报名表单缓存（Singleflight + 3s 超时降级防击穿 + 空值占位防穿透）以及 Redis+Lua 两级令牌桶限流（含注册接口限流、登录 IP 超限短路防连坐与本地登录降级）。Redis **不作为业务最终正确性的唯一保证**，未启动不会阻止应用启动（此时依赖健康组报告 `DOWN`）。
- **Kafka + Transactional Outbox**：异步承载活动与报名通知事件，不进入报名主事务。业务事务内写入 `outbox_event` 表，后台按 `messageKey` 分波保序投递（同 Key 失败采用单调递增退避时间戳防止 Jitter 乱序），消费端支持 `KAFKA_CONSUMER_CONCURRENCY` 并对不可恢复契约错误直入 `.DLT`，`consumed_event` 采用严格 `INSERT` + `DuplicateKeyException` 唯一键精确去重。Kafka 未启动不阻塞 `readiness` 就绪探针，事件链路状态通过 `/actuator/health/event-pipeline` 独立观测。

## 首个平台管理员

首次部署可同时设置 `.env.example` 中全部 5 项 `BOOTSTRAP_ADMIN_*` 变量。系统仅在数据库尚无平台管理员时创建一次；五项全部留空会跳过，仅配置部分字段会拒绝启动。管理员密码必须通过环境变量或已被 Git 忽略的本地配置提供，公开注册接口不会创建平台管理员。

## 测试与验证

Maven Wrapper 固定使用 Maven 3.9.12，从 HTTPS Maven Central 下载且不覆盖全局 Maven settings。

```powershell
# 默认构建与单元测试（无 Docker 依赖）
.\mvnw.cmd clean verify

# 可选：Kafka / Outbox Testcontainers 集成测试（需要 Docker，运行 Stage5Kafka*IntegrationTest）
.\mvnw.cmd -Pstage5-integration verify

# 可选：本地 VM 数据库事务验收（如 Stage1VmAcceptanceIT、Stage2VmAcceptanceIT，默认套件不自动执行 *IT）
.\mvnw.cmd -Dtest=Stage1VmAcceptanceIT test
```
