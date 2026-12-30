package com.volunteerflow.infrastructure.event;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {
  @Select("SELECT COUNT(*) FROM outbox_event WHERE status IN ('PENDING','RETRY','PROCESSING')")
  long countPending();

  @Select("SELECT COUNT(*) FROM outbox_event WHERE status='DEAD'")
  long countDead();

  @Select("SELECT MIN(create_time) FROM outbox_event WHERE status IN ('PENDING','RETRY','PROCESSING')")
  LocalDateTime oldestPendingCreatedAt();

  /** Select and claim must share a short transaction; send to Kafka only after committing. */
  default List<OutboxEvent> selectClaimableForUpdate(LocalDateTime now, int limit) {
    if (limit <= 0) {
      return List.of();
    }
    List<OutboxEvent> result = new ArrayList<>(selectDueForUpdate(now, limit));
    if (result.size() < limit) {
      result.addAll(selectExpiredLeasesForUpdate(now, limit - result.size()));
    }
    return result;
  }

  /** Internal query path: leading status participates in ordering to match the due index. */
  @Select("""
      SELECT * FROM outbox_event FORCE INDEX (idx_outbox_event_status_retry_id)
      WHERE status IN ('PENDING', 'RETRY') AND (next_retry_at IS NULL OR next_retry_at<=#{now})
      ORDER BY status, next_retry_at, id LIMIT #{limit} FOR UPDATE SKIP LOCKED
      """)
  @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
  List<OutboxEvent> selectDueForUpdate(@Param("now") LocalDateTime now, @Param("limit") int limit);

  /** Internal query path: only expired leases are in the indexed time range. */
  @Select("""
      SELECT * FROM outbox_event FORCE INDEX (idx_outbox_event_status_lease_id)
      WHERE status='PROCESSING' AND locked_until<=#{now}
      ORDER BY locked_until, id LIMIT #{limit} FOR UPDATE SKIP LOCKED
      """)
  @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
  List<OutboxEvent> selectExpiredLeasesForUpdate(@Param("now") LocalDateTime now, @Param("limit") int limit);

  @Update("""
      <script>
      UPDATE outbox_event FORCE INDEX (PRIMARY) SET status='PROCESSING', locked_by=#{workerId}, locked_until=#{lockedUntil}
      WHERE
      <choose>
        <when test="ids != null and !ids.isEmpty()">
          id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        </when>
        <otherwise>1=0</otherwise>
      </choose>
      AND ((status IN ('PENDING', 'RETRY') AND (next_retry_at IS NULL OR next_retry_at&lt;=#{now}))
        OR (status='PROCESSING' AND locked_until&lt;=#{now}))
      </script>
      """)
  int claim(@Param("ids") List<Long> ids, @Param("workerId") String workerId,
      @Param("lockedUntil") LocalDateTime lockedUntil, @Param("now") LocalDateTime now);

  @Update("""
      UPDATE outbox_event SET status='PUBLISHED', published_partition=#{partition},
        published_offset=#{offset}, published_at=#{publishedAt}, last_error=NULL,
        locked_by=NULL, locked_until=NULL
      WHERE id=#{id} AND status='PROCESSING' AND locked_by=#{workerId}
      """)
  int markPublished(@Param("id") Long id, @Param("workerId") String workerId,
      @Param("partition") int partition, @Param("offset") long offset,
      @Param("publishedAt") LocalDateTime publishedAt);

  @Update("""
      <script>
      UPDATE outbox_event FORCE INDEX (PRIMARY)
      SET status='PUBLISHED',
          published_partition = <choose>
            <when test="receipts != null and !receipts.isEmpty()">
              CASE id
                <foreach collection="receipts" item="receipt">
                  WHEN #{receipt.id} THEN #{receipt.partition}
                </foreach>
              END
            </when>
            <otherwise>published_partition</otherwise>
          </choose>,
          published_offset = <choose>
            <when test="receipts != null and !receipts.isEmpty()">
              CASE id
                <foreach collection="receipts" item="receipt">
                  WHEN #{receipt.id} THEN #{receipt.offset}
                </foreach>
              END
            </when>
            <otherwise>published_offset</otherwise>
          </choose>,
          published_at=#{publishedAt},
          last_error=NULL,
          locked_by=NULL,
          locked_until=NULL
      WHERE status='PROCESSING' AND locked_by=#{workerId}
        AND <choose>
          <when test="receipts != null and !receipts.isEmpty()">
            id IN <foreach collection="receipts" item="receipt" open="(" separator="," close=")">#{receipt.id}</foreach>
          </when>
          <otherwise>1=0</otherwise>
        </choose>
      </script>
      """)
  int markPublishedBatch(@Param("receipts") List<PublishedReceipt> receipts,
      @Param("workerId") String workerId, @Param("publishedAt") LocalDateTime publishedAt);

  record PublishedReceipt(Long id, int partition, long offset) {}

  @Update("""
      UPDATE outbox_event SET status='RETRY', retry_count=#{retryCount}, next_retry_at=#{nextRetryAt},
        last_error=#{lastError}, locked_by=NULL, locked_until=NULL
      WHERE id=#{id} AND status='PROCESSING' AND locked_by=#{workerId}
      """)
  int markRetry(@Param("id") Long id, @Param("workerId") String workerId,
      @Param("retryCount") int retryCount, @Param("nextRetryAt") LocalDateTime nextRetryAt,
      @Param("lastError") String lastError);

  @Update("""
      UPDATE outbox_event SET status='DEAD', last_error=#{lastError}, locked_by=NULL, locked_until=NULL
      WHERE id=#{id} AND status='PROCESSING' AND locked_by=#{workerId}
      """)
  int markDead(@Param("id") Long id, @Param("workerId") String workerId, @Param("lastError") String lastError);

  @Insert("""
      <script>
      <choose>
        <when test="events != null and !events.isEmpty()">
          INSERT INTO outbox_event (
            id, organization_id, event_id, aggregate_type, aggregate_id, event_type,
            payload_json, topic, message_key, status, retry_count, next_retry_at,
            create_time, update_time
          ) VALUES
          <foreach collection="events" item="event" separator=",">
            (
              #{event.id}, #{event.organizationId}, #{event.eventId},
              #{event.aggregateType}, #{event.aggregateId}, #{event.eventType},
              #{event.payloadJson}, #{event.topic}, #{event.messageKey},
              #{event.status}, #{event.retryCount}, #{event.nextRetryAt},
              #{event.createTime}, #{event.updateTime}
            )
          </foreach>
        </when>
        <otherwise>SELECT 1 WHERE 1=0</otherwise>
      </choose>
      </script>
      """)
  int insertBatch(@Param("events") List<OutboxEvent> events);

  @Select("""
      <script>
      SELECT id FROM outbox_event
      WHERE status='PUBLISHED' AND published_at&lt;#{cutoff}
      <if test="cursorTime != null and cursorId != null">
        AND (published_at&gt;#{cursorTime} OR (published_at=#{cursorTime} AND id&gt;#{cursorId}))
      </if>
      ORDER BY published_at, id LIMIT #{limit} FOR UPDATE SKIP LOCKED
      </script>
      """)
  List<Long> selectPublishedIdsBefore(@Param("cutoff") LocalDateTime cutoff,
      @Param("cursorTime") LocalDateTime cursorTime, @Param("cursorId") Long cursorId,
      @Param("limit") int limit);

  @Delete("""
      <script>
      DELETE FROM outbox_event WHERE status='PUBLISHED' AND
      <choose>
        <when test="ids != null and !ids.isEmpty()">
          id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        </when>
        <otherwise>1=0</otherwise>
      </choose>
      </script>
      """)
  int deletePublishedByIds(@Param("ids") List<Long> ids);
}
