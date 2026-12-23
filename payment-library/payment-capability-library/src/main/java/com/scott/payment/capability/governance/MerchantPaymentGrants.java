package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentCommandLog.ActionFact;
import com.scott.payment.capability.governance.MerchantPaymentGovernanceService.Scope;
import com.scott.payment.capability.governance.MerchantPaymentModels.Change;
import com.scott.payment.capability.governance.MerchantPaymentModels.ItemReceipt;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Actor;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Audit;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Grant;
import com.scott.payment.capability.governance.MerchantPaymentRepository.LegacyMerchant;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;

import java.time.LocalDateTime;
import java.util.Set;

import static com.scott.payment.capability.governance.MerchantPaymentCommandLog.withReview;
import static com.scott.payment.capability.governance.MerchantPaymentDirectory.normalizeKey;
import static com.scott.payment.capability.governance.MerchantPaymentRules.LEGACY_OBSERVED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.SUSPENDED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.TERMINATED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.effectiveStatus;
import static com.scott.payment.capability.governance.MerchantPaymentRules.invalid;
import static com.scott.payment.capability.governance.MerchantPaymentRules.milliseconds;
import static com.scott.payment.capability.governance.MerchantPaymentRules.nextGrantStatus;
import static com.scott.payment.capability.governance.MerchantPaymentRules.now;
import static com.scott.payment.capability.governance.MerchantPaymentRules.reason;
import static com.scott.payment.capability.governance.MerchantPaymentRules.rejectUnexpectedTimes;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireApplicationRole;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireScope;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireVersion;
import static com.scott.payment.capability.governance.MerchantPaymentRules.version;

/** 对正式授权及历史冻结范围执行版本校验和状态变更，保留独立的历史限制来源。 */
final class MerchantPaymentGrants {

    private final MerchantPaymentRepository repository;
    private final MerchantPaymentCommandLog commands;

    MerchantPaymentGrants(MerchantPaymentRepository repository, MerchantPaymentCommandLog commands) {
        this.repository = repository;
        this.commands = commands;
    }

    /**
     * 锁定商户并核对重试回执后再校验授权版本，历史来源恢复时还要检查冻结范围。
     */
    ItemReceipt changeGrant(Scope scope, String merchant, String rawKey, String action, Change input) {
        requireApplicationRole(scope, "ADMIN");
        requireScope(scope, merchant);
        String key = normalizeKey(rawKey);
        String reason = reason(input.reason(), true);
        long expected = version(input.expectedVersion());
        LocalDateTime requestedEffective = milliseconds(input.effectiveTime());
        LocalDateTime requestedExpiry = milliseconds(input.expireTime());
        if (!"VALIDITY".equals(action)) {
            rejectUnexpectedTimes(input);
        }
        byte[] hash = commands.fingerprint(scope.actor(), action, key, expected, reason, requestedEffective,
                requestedExpiry);
        long revision = commands.lockMerchant(merchant);
        ItemReceipt replay = commands.itemReplay(merchant, input.requestId(), hash);
        if (replay != null) {
            return replay;
        }
        Grant grant = repository.lockGrant(merchant, key).orElse(null);
        if (grant == null) {
            return restrictHistoricalGrant(scope.actor(), merchant, key, action, input, expected, reason, hash,
                    revision);
        }
        requireVersion(grant.version(), expected);
        if ("RESTORE".equals(action) && "HISTORICAL_BASELINE".equals(grant.source())
                && !repository.frozenMethods(merchant).contains(key)) {
            throw invalid("历史兼容范围已失效，不允许恢复");
        }
        String status = nextGrantStatus(grant.status(), action);
        LocalDateTime effective = requestedEffective == null ? grant.effective() : requestedEffective;
        LocalDateTime expires = "VALIDITY".equals(action) ? requestedExpiry : grant.expires();
        if (expires != null && !expires.isAfter(effective)) {
            throw invalid("到期时间必须晚于生效时间");
        }
        LocalDateTime now = now();
        long nextVersion = Math.incrementExact(grant.version());
        ItemReceipt receipt = new ItemReceipt(null, null, key, effectiveStatus(status, effective, expires, now),
                Long.toString(nextVersion), Long.toString(nextVersion), null);
        var facts = new ActionFact(1, key, null, null, null, grant.version(), nextVersion, grant.status(), status,
                grant.effective(), grant.expires(), effective, expires);
        long reviewId = repository.review(new Audit(merchant, null, action, grant.status(), status, reason,
                "AUTHORIZATION", key, null, null, input.requestId(), hash, commands.boundedJson(receipt),
                commands.boundedJson(facts), now), scope.actor());
        repository.revise(merchant, grant, status, effective, expires, reviewId, now);
        revision = repository.advanceRevision(merchant, revision);
        commands.publish(merchant, key, null, null, reviewId, revision, action, now);
        return withReview(receipt, reviewId);
    }

    /** 仅允许暂停或终止已冻结且尚无正式版本的历史方式。首次限制同时写入版本、审计和变更事件。 */
    private ItemReceipt restrictHistoricalGrant(Actor actor, String merchant, String key, String action, Change input,
            long expected, String reason, byte[] hash, long revision) {
        if (expected != 0L || !Set.of("SUSPEND", "TERMINATE").contains(action)
                || !repository.frozenMethods(merchant).contains(key)) {
            throw invalid("尚未开通该支付方式");
        }
        LegacyMerchant legacy = repository.legacyMerchant(merchant).orElseThrow(
                () -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
        LocalDateTime now = now();
        String status = "SUSPEND".equals(action) ? SUSPENDED : TERMINATED;
        ItemReceipt receipt = new ItemReceipt(null, null, key, status, "1", "1", null);
        var facts = new ActionFact(1, key, null, null, null, 0L, 1L, LEGACY_OBSERVED, status,
                null, null, now, null);
        long reviewId = repository.review(new Audit(merchant, legacy.batch(), action, LEGACY_OBSERVED, status, reason,
                "AUTHORIZATION", key, null, null, input.requestId(), hash, commands.boundedJson(receipt),
                commands.boundedJson(facts), now), actor);
        repository.restrictLegacy(merchant, key, legacy.batch(), status, reviewId, now);
        long changedRevision = repository.advanceRevision(merchant, revision);
        commands.publish(merchant, key, null, null, reviewId, changedRevision, action, now);
        return withReview(receipt, reviewId);
    }
}
