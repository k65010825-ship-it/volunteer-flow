package com.volunteerflow.infrastructure.event;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ConsumedEventMapper extends BaseMapper<ConsumedEvent> {
  /** Inserts a consumed marker; duplicate event IDs raise DuplicateKeyException. */
  @Insert("""
      INSERT INTO consumed_event (id, consumer_name, event_id, processed_at)
      VALUES (#{id}, #{consumerName}, #{eventId}, #{processedAt})
      """)
  int insertIfAbsent(ConsumedEvent event);
}
