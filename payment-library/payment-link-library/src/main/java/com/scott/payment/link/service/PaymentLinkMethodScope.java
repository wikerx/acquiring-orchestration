package com.scott.payment.link.service;

import com.scott.payment.capability.MerchantAdmissionPolicy;
import com.scott.payment.capability.MerchantAdmissionReader;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.db.route.model.MerchantRouteProfile;
import com.scott.payment.link.model.PaymentLinkManagementModels.AllowedMethod;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** 按明确的规范方式范围冻结新链接，并在后续会话中复核同一范围。 */
@Service
public class PaymentLinkMethodScope {

    /** 仅在 dev 单独生效时开放开发钱包，混用测试、预发、生产或线上回归配置时关闭。 */
    public static final String DEVELOPMENT_PROFILE = "dev & !test & !uat & !prod & !live-regression";
    private static final Set<String> DEVELOPMENT_WALLETS = Set.of("APPLE_PAY", "GOOGLE_PAY");
    private final PaymentLinkDatabaseCapabilities capabilities;
    private final MerchantAdmissionReader authorityReader;

    public PaymentLinkMethodScope(PaymentLinkDatabaseCapabilities capabilities,
            MerchantAdmissionReader authorityReader) {
        this.capabilities = capabilities;
        this.authorityReader = authorityReader;
    }

    /** 使用真实授权、主费率及主库有效候选验证范围，不因钱包组件未接好而拒绝创建。 */
    public List<AllowedMethod> resolve(String merchantId, String currency, List<String> keys, boolean requireAll) {
        return resolve(snapshot(merchantId), currency, keys, requireAll);
    }

    /** 仅判断方式是否属于开发钱包白名单，调用方还须检查当前环境及链接冻结范围。 */
    public static boolean supportsDevelopmentWallet(String method) {
        return method != null && DEVELOPMENT_WALLETS.contains(method);
    }

    /**
     * 从复用快照选出通过目录、授权和费用检查的非卡方式，由 Payment 按订单实际条件检查路由。
     */
    public List<String> hostedNonCardMethods(Snapshot facts, Set<String> frozenMethods) {
        return facts.authority().items().entrySet().stream()
                .filter(entry -> entry.getKey().startsWith("METHOD:")
                        && MerchantAdmissionPolicy.isItemKey(entry.getKey()))
                .filter(entry -> facts.directory().contains(entry.getKey()))
                .filter(entry -> permitsHostedDisplay(facts.authority().mode(), facts.evaluatedAt(), entry.getValue()))
                .map(entry -> entry.getKey().substring("METHOD:".length()))
                .filter(method -> frozenMethods == null || frozenMethods.contains(method))
                .filter(method -> facts.fees().stream().filter(fee -> fee.covers("PAYMENT", method, "ALL"))
                        .limit(2).count() == 1)
                .sorted()
                .toList();
    }

    private boolean permitsHostedDisplay(String mode, LocalDateTime evaluatedAt,
            MerchantAdmissionReader.ItemAuthority item) {
        if (mode == null && item.grant() != null && "APPLICATION".equals(item.grant().source())) {
            // 未迁移商户也可展示已正式审批的方式，交易仍需经过准入门禁。
            return MerchantAdmissionPolicy.state(item.grant(), evaluatedAt) == MerchantAdmissionPolicy.State.ACTIVE;
        }
        return MerchantAdmissionPolicy.permits(mode, item.grant(), item.frozenLegacyScope(), evaluatedAt);
    }

    /** 创建预览按一次主库取数绘制各币种，不按方式或币种反复查询数据库。 */
    public Snapshot snapshot(String merchantId) {
        return new Snapshot(authorityReader.read(merchantId), authorityReader.transactionFeeCoverage(merchantId),
                authorityReader.enabledDirectory(), capabilities.profile(merchantId), LocalDateTime.now());
    }

    /**
     * 从支付链接的允许范围提取启用的标准支付方式键。
     */
    public List<String> enabledKeys(Snapshot snapshot, String currency) {
        Set<String> configuredKeys = new LinkedHashSet<>(snapshot.authority().items().keySet());
        if (snapshot.authority().mode() == null) {
            new PaymentLinkCapabilityResolver().resolve(snapshot.profile(), null, currency, snapshot.evaluatedAt())
                    .stream().filter(option -> "BANK_CARD".equals(option.getPaymentMethod()))
                    .flatMap(option -> option.getBrands().stream())
                    .map(brand -> "CARD_BRAND:" + brand).forEach(configuredKeys::add);
        }
        var keys = configuredKeys.stream().sorted().toList();
        if (keys.isEmpty()) {
            return List.of();
        }
        return resolve(snapshot, currency, keys, false).stream().flatMap(option -> {
            if ("BANK_CARD".equals(option.getPaymentMethod())) {
                return option.getBrands().stream().map(brand -> "CARD_BRAND:" + brand);
            }
            return Stream.of("METHOD:" + option.getPaymentMethod());
        }).sorted().toList();
    }

    private List<AllowedMethod> resolve(Snapshot snapshot, String currency, List<String> keys,
            boolean requireAll) {
        if (keys == null || keys.isEmpty() || keys.stream().anyMatch(key -> !MerchantAdmissionPolicy.isItemKey(key))) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime now = snapshot.evaluatedAt();
        var authority = snapshot.authority();
        var fees = snapshot.fees();
        boolean legacy = authority.mode() == null;
        List<AllowedMethod> result = new ArrayList<>();
        for (String key : new LinkedHashSet<>(keys)) {
            var fact = authority.items().get(key);
            boolean card = key.startsWith("CARD_BRAND:");
            String code = key.substring(key.indexOf(':') + 1);
            String method = card ? "BANK_CARD" : code;
            boolean allowed = snapshot.directory().contains(key)
                    && permitsLinkMethod(snapshot, fact, card, legacy);
            if (!allowed || fees.stream().noneMatch(fee -> fee.covers("PAYMENT", method, card ? code : "ALL"))) {
                if (requireAll) {
                    throw unavailable();
                }
                continue;
            }
            AllowedMethod requested = new AllowedMethod();
            requested.setPaymentMethod(method);
            requested.setBrands(card ? List.of(code) : List.of());
            AllowedMethod candidate = legacy && card
                    ? new PaymentLinkCapabilityResolver().resolve(snapshot.profile(), List.of(requested), currency, now)
                            .stream().findFirst().orElse(null)
                    : selectCandidate(snapshot.profile(), requested, currency, now);
            if (candidate == null) {
                if (requireAll) {
                    throw unavailable();
                }
                continue;
            }
            // 渠道按付款请求重新选择。这里仅保存方式和品牌，不能把配置投影变成渠道指定参数。
            requested.setThreeDsMode(candidate.getThreeDsMode());
            result.add(requested);
        }
        return List.copyOf(result);
    }

    private boolean permitsLinkMethod(Snapshot snapshot, MerchantAdmissionReader.ItemAuthority fact,
            boolean card, boolean legacy) {
        if (legacy && card) {
            var state = MerchantAdmissionPolicy.state(fact == null ? null : fact.grant(), snapshot.evaluatedAt());
            return state == MerchantAdmissionPolicy.State.NOT_GRANTED || state == MerchantAdmissionPolicy.State.ACTIVE;
        }
        if (fact == null) {
            return false;
        }
        return permitsHostedDisplay(snapshot.authority().mode(), snapshot.evaluatedAt(), fact);
    }

    /** 链接尚未知道付款人地区。初筛只接受当前币种有明确优先目标的配置。 */
    private AllowedMethod selectCandidate(MerchantRouteProfile profile, AllowedMethod requested, String currency,
            LocalDateTime now) {
        var resolver = new PaymentLinkCapabilityResolver();
        Map<RouteIdentity, AllowedMethod> candidates = new LinkedHashMap<>();
        for (var option : profile.getRouteOptions()) {
            MerchantRouteProfile single = new MerchantRouteProfile();
            single.setRouteOptions(List.of(option));
            List<AllowedMethod> eligible = resolver.resolve(single, List.of(requested), currency, now);
            if (!eligible.isEmpty()) {
                candidates.putIfAbsent(new RouteIdentity(option.getMidConfigId(), option.getCapabilityId(),
                        option.getCapabilitySortOrder()), eligible.get(0));
            }
        }
        if (candidates.size() == 1) {
            return candidates.values().iterator().next();
        }
        Integer priority = candidates.keySet().stream().map(RouteIdentity::priority)
                .filter(Objects::nonNull).min(Integer::compareTo).orElse(null);
        if (priority == null) {
            return null;
        }
        List<AllowedMethod> first = candidates.entrySet().stream()
                .filter(entry -> priority.equals(entry.getKey().priority())).map(Map.Entry::getValue).toList();
        return first.size() == 1 ? first.get(0) : null;
    }

    private record RouteIdentity(Long midId, Long capabilityId, Integer priority) {
    }

    /** 一次取数的授权、费用、目录和当前路由候选，用途限链接配置投影。 */
    public record Snapshot(MerchantAdmissionReader.MerchantAuthority authority,
            List<MerchantAdmissionReader.FeeCoverage> fees, Set<String> directory,
            MerchantRouteProfile profile, LocalDateTime evaluatedAt) {
    }

    /** 普通链接冻结方式键且关闭开发钱包标志，后续更换 MID 不扩大范围。 */
    public static String serialize(List<String> keys) {
        return serialize(keys, false);
    }

    /** 以版本 1 保存规范方式键和创建时的开发钱包开关，不冻结后续交易的渠道或 MID。 */
    public static String serialize(List<String> keys, boolean developmentLinkScope) {
        return JsonUtils.toJsonString(new FrozenScope(1, List.copyOf(keys), developmentLinkScope));
    }

    /** 已持久化的语义未知时拒绝降级到所有品牌。 */
    public static List<String> deserialize(String json) {
        return readScope(json).itemKeys();
    }

    /** 核对持久化快照的版本和方式键。版本未知、范围为空或任一键非法时拒绝使用该配置。 */
    public static FrozenScope readScope(String json) {
        FrozenScope scope = JsonUtils.parseObject(json, FrozenScope.class);
        if (scope == null || scope.version() != 1 || scope.itemKeys() == null || scope.itemKeys().isEmpty()
                || scope.itemKeys().stream().anyMatch(key -> !MerchantAdmissionPolicy.isItemKey(key))) {
            throw unavailable();
        }
        return scope;
    }

    private static ServiceException unavailable() {
        return new ServiceException(ApiResultEnum.MERCHANT_PAYMENT_CONFIG_UNAVAILABLE);
    }

    /** 链接冻结范围的持久化契约。 */
    public record FrozenScope(int version, List<String> itemKeys, boolean developmentLinkScope) {

        /** 卡品牌可直接识别。非卡方式须同时具有开发范围标记并命中钱包白名单。 */
        public boolean includesImplementedMethod() {
            return itemKeys.stream().anyMatch(key -> key.startsWith("CARD_BRAND:")
                    || developmentLinkScope && key.startsWith("METHOD:")
                            && supportsDevelopmentWallet(key.substring("METHOD:".length())));
        }
    }
}
