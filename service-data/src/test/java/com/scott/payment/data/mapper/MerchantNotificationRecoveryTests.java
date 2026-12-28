package com.scott.payment.data.mapper;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 在隔离库执行实际映射语句，校验超时回收与到期消费之间的状态约定。
 */
class MerchantNotificationRecoveryTests {

    /**
     * 首轮回收不占用额外次数，过期版本、重复领取、跨季时间及超预算事件仍被拒绝。
     */
    @Test
    void recoveredFirstAttemptCanBeClaimedExactlyOnce() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:retryRecovery;MODE=MySQL");
        Configuration config = new Configuration(new Environment("retry", new JdbcTransactionFactory(), source));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(DataMerchantNotificationMapper.class);
        LocalDateTime time = LocalDateTime.of(2026, 3, 31, 23, 58);
        LocalDateTime now = time.plusMinutes(5);
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession();
             var sql = session.getConnection().createStatement()) {
            sql.execute("""
                    CREATE TABLE transaction_merchant_notification (
                        id BIGINT PRIMARY KEY, transaction_id VARCHAR, notify_id VARCHAR, operation_id VARCHAR,
                        merchant_id VARCHAR, merchant_order_no VARCHAR, callback_url VARCHAR, payload_json VARCHAR,
                        target_url_hash VARCHAR, target_url_masked VARCHAR, payload_json_masked VARCHAR, sign_type VARCHAR,
                        last_attempt_no INT, max_retry_count INT, version INT, deleted INT, notify_status VARCHAR,
                        processing_mode VARCHAR, processing_event_id VARCHAR, fail_reason VARCHAR,
                        transaction_date_time TIMESTAMP, update_time TIMESTAMP, next_retry_time TIMESTAMP)
                    """);
            sql.execute("""
                    INSERT INTO transaction_merchant_notification
                        (id,transaction_id,notify_id,last_attempt_no,max_retry_count,version,deleted,
                         notify_status,transaction_date_time,next_retry_time)
                    VALUES (1,'T','N',0,5,0,0,'INIT','2026-03-31 23:58:00','2026-03-31 23:58:00')
                    """);
            var mapper = session.getMapper(DataMerchantNotificationMapper.class);
            assertThat(mapper.selectReadyByRetryEvent("T", "N", time, 0, 1, time)).isNotNull();
            assertThat(mapper.markProcessing(1L, time, 0, time)).isOne();
            assertThat(mapper.recoverStaleProcessingCas(1L, time, 1, now.minusMinutes(1), now)).isOne();
            assertThat(mapper.selectReadyByRetryEvent("T", "N", time, 0, 1, now)).isNull();
            assertThat(mapper.selectReadyByRetryEvent("T", "N", now, 2, 1, now)).isNull();
            assertThat(mapper.selectReadyByRetryEvent("T", "N", time, 2, 1, now.minusSeconds(1))).isNull();
            assertThat(mapper.selectReadyByRetryEvent("T", "N", time, 2, 2, now)).isNull();
            assertThat(mapper.selectReadyByRetryEvent("T", "N", time, 2, 1, now).getLastAttemptNo()).isZero();
            assertThat(mapper.markProcessing(1L, time, 2, now)).isOne();
            assertThat(mapper.markProcessing(1L, time, 2, now)).isZero();
            sql.execute("""
                    UPDATE transaction_merchant_notification SET notify_status='FAILED', version=4,
                        last_attempt_no=4, next_retry_time='2026-04-01 00:01:00' WHERE id=1
                    """);
            assertThat(mapper.selectReadyByRetryEvent("T", "N", time, 4, 5, now)).isNotNull();
            sql.execute("UPDATE transaction_merchant_notification SET last_attempt_no=5,version=5 WHERE id=1");
            assertThat(mapper.selectReadyByRetryEvent("T", "N", time, 5, 6, now)).isNull();
        }
    }
}
