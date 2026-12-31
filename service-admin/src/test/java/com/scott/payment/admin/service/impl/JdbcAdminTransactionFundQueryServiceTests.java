package com.scott.payment.admin.service.impl;

import com.scott.payment.component.db.sharding.TransactionLogicalReadExecutor;
import com.scott.payment.component.db.sharding.TransactionShardingProperties;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 管理端交易资金查询测试，验证副本读作用域、资金动作范围、结算状态和标签币种隔离。
 */
class JdbcAdminTransactionFundQueryServiceTests {

    /**
     * 成功且未结算的正向和逆向动作应按标签币种计算净额，其他动作和商户必须排除。
     */
    @Test
    void shouldAggregateOnlySuccessfulUnsettledFundActionsByLabelCurrency() {
        JdbcDataSource dataSource = dataSource("admin-pending-balance");
        JdbcTemplate jdbc = prepareTransactionOperationTable(dataSource);
        insert(jdbc, "merchant-a", "PAYMENT", "SUCCESS", "NOT_SETTLED", "USD", "100.00", 0);
        insert(jdbc, "merchant-a", "REFUND", "SUCCESS", "NOT_SETTLED", "USD", "20.00", 0);
        insert(jdbc, "merchant-a", "CAPTURE", "SUCCESS", "NOT_SETTLED", "EUR", "50.00", 0);
        insert(jdbc, "merchant-a", "AUTHORIZATION", "SUCCESS", "NOT_SETTLED", "USD", "999.00", 0);
        insert(jdbc, "merchant-a", "VOID", "SUCCESS", "NOT_SETTLED", "USD", "999.00", 0);
        insert(jdbc, "merchant-a", "PAYMENT", "FAILED", "NOT_SETTLED", "USD", "999.00", 0);
        insert(jdbc, "merchant-a", "PAYMENT", "SUCCESS", "SETTLED", "USD", "999.00", 0);
        insert(jdbc, "merchant-a", "PAYMENT", "SUCCESS", "NOT_SETTLED", "USD", "999.00", 1);
        insert(jdbc, "merchant-b", "PAYMENT", "SUCCESS", "NOT_SETTLED", "USD", "999.00", 0);
        TransactionLogicalReadExecutor readExecutor = executingReadExecutor();
        JdbcAdminTransactionFundQueryService service = service(dataSource, readExecutor);

        var balances = service.sumPendingBalances("merchant-a");

        assertThat(balances).extracting("currency", "amount").containsExactly(
                org.assertj.core.groups.Tuple.tuple("EUR", new BigDecimal("50.000000")),
                org.assertj.core.groups.Tuple.tuple("USD", new BigDecimal("80.000000")));
        verify(readExecutor).read(any());
        verify(readExecutor, never()).readPrimary(any());
    }

    /** 同币种完全抵消仍保留零净额，没有合格交易的商户不应生成余额行。 */
    @Test
    void shouldDistinguishZeroPendingBalanceFromNoTransactions() {
        JdbcDataSource dataSource = dataSource("admin-pending-zero");
        JdbcTemplate jdbc = prepareTransactionOperationTable(dataSource);
        insert(jdbc, "merchant-a", "CAPTURE", "SUCCESS", "NOT_SETTLED", "USD", "1.000001", 0);
        insert(jdbc, "merchant-a", "REFUND", "SUCCESS", "NOT_SETTLED", "USD", "1.000001", 0);
        var service = service(dataSource, executingReadExecutor());

        assertThat(service.sumPendingBalances("merchant-a")).singleElement().satisfies(balance -> {
            assertThat(balance.getMerchantId()).isEqualTo("merchant-a");
            assertThat(balance.getCurrency()).isEqualTo("USD");
            assertThat(balance.getAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        });
        assertThat(service.sumPendingBalances("merchant-b")).isEmpty();
    }

    /**
     * 保证金清分生成后立即计入；释放候选只有最终入账后才从原币种余额移除。
     */
    @Test
    void shouldAggregateReserveUntilReserveSettlementIsPosted() {
        JdbcDataSource dataSource = dataSource("admin-reserve-balance");
        JdbcTemplate jdbc = prepareReserveTables(dataSource);
        insertReserveState(jdbc, "merchant-a", "RS-USD-OPEN", "USD", "10.00", "0.00", "OPEN");
        insertReserveState(jdbc, "merchant-a", "RS-EUR-OPEN", "EUR", "7.00", "0.00", "OPEN");
        insertReserveState(jdbc, "merchant-a", "RS-USD-READY", "USD", "0.00", "4.00", "FULLY_RELEASED");
        insertReserveCandidate(jdbc, "RS-USD-READY", "READY", null);
        insertReserveState(jdbc, "merchant-a", "RS-GBP-POSTED", "GBP", "0.00", "5.00", "FULLY_RELEASED");
        insertSettlementBatch(jdbc, "SB-POSTED", "POSTED");
        insertReserveCandidate(jdbc, "RS-GBP-POSTED", "POSTED", "SB-POSTED");
        insertReserveState(jdbc, "merchant-a", "RS-JPY-REVERSED", "JPY", "0.00", "6.00", "FULLY_RELEASED");
        insertSettlementBatch(jdbc, "SB-REVERSED", "REVERSED");
        insertReserveCandidate(jdbc, "RS-JPY-REVERSED", "POSTED", "SB-REVERSED");
        insertReserveState(jdbc, "merchant-b", "RS-OTHER", "USD", "99.00", "0.00", "OPEN");
        JdbcAdminTransactionFundQueryService service = service(dataSource, executingReadExecutor());

        var balances = service.sumUnsettledReserveBalances("merchant-a");

        assertThat(balances).extracting("currency", "amount").containsExactly(
                org.assertj.core.groups.Tuple.tuple("EUR", new BigDecimal("7.000000")),
                org.assertj.core.groups.Tuple.tuple("JPY", new BigDecimal("6.000000")),
                org.assertj.core.groups.Tuple.tuple("USD", new BigDecimal("14.000000")));
    }

    /**
     * 历史成功资金动作即使已经结算，也必须阻止结算币种被直接修改。
     */
    @Test
    void shouldDetectHistoricalSuccessfulFundActivity() {
        JdbcDataSource dataSource = dataSource("admin-fund-activity");
        JdbcTemplate jdbc = prepareTransactionOperationTable(dataSource);
        insert(jdbc, "merchant-a", "PAYMENT", "SUCCESS", "SETTLED", "USD", "100.00", 0);
        insert(jdbc, "merchant-b", "AUTHORIZATION", "SUCCESS", "NOT_SETTLED", "USD", "100.00", 0);
        JdbcAdminTransactionFundQueryService service = service(dataSource, executingReadExecutor());

        assertThat(service.hasSuccessfulFundTransaction("merchant-a")).isTrue();
        assertThat(service.hasSuccessfulFundTransaction("merchant-b")).isFalse();
    }

    /** 旧版已入账不抵消新增留存，重开后再次释放只计当前明细，批次冲正时恢复该笔。 */
    @Test
    void shouldTrackReopenedReserveAndEachReleaseIndependently() {
        JdbcDataSource dataSource = dataSource("admin-reserve-rounds");
        JdbcTemplate jdbc = prepareReserveTables(dataSource);
        var service = service(dataSource, executingReadExecutor());
        insertReserveState(jdbc, "merchant-a", "RS", "USD", "3", "10", "OPEN");
        insertSettlementBatch(jdbc, "B1", "POSTED");
        insertReserveCandidate(jdbc, "RS", "POSTED", "B1");
        assertThat(service.sumUnsettledReserveBalances("merchant-a")).singleElement()
                .satisfies(row -> assertThat(row.getAmount()).isEqualByComparingTo("3"));

        jdbc.update("UPDATE transaction_reserve_clearing_state SET reserve_status='FULLY_RELEASED', "
                + "remaining_amount=0, released_amount=13");
        insertRelease(jdbc, "merchant-a", "RS", "USD", "3", 3);
        insertRelease(jdbc, "merchant-b", "OTHER", "USD", "60", 3);
        insertSettlementBatch(jdbc, "B3", "POSTED");
        jdbc.update("""
                INSERT INTO settlement_candidate (source_type, source_business_id, candidate_status,
                    settlement_batch_no, merchant_id, source_revision, source_transaction_id, source_transaction_date_time)
                VALUES ('RESERVE_RELEASE', 'RS', 'POSTED', 'B3', 'merchant-a', 3, 'RS-3', '2026-08-19 00:00:01')
                """);
        assertThat(service.sumUnsettledReserveBalances("merchant-a")).singleElement()
                .satisfies(row -> assertThat(row.getAmount()).isEqualByComparingTo("3"));
        jdbc.update("UPDATE settlement_candidate SET source_transaction_date_time='2026-08-19 00:00:00' "
                + "WHERE source_revision=3");
        assertThat(service.sumUnsettledReserveBalances("merchant-a")).isEmpty();
        jdbc.update("UPDATE settlement_batch SET batch_status='REVERSED' WHERE settlement_batch_no='B3'");
        assertThat(service.sumUnsettledReserveBalances("merchant-a")).singleElement()
                .satisfies(row -> assertThat(row.getAmount()).isEqualByComparingTo("3"));
    }

    private JdbcAdminTransactionFundQueryService service(
            JdbcDataSource dataSource, TransactionLogicalReadExecutor readExecutor) {
        TransactionShardingProperties properties = new TransactionShardingProperties();
        properties.setPhysicalNodes(List.of("202603", "202604"));
        return new JdbcAdminTransactionFundQueryService(
                new NamedParameterJdbcTemplate(dataSource), readExecutor, properties,
                Clock.fixed(Instant.parse("2026-08-20T00:00:00Z"), ZoneId.of("Asia/Shanghai")));
    }

    private JdbcDataSource dataSource(String databaseName) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + databaseName + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        return dataSource;
    }

    private JdbcTemplate prepareTransactionOperationTable(JdbcDataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE transaction_operation (
                    merchant_id VARCHAR(64) NOT NULL,
                    transaction_date_time TIMESTAMP NOT NULL,
                    transaction_status VARCHAR(32) NOT NULL,
                    settlement_status VARCHAR(32) NOT NULL,
                    transaction_type VARCHAR(32) NOT NULL,
                    label_currency CHAR(3) NOT NULL,
                    label_amount DECIMAL(20,6) NOT NULL,
                    deleted TINYINT NOT NULL
                )
                """);
        return jdbc;
    }

    private JdbcTemplate prepareReserveTables(JdbcDataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE transaction_reserve_clearing_state (
                    reserve_state_id VARCHAR(64) NOT NULL,
                    merchant_id VARCHAR(64) NOT NULL,
                    reserve_currency CHAR(3) NOT NULL,
                    remaining_amount DECIMAL(20,6) NOT NULL,
                    released_amount DECIMAL(20,6) NOT NULL,
                    reserve_status VARCHAR(24) NOT NULL,
                    transaction_date_time TIMESTAMP NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE transaction_reserve_clearing_detail (
                    finance_state_id VARCHAR(64), merchant_id VARCHAR(64), reserve_currency CHAR(3),
                    released_amount DECIMAL(20,6), clearing_revision INT, transaction_id VARCHAR(64),
                    original_transaction_date_time TIMESTAMP, transaction_date_time TIMESTAMP,
                    reserve_action_type VARCHAR(16), record_status VARCHAR(16)
                )
                """);
        jdbc.execute("""
                CREATE TABLE settlement_candidate (
                    source_type VARCHAR(32) NOT NULL,
                    source_business_id VARCHAR(64) NOT NULL,
                    candidate_status VARCHAR(24) NOT NULL,
                    settlement_batch_no VARCHAR(64),
                    merchant_id VARCHAR(64), source_revision INT, source_transaction_id VARCHAR(64),
                    source_transaction_date_time TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE settlement_batch (
                    merchant_id VARCHAR(64) DEFAULT 'merchant-a',
                    settlement_batch_no VARCHAR(64) NOT NULL,
                    batch_status VARCHAR(24) NOT NULL
                )
                """);
        return jdbc;
    }

    private void insertReserveState(JdbcTemplate jdbc,
                                    String merchantId,
                                    String reserveStateId,
                                    String currency,
                                    String remainingAmount,
                                    String releasedAmount,
                                    String reserveStatus) {
        jdbc.update("""
                        INSERT INTO transaction_reserve_clearing_state (
                            reserve_state_id, merchant_id, reserve_currency, remaining_amount,
                            released_amount, reserve_status, transaction_date_time
                        ) VALUES (?, ?, ?, ?, ?, ?, TIMESTAMP '2026-08-18 10:00:00')
                        """,
                reserveStateId, merchantId, currency, new BigDecimal(remainingAmount),
                new BigDecimal(releasedAmount), reserveStatus);
        if (new BigDecimal(releasedAmount).signum() > 0) {
            insertRelease(jdbc, merchantId, reserveStateId, currency, releasedAmount, 1);
        }
    }

    /** 保证金释放以状态主键和修订号关联独立交易。 */
    private void insertRelease(JdbcTemplate jdbc, String merchantId, String stateId,
                               String currency, String amount, int revision) {
        jdbc.update("""
                INSERT INTO transaction_reserve_clearing_detail VALUES
                  (?, ?, ?, ?, ?, ?, '2026-08-18 10:00:00', '2026-08-19 00:00:00', 'RELEASE', 'ACTIVE')
                """, stateId, merchantId, currency, new BigDecimal(amount), revision, stateId + "-" + revision);
    }

    private void insertReserveCandidate(JdbcTemplate jdbc,
                                        String reserveStateId,
                                        String candidateStatus,
                                        String settlementBatchNo) {
        jdbc.update("""
                        INSERT INTO settlement_candidate (source_type, source_business_id, candidate_status,
                            settlement_batch_no, merchant_id, source_revision, source_transaction_id,
                            source_transaction_date_time)
                        VALUES ('RESERVE_RELEASE', ?, ?, ?, 'merchant-a', 1, ?, '2026-08-19 00:00:00')
                        """, reserveStateId, candidateStatus, settlementBatchNo, reserveStateId + "-1");
    }

    private void insertSettlementBatch(JdbcTemplate jdbc, String settlementBatchNo, String batchStatus) {
        jdbc.update("""
                        INSERT INTO settlement_batch (settlement_batch_no, batch_status)
                        VALUES (?, ?)
                        """, settlementBatchNo, batchStatus);
    }

    private void insert(JdbcTemplate jdbc,
                        String merchantId,
                        String transactionType,
                        String transactionStatus,
                        String settlementStatus,
                        String currency,
                        String amount,
                        int deleted) {
        jdbc.update("""
                        INSERT INTO transaction_operation (
                            merchant_id, transaction_date_time, transaction_status, settlement_status,
                            transaction_type, label_currency, label_amount, deleted
                        ) VALUES (?, TIMESTAMP '2026-08-18 10:00:00', ?, ?, ?, ?, ?, ?)
                        """,
                merchantId, transactionStatus, settlementStatus,
                transactionType, currency, new BigDecimal(amount), deleted);
    }

    private TransactionLogicalReadExecutor executingReadExecutor() {
        TransactionLogicalReadExecutor executor = mock(TransactionLogicalReadExecutor.class);
        when(executor.read(any())).thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(0).get());
        return executor;
    }
}
