package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentCommandLog.BaselineFact;
import com.scott.payment.capability.governance.MerchantPaymentCommandLog.BatchFact;
import com.scott.payment.capability.governance.MerchantPaymentGovernanceService.Scope;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineApprove;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineDetail;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineReceipt;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineSubmit;
import com.scott.payment.capability.governance.MerchantPaymentModels.Evidence;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Audit;
import com.scott.payment.capability.governance.MerchantPaymentRepository.LegacyMerchant;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.id.GlobalIdGenerator;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.scott.payment.capability.governance.MerchantPaymentDirectory.normalizeKey;
import static com.scott.payment.capability.governance.MerchantPaymentRules.APPROVED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.LEGACY_SCOPE;
import static com.scott.payment.capability.governance.MerchantPaymentRules.PENDING_VERIFICATION;
import static com.scott.payment.capability.governance.MerchantPaymentRules.invalid;
import static com.scott.payment.capability.governance.MerchantPaymentRules.milliseconds;
import static com.scott.payment.capability.governance.MerchantPaymentRules.now;
import static com.scott.payment.capability.governance.MerchantPaymentRules.reason;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireApplicationRole;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireScope;

/** 登记及复核历史准入证据，使用独立的基线幂等范围，不将候选自动转为正式授权。 */
final class MerchantPaymentBaselines {

    private final MerchantPaymentRepository repository;
    private final GlobalIdGenerator ids;
    private final MerchantPaymentCommandLog commands;

    MerchantPaymentBaselines(MerchantPaymentRepository repository, GlobalIdGenerator ids,
            MerchantPaymentCommandLog commands) {
        this.repository = repository;
        this.ids = ids;
        this.commands = commands;
    }

    /**
     * 证据时间限制在商户创建与冻结时点之间，候选阶段不改变准入范围。
     */
    BaselineReceipt submitBaseline(Scope scope, String merchant, BaselineSubmit request) {
        requireApplicationRole(scope, "ADMIN");
        requireScope(scope, merchant);
        String note = reason(request.reason(), true);
        LocalDateTime cutoff = milliseconds(request.cutoffTime());
        List<Evidence> evidence = request.items().stream().map(item -> new Evidence(normalizeKey(item.itemKey()),
                item.evidenceType(), item.evidenceRef(), milliseconds(item.evidenceTime())))
                .sorted(Comparator.comparing(Evidence::itemKey)).toList();
        if (evidence.stream().map(Evidence::itemKey).distinct().count() != evidence.size()) {
            throw invalid("历史兼容核验项目重复");
        }
        byte[] hash = commands.fingerprint(scope.actor(), "BASELINE_SUBMIT", merchant, cutoff, note, evidence);
        commands.lockMerchant(merchant);
        BaselineReceipt replay = baselineReplay(merchant, request.requestId(), hash);
        if (replay != null) {
            return replay;
        }
        LegacyMerchant legacy = allowFirstBaseline(merchant);
        LocalDateTime now = now();
        if (cutoff == null || cutoff.isAfter(now) || cutoff.isBefore(legacy.createdAt())
                || evidence.stream().anyMatch(item -> item.evidenceTime() == null || item.evidenceTime().isAfter(cutoff)
                        || item.evidenceTime().isBefore(legacy.createdAt()))) {
            throw invalid("历史依据时间必须在商户创建后，且不晚于冻结截止时间");
        }
        String batch = ids.nextId();
        var result = new BaselineReceipt(batch, evidence.size(), evidence.size(), PENDING_VERIFICATION);
        repository.review(LEGACY_SCOPE, new Audit(merchant, batch, "BASELINE_SUBMIT", "NOT_CREATED",
                PENDING_VERIFICATION, note, "BASELINE_BATCH", batch, null, null, request.requestId(), hash,
                commands.boundedJson(result), commands.boundedJson(new BaselineFact(1, cutoff)), now), scope.actor());
        for (Evidence item : evidence) {
            repository.review(LEGACY_SCOPE, new Audit(merchant, batch, "BASELINE_CANDIDATE", "NOT_CREATED",
                    PENDING_VERIFICATION, null, LEGACY_SCOPE, item.itemKey(), null, null, null,
                    null, null, commands.boundedJson(item), now), scope.actor());
        }
        return result;
    }

    /**
     * 使用提交时的截止时间与候选快照，另列复核接受的方式。
     */
    BaselineDetail baseline(Scope scope, String merchant, String batch) {
        requireApplicationRole(scope, "ADMIN");
        requireScope(scope, merchant);
        var header = repository.pendingBaseline(merchant, batch)
                .orElseThrow(() -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
        BaselineFact fact = commands.readJson(header.fact(), BaselineFact.class);
        List<String> approved = repository.approvedBaselineKeys(merchant, batch);
        return new BaselineDetail(batch, fact.cutoffTime(), baselineEvidence(merchant, batch), approved,
                approved.isEmpty() ? PENDING_VERIFICATION : APPROVED);
    }

    /**
     * 核对提交人与复核人分离，仅为本批次确认的候选登记授权依据和变更事件。
     */
    BaselineReceipt approveBaseline(Scope scope, String merchant, String batch, BaselineApprove request) {
        requireApplicationRole(scope, "ADMIN");
        requireScope(scope, merchant);
        String note = reason(request.reason(), true);
        List<String> keys = request.approvedItemKeys().stream().map(MerchantPaymentDirectory::normalizeKey)
                .distinct().sorted().toList();
        byte[] hash = commands.fingerprint(scope.actor(), "BASELINE_APPROVE", merchant, batch, keys, note);
        long revision = commands.lockMerchant(merchant);
        BaselineReceipt replay = baselineReplay(merchant, request.requestId(), hash);
        if (replay != null) {
            return replay;
        }
        var header = repository.pendingBaseline(merchant, batch)
                .orElseThrow(() -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
        if (header.maker() == null || header.maker() == scope.actor().user()) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN.getCode(), "不能复核本人提交的历史兼容基线");
        }
        allowFirstBaseline(merchant);
        List<Evidence> evidence = baselineEvidence(merchant, batch);
        Map<String, Evidence> candidates = evidence.stream()
                .collect(Collectors.toMap(Evidence::itemKey, Function.identity()));
        if (keys.isEmpty() || !candidates.keySet().containsAll(keys)) {
            throw invalid("审批只能选取本批次中具有待核验依据的支付方式");
        }
        LocalDateTime now = now();
        long changedRevision = Math.incrementExact(revision);
        var result = new BaselineReceipt(batch, keys.size(), candidates.size() - keys.size(), APPROVED);
        repository.review(LEGACY_SCOPE, new Audit(merchant, batch, "BASELINE_REVIEW", PENDING_VERIFICATION,
                APPROVED, note, "BASELINE_BATCH", batch, null, null, request.requestId(), hash,
                commands.boundedJson(result), commands.boundedJson(new BatchFact(1, keys)), now), scope.actor());
        repository.bindLegacyBaseline(merchant, batch, revision, now);
        for (String key : keys) {
            long review = repository.review(LEGACY_SCOPE, new Audit(merchant, batch, "BASELINE_APPROVE",
                    PENDING_VERIFICATION, APPROVED, note, LEGACY_SCOPE, key, null, null, null,
                    null, null, commands.boundedJson(candidates.get(key)), now), scope.actor());
            commands.publish(merchant, key, null, null, review, changedRevision, "CONFIGURATION_CHANGED", now);
        }
        return result;
    }

    private List<Evidence> baselineEvidence(String merchant, String batch) {
        return repository.candidateEvidence(merchant, batch).stream()
                .map(value -> commands.readJson(value, Evidence.class))
                .toList();
    }

    /** 历史基线只能首次登记，已关联批次或进入其他管控模式的商户拒绝重复提交。 */
    private LegacyMerchant allowFirstBaseline(String merchant) {
        LegacyMerchant legacy = repository.legacyMerchant(merchant).orElseThrow(
                () -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
        if (legacy.batch() != null || legacy.mode() != null && !"LEGACY_OBSERVE".equals(legacy.mode())) {
            throw invalid("该商户不能从此入口登记新的历史兼容基线");
        }
        return legacy;
    }

    /** 在历史基线专用的幂等范围内核对请求指纹，命中后返回原批次回执。 */
    private BaselineReceipt baselineReplay(String merchant, String command, byte[] hash) {
        return repository.replay(LEGACY_SCOPE, merchant, command)
                .map(prior -> commands.receipt(prior, hash, BaselineReceipt.class)).orElse(null);
    }
}
