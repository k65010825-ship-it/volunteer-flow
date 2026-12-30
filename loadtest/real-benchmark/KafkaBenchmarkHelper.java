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
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Isolated real-MySQL & real-Kafka helper for VolunteerFlow end-to-end Kafka benchmarks.
 *
 * <p>Reads DB credentials directly from backend/config/application-local.yml without ever printing
 * them. Enforces strict whitelists on benchmark database names and Kafka topic names.
 *
 * <p>Run via: java -cp "<extracted-lib>/*" loadtest/real-benchmark/KafkaBenchmarkHelper.java <cmd> ...
 */
public class KafkaBenchmarkHelper {
  private static final String DB_HOST = "192.168.40.144";
  private static final int DB_PORT = 3307;
  private static final Pattern BENCH_DB_PATTERN =
      Pattern.compile("^volunteer_flow_bench_[a-z0-9_]+$");
  private static final Pattern BENCH_TOPIC_PATTERN =
      Pattern.compile("^vfbench\\.[a-z0-9_-]+\\.(before|after)\\.(activity|registration|checkin)-events\\.v1(\\.DLT)?$");
  private static final Set<String> SAFE_DLT_HEADERS =
      Set.of("error-category", "source-topic", "source-partition", "source-offset");

  static {
    silenceLogging();
  }

  public static void main(String[] args) throws Exception {
    silenceLogging();
    if (args.length < 1) {
      throw new IllegalArgumentException(
          "Usage: KafkaBenchmarkHelper <snapshot-original|reset-db|drop-db|verify-flyway|"
              + "seed-bootstrap-users|seed-users|mysql-counters|verify-registration|"
              + "kafka-check|kafka-create-topics|kafka-delete-topics|kafka-group-status|"
              + "kafka-replay-outbox|kafka-replay-event-ids|kafka-send-raw|kafka-read-dlt|"
              + "outbox-max-id|outbox-pipeline-status|outbox-events-by-ids> [args...]");
    }
    String cmd = args[0];
    switch (cmd) {
      case "snapshot-original" -> snapshotOriginal(loadCredentials());
      case "reset-db" -> resetDb(loadCredentials(), requireBenchDb(args, 1));
      case "drop-db" -> dropDb(loadCredentials(), requireBenchDb(args, 1));
      case "verify-flyway" -> verifyFlyway(loadCredentials(), requireBenchDb(args, 1));
      case "seed-bootstrap-users" -> seedBootstrapUsers(
          loadCredentials(), requireBenchDb(args, 1), args[2]);
      case "seed-users" -> seedUsers(
          loadCredentials(),
          requireBenchDb(args, 1),
          Long.parseLong(args[2]),
          Long.parseLong(args[3]),
          Integer.parseInt(args[4]),
          args[5]);
      case "mysql-counters" -> mysqlCounters(loadCredentials());
      case "verify-registration" -> verifyRegistration(
          loadCredentials(), requireBenchDb(args, 1), Long.parseLong(args[2]));
      case "kafka-check" -> kafkaCheck(args[1]);
      case "kafka-create-topics" -> {
        String bootstrap = args[1];
        int partitions = Integer.parseInt(args[2]);
        List<String> topics = new ArrayList<>();
        for (int i = 3; i < args.length; i++) {
          topics.add(requireBenchTopic(args[i]));
        }
        if (topics.isEmpty()) {
          throw new IllegalArgumentException("At least one topic is required");
        }
        kafkaCreateTopics(bootstrap, partitions, topics);
      }
      case "kafka-delete-topics" -> {
        String bootstrap = args[1];
        List<String> topics = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
          topics.add(requireBenchTopic(args[i]));
        }
        if (topics.isEmpty()) {
          throw new IllegalArgumentException("At least one topic is required");
        }
        kafkaDeleteTopics(bootstrap, topics);
      }
      case "kafka-group-status" -> kafkaGroupStatus(args[1], args[2], args[3]);
      case "kafka-replay-outbox" -> kafkaReplayOutbox(
          loadCredentials(), args[1], requireBenchDb(args, 2), args[3], Integer.parseInt(args[4]));
      case "kafka-replay-event-ids" -> kafkaReplayEventIds(
          loadCredentials(), args[1], requireBenchDb(args, 2), args[3]);
      case "kafka-send-raw" -> kafkaSendRaw(
          args[1], requireBenchTopic(args[2]), args[3], args[4]);
      case "kafka-read-dlt" -> kafkaReadDlt(
          args[1], requireBenchTopic(args[2]), Integer.parseInt(args[3]));
      case "outbox-max-id" -> outboxMaxId(loadCredentials(), requireBenchDb(args, 1));
      case "outbox-pipeline-status" -> outboxPipelineStatus(
          loadCredentials(), requireBenchDb(args, 1), Long.parseLong(args[2]), args[3]);
      case "outbox-events-by-ids" -> outboxEventsByIds(
          loadCredentials(), requireBenchDb(args, 1), args[2]);
      default -> throw new IllegalArgumentException("Unknown command: " + cmd);
    }
  }

  private static void silenceLogging() {
    try {
      Class<?> factoryClass = Class.forName("org.slf4j.LoggerFactory");
      Object logger = factoryClass.getMethod("getLogger", String.class).invoke(null, "ROOT");
      Class<?> levelClass = Class.forName("ch.qos.logback.classic.Level");
      Object level = levelClass.getField("ERROR").get(null);
      logger.getClass().getMethod("setLevel", levelClass).invoke(logger, level);
    } catch (Throwable ignored) {
      // Optional best-effort silencing when logback is on classpath.
    }
  }

  private static String requireBenchDb(String[] args, int idx) {
    if (args.length <= idx) {
      throw new IllegalArgumentException("Missing database name argument");
    }
    String db = args[idx];
    if ("volunteer_flow".equalsIgnoreCase(db) || !BENCH_DB_PATTERN.matcher(db).matches()) {
      throw new SecurityException(
          "Refusing to touch non-benchmark database: "
              + db
              + " (must match ^volunteer_flow_bench_[a-z0-9_]+$)");
    }
    return db;
  }

  private static String requireBenchTopic(String topic) {
    if (topic == null || !BENCH_TOPIC_PATTERN.matcher(topic).matches()) {
      throw new SecurityException("Refusing to touch non-benchmark topic: " + topic);
    }
    return topic;
  }

  private record Credentials(String username, String password) {}

  private static Credentials loadCredentials() throws IOException {
    Path yamlPath = Path.of("backend/config/application-local.yml");
    String text = Files.readString(yamlPath, StandardCharsets.UTF_8);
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

  private static Connection openUtc(Credentials creds, String dbOrNull) throws SQLException {
    String dbPart = dbOrNull == null ? "" : "/" + dbOrNull;
    String url =
        "jdbc:mysql://"
            + DB_HOST
            + ":"
            + DB_PORT
            + dbPart
            + "?useUnicode=true&characterEncoding=utf8&connectionTimeZone=UTC"
            + "&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false";
    return DriverManager.getConnection(url, creds.username(), creds.password());
  }

  // ==================== MySQL Subcommands ====================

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
    System.out.printf("{\"reset\":\"%s\",\"ok\":true}%n", jsonEscape(dbName));
  }

  private static void dropDb(Credentials creds, String dbName) throws SQLException {
    try (Connection conn = openUtc(creds, null);
        Statement st = conn.createStatement()) {
      st.execute("DROP DATABASE IF EXISTS `" + dbName + "`");
    }
    System.out.printf("{\"dropped\":\"%s\",\"ok\":true}%n", jsonEscape(dbName));
  }

  private static void verifyFlyway(Credentials creds, String dbName) throws SQLException {
    long applied = 0;
    String latestVersion = "";
    try (Connection conn = openUtc(creds, dbName);
        Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT COUNT(*), COALESCE(MAX(version), '') FROM flyway_schema_history WHERE success = 1")) {
      if (rs.next()) {
        applied = rs.getLong(1);
        latestVersion = rs.getString(2);
      }
    }
    if (applied <= 0) {
      throw new IllegalStateException("flyway_schema_history is empty in " + dbName);
    }
    System.out.printf(
        "{\"database\":\"%s\",\"ok\":true,\"appliedMigrations\":%d,\"latestVersion\":\"%s\"}%n",
        jsonEscape(dbName), applied, jsonEscape(latestVersion));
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

  // ==================== Kafka Subcommands ====================

  private static AdminClient openAdmin(String bootstrap) {
    Properties props = new Properties();
    props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, "5000");
    props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, "7000");
    props.put(AdminClientConfig.CLIENT_ID_CONFIG, "vfbench-helper-admin");
    return AdminClient.create(props);
  }

  private static KafkaProducer<String, String> openProducer(String bootstrap) {
    Properties props = new Properties();
    props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    props.put(ProducerConfig.CLIENT_ID_CONFIG, "vfbench-helper-producer");
    props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.ACKS_CONFIG, "all");
    props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
    props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "10000");
    props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "9000");
    props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "10000");
    props.put(ProducerConfig.LINGER_MS_CONFIG, "5");
    return new KafkaProducer<>(props);
  }

  private static void kafkaCheck(String bootstrap) {
    try (AdminClient admin = openAdmin(bootstrap)) {
      var cluster = admin.describeCluster();
      String clusterId = cluster.clusterId().get(5, TimeUnit.SECONDS);
      int nodeCount = cluster.nodes().get(5, TimeUnit.SECONDS).size();
      System.out.printf(
          "{\"ok\":true,\"bootstrap\":\"%s\",\"clusterId\":\"%s\",\"nodeCount\":%d}%n",
          jsonEscape(bootstrap), jsonEscape(clusterId), nodeCount);
    } catch (Exception e) {
      System.out.printf(
          "{\"ok\":false,\"bootstrap\":\"%s\",\"error\":\"%s\"}%n",
          jsonEscape(bootstrap), jsonEscape(safeMsg(e)));
    }
  }

  private static void kafkaCreateTopics(String bootstrap, int partitions, List<String> topics)
      throws Exception {
    if (partitions < 1 || partitions > 32) {
      throw new IllegalArgumentException("Invalid partition count: " + partitions);
    }
    try (AdminClient admin = openAdmin(bootstrap)) {
      Set<String> existing = admin.listTopics().names().get(10, TimeUnit.SECONDS);
      List<NewTopic> toCreate = new ArrayList<>();
      for (String t : topics) {
        if (!existing.contains(t)) {
          toCreate.add(new NewTopic(t, partitions, (short) 1));
        }
      }
      if (!toCreate.isEmpty()) {
        admin.createTopics(toCreate).all().get(15, TimeUnit.SECONDS);
      }
      var desc = admin.describeTopics(topics).allTopicNames().get(10, TimeUnit.SECONDS);
      List<String> items = new ArrayList<>();
      for (String t : topics) {
        int pc = desc.get(t).partitions().size();
        items.add(String.format("{\"topic\":\"%s\",\"partitions\":%d}", jsonEscape(t), pc));
      }
      System.out.printf("{\"ok\":true,\"created\":%d,\"topics\":[%s]}%n", toCreate.size(), String.join(",", items));
    }
  }

  private static void kafkaDeleteTopics(String bootstrap, List<String> topics) throws Exception {
    try (AdminClient admin = openAdmin(bootstrap)) {
      Set<String> existing = admin.listTopics().names().get(10, TimeUnit.SECONDS);
      List<String> toDelete = new ArrayList<>();
      for (String t : topics) {
        if (existing.contains(t)) {
          toDelete.add(t);
        }
      }
      if (!toDelete.isEmpty()) {
        admin.deleteTopics(toDelete).all().get(15, TimeUnit.SECONDS);
      }
      System.out.printf(
          "{\"ok\":true,\"deleted\":%d,\"topics\":%s}%n",
          toDelete.size(), toJsonStringArray(toDelete));
    }
  }

  private static void kafkaGroupStatus(String bootstrap, String groupId, String commaTopics)
      throws Exception {
    List<String> topics = splitCsv(commaTopics);
    try (AdminClient admin = openAdmin(bootstrap)) {
      var groupDescMap = admin.describeConsumerGroups(List.of(groupId)).all().get(10, TimeUnit.SECONDS);
      ConsumerGroupDescription gd = groupDescMap.get(groupId);
      String state = gd.state().toString();
      int memberCount = gd.members().size();
      int assignedPartitions = 0;
      for (var m : gd.members()) {
        assignedPartitions += m.assignment().topicPartitions().size();
      }

      var topicDesc = admin.describeTopics(topics).allTopicNames().get(10, TimeUnit.SECONDS);
      List<TopicPartition> allTps = new ArrayList<>();
      for (String t : topics) {
        var td = topicDesc.get(t);
        if (td != null) {
          for (var p : td.partitions()) {
            allTps.add(new TopicPartition(t, p.partition()));
          }
        }
      }

      Map<TopicPartition, OffsetAndMetadata> committed =
          admin.listConsumerGroupOffsets(groupId).partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
      Map<TopicPartition, OffsetSpec> latestQuery = new HashMap<>();
      for (TopicPartition tp : allTps) {
        latestQuery.put(tp, OffsetSpec.latest());
      }
      Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> latest =
          admin.listOffsets(latestQuery).all().get(10, TimeUnit.SECONDS);

      long totalLag = 0;
      List<String> partJson = new ArrayList<>();
      allTps.sort((a, b) -> {
        int c = a.topic().compareTo(b.topic());
        return c != 0 ? c : Integer.compare(a.partition(), b.partition());
      });
      for (TopicPartition tp : allTps) {
        long end = latest.containsKey(tp) ? latest.get(tp).offset() : 0;
        long cur = (committed != null && committed.get(tp) != null) ? committed.get(tp).offset() : 0;
        long lag = Math.max(0, end - cur);
        totalLag += lag;
        partJson.add(
            String.format(
                "{\"topic\":\"%s\",\"partition\":%d,\"committed\":%d,\"endOffset\":%d,\"lag\":%d}",
                jsonEscape(tp.topic()), tp.partition(), cur, end, lag));
      }

      System.out.printf(
          "{\"groupId\":\"%s\",\"state\":\"%s\",\"memberCount\":%d,\"assignedPartitions\":%d,\"totalLag\":%d,\"partitions\":[%s]}%n",
          jsonEscape(groupId),
          jsonEscape(state),
          memberCount,
          assignedPartitions,
          totalLag,
          String.join(",", partJson));
    }
  }

  private static void kafkaReplayOutbox(
      Credentials creds, String bootstrap, String dbName, String eventType, int limit)
      throws Exception {
    record Row(String eventId, String topic, String key, String payload) {}
    List<Row> rows = new ArrayList<>();
    try (Connection conn = openUtc(creds, dbName);
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT event_id, topic, message_key, payload_json FROM outbox_event "
                    + "WHERE status = 'PUBLISHED' AND event_type = ? ORDER BY id DESC LIMIT ?")) {
      ps.setString(1, eventType);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String topic = requireBenchTopic(rs.getString(2));
          rows.add(new Row(rs.getString(1), topic, rs.getString(3), rs.getString(4)));
        }
      }
    }
    List<String> eventIds = new ArrayList<>();
    String topicOut = rows.isEmpty() ? "" : rows.get(0).topic();
    try (KafkaProducer<String, String> producer = openProducer(bootstrap)) {
      List<java.util.concurrent.Future<RecordMetadata>> futures = new ArrayList<>();
      for (Row r : rows) {
        eventIds.add(r.eventId());
        futures.add(producer.send(new ProducerRecord<>(r.topic(), r.key(), r.payload())));
      }
      for (var f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
      producer.flush();
    }
    System.out.printf(
        "{\"replayed\":%d,\"topic\":\"%s\",\"eventIds\":%s}%n",
        rows.size(), jsonEscape(topicOut), toJsonStringArray(eventIds));
  }

  private static void kafkaReplayEventIds(
      Credentials creds, String bootstrap, String dbName, String commaEventIds) throws Exception {
    List<String> ids = splitCsv(commaEventIds);
    if (ids.isEmpty()) {
      throw new IllegalArgumentException("At least one eventId is required");
    }
    record Row(String eventId, String topic, String key, String payload) {}
    List<Row> rows = new ArrayList<>();
    String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
    try (Connection conn = openUtc(creds, dbName);
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT event_id, topic, message_key, payload_json FROM outbox_event "
                    + "WHERE event_id IN (" + placeholders + ") ORDER BY id ASC")) {
      for (int i = 0; i < ids.size(); i++) {
        ps.setString(i + 1, ids.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String topic = requireBenchTopic(rs.getString(2));
          rows.add(new Row(rs.getString(1), topic, rs.getString(3), rs.getString(4)));
        }
      }
    }
    List<String> eventIds = new ArrayList<>();
    try (KafkaProducer<String, String> producer = openProducer(bootstrap)) {
      List<java.util.concurrent.Future<RecordMetadata>> futures = new ArrayList<>();
      for (Row r : rows) {
        eventIds.add(r.eventId());
        futures.add(producer.send(new ProducerRecord<>(r.topic(), r.key(), r.payload())));
      }
      for (var f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
      producer.flush();
    }
    System.out.printf(
        "{\"replayed\":%d,\"requested\":%d,\"eventIds\":%s}%n",
        rows.size(), ids.size(), toJsonStringArray(eventIds));
  }

  private static void kafkaSendRaw(String bootstrap, String topic, String key, String payload)
      throws Exception {
    try (KafkaProducer<String, String> producer = openProducer(bootstrap)) {
      RecordMetadata md =
          producer.send(new ProducerRecord<>(topic, key, payload)).get(15, TimeUnit.SECONDS);
      System.out.printf(
          "{\"topic\":\"%s\",\"partition\":%d,\"offset\":%d,\"key\":\"%s\"}%n",
          jsonEscape(md.topic()), md.partition(), md.offset(), jsonEscape(key));
    }
  }

  private static void kafkaReadDlt(String bootstrap, String dltTopic, int timeoutSec)
      throws Exception {
    Properties props = new Properties();
    props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    props.put(ConsumerConfig.CLIENT_ID_CONFIG, "vfbench-dlt-reader-" + UUID.randomUUID());
    props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
    props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    props.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "false");

    List<String> recordJson = new ArrayList<>();
    try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
      var partInfos = consumer.partitionsFor(dltTopic, Duration.ofSeconds(5));
      List<TopicPartition> tps = new ArrayList<>();
      if (partInfos != null) {
        for (var pi : partInfos) {
          tps.add(new TopicPartition(pi.topic(), pi.partition()));
        }
      }
      consumer.assign(tps);
      consumer.seekToBeginning(tps);
      long deadline = System.currentTimeMillis() + Math.max(1, timeoutSec) * 1000L;
      while (System.currentTimeMillis() < deadline) {
        ConsumerRecords<String, String> batch = consumer.poll(Duration.ofMillis(300));
        for (ConsumerRecord<String, String> r : batch) {
          Map<String, String> safeHeaders = new LinkedHashMap<>();
          for (Header h : r.headers()) {
            if (SAFE_DLT_HEADERS.contains(h.key())) {
              safeHeaders.put(
                  h.key(),
                  h.value() == null ? "" : new String(h.value(), StandardCharsets.UTF_8));
            }
          }
          int payloadBytes =
              r.value() == null ? 0 : r.value().getBytes(StandardCharsets.UTF_8).length;
          recordJson.add(
              String.format(
                  "{\"partition\":%d,\"offset\":%d,\"key\":\"%s\",\"payloadBytes\":%d,\"headers\":%s}",
                  r.partition(),
                  r.offset(),
                  jsonEscape(r.key() == null ? "" : r.key()),
                  payloadBytes,
                  toJsonMap(safeHeaders)));
        }
        if (!recordJson.isEmpty() && batch.isEmpty()) {
          break;
        }
      }
    }
    System.out.printf(
        "{\"topic\":\"%s\",\"count\":%d,\"records\":[%s]}%n",
        jsonEscape(dltTopic), recordJson.size(), String.join(",", recordJson));
  }

  // ==================== Outbox / Pipeline DB Queries ====================

  private static void outboxMaxId(Credentials creds, String dbName) throws SQLException {
    long maxId = 0, outboxTotal = 0, consumedTotal = 0, notificationTotal = 0;
    try (Connection conn = openUtc(creds, dbName);
        Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id), 0), COUNT(*) FROM outbox_event")) {
        if (rs.next()) {
          maxId = rs.getLong(1);
          outboxTotal = rs.getLong(2);
        }
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM consumed_event")) {
        if (rs.next()) consumedTotal = rs.getLong(1);
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM notification")) {
        if (rs.next()) notificationTotal = rs.getLong(1);
      }
    }
    System.out.printf(
        "{\"maxOutboxId\":\"%d\",\"outboxTotal\":%d,\"consumedTotal\":%d,\"notificationTotal\":%d}%n",
        maxId, outboxTotal, consumedTotal, notificationTotal);
  }

  private static void outboxPipelineStatus(
      Credentials creds, String dbName, long afterOutboxId, String eventType) throws SQLException {
    boolean anyType = "*".equals(eventType);
    String typeClause = anyType ? "" : " AND o.event_type = ?";
    int total = 0, pending = 0, processing = 0, published = 0, retry = 0, dead = 0;
    int retryAttempted = 0, brokerFailedError = 0;
    long consumedCount = 0, notificationCount = 0;
    List<String> eventIds = new ArrayList<>();

    try (Connection conn = openUtc(creds, dbName)) {
      String sql =
          "SELECT o.id, o.event_id, o.status, o.retry_count, o.last_error, o.message_key, "
              + "o.published_partition, o.published_offset, "
              + "TIMESTAMPDIFF(MICROSECOND, o.create_time, o.published_at) AS relay_us "
              + "FROM outbox_event o WHERE o.id > ?"
              + typeClause
              + " ORDER BY o.id ASC";

      List<Double> relayLatenciesMs = new ArrayList<>();
      Map<Integer, Integer> partDist = new TreeMap<>();
      record KeyRow(int partition, long offset) {}
      Map<String, List<KeyRow>> byKey = new LinkedHashMap<>();

      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, afterOutboxId);
        if (!anyType) ps.setString(2, eventType);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            total++;
            String eventId = rs.getString(2);
            if (eventIds.size() <= 25) {
              eventIds.add(eventId);
            }
            String status = rs.getString(3);
            switch (status) {
              case "PENDING" -> pending++;
              case "PROCESSING" -> processing++;
              case "PUBLISHED" -> published++;
              case "RETRY" -> retry++;
              case "DEAD" -> dead++;
              default -> {}
            }
            if (rs.getInt(4) > 0) retryAttempted++;
            if ("BROKER_PUBLISH_FAILED".equals(rs.getString(5))) brokerFailedError++;
            String messageKey = rs.getString(6);
            int part = rs.getInt(7);
            boolean partNull = rs.wasNull();
            long offset = rs.getLong(8);
            boolean offsetNull = rs.wasNull();
            long relayUs = rs.getLong(9);
            boolean relayNull = rs.wasNull();
            if ("PUBLISHED".equals(status) && !partNull && !offsetNull) {
              partDist.merge(part, 1, Integer::sum);
              byKey.computeIfAbsent(messageKey, k -> new ArrayList<>()).add(new KeyRow(part, offset));
            }
            if ("PUBLISHED".equals(status) && !relayNull) {
              relayLatenciesMs.add(Math.max(0.0, relayUs / 1000.0));
            }
          }
        }
      }

      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(DISTINCT c.event_id) FROM outbox_event o "
                  + "JOIN consumed_event c ON c.event_id = o.event_id "
                  + "WHERE o.id > ?"
                  + typeClause)) {
        ps.setLong(1, afterOutboxId);
        if (!anyType) ps.setString(2, eventType);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) consumedCount = rs.getLong(1);
        }
      }

      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(*) FROM outbox_event o "
                  + "JOIN notification n ON LEFT(n.deduplication_key, 36) = o.event_id "
                  + "WHERE o.id > ?"
                  + typeClause)) {
        ps.setLong(1, afterOutboxId);
        if (!anyType) ps.setString(2, eventType);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) notificationCount = rs.getLong(1);
        }
      }

      Double relaySpanMs = null;
      Double e2eSpanMs = null;
      String e2eLatencyJson = "null";
      if (total > 0 && published == total) {
        try (PreparedStatement ps =
            conn.prepareStatement(
                "SELECT TIMESTAMPDIFF(MICROSECOND, MIN(o.create_time), MAX(o.published_at)) "
                    + "FROM outbox_event o WHERE o.id > ?"
                    + typeClause)) {
          ps.setLong(1, afterOutboxId);
          if (!anyType) ps.setString(2, eventType);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              long us = rs.getLong(1);
              if (!rs.wasNull()) relaySpanMs = Math.max(0.0, us / 1000.0);
            }
          }
        }
      }

      if (total > 0 && consumedCount == total) {
        try (PreparedStatement ps =
            conn.prepareStatement(
                "SELECT TIMESTAMPDIFF(MICROSECOND, MIN(o.create_time), MAX(c.processed_at)) "
                    + "FROM outbox_event o JOIN consumed_event c ON c.event_id = o.event_id "
                    + "WHERE o.id > ?"
                    + typeClause)) {
          ps.setLong(1, afterOutboxId);
          if (!anyType) ps.setString(2, eventType);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              long us = rs.getLong(1);
              if (!rs.wasNull()) e2eSpanMs = Math.max(0.0, us / 1000.0);
            }
          }
        }

        List<Double> e2eLatenciesMs = new ArrayList<>();
        try (PreparedStatement ps =
            conn.prepareStatement(
                "SELECT TIMESTAMPDIFF(MICROSECOND, o.create_time, c.processed_at) "
                    + "FROM outbox_event o JOIN consumed_event c ON c.event_id = o.event_id "
                    + "WHERE o.id > ?"
                    + typeClause)) {
          ps.setLong(1, afterOutboxId);
          if (!anyType) ps.setString(2, eventType);
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              long us = rs.getLong(1);
              if (!rs.wasNull()) e2eLatenciesMs.add(Math.max(0.0, us / 1000.0));
            }
          }
        }
        e2eLatencyJson = statsJson(e2eLatenciesMs);
      }

      boolean sameKeySinglePartition = true;
      boolean sameKeyOffsetStrictlyIncreasing = true;
      for (List<KeyRow> list : byKey.values()) {
        int firstPart = list.get(0).partition();
        long prevOffset = list.get(0).offset();
        for (int i = 1; i < list.size(); i++) {
          KeyRow cur = list.get(i);
          if (cur.partition() != firstPart) {
            sameKeySinglePartition = false;
          }
          if (cur.offset() <= prevOffset) {
            sameKeyOffsetStrictlyIncreasing = false;
          }
          prevOffset = cur.offset();
        }
      }

      String relayLatJson =
          (total > 0 && published == total) ? statsJson(relayLatenciesMs) : "null";
      String partDistJson = toIntMapJson(partDist);
      String eventsArrJson = total <= 25 ? toJsonStringArray(eventIds) : "null";

      System.out.printf(
          "{\"total\":%d,\"pending\":%d,\"processing\":%d,\"published\":%d,\"retry\":%d,\"dead\":%d,"
              + "\"retryAttemptedCount\":%d,\"brokerFailedErrorCount\":%d,"
              + "\"consumedCount\":%d,\"notificationCount\":%d,"
              + "\"relaySpanMs\":%s,\"relayLatencyMs\":%s,"
              + "\"e2eSpanMs\":%s,\"e2eLatencyMs\":%s,"
              + "\"partitionDistribution\":%s,"
              + "\"distinctKeys\":%d,\"distinctPartitions\":%d,"
              + "\"sameKeySinglePartition\":%s,\"sameKeyOffsetStrictlyIncreasing\":%s,"
              + "\"eventIds\":%s}%n",
          total,
          pending,
          processing,
          published,
          retry,
          dead,
          retryAttempted,
          brokerFailedError,
          consumedCount,
          notificationCount,
          relaySpanMs == null ? "null" : String.format("%.2f", relaySpanMs),
          relayLatJson,
          e2eSpanMs == null ? "null" : String.format("%.2f", e2eSpanMs),
          e2eLatencyJson,
          partDistJson,
          byKey.size(),
          partDist.size(),
          sameKeySinglePartition,
          sameKeyOffsetStrictlyIncreasing,
          eventsArrJson);
    }
  }

  private static void outboxEventsByIds(Credentials creds, String dbName, String commaEventIds)
      throws SQLException {
    List<String> ids = splitCsv(commaEventIds);
    if (ids.isEmpty()) {
      throw new IllegalArgumentException("At least one eventId is required");
    }
    String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
    int total = 0, pending = 0, processing = 0, published = 0, retry = 0, dead = 0;
    int retryAttempted = 0, brokerFailedError = 0;
    long consumedCount = 0, notificationCount = 0;
    List<String> rowItems = new ArrayList<>();

    try (Connection conn = openUtc(creds, dbName)) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT event_id, status, retry_count, last_error, published_partition, published_offset "
                  + "FROM outbox_event WHERE event_id IN (" + placeholders + ") ORDER BY id ASC")) {
        for (int i = 0; i < ids.size(); i++) {
          ps.setString(i + 1, ids.get(i));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            total++;
            String eventId = rs.getString(1);
            String status = rs.getString(2);
            int retryCount = rs.getInt(3);
            String lastError = rs.getString(4);
            int part = rs.getInt(5);
            boolean partNull = rs.wasNull();
            long offset = rs.getLong(6);
            boolean offsetNull = rs.wasNull();
            switch (status) {
              case "PENDING" -> pending++;
              case "PROCESSING" -> processing++;
              case "PUBLISHED" -> published++;
              case "RETRY" -> retry++;
              case "DEAD" -> dead++;
              default -> {}
            }
            if (retryCount > 0) retryAttempted++;
            if ("BROKER_PUBLISH_FAILED".equals(lastError)) brokerFailedError++;
            rowItems.add(
                String.format(
                    "{\"eventId\":\"%s\",\"status\":\"%s\",\"retryCount\":%d,\"lastError\":%s,\"partition\":%s,\"offset\":%s}",
                    jsonEscape(eventId),
                    jsonEscape(status),
                    retryCount,
                    lastError == null ? "null" : "\"" + jsonEscape(lastError) + "\"",
                    partNull ? "null" : String.valueOf(part),
                    offsetNull ? "null" : String.valueOf(offset)));
          }
        }
      }

      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(DISTINCT event_id) FROM consumed_event WHERE event_id IN ("
                  + placeholders
                  + ")")) {
        for (int i = 0; i < ids.size(); i++) {
          ps.setString(i + 1, ids.get(i));
        }
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) consumedCount = rs.getLong(1);
        }
      }

      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(*) FROM notification WHERE LEFT(deduplication_key, 36) IN ("
                  + placeholders
                  + ")")) {
        for (int i = 0; i < ids.size(); i++) {
          ps.setString(i + 1, ids.get(i));
        }
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) notificationCount = rs.getLong(1);
        }
      }
    }

    System.out.printf(
        "{\"total\":%d,\"pending\":%d,\"processing\":%d,\"published\":%d,\"retry\":%d,\"dead\":%d,"
            + "\"retryAttemptedCount\":%d,\"brokerFailedErrorCount\":%d,"
            + "\"consumedCount\":%d,\"notificationCount\":%d,\"events\":[%s]}%n",
        total,
        pending,
        processing,
        published,
        retry,
        dead,
        retryAttempted,
        brokerFailedError,
        consumedCount,
        notificationCount,
        String.join(",", rowItems));
  }

  // ==================== Helpers ====================

  private static List<String> splitCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String part : csv.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        out.add(trimmed);
      }
    }
    return out;
  }

  private static String statsJson(List<Double> values) {
    if (values.isEmpty()) {
      return "null";
    }
    List<Double> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    double sum = 0.0;
    for (double v : sorted) sum += v;
    return String.format(
        "{\"count\":%d,\"avg\":%.2f,\"p50\":%.2f,\"p95\":%.2f,\"p99\":%.2f,\"max\":%.2f}",
        sorted.size(),
        sum / sorted.size(),
        percentile(sorted, 50),
        percentile(sorted, 95),
        percentile(sorted, 99),
        sorted.get(sorted.size() - 1));
  }

  private static double percentile(List<Double> sorted, int p) {
    int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil((p / 100.0) * sorted.size()) - 1));
    return sorted.get(idx);
  }

  private static String toIntMapJson(Map<Integer, Integer> map) {
    StringBuilder sb = new StringBuilder("{");
    boolean first = true;
    for (var e : map.entrySet()) {
      if (!first) sb.append(',');
      first = false;
      sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
    }
    return sb.append('}').toString();
  }

  private static String toJsonMap(Map<String, String> map) {
    StringBuilder sb = new StringBuilder("{");
    boolean first = true;
    for (var e : map.entrySet()) {
      if (!first) sb.append(',');
      first = false;
      sb.append('"').append(jsonEscape(e.getKey())).append("\":\"").append(jsonEscape(e.getValue())).append('"');
    }
    return sb.append('}').toString();
  }

  private static String toJsonStringArray(Collection<String> items) {
    StringBuilder sb = new StringBuilder("[");
    boolean first = true;
    for (String item : items) {
      if (!first) sb.append(',');
      first = false;
      sb.append('"').append(jsonEscape(item)).append('"');
    }
    return sb.append(']').toString();
  }

  private static String jsonEscape(String s) {
    if (s == null) return "";
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.toString();
  }

  private static String safeMsg(Throwable e) {
    String msg = e.getMessage();
    return e.getClass().getSimpleName() + (msg == null ? "" : ": " + msg.replace('\n', ' ').trim());
  }
}
