DROP TABLE IF EXISTS checkin_record;
DROP TABLE IF EXISTS checkin_session;

ALTER TABLE registration_cycle
    DROP COLUMN attendance_status;

DELETE FROM rbac_role_permission
WHERE permission_id IN (
    SELECT id FROM rbac_permission WHERE code IN ('checkin:create', 'checkin:manage')
);

DELETE FROM rbac_permission
WHERE code IN ('checkin:create', 'checkin:manage');
