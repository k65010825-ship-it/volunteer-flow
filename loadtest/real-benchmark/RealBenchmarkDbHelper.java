import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Isolated real-MySQL helper for VolunteerFlow comparative benchmarks.
 *
 * <p>Reads DB credentials directly from backend/config/application-local.yml without ever printing
 * them. Any mutating command refuses any database name outside ^volunteer_flow_bench_[a-z0-9_]+$.
 */
public class RealBenchmarkDbHelper {
  private static final String HOST = "192.168.40.144";
  private static final int PORT = 3307;
  private static final Pattern BENCH_DB_PATTERN =
      Pattern.compile("^volunteer_flow_bench_[a-z0-9_]+$");

  public static void main(String[] args) throws Exception {
    if (args.length < 1) {
      throw new IllegalArgumentException(
          "Usage: RealBenchmarkDbHelper <snapshot-original|reset-db|seed-users|mysql-counters|verify-registration|bench-outbox-mysql|drop-db> [args...]");
    }
    Credentials creds = loadCredentials(Path.of("backend/config/application-local.yml"));
    String cmd = args[0];
    switch (cmd) {
      case "snapshot-original" -> snapshotOriginal(creds);
      case "reset-db" -> resetDb(creds, requireBenchDb(args, 1));
      case "seed-users" -> seedUsers(
          creds,
          requireBenchDb(args, 1),
          Long.parseLong(args[2]),
          Long.parseLong(args[3]),
          Integer.parseInt(args[4]),
          args[5]);
      case "seed-bootstrap-users" -> seedBootstrapUsers(
          creds, requireBenchDb(args, 1), args[2]);
      case "mysql-counters" -> mysqlCounters(creds);
      case "verify-registration" -> verifyRegistration(
          creds, requireBenchDb(args, 1), Long.parseLong(args[2]));
      case "bench-outbox-mysql" -> benchOutboxMysql(creds, requireBenchDb(args, 1));
      case "drop-db" -> dropDb(creds, requireBenchDb(args, 1));
      default -> throw new IllegalArgumentException("Unknown command: " + cmd);
    }
  }

  private static String requireBenchDb(String[] args, int idx) {
    if (args.length <= idx) {
      throw new IllegalArgumentException("Missing database name argument");
    }
    String db = args[idx];
    if ("volunteer_flow".equalsIgnoreCase(db) || !BENCH_DB_PATTERN.matcher(db).matches()) {
      throw new SecurityException(
          "Refusing to touch non-benchmark database: " + db + " (must match ^volunteer_flow_bench_[a-z0-9_]+$)");
    }
    return db;
  }

  private record Credentials(String username, String password) {}

  private static Credentials loadCredentials(Path yamlPath) throws IOException {
    String text = Files.readString(yamlPath, StandardCharsets.UTF_8);
    // Scope to datasource section so Redis password never collides with DB password.
    int dsStart = text.indexOf("datasource:");
    if (dsStart < 0) {
      throw new IllegalStateException("datasource section not found in " + yamlPath);
    }
    int nextTop = text.indexOf("\n  data:", dsStart);
    if (nextTop < 0) {
      nextTop = text.indexOf("\n  flyway:", dsStart);
    }
    String section = nextTop > dsStart ? text.substring(dsStart, nextTop) : text.substring(dsStart);
    String username = extractYamlValue(section, "username");
    String password = extractYamlValue(section, "password");
    if (username == null || password == null) {
      throw new IllegalStateException("MySQL username/password missing in datasource section");
    }
    return new Credentials(username, password);
  }

  private static String extractYamlValue(String section, String key) {
    Pattern p = Pattern.compile("(?m)^\\s*" + Pattern.quote(key) + "\\s*:\\s*(.+)\\s*$");
    Matcher m = p.matcher(section);
    if (!m.find()) {
      return null;
    }
    String raw = m.group(1).trim();
    if ((raw.startsWith("\"") && raw.endsWith("\""))
        || (raw.startsWith("'") && raw.endsWith("'"))) {
      raw = raw.substring(1, raw.length() - 1);
    }
    return raw;
  }

  private static Connection open(Credentials creds, String dbOrNull, String params)
      throws SQLException {
    String dbPart = dbOrNull == null ? "" : "/" + dbOrNull;
    String url = "jdbc:mysql://" + HOST + ":" + PORT + dbPart + "?" + params;
    return DriverManager.getConnection(url, creds.username(), creds.password());
  }

  private static Connection openUtc(Credentials creds, String dbOrNull) throws SQLException {
    return open(
        creds,
        dbOrNull,
        "useUnicode=true&characterEncoding=utf8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
  }

  private static void snapshotOriginal(Credentials creds) throws SQLException {
    try (Connection conn = openUtc(creds, "information_schema")) {
      int tableCount = 0;
      long approxRows = 0;
      boolean hasAppUser = false;
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT TABLE_NAME, COALESCE(TABLE_ROWS, 0) FROM TABLES WHERE TABLE_SCHEMA = 'volunteer_flow'")) {
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            tableCount++;
            approxRows += rs.getLong(2);
            if ("app_user".equalsIgnoreCase(rs.getString(1))) {
              hasAppUser = true;
            }
          }
        }
      }
      long exactUsers = -1;
      if (hasAppUser) {
        try (Statement st = conn.createStatement();
            ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM volunteer_flow.app_user")) {
          if (rs.next()) {
            exactUsers = rs.getLong(1);
          }
        }
      }
      System.out.printf(
          "{\"database\":\"volunteer_flow\",\"exists\":%s,\"tableCount\":%d,\"approxTotalRows\":%d,\"exactAppUserCount\":%d}%n",
          tableCount > 0, tableCount, approxRows, exactUsers);
    }
  }

  private static void resetDb(Credentials creds, String dbName) throws SQLException {
    try (Connection conn = openUtc(creds, null);
        Statement st = conn.createStatement()) {
      st.execute("DROP DATABASE IF EXISTS `" + dbName + "`");
      st.execute(
          "CREATE DATABASE `"
              + dbName
              + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    }
    System.out.printf("{\"reset\":\"%s\",\"ok\":true}%n", dbName);
  }

  private static void dropDb(Credentials creds, String dbName) throws SQLException {
    try (Connection conn = openUtc(creds, null);
        Statement st = conn.createStatement()) {
      st.execute("DROP DATABASE IF EXISTS `" + dbName + "`");
    }
    System.out.printf("{\"dropped\":\"%s\",\"ok\":true}%n", dbName);
  }

  private static void seedBootstrapUsers(Credentials creds, String dbName, String passwordHash)
      throws SQLException {
    long adminId = 910000000000000000L;
    long ownerId = 910000000000000001L;
    try (Connection conn = openUtc(creds, dbName)) {
      conn.setAutoCommit(false);
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO app_user (id, username, password_hash, real_name, student_number, contact, status, platform_role, version) "
                  + "VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', ?, 0)")) {
        ps.setLong(1, adminId);
        ps.setString(2, "bench_admin");
        ps.setString(3, passwordHash);
        ps.setString(4, "Bench Admin");
        ps.setString(5, "BA0000");
        ps.setString(6, "admin@bench.local");
        ps.setString(7, "PLATFORM_ADMIN");
        ps.addBatch();

        ps.setLong(1, ownerId);
        ps.setString(2, "bench_owner");
        ps.setString(3, passwordHash);
        ps.setString(4, "Bench Owner");
        ps.setString(5, "BO0001");
        ps.setString(6, "owner@bench.local");
        ps.setString(7, "USER");
        ps.addBatch();

        ps.executeBatch();
      }
      conn.commit();
    }
    System.out.printf(
        "{\"admin\":{\"id\":\"%d\",\"username\":\"bench_admin\",\"platformRole\":\"PLATFORM_ADMIN\"},"
            + "\"owner\":{\"id\":\"%d\",\"username\":\"bench_owner\",\"platformRole\":\"USER\"}}%n",
        adminId, ownerId);
  }

  private static void seedUsers(
      Credentials creds,
      String dbName,
      long orgId,
      long memberRoleId,
      int count,
      String passwordHash)
      throws SQLException {
    StringBuilder json = new StringBuilder("[");
    LocalDateTime joinedAt = LocalDateTime.now(Clock.systemUTC());
    try (Connection conn = openUtc(creds, dbName)) {
      conn.setAutoCommit(false);
      try (PreparedStatement userPs =
              conn.prepareStatement(
                  "INSERT INTO app_user (id, username, password_hash, real_name, student_number, contact, status, platform_role, version) "
                      + "VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', 'USER', 0)");
          PreparedStatement memberPs =
              conn.prepareStatement(
                  "INSERT INTO organization_member (id, organization_id, user_id, role_id, status, joined_at, version) "
                      + "VALUES (?, ?, ?, ?, 'ACTIVE', ?, 0)")) {
        for (int i = 1; i <= count; i++) {
          long userId = 910000000000000100L + i;
          long memberId = 920000000000000100L + i;
          String username = String.format("bench_u%03d", i);
          String studentNo = String.format("BS%06d", i);
          userPs.setLong(1, userId);
          userPs.setString(2, username);
          userPs.setString(3, passwordHash);
          userPs.setString(4, "Bench User " + i);
          userPs.setString(5, studentNo);
          userPs.setString(6, username + "@bench.local");
          userPs.addBatch();

          memberPs.setLong(1, memberId);
          memberPs.setLong(2, orgId);
          memberPs.setLong(3, userId);
          memberPs.setLong(4, memberRoleId);
          memberPs.setTimestamp(5, Timestamp.valueOf(joinedAt));
          memberPs.addBatch();

          if (i > 1) {
            json.append(',');
          }
          json.append(
              String.format(
                  "{\"id\":\"%d\",\"username\":\"%s\",\"platformRole\":\"USER\"}",
                  userId, username));
        }
        userPs.executeBatch();
        memberPs.executeBatch();
      }
      conn.commit();
    }
    json.append(']');
    System.out.println(json);
  }

  private static void mysqlCounters(Credentials creds) throws SQLException {
    Map<String, Long> map = new LinkedHashMap<>();
    try (Connection conn = openUtc(creds, null);
        Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SHOW GLOBAL STATUS WHERE Variable_name IN ("
                    + "'Com_select','Com_insert','Com_update','Questions','Innodb_row_lock_waits','Innodb_row_lock_time')")) {
      while (rs.next()) {
        map.put(rs.getString(1), Long.parseLong(rs.getString(2)));
      }
    }
    StringBuilder sb = new StringBuilder("{");
    boolean first = true;
    for (Map.Entry<String, Long> e : map.entrySet()) {
      if (!first) sb.append(',');
      first = false;
      sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
    }
    sb.append('}');
    System.out.println(sb);
  }

  private static void verifyRegistration(Credentials creds, String dbName, long activityId)
      throws SQLException {
    List<String> posJson = new ArrayList<>();
    boolean allPassed = true;
    int duplicateActiveUsers = 0;

    try (Connection conn = openUtc(creds, dbName)) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(*) FROM ("
                  + "  SELECT user_id, COUNT(*) c FROM registration_cycle "
                  + "  WHERE activity_id = ? AND status IN ('PENDING_REVIEW','CONFIRMED','WAITLISTED') "
                  + "  GROUP BY user_id HAVING c > 1"
                  + ") dup")) {
        ps.setLong(1, activityId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) duplicateActiveUsers = rs.getInt(1);
        }
      }
      if (duplicateActiveUsers > 0) allPassed = false;

      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT id, capacity FROM activity_position WHERE activity_id = ? AND status <> 'DELETED' ORDER BY id")) {
        ps.setLong(1, activityId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            long posId = rs.getLong(1);
            int capacity = rs.getInt(2);
            int confirmed = 0, waitlisted = 0, pending = 0, canceled = 0;
            try (PreparedStatement cps =
                conn.prepareStatement(
                    "SELECT status, COUNT(*) FROM registration_cycle WHERE position_id = ? GROUP BY status")) {
              cps.setLong(1, posId);
              try (ResultSet crs = cps.executeQuery()) {
                while (crs.next()) {
                  String status = crs.getString(1);
                  int cnt = crs.getInt(2);
                  switch (status) {
                    case "CONFIRMED" -> confirmed = cnt;
                    case "WAITLISTED" -> waitlisted = cnt;
                    case "PENDING_REVIEW" -> pending = cnt;
                    case "CANCELED" -> canceled = cnt;
                    default -> {}
                  }
                }
              }
            }
            boolean seqContiguous = true;
            long prev = 0;
            int seqCount = 0;
            try (PreparedStatement sps =
                conn.prepareStatement(
                    "SELECT waitlist_sequence FROM registration_cycle "
                        + "WHERE position_id = ? AND status = 'WAITLISTED' ORDER BY waitlist_sequence ASC")) {
              sps.setLong(1, posId);
              try (ResultSet srs = sps.executeQuery()) {
                while (srs.next()) {
                  long seq = srs.getLong(1);
                  if (srs.wasNull() || seq != prev + 1) {
                    seqContiguous = false;
                  }
                  prev = seq;
                  seqCount++;
                }
              }
            }
            if (seqCount != waitlisted) seqContiguous = false;
            boolean oversell = confirmed > capacity;
            if (oversell || !seqContiguous) allPassed = false;
            posJson.add(
                String.format(
                    "{\"positionId\":\"%d\",\"capacity\":%d,\"confirmed\":%d,\"waitlisted\":%d,\"pendingReview\":%d,\"canceled\":%d,\"oversell\":%s,\"waitlistContiguous\":%s}",
                    posId, capacity, confirmed, waitlisted, pending, canceled, oversell, seqContiguous));
          }
        }
      }
    }
    System.out.printf(
        "{\"activityId\":\"%d\",\"passed\":%s,\"duplicateActiveUsers\":%d,\"positions\":[%s]}%n",
        activityId, allPassed, duplicateActiveUsers, String.join(",", posJson));
  }

  private static void benchOutboxMysql(Credentials creds, String dbName) throws SQLException {
    int insertCount = 500;
    int updateCount = 100;
    int rounds = 5;
    long baseId = 950000000000000000L;
    String payload =
        "{\"eventId\":\"bench\",\"eventType\":\"registration.submitted.v1\",\"activityId\":1}";

    double[] singleInsertMs = new double[rounds];
    double[] batchInsertMs = new double[rounds];
    double[] singleUpdateMs = new double[rounds];
    double[] batchUpdateMs = new double[rounds];

    try (Connection conn = openUtc(creds, dbName)) {
      // 1 warmup + 5 measured rounds for 500-row INSERT (single vs multi-row insertBatch)
      for (int r = -1; r < rounds; r++) {
        deleteBenchOutbox(conn, baseId);
        long t0 = System.nanoTime();
        conn.setAutoCommit(false);
        try (PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO outbox_event (id, organization_id, event_id, aggregate_type, aggregate_id, "
                    + "event_type, payload_json, topic, message_key, status, retry_count, next_retry_at, "
                    + "create_time, update_time) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
          LocalDateTime now = LocalDateTime.now(Clock.systemUTC());
          Timestamp ts = Timestamp.valueOf(now);
          for (int i = 0; i < insertCount; i++) {
            ps.setLong(1, baseId + i);
            ps.setLong(2, 1L);
            ps.setString(3, UUID.randomUUID().toString());
            ps.setString(4, "REGISTRATION");
            ps.setString(5, String.valueOf(i));
            ps.setString(6, "registration.submitted.v1");
            ps.setString(7, payload);
            ps.setString(8, "volunteerflow.registration-events.v1");
            ps.setString(9, "1:" + (i % 10));
            ps.setString(10, "PENDING");
            ps.setInt(11, 0);
            ps.setTimestamp(12, ts);
            ps.setTimestamp(13, ts);
            ps.setTimestamp(14, ts);
            ps.executeUpdate();
          }
          conn.commit();
        }
        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        if (r >= 0) singleInsertMs[r] = ms;

        deleteBenchOutbox(conn, baseId);
        long t1 = System.nanoTime();
        conn.setAutoCommit(false);
        StringBuilder sql =
            new StringBuilder(
                "INSERT INTO outbox_event (id, organization_id, event_id, aggregate_type, aggregate_id, "
                    + "event_type, payload_json, topic, message_key, status, retry_count, next_retry_at, "
                    + "create_time, update_time) VALUES ");
        for (int i = 0; i < insertCount; i++) {
          if (i > 0) sql.append(',');
          sql.append("(?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
        }
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
          LocalDateTime now = LocalDateTime.now(Clock.systemUTC());
          Timestamp ts = Timestamp.valueOf(now);
          int p = 1;
          for (int i = 0; i < insertCount; i++) {
            ps.setLong(p++, baseId + i);
            ps.setLong(p++, 1L);
            ps.setString(p++, UUID.randomUUID().toString());
            ps.setString(p++, "REGISTRATION");
            ps.setString(p++, String.valueOf(i));
            ps.setString(p++, "registration.submitted.v1");
            ps.setString(p++, payload);
            ps.setString(p++, "volunteerflow.registration-events.v1");
            ps.setString(p++, "1:" + (i % 10));
            ps.setString(p++, "PENDING");
            ps.setInt(p++, 0);
            ps.setTimestamp(p++, ts);
            ps.setTimestamp(p++, ts);
            ps.setTimestamp(p++, ts);
          }
          ps.executeUpdate();
          conn.commit();
        }
        double ms2 = (System.nanoTime() - t1) / 1_000_000.0;
        if (r >= 0) batchInsertMs[r] = ms2;
      }

      // 1 warmup + 5 measured rounds for 100-row markPublished (single vs CASE WHEN batch UPDATE)
      for (int r = -1; r < rounds; r++) {
        seedProcessingOutbox(conn, baseId, updateCount, payload);
        long t0 = System.nanoTime();
        conn.setAutoCommit(false);
        Timestamp pubAt = Timestamp.valueOf(LocalDateTime.now(Clock.systemUTC()));
        try (PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE outbox_event SET status='PUBLISHED', published_partition=?, "
                    + "published_offset=?, published_at=?, last_error=NULL, locked_by=NULL, locked_until=NULL "
                    + "WHERE id=? AND status='PROCESSING' AND locked_by=?")) {
          for (int i = 0; i < updateCount; i++) {
            ps.setInt(1, i % 3);
            ps.setLong(2, 1000L + i);
            ps.setTimestamp(3, pubAt);
            ps.setLong(4, baseId + i);
            ps.setString(5, "bench-worker");
            ps.executeUpdate();
          }
          conn.commit();
        }
        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        if (r >= 0) singleUpdateMs[r] = ms;

        seedProcessingOutbox(conn, baseId, updateCount, payload);
        long t1 = System.nanoTime();
        conn.setAutoCommit(false);
        Timestamp pubAt2 = Timestamp.valueOf(LocalDateTime.now(Clock.systemUTC()));
        StringBuilder upSql =
            new StringBuilder(
                "UPDATE outbox_event SET status='PUBLISHED', published_partition = CASE id ");
        for (int i = 0; i < updateCount; i++) upSql.append("WHEN ? THEN ? ");
        upSql.append("END, published_offset = CASE id ");
        for (int i = 0; i < updateCount; i++) upSql.append("WHEN ? THEN ? ");
        upSql.append(
            "END, published_at=?, last_error=NULL, locked_by=NULL, locked_until=NULL "
                + "WHERE status='PROCESSING' AND locked_by=? AND id IN (");
        for (int i = 0; i < updateCount; i++) {
          if (i > 0) upSql.append(',');
          upSql.append('?');
        }
        upSql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(upSql.toString())) {
          int p = 1;
          for (int i = 0; i < updateCount; i++) {
            ps.setLong(p++, baseId + i);
            ps.setInt(p++, i % 3);
          }
          for (int i = 0; i < updateCount; i++) {
            ps.setLong(p++, baseId + i);
            ps.setLong(p++, 1000L + i);
          }
          ps.setTimestamp(p++, pubAt2);
          ps.setString(p++, "bench-worker");
          for (int i = 0; i < updateCount; i++) {
            ps.setLong(p++, baseId + i);
          }
          ps.executeUpdate();
          conn.commit();
        }
        double ms2 = (System.nanoTime() - t1) / 1_000_000.0;
        if (r >= 0) batchUpdateMs[r] = ms2;
      }
      deleteBenchOutbox(conn, baseId);
    }

    // UTC Timezone Drift verification (real MySQL 8)
    long beforeDriftSeconds;
    try (Connection shConn =
            open(
                creds,
                dbName,
                "useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false");
        PreparedStatement ps =
            shConn.prepareStatement(
                "SELECT TIMESTAMPDIFF(SECOND, ?, CURRENT_TIMESTAMP(6))")) {
      ps.setObject(1, LocalDateTime.now(Clock.systemUTC()));
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        beforeDriftSeconds = rs.getLong(1);
      }
    }
    long afterDriftSeconds;
    try (Connection utcConn = openUtc(creds, dbName);
        PreparedStatement ps =
            utcConn.prepareStatement("SELECT TIMESTAMPDIFF(SECOND, ?, UTC_TIMESTAMP(6))")) {
      ps.setObject(1, LocalDateTime.now(Clock.systemUTC()));
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        afterDriftSeconds = rs.getLong(1);
      }
    }

    double singleInsMean = mean(singleInsertMs);
    double batchInsMean = mean(batchInsertMs);
    double singleUpdMean = mean(singleUpdateMs);
    double batchUpdMean = mean(batchUpdateMs);
    System.out.printf(
        "{\"insert500\":{\"rounds\":%d,\"singleRowStatements\":%d,\"batchStatements\":1,"
            + "\"singleMs\":%s,\"batchMs\":%s,\"singleMeanMs\":%.2f,\"singleMedianMs\":%.2f,\"batchMeanMs\":%.2f,\"batchMedianMs\":%.2f,\"speedup\":%.2f},"
            + "\"markPublished100\":{\"rounds\":%d,\"singleRowStatements\":%d,\"batchStatements\":1,"
            + "\"singleMs\":%s,\"batchMs\":%s,\"singleMeanMs\":%.2f,\"singleMedianMs\":%.2f,\"batchMeanMs\":%.2f,\"batchMedianMs\":%.2f,\"speedup\":%.2f},"
            + "\"utcDrift\":{\"beforeServerTimezoneAsiaShanghaiVsCurrentTimestampSec\":%d,\"afterConnectionTimeZoneUtcVsUtcTimestampSec\":%d}}%n",
        rounds,
        insertCount,
        toJsonArr(singleInsertMs),
        toJsonArr(batchInsertMs),
        singleInsMean,
        median(singleInsertMs),
        batchInsMean,
        median(batchInsertMs),
        singleInsMean / batchInsMean,
        rounds,
        updateCount,
        toJsonArr(singleUpdateMs),
        toJsonArr(batchUpdateMs),
        singleUpdMean,
        median(singleUpdateMs),
        batchUpdMean,
        median(batchUpdateMs),
        singleUpdMean / batchUpdMean,
        beforeDriftSeconds,
        afterDriftSeconds);
  }

  private static void deleteBenchOutbox(Connection conn, long baseId) throws SQLException {
    conn.setAutoCommit(true);
    try (PreparedStatement ps =
        conn.prepareStatement("DELETE FROM outbox_event WHERE id >= ? AND id < ?")) {
      ps.setLong(1, baseId);
      ps.setLong(2, baseId + 10000L);
      ps.executeUpdate();
    }
  }

  private static void seedProcessingOutbox(
      Connection conn, long baseId, int count, String payload) throws SQLException {
    deleteBenchOutbox(conn, baseId);
    conn.setAutoCommit(false);
    StringBuilder sql =
        new StringBuilder(
            "INSERT INTO outbox_event (id, organization_id, event_id, aggregate_type, aggregate_id, "
                + "event_type, payload_json, topic, message_key, status, retry_count, locked_by, "
                + "locked_until, create_time, update_time) VALUES ");
    for (int i = 0; i < count; i++) {
      if (i > 0) sql.append(',');
      sql.append("(?,?,?,?,?,?,?,?,?,'PROCESSING',0,'bench-worker',?,?,?)");
    }
    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
      LocalDateTime now = LocalDateTime.now(Clock.systemUTC());
      Timestamp ts = Timestamp.valueOf(now);
      Timestamp lease = Timestamp.valueOf(now.plusMinutes(5));
      int p = 1;
      for (int i = 0; i < count; i++) {
        ps.setLong(p++, baseId + i);
        ps.setLong(p++, 1L);
        ps.setString(p++, UUID.randomUUID().toString());
        ps.setString(p++, "REGISTRATION");
        ps.setString(p++, String.valueOf(i));
        ps.setString(p++, "registration.submitted.v1");
        ps.setString(p++, payload);
        ps.setString(p++, "volunteerflow.registration-events.v1");
        ps.setString(p++, "1:" + (i % 10));
        ps.setTimestamp(p++, lease);
        ps.setTimestamp(p++, ts);
        ps.setTimestamp(p++, ts);
      }
      ps.executeUpdate();
      conn.commit();
    }
  }

  private static double mean(double[] vals) {
    double sum = 0;
    for (double v : vals) sum += v;
    return sum / vals.length;
  }

  private static double median(double[] vals) {
    double[] copy = vals.clone();
    Arrays.sort(copy);
    int mid = copy.length / 2;
    return copy.length % 2 == 0 ? (copy[mid - 1] + copy[mid]) / 2.0 : copy[mid];
  }

  private static String toJsonArr(double[] vals) {
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < vals.length; i++) {
      if (i > 0) sb.append(',');
      sb.append(String.format("%.2f", vals[i]));
    }
    sb.append(']');
    return sb.toString();
  }
}
