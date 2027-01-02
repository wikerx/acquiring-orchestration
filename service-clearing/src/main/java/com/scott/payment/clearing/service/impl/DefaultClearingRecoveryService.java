package com.scott.payment.clearing.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.clearing.config.ClearingProperties;
import com.scott.payment.clearing.domain.model.ClearingOperationFacts;
import com.scott.payment.clearing.domain.state.ClearingAnomalyTypeEnum;
import com.scott.payment.clearing.domain.state.ClearingFailureCodeEnum;
import com.scott.payment.clearing.domain.state.ClearingStateEnum;
import com.scott.payment.clearing.entity.ClearingCompensationCandidateDO;
import com.scott.payment.clearing.entity.ClearingTransactionEventOutboxDO;
import com.scott.payment.clearing.entity.ClearingTransactionFinanceStateDO;
import com.scott.payment.clearing.entity.ClearingTransactionOperationDO;
import com.scott.payment.clearing.exception.ClearingProcessingException;
import com.scott.payment.clearing.exception.ClearingRecoveryConflictException;
import com.scott.payment.clearing.mapper.ClearingTransactionEventOutboxMapper;
import com.scott.payment.clearing.mapper.ClearingTransactionFinanceStateMapper;
import com.scott.payment.clearing.service.ClearingAnomalyService;
import com.scott.payment.clearing.service.ClearingProjectionService;
import com.scott.payment.clearing.service.ClearingRecoveryService;
import com.scott.payment.clearing.support.ClearingTimeSupport;
import com.scott.payment.component.core.id.GlobalIdGenerator;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.db.constant.DataSourceName;
import com.scott.payment.component.mq.constant.MqTag;
import com.scott.payment.component.mq.constant.MqTopic;
import com.scott.payment.component.mq.message.ClearingRetryDueMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

/**
 * 清分补偿恢复实现。数据库 finance state 和交易 Outbox 在同一短事务内更新， 确定性 event_no 唯一键负责重复扫描去重，Redis 不参与财务幂等。
 */
@Service
@Slf4j
public class DefaultClearingRecoveryService implements ClearingRecoveryService {

    /**
     * 补偿任务重新排期时写入财务状态和 Outbox 的固定失败原因。
     */
    private static final String FAILURE_CODE = ClearingFailureCodeEnum.CLEARING_COMPENSATION_DUE.name();
    /**
     * 补偿重投事件允许持久化到 Outbox 的最大投递次数。
     */
    private static final int OUTBOX_MAX_RETRY_COUNT = 10;
    /**
     * 补偿恢复后重新投递清分事件的最小延迟分钟数。
     */
    private static final long RESCHEDULE_DELAY_MINUTES = 1L;
    private static final Set<String> RETRYABLE_STATUSES = Set.of(
            "NOT_CLEARED", "PENDING", "PROCESSING", "FAILED", "WAITING_SOURCE");

    private final ClearingTransactionFinanceStateMapper financeStateMapper;
    private final ClearingTransactionEventOutboxMapper outboxMapper;
    private final ClearingProjectionService projectionService;
    private final GlobalIdGenerator idGenerator;
    private final ClearingProperties properties;
    private final ClearingAnomalyService anomalyService;

    /**
     * 创建清分恢复服务，并注入状态锁、可靠事件、投影、编号和异常记录依赖。
     */
    public DefaultClearingRecoveryService(ClearingTransactionFinanceStateMapper financeStateMapper,
                                          ClearingTransactionEventOutboxMapper outboxMapper,
                                          ClearingProjectionService projectionService,
                                          GlobalIdGenerator idGenerator,
                                          ClearingProperties properties,
                                          ClearingAnomalyService anomalyService) {
        this.financeStateMapper = financeStateMapper;
        this.outboxMapper = outboxMapper;
        this.projectionService = projectionService;
        this.idGenerator = idGenerator;
        this.properties = properties;
        this.anomalyService = anomalyService;
    }

    /**
     * 在独立事务中恢复一个补偿候选，并以当前权威状态决定重试或人工复核。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public String recover(ClearingCompensationCandidateDO candidate, LocalDateTime now) {
        requireCandidate(candidate, now);
        ClearingTransactionFinanceStateDO state = financeStateMapper.selectForUpdate(
                candidate.getTransactionId(), candidate.getTransactionDateTime());
        if (state == null) {
            if (!"MISSING_FINANCE_STATE".equals(candidate.getReason())) {
                return "SKIPPED_STALE";
            }
            financeStateMapper.insertIfAbsent(
                    "FS" + idGenerator.nextId(), toOperation(candidate), now);
            state = financeStateMapper.selectForUpdate(
                    candidate.getTransactionId(), candidate.getTransactionDateTime());
        }
        if (!validIdentity(candidate, state)) {
            return "SKIPPED_STALE";
        }

        // 身份匹配后再区分版本损坏与正常并发更新，损坏记录必须留待人工核对。
        int version = requiredVersion(state);
        ClearingStateEnum status = parseStatus(state.getClearingStatus());
        if (status.isCompletedTerminal()) {
            return repairCompletedProjection(candidate, state, status, now);
        }
        if (status == ClearingStateEnum.MANUAL_REVIEW) {
            return "MANUAL_REVIEW";
        }
        if (!RETRYABLE_STATUSES.contains(status.name()) || !stillEligible(candidate, state, now)) {
            return "SKIPPED_STALE";
        }

        int retryCount = value(state.getClearingRetryCount());
        if (retryCount >= properties.getMaxRetryCount()) {
            int affected = financeStateMapper.escalateCompensationReview(
                    state.getTransactionId(), state.getTransactionDateTime(), status.name(),
                    version, expectedDeadline(status, state),
                    "clearing compensation exhausted after " + retryCount + " retries", now);
            if (affected != 1) {
                return "SKIPPED_STALE";
            }
            updateProjection(candidate, ClearingStateEnum.MANUAL_REVIEW,
                    ClearingFailureCodeEnum.CLEARING_RETRY_EXHAUSTED.name(), now);
            anomalyService.record(toFacts(candidate), state.getFinanceStateId(), value(state.getClearingRevision()),
                    ClearingAnomalyTypeEnum.MANUAL_REVIEW,
                    ClearingFailureCodeEnum.CLEARING_RETRY_EXHAUSTED.name(),
                    "clearing compensation retry limit reached", now);
            return "MANUAL_REVIEW";
        }

        int nextRetryCount = retryCount + 1;
        LocalDateTime deliverAt = now.plusMinutes(RESCHEDULE_DELAY_MINUTES)
                .truncatedTo(ChronoUnit.MILLIS);
        String previousReason = StringUtils.hasText(state.getLastFailureCode())
                ? state.getLastFailureCode() : candidate.getReason();
        String summary = "compensation retry for " + previousReason;
        int affected = financeStateMapper.scheduleCompensationRetry(
                state.getTransactionId(), state.getTransactionDateTime(), status.name(),
                version, expectedDeadline(status, state), nextRetryCount, deliverAt,
                FAILURE_CODE, summary, now);
        if (affected != 1) {
            return "SKIPPED_STALE";
        }

        ClearingTransactionEventOutboxDO outbox = retryOutbox(
                candidate, state, nextRetryCount, deliverAt, now);
        boolean inserted = persistRetryOutbox(outbox);
        updateProjection(candidate, ClearingStateEnum.FAILED, FAILURE_CODE, now);
        return inserted ? "RETRY_SCHEDULED" : "ALREADY_SCHEDULED";
    }

    /**
     * 在 finance state 行锁事务内核对稳定事件身份；非同一事件的唯一键冲突必须使事务回滚。
     */
    private boolean persistRetryOutbox(ClearingTransactionEventOutboxDO expected) {
        ClearingTransactionEventOutboxDO existing = outboxMapper.selectByEventNoForUpdate(
                expected.getEventNo(), expected.getTransactionDateTime());
        if (existing != null) {
            if (!sameOutboxIdentity(existing, expected)) {
                throw new ClearingRecoveryConflictException(
                        ClearingRecoveryConflictException.Reason.RETRY_OUTBOX_IDENTITY_CONFLICT,
                        "clearing retry outbox identity is inconsistent");
            }
            return false;
        }
        if (outboxMapper.insertLogical(expected) != 1) {
            throw new IllegalStateException("clearing retry outbox insert did not affect one row");
        }
        return true;
    }

    /**
     * 确定性事件号冲突后核对完整消息路由身份，防止错误幂等。
     */
    private boolean sameOutboxIdentity(ClearingTransactionEventOutboxDO actual,
                                       ClearingTransactionEventOutboxDO expected) {
        return Objects.equals(actual.getEventNo(), expected.getEventNo())
                && Objects.equals(actual.getAggregateType(), expected.getAggregateType())
                && Objects.equals(actual.getAggregateNo(), expected.getAggregateNo())
                && Objects.equals(actual.getTransactionId(), expected.getTransactionId())
                && Objects.equals(actual.getOperationId(), expected.getOperationId())
                && Objects.equals(actual.getMerchantId(), expected.getMerchantId())
                && Objects.equals(actual.getMerchantOrderNo(), expected.getMerchantOrderNo())
                && Objects.equals(actual.getTransactionType(), expected.getTransactionType())
                && Objects.equals(actual.getEventType(), expected.getEventType())
                && Objects.equals(actual.getTopic(), expected.getTopic())
                && Objects.equals(actual.getTag(), expected.getTag())
                && Objects.equals(actual.getMessageKey(), expected.getMessageKey())
                && Objects.equals(actual.getMessageGroup(), expected.getMessageGroup())
                && Objects.equals(actual.getDeliveryMode(), expected.getDeliveryMode())
                && Objects.equals(actual.getDeliverAt(), expected.getDeliverAt())
                && Objects.equals(actual.getPayloadJson(), expected.getPayloadJson());
    }

    /**
     * 已完成财务事实只修复缺失查询投影，不重复写清分明细或幂等记录。
     */
    private String repairCompletedProjection(ClearingCompensationCandidateDO candidate,
                                             ClearingTransactionFinanceStateDO state,
                                             ClearingStateEnum status,
                                             LocalDateTime now) {
        if (!"PROJECTION_MISMATCH".equals(candidate.getReason())) {
            return "ALREADY_COMPLETED";
        }
        anomalyService.record(toFacts(candidate), state.getFinanceStateId(), value(state.getClearingRevision()),
                ClearingAnomalyTypeEnum.PROJECTION_MISMATCH, "PROJECTION_MISMATCH",
                "clearing finance state and transaction projection are inconsistent", now);
        try {
            projectionService.updateResolvingLocator(toFacts(candidate), status, null, now);
            anomalyService.resolve(state.getTransactionId(), state.getTransactionDateTime(),
                    state.getFinanceStateId() + ":" + value(state.getClearingRevision()), now);
            return "PROJECTION_REPAIRED";
        } catch (ClearingProcessingException | IllegalStateException exception) {
            log.warn("清分补偿投影状态已过期, event: CLEARING_COMPENSATION_PROJECTION_STALE, transactionId: {}, status: {}, reason: {}",
                    state.getTransactionId(), status, exception.getMessage());
            return "SKIPPED_STALE";
        }
    }

    /**
     * 补偿写入前重新核对状态、版本、截止时间和失败分类。
     */
    private boolean stillEligible(ClearingCompensationCandidateDO candidate,
                                  ClearingTransactionFinanceStateDO state,
                                  LocalDateTime now) {
        if (candidate.getFinanceStateId() != null
                && (!Objects.equals(candidate.getFinanceStateVersion(), state.getVersion())
                    || !Objects.equals(candidate.getClearingStatus(), state.getClearingStatus()))) {
            return false;
        }
        return switch (state.getClearingStatus()) {
            case "PROCESSING" -> state.getProcessingDeadline() != null
                    && !state.getProcessingDeadline().isAfter(now)
                    && Objects.equals(candidate.getProcessingDeadline(), state.getProcessingDeadline());
            case "FAILED", "WAITING_SOURCE" -> state.getNextRetryTime() != null
                    && !state.getNextRetryTime().isAfter(now);
            case "NOT_CLEARED", "PENDING" -> true;
            default -> false;
        };
    }

    /**
     * 仅 PROCESSING 补偿要求扫描租约截止点与锁读状态一致，其他可恢复状态不携带租约身份。
     */
    private LocalDateTime expectedDeadline(ClearingStateEnum status,
                                           ClearingTransactionFinanceStateDO state) {
        return status == ClearingStateEnum.PROCESSING ? state.getProcessingDeadline() : null;
    }

    /**
     * 补偿状态提交后刷新动作及生命周期投影，使用扫描时冻结的真实分片时间。
     */
    private void updateProjection(ClearingCompensationCandidateDO candidate,
                                  ClearingStateEnum status,
                                  String failureCode,
                                  LocalDateTime now) {
        try {
            projectionService.updateResolvingLocator(toFacts(candidate), status, failureCode, now);
        } catch (ClearingProcessingException | IllegalStateException exception) {
            log.warn("清分补偿投影更新延后, event: CLEARING_COMPENSATION_PROJECTION_DEFERRED, transactionId: {}, status: {}, reason: {}",
                    candidate.getTransactionId(), status, exception.getMessage());
        }
    }

    /**
     * 使用财务状态号和下一重试序号构造确定性补偿 Outbox。
     */
    private ClearingTransactionEventOutboxDO retryOutbox(ClearingCompensationCandidateDO candidate,
                                                          ClearingTransactionFinanceStateDO state,
                                                          int retryCount,
                                                          LocalDateTime deliverAt,
                                                          LocalDateTime now) {
        int revision = value(state.getClearingRevision());
        String eventNo = deterministicEventNo(
                state.getFinanceStateId(), revision, retryCount, FAILURE_CODE, deliverAt);
        ClearingRetryDueMessage message = new ClearingRetryDueMessage();
        message.setMessageId(eventNo);
        message.setCreatedAt(now);
        message.setRetryCount(0);
        message.setTransactionId(candidate.getTransactionId());
        message.setOperationId(candidate.getOperationId());
        message.setMerchantId(candidate.getMerchantId());
        message.setMerchantOrderNo(candidate.getMerchantOrderNo());
        message.setTransactionType(candidate.getTransactionType());
        message.setTransactionStatus(candidate.getTransactionStatus());
        message.setEventType(MqTag.TRANSACTION_CLEARING_RETRY_DUE);
        message.setTransactionDateTime(candidate.getTransactionDateTime());
        message.setSourceEventNo("COMPENSATION:" + state.getFinanceStateId());
        message.setExpectedClearingRevision(revision);
        message.setClearingRetryCount(retryCount);
        message.setRetryReasonCode(FAILURE_CODE);
        message.setDeliverAt(ClearingTimeSupport.toInstant(deliverAt));

        ClearingTransactionEventOutboxDO outbox = new ClearingTransactionEventOutboxDO();
        outbox.setEventNo(eventNo);
        outbox.setAggregateType("TRANSACTION_CLEARING_RETRY");
        outbox.setAggregateNo(state.getFinanceStateId() + ":" + retryCount);
        outbox.setTransactionId(candidate.getTransactionId());
        outbox.setOperationId(candidate.getOperationId());
        outbox.setMerchantId(candidate.getMerchantId());
        outbox.setMerchantOrderNo(candidate.getMerchantOrderNo());
        outbox.setTransactionType(candidate.getTransactionType());
        outbox.setEventType(MqTag.TRANSACTION_CLEARING_RETRY_DUE);
        outbox.setEventStatus("INIT");
        outbox.setTopic(MqTopic.PAYMENT_CLEARING_DELAY);
        outbox.setTag(MqTag.TRANSACTION_CLEARING_RETRY_DUE);
        outbox.setMessageKey(eventNo);
        outbox.setDeliveryMode("SCHEDULED");
        // 共享交易 Outbox 的 deliver_at 按 UTC 墙钟值持久化，Relay 才能还原同一绝对投递时刻。
        outbox.setDeliverAt(ClearingTimeSupport.toUtcLocalDateTime(deliverAt));
        outbox.setPayloadJson(JsonUtils.toJsonString(message));
        outbox.setRetryCount(0);
        outbox.setMaxRetryCount(OUTBOX_MAX_RETRY_COUNT);
        outbox.setNextRetryTime(now);
        outbox.setEventTime(now);
        outbox.setTransactionDateTime(candidate.getTransactionDateTime());
        outbox.setTransactionUtcTime(candidate.getTransactionUtcTime());
        outbox.setTransactionTimeZone(candidate.getTransactionTimeZone());
        outbox.setVersion(0);
        outbox.setDeleted(0);
        outbox.setCreateTime(now);
        outbox.setUpdateTime(now);
        return outbox;
    }

    /**
     * 由资金状态、修订号、重试轮次、失败码和投递时间派生补偿事件号。
     * <p>
     * 相同补偿决策必须生成相同 Outbox 唯一键，防止扫描任务重复创建延时消息。
     */
    private String deterministicEventNo(String financeStateId,
                                        int revision,
                                        int retryCount,
                                        String failureCode,
                                        LocalDateTime deliverAt) {
        String material = financeStateId + "|" + revision + "|" + retryCount
                + "|" + failureCode + "|" + deliverAt;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return "CC" + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    /**
     * 校验补偿扫描快照与主库财务状态仍指向同一动作、商户和分片，防止跨分片误恢复。
     *
     * @param candidate 补偿扫描候选
     * @param state 主库当前财务状态
     * @return 动作身份一致时返回 true，版本有效性单独校验
     */
    private boolean validIdentity(ClearingCompensationCandidateDO candidate,
                                  ClearingTransactionFinanceStateDO state) {
        return state != null
                && StringUtils.hasText(state.getFinanceStateId())
                && Objects.equals(candidate.getTransactionId(), state.getTransactionId())
                && Objects.equals(candidate.getOperationId(), state.getOperationId())
                && Objects.equals(candidate.getMerchantId(), state.getMerchantId())
                && Objects.equals(candidate.getTransactionDateTime(), state.getTransactionDateTime());
    }

    /**
     * 将数据库清分状态转换为受控枚举，未知状态必须阻断补偿而非猜测迁移。
     *
     * @param value 数据库状态值
     * @return 支持的清分状态枚举
     */
    private ClearingStateEnum parseStatus(String value) {
        try {
            return ClearingStateEnum.valueOf(Objects.requireNonNullElse(value, ""));
        } catch (IllegalArgumentException exception) {
            throw new ClearingRecoveryConflictException(
                    ClearingRecoveryConflictException.Reason.INVALID_CLEARING_STATE,
                    "unsupported clearing state during compensation");
        }
    }

    /**
     * 将补偿候选携带的权威动作字段恢复为投影更新所需的数据对象。
     */
    private ClearingTransactionOperationDO toOperation(ClearingCompensationCandidateDO row) {
        ClearingTransactionOperationDO operation = new ClearingTransactionOperationDO();
        operation.setTransactionId(row.getTransactionId());
        operation.setOperationId(row.getOperationId());
        operation.setSourceTransactionId(row.getSourceTransactionId());
        operation.setMerchantId(row.getMerchantId());
        operation.setMerchantOrderNo(row.getMerchantOrderNo());
        operation.setTransactionType(row.getTransactionType());
        operation.setTransactionStatus(row.getTransactionStatus());
        operation.setLabelCurrency(row.getLabelCurrency());
        operation.setLabelAmount(row.getLabelAmount());
        operation.setApprovedCurrency(row.getApprovedCurrency());
        operation.setApprovedAmount(row.getApprovedAmount());
        operation.setTransactionCurrency(row.getTransactionCurrency());
        operation.setTransactionAmount(row.getTransactionAmount());
        operation.setCurrencyExponent(row.getCurrencyExponent());
        operation.setTransactionDateTime(row.getTransactionDateTime());
        operation.setTransactionUtcTime(row.getTransactionUtcTime());
        operation.setTransactionTimeZone(row.getTransactionTimeZone());
        operation.setVersion(row.getOperationVersion());
        return operation;
    }

    /**
     * 将补偿候选转换为异常记录与投影服务使用的不可变事实。
     */
    private ClearingOperationFacts toFacts(ClearingCompensationCandidateDO row) {
        return new ClearingOperationFacts(
                row.getTransactionId(), row.getOperationId(), row.getSourceTransactionId(), row.getMerchantId(),
                row.getMerchantOrderNo(), row.getTransactionType(), row.getTransactionStatus(),
                row.getLabelCurrency(), row.getLabelAmount(), row.getApprovedCurrency(), row.getApprovedAmount(),
                row.getTransactionCurrency(), row.getTransactionAmount(), row.getCurrencyExponent(),
                row.getTransactionDateTime(), row.getTransactionUtcTime(), row.getTransactionTimeZone(),
                row.getOperationVersion());
    }

    /**
     * 返回有效的非负财务状态版本，避免补偿绕过乐观锁。
     */
    private int requiredVersion(ClearingTransactionFinanceStateDO state) {
        if (state.getVersion() == null || state.getVersion() < 0) {
            throw new ClearingRecoveryConflictException(
                    ClearingRecoveryConflictException.Reason.INVALID_FINANCE_VERSION,
                    "clearing finance state version is invalid");
        }
        return state.getVersion();
    }

    /**
     * 将尚未初始化的清分修订或重试计数转换为零。
     */
    private int value(Integer value) {
        return value == null ? 0 : value;
    }

    /**
     * 校验补偿候选具备交易、动作、商户、分片时间和原因等最小恢复身份。
     *
     * @param candidate 补偿扫描候选
     * @param now 本轮补偿统一时间
     */
    private void requireCandidate(ClearingCompensationCandidateDO candidate, LocalDateTime now) {
        if (candidate == null || now == null || !StringUtils.hasText(candidate.getTransactionId())
                || !StringUtils.hasText(candidate.getOperationId()) || !StringUtils.hasText(candidate.getMerchantId())
                || candidate.getTransactionDateTime() == null || !StringUtils.hasText(candidate.getReason())) {
            throw new IllegalArgumentException("clearing compensation candidate identity and time are required");
        }
    }

    /** 独立于已回滚的恢复事务，按原动作身份留档，不修改原清分状态。 */
    @Override
    @DS(DataSourceName.TRANSACTION)
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void recordConflict(ClearingCompensationCandidateDO candidate,
                               ClearingRecoveryConflictException.Reason reason, LocalDateTime now) {
        anomalyService.recordRecoveryConflict(toFacts(candidate), reason.name(), now);
    }
}
