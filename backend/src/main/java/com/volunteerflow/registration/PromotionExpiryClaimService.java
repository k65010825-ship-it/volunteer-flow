package com.volunteerflow.registration;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claims expired promotion offers in a short standalone READ_COMMITTED SKIP LOCKED transaction
 * before per-offer processing acquires member -> position -> cycle -> offer locks.
 */
@Service
@Profile("!test")
public class PromotionExpiryClaimService {
  private final PromotionOfferMapper offers;
  private final PromotionExpiryProperties properties;

  public PromotionExpiryClaimService(
      PromotionOfferMapper offers, PromotionExpiryProperties properties) {
    this.offers = offers;
    this.properties = properties;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
  public List<Long> claimExpiredBatch(String workerId) {
    if (workerId == null || workerId.isBlank() || workerId.length() > 128) {
      throw new IllegalArgumentException("Invalid promotion expiry lease owner");
    }
    LocalDateTime now = offers.currentDatabaseTime();
    List<Long> ids = offers.selectClaimableExpiredIdsForUpdate(now, properties.getBatchSize());
    if (ids.isEmpty()) {
      return List.of();
    }
    LocalDateTime lockedUntil = now.plus(properties.getLease());
    if (offers.claimExpired(ids, workerId, lockedUntil, now) != ids.size()) {
      throw new IllegalStateException("Promotion expiry claim changed under lock");
    }
    return ids;
  }
}
