package com.volunteerflow.activity;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Defers cache eviction until the surrounding database transaction has committed. */
@Component
public class ActivityDetailCacheInvalidator {

  private final ActivityDetailCache cache;
  private final RegistrationFormCache formCache;

  public ActivityDetailCacheInvalidator(ActivityDetailCache cache) {
    this(cache, (RegistrationFormCache) null);
  }

  @Autowired
  public ActivityDetailCacheInvalidator(
      ActivityDetailCache cache, ObjectProvider<RegistrationFormCache> formCacheProvider) {
    this(cache, formCacheProvider.getIfAvailable());
  }

  ActivityDetailCacheInvalidator(ActivityDetailCache cache, RegistrationFormCache formCache) {
    this.cache = cache;
    this.formCache = formCache;
  }

  public void evictAfterCommit(Long activityId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        && TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              evictNow(activityId);
            }
          });
      return;
    }
    evictNow(activityId);
  }

  private void evictNow(Long activityId) {
    cache.evict(activityId);
    if (formCache != null) {
      formCache.evictActivity(activityId);
    }
  }
}
