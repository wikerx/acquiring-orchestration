package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentGovernanceService.Scope;
import com.scott.payment.capability.governance.MerchantPaymentModels.Change;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/** 共享支付方式治理的范围约束、授权状态迁移和上海业务时间口径。 */
final class MerchantPaymentRules {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /** 本轮申请等待审核，继续占用该方式的申请名额。 */
    static final String PENDING = "PENDING_REVIEW";

    /** 退回补充资料，允许申请人重提或撤回。 */
    static final String RETURNED = "RETURNED";

    /** 申请或基线已获复核通过，区别于交易时的实时可用状态。 */
    static final String APPROVED = "APPROVED";

    /** 正式授权启用，实际生效还要核对起止时刻。 */
    static final String ACTIVE = "ACTIVE";

    /** 授权暂时停用，恢复时仍需验证授权来源。 */
    static final String SUSPENDED = "SUSPENDED";

    /** 授权终止，只能经新的申请再次开通。 */
    static final String TERMINATED = "TERMINATED";

    /** 历史证据的审核域，与日常支付方式命令分别判重。 */
    static final String LEGACY_SCOPE = "LEGACY_SCOPE";

    /** 已确认的历史范围，不能作为新申请审批通过的证明。 */
    static final String LEGACY_OBSERVED = "LEGACY_OBSERVED";

    /** 仅登记了冻结证据，尚待另一位操作人复核。 */
    static final String PENDING_VERIFICATION = "PENDING_VERIFICATION";

    private MerchantPaymentRules() {
    }

    /** 要求明确的目标商户并核验宿主授予的范围，全量权限也不能省略商户号。 */
    static void requireScope(Scope scope, String merchant) {
        if (merchant == null || merchant.isBlank() || merchant.length() > 32
                || !(scope.merchants().allMerchants() || scope.merchants().merchantIds().contains(merchant))) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
    }

    /** 校验操作来源，限制只能由指定端发起的申请或审批动作。 */
    static void requireApplicationRole(Scope scope, String app) {
        if (!app.equals(scope.actor().app())) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
    }

    /** 拒绝基于旧版本的变更，防止覆盖另一操作人已提交的结果。 */
    static void requireVersion(long actual, long expected) {
        if (actual != expected) {
            throw invalid("记录版本已变化，请刷新");
        }
    }

    /**
     * 结合授权状态与有效窗口计算当前可见状态。
     */
    static String effectiveStatus(String status, LocalDateTime effective, LocalDateTime expires,
            LocalDateTime now) {
        if (!ACTIVE.equals(status)) {
            return status;
        }
        if (now.isBefore(effective)) {
            return "NOT_YET_EFFECTIVE";
        }
        return expires != null && !now.isBefore(expires) ? "EXPIRED" : ACTIVE;
    }

    /**
     * 按治理动作及原状态判断授权允许进入的状态。
     */
    static String nextGrantStatus(String status, String action) {
        return switch (action) {
            case "SUSPEND" -> ACTIVE.equals(status) ? SUSPENDED : illegalLifecycle();
            case "RESTORE" -> SUSPENDED.equals(status) ? ACTIVE : illegalLifecycle();
            case "TERMINATE" -> ACTIVE.equals(status) || SUSPENDED.equals(status) ? TERMINATED : illegalLifecycle();
            case "VALIDITY" -> ACTIVE.equals(status) || SUSPENDED.equals(status) ? status : illegalLifecycle();
            default -> illegalLifecycle();
        };
    }

    private static String illegalLifecycle() {
        throw invalid("授权状态不允许此操作");
    }

    static String reason(String value, boolean required) {
        String reason = value == null || value.isBlank() ? null : value.trim();
        if ((required && reason == null) || (reason != null && reason.length() > 1000)) {
            throw invalid("请填写有效操作原因");
        }
        return reason;
    }

    static void rejectUnexpectedTimes(Change input) {
        if (input.effectiveTime() != null || input.expireTime() != null) {
            throw invalid("此操作不接受有效期");
        }
    }

    static long version(String value) {
        try {
            return Long.parseLong(Objects.requireNonNull(value));
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw invalid("记录版本无效");
        }
    }

    /** 与数据库的毫秒精度一致，避免重试时同一时间生成不同命令参数。 */
    static LocalDateTime now() {
        return milliseconds(LocalDateTime.now(BUSINESS_ZONE));
    }

    static LocalDateTime milliseconds(LocalDateTime value) {
        return value == null ? null : value.truncatedTo(ChronoUnit.MILLIS);
    }

    static ServiceException invalid(String message) {
        return new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), message);
    }
}
