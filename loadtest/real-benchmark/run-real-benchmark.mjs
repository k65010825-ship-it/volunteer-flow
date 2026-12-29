import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import path from "node:path";
import { execFileSync } from "node:child_process";

const args = parseArgs(process.argv.slice(2));
const MODE = args.mode; // "before" | "after"
const PHASE = args.phase; // "throughput" | "ratelimit"
const PORT = Number(args.port);
const DB = args.db;
const REDIS_DB = Number(args["redis-db"]);
const JWT_SECRET_B64 = args["jwt-secret"];
const OUT_PATH = args.out;
const MYSQL_JAR = args["mysql-jar"];
const REDIS_HOST = args["redis-host"] || "192.168.40.144";
const REDIS_PORT = Number(args["redis-port"] || 6379);

if (!["before", "after"].includes(MODE)) throw new Error("Invalid --mode");
if (!["throughput", "ratelimit"].includes(PHASE)) throw new Error("Invalid --phase");
if (!/^volunteer_flow_bench_[a-z0-9_]+$/.test(DB)) {
  throw new Error(`Refusing non-benchmark DB: ${DB}`);
}
if (REDIS_DB !== 3 && REDIS_DB !== 4) {
  throw new Error(`Refusing non-benchmark Redis DB: ${REDIS_DB} (only 3 or 4 allowed)`);
}

const REDIS_PASSWORD = readRedisPassword("backend/config/application-local.yml");
const AGENT = new http.Agent({ keepAlive: true, maxSockets: 256, maxFreeSockets: 256 });
const BASE_URL = `http://127.0.0.1:${PORT}`;
const HELPER_PATH = path.resolve("loadtest/real-benchmark/RealBenchmarkDbHelper.java");
// Valid BCrypt hash of "BenchPass!2026" (cost 10) is generated or obtained via register endpoint below.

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

function dbHelper(...helperArgs) {
  const stdout = execFileSync("java", ["-cp", MYSQL_JAR, HELPER_PATH, ...helperArgs], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  });
  return JSON.parse(stdout.trim());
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
  // Sufficient parser for simple strings (+), errors (-), integers (:), bulk strings ($), arrays (*)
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
    if (String(c[0]).toUpperCase() === "FLUSHDB" && dbIndex !== 3 && dbIndex !== 4) {
      throw new Error("FLUSHDB forbidden outside DB 3/4");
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
    socket.on("connect", () => {
      socket.write(pipeline.map(encodeResp).join(""));
    });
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
      { method, headers: reqHeaders, agent: AGENT, timeout: 15000 },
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
    req.on("timeout", () => {
      req.destroy(new Error("HTTP timeout"));
    });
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

async function scrapeCacheMetrics(adminToken) {
  const res = await httpRequest("GET", "/actuator/prometheus", { token: adminToken });
  if (res.status !== 200) return null;
  const counts = {};
  for (const line of res.text.split("\n")) {
    if (!line.startsWith("volunteerflow_cache_requests_total{")) continue;
    const m = line.match(/cache="([^"]+)".*result="([^"]+)"\}\s+([0-9.eE+-]+)/);
    if (m) {
      counts[`${m[1]}:${m[2]}`] = Number(m[3]);
    }
  }
  return counts;
}

function diffMetrics(before, after) {
  if (!before || !after) return null;
  const out = {};
  const keys = new Set([...Object.keys(before), ...Object.keys(after)]);
  for (const k of keys) {
    out[k] = (after[k] ?? 0) - (before[k] ?? 0);
  }
  return out;
}

function isoUtcOffset(hoursFromNow) {
  const d = new Date(Date.now() + hoursFromNow * 3600_000);
  return d.toISOString().slice(0, 19);
}

async function bootstrapFixture(userCount = 200) {
  // Reuse dummy valid BCrypt hash for "$2a$10$..." (users authenticate via minted HS256 JWTs)
  const dummyHash = "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";
  const boot = dbHelper("seed-bootstrap-users", DB, dummyHash);
  const adminToken = mintJwt(boot.admin.id, boot.admin.username, "PLATFORM_ADMIN");
  const ownerToken = mintJwt(boot.owner.id, boot.owner.username, "USER");

  const orgRes = await apiJson("POST", "/api/v1/organizations", {
    token: adminToken,
    body: {
      name: `Bench Org ${MODE} ${PHASE}`,
      description: "Isolated real benchmark org",
      ownerUserId: boot.owner.id,
    },
  });
  const orgId = orgRes.data.id;

  const rolesRes = await apiJson("GET", `/api/v1/organizations/${orgId}/roles`, {
    token: ownerToken,
  });
  const memberRole = rolesRes.data.find((r) => r.builtInType === "MEMBER");
  if (!memberRole) throw new Error("MEMBER role not found");

  const members = dbHelper("seed-users", DB, String(orgId), String(memberRole.id), String(userCount), dummyHash);
  const memberTokens = members.map((u) => ({
    id: u.id,
    username: u.username,
    token: mintJwt(u.id, u.username, "USER"),
  }));

  return { adminToken, ownerToken, orgId, memberTokens };
}

async function createAndPublishActivity(ownerToken, orgId, title, positionSpecs) {
  const regStart = isoUtcOffset(-1);
  const regEnd = isoUtcOffset(24);
  const freeCancel = isoUtcOffset(20);
  const actStart = isoUtcOffset(25);
  const actEnd = isoUtcOffset(29);
  const actRes = await apiJson("POST", `/api/v1/organizations/${orgId}/activities`, {
    token: ownerToken,
    body: {
      title,
      description: "Real benchmark activity",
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
  for (let q = 1; q <= 3; q++) {
    const qRes = await apiJson("POST", `/api/v1/activities/${activityId}/questions`, {
      token: ownerToken,
      body: {
        type: q === 1 ? "TEXT" : q === 2 ? "BOOLEAN" : "SINGLE_CHOICE",
        title: `Activity Q${q}`,
        required: true,
        options: q === 3 ? ["A", "B", "C"] : null,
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
        description: `Benchmark position ${spec.name}`,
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
    for (let q = 1; q <= 2; q++) {
      const pqRes = await apiJson("POST", `/api/v1/positions/${posId}/questions`, {
        token: ownerToken,
        body: {
          type: q === 1 ? "TEXT" : "BOOLEAN",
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
  return { activityId, actQuestions, positions };
}

function buildAnswers(actQuestions, posQuestions) {
  return [
    ...actQuestions.map((q) => ({
      questionScope: "ACTIVITY",
      questionId: q.id,
      answer: q.questionType === "BOOLEAN" ? true : q.questionType === "SINGLE_CHOICE" ? "A" : "bench answer",
    })),
    ...posQuestions.map((q) => ({
      questionScope: "POSITION",
      questionId: q.id,
      answer: q.questionType === "BOOLEAN" ? true : "pos answer",
    })),
  ];
}

async function runPool(total, concurrency, workerFn) {
  const results = new Array(total);
  let next = 0;
  const start = process.hrtime.bigint();
  const workers = Array.from({ length: Math.min(concurrency, total) }, async () => {
    while (true) {
      const idx = next++;
      if (idx >= total) break;
      results[idx] = await workerFn(idx);
    }
  });
  await Promise.all(workers);
  const wallMs = Number(process.hrtime.bigint() - start) / 1e6;
  return { results, wallMs };
}

async function runThroughputPhase() {
  const { adminToken, ownerToken, orgId, memberTokens } = await bootstrapFixture(200);
  const output = { mode: MODE, phase: PHASE, port: PORT, db: DB, redisDb: REDIS_DB, scenarios: {} };

  // Pre-create activities for Scenario 1 (1 warmup + 3 measured)
  const s1Activities = [];
  for (let i = 0; i < 4; i++) {
    s1Activities.push(
      await createAndPublishActivity(ownerToken, orgId, `S1 MultiPos Round ${i}`, [
        { name: "Pos1", capacity: 20 },
        { name: "Pos2", capacity: 20 },
        { name: "Pos3", capacity: 20 },
        { name: "Pos4", capacity: 20 },
      ]),
    );
  }
  const s1Rounds = [];
  for (let i = 0; i < 4; i++) {
    const act = s1Activities[i];
    await flushBenchRedis();
    // Prime detail & each position's form cache so Scenario 1 isolates lock/SQL throughput
    await httpRequest("GET", `/api/v1/activities/${act.activityId}`, { token: memberTokens[0].token });
    for (const p of act.positions) {
      await httpRequest(
        "GET",
        `/api/v1/activities/${act.activityId}/registration-form?positionId=${p.id}`,
        { token: memberTokens[0].token },
      );
    }
    const cBefore = dbHelper("mysql-counters");
    const t0 = process.hrtime.bigint();
    const tasks = memberTokens.map((m, idx) => {
      const pos = act.positions[idx % 4];
      const body = { positionId: pos.id, answers: buildAnswers(act.actQuestions, pos.posQuestions) };
      return httpRequest("POST", `/api/v1/activities/${act.activityId}/registrations`, {
        token: m.token,
        body,
      });
    });
    const results = await Promise.all(tasks);
    const wallMs = Number(process.hrtime.bigint() - t0) / 1e6;
    const cAfter = dbHelper("mysql-counters");
    const verify = dbHelper("verify-registration", DB, String(act.activityId));
    if (i > 0) {
      s1Rounds.push({
        round: i,
        stats: summarizeLatencies(results, wallMs),
        mysqlDelta: diffCounters(cBefore, cAfter),
        verify,
      });
    }
  }
  output.scenarios.multiPosition200 = { rounds: s1Rounds, summary: aggregateRounds(s1Rounds) };

  // Scenario 2: Single hot position contention (1 pos cap=20, 100 concurrent users)
  const s2Activities = [];
  for (let i = 0; i < 4; i++) {
    s2Activities.push(
      await createAndPublishActivity(ownerToken, orgId, `S2 HotPos Round ${i}`, [
        { name: "HotPos", capacity: 20 },
      ]),
    );
  }
  const s2Rounds = [];
  for (let i = 0; i < 4; i++) {
    const act = s2Activities[i];
    const pos = act.positions[0];
    await flushBenchRedis();
    await httpRequest("GET", `/api/v1/activities/${act.activityId}`, { token: memberTokens[0].token });
    await httpRequest(
      "GET",
      `/api/v1/activities/${act.activityId}/registration-form?positionId=${pos.id}`,
      { token: memberTokens[0].token },
    );
    const cBefore = dbHelper("mysql-counters");
    const t0 = process.hrtime.bigint();
    const tasks = memberTokens.slice(0, 100).map((m) => {
      const body = { positionId: pos.id, answers: buildAnswers(act.actQuestions, pos.posQuestions) };
      return httpRequest("POST", `/api/v1/activities/${act.activityId}/registrations`, {
        token: m.token,
        body,
      });
    });
    const results = await Promise.all(tasks);
    const wallMs = Number(process.hrtime.bigint() - t0) / 1e6;
    const cAfter = dbHelper("mysql-counters");
    const verify = dbHelper("verify-registration", DB, String(act.activityId));
    if (i > 0) {
      s2Rounds.push({
        round: i,
        stats: summarizeLatencies(results, wallMs),
        mysqlDelta: diffCounters(cBefore, cAfter),
        verify,
      });
    }
  }
  output.scenarios.singleHotPosition100 = { rounds: s2Rounds, summary: aggregateRounds(s2Rounds) };

  // Scenario 3: Cache breakdown, penetration, and warm throughput
  const s3Act = await createAndPublishActivity(ownerToken, orgId, "S3 Cache Test", [
    { name: "Pos1", capacity: 20 },
    { name: "Pos2", capacity: 20 },
  ]);
  const s3aRounds = [];
  for (let i = 0; i < 4; i++) {
    await flushBenchRedis();
    const cBefore = dbHelper("mysql-counters");
    const mBefore = await scrapeCacheMetrics(adminToken);
    const t0 = process.hrtime.bigint();
    const results = await Promise.all(
      Array.from({ length: 100 }, () =>
        httpRequest("GET", `/api/v1/activities/${s3Act.activityId}`, { token: memberTokens[0].token }),
      ),
    );
    const wallMs = Number(process.hrtime.bigint() - t0) / 1e6;
    const cAfter = dbHelper("mysql-counters");
    const mAfter = await scrapeCacheMetrics(adminToken);
    if (i > 0) {
      s3aRounds.push({
        round: i,
        stats: summarizeLatencies(results, wallMs),
        mysqlDelta: diffCounters(cBefore, cAfter),
        cacheMetricsDelta: diffMetrics(mBefore, mAfter),
      });
    }
  }
  output.scenarios.cacheColdBreakdown100 = { rounds: s3aRounds, summary: aggregateRounds(s3aRounds) };

  // 3b Penetration: 200 GET missing ID (concurrency 20)
  await flushBenchRedis();
  const penCBefore = dbHelper("mysql-counters");
  const penMBefore = await scrapeCacheMetrics(adminToken);
  const penRun = await runPool(200, 20, () =>
    httpRequest("GET", `/api/v1/activities/999999999`, { token: memberTokens[0].token }),
  );
  const penCAfter = dbHelper("mysql-counters");
  const penMAfter = await scrapeCacheMetrics(adminToken);
  output.scenarios.cachePenetration200 = {
    stats: summarizeLatencies(penRun.results, penRun.wallMs),
    mysqlDelta: diffCounters(penCBefore, penCAfter),
    cacheMetricsDelta: diffMetrics(penMBefore, penMAfter),
  };

  // 3c Warm throughput: 1 warmup + 3 measured rounds of 500 GET (concurrency 50)
  await flushBenchRedis();
  await httpRequest("GET", `/api/v1/activities/${s3Act.activityId}`, { token: memberTokens[0].token });
  const s3cRounds = [];
  for (let i = 0; i < 4; i++) {
    const cBefore = dbHelper("mysql-counters");
    const mBefore = await scrapeCacheMetrics(adminToken);
    const run = await runPool(500, 50, () =>
      httpRequest("GET", `/api/v1/activities/${s3Act.activityId}`, { token: memberTokens[0].token }),
    );
    const cAfter = dbHelper("mysql-counters");
    const mAfter = await scrapeCacheMetrics(adminToken);
    if (i > 0) {
      s3cRounds.push({
        round: i,
        stats: summarizeLatencies(run.results, run.wallMs),
        mysqlDelta: diffCounters(cBefore, cAfter),
        cacheMetricsDelta: diffMetrics(mBefore, mAfter),
      });
    }
  }
  output.scenarios.cacheWarm500x50 = { rounds: s3cRounds, summary: aggregateRounds(s3cRounds) };

  fs.mkdirSync(path.dirname(OUT_PATH), { recursive: true });
  fs.writeFileSync(OUT_PATH, JSON.stringify(output, null, 2));
  console.log(JSON.stringify({ ok: true, out: OUT_PATH, mode: MODE, phase: PHASE }));
}

function aggregateRounds(rounds) {
  const mean = (arr) => Number((arr.reduce((a, b) => a + b, 0) / arr.length).toFixed(2));
  return {
    tpsMean: mean(rounds.map((r) => r.stats.tps)),
    wallMsMean: mean(rounds.map((r) => r.stats.wallMs)),
    p50MsMean: mean(rounds.map((r) => r.stats.p50Ms)),
    p95MsMean: mean(rounds.map((r) => r.stats.p95Ms)),
    p99MsMean: mean(rounds.map((r) => r.stats.p99Ms)),
    maxMsMax: Math.max(...rounds.map((r) => r.stats.maxMs)),
    comSelectMean: mean(rounds.map((r) => r.mysqlDelta.Com_select || 0)),
    comInsertMean: mean(rounds.map((r) => r.mysqlDelta.Com_insert || 0)),
    comUpdateMean: mean(rounds.map((r) => r.mysqlDelta.Com_update || 0)),
    rowLockWaitsMean: mean(rounds.map((r) => r.mysqlDelta.Innodb_row_lock_waits || 0)),
    rowLockTimeMean: mean(rounds.map((r) => r.mysqlDelta.Innodb_row_lock_time || 0)),
  };
}

async function runRatelimitPhase() {
  const { adminToken, ownerToken, orgId, memberTokens } = await bootstrapFixture(120);
  const output = { mode: MODE, phase: PHASE, port: PORT, db: DB, redisDb: REDIS_DB, scenarios: {} };

  const actBurst = await createAndPublishActivity(ownerToken, orgId, "RL Burst Activity", [
    { name: "Pos1", capacity: 100 },
  ]);
  const actTier = await createAndPublishActivity(ownerToken, orgId, "RL TwoTier Activity", [
    { name: "Pos1", capacity: 100 },
  ]);
  const actGlobal = await createAndPublishActivity(ownerToken, orgId, "RL Global Activity", [
    { name: "Pos1", capacity: 100 },
  ]);

  const makeBody = (act) => ({
    positionId: act.positions[0].id,
    answers: buildAnswers(act.actQuestions, act.positions[0].posQuestions),
  });

  // Scenario 4a: Cross-window boundary burst (app started with registration limit=5/2s)
  // Wait for 1800ms offset inside 2-second boundary, fire 5 requests, then 5 at +300ms (2100ms).
  await flushBenchRedis();
  const windowMs = 2000;
  const nowMs = Date.now();
  const nextBoundary = Math.ceil(nowMs / windowMs) * windowMs;
  const waitMs = nextBoundary - nowMs - 100;
  await new Promise((r) => setTimeout(r, waitMs > 0 ? waitMs : waitMs + windowMs));
  const burstBody = makeBody(actBurst);
  // Only the 1st request can return 201 and subsequent ones 409/429 (non-429 = allowed by limiter).
  const firstBatch = await Promise.all(
    Array.from({ length: 5 }, () =>
      httpRequest("POST", `/api/v1/activities/${actBurst.activityId}/registrations`, {
        token: memberTokens[0].token,
        body: burstBody,
      }),
    ),
  );
  await new Promise((r) => setTimeout(r, 180));
  const secondBatch = await Promise.all(
    Array.from({ length: 5 }, () =>
      httpRequest("POST", `/api/v1/activities/${actBurst.activityId}/registrations`, {
        token: memberTokens[0].token,
        body: burstBody,
      }),
    ),
  );
  const allBurst = [...firstBatch, ...secondBatch];
  const allowedBurst = allBurst.filter((r) => r.status !== 429).length;
  output.scenarios.crossWindowBurst = {
    configuredLimit: 5,
    configuredWindowMs: 2000,
    totalSent: 10,
    allowedByLimiter: allowedBurst,
    rejected429: allBurst.filter((r) => r.status === 429).length,
    firstBatchStatuses: countStatuses(firstBatch),
    secondBatchStatuses: countStatuses(secondBatch),
  };

  // Scenario 4b-1: Two-tier anti-spam (1 spammer x 50 + 50 legit distinct users simultaneously)
  // Configured on server: registration=5/2s (wait: we can test with server configured for 3/10s in separate start or 5/2s here?
  // Let's keep server configured consistently: registration=3/10s? Wait: 4a checks cross-window with configured limit!
  // Reading from env/arg --reg-limit so report states exact configured limit.
  const regLimit = Number(args["reg-limit"] || 5);
  await flushBenchRedis();
  const tierBody = makeBody(actTier);
  const spammer = memberTokens[10];
  const legit = memberTokens.slice(20, 70);
  const spamTasks = Array.from({ length: 50 }, () =>
    httpRequest("POST", `/api/v1/activities/${actTier.activityId}/registrations`, {
      token: spammer.token,
      body: tierBody,
    }).then((r) => ({ kind: "spammer", ...r })),
  );
  const legitTasks = legit.map((u) =>
    httpRequest("POST", `/api/v1/activities/${actTier.activityId}/registrations`, {
      token: u.token,
      body: tierBody,
    }).then((r) => ({ kind: "legit", ...r })),
  );
  const mixed = await Promise.all([...spamTasks, ...legitTasks]);
  const spamRes = mixed.filter((r) => r.kind === "spammer");
  const legitRes = mixed.filter((r) => r.kind === "legit");
  output.scenarios.twoTierAntiSpam = {
    configuredPerUserLimit: regLimit,
    configuredActivityLimit: MODE === "after" ? 60 : null,
    spammerTotal: spamRes.length,
    spammerAllowed: spamRes.filter((r) => r.status !== 429).length,
    spammer429: spamRes.filter((r) => r.status === 429).length,
    legitTotal: legitRes.length,
    legitAllowed: legitRes.filter((r) => r.status !== 429).length,
    legit429: legitRes.filter((r) => r.status === 429).length,
  };

  // Scenario 4b-2: Global activity bucket cap (100 distinct users on fresh activity, cap=60/10s in after)
  await flushBenchRedis();
  const globalBody = makeBody(actGlobal);
  const globalRes = await Promise.all(
    memberTokens.slice(0, 100).map((u) =>
      httpRequest("POST", `/api/v1/activities/${actGlobal.activityId}/registrations`, {
        token: u.token,
        body: globalBody,
      }),
    ),
  );
  output.scenarios.globalActivityCap100 = {
    configuredActivityLimit: MODE === "after" ? 60 : null,
    totalDistinctUsers: 100,
    allowedByLimiter: globalRes.filter((r) => r.status !== 429).length,
    rejected429: globalRes.filter((r) => r.status === 429).length,
    statuses: countStatuses(globalRes),
  };

  // Scenario 4c: /api/v1/auth/register rate limit (15 rapid requests from same IP)
  await flushBenchRedis();
  const regResults = [];
  for (let i = 1; i <= 15; i++) {
    regResults.push(
      await httpRequest("POST", "/api/v1/auth/register", {
        body: {
          username: `rlreg_${MODE}_${i}_${Date.now() % 100000}`,
          password: "BenchPassword!1234",
          realName: `RL User ${i}`,
          studentNumber: `RL${MODE === "after" ? "2" : "1"}${String(i).padStart(5, "0")}${Date.now() % 100}`,
          contact: `rl${i}@bench.local`,
        },
      }),
    );
  }
  output.scenarios.registerRateLimit15 = {
    totalSent: 15,
    created201: regResults.filter((r) => r.status === 201).length,
    rejected429: regResults.filter((r) => r.status === 429).length,
    statuses: countStatuses(regResults),
  };

  // Scenario 4d: Login IP short-circuit preserving victim username bucket
  await flushBenchRedis();
  const loginIpLimit = 5;
  for (let i = 1; i <= loginIpLimit + 1; i++) {
    await httpRequest("POST", "/api/v1/auth/login", {
      body: { username: `dummy_user_${i}`, password: "WrongPassword!123" },
    });
  }
  const keysBeforeVictim = (await redisCommands(REDIS_DB, [["KEYS", "*login-username*"]]))[0] || [];
  const victimRes = await httpRequest("POST", "/api/v1/auth/login", {
    body: { username: "victim_account", password: "WrongPassword!123" },
  });
  const keysAfterVictim = (await redisCommands(REDIS_DB, [["KEYS", "*login-username*"]]))[0] || [];
  output.scenarios.loginIpShortCircuit = {
    loginIpLimit,
    victimStatus: victimRes.status,
    usernameBucketKeysBeforeVictim: keysBeforeVictim.length,
    usernameBucketKeysAfterVictim: keysAfterVictim.length,
    victimBucketCreatedOrTouched: keysAfterVictim.length > keysBeforeVictim.length,
  };

  // Scenario 4e: Actuator RBAC Security checks
  const healthAnon = await httpRequest("GET", "/actuator/health");
  const metricsAnon = await httpRequest("GET", "/actuator/metrics");
  const metricsUser = await httpRequest("GET", "/actuator/metrics", { token: memberTokens[0].token });
  const promUser = await httpRequest("GET", "/actuator/prometheus", { token: memberTokens[0].token });
  const promAdmin = await httpRequest("GET", "/actuator/prometheus", { token: adminToken });
  output.scenarios.actuatorSecurity = {
    anonHealth: healthAnon.status,
    anonMetrics: metricsAnon.status,
    userMetrics: metricsUser.status,
    userPrometheus: promUser.status,
    adminPrometheus: promAdmin.status,
  };

  fs.mkdirSync(path.dirname(OUT_PATH), { recursive: true });
  fs.writeFileSync(OUT_PATH, JSON.stringify(output, null, 2));
  console.log(JSON.stringify({ ok: true, out: OUT_PATH, mode: MODE, phase: PHASE }));
}

function countStatuses(results) {
  const m = {};
  for (const r of results) {
    m[r.status] = (m[r.status] || 0) + 1;
  }
  return m;
}

(async () => {
  try {
    if (PHASE === "throughput") await runThroughputPhase();
    else await runRatelimitPhase();
  } finally {
    AGENT.destroy();
  }
})();
