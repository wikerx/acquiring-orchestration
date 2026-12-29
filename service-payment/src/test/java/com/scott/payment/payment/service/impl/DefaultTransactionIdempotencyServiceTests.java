package com.scott.payment.payment.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.entity.TransactionIdempotencyDO;
import com.scott.payment.payment.mapper.TransactionIdempotencyMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证首次交易请求幂等、商户订单流重开 CAS 和异步终态保护条件
 */
@ExtendWith(MockitoExtension.class)
class DefaultTransactionIdempotencyServiceTests {

    @BeforeAll
    static void initializeMybatisMetadata() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "idempotency-test"),
                TransactionIdempotencyDO.class);
    }

    /**
     * 交易幂等持久化替身，用于捕获状态与版本 CAS 条件。
     */
    @Mock
    private TransactionIdempotencyMapper idempotencyMapper;

    /**
     * FAILED 流守卫必须同时带主键、scope、key、状态和版本条件才能重新占用。
     */
    @Test
    void shouldRestartFailedMerchantOrderFlowWithVersionCas() {
        when(idempotencyMapper.update(isNull(), any())).thenReturn(1);
        DefaultTransactionIdempotencyService service = new DefaultTransactionIdempotencyService(idempotencyMapper);
        TransactionIdempotencyDO existing = record("MERCHANT_ORDER_FLOW", "M1:ORDER1", "FAILED");
        existing.setId(7L);
        existing.setVersion(3);
        TransactionIdempotencyDO replacement = record("MERCHANT_ORDER_FLOW", "M1:ORDER1", "PROCESSING");
        replacement.setMerchantOrderId("REQUEST-2");
        replacement.setTransactionId("TX-NEW");
        replacement.setOperationId("OP-NEW");
        replacement.setTransactionDateTime(LocalDateTime.of(2026, 8, 4, 14, 0));
        replacement.setTransactionUtcTime(LocalDateTime.of(2026, 8, 4, 6, 0));
        replacement.setTransactionTimeZone("Asia/Shanghai");
        replacement.setRequestFingerprint("sha256:test");
        replacement.setExpireTime(LocalDateTime.of(2026, 9, 3, 14, 0));
        replacement.setUpdateTime(LocalDateTime.of(2026, 8, 4, 14, 0));

        boolean restarted = service.tryRestartFailedFlow(existing, replacement);

        assertThat(restarted).isTrue();
        LambdaUpdateWrapper<TransactionIdempotencyDO> wrapper = capturedUpdateWrapper();
        assertThat(wrapper.getSqlSet()).contains("version = version + 1");
        assertThat(wrapper.getSqlSegment()).contains("idempotency_scope", "idempotency_key", "transaction_status", "version");
    }

    /**
     * 渠道终态同步必须覆盖后续动作，不能再按首次交易类型过滤 TRANSACTION_OPERATION。
     */
    @Test
    void shouldSynchronizeNonTerminalTransactionRecordsWithoutInitialTypeFilter() {
        when(idempotencyMapper.update(isNull(), any())).thenReturn(2);
        DefaultTransactionIdempotencyService service = new DefaultTransactionIdempotencyService(idempotencyMapper);

        int affectedRows = service.synchronizeInitialTransactionStatus(
                "TX-1", PaymentTransactionStatusEnum.SUCCESS.getCode());

        assertThat(affectedRows).isEqualTo(2);
        LambdaUpdateWrapper<TransactionIdempotencyDO> wrapper = capturedUpdateWrapper();
        assertThat(wrapper.getSqlSet()).contains("version = version + 1");
        assertThat(wrapper.getSqlSegment()).contains(
                "transaction_id", "idempotency_scope", "transaction_status", "deleted");
        assertThat(wrapper.getSqlSegment()).doesNotContain("transaction_type");
    }

    /**
     * 非终态目标不得通过异步同步接口覆盖幂等事实。
     */
    @Test
    void shouldRejectNonTerminalStatusSynchronization() {
        DefaultTransactionIdempotencyService service = new DefaultTransactionIdempotencyService(idempotencyMapper);

        int affectedRows = service.synchronizeInitialTransactionStatus(
                "TX-1", PaymentTransactionStatusEnum.PROCESSING.getCode());

        assertThat(affectedRows).isZero();
        verify(idempotencyMapper, never()).update(isNull(), any());
    }

    /** 旧动作在失败后迟到，不能向新一代订单守卫写入任何结果。 */
    @Test
    void shouldIgnoreLateFailureAfterOrderFlowChangedOwner() {
        TransactionIdempotencyDO current = record("MERCHANT_ORDER_FLOW", "M1:ORDER1", "PROCESSING");
        current.setTransactionId("TX-NEW");
        current.setOperationId("OP-NEW");
        current.setVersion(4);
        when(idempotencyMapper.selectOne(any())).thenReturn(current);

        new DefaultTransactionIdempotencyService(idempotencyMapper).complete(
                "MERCHANT_ORDER_FLOW", "M1:ORDER1", "OP-OLD", "TX-OLD", "FAILED", null, "USD", "{}");

        verify(idempotencyMapper, never()).update(isNull(), any());
    }

    /** 即使读取后守卫发生切换，写入条件仍须核对持有者和当时的版本。 */
    @Test
    void shouldCompareOrderFlowOwnerAndVersionOnCompletion() {
        TransactionIdempotencyDO current = record("MERCHANT_ORDER_FLOW", "M1:ORDER1", "PROCESSING");
        current.setTransactionId("TX-NEW");
        current.setOperationId("OP-NEW");
        current.setVersion(4);
        when(idempotencyMapper.selectOne(any())).thenReturn(current);

        new DefaultTransactionIdempotencyService(idempotencyMapper).complete(
                "MERCHANT_ORDER_FLOW", "M1:ORDER1", "OP-NEW", "TX-NEW", "SUCCESS", null, "USD", "{}");

        LambdaUpdateWrapper<TransactionIdempotencyDO> update = capturedUpdateWrapper();
        assertThat(update.getSqlSegment()).contains("operation_id", "transaction_id", "version");
        assertThat(update.getParamNameValuePairs()).containsValue(4);
    }

    /** 用真实 Mapper 验证失败接管、迟到回写、成功封口和二次接管的先后顺序。 */
    @Test
    void shouldKeepNewOwnerDuringLateCompletionInDatabase() throws Exception {
        var dataSource = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:flow;MODE=MySQL", "sa", "");
        var configuration = new MybatisConfiguration(new Environment("flow", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(TransactionIdempotencyMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        try (var session = factory.openSession(true);
             var statement = session.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TABLE transaction_idempotency (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY, idempotency_scope VARCHAR(64), idempotency_key VARCHAR(64),
                        merchant_id VARCHAR(64), merchant_order_no VARCHAR(64), merchant_order_id VARCHAR(64),
                        transaction_type VARCHAR(32), transaction_id VARCHAR(64), operation_id VARCHAR(64),
                        transaction_status VARCHAR(32), request_amount DECIMAL(20, 6), request_currency VARCHAR(3),
                        transaction_amount DECIMAL(20, 6), transaction_currency VARCHAR(3), transaction_date_time TIMESTAMP,
                        transaction_utc_time TIMESTAMP, transaction_time_zone VARCHAR(64), transaction_timezone_offset VARCHAR(16),
                        request_fingerprint VARCHAR(128), result_snapshot VARCHAR(255), expire_time TIMESTAMP,
                        version INT, deleted INT, create_time TIMESTAMP, update_time TIMESTAMP,
                        UNIQUE (idempotency_scope, idempotency_key))
                    """);
            var service = new DefaultTransactionIdempotencyService(session.getMapper(TransactionIdempotencyMapper.class));
            String scope = "MERCHANT_ORDER_FLOW";
            String key = "M1:ORDER1";
            var first = record(scope, key, "PROCESSING");
            first.setOperationId("OP-OLD");
            first.setTransactionId("TX-OLD");
            first.setVersion(0);
            assertThat(service.tryBegin(first)).isTrue();
            service.complete(scope, key, "OP-OLD", "TX-OLD", "FAILED", null, "USD", "failed");
            var failed = service.find(scope, key).orElseThrow();
            var next = record(scope, key, "PROCESSING");
            next.setOperationId("OP-NEW");
            next.setTransactionId("TX-NEW");
            assertThat(service.tryRestartFailedFlow(failed, next)).isTrue();
            assertThat(service.tryRestartFailedFlow(failed, next)).isFalse();
            service.complete(scope, key, "OP-OLD", "TX-OLD", "FAILED", null, "USD", "late");
            var active = service.find(scope, key).orElseThrow();
            assertThat(active.getTransactionId()).isEqualTo("TX-NEW");
            assertThat(active.getTransactionStatus()).isEqualTo("PROCESSING");
            assertThat(active.getResultSnapshot()).isNull();
            assertThat(active.getVersion()).isEqualTo(2);
            service.complete(scope, key, "OP-NEW", "TX-NEW", "SUCCESS", null, "USD", "confirmed");
            service.complete(scope, key, "OP-NEW", "TX-NEW", "FAILED", null, "USD", "conflict");
            assertThat(service.find(scope, key).orElseThrow().getResultSnapshot()).isEqualTo("confirmed");
        }
    }

    private TransactionIdempotencyDO record(String scope, String key, String status) {
        TransactionIdempotencyDO record = new TransactionIdempotencyDO();
        record.setIdempotencyScope(scope);
        record.setIdempotencyKey(key);
        record.setMerchantId("M1");
        record.setMerchantOrderNo("ORDER1");
        record.setTransactionType("PAYMENT");
        record.setTransactionStatus(status);
        record.setDeleted(0);
        return record;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private LambdaUpdateWrapper<TransactionIdempotencyDO> capturedUpdateWrapper() {
        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(idempotencyMapper).update(isNull(), captor.capture());
        return (LambdaUpdateWrapper<TransactionIdempotencyDO>) captor.getValue();
    }
}
