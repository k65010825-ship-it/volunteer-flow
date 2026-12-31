package com.volunteerflow.registration;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PromotionOfferMapper extends BaseMapper<PromotionOffer> {
  /** Discovery only: row locks belong to the per-offer transaction, never to this scan. */
  @Select(
      """
      SELECT id FROM promotion_offer
      WHERE status='PENDING' AND expires_at <= #{now}
      ORDER BY expires_at, id
      LIMIT #{batchSize}
      """)
  @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
  List<Long> selectExpiredIds(
      @Param("now") LocalDateTime now, @Param("batchSize") int batchSize);

  /** Claim selection using short READ_COMMITTED SKIP LOCKED transaction to prevent multi-instance contention. */
  @Select(
      """
      SELECT id FROM promotion_offer FORCE INDEX (idx_promotion_offer_status_expiry_id)
      WHERE status='PENDING' AND expires_at <= #{now}
        AND (locked_until IS NULL OR locked_until <= #{now})
      ORDER BY expires_at, id
      LIMIT #{limit}
      FOR UPDATE SKIP LOCKED
      """)
  @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
  List<Long> selectClaimableExpiredIdsForUpdate(
      @Param("now") LocalDateTime now, @Param("limit") int limit);

  @Update(
      """
      <script>
      UPDATE promotion_offer FORCE INDEX (PRIMARY)
      SET locked_by=#{workerId}, locked_until=#{lockedUntil}
      WHERE
      <choose>
        <when test="ids != null and !ids.isEmpty()">
          id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        </when>
        <otherwise>1=0</otherwise>
      </choose>
        AND status='PENDING' AND expires_at &lt;= #{now}
        AND (locked_until IS NULL OR locked_until &lt;= #{now})
      </script>
      """)
  int claimExpired(
      @Param("ids") List<Long> ids,
      @Param("workerId") String workerId,
      @Param("lockedUntil") LocalDateTime lockedUntil,
      @Param("now") LocalDateTime now);

  @Select("SELECT UTC_TIMESTAMP(6)")
  @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
  LocalDateTime currentDatabaseTime();

  @Select("SELECT * FROM promotion_offer WHERE id=#{offerId} FOR UPDATE")
  PromotionOffer selectByIdForUpdate(@Param("offerId") Long offerId);

  @Select("SELECT * FROM promotion_offer WHERE registration_cycle_id=#{cycleId} FOR UPDATE")
  PromotionOffer selectByCycleForUpdate(@Param("cycleId") Long cycleId);

  @Select(
      """
      SELECT COUNT(*) FROM promotion_offer
      WHERE position_id=#{positionId} AND status='PENDING' AND expires_at > UTC_TIMESTAMP(6)
      """)
  long countActiveReservations(@Param("positionId") Long positionId);

  @Select(
      """
      SELECT * FROM promotion_offer
      WHERE registration_cycle_id=#{cycleId}
        AND status='PENDING' AND expires_at > UTC_TIMESTAMP(6)
      LIMIT 1
      """)
  PromotionOffer selectPendingByCycle(@Param("cycleId") Long cycleId);

  @Select(
      """
      SELECT * FROM promotion_offer
      WHERE registration_cycle_id=#{cycleId}
      LIMIT 1
      """)
  PromotionOffer selectByCycle(@Param("cycleId") Long cycleId);

  @Select(
      """
      <script>
      SELECT * FROM promotion_offer
      WHERE registration_cycle_id IN
      <foreach collection="cycleIds" item="cycleId"
               open="(" separator="," close=")">#{cycleId}</foreach>
        AND status='PENDING' AND expires_at > UTC_TIMESTAMP(6)
      ORDER BY registration_cycle_id
      </script>
      """)
  List<PromotionOffer> selectPendingByCycles(@Param("cycleIds") List<Long> cycleIds);

  @Select(
      """
      <script>
      SELECT * FROM promotion_offer
      WHERE registration_cycle_id IN
      <foreach collection="cycleIds" item="cycleId"
               open="(" separator="," close=")">#{cycleId}</foreach>
      ORDER BY registration_cycle_id
      </script>
      """)
  List<PromotionOffer> selectByCycles(@Param("cycleIds") List<Long> cycleIds);
}
