package com.scott.payment.clearing.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 锁定清分 Mapper 的季度分片、状态 CAS、行锁、明细分表边界和定时 Outbox 持久化合同。
 */
class ClearingPersistenceMapperContractTest {

    private static final List<Class<?>> MAPPER_TYPES = List.of(
            ClearingFeeTierAccumulatorMapper.class,
            ClearingFeeVersionSnapshotMapper.class,
            ClearingReserveMapper.class,
            ClearingTransactionContextMapper.class,
            ClearingTransactionDetailMapper.class,
            ClearingTransactionEventOutboxMapper.class,
            ClearingTransactionFinanceStateMapper.class,
            ClearingTransactionIdempotencyMapper.class,
            ClearingTransactionMerchantSnapshotMapper.class,
            ClearingTransactionOperationMapper.class,
            ClearingTransactionAbnormalEventMapper.class,
            ClearingSettlementCandidateMapper.class,
            ClearingLabelPrincipalRepairMapper.class,
            ClearingLabelPrincipalRepairDependencyAuditMapper.class,
            ClearingLabelPrincipalRepairReserveStateAuditMapper.class,
            ClearingTierPeriodReplayMapper.class,
            ClearingCompensationMapper.class);

    private static final Set<String> SHARDED_TABLES = Set.of(
            "transaction_operation",
            "transaction_merchant_snapshot",
            "transaction_payment_method_info",
            "transaction_flow_event",
            "transaction_order",
            "transaction_finance_state",
            "transaction_clearing_detail",
            "transaction_reserve_clearing_detail",
            "transaction_reserve_clearing_state",
            "transaction_abnormal_event",
            "transaction_event_outbox");

    @Test
    void allAnnotatedSqlShouldUseBoundParametersWithoutTextInterpolation() {
        MAPPER_TYPES.stream()
                .flatMap(type -> Arrays.stream(type.getDeclaredMethods()))
                .map(ClearingPersistenceMapperContractTest::sql)
                .filter(value -> !value.isBlank())
                .forEach(value -> assertThat(value).doesNotContain("${"));
    }

    @Test
    void everyShardedTableAccessShouldCarryTransactionDateTime() {
        MAPPER_TYPES.stream()
                .flatMap(type -> Arrays.stream(type.getDeclaredMethods()))
                .forEach(method -> {
                    String value = sql(method);
                    SHARDED_TABLES.stream()
                            .filter(value::contains)
                            .forEach(table -> assertThat(value)
                                    .as("%s.%s access to %s", method.getDeclaringClass().getSimpleName(),
                                            method.getName(), table)
                                    .contains("transaction_date_time")
                                    .doesNotContain("${"));
                });
    }

    @Test
    void financeStateMutationsShouldRequireStatusOwnerAndVersionCas() {
        String claim = sql(methodNamed(ClearingTransactionFinanceStateMapper.class, "claimProcessing"));
        assertThat(claim)
                .contains("id = #{id}")
                .contains("transaction_id = #{transactionId}")
                .contains("transaction_date_time = #{transactionDateTime}")
                .contains("clearing_status IN ('NOT_CLEARED', 'PENDING', 'WAITING_SOURCE', 'FAILED')")
                .contains("processing_owner = #{processingOwner}")
                .contains("processing_deadline = #{processingDeadline}")
                .contains("version = #{expectedVersion}")
                .contains("version = version + 1");

        String complete = sql(methodNamed(ClearingTransactionFinanceStateMapper.class, "completeProcessing"));
        assertThat(complete)
                .contains("id = #{id}")
                .contains("transaction_id = #{transactionId}")
                .contains("clearing_status = 'PROCESSING'")
                .contains("processing_owner = #{processingOwner}")
                .contains("processing_deadline >= #{now}")
                .contains("version = #{expectedVersion}")
                .contains("transaction_date_time = #{transactionDateTime}");

        String failure = sql(methodNamed(ClearingTransactionFinanceStateMapper.class, "recordFailure"));
        assertThat(failure)
                .contains("id = #{id}")
                .contains("transaction_id = #{transactionId}")
                .contains("clearing_status = 'PROCESSING'")
                .contains("processing_owner = #{processingOwner}")
                .contains("version = #{expectedVersion}")
                .contains("transaction_date_time = #{transactionDateTime}")
                .contains("next_retry_time = #{nextRetryTime}");
    }

    @Test
    void financeReserveOrderAndTierReadsShouldUseSingleRowLocks() {
        assertLock(ClearingTransactionFinanceStateMapper.class, "selectForUpdate",
                "transaction_finance_state", "transaction_date_time = #{transactionDateTime}");
        assertLock(ClearingReserveMapper.class, "selectStateForUpdate",
                "transaction_reserve_clearing_state",
                "transaction_date_time = #{originalTransactionDateTime}");
        assertLock(ClearingTransactionContextMapper.class, "selectOrderForUpdate",
                "transaction_order", "transaction_date_time = #{transactionDateTime}");
        assertLock(ClearingFeeTierAccumulatorMapper.class, "selectForUpdateBatch",
                "fee_tier_accumulator", "period_key = #{periodKey}");
        assertThat(sql(methodNamed(ClearingFeeTierAccumulatorMapper.class, "selectForUpdateBatch")))
                .contains("fee_rule_id IN", "ORDER BY fee_rule_id ASC");
    }

    @Test
    void transactionAndReserveDetailsShouldRemainPhysicallySeparated() {
        String transactionInsert = sql(methodNamed(ClearingTransactionDetailMapper.class, "insertBatch"));
        assertThat(transactionInsert)
                .contains("INSERT INTO transaction_clearing_detail")
                .contains("payment_type", "payment_method", "#{row.paymentType}", "#{row.paymentMethod}")
                .contains("#{row.transactionDateTime}")
                .doesNotContain("transaction_reserve_clearing_detail");

        String reserveInsert = sql(methodNamed(ClearingReserveMapper.class, "insertDetail"));
        assertThat(reserveInsert)
                .contains("INSERT INTO transaction_reserve_clearing_detail")
                .contains("payment_type", "payment_method", "#{row.paymentType}", "#{row.paymentMethod}")
                .contains("#{row.transactionDateTime}")
                .doesNotContain("INSERT INTO transaction_clearing_detail");
    }

    @Test
    void reserveReturnShouldProtectAmountInvariantAndStatusTransition() {
        String applyReturn = sql(methodNamed(ClearingReserveMapper.class, "applyReturn"));

        assertThat(applyReturn)
                .contains("version = #{expectedVersion}")
                .contains("reserve_status = 'OPEN'")
                .contains("#{returnAmount} > 0")
                .contains("retained_amount + debit_adjustment_amount")
                .contains("returned_amount + released_amount + credit_adjustment_amount + remaining_amount")
                .contains("retained_amount >= returned_amount + released_amount + credit_adjustment_amount + #{returnAmount}")
                .contains("remaining_amount = #{remainingAmount} + #{returnAmount}")
                .contains("#{reserveStatus} = 'OPEN' AND #{remainingAmount} > 0")
                .contains("#{reserveStatus} = 'FULLY_RETURNED' AND #{remainingAmount} = 0");
    }

    @Test
    void outboxInsertShouldPersistScheduledDeliveryPayloadAndShardFields() {
        String outboxInsert = sql(methodNamed(ClearingTransactionEventOutboxMapper.class, "insertLogical"));
        assertThat(outboxInsert)
                .contains("delivery_mode", "deliver_at", "payload_json", "next_retry_time")
                .contains("transaction_date_time", "transaction_utc_time", "transaction_time_zone")
                .contains("#{row.deliveryMode}", "#{row.deliverAt}", "#{row.payloadJson}")
                .contains("#{row.nextRetryTime}", "#{row.transactionDateTime}")
                .doesNotContain("${");
    }

    @Test
    void idempotentOutboxInsertShouldNotSuppressNonDuplicateDatabaseErrors() {
        String outboxInsert = sql(methodNamed(ClearingTransactionEventOutboxMapper.class, "insertLogical"));
        String identityLock = sql(methodNamed(
                ClearingTransactionEventOutboxMapper.class, "selectByEventNoForUpdate"));

        assertThat(outboxInsert)
                .contains("INSERT INTO transaction_event_outbox")
                .doesNotContain("INSERT IGNORE");
        assertThat(identityLock)
                .contains("event_no = #{eventNo}")
                .contains("transaction_date_time = #{transactionDateTime}")
                .contains("FOR UPDATE");
    }

    @Test
    void idempotentInitializersShouldOnlyAbsorbUniqueKeyDuplicates() {
        assertDuplicateOnlyInsert(ClearingTransactionFinanceStateMapper.class, "insertIfAbsent");
        assertDuplicateOnlyInsert(ClearingFeeTierAccumulatorMapper.class, "insertIfAbsentBatch");
        assertDuplicateOnlyInsert(ClearingSettlementCandidateMapper.class, "insertIdempotent");
    }

    @Test
    void labelPrincipalDependencyMigrationShouldRequireFrozenUnclaimedReserveRelease() {
        String migration = sql(methodNamed(
                ClearingSettlementCandidateMapper.class, "migrateReserveHoldDependency"));

        assertThat(migration)
                .contains("dependency.id = #{dependencyId}")
                .contains("dependency.dependency_type = 'RESERVE_HOLD_POSTED'")
                .contains("dependent.source_type = 'RESERVE_RELEASE'")
                .contains("dependent.candidate_status = 'READY'")
                .contains("dependent.settlement_batch_no IS NULL")
                .contains("dependent.claimed_time IS NULL")
                .contains("dependent.posted_time IS NULL")
                .contains("dependent.version = #{expectedDependentCandidateVersion}");
    }

    @Test
    void labelPrincipalReserveStateMigrationShouldOnlyChangeFrozenHoldReference() {
        String migration = sql(methodNamed(ClearingReserveMapper.class, "migrateHoldReference"));

        assertThat(migration)
                .contains("original_hold_detail_no = #{newHoldDetailNo}")
                .contains("version = version + 1")
                .contains("id = #{reserveStateRowId}")
                .contains("reserve_state_id = #{reserveStateId}")
                .contains("original_transaction_id = #{originalTransactionId}")
                .contains("transaction_date_time = #{originalTransactionDateTime}")
                .contains("original_hold_detail_no = #{oldHoldDetailNo}")
                .contains("version = #{expectedVersion}")
                .doesNotContain("remaining_amount =", "retained_amount =", "reserve_status =");
    }

    @Test
    void tierAccumulatorDeltaShouldBatchRuleUpdatesWithIndependentVersionCas() {
        String applyDelta = sql(methodNamed(ClearingFeeTierAccumulatorMapper.class, "applyDeltas"));

        assertThat(applyDelta)
                .contains("accumulated_count = accumulated_count + 1")
                .contains("CASE fee_rule_id")
                .contains("fee_rule_id = #{delta.feeRuleId}")
                .contains("version = #{delta.expectedVersion}")
                .contains("#{delta.amountDelta} &gt;= 0");
    }

    @Test
    void tierPeriodReplayShouldUseStableShardQueriesAndRuleScopedReset() {
        String periodItems = sql(methodNamed(ClearingTierPeriodReplayMapper.class, "selectPeriodItems"));
        assertThat(periodItems)
                .contains("op.operation_id = fs.operation_id")
                .contains("fs.transaction_date_time >= #{periodStart}")
                .contains("fs.transaction_date_time < #{periodEnd}")
                .contains("ORDER BY op.clearing_complete_time ASC, fs.transaction_id ASC")
                .contains("FOR UPDATE")
                .doesNotContain("(SELECT COUNT(1) FROM transaction_reserve_clearing_detail");

        String reserveGate = sql(methodNamed(
                ClearingTierPeriodReplayMapper.class, "countActiveReserveDetails"));
        assertThat(reserveGate)
                .contains("JOIN transaction_reserve_clearing_detail rd")
                .contains("rd.transaction_date_time = fs.transaction_date_time")
                .contains("rd.clearing_revision = fs.clearing_revision")
                .contains("fs.transaction_date_time >= #{periodStart}")
                .contains("fs.transaction_date_time < #{periodEnd}")
                .contains("rd.record_status = 'ACTIVE'")
                .doesNotContain("${");

        String reset = sql(methodNamed(ClearingFeeTierAccumulatorMapper.class, "resetPeriod"));
        assertThat(reset)
                .contains("fee_rule_id IN")
                .contains("<foreach collection=\"feeRuleIds\"")
                .contains("period_key = #{periodKey}")
                .doesNotContain("${");
    }

    @Test
    void operationAndOrderProjectionUpdatesShouldUseShardAndVersionCas() {
        String operationRead = sql(methodNamed(
                ClearingTransactionOperationMapper.class, "selectByTransaction"));
        assertThat(operationRead)
                .contains("label_currency", "label_amount", "label_currency_exponent")
                .contains("transaction_currency", "transaction_amount", "currency_exponent");

        String operationUpdate = sql(methodNamed(
                ClearingTransactionOperationMapper.class, "updateClearingProjection"));
        assertThat(operationUpdate)
                .contains("transaction_date_time = #{transactionDateTime}")
                .contains("version = #{expectedVersion}")
                .contains("clearing_status IN ('NOT_CLEARED', 'PENDING', 'FAILED')")
                .contains("version = version + 1");

        String orderUpdate = sql(methodNamed(
                ClearingTransactionContextMapper.class, "updateOrderClearingProjection"));
        assertThat(orderUpdate)
                .contains("transaction_date_time = #{transactionDateTime}")
                .contains("version = #{expectedVersion}")
                .contains("version = version + 1")
                .contains("deleted = 0");
    }

    @Test
    void clearingLoadsAndRecoversWalletsWithFrozenFees() {
        var dataSource = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE transaction_operation (
                    id BIGINT PRIMARY KEY, transaction_id VARCHAR(64), operation_id VARCHAR(64),
                    merchant_id VARCHAR(64), merchant_order_no VARCHAR(64), source_transaction_id VARCHAR(64),
                    transaction_type VARCHAR(32), transaction_status VARCHAR(32), label_currency VARCHAR(3),
                    label_amount DECIMAL(20,6), label_currency_exponent INT, approved_currency VARCHAR(3),
                    approved_amount DECIMAL(20,6), transaction_currency VARCHAR(3), transaction_amount DECIMAL(20,6),
                    currency_exponent INT, transaction_date_time TIMESTAMP(3), transaction_utc_time TIMESTAMP(3),
                    transaction_time_zone VARCHAR(32), version INT, clearing_status VARCHAR(32), deleted INT,
                    channel_code VARCHAR(32), channel_order_no VARCHAR(64)
                )
                """);
        jdbc.execute("""
                CREATE TABLE transaction_finance_state (
                    id BIGINT, transaction_id VARCHAR(64), transaction_date_time TIMESTAMP(3), deleted INT,
                    finance_state_id VARCHAR(64), clearing_status VARCHAR(32), clearing_revision INT,
                    clearing_retry_count INT, next_retry_time TIMESTAMP(3), last_failure_code VARCHAR(32),
                    processing_deadline TIMESTAMP(3), version INT, clearing_request_time TIMESTAMP(3),
                    create_time TIMESTAMP(3)
                )
                """);
        var time = LocalDateTime.of(2026, 11, 24, 11, 0);
        String insert = """
                INSERT INTO transaction_operation (id, transaction_id, transaction_status, transaction_date_time,
                    clearing_status, deleted, channel_code, channel_order_no)
                VALUES (?, ?, 'SUCCESS', ?, 'NOT_CLEARED', 0, ?, ?)
                """;
        jdbc.update(insert, 1, "WALLET", time, "SCOTT_CHANNEL_A", "DEV-IW-2611241101233460000013");
        jdbc.update(insert, 2, "CARD", time, "SCOTT_CHANNEL_A", "CMA-REAL-CARD");
        jdbc.update(insert, 3, "NO_ROUTE", time, null, null);
        jdbc.update(insert, 4, "WALLET-FROZEN", time, "SCOTT_CHANNEL_A", "DEV-IW-2611241101233460000014");
        jdbc.update("UPDATE transaction_operation SET operation_id = 'OP-4', merchant_id = '200045' WHERE id = 4");
        jdbc.execute("""
                CREATE TABLE transaction_merchant_snapshot (
                    transaction_id VARCHAR(64), transaction_date_time TIMESTAMP(3), operation_id VARCHAR(64),
                    merchant_id VARCHAR(64), fee_plan_version_id BIGINT, fee_snapshot_hash VARCHAR(64)
                )
                """);
        jdbc.update("INSERT INTO transaction_merchant_snapshot VALUES (?, ?, 'OP-4', '200045', 11, 'digest')",
                "WALLET-FROZEN", time);
        var configuration = new Configuration(new Environment("wallet-test", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(ClearingCompensationMapper.class);
        configuration.addMapper(ClearingTransactionOperationMapper.class);
        try (var session = new SqlSessionFactoryBuilder().build(configuration).openSession()) {
            var lookup = session.getMapper(ClearingTransactionOperationMapper.class);
            assertThat(lookup.selectByTransaction("WALLET", time)).isNull();
            assertThat(lookup.selectByTransaction("WALLET-FROZEN", time)).isNotNull();
            assertThat(lookup.selectByTransaction("CARD", time)).isNotNull();
            var compensation = session.getMapper(ClearingCompensationMapper.class);
            assertThat(compensation.selectCandidates(time.minusHours(1), time.plusHours(1), null, null,
                    time, time, 20)).extracting(candidate -> candidate.getTransactionId())
                    .containsExactly("CARD", "NO_ROUTE", "WALLET-FROZEN");
        }
    }

    @Test
    void anomalyAndSettlementCandidateMutationsShouldKeepTheirScopeAndCasGuards() {
        String anomalyUpsert = sql(methodNamed(
                ClearingTransactionAbnormalEventMapper.class, "upsertOccurrence"));
        assertThat(anomalyUpsert)
                .contains("INSERT INTO transaction_abnormal_event")
                .contains("#{row.transactionDateTime}")
                .contains("ON DUPLICATE KEY UPDATE")
                .doesNotContain("${");

        String anomalyResolve = sql(methodNamed(
                ClearingTransactionAbnormalEventMapper.class, "resolveActiveClearingCases"));
        assertThat(anomalyResolve)
                .contains("transaction_date_time = #{transactionDateTime}")
                .contains("abnormal_type IN")
                .contains("event_status IN ('OPEN', 'PROCESSING')")
                .contains("deleted = 0");

        String candidateSupersede = sql(methodNamed(
                ClearingSettlementCandidateMapper.class, "supersedeReady"));
        assertThat(candidateSupersede)
                .contains("candidate_status = 'READY'")
                .contains("settlement_batch_no IS NULL")
                .contains("version = #{expectedVersion}")
                .contains("version = version + 1");
    }

    private static void assertLock(Class<?> type, String methodName, String table, String routeCondition) {
        String value = sql(methodNamed(type, methodName));
        assertThat(value)
                .contains("FROM " + table)
                .contains(routeCondition)
                .contains("FOR UPDATE")
                .doesNotContain("${");
    }

    private static void assertDuplicateOnlyInsert(Class<?> type, String methodName) {
        assertThat(sql(methodNamed(type, methodName)))
                .contains("INSERT INTO")
                .contains("ON DUPLICATE KEY UPDATE")
                .doesNotContain("INSERT IGNORE");
    }

    private static Method methodNamed(Class<?> type, String name) {
        return Arrays.stream(type.getDeclaredMethods())
                .filter(method -> method.getName().equals(name))
                .findFirst()
                .orElseThrow();
    }

    private static String sql(Method method) {
        Select select = method.getAnnotation(Select.class);
        if (select != null) {
            return String.join("\n", select.value());
        }
        Insert insert = method.getAnnotation(Insert.class);
        if (insert != null) {
            return String.join("\n", insert.value());
        }
        Update update = method.getAnnotation(Update.class);
        if (update != null) {
            return String.join("\n", update.value());
        }
        Delete delete = method.getAnnotation(Delete.class);
        return delete == null ? "" : String.join("\n", delete.value());
    }
}
