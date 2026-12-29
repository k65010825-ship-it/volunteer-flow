package com.volunteerflow.activity;

import static org.assertj.core.api.Assertions.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import java.time.LocalDateTime;
import java.util.*;
import org.apache.ibatis.mapping.BoundSql;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ActivityFinalizationSqlContractTest {
  private MybatisConfiguration configuration;

  @BeforeEach
  void setup() {
    configuration = new MybatisConfiguration();
    configuration.addMapper(ActivityMapper.class);
  }

  @Test
  void firstPageUsesForcedCompositeIndexStatusEndOrderAndBoundLimit() {
    BoundSql bound = due(null, null);
    assertThat(sql(bound))
        .isEqualTo(
            "SELECT id,activity_end_at FROM activity FORCE INDEX (idx_activity_status_end_id) "
                + "WHERE status='PUBLISHED' AND activity_end_at<=? ORDER BY activity_end_at,id LIMIT ?");
    assertThat(bindings(bound)).containsExactly("now", "batchSize");
    assertThat(sql(bound)).doesNotContainIgnoringCase("OFFSET");
  }

  @Test
  void laterPageUsesLexicographicEndIdCursorAndSameOrderWithoutOffset() {
    BoundSql bound = due(LocalDateTime.of(2026, 10, 10, 11, 0), 42L);
    assertThat(sql(bound))
        .isEqualTo(
            "SELECT id,activity_end_at FROM activity FORCE INDEX (idx_activity_status_end_id) "
                + "WHERE status='PUBLISHED' AND activity_end_at<=? "
                + "AND (activity_end_at > ? OR (activity_end_at = ? AND id > ?)) "
                + "ORDER BY activity_end_at,id LIMIT ?");
    assertThat(bindings(bound))
        .containsExactly("now", "cursorEndAt", "cursorEndAt", "cursorId", "batchSize");
    assertThat(sql(bound)).doesNotContainIgnoringCase("OFFSET");
  }

  @Test
  void claimHasIdPublishedAndDueGuards() {
    BoundSql bound =
        bound(ActivityMapper.class, "claimFinished", Map.of("id", 11L, "now", LocalDateTime.now()));
    assertThat(sql(bound))
        .isEqualTo(
            "UPDATE activity SET status='FINISHED' WHERE id=? AND status='PUBLISHED' AND activity_end_at <= ?");
    assertThat(bindings(bound)).containsExactly("id", "now");
  }

  private BoundSql due(LocalDateTime cursorEndAt, Long cursorId) {
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("now", LocalDateTime.of(2026, 10, 10, 12, 0));
    parameters.put("cursorEndAt", cursorEndAt);
    parameters.put("cursorId", cursorId);
    parameters.put("batchSize", 2);
    return bound(ActivityMapper.class, "selectDueIds", parameters);
  }

  private BoundSql bound(Class<?> mapper, String method, Map<String, Object> parameters) {
    return configuration.getMappedStatement(mapper.getName() + "." + method).getBoundSql(parameters);
  }

  private String sql(BoundSql bound) {
    return bound.getSql().replaceAll("\\s+", " ").trim();
  }

  private List<String> bindings(BoundSql bound) {
    return bound.getParameterMappings().stream().map(p -> p.getProperty()).toList();
  }
}
