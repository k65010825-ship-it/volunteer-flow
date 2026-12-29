ALTER TABLE registration_cycle
    ADD KEY idx_cycle_position_status_waitlist_seq (position_id, status, waitlist_sequence);

ALTER TABLE promotion_offer
    ADD KEY idx_promotion_offer_position_status_expires (position_id, status, expires_at);
