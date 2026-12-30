import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import path from "node:path";
import { execFileSync } from "node:child_process";

const args = parseArgs(process.argv.slice(2));
const PHASE = args.phase; // "benchmark" | "outage-prepare" | "outage-verify-down" | "outage-verify-recover"
const MODE = args.mode || "after"; // "before" | "after"
const PORT = Number(args.port);
const DB = args.db;
const REDIS_DB = Number(args["redis-db"]);
const JWT_SECRET_B64 = args["jwt-secret"];
const BOOTSTRAP = args.bootstrap || "192.168.40.144:19092";
const GROUP_ID = args["group-id"];
const ACTIVITY_TOPIC = args["activity-topic"];
const REGISTRATION_TOPIC = args["registration-topic"];
const CHECKIN_TOPIC = args["checkin-topic"] || "";
const LIB_DIR = args["lib-dir"];
const OUT_PATH = args.out;
const STATE_PATH = args.state;
const REDIS_HOST = args["redis-host"] || "192.168.40.144";
const REDIS_PORT = Number(args["redis-port"] || 6379);

if (!["benchmark", "outage-prepare", "outage-verify-down", "outage-verify-recover"].includes(PHASE)) {
  throw new Error(`Invalid --phase: ${PHASE}`);
}
if (!["before", "after"].includes(MODE)) {
  throw new Error(`Invalid --mode: ${MODE}`);
}
if (!/^volunteer_flow_bench_[a-z0-9_]+$/.test(DB || "")) {
  throw new Error(`Refusing non-benchmark DB: ${DB}`);
}
if (REDIS_DB !== 3 && REDIS_DB !== 4) {
  throw new Error(`Refusing non-benchmark Redis DB: ${REDIS_DB} (only 3 or 4 allowed)`);
}
if (!LIB_DIR || !fs.existsSync(LIB_DIR)) {
  throw new Error(`Invalid --lib-dir: ${LIB_DIR}`);
}
if (!GROUP_ID || !ACTIVITY_TOPIC || !REGISTRATION_TOPIC) {
  throw new Error("Missing --group-id, --activity-topic, or --registration-topic");
}

const MAIN_TOPICS = [ACTIVITY_TOPIC, REGISTRATION_TOPIC];
if (CHECKIN_TOPIC) MAIN_TOPICS.push(CHECKIN_TOPIC);

const REDIS_PASSWORD = readRedisPassword("backend/config/application-local.yml");
const AGENT = new http.Agent({ keepAlive: true, maxSockets: 256, maxFreeSockets: 256 });
const BASE_URL = `http://127.0.0.1:${PORT}`;
const HELPER_PATH = path.resolve("loadtest/real-benchmark/KafkaBenchmarkHelper.java");
const CLASSPATH = `${path.resolve(LIB_DIR)}${path.sep}*`;

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i += 2) {
    const k = argv[i];
    if (!k.startsWith("--")) continue;
    out[k.slice(2)] = argv[i + 1];
  }
  return out;
}

function readRedisPassword(yamlPath) {
  if (!fs.existsSync(yamlPath)) return "";
  const text = fs.readFileSync(yamlPath, "utf8");
  const idx = text.indexOf("redis:");
  if (idx < 0) return "";
  const sub = text.slice(idx, idx + 400);
  const m = sub.match(/^\s*password\s*:\s*(.*)$/m);
  if (!m) return "";
  let val = m[1].trim();
  if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
    val = val.slice(1, -1);
  }
  return val;
}

function b64url(input) {
  return Buffer.from(input)
    .toString("base64")
    .replace(/=/g, "")
    .replace(/\+/g, "-")
    .replace(/\//g, "_");
}

function mintJwt(userId, username, platformRole = "USER") {
  const now = Math.floor(Date.now() / 1000);
  const header = b64url(JSON.stringify({ alg: "HS256", typ: "JWT" }));
  const payload = b64url(
    JSON.stringify({
      iss: "volunteerflow",
      sub: String(userId),
      aud: ["volunteerflow-web"],
      iat: now,
      exp: now + 3600,
      username,
      platform_role: platformRole,
      credential_version: 0,
    }),
  );
  const sig = crypto
    .createHmac("sha256", Buffer.from(JWT_SECRET_B64, "base64"))
    .update(`${header}.${payload}`)
    .digest();
  return `${header}.${payload}.${b64url(sig)}`;
}

function helper(...helperArgs) {
  const stdout = execFileSync(
    "java",
    ["-Xmx256m", "-cp", CLASSPATH, HELPER_PATH, ...helperArgs],
    {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
      maxBuffer: 16 * 1024 * 1024,
    },
  );
  const lines = stdout
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l.startsWith("{") || l.startsWith("["));
  if (lines.length === 0) {
    throw new Error(`No JSON output from helper ${helperArgs[0]}: ${stdout.slice(0, 400)}`);
  }
  return JSON.parse(lines[lines.length - 1]);
}

function encodeResp(cmdArgs) {
  const parts = [`*${cmdArgs.length}\r\n`];
  for (const a of cmdArgs) {
    const s = String(a);
    parts.push(`$${Buffer.byteLength(s)}\r\n${s}\r\n`);
  }
  return parts.join("");
}

function parseRespLines(buf) {
  let pos = 0;
  function readLine() {
    const end = buf.indexOf("\r\n", pos);
    if (end < 0) return null;
    const line = buf.slice(pos, end).toString("utf8");
    pos = end + 2;
    return line;
  }
  function parseOne() {
    if (pos >= buf.length) return undefined;
    const type = String.fromCharCode(buf[pos++]);
    if (type === "+") return readLine();
    if (type === "-") {
      const msg = readLine();
      throw new Error(`Redis error: ${msg}`);
    }
    if (type === ":") return Number(readLine());
    if (type === "$") {
      const len = Number(readLine());
      if (len < 0) return null;
      if (pos + len + 2 > buf.length) return undefined;
      const val = buf.slice(pos, pos + len).toString("utf8");
      pos += len + 2;
      return val;
    }
    if (type === "*") {
      const len = Number(readLine());
      if (len < 0) return null;
      const arr = [];
      for (let i = 0; i < len; i++) {
        const item = parseOne();
        if (item === undefined) return undefined;
        arr.push(item);
      }
      return arr;
    }
    throw new Error(`Unexpected RESP type: ${type}`);
  }
  const results = [];
  while (pos < buf.length) {
    const start = pos;
    const v = parseOne();
    if (v === undefined) {
      pos = start;
      break;
    }
    results.push(v);
  }
  return results;
}

async function redisCommands(dbIndex, commands) {
  if (dbIndex !== 3 && dbIndex !== 4) {
    throw new Error(`Refusing Redis command on non-benchmark DB ${dbIndex}`);
  }
  for (const c of commands) {
    if (String(c[0]).toUpperCase() === "FLUSHALL") {
      throw new Error("FLUSHALL is strictly forbidden!");
    }
  }
  const pipeline = [];
  if (REDIS_PASSWORD) pipeline.push(["AUTH", REDIS_PASSWORD]);
  pipeline.push(["SELECT", String(dbIndex)]);
  pipeline.push(...commands);

  return new Promise((resolve, reject) => {
    const socket = net.createConnection({ host: REDIS_HOST, port: REDIS_PORT });
    let buffer = Buffer.alloc(0);
    let done = false;
    socket.setTimeout(5000);
    socket.on("connect", () => socket.write(pipeline.map(encodeResp).join("")));
    socket.on("data", (chunk) => {
      buffer = Buffer.concat([buffer, chunk]);
      try {
        const parsed = parseRespLines(buffer);
        if (parsed.length >= pipeline.length) {
          done = true;
          socket.end();
          resolve(parsed.slice(pipeline.length - commands.length));
        }
      } catch (err) {
        done = true;
        socket.destroy();
        reject(err);
      }
    });
    socket.on("timeout", () => {
      if (!done) {
        done = true;
        socket.destroy();
        reject(new Error("Redis TCP timeout"));
      }
    });
    socket.on("error", (err) => {
      if (!done) {
        done = true;
        reject(err);
      }
    });
  });
}

async function flushBenchRedis() {
  await redisCommands(REDIS_DB, [["FLUSHDB"]]);
}

function httpRequest(method, urlPath, { body, token, headers = {} } = {}) {
  return new Promise((resolve) => {
    const payload = body === undefined ? null : JSON.stringify(body);
    const reqHeaders = { ...headers };
    if (token) reqHeaders["Authorization"] = `Bearer ${token}`;
    if (payload !== null) {
      reqHeaders["Content-Type"] = "application/json";
      reqHeaders["Content-Length"] = Buffer.byteLength(payload);
    }
    const start = process.hrtime.bigint();
    const req = http.request(
      `${BASE_URL}${urlPath}`,
      { method, headers: reqHeaders, agent: AGENT, timeout: 30000 },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => {
          const latencyMs = Number(process.hrtime.bigint() - start) / 1e6;
          const text = Buffer.concat(chunks).toString("utf8");
          resolve({ status: res.statusCode || 0, latencyMs, text });
        });
      },
    );
    req.on("timeout", () => req.destroy(new Error("HTTP timeout")));
    req.on("error", (err) => {
      const latencyMs = Number(process.hrtime.bigint() - start) / 1e6;
      resolve({ status: 0, latencyMs, text: err.message });
    });
    if (payload !== null) req.write(payload);
    req.end();
  });
}

async function apiJson(method, urlPath, opts = {}) {
  const res = await httpRequest(method, urlPath, opts);
  if (res.status < 200 || res.status >= 300) {
    throw new Error(`${method} ${urlPath} failed HTTP ${res.status}: ${res.text.slice(0, 400)}`);
  }
  return res.text ? JSON.parse(res.text) : null;
}

function checkTcpClosed(hostPort) {
  const [host, portStr] = hostPort.split(":");
  const port = Number(portStr);
  return new Promise((resolve) => {
    const socket = net.createConnection({ host, port });
    socket.setTimeout(2000);
    socket.on("connect", () => {
      socket.destroy();
      resolve(false);
    });
    socket.on("timeout", () => {
      socket.destroy();
      resolve(true);
    });
    socket.on("error", () => resolve(true));
  });
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

function isoUtcOffset(hoursFromNow) {
  const d = new Date(Date.now() + hoursFromNow * 3600_000);
  return d.toISOString().slice(0, 19);
}

function summarizeLatencies(results, wallMs) {
  const lats = results.map((r) => r.latencyMs).sort((a, b) => a - b);
  const statuses = {};
  for (const r of results) {
    const k = String(r.status);
    statuses[k] = (statuses[k] || 0) + 1;
  }
  const pct = (p) => {
    if (lats.length === 0) return 0;
    const idx = Math.min(lats.length - 1, Math.ceil((p / 100) * lats.length) - 1);
    return Number(lats[idx].toFixed(2));
  };
  const sum = lats.reduce((a, b) => a + b, 0);
  return {
    count: results.length,
    wallMs: Number(wallMs.toFixed(2)),
    tps: Number(((results.length / wallMs) * 1000).toFixed(2)),
    avgMs: Number((lats.length ? sum / lats.length : 0).toFixed(2)),
    p50Ms: pct(50),
    p95Ms: pct(95),
    p99Ms: pct(99),
    maxMs: Number((lats.length ? lats[lats.length - 1] : 0).toFixed(2)),
    statuses,
  };
}

function diffCounters(before, after) {
  const out = {};
  for (const k of Object.keys(before)) {
    out[k] = (after[k] ?? 0) - (before[k] ?? 0);
  }
  return out;
}

function diffNumbers(before, after) {
  const out = {};
  const keys = new Set([...Object.keys(before || {}), ...Object.keys(after || {})]);
  for (const k of keys) {
    const b = before?.[k];
    const a = after?.[k];
    if (typeof a === "number" && typeof b === "number") {
      out[k] = Number((a - b).toFixed(4));
    } else if (typeof a === "number") {
      out[k] = Number(a.toFixed(4));
    } else {
      out[k] = null;
    }
  }
  return out;
}

async function readActuatorMetric(adminToken, name) {
  const res = await httpRequest("GET", `/actuator/metrics/${name}`, { token: adminToken });
  if (res.status !== 200) return null;
  try {
    const body = JSON.parse(res.text);
    const measurements = {};
    for (const m of body.measurements || []) {
      measurements[m.statistic] = m.value;
    }
    return measurements;
  } catch {
    return null;
  }
}

async function scrapePipelineMetrics(adminToken) {
  const names = [
    "outbox.publish.success",
    "outbox.publish.failure",
    "kafka.consumer.success",
    "kafka.consumer.duplicate",
    "kafka.consumer.dlt",
    "volunteerflow.outbox.relay.batch.published",
    "volunteerflow.outbox.relay.batch.duration",
    "volunteerflow.outbox.relay.batch.size",
  ];
  const values = {};
  for (const name of names) {
    const m = await readActuatorMetric(adminToken, name);
    if (!m) continue;
    if (name.endsWith(".duration") || name.endsWith(".size")) {
      values[`${name}.COUNT`] = m.COUNT ?? null;
      values[`${name}.TOTAL`] = m.TOTAL_TIME ?? m.TOTAL ?? null;
      values[`${name}.MAX`] = m.MAX ?? null;
    } else {
      values[name] = m.COUNT ?? 0;
    }
  }
  return values;
}

async function bootstrapFixture(userCount = 220) {
  const dummyHash = "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";
  const boot = helper("seed-bootstrap-users", DB, dummyHash);
  const adminToken = mintJwt(boot.admin.id, boot.admin.username, "PLATFORM_ADMIN");
  const ownerToken = mintJwt(boot.owner.id, boot.owner.username, "USER");

  const orgRes = await apiJson("POST", "/api/v1/organizations", {
    token: adminToken,
    body: {
      name: `Kafka Bench Org ${MODE}`,
      description: "Isolated real Kafka benchmark org",
      ownerUserId: boot.owner.id,
    },
  });
  const orgId = orgRes.data.id;

  const rolesRes = await apiJson("GET", `/api/v1/organizations/${orgId}/roles`, {
    token: ownerToken,
  });
  const memberRole = rolesRes.data.find((r) => r.builtInType === "MEMBER");
  if (!memberRole) throw new Error("MEMBER role not found");

  const members = helper(
    "seed-users",
    DB,
    String(orgId),
    String(memberRole.id),
    String(userCount),
    dummyHash,
  );
  const memberTokens = members.map((u) => ({
    id: u.id,
    username: u.username,
    token: mintJwt(u.id, u.username, "USER"),
  }));
  return { adminToken, ownerToken, orgId, memberTokens };
}

async function createAndPublishActivity(
  ownerToken,
  orgId,
  title,
  positionSpecs,
  { actQCount = 3, posQCount = 2 } = {},
) {
  const regStart = isoUtcOffset(-1);
  const regEnd = isoUtcOffset(24);
  const freeCancel = isoUtcOffset(20);
  const actStart = isoUtcOffset(25);
  const actEnd = isoUtcOffset(29);
  const actRes = await apiJson("POST", `/api/v1/organizations/${orgId}/activities`, {
    token: ownerToken,
    body: {
      title,
      description: "Real Kafka benchmark activity",
      location: "Main Hall",
      registrationStartAt: regStart,
      registrationEndAt: regEnd,
      freeCancelDeadlineAt: freeCancel,
      activityStartAt: actStart,
      activityEndAt: actEnd,
    },
  });
  const activityId = actRes.data.id;

  const actQuestions = [];
  for (let q = 1; q <= actQCount; q++) {
    const type = q === 1 ? "TEXT" : q === 2 ? "BOOLEAN" : "SINGLE_CHOICE";
    const qRes = await apiJson("POST", `/api/v1/activities/${activityId}/questions`, {
      token: ownerToken,
      body: {
        type,
        title: `Activity Q${q}`,
        required: true,
        options: type === "SINGLE_CHOICE" ? ["A", "B", "C"] : null,
        sortOrder: q,
      },
    });
    actQuestions.push(qRes.data);
  }

  const positions = [];
  for (const spec of positionSpecs) {
    const pRes = await apiJson("POST", `/api/v1/activities/${activityId}/positions`, {
      token: ownerToken,
      body: {
        name: spec.name,
        description: `Kafka bench position ${spec.name}`,
        capacity: spec.capacity,
        registrationMode: "FIRST_COME",
        promotionTimeoutMinutes: 60,
        serviceStartAt: actStart,
        serviceEndAt: actEnd,
        meetingLocation: "Gate 1",
      },
    });
    const posId = pRes.data.id;
    const posQuestions = [];
    for (let q = 1; q <= posQCount; q++) {
      const type = q === 1 ? "TEXT" : "BOOLEAN";
      const pqRes = await apiJson("POST", `/api/v1/positions/${posId}/questions`, {
        token: ownerToken,
        body: {
          type,
          title: `Position ${spec.name} Q${q}`,
          required: true,
          options: null,
          sortOrder: q,
        },
      });
      posQuestions.push(pqRes.data);
    }
    positions.push({ id: posId, capacity: spec.capacity, posQuestions });
  }

  await apiJson("POST", `/api/v1/activities/${activityId}/publication`, { token: ownerToken });
  return {
    activityId,
    title,
    description: "Real Kafka benchmark activity",
    location: "Main Hall",
    registrationEndAt: regEnd,
    freeCancelDeadlineAt: freeCancel,
    activityStartAt: actStart,
    activityEndAt: actEnd,
    actQuestions,
    positions,
  };
}

function buildAnswers(actQuestions, posQuestions) {
  return [
    ...actQuestions.map((q) => ({
      questionScope: "ACTIVITY",
      questionId: q.id,
      answer:
        q.questionType === "BOOLEAN" ? true : q.questionType === "SINGLE_CHOICE" ? "A" : "bench answer",
    })),
    ...posQuestions.map((q) => ({
      questionScope: "POSITION",
      questionId: q.id,
      answer: q.questionType === "BOOLEAN" ? true : "pos answer",
    })),
  ];
}

async function waitUntil(fn, { timeoutMs = 60000, intervalMs = 100, label = "condition" } = {}) {
  const deadline = Date.now() + timeoutMs;
  let lastVal = null;
  while (Date.now() < deadline) {
    lastVal = await fn();
    if (lastVal.done) return lastVal;
    await sleep(intervalMs);
  }
  throw new Error(`Timed out waiting for ${label} after ${timeoutMs}ms; last=${JSON.stringify(lastVal)}`);
}

async function waitGroupZeroLag(timeoutMs = 30000) {
  const topicsCsv = MAIN_TOPICS.join(",");
  return waitUntil(
    async () => {
      const gs = helper("kafka-group-status", BOOTSTRAP, GROUP_ID, topicsCsv);
      return {
        done: gs.state === "Stable" && gs.totalLag === 0 && gs.assignedPartitions >= MAIN_TOPICS.length * 3,
        gs,
      };
    },
    { timeoutMs, intervalMs: 250, label: `group ${GROUP_ID} stable & lag=0` },
  );
}

async function waitDrainAll(afterOutboxId, timeoutMs = 90000) {
  return waitUntil(
    async () => {
      const st = helper("outbox-pipeline-status", DB, String(afterOutboxId), "*");
      return {
        done: st.pending === 0 && st.processing === 0 && st.retry === 0 && st.consumedCount === st.total,
        st,
      };
    },
    { timeoutMs, intervalMs: 200, label: `drain all outbox > ${afterOutboxId}` },
  );
}

async function pollPipelineCompletion(t0Ns, afterOutboxId, eventType, expectedCount, timeoutMs = 120000) {
  let relayWallMs = null;
  let e2eWallMs = null;
  let lastStatus = null;
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const st = helper("outbox-pipeline-status", DB, String(afterOutboxId), eventType);
    lastStatus = st;
    const elapsedMs = Number(process.hrtime.bigint() - t0Ns) / 1e6;
    if (relayWallMs === null && st.published === expectedCount) {
      relayWallMs = Number(elapsedMs.toFixed(2));
    }
    if (
      e2eWallMs === null &&
      st.published === expectedCount &&
      st.consumedCount === expectedCount &&
      st.notificationCount === expectedCount
    ) {
      e2eWallMs = Number(elapsedMs.toFixed(2));
      return { relayWallMs, e2eWallMs, status: st };
    }
    if (st.dead > 0) {
      throw new Error(`Unexpected DEAD outbox rows: ${JSON.stringify(st)}`);
    }
    await sleep(100);
  }
  throw new Error(
    `Timed out waiting for ${expectedCount} ${eventType} events; last=${JSON.stringify(lastStatus)}`,
  );
}

function mean(arr) {
  if (!arr.length) return 0;
  return Number((arr.reduce((a, b) => a + b, 0) / arr.length).toFixed(2));
}

async function runPool(total, concurrency, workerFn) {
  const results = new Array(total);
  let next = 0;
  const workers = Array.from({ length: Math.min(concurrency, total) }, async () => {
    while (true) {
      const idx = next++;
      if (idx >= total) break;
      results[idx] = await workerFn(idx);
    }
  });
  await Promise.all(workers);
  return results;
}

function assertOkStatuses(results, expectedStatus, label) {
  const bad = results.filter((r) => r.status !== expectedStatus);
  if (bad.length > 0) {
    throw new Error(
      `${label}: expected all HTTP ${expectedStatus}, got ${bad.length} failures, sample=${JSON.stringify(bad[0])}`,
    );
  }
}

function aggregateRoundMetrics(rounds) {
  const has = (fn) => rounds.every((r) => typeof fn(r) === "number" && !Number.isNaN(fn(r)));
  const agg = {
    rounds: rounds.length,
    relayWallMsMean: mean(rounds.map((r) => r.relayWallMs)),
    e2eWallMsMean: mean(rounds.map((r) => r.e2eWallMs)),
    relaySpanMsMean: has((r) => r.pipeline.relaySpanMs)
      ? mean(rounds.map((r) => r.pipeline.relaySpanMs))
      : null,
    e2eSpanMsMean: has((r) => r.pipeline.e2eSpanMs)
      ? mean(rounds.map((r) => r.pipeline.e2eSpanMs))
      : null,
    wallRelayTpsMean: mean(rounds.map((r) => r.wallRelayTps)),
    wallE2eTpsMean: mean(rounds.map((r) => r.wallE2eTps)),
    relaySpanTpsMean: has((r) => r.relaySpanTps) ? mean(rounds.map((r) => r.relaySpanTps)) : null,
    e2eSpanTpsMean: has((r) => r.e2eSpanTps) ? mean(rounds.map((r) => r.e2eSpanTps)) : null,
    relayP50MsMean: has((r) => r.pipeline.relayLatencyMs?.p50)
      ? mean(rounds.map((r) => r.pipeline.relayLatencyMs.p50))
      : null,
    relayP95MsMean: has((r) => r.pipeline.relayLatencyMs?.p95)
      ? mean(rounds.map((r) => r.pipeline.relayLatencyMs.p95))
      : null,
    relayP99MsMean: has((r) => r.pipeline.relayLatencyMs?.p99)
      ? mean(rounds.map((r) => r.pipeline.relayLatencyMs.p99))
      : null,
    e2eP50MsMean: has((r) => r.pipeline.e2eLatencyMs?.p50)
      ? mean(rounds.map((r) => r.pipeline.e2eLatencyMs.p50))
      : null,
    e2eP95MsMean: has((r) => r.pipeline.e2eLatencyMs?.p95)
      ? mean(rounds.map((r) => r.pipeline.e2eLatencyMs.p95))
      : null,
    e2eP99MsMean: has((r) => r.pipeline.e2eLatencyMs?.p99)
      ? mean(rounds.map((r) => r.pipeline.e2eLatencyMs.p99))
      : null,
    comInsertMean: mean(rounds.map((r) => r.mysqlDelta.Com_insert || 0)),
    comUpdateMean: mean(rounds.map((r) => r.mysqlDelta.Com_update || 0)),
    comSelectMean: mean(rounds.map((r) => r.mysqlDelta.Com_select || 0)),
    allSameKeySinglePartition: rounds.every((r) => r.pipeline.sameKeySinglePartition),
    allSameKeyOffsetStrictlyIncreasing: rounds.every(
      (r) => r.pipeline.sameKeyOffsetStrictlyIncreasing,
    ),
  };
  if (has((r) => r.http?.tps)) {
    agg.httpWallMsMean = mean(rounds.map((r) => r.http.wallMs));
    agg.httpTpsMean = mean(rounds.map((r) => r.http.tps));
    agg.httpP50MsMean = mean(rounds.map((r) => r.http.p50Ms));
    agg.httpP95MsMean = mean(rounds.map((r) => r.http.p95Ms));
    agg.httpP99MsMean = mean(rounds.map((r) => r.http.p99Ms));
  }
  if (has((r) => r.httpChangeLatencyMs)) {
    agg.httpChangeLatencyMsMean = mean(rounds.map((r) => r.httpChangeLatencyMs));
  }
  return agg;
}

// ==================== Phase: benchmark ====================

async function runBenchmarkPhase() {
  console.error(`[${MODE}] Starting Kafka E2E benchmark on port=${PORT} db=${DB} bootstrap=${BOOTSTRAP}`);
  const { adminToken, ownerToken, orgId, memberTokens } = await bootstrapFixture(220);
  const output = {
    mode: MODE,
    port: PORT,
    db: DB,
    redisDb: REDIS_DB,
    bootstrap: BOOTSTRAP,
    groupId: GROUP_ID,
    topics: {
      activity: ACTIVITY_TOPIC,
      registration: REGISTRATION_TOPIC,
      checkin: CHECKIN_TOPIC || null,
    },
    kafkaCluster: helper("kafka-check", BOOTSTRAP),
    scenarios: {},
  };

  // Warmup / Consumer Readiness Probe
  const probeBase = helper("outbox-max-id", DB);
  const probeAct = await createAndPublishActivity(
    ownerToken,
    orgId,
    "Probe Activity",
    [{ name: "Pos1", capacity: 10 }],
    { actQCount: 1, posQCount: 0 },
  );
  const probeReg = await httpRequest("POST", `/api/v1/activities/${probeAct.activityId}/registrations`, {
    token: memberTokens[219].token,
    body: {
      positionId: probeAct.positions[0].id,
      answers: buildAnswers(probeAct.actQuestions, probeAct.positions[0].posQuestions),
    },
  });
  if (probeReg.status !== 201) {
    throw new Error(`Probe registration failed HTTP ${probeReg.status}: ${probeReg.text}`);
  }
  await waitDrainAll(probeBase.maxOutboxId, 60000);
  const probeGroup = await waitGroupZeroLag(30000);
  const probeCheck = helper("outbox-pipeline-status", DB, String(probeBase.maxOutboxId), "registration.submitted.v1");
  if (probeCheck.published !== 1 || probeCheck.consumedCount !== 1 || probeCheck.notificationCount !== 1) {
    throw new Error(`Probe pipeline invariant failed: ${JSON.stringify(probeCheck)}`);
  }
  output.readinessProbe = { group: probeGroup.gs, pipeline: probeCheck };
  console.error(`[${MODE}] Consumer readiness probe passed.`);

  // -------- Scenario K1: 4 activities × 50 concurrent registrations (200 total, 4 keys) --------
  const k1Activities = [];
  const k1SetupBase = helper("outbox-max-id", DB);
  for (let r = 0; r < 4; r++) {
    const acts = [];
    for (let a = 0; a < 4; a++) {
      acts.push(
        await createAndPublishActivity(
          ownerToken,
          orgId,
          `K1 R${r} A${a}`,
          [{ name: "Pos1", capacity: 20 }],
          { actQCount: 3, posQCount: 2 },
        ),
      );
    }
    k1Activities.push(acts);
  }
  await waitDrainAll(k1SetupBase.maxOutboxId, 60000);
  await waitGroupZeroLag(30000);

  const k1Rounds = [];
  for (let r = 0; r < 4; r++) {
    const acts = k1Activities[r];
    await flushBenchRedis();
    for (const a of acts) {
      await httpRequest("GET", `/api/v1/activities/${a.activityId}`, { token: memberTokens[0].token });
      await httpRequest(
        "GET",
        `/api/v1/activities/${a.activityId}/registration-form?positionId=${a.positions[0].id}`,
        { token: memberTokens[0].token },
      );
    }
    const base = helper("outbox-max-id", DB);
    const cBefore = helper("mysql-counters");
    const mBefore = await scrapePipelineMetrics(adminToken);

    const t0 = process.hrtime.bigint();
    const httpTasks = memberTokens.slice(0, 200).map((m, idx) => {
      const a = acts[idx % 4];
      const pos = a.positions[0];
      return httpRequest("POST", `/api/v1/activities/${a.activityId}/registrations`, {
        token: m.token,
        body: { positionId: pos.id, answers: buildAnswers(a.actQuestions, pos.posQuestions) },
      });
    });
    const httpResults = await Promise.all(httpTasks);
    const httpWallMs = Number(process.hrtime.bigint() - t0) / 1e6;
    assertOkStatuses(httpResults, 201, `K1 round ${r}`);

    const done = await pollPipelineCompletion(t0, base.maxOutboxId, "registration.submitted.v1", 200, 120000);
    await waitGroupZeroLag(30000);

    const cAfter = helper("mysql-counters");
    const mAfter = await scrapePipelineMetrics(adminToken);
    const regChecks = acts.map((a) => helper("verify-registration", DB, String(a.activityId)));
    if (!regChecks.every((c) => c.passed)) {
      throw new Error(`K1 round ${r} registration invariant failed: ${JSON.stringify(regChecks)}`);
    }

    // Verify notification API for 5 sampled users
    let notifApiChecksPassed = 0;
    for (const idx of [0, 49, 99, 149, 199]) {
      const nr = await apiJson("GET", "/api/v1/users/me/notifications?size=20", {
        token: memberTokens[idx].token,
      });
      const ur = await apiJson("GET", "/api/v1/users/me/notifications/unread-count", {
        token: memberTokens[idx].token,
      });
      if ((nr.data?.items?.length || 0) >= 1 && (ur.data?.unreadCount ?? ur.data) >= 1) {
        notifApiChecksPassed++;
      }
    }

    const roundObj = {
      round: r,
      http: summarizeLatencies(httpResults, httpWallMs),
      relayWallMs: done.relayWallMs,
      e2eWallMs: done.e2eWallMs,
      wallRelayTps: Number(((200 / done.relayWallMs) * 1000).toFixed(2)),
      wallE2eTps: Number(((200 / done.e2eWallMs) * 1000).toFixed(2)),
      relaySpanTps: done.status.relaySpanMs
        ? Number(((200 / done.status.relaySpanMs) * 1000).toFixed(2))
        : null,
      e2eSpanTps: done.status.e2eSpanMs
        ? Number(((200 / done.status.e2eSpanMs) * 1000).toFixed(2))
        : null,
      pipeline: done.status,
      mysqlDelta: diffCounters(cBefore, cAfter),
      actuatorDelta: diffNumbers(mBefore, mAfter),
      registrationChecks: regChecks,
      notifApiChecksPassed,
    };
    console.error(
      `[${MODE}] K1 r=${r}${r === 0 ? " (warmup)" : ""}: http=${roundObj.http.wallMs}ms relay=${roundObj.relayWallMs}ms e2e=${roundObj.e2eWallMs}ms spanRelayTps=${roundObj.relaySpanTps} sameKeySinglePart=${done.status.sameKeySinglePartition}`,
    );
    if (r > 0) k1Rounds.push(roundObj);
  }
  output.scenarios.k1_multiActivityRegistration200 = {
    rounds: k1Rounds,
    summary: aggregateRoundMetrics(k1Rounds),
  };

  // -------- Scenario K2: 10 activities × 50 members concurrent change burst (500 events, 10 keys) --------
  const k2SetupBase = helper("outbox-max-id", DB);
  const k2Activities = [];
  for (let i = 0; i < 10; i++) {
    k2Activities.push(
      await createAndPublishActivity(
        ownerToken,
        orgId,
        `K2 Burst Act ${i}`,
        [{ name: "Pos1", capacity: 60 }],
        { actQCount: 1, posQCount: 0 },
      ),
    );
  }
  const k2Pairs = [];
  for (const a of k2Activities) {
    for (let u = 0; u < 50; u++) {
      k2Pairs.push({ a, u: memberTokens[u] });
    }
  }
  const k2SetupRes = await runPool(k2Pairs.length, 25, (idx) => {
    const { a, u } = k2Pairs[idx];
    return httpRequest("POST", `/api/v1/activities/${a.activityId}/registrations`, {
      token: u.token,
      body: {
        positionId: a.positions[0].id,
        answers: buildAnswers(a.actQuestions, a.positions[0].posQuestions),
      },
    });
  });
  assertOkStatuses(k2SetupRes, 201, "K2 setup registrations");
  console.error(`[${MODE}] K2 setup: 500 registrations created, draining...`);
  await waitDrainAll(k2SetupBase.maxOutboxId, 120000);
  await waitGroupZeroLag(30000);

  const k2Rounds = [];
  for (let r = 0; r < 4; r++) {
    const base = helper("outbox-max-id", DB);
    const cBefore = helper("mysql-counters");
    const mBefore = await scrapePipelineMetrics(adminToken);

    const t0 = process.hrtime.bigint();
    const changeTasks = k2Activities.map((a) =>
      httpRequest("POST", `/api/v1/activities/${a.activityId}/changes`, {
        token: ownerToken,
        body: {
          title: a.title,
          description: a.description,
          location: `K2 Hall Round ${r}`,
          registrationEndAt: a.registrationEndAt,
          freeCancelDeadlineAt: a.freeCancelDeadlineAt,
          activityStartAt: a.activityStartAt,
          activityEndAt: a.activityEndAt,
          reason: `K2 burst drain round ${r}`,
        },
      }),
    );
    const changeRes = await Promise.all(changeTasks);
    const httpWallMs = Number(process.hrtime.bigint() - t0) / 1e6;
    assertOkStatuses(changeRes, 200, `K2 round ${r} changes`);
    for (const cr of changeRes) {
      const parsed = JSON.parse(cr.text);
      if (parsed.data?.notifiedRecipients !== 50) {
        throw new Error(`K2 expected notifiedRecipients=50, got ${cr.text.slice(0, 200)}`);
      }
    }

    const done = await pollPipelineCompletion(t0, base.maxOutboxId, "activity.changed.v1", 500, 180000);
    await waitGroupZeroLag(30000);

    const cAfter = helper("mysql-counters");
    const mAfter = await scrapePipelineMetrics(adminToken);

    const roundObj = {
      round: r,
      http: summarizeLatencies(changeRes, httpWallMs),
      relayWallMs: done.relayWallMs,
      e2eWallMs: done.e2eWallMs,
      wallRelayTps: Number(((500 / done.relayWallMs) * 1000).toFixed(2)),
      wallE2eTps: Number(((500 / done.e2eWallMs) * 1000).toFixed(2)),
      relaySpanTps: done.status.relaySpanMs
        ? Number(((500 / done.status.relaySpanMs) * 1000).toFixed(2))
        : null,
      e2eSpanTps: done.status.e2eSpanMs
        ? Number(((500 / done.status.e2eSpanMs) * 1000).toFixed(2))
        : null,
      pipeline: done.status,
      mysqlDelta: diffCounters(cBefore, cAfter),
      actuatorDelta: diffNumbers(mBefore, mAfter),
    };
    console.error(
      `[${MODE}] K2 r=${r}${r === 0 ? " (warmup)" : ""}: http=${roundObj.http.wallMs}ms relay=${roundObj.relayWallMs}ms e2e=${roundObj.e2eWallMs}ms spanRelayTps=${roundObj.relaySpanTps} spanE2eTps=${roundObj.e2eSpanTps} comInsert=${roundObj.mysqlDelta.Com_insert} comUpdate=${roundObj.mysqlDelta.Com_update}`,
    );
    if (r > 0) k2Rounds.push(roundObj);
  }
  output.scenarios.k2_burstActivityChange500 = {
    rounds: k2Rounds,
    summary: aggregateRoundMetrics(k2Rounds),
  };

  // -------- Scenario K3: Single activity 200-user fan-out (same key strict order) --------
  const k3SetupBase = helper("outbox-max-id", DB);
  const k3Act = await createAndPublishActivity(
    ownerToken,
    orgId,
    "K3 Fanout Act",
    [{ name: "Pos1", capacity: 200 }],
    { actQCount: 1, posQCount: 0 },
  );
  const k3SetupRes = await runPool(200, 25, (idx) =>
    httpRequest("POST", `/api/v1/activities/${k3Act.activityId}/registrations`, {
      token: memberTokens[idx].token,
      body: {
        positionId: k3Act.positions[0].id,
        answers: buildAnswers(k3Act.actQuestions, k3Act.positions[0].posQuestions),
      },
    }),
  );
  assertOkStatuses(k3SetupRes, 201, "K3 setup registrations");
  console.error(`[${MODE}] K3 setup: 200 registrations created, draining...`);
  await waitDrainAll(k3SetupBase.maxOutboxId, 120000);
  await waitGroupZeroLag(30000);

  const k3Rounds = [];
  for (let r = 0; r < 4; r++) {
    const base = helper("outbox-max-id", DB);
    const cBefore = helper("mysql-counters");
    const mBefore = await scrapePipelineMetrics(adminToken);

    const t0 = process.hrtime.bigint();
    const changeRes = await httpRequest("POST", `/api/v1/activities/${k3Act.activityId}/changes`, {
      token: ownerToken,
      body: {
        title: k3Act.title,
        description: k3Act.description,
        location: `K3 Hall Round ${r}`,
        registrationEndAt: k3Act.registrationEndAt,
        freeCancelDeadlineAt: k3Act.freeCancelDeadlineAt,
        activityStartAt: k3Act.activityStartAt,
        activityEndAt: k3Act.activityEndAt,
        reason: `K3 same-key fanout round ${r}`,
      },
    });
    if (changeRes.status !== 200) {
      throw new Error(`K3 round ${r} change failed HTTP ${changeRes.status}: ${changeRes.text}`);
    }
    const parsed = JSON.parse(changeRes.text);
    if (parsed.data?.notifiedRecipients !== 200) {
      throw new Error(`K3 expected notifiedRecipients=200, got ${changeRes.text.slice(0, 200)}`);
    }

    const done = await pollPipelineCompletion(t0, base.maxOutboxId, "activity.changed.v1", 200, 120000);
    await waitGroupZeroLag(30000);

    const cAfter = helper("mysql-counters");
    const mAfter = await scrapePipelineMetrics(adminToken);

    if (
      done.status.distinctKeys !== 1 ||
      done.status.distinctPartitions !== 1 ||
      !done.status.sameKeySinglePartition ||
      !done.status.sameKeyOffsetStrictlyIncreasing
    ) {
      throw new Error(`K3 ordering invariant failed: ${JSON.stringify(done.status)}`);
    }

    const roundObj = {
      round: r,
      httpChangeLatencyMs: Number(changeRes.latencyMs.toFixed(2)),
      relayWallMs: done.relayWallMs,
      e2eWallMs: done.e2eWallMs,
      wallRelayTps: Number(((200 / done.relayWallMs) * 1000).toFixed(2)),
      wallE2eTps: Number(((200 / done.e2eWallMs) * 1000).toFixed(2)),
      relaySpanTps: done.status.relaySpanMs
        ? Number(((200 / done.status.relaySpanMs) * 1000).toFixed(2))
        : null,
      e2eSpanTps: done.status.e2eSpanMs
        ? Number(((200 / done.status.e2eSpanMs) * 1000).toFixed(2))
        : null,
      pipeline: done.status,
      mysqlDelta: diffCounters(cBefore, cAfter),
      actuatorDelta: diffNumbers(mBefore, mAfter),
    };
    console.error(
      `[${MODE}] K3 r=${r}${r === 0 ? " (warmup)" : ""}: http=${roundObj.httpChangeLatencyMs}ms relay=${roundObj.relayWallMs}ms e2e=${roundObj.e2eWallMs}ms spanRelayTps=${roundObj.relaySpanTps} distinctPart=${done.status.distinctPartitions} comInsert=${roundObj.mysqlDelta.Com_insert}`,
    );
    if (r > 0) k3Rounds.push(roundObj);
  }
  output.scenarios.k3_singleKeyFanout200 = {
    rounds: k3Rounds,
    summary: aggregateRoundMetrics(k3Rounds),
  };

  if (MODE === "after") {
    // -------- Scenario K4: Duplicate replay idempotency (50 published registration events) --------
    const k4Base = helper("outbox-max-id", DB);
    const k4MBefore = await scrapePipelineMetrics(adminToken);
    const replay = helper("kafka-replay-outbox", BOOTSTRAP, DB, "registration.submitted.v1", "50");
    if (replay.replayed !== 50) {
      throw new Error(`K4 expected 50 replayed events, got ${JSON.stringify(replay)}`);
    }
    const k4DupWait = await waitUntil(
      async () => {
        const m = await scrapePipelineMetrics(adminToken);
        const dupDelta = (m["kafka.consumer.duplicate"] ?? 0) - (k4MBefore["kafka.consumer.duplicate"] ?? 0);
        return { done: dupDelta >= 50, dupDelta, m };
      },
      { timeoutMs: 45000, intervalMs: 250, label: "K4 duplicate counter +50" },
    );
    await waitGroupZeroLag(30000);
    const k4After = helper("outbox-max-id", DB);
    const k4MAfter = await scrapePipelineMetrics(adminToken);
    const k4Result = {
      replayed: replay.replayed,
      topic: replay.topic,
      duplicateCounterDelta: (k4MAfter["kafka.consumer.duplicate"] ?? 0) - (k4MBefore["kafka.consumer.duplicate"] ?? 0),
      consumerSuccessDelta: (k4MAfter["kafka.consumer.success"] ?? 0) - (k4MBefore["kafka.consumer.success"] ?? 0),
      consumedTableDelta: k4After.consumedTotal - k4Base.consumedTotal,
      notificationTableDelta: k4After.notificationTotal - k4Base.notificationTotal,
      passed:
        k4DupWait.dupDelta === 50 &&
        (k4MAfter["kafka.consumer.success"] ?? 0) === (k4MBefore["kafka.consumer.success"] ?? 0) &&
        k4After.consumedTotal === k4Base.consumedTotal &&
        k4After.notificationTotal === k4Base.notificationTotal,
    };
    if (!k4Result.passed) {
      throw new Error(`K4 idempotency failed: ${JSON.stringify(k4Result)}`);
    }
    output.scenarios.k4_duplicateReplayIdempotency50 = k4Result;
    console.error(`[${MODE}] K4 passed: dup=+${k4Result.duplicateCounterDelta}, notifDelta=${k4Result.notificationTableDelta}`);

    // -------- Scenario K5: Malformed event backoff retry -> DLT isolation + sentinel pass --------
    const k5SetupBase = helper("outbox-max-id", DB);
    const k5Act = await createAndPublishActivity(
      ownerToken,
      orgId,
      "K5 DLT Test Act",
      [{ name: "Pos1", capacity: 10 }],
      { actQCount: 1, posQCount: 0 },
    );
    await waitDrainAll(k5SetupBase.maxOutboxId, 60000);
    await waitGroupZeroLag(30000);

    const k5Base = helper("outbox-max-id", DB);
    const k5MBefore = await scrapePipelineMetrics(adminToken);
    const poisonKey = `${orgId}:${k5Act.activityId}`;
    const t0 = process.hrtime.bigint();
    const poisonSent = helper("kafka-send-raw", BOOTSTRAP, REGISTRATION_TOPIC, poisonKey, '{"broken":true}');
    const sentinelRes = await httpRequest("POST", `/api/v1/activities/${k5Act.activityId}/registrations`, {
      token: memberTokens[218].token,
      body: {
        positionId: k5Act.positions[0].id,
        answers: buildAnswers(k5Act.actQuestions, k5Act.positions[0].posQuestions),
      },
    });
    if (sentinelRes.status !== 201) {
      throw new Error(`K5 sentinel registration failed HTTP ${sentinelRes.status}: ${sentinelRes.text}`);
    }

    await waitUntil(
      async () => {
        const m = await scrapePipelineMetrics(adminToken);
        const dltDelta = (m["kafka.consumer.dlt"] ?? 0) - (k5MBefore["kafka.consumer.dlt"] ?? 0);
        const st = helper("outbox-pipeline-status", DB, String(k5Base.maxOutboxId), "registration.submitted.v1");
        return {
          done: dltDelta >= 1 && st.published === 1 && st.consumedCount === 1 && st.notificationCount === 1,
          dltDelta,
          st,
        };
      },
      { timeoutMs: 60000, intervalMs: 300, label: "K5 DLT + sentinel completion" },
    );
    const k5TotalMs = Number((Number(process.hrtime.bigint() - t0) / 1e6).toFixed(2));
    await waitGroupZeroLag(30000);
    const dltRead = helper("kafka-read-dlt", BOOTSTRAP, `${REGISTRATION_TOPIC}.DLT`, "5");
    const k5MAfter = await scrapePipelineMetrics(adminToken);
    const k5Status = helper("outbox-pipeline-status", DB, String(k5Base.maxOutboxId), "registration.submitted.v1");

    const matchingDlt = dltRead.records.find(
      (rec) =>
        rec.headers?.["source-topic"] === REGISTRATION_TOPIC &&
        Number(rec.headers?.["source-partition"]) === poisonSent.partition &&
        Number(rec.headers?.["source-offset"]) === poisonSent.offset &&
        rec.headers?.["error-category"] === "INVALID_EVENT_CONTRACT",
    );

    const k5Result = {
      poisonSent,
      dltTopic: `${REGISTRATION_TOPIC}.DLT`,
      dltCounterDelta: (k5MAfter["kafka.consumer.dlt"] ?? 0) - (k5MBefore["kafka.consumer.dlt"] ?? 0),
      dltRecordCount: dltRead.count,
      matchingDltRecord: matchingDlt || null,
      sentinelPipeline: k5Status,
      retryAndIsolationTotalMs: k5TotalMs,
      passed:
        Boolean(matchingDlt) &&
        (k5MAfter["kafka.consumer.dlt"] ?? 0) - (k5MBefore["kafka.consumer.dlt"] ?? 0) === 1 &&
        k5Status.consumedCount === 1 &&
        k5Status.notificationCount === 1,
    };
    if (!k5Result.passed) {
      throw new Error(`K5 DLT isolation failed: ${JSON.stringify(k5Result)}`);
    }
    output.scenarios.k5_malformedDltIsolation = k5Result;
    console.error(`[${MODE}] K5 passed: dlt=+${k5Result.dltCounterDelta} totalMs=${k5TotalMs}ms`);
  }

  fs.mkdirSync(path.dirname(OUT_PATH), { recursive: true });
  fs.writeFileSync(OUT_PATH, JSON.stringify(output, null, 2));
  console.log(JSON.stringify({ ok: true, mode: MODE, phase: PHASE, out: OUT_PATH }));
}

// ==================== Phase: outage-prepare ====================

async function runOutagePrepareReuse() {
  console.error("[after] Preparing Scenario K6 (reusing existing benchmark users 910000000000000000..320)...");
  const adminId = "910000000000000000";
  const ownerId = "910000000000000001";
  const adminToken = mintJwt(adminId, "bench_admin", "PLATFORM_ADMIN");
  const ownerToken = mintJwt(ownerId, "bench_owner", "USER");

  const orgRes = await apiJson("POST", "/api/v1/organizations", {
    token: adminToken,
    body: {
      name: "Kafka Bench Outage Org",
      description: "Isolated K6 outage & recovery org",
      ownerUserId: ownerId,
    },
  });
  const orgId = orgRes.data.id;

  const invRes = await apiJson("POST", `/api/v1/organizations/${orgId}/invitations`, {
    token: ownerToken,
    body: { maxUses: 20, expiresAt: new Date(Date.now() + 24 * 3600_000).toISOString() },
  });
  const inviteCode = invRes.data.code || invRes.data.invitationCode || invRes.data.rawCode;
  if (!inviteCode) {
    throw new Error(`Invitation code missing in response: ${JSON.stringify(invRes.data)}`);
  }

  // Join 11 dedicated members (bench_u201..bench_u211) via real invitation API
  const outageUsers = [];
  for (let i = 201; i <= 211; i++) {
    const uid = String(910000000000000100n + BigInt(i));
    const uname = `bench_u${String(i).padStart(3, "0")}`;
    const token = mintJwt(uid, uname, "USER");
    await apiJson("POST", "/api/v1/organization-memberships", {
      token,
      body: { code: inviteCode },
    });
    outageUsers.push({ id: uid, username: uname, token });
  }

  const base = helper("outbox-max-id", DB);
  const act = await createAndPublishActivity(
    ownerToken,
    orgId,
    "K6 Outage Test Act",
    [{ name: "Pos1", capacity: 20 }],
    { actQCount: 1, posQCount: 0 },
  );
  // Drain 1 baseline registration so eventPipeline health is guaranteed UP before stopping Kafka
  const baselineReg = await httpRequest("POST", `/api/v1/activities/${act.activityId}/registrations`, {
    token: outageUsers[10].token,
    body: {
      positionId: act.positions[0].id,
      answers: buildAnswers(act.actQuestions, act.positions[0].posQuestions),
    },
  });
  if (baselineReg.status !== 201) {
    throw new Error(`K6 baseline registration failed HTTP ${baselineReg.status}: ${baselineReg.text}`);
  }
  await waitDrainAll(base.maxOutboxId, 60000);
  await waitGroupZeroLag(30000);

  const epHealth = await httpRequest("GET", "/actuator/health/event-pipeline", { token: adminToken });
  const readiness = await httpRequest("GET", "/actuator/health/readiness");
  if (epHealth.status !== 200 || readiness.status !== 200) {
    throw new Error(`K6 prepare health check failed: ep=${epHealth.status} ${epHealth.text}, ready=${readiness.status}`);
  }

  const state = {
    orgId,
    activityId: act.activityId,
    positionId: act.positions[0].id,
    actQuestions: act.actQuestions,
    posQuestions: act.positions[0].posQuestions,
    adminId,
    ownerId,
    outageUsers: outageUsers.slice(0, 10).map((u) => ({ id: u.id, username: u.username })),
    baselineHealthBefore: {
      readinessStatus: readiness.status,
      readinessBody: JSON.parse(readiness.text),
      eventPipelineStatus: epHealth.status,
      eventPipelineBody: JSON.parse(epHealth.text),
    },
  };
  fs.mkdirSync(path.dirname(STATE_PATH), { recursive: true });
  fs.writeFileSync(STATE_PATH, JSON.stringify(state, null, 2));
  console.log(JSON.stringify({ ok: true, phase: PHASE, state: STATE_PATH, activityId: act.activityId }));
}

// ==================== Phase: outage-verify-down ====================

async function runOutageVerifyDown() {
  const state = JSON.parse(fs.readFileSync(STATE_PATH, "utf8"));
  const adminToken = mintJwt(state.adminId, "bench_admin", "PLATFORM_ADMIN");

  const brokerDown = await checkTcpClosed(BOOTSTRAP);
  if (!brokerDown) {
    throw new Error(`Broker ${BOOTSTRAP} is still reachable! Please stop vf-bench-kafka first.`);
  }

  const readiness = await httpRequest("GET", "/actuator/health/readiness");
  if (readiness.status !== 200) {
    throw new Error(`Core readiness failed while Kafka down: HTTP ${readiness.status} ${readiness.text}`);
  }

  const base = helper("outbox-max-id", DB);
  const failBefore = (await readActuatorMetric(adminToken, "outbox.publish.failure"))?.COUNT ?? 0;

  const t0 = process.hrtime.bigint();
  const regs = await Promise.all(
    state.outageUsers.map((u) =>
      httpRequest("POST", `/api/v1/activities/${state.activityId}/registrations`, {
        token: mintJwt(u.id, u.username, "USER"),
        body: {
          positionId: state.positionId,
          answers: buildAnswers(state.actQuestions, state.posQuestions),
        },
      }),
    ),
  );
  const httpWallMs = Number(process.hrtime.bigint() - t0) / 1e6;
  assertOkStatuses(regs, 201, "K6 registrations during broker outage");

  const outboxWait = await waitUntil(
    async () => {
      const st = helper("outbox-pipeline-status", DB, String(base.maxOutboxId), "registration.submitted.v1");
      const failNow = (await readActuatorMetric(adminToken, "outbox.publish.failure"))?.COUNT ?? 0;
      const done =
        st.total === 10 &&
        st.retry === 10 &&
        st.retryAttemptedCount === 10 &&
        st.brokerFailedErrorCount === 10 &&
        st.consumedCount === 0 &&
        st.notificationCount === 0 &&
        failNow > failBefore;
      return { done, st, failNow };
    },
    { timeoutMs: 45000, intervalMs: 500, label: "K6 10 outbox rows marked RETRY during outage" },
  );

  const epHealth = await httpRequest("GET", "/actuator/health/event-pipeline", { token: adminToken });
  const readinessAfter = await httpRequest("GET", "/actuator/health/readiness");

  const outageEvidence = {
    verifiedAt: new Date().toISOString(),
    brokerTcpUnreachable: true,
    http: summarizeLatencies(regs, httpWallMs),
    readinessDuringOutage: { status: readinessAfter.status, body: JSON.parse(readinessAfter.text) },
    eventPipelineDuringOutage: { status: epHealth.status, body: JSON.parse(epHealth.text) },
    publishFailureMetricBefore: failBefore,
    publishFailureMetricAfter: outboxWait.failNow,
    publishFailureDelta: outboxWait.failNow - failBefore,
    outboxDuringOutage: outboxWait.st,
    eventIds: outboxWait.st.eventIds,
  };
  if (epHealth.status !== 503 || readinessAfter.status !== 200) {
    throw new Error(`K6 outage health mismatch: ep=${epHealth.status}, readiness=${readinessAfter.status}`);
  }
  if (!outageEvidence.eventIds || outageEvidence.eventIds.length !== 10) {
    throw new Error(`K6 missing 10 eventIds: ${JSON.stringify(outageEvidence.outboxDuringOutage)}`);
  }

  state.outage = outageEvidence;
  fs.writeFileSync(STATE_PATH, JSON.stringify(state, null, 2));
  console.log(JSON.stringify({ ok: true, phase: PHASE, passed: true, outage: outageEvidence }));
}

// ==================== Phase: outage-verify-recover ====================

async function runOutageVerifyRecover() {
  const state = JSON.parse(fs.readFileSync(STATE_PATH, "utf8"));
  const adminToken = mintJwt(state.adminId, "bench_admin", "PLATFORM_ADMIN");
  const eventIds = state.outage?.eventIds;
  if (!eventIds || eventIds.length !== 10) {
    throw new Error("Missing outage eventIds in state file");
  }
  const eventIdsCsv = eventIds.join(",");

  const check = helper("kafka-check", BOOTSTRAP);
  if (!check.ok) {
    throw new Error(`Kafka ${BOOTSTRAP} not reachable yet: ${JSON.stringify(check)}`);
  }

  const t0 = process.hrtime.bigint();
  const recovered = await waitUntil(
    async () => {
      const ev = helper("outbox-events-by-ids", DB, eventIdsCsv);
      const ep = await httpRequest("GET", "/actuator/health/event-pipeline", { token: adminToken });
      const done =
        ev.published === 10 &&
        ev.consumedCount === 10 &&
        ev.notificationCount === 10 &&
        ep.status === 200;
      return { done, ev, epStatus: ep.status, epBody: ep.text };
    },
    { timeoutMs: 180000, intervalMs: 500, label: "K6 recovery of 10 RETRY events" },
  );
  const recoveryWallMs = Number((Number(process.hrtime.bigint() - t0) / 1e6).toFixed(2));
  const groupAfterRecover = await waitGroupZeroLag(30000);

  // Replay the 10 recovered eventIds to verify duplicate-after-recovery idempotency
  const dupBefore = (await readActuatorMetric(adminToken, "kafka.consumer.duplicate"))?.COUNT ?? 0;
  const succBefore = (await readActuatorMetric(adminToken, "kafka.consumer.success"))?.COUNT ?? 0;
  const replay = helper("kafka-replay-event-ids", BOOTSTRAP, DB, eventIdsCsv);
  await waitUntil(
    async () => {
      const dupNow = (await readActuatorMetric(adminToken, "kafka.consumer.duplicate"))?.COUNT ?? 0;
      return { done: dupNow - dupBefore >= 10, dupDelta: dupNow - dupBefore };
    },
    { timeoutMs: 45000, intervalMs: 250, label: "K6 replay duplicate +10" },
  );
  await waitGroupZeroLag(30000);
  const evAfterReplay = helper("outbox-events-by-ids", DB, eventIdsCsv);
  const dupAfter = (await readActuatorMetric(adminToken, "kafka.consumer.duplicate"))?.COUNT ?? 0;
  const succAfter = (await readActuatorMetric(adminToken, "kafka.consumer.success"))?.COUNT ?? 0;

  const result = {
    baselineHealthBefore: state.baselineHealthBefore,
    outage: state.outage,
    recovery: {
      recoveryWallMs,
      eventPipelineAfterRecover: { status: recovered.epStatus, body: JSON.parse(recovered.epBody) },
      groupAfterRecover: groupAfterRecover.gs,
      outboxAfterRecover: recovered.ev,
    },
    replayAfterRecovery: {
      replayed: replay.replayed,
      duplicateCounterDelta: dupAfter - dupBefore,
      consumerSuccessDelta: succAfter - succBefore,
      consumedCount: evAfterReplay.consumedCount,
      notificationCount: evAfterReplay.notificationCount,
    },
    passed:
      recovered.ev.published === 10 &&
      recovered.ev.consumedCount === 10 &&
      recovered.ev.notificationCount === 10 &&
      evAfterReplay.consumedCount === 10 &&
      evAfterReplay.notificationCount === 10 &&
      dupAfter - dupBefore === 10 &&
      succAfter === succBefore,
  };

  if (!result.passed) {
    throw new Error(`K6 recovery verification failed: ${JSON.stringify(result)}`);
  }

  fs.mkdirSync(path.dirname(OUT_PATH), { recursive: true });
  fs.writeFileSync(OUT_PATH, JSON.stringify(result, null, 2));
  console.log(JSON.stringify({ ok: true, phase: PHASE, passed: true, out: OUT_PATH, recoveryWallMs }));
}

// ==================== Main ====================

(async () => {
  if (PHASE === "benchmark") {
    await runBenchmarkPhase();
  } else if (PHASE === "outage-prepare") {
    await runOutagePrepareReuse();
  } else if (PHASE === "outage-verify-down") {
    await runOutageVerifyDown();
  } else if (PHASE === "outage-verify-recover") {
    await runOutageVerifyRecover();
  }
})().catch((err) => {
  console.error(err.stack || err.message || String(err));
  process.exit(1);
});
