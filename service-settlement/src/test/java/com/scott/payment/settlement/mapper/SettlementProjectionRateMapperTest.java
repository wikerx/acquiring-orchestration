package com.scott.payment.settlement.mapper;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.scott.payment.settlement.entity.SettlementProjectionTaskDO;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用真实 Mapper 核对单一清分修订、费用跟踪行和最终财务行，防止按负金额推断没有发生换汇。
 */
class SettlementProjectionRateMapperTest {

    @Test
    void requiresOneFixedFeeAndBothMatchingPostedLines() throws Exception {
        var ds = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:fee_evidence;MODE=MySQL", "sa", "");
        var cfg = new MybatisConfiguration(new Environment("fee", new JdbcTransactionFactory(), ds));
        cfg.addMapper(SettlementProjectionRateMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        try (var session = factory.openSession(true);
             var sql = session.getConnection().createStatement()) {
            sql.execute("""
                    CREATE TABLE transaction_clearing_detail (
                        clearing_detail_no VARCHAR, transaction_id VARCHAR, transaction_date_time TIMESTAMP,
                        clearing_revision INT, record_status VARCHAR, merchant_id VARCHAR, operation_id VARCHAR,
                        item_type VARCHAR, fee_category VARCHAR, component_type VARCHAR,
                        direction VARCHAR, currency VARCHAR, currency_exponent INT, amount DECIMAL(20,6))
                    """);
            sql.execute("""
                    INSERT INTO transaction_clearing_detail VALUES
                    ('F','T','2026-12-01 10:00:00',1,'ACTIVE','M','OP','PLATFORM_FEE','RISK_FEE',
                     'FIXED','DEBIT','USD',2,0.25)
                    """);
            sql.execute("""
                    CREATE TABLE settlement_batch (settlement_batch_no VARCHAR, batch_type VARCHAR, batch_status VARCHAR,
                        merchant_id VARCHAR, target_currency VARCHAR, target_currency_exponent INT)
                    """);
            sql.execute("INSERT INTO settlement_batch VALUES ('B','REGULAR','POSTED','M','USD',2)");
            sql.execute("""
                    CREATE TABLE settlement_batch_rate (id BIGINT, settlement_batch_no VARCHAR, rate_type VARCHAR,
                        rate_status VARCHAR, direct_rate DECIMAL(24,12), source_currency VARCHAR, target_currency VARCHAR)
                    """);
            sql.execute("INSERT INTO settlement_batch_rate VALUES (1,'B','SETTLEMENT','LOCKED',1,'USD','USD')");
            sql.execute("""
                    CREATE TABLE settlement_result_item (
                        settlement_batch_no VARCHAR, candidate_id BIGINT, merchant_id VARCHAR, settlement_batch_rate_id BIGINT,
                        source_transaction_id VARCHAR, source_transaction_date_time TIMESTAMP, source_detail_type VARCHAR,
                        source_currency VARCHAR, target_currency VARCHAR, source_currency_exponent INT, target_currency_exponent INT,
                        source_amount DECIMAL(20,6), target_amount DECIMAL(20,6), fee_category VARCHAR, direction VARCHAR,
                        fee_group_no VARCHAR, result_role VARCHAR, result_item_type VARCHAR, source_detail_no VARCHAR)
                    """);
            sql.execute("""
                    INSERT INTO settlement_result_item VALUES
                    ('B',1,'M',1,'T','2026-12-01 10:00:00','TRANSACTION_CLEARING','USD','USD',2,2,
                     0.25,0.25,'RISK_FEE','DEBIT','G','TRACE','FEE_COMPONENT','F'),
                    ('B',1,'M',1,'T','2026-12-01 10:00:00','TRANSACTION_CLEARING','USD','USD',2,2,
                     0.25,0.25,'RISK_FEE','DEBIT','G','FINANCIAL_COMPONENT','FEE_GROUP_FINAL','G')
                    """);
            var task = new SettlementProjectionTaskDO();
            task.setTransactionId("T");
            task.setTransactionDateTime(LocalDateTime.of(2026, 12, 1, 10, 0));
            task.setOperationId("OP");
            task.setMerchantId("M");
            task.setClearingRevision(1);
            task.setSettlementBatchNo("B");
            task.setCandidateId(1L);
            task.setSettlementCurrency("USD");
            task.setSettlementAmount(new BigDecimal("-0.25"));
            var mapper = session.getMapper(SettlementProjectionRateMapper.class);
            assertThat(mapper.selectOnlyFixedFee(task)).isEqualTo("F");
            assertThat(mapper.countVerifiedFeeLines(task, "JPY", "F")).isEqualTo(2);
            assertThat(mapper.countVerifiedFeeLines(task, "JPY", "OTHER")).isNull();
            sql.execute("INSERT INTO transaction_clearing_detail SELECT * FROM transaction_clearing_detail");
            sql.execute("UPDATE settlement_result_item SET target_amount=0.26 WHERE result_role='TRACE'");
            session.clearCache();
            assertThat(mapper.selectOnlyFixedFee(task)).isNull();
            assertThat(mapper.countVerifiedFeeLines(task, "JPY", "F")).isNull();
            sql.execute("UPDATE settlement_result_item SET target_amount=0.25");
            sql.execute("INSERT INTO settlement_result_item SELECT * FROM settlement_result_item WHERE result_role='TRACE'");
            session.clearCache();
            assertThat(mapper.countVerifiedFeeLines(task, "JPY", "F")).isNull();
        }
    }
}
