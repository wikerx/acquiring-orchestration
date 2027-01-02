-- U14 历史待审人工核对清单。仅查询，不推断或回填提交人，不修改审批状态。
WITH actions AS (
    SELECT r.merchant_id, r.id, r.review_action, r.from_status, r.to_status,
           r.operator_id, r.operator_user_id, r.operator_app_code,
           ROW_NUMBER() OVER (PARTITION BY r.merchant_id ORDER BY r.id DESC) AS seq,
           LEAD(r.review_action) OVER (PARTITION BY r.merchant_id ORDER BY r.id DESC) AS previous_action,
           LEAD(r.to_status) OVER (PARTITION BY r.merchant_id ORDER BY r.id DESC) AS previous_status
    FROM merchant_review_record r
    JOIN base_merchant_info b ON b.merchant_id = r.merchant_id
    WHERE r.review_scope = 'ONBOARDING' AND b.review_status = 'PENDING' AND b.deleted = 0
), pending AS (
    SELECT b.merchant_id, r.id AS latest_record_id,
           CASE
               WHEN NOT (BINARY b.onboarding_status <=> 'PENDING_REVIEW') THEN 'STATUS_MISMATCH'
               WHEN r.id IS NULL OR r.id <= 0 OR BINARY r.review_action <> 'SUBMIT'
                    OR BINARY r.to_status <> 'PENDING'
                    OR BINARY r.from_status NOT IN ('NOT_SUBMITTED', 'SUPPLEMENT')
                    OR (r.previous_action IS NOT NULL AND
                        (BINARY r.previous_action <> 'SUPPLEMENT' OR BINARY r.previous_status <> 'SUPPLEMENT'
                         OR BINARY r.from_status <> 'SUPPLEMENT')) THEN 'UNVERIFIED_ROUND'
               WHEN r.operator_id IS NULL OR NOT REGEXP_LIKE(r.operator_id, '^[1-9][0-9]{0,18}$')
                    OR (CHAR_LENGTH(r.operator_id) = 19 AND r.operator_id > '9223372036854775807')
                    THEN 'INVALID_ACCOUNT'
               WHEN r.operator_app_code IS NULL AND r.operator_user_id IS NULL THEN
                   CASE WHEN a.user_id IS NULL OR a.user_id <= 0 THEN 'UNKNOWN_HISTORICAL_ACCOUNT' END
               WHEN NOT (BINARY r.operator_app_code <=> 'ADMIN') OR COALESCE(r.operator_user_id, 0) <= 0
                    THEN 'INVALID_OPERATOR'
           END AS reason
    FROM base_merchant_info b
    LEFT JOIN actions r ON r.merchant_id = b.merchant_id AND r.seq = 1
    LEFT JOIN sys_app app ON app.app_code = 'ADMIN' AND app.deleted = 0
    LEFT JOIN sys_account a ON a.app_id = app.id AND a.deleted = 0
        AND a.id = CAST(r.operator_id AS UNSIGNED)
    WHERE b.review_status = 'PENDING' AND b.deleted = 0
)
SELECT merchant_id, latest_record_id, reason FROM pending WHERE reason IS NOT NULL ORDER BY merchant_id;
