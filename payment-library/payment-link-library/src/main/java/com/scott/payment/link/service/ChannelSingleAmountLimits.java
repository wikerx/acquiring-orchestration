package com.scott.payment.link.service;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.db.constant.DataSourceName;
import com.scott.payment.link.service.ChannelSingleAmountLimitRepository.Rule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Locale;
import java.util.List;

/** 对已换算的渠道金额应用启用的单笔限额，限额数值仅在服务端使用。 */
@Service
public class ChannelSingleAmountLimits {

    /** 内部交易失败标识，用于区分单笔限额与其他渠道拒绝原因。 */
    public static final String FAILURE_CODE = "SINGLE_AMOUNT_LIMIT_EXCEEDED";

    /** 对外响应沿用 OpenAPI 统一的单笔限额错误码。 */
    public static final String PUBLIC_CODE = OpenApiResultCode.SINGLE_AMOUNT_LIMIT_EXCEEDED.getCode();

    /** 向付款人提示更换支付方式，不披露渠道阈值。 */
    public static final String FAILURE_MESSAGE = "Choose another payment method or contact the merchant.";

    private static final BigDecimal DEVELOPMENT_WALLET_MAX = new BigDecimal("10000.00");

    private final ChannelSingleAmountLimitRepository repository;

    public ChannelSingleAmountLimits(JdbcTemplate jdbc) {
        this.repository = new ChannelSingleAmountLimitRepository(jdbc);
    }

    /** 开发钱包的单笔上限按主单位比较，金额等于 10000.00 时仍可继续校验。 */
    public static boolean exceedsDevelopmentWalletMaximum(BigDecimal amount) {
        return amount.compareTo(DEVELOPMENT_WALLET_MAX) > 0;
    }

    /** 支付链接预检以当前时间估算，实际付款重新按交易时间检查。 */
    @DS(DataSourceName.MASTER)
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Rules load(Collection<Long> channelIds, String currency) {
        return load(channelIds, currency, LocalDateTime.now());
    }

    /** 在同一主库快照读取 USD 限额和对应时点的交易汇率，不改变渠道执行金额。 */
    @DS(DataSourceName.MASTER)
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Rules load(Collection<Long> channelIds, String currency, LocalDateTime atTime) {
        List<Rule> enabled = channelIds.isEmpty() ? List.of() : repository.findEnabled(channelIds, "USD");
        String base = currency == null ? "" : currency.trim().toUpperCase(Locale.ROOT);
        if (enabled.isEmpty() || "USD".equals(base)) {
            return new Rules(enabled, BigDecimal.ONE);
        }
        BigDecimal rate = base.isEmpty() || atTime == null ? null : repository.findUsdTransactionRate(base, atTime);
        return new Rules(enabled, rate);
    }

    /** 一次查询得到的不可变限额集合，可在同币种的候选渠道间复用。 */
    public static final class Rules {

        private final List<Rule> rules;
        private final BigDecimal usdRate;

        private Rules(List<Rule> rules, BigDecimal usdRate) {
            this.usdRate = usdRate;
            this.rules = List.copyOf(rules);
        }

        /**
         * 按渠道、支付方式和品牌匹配规则，其中 ALL 覆盖该维度的任意取值。
         * 渠道金额按 USD 等值比较，边界可通过。仅命中规则才要求有效报价。
         */
        public boolean rejects(Long channelId, String method, String brand, BigDecimal amount) {
            if (channelId == null) {
                return false;
            }
            // 保留完整乘积，不能将略超上限的金额提前舍入到边界。
            BigDecimal usd = amount == null || usdRate == null || usdRate.signum() <= 0
                    ? null : amount.multiply(usdRate);
            return rules.stream().anyMatch(rule -> rule.channelId() == channelId
                    && matches(rule.method(), method) && matches(rule.brand(), brand)
                    && (usd == null || outsideBound(rule, usd)));
        }

        private static boolean outsideBound(Rule rule, BigDecimal usd) {
            int comparison = usd.compareTo(rule.amount());
            return rule.minimum() ? comparison < 0 : comparison > 0;
        }

        private static boolean matches(String scope, String value) {
            return "ALL".equalsIgnoreCase(scope) || scope.equalsIgnoreCase(value);
        }
    }
}
