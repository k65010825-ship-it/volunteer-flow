package com.volunteerflow.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AccountSettingsSqlTest {
  @Test
  void profileUpdateBindsOnlyAllowedFieldsAndAuthenticatedId() {
    var bound =
        statement(
            AppUserMapper.class,
            "updateProfile",
            Map.of("id", 1L, "realName", "New", "contact", "contact"));
    assertThat(bound.getSql()).isEqualTo("UPDATE app_user SET real_name=?, contact=? WHERE id=?");
    assertThat(bound.getParameterMappings())
        .extracting("property")
        .containsExactly("realName", "contact", "id");
  }

  @Test
  void credentialUpdateAdvancesVersionAndAllDeviceRevocationIsUserScoped() {
    var password =
        statement(
            AppUserMapper.class,
            "updatePassword",
            Map.of("id", 1L, "passwordHash", "hash", "version", 0));
    assertThat(password.getSql()).contains("version=version+1", "WHERE id=? AND version=?");
    var revoke =
        statement(
            RefreshSessionMapper.class,
            "revokeAllForUser",
            Map.of("userId", 1L, "now", java.time.LocalDateTime.now()));
    assertThat(revoke.getSql())
        .isEqualTo(
            "UPDATE refresh_session SET revoked_at=? WHERE user_id=? AND revoked_at IS NULL");
    assertThat(revoke.getParameterMappings())
        .extracting("property")
        .containsExactly("now", "userId");
    assertThat(statement(AppUserMapper.class, "selectByIdForUpdate", Map.of("id", 1L)).getSql())
        .endsWith("WHERE id=? FOR UPDATE");
    assertThat(statement(AppUserMapper.class, "selectByUsername", Map.of("username", "user")).getSql())
        .endsWith("WHERE username=? LIMIT 1");
    assertThat(
            statement(AppUserMapper.class, "selectByUsernameForUpdate", Map.of("username", "user"))
                .getSql())
        .endsWith("WHERE username=? LIMIT 1 FOR UPDATE");
    var revokeFamily =
        statement(
            RefreshSessionMapper.class,
            "revokeFamily",
            Map.of("familyId", 99L, "now", java.time.LocalDateTime.now()));
    assertThat(revokeFamily.getSql())
        .isEqualTo(
            "UPDATE refresh_session SET revoked_at=? WHERE family_id=? AND revoked_at IS NULL");
    assertThat(revokeFamily.getParameterMappings())
        .extracting("property")
        .containsExactly("now", "familyId");
    var markReplaced =
        statement(
            RefreshSessionMapper.class,
            "markReplaced",
            Map.of("id", 10L, "now", java.time.LocalDateTime.now()));
    assertThat(markReplaced.getSql())
        .isEqualTo(
            "UPDATE refresh_session SET replaced_at=?, last_used_at=?"
                + " WHERE id=? AND replaced_at IS NULL AND revoked_at IS NULL");
    assertThat(statement(
                RefreshSessionMapper.class,
                "selectByTokenHashForUpdate",
                Map.of("tokenHash", "hash"))
            .getSql()
            .replaceAll("\\s+", " "))
        .contains("family_id", "replaced_at", "LIMIT 1 FOR UPDATE");
  }

  private org.apache.ibatis.mapping.BoundSql statement(
      Class<?> mapper, String method, Map<String, ?> params) {
    var config = new MybatisConfiguration();
    config.addMapper(mapper);
    return config.getMappedStatement(mapper.getName() + "." + method).getBoundSql(params);
  }
}
