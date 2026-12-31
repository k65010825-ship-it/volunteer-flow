package com.volunteerflow.registration;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Claims expired offer leases via SKIP LOCKED and processes each in its own transaction. */
@Component
@Profile("!test")
@ConditionalOnProperty(
    name = "volunteerflow.maintenance.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class PromotionExpiryJob {
  private static final Logger log = LoggerFactory.getLogger(PromotionExpiryJob.class);
  private final PromotionExpiryClaimService claims;
  private final PromotionExpiryService expiry;

  @Autowired
  public PromotionExpiryJob(PromotionExpiryClaimService claims, PromotionExpiryService expiry) {
    this.claims = claims;
    this.expiry = expiry;
  }

  public PromotionExpiryJob(
      PromotionOfferMapper offers,
      PromotionExpiryService expiry,
      PromotionExpiryProperties properties) {
    this(new PromotionExpiryClaimService(offers, properties), expiry);
  }

  @Scheduled(fixedDelayString = "${volunteerflow.registration.promotion-expiry.scan-delay:30s}")
  public int expireBatch() {
    String workerId = UUID.randomUUID().toString();
    int processed = 0;
    for (Long offerId : claims.claimExpiredBatch(workerId)) {
      try {
        if (expiry.expireOne(offerId)) {
          processed++;
        }
      } catch (RuntimeException exception) {
        // A failed item is retried after lease expiry; committed predecessors stay committed.
        log.warn("Failed to expire promotion offer {}; continuing batch", offerId, exception);
      }
    }
    return processed;
  }
}
