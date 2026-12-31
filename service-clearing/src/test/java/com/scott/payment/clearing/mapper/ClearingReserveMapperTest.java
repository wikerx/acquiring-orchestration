package com.scott.payment.clearing.mapper;

import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 通过真实 Mapper 验证原交易保证金、人工追加和到期释放共用同一版本锁。 */
class ClearingReserveMapperTest {

    /** 原支付的分片时间，后续退款与释放均须回到这条状态。 */
    private static final LocalDateTime SOURCE_TIME = LocalDateTime.of(2026, 8, 20, 10, 0);
    /** 释放到期后的操作时间。 */
    private static final LocalDateTime NOW = SOURCE_TIME.plusMonths(6);

    @Test
    void shouldPreserveManualReserveThroughRollbackRefundAndRelease() {
        var factory = createFactory();
        try (var session = factory.openSession()) {
            var mapper = session.getMapper(ClearingReserveMapper.class);
            assertThat(mapper.applyAdjustment("CAP", SOURCE_TIME, 0L, "DEBIT", new BigDecimal("3"),
                    new BigDecimal("13"), NOW.toLocalDate(), NOW)).isOne();
            session.commit();
            // 即使计算方传入了与总余额守恒的错误结果，写入条件仍须排除追加的 3。
            assertThat(mapper.applyReturn("CAP", SOURCE_TIME, 1L, new BigDecimal("13"), BigDecimal.ZERO,
                    "FULLY_RETURNED", "RF", NOW, NOW)).isZero();
            assertThat(refund(mapper)).isOne();
            session.rollback();
            assertThat(mapper.selectStateForUpdate("CAP", SOURCE_TIME).getRemainingAmount())
                    .isEqualByComparingTo("13");
            assertThat(refund(mapper)).isOne();
            assertThat(refund(mapper)).isZero();
            assertThat(mapper.applyRelease("CAP", SOURCE_TIME, 2L, new BigDecimal("3"), NOW,
                    NOW.toLocalDate())).isOne();
            var state = mapper.selectStateForUpdate("CAP", SOURCE_TIME);
            assertThat(state.getReturnedAmount()).isEqualByComparingTo("10");
            assertThat(state.getReleasedAmount()).isEqualByComparingTo("3");
            assertThat(state.getRemainingAmount()).isZero();
            assertThat(state.getReserveStatus()).isEqualTo("FULLY_RELEASED");
            session.commit();
        }
    }

    /** 两个独立连接竞争同一版本，退款和释放只能有一个成功。 */
    @Test
    void shouldSerializeCompetingRefundAndRelease() throws Exception {
        var factory = createFactory();
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var refund = workers.submit(() -> {
                try (var session = factory.openSession(true)) {
                    var mapper = session.getMapper(ClearingReserveMapper.class);
                    start.await(10, TimeUnit.SECONDS);
                    return mapper.applyReturn("CAP", SOURCE_TIME, 0L, BigDecimal.TEN,
                            BigDecimal.ZERO, "FULLY_RETURNED", "RF", NOW, NOW);
                }
            });
            var release = workers.submit(() -> {
                try (var session = factory.openSession(true)) {
                    var mapper = session.getMapper(ClearingReserveMapper.class);
                    start.await(10, TimeUnit.SECONDS);
                    return mapper.applyRelease("CAP", SOURCE_TIME, 0L, BigDecimal.TEN, NOW, NOW.toLocalDate());
                }
            });
            assertThat(refund.get(15, TimeUnit.SECONDS) + release.get(15, TimeUnit.SECONDS)).isOne();
            try (var session = factory.openSession()) {
                var state = session.getMapper(ClearingReserveMapper.class).selectStateForUpdate("CAP", SOURCE_TIME);
                assertThat(state.getReturnedAmount().add(state.getReleasedAmount())).isEqualByComparingTo("10");
                assertThat(state.getRemainingAmount()).isZero();
                assertThat(state.getVersion()).isEqualTo(1L);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private int refund(ClearingReserveMapper mapper) {
        return mapper.applyReturn("CAP", SOURCE_TIME, 1L, BigDecimal.TEN, new BigDecimal("3"),
                "OPEN", "RF", NOW, NOW);
    }

    private SqlSessionFactory createFactory() {
        var dataSource = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE transaction_reserve_clearing_state (
                    original_transaction_id VARCHAR(64), transaction_date_time DATETIME(3),
                    retained_amount DECIMAL(24,8), returned_amount DECIMAL(24,8) DEFAULT 0,
                    released_amount DECIMAL(24,8) DEFAULT 0, debit_adjustment_amount DECIMAL(24,8) DEFAULT 0,
                    credit_adjustment_amount DECIMAL(24,8) DEFAULT 0, remaining_amount DECIMAL(24,8),
                    reserve_status VARCHAR(32), version BIGINT DEFAULT 0, expected_reserve_release_date DATE,
                    last_return_transaction_id VARCHAR(64), last_return_transaction_date_time DATETIME(3),
                    update_time DATETIME(3), PRIMARY KEY (original_transaction_id, transaction_date_time))
                """);
        jdbc.update("""
                INSERT INTO transaction_reserve_clearing_state
                    (original_transaction_id, transaction_date_time, retained_amount, remaining_amount,
                     reserve_status, expected_reserve_release_date)
                VALUES ('CAP', ?, 10, 10, 'OPEN', ?)
                """, SOURCE_TIME, NOW.toLocalDate());
        var config = new Configuration(new Environment("reserve-test", new JdbcTransactionFactory(), dataSource));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ClearingReserveMapper.class);
        return new SqlSessionFactoryBuilder().build(config);
    }
}
