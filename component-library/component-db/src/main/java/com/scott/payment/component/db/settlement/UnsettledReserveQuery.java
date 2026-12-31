package com.scott.payment.component.db.settlement;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;

/** 双端共用的保证金原币汇总。调用方负责认证商户范围和交易逻辑库路由。 */
public final class UnsettledReserveQuery {

    private UnsettledReserveQuery() {
    }

    /**
     * 原支付留存与释放分别按各自的交易时间路由。一次查询同时统计两类金额，
     * 避免释放时先读到旧留存、再读到新明细。重开后的释放只核销同一修订和动作的已入账候选。
     */
    public static <T> List<T> read(NamedParameterJdbcTemplate jdbc, String merchantId,
                                   LocalDateTime begin, LocalDateTime end, Class<T> resultType) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("merchantId", merchantId)
                .addValue("beginTime", begin)
                .addValue("endTime", end);
        return jdbc.query("""
                SELECT reserve_currency AS currency, SUM(balance) AS amount
                FROM (
                    SELECT reserve_currency, remaining_amount AS balance
                    FROM transaction_reserve_clearing_state
                    WHERE merchant_id = :merchantId
                      AND transaction_date_time >= :beginTime AND transaction_date_time < :endTime
                      AND reserve_status = 'OPEN' AND remaining_amount > 0
                    UNION ALL
                    SELECT d.reserve_currency, d.released_amount AS balance
                    FROM transaction_reserve_clearing_detail d
                    WHERE d.merchant_id = :merchantId
                      AND d.transaction_date_time >= :beginTime AND d.transaction_date_time < :endTime
                      AND d.original_transaction_date_time >= :beginTime AND d.original_transaction_date_time < :endTime
                      AND d.reserve_action_type = 'RELEASE' AND d.record_status = 'ACTIVE'
                      AND d.released_amount > 0
                      AND NOT EXISTS (
                          SELECT 1
                          FROM settlement_candidate c
                          JOIN settlement_batch b ON b.settlement_batch_no = c.settlement_batch_no
                          WHERE c.source_type = 'RESERVE_RELEASE'
                            AND c.source_business_id = d.finance_state_id
                            AND c.source_revision = d.clearing_revision
                            AND c.source_transaction_id = d.transaction_id
                            AND c.source_transaction_date_time = d.transaction_date_time
                            AND c.merchant_id = d.merchant_id AND b.merchant_id = d.merchant_id
                            AND c.candidate_status = 'POSTED' AND b.batch_status = 'POSTED'
                      )
                ) outstanding
                GROUP BY reserve_currency
                ORDER BY reserve_currency
                """, parameters, BeanPropertyRowMapper.newInstance(resultType));
    }
}
