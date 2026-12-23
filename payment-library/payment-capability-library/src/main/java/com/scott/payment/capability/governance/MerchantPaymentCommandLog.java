package com.scott.payment.capability.governance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scott.payment.capability.governance.MerchantPaymentModels.ItemReceipt;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Actor;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Audit;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Item;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Review;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static com.scott.payment.capability.governance.MerchantPaymentRules.invalid;

/** 在宿主的写事务内核对幂等指纹、读取原回执并发布治理事件。此处不创建新事务。 */
final class MerchantPaymentCommandLog {

    private final MerchantPaymentRepository repository;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    MerchantPaymentCommandLog(MerchantPaymentRepository repository, ObjectMapper json,
            ApplicationEventPublisher events) {
        this.repository = repository;
        this.json = json;
        this.events = events;
    }

    /** 先锁定商户再处理明细和授权，返回本次变更推进前的商户修订号。 */
    long lockMerchant(String merchant) {
        return repository.lockMerchant(merchant).orElseThrow(() -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
    }

    /** 保存当前轮次的状态迁移、请求指纹和回执，供审计及相同请求重试使用。 */
    long reviewItem(Item item, Actor actor, String action, String status, String reason, int round,
            String requestId, byte[] hash, ItemReceipt receipt, Object facts, LocalDateTime now) {
        return repository.review(new Audit(item.merchant(), item.application(), action, item.status(), status, reason,
                "APPLICATION_ITEM", Long.toString(item.id()), item.id(), round, requestId,
                hash, boundedJson(receipt), boundedJson(facts), now), actor);
    }

    /** 在当前命令内发布带复核编号和修订号的应用事件，消息投递由宿主装配的监听器处理。 */
    void publish(String merchant, String key, Long item, Integer round, long review, long revision,
            String action, LocalDateTime now) {
        events.publishEvent(
                new MerchantPaymentGovernanceEvent(merchant, key, item, round, review, revision, action, now));
    }

    /** 重复命令通过指纹校验后复用原回执与复核编号，不再次执行状态迁移。 */
    ItemReceipt itemReplay(String merchant, String command, byte[] hash) {
        Review prior = repository.replay(merchant, command).orElse(null);
        return prior == null ? null : withReview(receipt(prior, hash, ItemReceipt.class), prior.id());
    }

    /** 按商户与请求号查找既有命令，缺少历史记录时才进入首次执行流程。 */
    <T> Optional<T> replay(String merchant, String command, byte[] hash, Class<T> type) {
        return repository.replay(merchant, command).map(prior -> receipt(prior, hash, type));
    }

    /** 仅允许内容一致的请求读取原回执，缺少指纹或摘要不一致均视为幂等冲突。 */
    <T> T receipt(Review prior, byte[] hash, Class<T> type) {
        if (prior.hash() == null || !MessageDigest.isEqual(prior.hash(), hash)) {
            throw new ServiceException(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT);
        }
        return readJson(prior.result(), type);
    }

    /** 仅反序列化调用方指定的回执或事实类型，损坏的旧记录不能按首次执行处理。 */
    <T> T readJson(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("merchant payment review receipt is unreadable", exception);
        }
    }

    static ItemReceipt withReview(ItemReceipt receipt, long reviewId) {
        return new ItemReceipt(receipt.applicationNo(), receipt.itemId(), receipt.itemKey(), receipt.status(),
                receipt.version(), receipt.authorizationVersion(), Long.toString(reviewId));
    }

    /** 指纹同时绑定协议版本、操作端、账号、用户和动作参数，防止跨主体或跨动作复用请求号。 */
    byte[] fingerprint(Actor actor, String action, Object... payload) {
        var fields = new ArrayList<>();
        fields.addAll(List.of("MERCHANT_PAYMENT_METHOD_V1", actor.app(), actor.account(), actor.user(), action));
        fields.addAll(Arrays.asList(payload));
        try {
            return MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(fields));
        } catch (NoSuchAlgorithmException | JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** 按 UTF-8 编码后的字节数限制审计快照和回执，超过 8192 字节时拒绝写入。 */
    String boundedJson(Object value) {
        try {
            String encoded = json.writeValueAsString(value);
            if (encoded.getBytes(StandardCharsets.UTF_8).length > 8192) {
                throw invalid("申请数据超出长度限制");
            }
            return encoded;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("merchant payment review data cannot be encoded", exception);
        }
    }

    /** 按规范键冻结本次提交或确认的方式集合，字段与历史 JSON 保持一致。 */
    record BatchFact(int schemaVersion, List<String> itemKeys) {
    }

    /** 历史证据只能覆盖本批次的冻结截止时间。 */
    record BaselineFact(int schemaVersion, LocalDateTime cutoffTime) {
    }

    /** 记录提交时的授权版本，便于后续核对重提轮次和授权变化。 */
    record ApplicationFact(int schemaVersion, String itemKey, String operation, long expectedGrantVersion,
            int round, long version) {
    }

    /** 申请审批和授权变更共用的前后状态快照，未涉及的版本或时间保持为空。 */
    record ActionFact(int schemaVersion, String itemKey, Integer round, Long beforeItemVersion,
            Long afterItemVersion, Long beforeGrantVersion, Long afterGrantVersion,
            String beforeGrantStatus, String afterGrantStatus, LocalDateTime beforeEffective,
            LocalDateTime beforeExpiry, LocalDateTime afterEffective, LocalDateTime afterExpiry) {
    }
}
