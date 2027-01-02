-- U27 仅升级结算冲正申请表。MySQL 8.0.16+，暂停冲正写入并备份表结构和数据后，先迁移再部署。
-- DDL 隐式提交。回退优先保留兼容表结构，存在空流水主键的申请时禁止恢复 NOT NULL 或补造流水。
SET NAMES utf8mb4;
DROP PROCEDURE IF EXISTS migrate_u27_zero_net_reversal;
DELIMITER $$
CREATE PROCEDURE migrate_u27_zero_net_reversal()
BEGIN
    IF EXISTS (
        SELECT 1 FROM settlement_reversal_order
        WHERE (net_amount = 0 AND original_fund_ledger_id IS NOT NULL)
           OR (net_amount > 0 AND (original_fund_ledger_id IS NULL OR original_fund_ledger_id <= 0))
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'U27 conflicting reversal ledger identity, review required';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.table_constraints
        WHERE table_schema = DATABASE() AND table_name = 'settlement_reversal_order'
          AND constraint_name = 'chk_reversal_ledger_presence' AND constraint_type = 'CHECK'
    ) THEN
        ALTER TABLE settlement_reversal_order
            MODIFY COLUMN original_fund_ledger_id BIGINT NULL COMMENT '原结算资金流水主键，仅零净额冲正时为空',
            ADD CONSTRAINT chk_reversal_ledger_presence CHECK (
                (net_amount = 0 AND original_fund_ledger_id IS NULL)
                OR (net_amount > 0 AND original_fund_ledger_id IS NOT NULL AND original_fund_ledger_id > 0)
            );
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns c
        JOIN information_schema.table_constraints tc
          ON tc.table_schema = c.table_schema AND tc.table_name = c.table_name
        WHERE c.table_schema = DATABASE() AND c.table_name = 'settlement_reversal_order'
          AND c.column_name = 'original_fund_ledger_id' AND c.is_nullable = 'YES'
          AND tc.constraint_name = 'chk_reversal_ledger_presence' AND tc.enforced = 'YES'
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'U27 reversal ledger constraint missing or disabled';
    END IF;
END$$
DELIMITER ;
CALL migrate_u27_zero_net_reversal();
DROP PROCEDURE migrate_u27_zero_net_reversal;
