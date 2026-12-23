package com.scott.payment.link.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/** 仅读取启用的收单单笔限额，数据源和事务由 ChannelSingleAmountLimits 的公开入口选定。 */
final class ChannelSingleAmountLimitRepository {

    private final JdbcTemplate jdbc;

    ChannelSingleAmountLimitRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 只绑定非空渠道集合和目标币种，阈值按数据库原始精度读取。 */
    List<Rule> findEnabled(Collection<Long> channelIds, String currency) {
        var args = new ArrayList<Object>(channelIds);
        args.add(currency);
        var placeholders = String.join(", ", Collections.nCopies(channelIds.size(), "?"));
        return jdbc.query("""
                SELECT channel_id, payment_method, card_brand, limit_type, limit_amount
                FROM channel_limit_rule
                WHERE channel_id IN (%s) AND business_type = 'ACQUIRING' AND limit_currency = ?
                  AND rule_status = 1 AND deleted = 0 AND limit_type IN ('SINGLE_MIN', 'SINGLE_MAX')
                """.formatted(placeholders), (row, index) -> new Rule(row.getLong("channel_id"),
                row.getString("payment_method"), row.getString("card_brand"),
                "SINGLE_MIN".equals(row.getString("limit_type")), row.getBigDecimal("limit_amount")), args.toArray());
    }

    /** minimum 为真表示单笔下限，否则为上限，金额采用本次查询币种的主单位。 */
    record Rule(long channelId, String method, String brand, boolean minimum, BigDecimal amount) {
    }
}
