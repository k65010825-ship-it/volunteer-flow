ALTER TABLE refresh_session
    ADD COLUMN family_id BIGINT NULL COMMENT '刷新令牌家族ID' AFTER user_id,
    ADD COLUMN replaced_at DATETIME(6) NULL COMMENT '轮换替换时间' AFTER last_used_at;

UPDATE refresh_session
SET family_id = id
WHERE family_id IS NULL;

ALTER TABLE refresh_session
    MODIFY COLUMN family_id BIGINT NOT NULL COMMENT '刷新令牌家族ID',
    ADD KEY idx_refresh_session_family_id (family_id);

ALTER TABLE promotion_offer
    ADD COLUMN locked_by VARCHAR(128) NULL COMMENT '过期扫描租约持有者' AFTER reason,
    ADD COLUMN locked_until DATETIME(6) NULL COMMENT '过期扫描租约截止时间' AFTER locked_by,
    ADD KEY idx_promotion_offer_status_expiry_id (status, expires_at, id),
    ADD KEY idx_promotion_offer_status_lease_id (status, locked_until, id);
