package com.scott.payment.component.db.settlement;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.util.List;

/** 双端资金账户共用的交易在途净额查询，商户范围、读路由和资金动作由调用方确定。 */
public final class PendingBalanceQuery {

    private PendingBalanceQuery() {
    }

    /**
     * 标签金额非空，按商户和币种分组后无交易就没有结果行。
     * 保持 SUM 为最外层聚合，避免 ShardingSphere 将包装后的表达式视为普通列，漏加其他季度净额。
     */
    public static <T> List<T> read(NamedParameterJdbcTemplate jdbc, SqlParameterSource parameters,
                                   Class<T> resultType) {
        return jdbc.query("""
                SELECT merchant_id AS merchantId,
                       label_currency AS currency,
                       SUM(CASE
                           WHEN transaction_type IN (:debitTransactionTypes) THEN -label_amount
                           ELSE label_amount
                       END) AS amount
                FROM transaction_operation
                WHERE merchant_id = :merchantId
                  AND transaction_date_time >= :beginTime
                  AND transaction_date_time < :endTime
                  AND transaction_status = :transactionStatus
                  AND settlement_status = :settlementStatus
                  AND transaction_type IN (:fundTransactionTypes)
                  AND deleted = 0
                GROUP BY merchant_id, label_currency
                ORDER BY label_currency
                """, parameters, BeanPropertyRowMapper.newInstance(resultType));
    }
}
