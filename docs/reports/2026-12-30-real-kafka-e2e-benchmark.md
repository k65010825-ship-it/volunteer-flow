# VolunteerFlow 真实 Kafka 端到端压测与容错验证报告

> **测试日期**：2026-12-30  
> **基线版本**：`9f5fd85`（Outbox 批处理、分波保序投递与死锁修复前）  
> **优化版本**：当前工作区（含 `f70bc19` + 本轮压测发现并修复的 Outbox InnoDB 死锁修复）  
> **原始证据文件**：`career-artifacts/.meta/kafka-bench-report.json`（本地证据，无凭据/密钥）  
> **复现脚本**：[KafkaBenchmarkHelper.java](../../loadtest/real-benchmark/KafkaBenchmarkHelper.java)、[run-kafka-benchmark.mjs](../../loadtest/real-benchmark/run-kafka-benchmark.mjs)

---

## 1. 测试环境与数据隔离证明

| 组件 | 配置 |
|---|---|
| 应用进程 | 本机 Windows Java 17，独立打包可执行 JAR（`-Xms256m -Xmx768m`），`before` 监听 `18091`、`after` 监听 `18092` |
| MySQL 8 | 虚拟机 `192.168.40.144:3307`（Docker 容器），分别使用隔离库 `volunteer_flow_bench_kafka_before` / `volunteer_flow_bench_kafka_after` |
| Redis | 虚拟机 `192.168.40.144:6379`（Docker 容器），分别使用隔离库 `DB 3` / `DB 4` |
| Kafka Broker | 虚拟机 `192.168.40.144:19092`，临时单节点 KRaft 容器 **`apache/kafka:3.9.1`**（`--memory 640m`、`KAFKA_HEAP_OPTS="-Xms256m -Xmx384m"`、`KAFKA_AUTO_CREATE_TOPICS_ENABLE=false`、每个主/DLT Topic **3 分区 / 1 副本**） |
| 统计口径 | K1 / K2 / K3 均为 **1 轮预热 + 3 轮正式压测取均值**；K4（重复重放）、K5（畸形消息入 DLT）、K6（断 Broker 恢复）为真实链路单轮端到端验证 |

### 原库隔离校验（压测前后快照完全一致）

压测脚本对库名（`^volunteer_flow_bench_[a-z0-9_]+$`）、Redis DB（仅限 `DB 3`/`DB 4`，严禁 `FLUSHALL`）与 Kafka Topic（仅限 `vfbench.<runId>.(before|after).*-events.v1(.DLT)?`）均内置白名单硬校验，并通过 Spring Boot 最高优先级 CLI 参数显式覆盖 `application-local.yml`。压测结束立即删除所有临时 Topic、`FLUSHDB`、`DROP DATABASE`：

| 时点 | 库名 | 表数量 | 近似总行数 | `app_user` 精确行数 |
|---|---|---:|---:|---:|
| 压测前 | `volunteer_flow` | 26 | 275 | 112 |
| 压测后 | `volunteer_flow` | 26 | 275 | 112 |

---

## 2. 压测暴露并修复的真实并发缺陷（InnoDB 死锁复盘）

在首次执行优化版 `after` 的 **K1 第 0 轮**（200 并发多活动报名 + `OutboxRelayJob` 后台并发拉取）时，压测捕获到 **6 / 200 次 HTTP 500**（`DeadlockLoserDataAccessException: Deadlock found when trying to get lock` on `INSERT INTO outbox_event`）。

### 根因证据（`SHOW ENGINE INNODB STATUS` + `EXPLAIN FORMAT=TRADITIONAL`）

1. **事务隔离级别过严产生 Gap Lock**：`OutboxClaimService.claimBatch` 未显式指定 `Isolation.READ_COMMITTED`（默认运行在 MySQL `REPEATABLE READ` 下），`selectDueForUpdate`（`FOR UPDATE SKIP LOCKED`）在二级索引 `idx_outbox_event_status_retry_id` 上持有了 `lock_mode X locks gap before rec`，阻塞了并发报名的 `INSERT INTO outbox_event` 插入意向锁（insert intention lock）。
2. **认领 `UPDATE` 选错二级索引形成 AB-BA 死锁**：MySQL 优化器对 `OutboxEventMapper.claim`（`WHERE id IN (...) AND ((status IN ('PENDING','RETRY') ...) OR ...)`）选走了二级索引 `idx_outbox_event_status_retry_id`（`Using where; Using temporary`），而非主键 `PRIMARY`。这使得 `UPDATE` 在持有二级索引间隙锁的同时又等待并发插入事务的 `PRIMARY` 行锁，触发死锁回滚。

| `EXPLAIN FORMAT=TRADITIONAL` 对比 | `type` | `key` | `key_len` | `Extra` |
|---|---|---|---|---|
| 修复前（无索引提示） | `range` | `idx_outbox_event_status_retry_id` | `147` | `Using where; Using temporary` |
| 修复后（`FORCE INDEX (PRIMARY)`） | `range` | **`PRIMARY`** | **`8`** | **`Using where`** |

### 修复与回归结果

- `OutboxClaimService.claimBatch` 显式声明 `@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)`。
- `OutboxRetentionService.purgeBatch` 显式声明 `@Transactional(isolation = Isolation.READ_COMMITTED)`。
- `OutboxEventMapper.claim` 与 `OutboxEventMapper.markPublishedBatch` 均加上 `FORCE INDEX (PRIMARY)`。
- `Stage5PersistenceContractTest` 与 `OutboxClaimServiceTest` 补充了 `FORCE INDEX (PRIMARY)` 与 `ISOLATION_READ_COMMITTED` 回归断言；全量后端单测 **`876 / 876` 通过（0 失败 / 0 错误 / 0 跳过）**。
- 修复后重跑完整 K1–K6：**`0` 次死锁、`0×5xx`**。

---

## 3. 场景 K1：多活动高并发报名全链路（200 并发，4 个 `messageKey`）

- **压测模型**：单轮 **4 个已发布 `FIRST_COME` 活动**（每活动 1 岗×20 名额，3 公共题 + 2 岗位题），**200 个真实组织成员并发报名**（每活动 50 人，产生 4 个独立 `messageKey`），压测前预热详情与表单缓存，完整跟踪至 `outbox_event=PUBLISHED`、`consumed_event=200`、`notification=200` 且 Kafka 消费组 `totalLag=0`。

| 指标（3 轮均值） | 基线 `9f5fd85` | 优化+修复后 `HEAD` | 变化 |
|---|---:|---:|---|
| HTTP 总耗时（Wall Time） | `9,810.65 ms` | **`6,078.22 ms`** | **`-38.0%`**（TPS `20.44 → 32.96`, **`1.61×`**） |
| HTTP P50 / P95 / P99 | `4,769.57 / 9,167.95 / 9,561.37 ms` | **`3,058.77 / 5,692.75 / 6,000.66 ms`** | P95 **`-37.9%`** |
| Relay Wall 耗时（含 HTTP 到达 + 轮询间隔） | `17,712.43 ms` | **`12,421.11 ms`** | **`-29.9%`** |
| Relay Span 耗时 / 吞吐（`MIN(create_time) → MAX(published_at)`） | `16,123.47 ms` / `12.42/s` | **`6,818.12 ms`** / **`29.48/s`** | 耗时 **`-57.7%`**、吞吐 **`2.37×`** |
| Relay P50 / P95 | `7,557.32 / 8,457.43 ms` | **`2,909.73 / 4,619.45 ms`** | P50 **`-61.5%`**、P95 **`-45.4%`** |
| E2E Wall 耗时（含消费与通知落库） | `17,712.43 ms` | **`12,421.11 ms`** | **`-29.9%`** |
| E2E Span 耗时 / 吞吐（`MIN(create_time) → MAX(processed_at)`） | `16,635.52 ms` / `12.02/s` | **`9,485.21 ms`** / **`21.09/s`** | 耗时 **`-43.0%`**、吞吐 **`1.75×`** |
| E2E P50 / P95 | `8,546.12 / 9,143.65 ms` | **`4,742.28 / 5,857.53 ms`** | P50 **`-44.5%`**、P95 **`-35.9%`** |
| `Com_insert` / `Com_update` / `Com_select` | `2,200 / 323 / 6,100.33` | **`1,400 / 126 / 3,525`** | **`-36.4% / -61.0% / -42.2%`** |
| 正确性与一致性 | `201`: 200/200，0 超卖，候补连续 | `201`: 200/200，0 超卖，候补连续，抽样 5/5 通知 API 正常 | **0×5xx、0 死锁、单 Key 单分区且 offset 严格递增** |

---

## 4. 场景 K2：10 活动并发变更积压突发排空（500 条真实事件，10 个 `messageKey`）

- **压测模型**：预先为 10 个已发布活动各报名 50 名成员（共 500 条有效报名），排空积压后并发发起 **10 个 `POST /api/v1/activities/{id}/changes`**，瞬时产生 **500 条 `activity.changed.v1` 事件**（10 个独立 `messageKey`），实测 Outbox 分波并发投递与批量回写排空能力。

| 指标（3 轮均值） | 基线 `9f5fd85` | 优化+修复后 `HEAD` | 变化 |
|---|---:|---:|---|
| 10 并发变更 HTTP 总耗时 | `1,475.44 ms` | **`738.09 ms`** | **`-50.0%`**（**`2.00×`**） |
| Relay Wall 排空耗时 / 吞吐 | `24,310.91 ms` / `21.33/s` | **`7,696.37 ms`** / **`64.98/s`** | 耗时 **`-68.3%`**、吞吐 **`3.16×`** |
| Relay Span 耗时 / 吞吐 | `17,753.50 ms` / `28.39/s` | **`6,146.45 ms`** / **`81.78/s`** | 耗时 **`-65.4%`**、吞吐 **`2.88×`** |
| Relay P50 / P95 | `8,754.98 / 15,984.69 ms` | **`4,003.90 / 6,069.05 ms`** | P95 **`-62.0%`** |
| E2E Wall 耗时 / 吞吐 | `27,101.55 ms` / `18.48/s` | **`15,418.59 ms`** / **`32.43/s`** | 耗时 **`-43.1%`**、吞吐 **`1.76×`** |
| E2E Span 耗时 / 吞吐 | `18,284.62 ms` / `27.54/s` | **`12,530.11 ms`** / **`40.03/s`** | 耗时 **`-31.5%`**、吞吐 **`1.45×`** |
| `Com_insert` / `Com_update` / `Com_select` | `1,510 / 515.67 / 2,167` | **`1,020 / 20 / 1,194.67`** | **`-32.5% / -96.1% / -44.9%`** |
| Actuator 批处理指标（`after` 独有） | — | 每轮精确 **5 批 × 100 条**，总批处理耗时 `5.85 / 5.22 / 5.17 s`（均值 **`5.41 s`**，折合 **`92.38 events/s`**） | 10 活动分布式进 3 分区（`250 / 150 / 100`） |
| 同 Key 保序校验 | 单分区 `true`，**offset 严格递增 `false`**（r=2, r=3）\* | **单分区 `true`、offset 严格递增 `true`**（全部 3 轮） | **100% 严格有序** |

> \* **诚实观察与分析**：
> 1. **端到端瓶颈转移**：优化后 Relay 排空仅需 `~5.4s`（Actuator 批处理吞吐 **`92.4 events/s`**），但 E2E 需 `~12.5s`（`~40 events/s`）。瓶颈已从 Relay 投递转移到单并发 **`AckMode.RECORD` 通知消费者逐条事务写入 MySQL**（每条 1 次 `consumed_event` 插入 + 1 次 `notification` 插入 + 1 次跨 LAN commit）。后续若需更高消费吞吐，可将 Listener `concurrency` 提升至分区数（3）或评估批量消费。
> 2. **基线 `9f5fd85` 在 K2 r=2/r=3 出现 `sameKeyOffsetStrictlyIncreasing=false`**：原因在于基线 `TransactionalOutboxEventPublisher.publish` 在循环内逐条读取 `clock.instant()` 填充 `next_retry_at` 并逐条 `INSERT`，而 `selectDueForUpdate` 按 `ORDER BY status, next_retry_at, id` 拉取；优化版 `publishMany` 统一使用单次 `occurredAt` 并通过 `insertBatch` 原子写入，消除了同一扇出批次的时间戳抖动，在 K1–K3 全部轮次均保持 `id` 序与 Kafka offset 严格一致。

---

## 5. 场景 K3：单活动 200 人同 Key 扇出与严格保序

- **压测模型**：单活动预先报名 200 名成员，排空后发起 1 次 `POST /api/v1/activities/{id}/changes`，瞬时写入 200 条同 `messageKey` 事件，校验全部落入同一分区且 offset 严格递增。

| 指标（3 轮均值） | 基线 `9f5fd85` | 优化+修复后 `HEAD` | 变化 |
|---|---:|---:|---|
| 单次变更 HTTP 耗时（`publishMany` 200 条） | `1,073.04 ms` | **`303.85 ms`** | **`-71.7%`**（**`3.53×`**） |
| Relay Wall 耗时 / 吞吐 | `12,909.98 ms` / `16.59/s` | **`8,349.47 ms`** / **`23.95/s`** | **`-35.3%`** |
| Relay Span 耗时 / 吞吐 | `6,905.84 ms` / `29.62/s` | **`4,510.88 ms`** / **`44.34/s`** | 耗时 **`-34.7%`**、吞吐 **`1.50×`** |
| E2E Span 耗时 / 吞吐 | `7,831.19 ms` / `26.03/s` | **`5,501.08 ms`** / **`36.38/s`** | 耗时 **`-29.8%`**、吞吐 **`1.40×`** |
| `Com_insert` / `Com_update` / `Com_select` | `601 / 203 / 875.33` | **`402 / 5 / 485.67`** | **`-33.1% / -97.5% / -44.5%`** |
| 分区与保序校验 | `distinctKeys=1`, `distinctPartitions=1`, 保序 `true` | **`distinctKeys=1`, `distinctPartitions=1`, 保序 `true`** | 100% 单分区严格保序 |

> 说明：由于同 `messageKey` 事件在 `OutboxRelayService` 中按波严格串行保序（每波同 Key 仅发送 1 条，等待 ACK 后再发下一条），因此单 Key 吞吐主要受 `linger.ms=5` 与跨机 broker RTT 约束；即便如此，批量写入与 `CASE WHEN` 状态回写仍将 Relay 吞吐提升 **`1.50×`**、`Com_update` 压降 **`97.5%`**（`203 → 5`）。

---

## 6. 场景 K4 / K5 / K6：可靠性与容错验证（优化版 `HEAD`）

### K4：重复消息重放幂等（50 条已发布报名事件）

通过真实 `KafkaProducer` 向主 Topic 原样重放 50 条已发布的 `registration.submitted.v1` 事件：

| 检查项 | 实测值 | 结论 |
|---|---:|---|
| `kafka.consumer.duplicate` 增量 | **`+50`** | 全部命中幂等去重 |
| `kafka.consumer.success` 增量 | **`0`** | 未重复走成功路径 |
| `consumed_event` / `notification` 总行增量 | **`0` / `0`** | 数据库零重复副作用 |
| 消费组 `totalLag` | **`0`** | 完全排空 |

### K5：畸形消息指数退避重试与 `.DLT` 死信队列隔离

向 `registration-events.v1` 注入 1 条非法载荷 `{"broken":true}`（真实落入 `partition=1, offset=200`），并立即用同一 `messageKey` 提交 1 笔合法哨兵报名：

| 检查项 | 实测值 | 结论 |
|---|---|---|
| 重试退避 + 隔离 + 哨兵完成总耗时 | `24,305.74 ms` | 指数退避重试后自动移交 DLT |
| `kafka.consumer.dlt` 增量 / `.DLT` 实读记录数 | **`+1` / `1`** | 精确进入同分区 `partition=1, offset=0` |
| `.DLT` 安全元数据头 | `error-category=INVALID_EVENT_CONTRACT`、`source-topic=...registration-events.v1`、`source-partition=1`、`source-offset=200` | 无敏感异常栈或载荷外泄 |
| 同分区哨兵报名终态 | `PUBLISHED=1`, `consumed=1`, `notification=1`, `relay=573.52 ms`, `e2e=7,654.48 ms` | **未阻塞后续合法消息** |

### K6：真实 Broker `docker stop` / `docker start` 零重启故障恢复

| 阶段 | 关键指标 | 实测结果 |
|---|---|---|
| **停机前基线** | `/actuator/health/readiness`、`/actuator/health/event-pipeline` | 均为 `200 UP` |
| **停机期（`docker stop vf-bench-kafka`）** | TCP `192.168.40.144:19092` 连通性 | `unreachable`（真实停机） |
| | 核心 `/actuator/health/readiness` | **`200 UP`**（报名核心链路不受影响） |
| | 10 并发报名 HTTP 结果 | **`10/10 返回 201`**，总耗时 `576.31 ms`（`P50=390.63 ms`、`P95=575.73 ms`） |
| | Outbox 与消费者状态 | **`RETRY=10`**（`last_error=BROKER_PUBLISH_FAILED`、`retryAttemptedCount=10`、`DEAD=0`、`consumed=0`、`notification=0`） |
| | `outbox.publish.failure` 增量 | **`+1`**（同 Key 队头阻断保护生效，首条失败即挂起后续 9 条同 Key 事件，避免超时风暴） |
| | `/actuator/health/event-pipeline` | **`503 DOWN`** |
| **恢复期（`docker start vf-bench-kafka`，后端零重启）** | 自动恢复总耗时（`recoveryWallMs`） | **`6,692.72 ms`**（10 条均在 `retryCount=4` 自动恢复） |
| | Outbox / 消费 / 通知终态 | **`PUBLISHED=10`**（`partition=2`, `offset=551..560`, `lastError=null`）、**`consumed=10`**、**`notification=10`** |
| | 健康度与积压 | `/actuator/health/event-pipeline` 恢复 **`200 UP`**；消费组 `Stable`，6 个已分配分区 **`totalLag=0`** |
| **恢复后重放幂等** | 重放上述 10 条 `eventId` | `duplicate=+10`、`success=0`、`consumed=10`、`notification=10` |

---

## 7. 已知局限与面试防御点

1. **单节点 KRaft 容器 ≠ 生产多 Broker HA 集群**：本次压测使用单节点 KRaft `apache/kafka:3.9.1` 容器验证端到端吞吐、保序、幂等、DLT 与真实 Broker 停机恢复；不宣称已验证多 Broker 副本切换、Leader 选举、ISR 收缩或生产级 SLA。
2. **局域网 RTT 约束与消费端瓶颈**：本机 Java 应用跨 LAN 连接虚拟机 MySQL/Redis/Kafka（单次 RTT 约 2–5 ms），绝对 TPS 低于同机房部署。当前优化后 Relay 批处理能力（`~92 events/s`）已显著高于单并发 `AckMode.RECORD` 消费者逐条落库能力（`~40 events/s`），瓶颈清晰可定位。
3. **与 `deploy/stage5` 维护窗口验收的关系**：本报告在隔离压测库与临时 Kafka 容器上完成端到端性能与容错实测；`deploy/stage5/` 针对原恢复库的正式维护窗口迁移、双实例验收与指纹门禁仍保持独立，两者不混为一谈。
4. **最有价值的工程收获**：真实并发压测不仅量化了批处理与分波投递的 `2.37×–3.16×` 收益，还**直接暴露了单元测试/Mock 无法发现的 MySQL `REPEATABLE READ` + 二级索引 `UPDATE` 死锁**，通过 `SHOW ENGINE INNODB STATUS` + `EXPLAIN` 根因修复并在 876/876 单测与全量 K1–K6 中闭环验证。
