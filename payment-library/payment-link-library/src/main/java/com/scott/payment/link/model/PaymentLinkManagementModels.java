package com.scott.payment.link.model;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 共享链接管理输入；各服务继续保留原有公开 DTO 名称和权限边界。 */
public final class PaymentLinkManagementModels {

    private PaymentLinkManagementModels() {
    }

    /** 固定金额链接的创建输入；请求号用于幂等，截止时刻与相对有效期互斥。 */
    @Data
    public static class Create {

        @NotBlank
        @Size(max = 80)
        private String requestId;
        @Size(max = 120)
        private String linkName;
        @Size(max = 64)
        private String merchantOrderNo;
        @Size(max = 500)
        private String description;
        @NotBlank
        @Pattern(regexp = "[A-Z]{3}")
        private String currency;

        /** 以币种主单位传入十进制文本，创建时按币种精度复核。 */
        @NotBlank
        @Pattern(regexp = "[0-9]{1,6}(\\.[0-9]{1,2})?")
        private String amount;

        /** 从创建时刻起计算的有效分钟数。指定绝对截止时间时应省略。 */
        @Min(15)
        @Max(43200)
        private Integer expireMinutes;

        /** 自选截止时刻采用既有上海时间契约，与 expireMinutes 互斥。 */
        private LocalDateTime expireTime;
        @NotBlank
        @Pattern(regexp = "en-US|zh-CN|AUTO")
        private String locale = "en-US";
        @Size(max = 16)
        private List<@Pattern(regexp = "[A-Z_]{2,40}") String> cardBrands;

        /** 新业务契约明确选择的规范支付方式键，旧卡品牌请求继续兼容。 */
        @Size(min = 1, max = 32)
        private List<@NotBlank @Pattern(regexp = "(CARD_BRAND|METHOD):[A-Z][A-Z0-9_]{0,51}") String> paymentMethodKeys;
        @Size(max = 512)
        @ToString.Exclude
        private String notifyUrl;
        @Size(max = 512)
        @ToString.Exclude
        private String redirectUrl;

        /** 明确拒绝未支持字段，避免把调用方要求静默降级为另一种链接契约。 */
        @JsonAnySetter
        public void rejectUnsupported(String name, Object value) {
            throw new IllegalArgumentException("Unsupported payment link field");
        }
    }

    /** 由已鉴权服务构造的操作身份；商户范围不能由公开请求自行扩大。 */
    @Data
    public static class Actor {

        private String appCode;
        private String actorId;

        /** 由宿主按登录主体的授权设置。非全量账号只能访问 merchantIds 内的商户。 */
        private boolean allMerchants;
        private Set<String> merchantIds = Set.of();
    }

    /** 当前商户可创建链接的币种、卡品牌与有效期限制，不代表未来永久可交易。 */
    @Data
    public static class Options {

        /** 默认展示商户结算币种，实际收单能力仍独立校验。 */
        private String defaultCurrency;
        private Map<String, Integer> currencyExponents = Map.of();
        private String merchantId;
        private String merchantDisplayName;
        private List<String> currencies = List.of();

        /** 按币种展示商户支付方式，创建时还须校验所选方式的准入和可用渠道。 */
        private Map<String, List<String>> paymentMethodsByCurrency = Map.of();

        /** 新准入模式下基于授权、费率和通道配置生成的可选规范方式。 */
        private Map<String, List<String>> paymentMethodKeysByCurrency;
        private Map<String, List<String>> cardBrandsByCurrency = Map.of();
        private List<String> cardBrands = List.of();
        private List<String> locales = List.of("en-US", "zh-CN", "AUTO");
        private int minExpireMinutes = 15;
        private int maxExpireMinutes = 43200;
    }

    /** 按链接币种、主单位金额和候选方式预检限额，不含付款人或银行卡资料。 */
    public record AmountCheck(
            @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
            @NotBlank @Pattern(regexp = "[0-9]{1,6}(\\.[0-9]{1,2})?") String amount,
            @NotEmpty @Size(max = 32) List<@NotBlank @Pattern(regexp = "(CARD_BRAND|METHOD):[A-Z][A-Z0-9_]{0,51}") String> paymentMethodKeys) {
    }

    /** 规范方式键解析出的渠道、卡品牌及 3DS 候选。链接冻结所选方式，付款时仍需按实际路由复核。 */
    @Data
    public static class AllowedMethod {

        private String paymentMethod;
        private String channelCode;
        private List<String> brands = List.of();
        private String threeDsMode;
    }
}
