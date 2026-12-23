package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentCommandLog.ActionFact;
import com.scott.payment.capability.governance.MerchantPaymentCommandLog.ApplicationFact;
import com.scott.payment.capability.governance.MerchantPaymentCommandLog.BatchFact;
import com.scott.payment.capability.governance.MerchantPaymentGovernanceService.Scope;
import com.scott.payment.capability.governance.MerchantPaymentModels.Apply;
import com.scott.payment.capability.governance.MerchantPaymentModels.BatchReceipt;
import com.scott.payment.capability.governance.MerchantPaymentModels.Change;
import com.scott.payment.capability.governance.MerchantPaymentModels.Decision;
import com.scott.payment.capability.governance.MerchantPaymentModels.ItemReceipt;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Audit;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Grant;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Item;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.id.GlobalIdGenerator;
import org.springframework.context.i18n.LocaleContextHolder;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.scott.payment.capability.governance.MerchantPaymentCommandLog.withReview;
import static com.scott.payment.capability.governance.MerchantPaymentDirectory.requireEnabled;
import static com.scott.payment.capability.governance.MerchantPaymentRepository.requireChanged;
import static com.scott.payment.capability.governance.MerchantPaymentRules.ACTIVE;
import static com.scott.payment.capability.governance.MerchantPaymentRules.APPROVED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.PENDING;
import static com.scott.payment.capability.governance.MerchantPaymentRules.RETURNED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.TERMINATED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.invalid;
import static com.scott.payment.capability.governance.MerchantPaymentRules.now;
import static com.scott.payment.capability.governance.MerchantPaymentRules.reason;
import static com.scott.payment.capability.governance.MerchantPaymentRules.rejectUnexpectedTimes;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireApplicationRole;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireScope;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireVersion;
import static com.scott.payment.capability.governance.MerchantPaymentRules.version;

/** 处理申请、审核、重提和撤回，所有写入均由公开入口持有同一主库事务。 */
final class MerchantPaymentApplications {

    private final MerchantPaymentRepository repository;
    private final GlobalIdGenerator ids;
    private final MerchantPaymentCommandLog commands;

    MerchantPaymentApplications(MerchantPaymentRepository repository, GlobalIdGenerator ids,
            MerchantPaymentCommandLog commands) {
        this.repository = repository;
        this.ids = ids;
        this.commands = commands;
    }

    /**
     * 规范化方式集合后先查历史回执，再按键排序锁定授权，避免重试被后续目录变动拒绝。
     */
    BatchReceipt apply(Scope scope, String merchant, Apply input) {
        requireScope(scope, merchant);
        String reason = reason(input.reason(), "ADMIN".equals(scope.actor().app()));
        List<String> keys = input.items().stream().map(MerchantPaymentDirectory::normalizeKey)
                .distinct().sorted().toList();
        byte[] hash = commands.fingerprint(scope.actor(), "SUBMIT", merchant, reason, keys);
        long revision = commands.lockMerchant(merchant);
        BatchReceipt previous = commands.replay(merchant, input.requestId(), hash, BatchReceipt.class).orElse(null);
        if (previous != null) {
            return previous;
        }

        Map<String, Grant> originalGrants = new LinkedHashMap<>();
        Map<String, String> failures = new LinkedHashMap<>();
        for (String key : keys) {
            Grant grant = repository.lockGrant(merchant, key).orElse(null);
            if (grant != null && !TERMINATED.equals(grant.status())) {
                failures.put(key, "已有授权");
            } else if (repository.hasActiveItem(merchant, key)) {
                failures.put(key, "已有进行中的申请");
            }
            originalGrants.put(key, grant);
        }
        Map<String, String> directory = lockedDirectory();
        for (String key : keys) {
            if (!directory.containsKey(key)) {
                failures.putIfAbsent(key, "当前未启用");
            }
        }
        if (!failures.isEmpty()) {
            throw invalid(failures.entrySet().stream().map(entry -> entry.getKey() + " " + entry.getValue())
                    .collect(Collectors.joining("、")));
        }

        String application = ids.nextId();
        LocalDateTime now = now();
        BatchReceipt receipt = new BatchReceipt(application, keys.size());
        repository.review(new Audit(merchant, application, "SUBMIT", "NOT_CREATED", PENDING, reason,
                "APPLICATION_BATCH", application, null, null, input.requestId(), hash, commands.boundedJson(receipt),
                commands.boundedJson(new BatchFact(1, keys)), now), scope.actor());
        String source = "ADMIN".equals(scope.actor().app()) ? "ADMIN_PROXY" : "MERCHANT";
        for (Map.Entry<String, Grant> original : originalGrants.entrySet()) {
            String key = original.getKey();
            Grant grant = original.getValue();
            String operation = grant == null ? "APPLY" : "REAPPLY";
            long grantVersion = grant == null ? 0L : grant.version();
            long item = repository.insertItem(merchant, key, application, input.requestId(), reason,
                    source, operation, grantVersion, scope.actor(), now);
            long audit = repository.review(new Audit(merchant, application, "SUBMIT", "NOT_CREATED", PENDING, reason,
                    "APPLICATION_ITEM", Long.toString(item), item, 1, null, null, null,
                    commands.boundedJson(new ApplicationFact(1, key, operation, grantVersion, 1, 1)), now),
                    scope.actor());
            commands.publish(merchant, key, item, 1, audit, revision, "SUBMIT", now);
        }
        return receipt;
    }

    /**
     * 核对本轮申请人与审核人，审批通过才创建或恢复正式授权并推进商户修订号。
     */
    ItemReceipt decide(Scope scope, long id, Decision input) {
        requireApplicationRole(scope, "ADMIN");
        String merchant = findMerchant(scope, id);
        String reason = reason(input.reason(), !"APPROVE".equals(input.decision()));
        long expected = version(input.expectedVersion());
        byte[] hash = commands.fingerprint(scope.actor(), input.decision(), Long.toString(id), expected, reason);
        long revision = commands.lockMerchant(merchant);
        ItemReceipt replay = commands.itemReplay(merchant, input.requestId(), hash);
        if (replay != null) {
            return replay;
        }
        Item item = lockItem(merchant, id);
        requireVersion(item.version(), expected);
        if (!PENDING.equals(item.status())) {
            throw invalid("申请状态已变化，请刷新");
        }
        if (repository.submittedThisRound(item, scope.actor().user())) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN.getCode(), "不能复核本人提交的申请");
        }
        Grant grant = repository.lockGrant(merchant, item.itemKey()).orElse(null);
        requireExpectedGrant(item, grant);
        requireEnabled(lockedDirectory(), item.itemKey());
        LocalDateTime now = now();
        String status = switch (input.decision()) {
            case "APPROVE" -> APPROVED;
            case "RETURN" -> RETURNED;
            case "REJECT" -> "REJECTED";
            default -> throw invalid("申请决策无效");
        };
        Long grantVersion = APPROVED.equals(status) ? (grant == null ? 1L : Math.incrementExact(grant.version()))
                : null;
        ItemReceipt receipt = itemReceipt(item, status, Math.incrementExact(item.version()), grantVersion);
        Object facts = new ActionFact(1, item.itemKey(), item.round(), item.version(), item.version() + 1,
                grant == null ? null : grant.version(), grantVersion, grant == null ? null : grant.status(),
                APPROVED.equals(status) ? ACTIVE : null, grant == null ? null : grant.effective(),
                grant == null ? null : grant.expires(), APPROVED.equals(status) ? now : null, null);
        long reviewId = commands.reviewItem(item, scope.actor(), input.decision(), status, reason, item.round(),
                input.requestId(), hash, receipt, facts, now);
        if (APPROVED.equals(status)) {
            repository.approve(item, grant, scope.actor(), reviewId, now);
            revision = repository.advanceRevision(merchant, revision);
        }
        requireChanged(repository.transitionItem(item, status, now));
        commands.publish(merchant, item.itemKey(), item.id(), item.round(), reviewId, revision, input.decision(), now);
        return withReview(receipt, reviewId);
    }

    /**
     * 重提须重新核验目录并增加轮次，撤回保留原轮次供追溯。
     */
    ItemReceipt changeApplication(Scope scope, long id, Change input, boolean resubmit) {
        requireApplicationRole(scope, "MERCHANT");
        String merchant = findMerchant(scope, id);
        String action = resubmit ? "RESUBMIT" : "WITHDRAW";
        String reason = reason(input.reason(), resubmit);
        rejectUnexpectedTimes(input);
        long expected = version(input.expectedVersion());
        if (expected <= 0L) {
            throw invalid("申请记录版本无效");
        }
        byte[] hash = commands.fingerprint(scope.actor(), action, Long.toString(id), expected, reason);
        long revision = commands.lockMerchant(merchant);
        ItemReceipt replay = commands.itemReplay(merchant, input.requestId(), hash);
        if (replay != null) {
            return replay;
        }
        Item item = lockItem(merchant, id);
        requireVersion(item.version(), expected);
        if (!RETURNED.equals(item.status()) && (resubmit || !PENDING.equals(item.status()))) {
            throw invalid("申请状态已变化，请刷新");
        }
        int round = resubmit ? Math.incrementExact(item.round()) : item.round();
        String status = resubmit ? PENDING : "WITHDRAWN";
        LocalDateTime now = now();
        if (resubmit) {
            Grant grant = repository.lockGrant(merchant, item.itemKey()).orElse(null);
            requireExpectedGrant(item, grant);
            requireEnabled(lockedDirectory(), item.itemKey());
            requireChanged(repository.resubmit(item, scope.actor(), reason, now));
        } else {
            requireChanged(repository.transitionItem(item, status, now));
        }
        ItemReceipt receipt = itemReceipt(item, status, Math.incrementExact(item.version()), null);
        long reviewId = commands.reviewItem(item, scope.actor(), action, status, reason, round, input.requestId(), hash,
                receipt, new ApplicationFact(1, item.itemKey(), item.operation(), item.expectedGrantVersion(),
                        round, item.version() + 1),
                now);
        commands.publish(merchant, item.itemKey(), item.id(), round, reviewId, revision, action, now);
        return withReview(receipt, reviewId);
    }

    /** 以明细的实际归属核对操作范围，避免仅凭明细编号跨商户审批。 */
    private String findMerchant(Scope scope, long itemId) {
        Item item = repository.findItem(itemId).orElseThrow(() -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
        requireScope(scope, item.merchant());
        return item.merchant();
    }

    /** 在已锁定商户下重新读取并锁定申请明细，后续状态判断以此记录为准。 */
    private Item lockItem(String merchant, long id) {
        return repository.lockItem(merchant, id).orElseThrow(() -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
    }

    /** 首次申请要求尚无授权，重新申请要求原授权仍为终止状态且版本未变。 */
    private static void requireExpectedGrant(Item item, Grant grant) {
        if (item.expectedGrantVersion() == 0L ? grant != null
                : grant == null || grant.version() != item.expectedGrantVersion()
                        || !TERMINATED.equals(grant.status())) {
            throw invalid("当前授权已变化，请刷新");
        }
    }

    private static ItemReceipt itemReceipt(Item item, String status, long version, Long grantVersion) {
        return new ItemReceipt(item.application(), Long.toString(item.id()), item.itemKey(), status,
                Long.toString(version), grantVersion == null ? null : grantVersion.toString(), null);
    }

    /** 写操作先锁定商户及相关授权，再读取受共享锁保护的目录，避免审批时目录已切换。 */
    private Map<String, String> lockedDirectory() {
        return MerchantPaymentDirectory.enabled(repository.directory(true), LocaleContextHolder.getLocale());
    }
}
