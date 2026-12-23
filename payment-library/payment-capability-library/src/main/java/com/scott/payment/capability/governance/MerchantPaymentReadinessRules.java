package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentCapabilityReadinessService.CapabilityKey;
import com.scott.payment.capability.governance.MerchantPaymentReadinessFacts.ChannelInfoDO;
import com.scott.payment.capability.governance.MerchantPaymentReadinessFacts.ChannelMidConfigDO;
import com.scott.payment.capability.governance.MerchantPaymentReadinessFacts.ChannelPaymentCapabilityDO;
import com.scott.payment.capability.governance.MerchantPaymentReadinessFacts.FeeRuleDO;
import com.scott.payment.capability.governance.MerchantPaymentReadinessFacts.MerchantChannelMidBindingDO;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

/** 在同一时点和配置快照上展开路由候选，判断优先级冲突及费率覆盖，不触发数据库查询。 */
final class MerchantPaymentReadinessRules {

    private static final int ENABLED = 1;
    private static final String ALL = "ALL";
    private static final String NONE = "NONE";
    private static final String BANK_CARD = "BANK_CARD";

    /** 收单和代付独立判断渠道支持标记，禁止互相借用。 */
    static final String BUSINESS_ACQUIRING = "ACQUIRING";

    /** 代付绑定只展开代付与取消动作，不能沿用收单动作集合。 */
    static final String BUSINESS_PAYOUT = "PAYOUT";

    private static final Set<String> PAYOUT_TRANSACTION_TYPES = Set.of("PAYOUT", "CANCEL");
    private static final Set<String> INITIAL_FEE_ACTIONS = Set.of("PAYMENT", "AUTHORIZATION", "PRE_AUTHORIZATION");
    private static final Set<String> PLATFORM_TRANSACTION_TYPES = Set.of(
            "PAYMENT", "AUTHORIZATION", "CAPTURE", "REFUND", "VOID", "CHARGEBACK",
            "PRE_AUTHORIZATION", "PRE_AUTH_COMPLETION", "INCREMENTAL_AUTHORIZATION", "REPRESENTMENT");

    private MerchantPaymentReadinessRules() {
    }

    /** 只检查首笔交易动作，后续请款或撤销不能代替初始交易的费率覆盖。 */
    static BiPredicate<String, String> initialFeeCoverage(List<FeeRuleDO> rules) {
        return (paymentType, paymentMethod) -> rules.stream().anyMatch(rule -> INITIAL_FEE_ACTIONS.stream()
                .anyMatch(action -> feeRuleMatches(rule, "TRANSACTION_FEE", action, paymentType, paymentMethod)));
    }

    /** 判断 MID、渠道和有效期是否满足支付运行时的基础硬约束。 */
    static boolean available(ChannelMidConfigDO mid, ChannelInfoDO channel, LocalDateTime now, String businessType) {
        return mid != null && channel != null
                && Integer.valueOf(ENABLED).equals(mid.getMidStatus())
                && active(now, mid.getEffectiveTime(), mid.getExpireTime())
                && businessType.equals(upper(mid.getBusinessType()))
                && Integer.valueOf(ENABLED).equals(channel.getChannelStatus())
                && Integer.valueOf(ENABLED).equals(BUSINESS_ACQUIRING.equals(businessType)
                        ? channel.getSupportAcquiring()
                        : channel.getSupportPayout());
    }

    /** 展开单个有效绑定的实际交易类型、支付方式/卡品牌和币种交集。 */
    static List<RouteCapability> routes(MerchantChannelMidBindingDO binding,
            ChannelMidConfigDO mid,
            ChannelInfoDO channel,
            List<ChannelPaymentCapabilityDO> capabilities,
            Map<Long, List<String>> currencies,
            Map<Long, List<String>> brands,
            boolean acquiring) {
        List<RouteCapability> routes = new ArrayList<>();
        for (ChannelPaymentCapabilityDO capability : capabilities) {
            String paymentType = upper(capability.getPaymentMethod());
            if (!scopeAllows(mid.getPaymentMethodScope(), paymentType)) {
                continue;
            }
            Set<String> transactionTypes = scopeIntersection(mid.getTransactionTypeScope(),
                    capability.getTransactionType(), acquiring ? PLATFORM_TRANSACTION_TYPES : PAYOUT_TRANSACTION_TYPES);
            if (!acquiring) {
                transactionTypes.retainAll(PAYOUT_TRANSACTION_TYPES);
            }
            if (!Integer.valueOf(ENABLED).equals(capability.getSupportIncrementalAuthorization())) {
                transactionTypes.remove("INCREMENTAL_AUTHORIZATION");
            }
            Set<String> routeCurrencies = allowedValues(currencies.get(capability.getId()), mid.getCurrencyScope());
            Set<String> paymentMethods = BANK_CARD.equals(paymentType)
                    ? allowedValues(brands.get(capability.getId()), mid.getCardBrandScope())
                    : Set.of(ALL);
            for (String transactionType : transactionTypes) {
                for (String paymentMethod : paymentMethods) {
                    for (String currency : routeCurrencies) {
                        CapabilityKey key = new CapabilityKey(transactionType, paymentType, paymentMethod, currency);
                        routes.add(new RouteCapability(
                                key, binding.getId(), mid.getId(), channel.getId(), channel.getChannelCode(),
                                capability.getId(), capability.getSortOrder()));
                    }
                }
            }
        }
        return routes;
    }

    /** 同一能力的最小非空优先级必须唯一，否则运行时会拒绝路由。 */
    static boolean hasRouteConflict(List<RouteCapability> routes) {
        if (routes.size() <= 1) {
            return false;
        }
        Integer minimum = routes.stream().map(RouteCapability::sortOrder)
                .filter(Objects::nonNull).min(Integer::compareTo).orElse(null);
        if (minimum == null) {
            return true;
        }
        return routes.stream().filter(route -> minimum.equals(route.sortOrder())).count() != 1;
    }

    /** 根据交易动作确定必须覆盖的主费用类别；后续动作沿用原交易费用，不重复要求。 */
    static String requiredFeeCategory(String transactionType) {
        return switch (transactionType) {
            case "PAYMENT", "AUTHORIZATION", "PRE_AUTHORIZATION" -> "TRANSACTION_FEE";
            case "REFUND" -> "REFUND_FEE";
            case "CHARGEBACK", "REPRESENTMENT" -> "DISPUTE_FEE";
            default -> null;
        };
    }

    /** 使用清分维度的 ALL/精确匹配语义判断一条原子费率能否覆盖实际能力。 */
    static boolean feeRuleMatches(FeeRuleDO rule, String feeCategory, String transactionType,
            String paymentType, String paymentMethod) {
        return feeCategory.equals(upper(rule.getFeeCategory()))
                && NONE.equals(upper(rule.getRiskServiceType()))
                && dimensionMatches(rule.getTransactionType(), transactionType)
                && dimensionMatches(rule.getPaymentType(), paymentType)
                && dimensionMatches(rule.getPaymentMethod(), paymentMethod);
    }

    private static boolean dimensionMatches(String configured, String actual) {
        String normalized = upper(configured);
        return ALL.equals(normalized) || normalized.equals(actual);
    }

    private static boolean scopeAllows(String scope, String value) {
        return scopeValues(scope, Set.of(value)).contains(value);
    }

    private static Set<String> scopeIntersection(String left, String right, Set<String> universe) {
        LinkedHashSet<String> values = new LinkedHashSet<>(scopeValues(left, universe));
        values.retainAll(scopeValues(right, universe));
        return values;
    }

    private static Set<String> allowedValues(List<String> values, String scope) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> normalized = values.stream().filter(MerchantPaymentReadinessRules::hasText)
                .map(MerchantPaymentReadinessRules::upper).collect(Collectors.toCollection(LinkedHashSet::new));
        if (!hasText(scope) || ALL.equalsIgnoreCase(scope.trim())) {
            return normalized;
        }
        if (NONE.equalsIgnoreCase(scope.trim())) {
            return Set.of();
        }
        normalized.retainAll(scopeValues(scope, Set.of()));
        return normalized;
    }

    private static Set<String> scopeValues(String scope, Set<String> universe) {
        if (!hasText(scope) || ALL.equalsIgnoreCase(scope.trim())) {
            return new LinkedHashSet<>(universe);
        }
        return Arrays.stream(scope.split(","))
                .filter(MerchantPaymentReadinessRules::hasText).map(MerchantPaymentReadinessRules::upper)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** 生效时刻包含在有效窗口内，到期时刻本身排除。 */
    private static boolean active(LocalDateTime now, LocalDateTime effectiveTime, LocalDateTime expireTime) {
        return (effectiveTime == null || !now.isBefore(effectiveTime))
                && (expireTime == null || now.isBefore(expireTime));
    }

    static String upper(String value) {
        return hasText(value) ? value.trim().toUpperCase(Locale.ROOT) : "";
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** 单个能力对应的非敏感路由候选。 */
    record RouteCapability(CapabilityKey key,
            Long bindingId,
            Long midConfigId,
            Long channelId,
            String channelCode,
            Long capabilityId,
            Integer sortOrder) {
    }
}
