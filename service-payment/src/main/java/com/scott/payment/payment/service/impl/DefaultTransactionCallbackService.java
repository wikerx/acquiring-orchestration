package com.scott.payment.payment.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.channel.payment.dto.request.ChannelRequestReference;
import com.scott.payment.channel.payment.dto.callback.ChannelCallbackResult;
import com.scott.payment.channel.payment.enums.ChannelCallbackKind;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.id.GlobalIdValidator;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.trace.TraceContext;
import com.scott.payment.component.core.util.SensitiveDataMaskUtils;
import com.scott.payment.component.core.util.identity.PaymentOrderNoGenerator;
import com.scott.payment.component.db.constant.DataSourceName;
import com.scott.payment.component.db.sharding.TransactionShardingKeyParser;
import com.scott.payment.component.mq.constant.MqTopic;
import com.scott.payment.component.redis.support.RedisKeyDigest;
import com.scott.payment.payment.api.internal.dto.TransactionChannelCallbackCommandDTO;
import com.scott.payment.payment.api.internal.dto.TransactionChannelCallbackResultDTO;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.entity.TransactionChannelCallbackDO;
import com.scott.payment.payment.entity.TransactionChannelCallbackLogDO;
import com.scott.payment.payment.entity.TransactionEventOutboxDO;
import com.scott.payment.payment.entity.TransactionOperationDO;
import com.scott.payment.payment.entity.TransactionOrderDO;
import com.scott.payment.payment.mapper.TransactionChannelCallbackLogMapper;
import com.scott.payment.payment.mapper.TransactionChannelCallbackMapper;
import com.scott.payment.payment.mq.TransactionMqConstants;
import com.scott.payment.payment.mq.message.TransactionEventMessage;
import com.scott.payment.payment.service.TransactionCallbackService;
import com.scott.payment.payment.service.ChannelTransactionStatusResolver;
import com.scott.payment.payment.service.TransactionEventOutboxService;
import com.scott.payment.payment.service.TransactionRecordService;
import com.scott.payment.payment.service.dto.ChannelTransactionStatusResolution;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 交易渠道回调服务默认实现，位于 service-payment 服务实现层，只接收已认证标准事件，完成业务幂等落库、状态机 CAS 和事务 Outbox 编排。
 */
@Service
@Slf4j
public class DefaultTransactionCallbackService implements TransactionCallbackService {

    /**
     * 渠道回调原始日志逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_CALLBACK_LOG_TABLE = "transaction_channel_callback_log";

    /**
     * 渠道回调业务逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_CALLBACK_TABLE = "transaction_channel_callback";

    /**
     * 渠道回调日志编号前缀。
     */
    private static final String CALLBACK_LOG_PREFIX = "CCL";

    /**
     * 渠道回调业务编号前缀。
     */
    private static final String CALLBACK_PREFIX = "CCB";

    /**
     * 默认回调类型。
     */
    private static final String DEFAULT_CALLBACK_TYPE = "CHANNEL_CALLBACK";

    /**
     * 3DS callback only confirms payer-authentication progress and never proves payment finality.
     */
    private static final String THREE_DS_CALLBACK_TYPE = "THREE_DS_AUTHENTICATION_CALLBACK";

    /**
     * 通用 3DS 渠道事件类型，用于兼容已进入回调链的旧内部分类值。
     */
    private static final String THREE_DS_EVENT_TYPE = "THREE_DS_CALLBACK";

    /**
     * 回调接收状态。
     */
    private static final String CALLBACK_STATUS_RECEIVED = "RECEIVED";

    /**
     * 回调记录失败状态。
     */
    private static final String CALLBACK_STATUS_FAILED = "FAILED";

    /**
     * 回调已完成业务处理状态。
     */
    private static final String CALLBACK_STATUS_PROCESSED = "PROCESSED";

    /**
     * 回调已接收但暂不推进状态。
     */
    private static final String CALLBACK_STATUS_IGNORED = "IGNORED";

    /**
     * 仅记录待处理结果。
     */
    private static final String PROCESS_RESULT_PENDING = "PENDING_STATE_MAPPING";

    /**
     * 回调已完成状态推进。
     */
    private static final String PROCESS_RESULT_STATUS_CHANGED = "STATUS_CHANGED";

    /**
     * 回调重复或终态保护忽略。
     */
    private static final String PROCESS_RESULT_TERMINAL_IGNORED = "TERMINAL_IGNORED";

    /** 相反的终态回调已登记待渠道查询，平台终态不变。 */
    private static final String PROCESS_RESULT_CHANNEL_MATCH_QUEUED = "CHANNEL_MATCH_QUEUED";

    /**
     * 回调来源安全校验失败处理结果。
     */
    private static final String PROCESS_RESULT_SECURITY_REJECTED = "SECURITY_REJECTED";

    /**
     * 未能解析平台交易号时的占位值，确保回调原文仍可按时间分表落库排查。
     */
    private static final String UNKNOWN_TRANSACTION_ID = "UNKNOWN";

    /**
     * 默认交易业务时区。
     */
    private static final String DEFAULT_TIME_ZONE = "Asia/Shanghai";

    /**
     * 交易事件聚合类型。
     */
    private static final String PAYMENT_TRANSACTION_AGGREGATE = "PAYMENT_TRANSACTION";

    /**
     * 本地事件初始状态。
     */
    private static final String EVENT_STATUS_INIT = "INIT";

    /**
     * 本地事件默认最大重试次数。
     */
    private static final int DEFAULT_EVENT_MAX_RETRY_COUNT = 200;

    /**
     * 初始版本号。
     */
    private static final int INITIAL_VERSION = 0;

    /**
     * 未删除标识。
     */
    private static final int NOT_DELETED = 0;

    /**
     * 新逻辑表路径允许完成处理的初始回调状态。
     */
    private static final List<String> CALLBACK_PROCESSABLE_STATUSES = List.of(
            CALLBACK_STATUS_RECEIVED, CALLBACK_STATUS_FAILED);

    private final TransactionChannelCallbackLogMapper callbackLogMapper;

    private final TransactionChannelCallbackMapper callbackMapper;

    private final TransactionRecordService transactionRecordService;

    private final TransactionEventOutboxService transactionEventOutboxService;

    private final TransactionShardingKeyParser transactionShardingKeyParser;

    /**
     * 渠道状态解析服务，用于让渠道回调和查询勾兑共享平台状态映射。
     */
    private final ChannelTransactionStatusResolver channelStatusResolver;

    /**
     * 创建交易渠道回调服务默认实现。
     *
     * @param callbackLogMapper 渠道回调原始日志 Mapper
     * @param callbackMapper 渠道回调业务 Mapper
     * @param transactionRecordService 交易事实记录服务
     * @param transactionEventOutboxService 交易本地事件服务
     * @param transactionShardingKeyParser 交易分表键解析器
     */
    @Autowired
    public DefaultTransactionCallbackService(TransactionChannelCallbackLogMapper callbackLogMapper,
                                             TransactionChannelCallbackMapper callbackMapper,
                                             TransactionRecordService transactionRecordService,
                                             TransactionEventOutboxService transactionEventOutboxService,
                                             TransactionShardingKeyParser transactionShardingKeyParser) {
        this(callbackLogMapper,
                callbackMapper,
                transactionRecordService,
                transactionEventOutboxService,
                transactionShardingKeyParser,
                new DefaultChannelTransactionStatusResolver());
    }

    /**
     * 创建交易渠道回调服务默认实现。
     *
     * @param callbackLogMapper 渠道回调原始日志 Mapper
     * @param callbackMapper 渠道回调业务 Mapper
     * @param transactionRecordService 交易事实记录服务
     * @param transactionEventOutboxService 交易本地事件服务
     * @param transactionShardingKeyParser 交易分表键解析器
     * @param channelStatusResolver 渠道状态解析服务
     */
    public DefaultTransactionCallbackService(TransactionChannelCallbackLogMapper callbackLogMapper,
                                             TransactionChannelCallbackMapper callbackMapper,
                                             TransactionRecordService transactionRecordService,
                                             TransactionEventOutboxService transactionEventOutboxService,
                                             TransactionShardingKeyParser transactionShardingKeyParser,
                                             ChannelTransactionStatusResolver channelStatusResolver) {
        this.callbackLogMapper = callbackLogMapper;
        this.callbackMapper = callbackMapper;
        this.transactionRecordService = transactionRecordService;
        this.transactionEventOutboxService = transactionEventOutboxService;
        this.transactionShardingKeyParser = transactionShardingKeyParser;
        this.channelStatusResolver = channelStatusResolver == null
                ? new DefaultChannelTransactionStatusResolver()
                : channelStatusResolver;
    }

    /**
     * 记录渠道回调原文和业务回调记录。
     *
     * @param commandDTO 渠道回调内部命令
     * @return 回调处理结果
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    @Transactional(rollbackFor = Exception.class)
    public TransactionChannelCallbackResultDTO recordChannelCallback(TransactionChannelCallbackCommandDTO commandDTO) {
        validate(commandDTO);
        long startNanos = System.nanoTime();
        CallbackBodyLogMetadata bodyLogMetadata = callbackBodyLogMetadata(commandDTO);
        log.info("渠道回调处理开始, event: PAYMENT_CHANNEL_CALLBACK_START, stage: CALLBACK, traceId: {}, channelCode: {}, callbackType: {}, requestUri: {}, sourceIpHash: {}, signatureValid: {}, ipAllowed: {}, bodyLength: {}, bodySha256: {}",
                TraceContext.getTraceId(),
                normalizeChannelCode(commandDTO.getChannelCode()),
                resolveCallbackType(commandDTO),
                commandDTO.getRequestUri(),
                StringUtils.hasText(commandDTO.getSourceIp())
                        ? RedisKeyDigest.sha256(commandDTO.getSourceIp().trim()) : null,
                commandDTO.getSignatureValid(),
                commandDTO.getIpAllowed(),
                bodyLogMetadata.length(),
                bodyLogMetadata.sha256());
        LocalDateTime now = LocalDateTime.now(ZoneId.of(DEFAULT_TIME_ZONE));
        LocalDateTime receivedTime = commandDTO.getReceivedTime() == null ? now : commandDTO.getReceivedTime();
        ChannelCallbackResult channelCallbackResult = verifiedChannelResult(commandDTO);
        CallbackContext context = resolveContext(commandDTO, channelCallbackResult);
        String callbackLogId = PaymentOrderNoGenerator.nextOrderNo(CALLBACK_LOG_PREFIX, context.transactionDateTime());
        String callbackId = PaymentOrderNoGenerator.nextOrderNo(CALLBACK_PREFIX, context.transactionDateTime());
        String callbackTable = tableForLog(TRANSACTION_CHANNEL_CALLBACK_TABLE, context.transactionDateTime());
        String callbackLogTable = tableForLog(TRANSACTION_CHANNEL_CALLBACK_LOG_TABLE, context.transactionDateTime());
        TransactionChannelCallbackLogDO callbackLogDO = buildCallbackLog(
                commandDTO, channelCallbackResult, context, callbackLogId, receivedTime, now);
        int callbackLogRows = callbackLogMapper.insertLogical(callbackLogDO);
        log.info("渠道回调审计已保存, event: PAYMENT_CHANNEL_CALLBACK_LOG_SAVED, stage: CALLBACK, traceId: {}, channelCode: {}, callbackLogId: {}, transactionId: {}, operationId: {}, channelOrderNo: {}, channelTransactionId: {}, signatureValid: {}, ipAllowed: {}, logicalTable: {}, physicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                normalizeChannelCode(commandDTO.getChannelCode()),
                callbackLogId,
                context.transactionId(),
                context.operationId(),
                context.channelOrderNo(),
                context.channelTransactionId(),
                commandDTO.getSignatureValid(),
                commandDTO.getIpAllowed(),
                TRANSACTION_CHANNEL_CALLBACK_LOG_TABLE,
                callbackLogTable,
                callbackLogRows);
        String idempotencyKey = buildIdempotencyKey(commandDTO, channelCallbackResult, context);
        TransactionChannelCallbackDO existed = findByIdempotency(
                callbackTable, commandDTO.getChannelCode(), idempotencyKey, context.transactionDateTime());
        if (existed != null) {
            return duplicateResult(callbackLogId, idempotencyKey, startNanos, existed);
        }
        TransactionChannelCallbackDO callbackDO = buildCallback(
                commandDTO, channelCallbackResult, context, callbackLogId, callbackId,
                idempotencyKey, receivedTime, now);
        int callbackRows;
        try {
            callbackRows = callbackMapper.insertLogical(callbackDO);
        } catch (DuplicateKeyException exception) {
            TransactionChannelCallbackDO concurrentlyCreated = findByIdempotency(
                    callbackTable, commandDTO.getChannelCode(), idempotencyKey, context.transactionDateTime());
            if (concurrentlyCreated == null) {
                throw exception;
            }
            return duplicateResult(callbackLogId, idempotencyKey, startNanos, concurrentlyCreated);
        }
        log.info("渠道回调幂等记录已保存, event: PAYMENT_CHANNEL_CALLBACK_IDEMPOTENCY_SAVED, stage: CALLBACK_IDEMPOTENCY, traceId: {}, channelCode: {}, callbackLogId: {}, callbackId: {}, transactionId: {}, operationId: {}, channelOrderNo: {}, channelTransactionId: {}, idempotencyKey: {}, duplicated: false, logicalTable: {}, physicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                normalizeChannelCode(commandDTO.getChannelCode()),
                callbackLogId,
                callbackId,
                context.transactionId(),
                context.operationId(),
                context.channelOrderNo(),
                context.channelTransactionId(),
                idempotencyKey,
                TRANSACTION_CHANNEL_CALLBACK_TABLE,
                callbackTable,
                callbackRows);
        CallbackProcessOutcome outcome = processCallbackIfPossible(callbackTable, commandDTO, channelCallbackResult, context, callbackId, now);
        TransactionChannelCallbackResultDTO resultDTO = new TransactionChannelCallbackResultDTO();
        resultDTO.setCallbackLogId(callbackLogId);
        resultDTO.setCallbackId(callbackId);
        resultDTO.setTransactionId(context.transactionId());
        resultDTO.setCallbackStatus(outcome.callbackStatus());
        resultDTO.setProcessResult(outcome.processResult());
        resultDTO.setFailReason(outcome.failReason());
        log.info("渠道回调处理完成, event: PAYMENT_CHANNEL_CALLBACK_END, stage: CALLBACK, traceId: {}, channelCode: {}, callbackLogId: {}, callbackId: {}, transactionId: {}, operationId: {}, channelOrderNo: {}, channelTransactionId: {}, callbackStatus: {}, processResult: {}, merchantNotifyEvent: {}, durationMs: {}",
                TraceContext.getTraceId(),
                normalizeChannelCode(commandDTO.getChannelCode()),
                callbackLogId,
                callbackId,
                context.transactionId(),
                context.operationId(),
                context.channelOrderNo(),
                context.channelTransactionId(),
                outcome.callbackStatus(),
                outcome.processResult(),
                PROCESS_RESULT_STATUS_CHANGED.equals(outcome.processResult()),
                elapsedMillis(startNanos));
        return resultDTO;
    }

    /**
     * 构造渠道回调原始审计日志。
     *
     * <p>请求头和请求体在写库前统一脱敏，保存签名与 IP 校验结论；完整密钥、令牌、PAN、
     * CVV 和未脱敏渠道认证值不得进入日志实体。</p>
     *
     * @return 待写入对应交易季度分表的回调日志
     */
    private TransactionChannelCallbackLogDO buildCallbackLog(TransactionChannelCallbackCommandDTO commandDTO,
                                                            ChannelCallbackResult channelCallbackResult,
                                                            CallbackContext context,
                                                            String callbackLogId,
                                                            LocalDateTime receivedTime,
                                                            LocalDateTime now) {
        TransactionChannelCallbackLogDO logDO = new TransactionChannelCallbackLogDO();
        logDO.setCallbackLogId(callbackLogId);
        logDO.setTransactionId(context.transactionId());
        logDO.setOperationId(context.operationId());
        logDO.setChannelCode(normalizeChannelCode(commandDTO.getChannelCode()));
        logDO.setCallbackType(resolveCallbackType(commandDTO, channelCallbackResult));
        logDO.setChannelOrderNo(context.channelOrderNo());
        logDO.setChannelTransactionId(context.channelTransactionId());
        logDO.setRequestUri(commandDTO.getRequestUri());
        logDO.setHttpMethod(commandDTO.getHttpMethod());
        logDO.setSourceIp(commandDTO.getSourceIp());
        logDO.setRequestHeaderJsonMasked(maskedJson(commandDTO.getRequestHeaders()));
        boolean signatureValid = Boolean.TRUE.equals(commandDTO.getSignatureValid());
        boolean ipAllowed = Boolean.TRUE.equals(commandDTO.getIpAllowed());
        boolean verifiedScottCallback = "SCOTT_CHANNEL_A".equals(logDO.getChannelCode()) && signatureValid && ipAllowed;
        logDO.setRequestBodyJsonMasked(callbackAuditBody(commandDTO, verifiedScottCallback));
        logDO.setSignatureValid(signatureValid ? 1 : 0);
        logDO.setIpAllowed(ipAllowed ? 1 : 0);
        if (verifiedScottCallback && Integer.valueOf(200).equals(commandDTO.getGatewayAckHttpStatus())
                && "SUCCESS".equals(commandDTO.getGatewayAckBody())) {
            logDO.setPlatformResponseCode(commandDTO.getGatewayAckHttpStatus().toString());
            logDO.setPlatformResponseBody(commandDTO.getGatewayAckBody());
        } else {
            logDO.setPlatformResponseCode("ACCEPTED");
            logDO.setPlatformResponseBody("{\"result\":\"ACCEPTED\"}");
        }
        logDO.setCallbackReceivedTime(receivedTime);
        fillTransactionTime(logDO, context.transactionDateTime());
        logDO.setCreateTime(now);
        return logDO;
    }

    /** 按固定字段保存已验签业务摘要，排除任意扩展、描述、凭据及原文。 */
    private String callbackAuditBody(TransactionChannelCallbackCommandDTO command, boolean verifiedScottCallback) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("length", command.getRequestBodyLength());
        body.put("sha256", command.getRequestBodySha256());
        if (verifiedScottCallback) {
            Map<String, Object> fields = new java.util.LinkedHashMap<>();
            fields.put("callbackKind", command.getCallbackKind());
            fields.put("channelTradeStatus", command.getChannelTradeStatus());
            fields.put("amount", command.getAmount());
            fields.put("currency", command.getCurrency());
            String responseCode = command.getChannelResponseCode();
            if (responseCode != null && responseCode.matches("[a-zA-Z0-9_-]{1,12}")) {
                fields.put("channelResponseCode", responseCode);
            }
            body.put("verifiedFields", fields);
        }
        return JsonUtils.toJsonString(body);
    }

    /**
     * 构造待持久化的渠道回调幂等事实，不推进交易状态。
     *
     * <p>回调正文只保存渠道适配层提供的脱敏版本；幂等键、回调号和分片时间由调用方在写库前固定。</p>
     *
     * @param commandDTO 已通过入口安全校验的回调命令
     * @param channelCallbackResult 已完成渠道验签和协议解析的回调结果，不包含可直接记录的敏感原文
     * @param context 原交易身份、动作事实和分片时间上下文
     * @param callbackLogId 关联入口回调日志号
     * @param callbackId 平台回调事实唯一标识
     * @param idempotencyKey 不含原始回调正文的稳定幂等键
     * @param receivedTime 网关收到回调的时间
     * @param now 当前持久化时间
     * @return INIT 状态的渠道回调事实
     */
    private TransactionChannelCallbackDO buildCallback(TransactionChannelCallbackCommandDTO commandDTO,
                                                       ChannelCallbackResult channelCallbackResult,
                                                       CallbackContext context,
                                                       String callbackLogId,
                                                       String callbackId,
                                                       String idempotencyKey,
                                                       LocalDateTime receivedTime,
                                                       LocalDateTime now) {
        TransactionChannelCallbackDO callbackDO = new TransactionChannelCallbackDO();
        callbackDO.setCallbackId(callbackId);
        callbackDO.setCallbackLogId(callbackLogId);
        callbackDO.setTransactionId(context.transactionId());
        callbackDO.setOperationId(context.operationId());
        callbackDO.setChannelCode(normalizeChannelCode(commandDTO.getChannelCode()));
        callbackDO.setChannelOrderNo(context.channelOrderNo());
        callbackDO.setChannelTransactionId(context.channelTransactionId());
        callbackDO.setCallbackType(resolveCallbackType(commandDTO, channelCallbackResult));
        callbackDO.setChannelEventType(resolveChannelEventType(commandDTO, channelCallbackResult));
        callbackDO.setCallbackStatus(context.transactionIdResolved() ? CALLBACK_STATUS_RECEIVED : CALLBACK_STATUS_FAILED);
        callbackDO.setIdempotencyKey(idempotencyKey);
        callbackDO.setSignatureValid(Boolean.TRUE.equals(commandDTO.getSignatureValid()) ? 1 : 0);
        callbackDO.setIpAllowed(Boolean.TRUE.equals(commandDTO.getIpAllowed()) ? 1 : 0);
        callbackDO.setProcessResult(context.transactionIdResolved() ? PROCESS_RESULT_PENDING : null);
        callbackDO.setFailReason(context.transactionIdResolved() ? null : "transaction_id can not be resolved from callback");
        callbackDO.setCallbackReceivedTime(receivedTime);
        callbackDO.setProcessedTime(context.transactionIdResolved() ? null : now);
        fillTransactionTime(callbackDO, context.transactionDateTime());
        callbackDO.setVersion(INITIAL_VERSION);
        callbackDO.setDeleted(NOT_DELETED);
        callbackDO.setCreateTime(now);
        callbackDO.setUpdateTime(now);
        return callbackDO;
    }

    /**
     * 在回调事实已落库后推进交易状态，并把安全拒绝、待确认和终态处理结果回写到同一回调记录。
     * <p>
     * 只有安全校验通过且状态机 CAS 确认发生终态变化时才写出站事件；重复回调、3DS 中间态和未知状态
     * 均保留审计事实，但不得覆盖交易终态或触发重复商户通知。
     */
    private CallbackProcessOutcome processCallbackIfPossible(String callbackTable,
                                                             TransactionChannelCallbackCommandDTO commandDTO,
                                                             ChannelCallbackResult channelCallbackResult,
                                                             CallbackContext context,
                                                             String callbackId,
                                                             LocalDateTime now) {
        String securityFailReason = callbackSecurityFailReason(commandDTO);
        boolean scottCallback = "SCOTT_CHANNEL_A".equals(normalizeChannelCode(commandDTO.getChannelCode()));
        if (securityFailReason == null && context.operationDO() != null
                && CheckoutWalletSimulationService.isSimulationOrder(
                    context.operationDO().getChannelCode(), context.operationDO().getChannelOrderNo())) {
            securityFailReason = "wallet simulation requires its dedicated callback handler";
        }
        if (securityFailReason == null && scottCallback && context.operationDO() != null
                && !"SCOTT_CHANNEL_A".equals(normalizeChannelCode(context.operationDO().getChannelCode()))) {
            securityFailReason = "callback channel does not match the transaction channel";
        }
        if (securityFailReason != null) {
            log.warn("渠道回调安全校验拒绝, event: PAYMENT_CHANNEL_CALLBACK_SECURITY_REJECTED, stage: CALLBACK_SECURITY, traceId: {}, channelCode: {}, callbackId: {}, transactionId: {}, operationId: {}, channelOrderNo: {}, channelTransactionId: {}, signatureValid: {}, ipAllowed: {}, failReason: {}",
                    TraceContext.getTraceId(),
                    normalizeChannelCode(commandDTO.getChannelCode()),
                    callbackId,
                    context.transactionId(),
                    context.operationId(),
                    context.channelOrderNo(),
                    context.channelTransactionId(),
                    commandDTO.getSignatureValid(),
                    commandDTO.getIpAllowed(),
                    securityFailReason);
            return updateCallbackProcessResult(callbackTable,
                    context.transactionDateTime(),
                    callbackId,
                    CALLBACK_STATUS_FAILED,
                    null,
                    context.operationDO() == null ? null : context.operationDO().getTransactionStatus(),
                    null,
                    PROCESS_RESULT_SECURITY_REJECTED,
                    securityFailReason,
                    now);
        }
        if (!context.transactionIdResolved() || context.operationDO() == null || context.orderDO() == null) {
            log.warn("渠道回调无法定位交易, event: PAYMENT_CHANNEL_CALLBACK_UNRESOLVED, stage: CALLBACK_PROCESS, traceId: {}, channelCode: {}, transactionId: {}, channelOrderNo: {}, channelTransactionId: {}",
                    TraceContext.getTraceId(),
                    normalizeChannelCode(commandDTO.getChannelCode()),
                    context.transactionId(),
                    context.channelOrderNo(),
                    context.channelTransactionId());
            return updateCallbackProcessResult(callbackTable, context.transactionDateTime(), callbackId,
                    CALLBACK_STATUS_FAILED, null, null,
                    null, null, "transaction_id can not be resolved from callback", now);
        }
        ParsedCallbackStatus parsedStatus = parseCallbackStatus(commandDTO, channelCallbackResult, context.operationDO().getTransactionType());
        if (isThreeDsCallback(commandDTO, channelCallbackResult)) {
            log.info("渠道 3DS 回调已接收, event: PAYMENT_CHANNEL_CALLBACK_3DS_RECEIVED, stage: CALLBACK_PROCESS, traceId: {}, channelCode: {}, callbackId: {}, transactionId: {}, operationId: {}, rawChannelStatus: {}, channelTradeStatus: {}",
                    TraceContext.getTraceId(),
                    normalizeChannelCode(commandDTO.getChannelCode()),
                    callbackId,
                    context.operationDO().getTransactionId(),
                    context.operationDO().getOperationId(),
                    channelCallbackResult == null ? null : channelCallbackResult.getRawChannelStatus(),
                    channelCallbackResult == null ? null : channelCallbackResult.getChannelTradeStatus());
            return updateCallbackProcessResult(callbackTable, context.transactionDateTime(), callbackId,
                    CALLBACK_STATUS_RECEIVED,
                    parsedStatus.targetStatus(),
                    context.operationDO().getTransactionStatus(),
                    parsedStatus.targetStatus(),
                    PROCESS_RESULT_PENDING,
                    "3ds authentication callback waits payer authentication or payment result confirmation",
                    now);
        }
        if (parsedStatus.targetStatus() == null) {
            log.warn("渠道回调状态无法映射, event: PAYMENT_CHANNEL_CALLBACK_STATUS_UNMAPPED, stage: CALLBACK_PROCESS, traceId: {}, channelCode: {}, callbackId: {}, transactionId: {}, operationId: {}, rawChannelStatus: {}, channelTradeStatus: {}",
                    TraceContext.getTraceId(),
                    normalizeChannelCode(commandDTO.getChannelCode()),
                    callbackId,
                    context.operationDO().getTransactionId(),
                    context.operationDO().getOperationId(),
                    channelCallbackResult == null ? null : channelCallbackResult.getRawChannelStatus(),
                    channelCallbackResult == null ? null : channelCallbackResult.getChannelTradeStatus());
            return updateCallbackProcessResult(callbackTable, context.transactionDateTime(), callbackId,
                    CALLBACK_STATUS_RECEIVED, null,
                    context.operationDO().getTransactionStatus(), null, PROCESS_RESULT_PENDING,
                    "callback status can not be mapped yet", now);
        }
        if (!isTerminalStatus(parsedStatus.targetStatus())) {
            log.info("渠道回调保持交易非终态, event: PAYMENT_CHANNEL_CALLBACK_NON_TERMINAL, stage: CALLBACK_PROCESS, traceId: {}, channelCode: {}, callbackId: {}, transactionId: {}, operationId: {}, currentStatus: {}, parsedStatus: {}, channelStatus: {}",
                    TraceContext.getTraceId(),
                    normalizeChannelCode(commandDTO.getChannelCode()),
                    callbackId,
                    context.operationDO().getTransactionId(),
                    context.operationDO().getOperationId(),
                    context.operationDO().getTransactionStatus(),
                    parsedStatus.targetStatus(),
                    parsedStatus.channelStatus());
            return updateCallbackProcessResult(callbackTable, context.transactionDateTime(), callbackId,
                    CALLBACK_STATUS_RECEIVED,
                    parsedStatus.targetStatus(),
                    context.operationDO().getTransactionStatus(),
                    parsedStatus.targetStatus(),
                    PROCESS_RESULT_PENDING,
                    "callback status is non-terminal and waits channel query match",
                    now);
        }
        if ("MPGS".equals(normalizeChannelCode(commandDTO.getChannelCode()))
                && !matchesMpgsAction(commandDTO, context.operationDO(), context.orderDO())) {
            return updateCallbackProcessResult(callbackTable, context.transactionDateTime(), callbackId,
                    CALLBACK_STATUS_RECEIVED, parsedStatus.targetStatus(), context.operationDO().getTransactionStatus(),
                    null, PROCESS_RESULT_PENDING, "MPGS financial context requires channel query", now);
        }
        applyCallbackReferences(context.operationDO(), channelCallbackResult);
        boolean changed = transactionRecordService.completeByChannelCallback(
                context.operationDO(),
                context.orderDO(),
                callbackId,
                parsedStatus.targetStatus(),
                parsedStatus.failReasonCode(),
                parsedStatus.failReasonMessage(),
                parsedStatus.channelStatus(),
                parsedStatus.channelResponseCode(),
                parsedStatus.channelResponseMessage());
        log.info("渠道回调状态更新完成, event: PAYMENT_CHANNEL_CALLBACK_PROCESS_UPDATE, stage: CALLBACK_PROCESS, traceId: {}, channelCode: {}, callbackId: {}, transactionId: {}, operationId: {}, previousStatus: {}, targetStatus: {}, changed: {}, channelStatus: {}, channelResponseCode: {}",
                TraceContext.getTraceId(),
                normalizeChannelCode(commandDTO.getChannelCode()),
                callbackId,
                context.operationDO().getTransactionId(),
                context.operationDO().getOperationId(),
                context.operationDO().getTransactionStatus(),
                parsedStatus.targetStatus(),
                changed,
                parsedStatus.channelStatus(),
                parsedStatus.channelResponseCode());
        if (changed) {
            saveCallbackProcessedEvent(context, parsedStatus, callbackId, now);
        } else if (scottCallback && !parsedStatus.targetStatus().equals(context.operationDO().getTransactionStatus())
                && transactionRecordService.enqueueTerminalCallbackMatch(
                context.operationDO(), context.orderDO(), parsedStatus.targetStatus(), now)) {
            return updateCallbackProcessResult(callbackTable, context.transactionDateTime(), callbackId,
                    CALLBACK_STATUS_PROCESSED, parsedStatus.targetStatus(),
                    context.operationDO().getTransactionStatus(), parsedStatus.targetStatus(),
                    PROCESS_RESULT_CHANNEL_MATCH_QUEUED, "conflicting terminal result awaits channel query match", now);
        }
        return updateCallbackProcessResult(callbackTable,
                context.transactionDateTime(),
                callbackId,
                changed ? CALLBACK_STATUS_PROCESSED : CALLBACK_STATUS_IGNORED,
                parsedStatus.targetStatus(),
                context.operationDO().getTransactionStatus(),
                parsedStatus.targetStatus(),
                changed ? PROCESS_RESULT_STATUS_CHANGED : PROCESS_RESULT_TERMINAL_IGNORED,
                changed ? null : "operation is already terminal or state has changed",
                now);
    }

    /**
     * 判断 OpenAPI 入口安全校验结果是否允许继续推进交易状态。
     * <p>
     * 渠道回调即使已经落原文日志，只要签名或 IP 白名单未通过，就只能保留排障记录，不能更新交易终态或触发商户通知。
     *
     * @param commandDTO OpenAPI 转发的回调命令
     * @return 拒绝原因；为空表示允许继续业务处理
     */
    private String callbackSecurityFailReason(TransactionChannelCallbackCommandDTO commandDTO) {
        if (!Boolean.TRUE.equals(commandDTO.getSignatureValid())) {
            return "channel callback signature is not valid";
        }
        if (!Boolean.TRUE.equals(commandDTO.getIpAllowed())) {
            return "channel callback source ip is not allowed";
        }
        return null;
    }

    /**
     * 判断回调解析出的平台状态是否为终态。
     * <p>
     * AUTHORIZED 这类非终态回调只记录待处理，不触发交易完成和商户终态通知。
     *
     * @param transactionStatus 平台交易状态
     * @return true 表示成功或失败终态
     */
    private boolean isTerminalStatus(String transactionStatus) {
        return PaymentTransactionStatusEnum.SUCCESS.getCode().equals(transactionStatus)
                || PaymentTransactionStatusEnum.FAILED.getCode().equals(transactionStatus);
    }

    /**
     * 为成功推进的渠道回调写入交易 FIFO Outbox 事件。
     * <p>
     * 事件号复用 callbackId 保证持久化幂等，消息组使用 operationId 保证同一交易动作严格有序；
     * 该写入必须与交易状态变更处于同一事务，禁止出现状态已提交但通知事件丢失的窗口。
     */
    private void saveCallbackProcessedEvent(CallbackContext context,
                                            ParsedCallbackStatus parsedStatus,
                                            String callbackId,
                                            LocalDateTime now) {
        TransactionOperationDO operationDO = context.operationDO();
        if (operationDO == null || operationDO.getTransactionDateTime() == null) {
            return;
        }
        TransactionEventMessage message = new TransactionEventMessage();
        message.setMessageId(callbackId);
        message.setCreatedAt(now);
        message.setTransactionId(operationDO.getTransactionId());
        message.setOperationId(operationDO.getOperationId());
        message.setMerchantId(operationDO.getMerchantId());
        message.setMerchantOrderNo(operationDO.getMerchantOrderNo());
        message.setTransactionType(operationDO.getTransactionType());
        message.setTransactionStatus(parsedStatus.targetStatus());
        message.setEventType(TransactionMqConstants.TRANSACTION_CALLBACK_PROCESSED_TAG);
        message.setTransactionDateTime(operationDO.getTransactionDateTime());

        TransactionEventOutboxDO eventDO = new TransactionEventOutboxDO();
        eventDO.setEventNo(callbackId);
        eventDO.setAggregateType(PAYMENT_TRANSACTION_AGGREGATE);
        eventDO.setAggregateNo(operationDO.getOperationId());
        eventDO.setTransactionId(operationDO.getTransactionId());
        eventDO.setOperationId(operationDO.getOperationId());
        eventDO.setMerchantId(operationDO.getMerchantId());
        eventDO.setMerchantOrderNo(operationDO.getMerchantOrderNo());
        eventDO.setTransactionType(operationDO.getTransactionType());
        eventDO.setEventType(TransactionMqConstants.TRANSACTION_CALLBACK_PROCESSED_TAG);
        eventDO.setEventStatus(EVENT_STATUS_INIT);
        eventDO.setTopic(MqTopic.PAYMENT_TRANSACTION_FIFO);
        eventDO.setTag(TransactionMqConstants.TRANSACTION_CALLBACK_PROCESSED_TAG);
        eventDO.setMessageKey(callbackId);
        eventDO.setMessageGroup(operationDO.getOperationId());
        eventDO.setPayloadJson(JsonUtils.toJsonString(message));
        eventDO.setEventTime(now);
        eventDO.setTransactionDateTime(operationDO.getTransactionDateTime());
        eventDO.setTransactionUtcTime(toUtcTime(operationDO.getTransactionDateTime()));
        eventDO.setTransactionTimeZone(DEFAULT_TIME_ZONE);
        eventDO.setRetryCount(0);
        eventDO.setMaxRetryCount(DEFAULT_EVENT_MAX_RETRY_COUNT);
        eventDO.setNextRetryTime(now);
        eventDO.setVersion(INITIAL_VERSION);
        eventDO.setDeleted(NOT_DELETED);
        eventDO.setCreateTime(now);
        eventDO.setUpdateTime(now);
        transactionEventOutboxService.save(eventDO);
        log.info("渠道回调 Outbox 已保存, event: PAYMENT_CALLBACK_OUTBOX_SAVED, stage: MQ, traceId: {}, callbackId: {}, transactionId: {}, operationId: {}, merchantId: {}, merchantOrderNo: {}, transactionType: {}, eventType: {}, topic: {}, tag: {}, retryCount: {}",
                TraceContext.getTraceId(),
                callbackId,
                operationDO.getTransactionId(),
                operationDO.getOperationId(),
                operationDO.getMerchantId(),
                operationDO.getMerchantOrderNo(),
                operationDO.getTransactionType(),
                eventDO.getEventType(),
                eventDO.getTopic(),
                eventDO.getTag(),
                eventDO.getRetryCount());
    }

    /**
     * 通过逻辑分表 Mapper 对回调处理状态执行版本和可处理状态双重 CAS。
     * <p>
     * 受影响行数不是 1 表示并发消费者已处理或记录身份异常，必须抛错回滚当前事务，不能把并发冲突伪装成成功。
     */
    private CallbackProcessOutcome updateCallbackProcessResult(String callbackTable,
                                                               LocalDateTime transactionDateTime,
                                                               String callbackId,
                                                               String callbackStatus,
                                                               String parsedTransactionStatus,
                                                               String previousTransactionStatus,
                                                               String targetTransactionStatus,
                                                               String processResult,
                                                               String failReason,
                                                               LocalDateTime processedTime) {
        int affectedRows = callbackMapper.updateProcessResultLogical(
                callbackId,
                transactionDateTime,
                INITIAL_VERSION,
                CALLBACK_PROCESSABLE_STATUSES,
                callbackStatus,
                parsedTransactionStatus,
                previousTransactionStatus,
                targetTransactionStatus,
                processResult,
                failReason,
                processedTime);
        log.info("渠道回调处理状态已更新, event: PAYMENT_CALLBACK_DB_UPDATE, stage: CALLBACK_PROCESS, traceId: {}, callbackId: {}, callbackStatus: {}, previousStatus: {}, targetStatus: {}, processResult: {}, logicalTable: {}, physicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                callbackId,
                callbackStatus,
                previousTransactionStatus,
                targetTransactionStatus,
                processResult,
                TRANSACTION_CHANNEL_CALLBACK_TABLE,
                callbackTable,
                affectedRows);
        if (affectedRows != 1) {
            log.warn("渠道回调状态更新发生 CAS 冲突, event: PAYMENT_CALLBACK_CAS_CONFLICT, stage: CALLBACK_PROCESS, traceId: {}, callbackId: {}, transactionDateTime: {}, expectedVersion: {}, expectedStatuses: {}, affectedRows: {}",
                    TraceContext.getTraceId(),
                    callbackId,
                    transactionDateTime,
                    INITIAL_VERSION,
                    CALLBACK_PROCESSABLE_STATUSES,
                    affectedRows);
            throw new ServiceException(
                    ApiResultEnum.NETWORK_BUSY.getCode(), "callback process state has changed");
        }
        return new CallbackProcessOutcome(callbackStatus, processResult, failReason);
    }

    /**
     * 按渠道、幂等键和交易分片时间查询已存在的回调业务记录。
     */
    private TransactionChannelCallbackDO findByIdempotency(String callbackTable,
                                                           String channelCode,
                                                           String idempotencyKey,
                                                           LocalDateTime transactionDateTime) {
        return callbackMapper.selectByIdempotency(
                normalizeChannelCode(channelCode), idempotencyKey, transactionDateTime);
    }

    /**
     * 构建幂等重复请求结果。
     */
    private TransactionChannelCallbackResultDTO duplicateResult(String callbackLogId,
                                                                String idempotencyKey,
                                                                long startNanos,
                                                                TransactionChannelCallbackDO existed) {
        log.info("渠道重复回调已幂等吸收, event: PAYMENT_CHANNEL_CALLBACK_DUPLICATE, stage: CALLBACK_IDEMPOTENCY, traceId: {}, channelCode: {}, callbackLogId: {}, callbackId: {}, transactionId: {}, operationId: {}, channelOrderNo: {}, channelTransactionId: {}, idempotencyKey: {}, callbackStatus: {}, duplicated: true, durationMs: {}",
                TraceContext.getTraceId(),
                existed.getChannelCode(),
                callbackLogId,
                existed.getCallbackId(),
                existed.getTransactionId(),
                existed.getOperationId(),
                existed.getChannelOrderNo(),
                existed.getChannelTransactionId(),
                idempotencyKey,
                existed.getCallbackStatus(),
                elapsedMillis(startNanos));
        TransactionChannelCallbackResultDTO resultDTO = new TransactionChannelCallbackResultDTO();
        resultDTO.setCallbackLogId(callbackLogId);
        resultDTO.setCallbackId(existed.getCallbackId());
        resultDTO.setTransactionId(existed.getTransactionId());
        resultDTO.setCallbackStatus(existed.getCallbackStatus());
        resultDTO.setProcessResult("DUPLICATE");
        resultDTO.setFailReason(existed.getFailReason());
        return resultDTO;
    }

    /**
     * 按渠道身份和平台交易号解析回调上下文。
     */
    private CallbackContext resolveContext(TransactionChannelCallbackCommandDTO commandDTO,
                                           ChannelCallbackResult channelCallbackResult) {
        CallbackPayload payload = parsePayload(commandDTO, channelCallbackResult);
        String channelOrderNo = firstText(commandDTO.getChannelOrderNo(), payload.channelOrderNo(), commandDTO.getTransactionId(), payload.transactionId());
        String channelTransactionId = firstText(commandDTO.getChannelTransactionId(), payload.channelTransactionId());
        String transactionId = firstText(commandDTO.getTransactionId(), payload.transactionId(), channelOrderNo);
        boolean globalTransactionId = GlobalIdValidator.isValid(transactionId);
        LocalDateTime transactionDateTime = globalTransactionId ? null : parseTransactionDateTime(transactionId);
        String operationId = null;
        TransactionOperationDO operationDO = null;
        TransactionOrderDO orderDO = null;
        boolean resolved = false;
        boolean scottReference = "SCOTT_CHANNEL_A".equals(normalizeChannelCode(commandDTO.getChannelCode()))
                && ChannelRequestReference.isPrepared(transactionId);
        if (transactionDateTime != null || globalTransactionId || scottReference
                || StringUtils.hasText(commandDTO.getPathTransactionId()) || GlobalIdValidator.isValid(channelOrderNo)) {
            try {
                operationDO = resolveCallbackOperation(
                        commandDTO, channelCallbackResult, transactionId, channelOrderNo, channelTransactionId);
                if (operationDO != null) {
                    resolved = true;
                    LocalDateTime orderTransactionDateTime = "SCOTT_CHANNEL_A".equals(
                            normalizeChannelCode(commandDTO.getChannelCode()))
                            ? transactionRecordService.resolveOrderDateTime(operationDO)
                            : parseOperationDateTime(operationDO.getOperationId());
                    if (orderTransactionDateTime == null) {
                        orderTransactionDateTime = operationDO.getTransactionDateTime();
                    }
                    orderDO = transactionRecordService.findOrder(orderTransactionDateTime, operationDO.getOperationId());
                    operationId = operationDO.getOperationId();
                    transactionId = operationDO.getTransactionId();
                    transactionDateTime = operationDO.getTransactionDateTime();
                    if (orderDO != null && !StringUtils.hasText(channelOrderNo)) {
                        channelOrderNo = orderDO.getRootTransactionId();
                    }
                }
            } catch (DefaultTransactionRecordService.CheckoutChannelTupleUnresolvedException unresolved) {
                transactionId = UNKNOWN_TRANSACTION_ID;
                resolved = false;
            } catch (ServiceException exception) {
                resolved = false;
            }
        }
        if (transactionDateTime == null) {
            transactionDateTime = LocalDateTime.now(ZoneId.of(DEFAULT_TIME_ZONE));
        }
        String resolvedOrAuditTransactionId = resolved || !GlobalIdValidator.isValid(transactionId)
                ? firstText(transactionId, commandDTO.getChannelOrderNo(), payload.channelOrderNo(), UNKNOWN_TRANSACTION_ID)
                : UNKNOWN_TRANSACTION_ID;
        return new CallbackContext(
                resolvedOrAuditTransactionId,
                operationId,
                firstText(channelOrderNo, transactionId),
                channelTransactionId,
                transactionDateTime,
                resolved,
                operationDO,
                orderDO
        );
    }

    /** 终态前核对已验签事件与本次动作，禁止使用订单总额替代部分请款或退款金额。 */
    private boolean matchesMpgsAction(TransactionChannelCallbackCommandDTO command,
                                      TransactionOperationDO action, TransactionOrderDO order) {
        Map<String, String> evidence = command.getExtension();
        if (evidence == null || !"TRANSACTION".equals(evidence.get("moneySource"))
                || !"MPGS".equalsIgnoreCase(action.getChannelCode())
                || !StringUtils.hasText(command.getChannelOrderNo())
                || !command.getChannelOrderNo().equals(action.getChannelOrderNo())
                || !StringUtils.hasText(command.getChannelTransactionId())
                || !command.getChannelTransactionId().equals(action.getChannelTransactionId())
                || !StringUtils.hasText(action.getOperationId()) || !action.getOperationId().equals(order.getOperationId())
                || action.getTransactionAmount() == null || command.getAmount() == null
                || action.getTransactionAmount().compareTo(command.getAmount()) != 0
                || !StringUtils.hasText(action.getTransactionCurrency())
                || !action.getTransactionCurrency().equalsIgnoreCase(command.getCurrency())) {
            return false;
        }
        String merchant = evidence.get("merchant");
        if (!StringUtils.hasText(merchant) || !StringUtils.hasText(action.getTransactionType())) {
            return false;
        }
        String expectedType = switch (action.getTransactionType()) {
            case "PRE_AUTHORIZATION" -> "AUTHORIZATION";
            case "PRE_AUTH_COMPLETION" -> "CAPTURE";
            case "INCREMENTAL_AUTHORIZATION" -> "UPDATE_AUTHORIZATION";
            default -> action.getTransactionType();
        };
        if (!expectedType.equalsIgnoreCase(evidence.get("transactionType")) || !matchesOriginalRequest(action)) {
            return false;
        }
        if (!StringUtils.hasText(action.getChannelRouteSnapshotJson())) {
            return merchant.equals(order.getChannelMerchantId());
        }
        try {
            return merchant.equals(OriginalTransactionRouteResolver.channelMerchant(
                    OriginalTransactionRouteResolver.snapshot(order, action)));
        } catch (ServiceException invalidSnapshot) {
            return false;
        }
    }

    /** 在主库核实已提交的资金请求，排除未发送的占位请求和后续查单请求。 */
    private boolean matchesOriginalRequest(TransactionOperationDO action) {
        var request = transactionRecordService.findOriginalChannelRequestForQueryPrimary(action);
        return request != null && Integer.valueOf(0).equals(request.getChannelMatchFlag())
                && StringUtils.hasText(request.getRequestStatus()) && !"INIT".equals(request.getRequestStatus())
                && "MPGS".equalsIgnoreCase(request.getChannelCode())
                && action.getChannelId() != null && action.getChannelId().equals(request.getChannelId())
                && action.getChannelMidConfigId() != null
                && action.getChannelMidConfigId().equals(request.getChannelMidConfigId())
                && action.getTransactionId().equals(request.getTransactionId())
                && action.getOperationId().equals(request.getOperationId())
                && action.getTransactionType().equals(request.getTransactionType())
                && action.getChannelOrderNo().equals(request.getChannelOrderNo())
                && action.getChannelTransactionId().equals(request.getChannelTransactionId())
                && action.getTransactionCurrency().equalsIgnoreCase(request.getRequestCurrency())
                && request.getRequestAmount() != null
                && action.getTransactionAmount().compareTo(request.getRequestAmount()) == 0;
    }

    /**
     * 按回调类型和渠道身份解析目标动作单。
     *
     * <p>MPGS 资金回调按渠道和双号唯一定位，其他渠道保留各自的交易号兼容逻辑。
     * 3DS 回调直接关联平台交易号，避免把认证回调误匹配为资金动作。</p>
     */
    private TransactionOperationDO resolveCallbackOperation(TransactionChannelCallbackCommandDTO commandDTO,
                                                            ChannelCallbackResult channelCallbackResult,
                                                            String transactionId,
                                                            String channelOrderNo,
                                                            String channelTransactionId) {
        if (isThreeDsCallback(commandDTO, channelCallbackResult)) {
            return transactionRecordService.findSourceOperationByTransactionId(transactionId);
        }
        if ("SCOTT_CHANNEL_A".equals(normalizeChannelCode(commandDTO.getChannelCode()))) {
            return callbackSecurityFailReason(commandDTO) == null && !commandDTO.isScottIdentityUnresolved()
                    ? transactionRecordService.findScottCallbackOperation(commandDTO) : null;
        }
        String channelCode = normalizeChannelCode(commandDTO.getChannelCode());
        if (StringUtils.hasText(channelOrderNo) && StringUtils.hasText(channelTransactionId)) {
            try {
                boolean trustedMpgs = "MPGS".equals(normalizeChannelCode(commandDTO.getChannelCode()))
                        && GlobalIdValidator.isValid(channelOrderNo) && callbackSecurityFailReason(commandDTO) == null;
                TransactionOperationDO operationDO = trustedMpgs
                        ? transactionRecordService.findOperationByTrustedMpgsCallback(channelOrderNo, channelTransactionId)
                        : transactionRecordService.findOperationByChannelTransaction(
                                channelCode, channelOrderNo, channelTransactionId);
                if (operationDO != null) {
                    return operationDO;
                }
            } catch (DefaultTransactionRecordService.CheckoutChannelTupleUnresolvedException unresolved) {
                throw unresolved;
            } catch (ServiceException exception) {
                // 双号无法定位时，按下方各渠道的兼容规则决定是否继续。
            }
        }
        // MPGS 资金回调必须由原渠道双号唯一定位，不允许平台交易号替代缺失或冲突的请求身份。
        return "MPGS".equals(channelCode) ? null
                : transactionRecordService.findSourceOperationByTransactionId(transactionId);
    }

    /**
     * 从已验签回调结果中提取受控交易身份。
     */
    private CallbackPayload parsePayload(TransactionChannelCallbackCommandDTO commandDTO,
                                         ChannelCallbackResult channelCallbackResult) {
        Map<String, String> extension = channelCallbackResult == null
                || channelCallbackResult.getExtension() == null
                ? Map.of()
                : channelCallbackResult.getExtension();
        return new CallbackPayload(
                firstText(
                        commandDTO.getTransactionId(),
                        extension.get("merchantOrderNo"),
                        channelCallbackResult == null ? null : channelCallbackResult.getChannelOrderNo()),
                firstText(commandDTO.getChannelOrderNo(), channelCallbackResult == null ? null : channelCallbackResult.getChannelOrderNo()),
                firstText(commandDTO.getChannelTransactionId(), channelCallbackResult == null ? null : channelCallbackResult.getChannelTransactionId()));
    }

    /**
     * 将卡授权回调中的真实渠道身份、授权码和 ARN 合并到终态 CAS 输入。
     */
    private void applyCallbackReferences(TransactionOperationDO operationDO,
                                         ChannelCallbackResult channelCallbackResult) {
        if (operationDO == null || channelCallbackResult == null) {
            return;
        }
        Map<String, String> extension = channelCallbackResult.getExtension() == null
                ? Map.of()
                : channelCallbackResult.getExtension();
        operationDO.setCallbackAuthorizationId(extension.get("authorizationId"));
        String channelOrderNo = "SCOTT_CHANNEL_A".equalsIgnoreCase(channelCallbackResult.getChannelCode())
                ? firstText(extension.get("refundId"), channelCallbackResult.getChannelTransactionId())
                : channelCallbackResult.getChannelOrderNo();
        operationDO.setChannelOrderNo(firstText(channelOrderNo, operationDO.getChannelOrderNo()));
        operationDO.setChannelTransactionId(firstText(
                channelCallbackResult.getChannelTransactionId(),
                operationDO.getChannelTransactionId()));
        operationDO.setAuthCode(firstText(extension.get("authorizationCode"), operationDO.getAuthCode()));
        operationDO.setAcquirerReferenceNo(firstText(
                extension.get("acquirerReferenceNumber"),
                operationDO.getAcquirerReferenceNo()));
    }

    /**
     * 解析渠道回调对应的平台状态。
     * <p>
     * 这里复用 ChannelTransactionStatusResolver，确保同步响应、回调和查询勾兑对
     * AUTHORIZED/CAPTURED 等统一动作状态的判断一致。
     *
     * @param commandDTO 回调内部命令
     * @param channelCallbackResult 渠道回调解析结果
     * @param transactionType 原动作交易类型
     * @return 平台状态解析结果
     */
    private ParsedCallbackStatus parseCallbackStatus(TransactionChannelCallbackCommandDTO commandDTO,
                                                     ChannelCallbackResult channelCallbackResult,
                                                     String transactionType) {
        if (channelCallbackResult == null || !StringUtils.hasText(channelCallbackResult.getChannelTradeStatus())) {
            return new ParsedCallbackStatus(null, null, null, null, null, null);
        }
        ChannelTransactionStatusResolution resolution = channelStatusResolver.resolveCallback(
                commandDTO.getChannelCode(),
                transactionType,
                channelCallbackResult);
        return new ParsedCallbackStatus(resolution.getTargetStatus(),
                resolution.getFailReasonCode(),
                firstText(resolution.getFailReasonMessage(), channelCallbackResult.getChannelResponseMessage()),
                resolution.getChannelStatus(),
                resolution.getChannelResponseCode(),
                resolution.getChannelResponseMessage());
    }

    /**
     * 将 service-openapi 已认证并标准化的不可变事件重建为支付核心既有渠道结果模型。
     */
    private ChannelCallbackResult verifiedChannelResult(TransactionChannelCallbackCommandDTO commandDTO) {
        ChannelCallbackResult result = new ChannelCallbackResult();
        result.setChannelCode(normalizeChannelCode(commandDTO.getChannelCode()));
        result.setCallbackEventId(commandDTO.getCallbackEventId());
        if (StringUtils.hasText(commandDTO.getCallbackKind())) {
            try {
                result.setCallbackKind(ChannelCallbackKind.valueOf(
                        commandDTO.getCallbackKind().trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException exception) {
                throw new ServiceException(ApiResultEnum.PARAM_INVALID);
            }
        }
        result.setChannelOrderNo(commandDTO.getChannelOrderNo());
        result.setChannelTransactionId(commandDTO.getChannelTransactionId());
        result.setRawChannelStatus(commandDTO.getRawChannelStatus());
        result.setChannelTradeStatus(commandDTO.getChannelTradeStatus());
        result.setAmount(commandDTO.getAmount());
        result.setCurrency(commandDTO.getCurrency());
        result.setSignatureValid(Boolean.TRUE.equals(commandDTO.getSignatureValid()));
        result.setChannelResponseCode(commandDTO.getChannelResponseCode());
        result.setChannelResponseMessage(commandDTO.getChannelResponseMessage());
        if (commandDTO.getExtension() != null) {
            result.setExtension(new java.util.LinkedHashMap<>(commandDTO.getExtension()));
        }
        return result;
    }

    /**
     * 构造渠道回调幂等键。
     * <p>
     * 优先使用渠道处理器解析出的 callbackEventId；否则使用渠道订单号、渠道交易号、原始状态和回调类型组合。
     * 同一渠道交易可能先回调 AUTHORIZED 再回调 CAPTURED，因此幂等键必须包含原始状态，不能吞掉后续终态事件。
     *
     * @param commandDTO 回调内部命令
     * @param channelCallbackResult 渠道回调解析结果
     * @param context 回调定位上下文
     * @return 回调幂等键
     */
    private String buildIdempotencyKey(TransactionChannelCallbackCommandDTO commandDTO,
                                       ChannelCallbackResult channelCallbackResult,
                                       CallbackContext context) {
        String eventId = channelCallbackResult == null ? null : channelCallbackResult.getCallbackEventId();
        if (StringUtils.hasText(eventId)) {
            boolean unresolvedScott = "SCOTT_CHANNEL_A".equals(normalizeChannelCode(commandDTO.getChannelCode()))
                    && !context.transactionIdResolved();
            return normalizeChannelCode(commandDTO.getChannelCode())
                    + (unresolvedScott ? ":UNRESOLVED_EVENT:" : ":EVENT:") + eventId;
        }
        return normalizeChannelCode(commandDTO.getChannelCode())
                + ":ORDER:" + firstText(context.channelOrderNo(), "-")
                + ":TX:" + firstText(context.channelTransactionId(), "-")
                + ":STATUS:" + firstText(rawStatus(channelCallbackResult), commandDTO.getChannelEventType(), "-")
                + ":TYPE:" + resolveCallbackType(commandDTO, channelCallbackResult);
    }

    /**
     * 取渠道回调原始状态。
     *
     * @param channelCallbackResult 渠道回调解析结果
     * @return 原始状态或渠道统一状态
     */
    private String rawStatus(ChannelCallbackResult channelCallbackResult) {
        return channelCallbackResult == null ? null : firstText(
                channelCallbackResult.getRawChannelStatus(),
                channelCallbackResult.getChannelTradeStatus());
    }

    /**
     * 识别 3DS 认证回调，避免认证结果回调误走普通支付入账状态机。
     *
     * @param commandDTO 渠道回调内部命令
     * @return true 表示该回调只处理 3DS 认证状态
     */
    private boolean isThreeDsCallback(TransactionChannelCallbackCommandDTO commandDTO,
                                      ChannelCallbackResult channelCallbackResult) {
        if (channelCallbackResult != null && channelCallbackResult.getCallbackKind() != null) {
            return ChannelCallbackKind.THREE_DS_AUTHENTICATION.equals(channelCallbackResult.getCallbackKind());
        }
        return THREE_DS_CALLBACK_TYPE.equalsIgnoreCase(resolveCallbackType(commandDTO))
                || THREE_DS_EVENT_TYPE.equalsIgnoreCase(commandDTO.getChannelEventType());
    }

    /**
     * Provider 已解析业务类型时以 Provider 结果为准；旧 Provider 未返回时兼容入口标签。
     */
    private String resolveCallbackType(TransactionChannelCallbackCommandDTO commandDTO,
                                       ChannelCallbackResult channelCallbackResult) {
        if (channelCallbackResult != null
                && ChannelCallbackKind.THREE_DS_AUTHENTICATION.equals(channelCallbackResult.getCallbackKind())) {
            return THREE_DS_CALLBACK_TYPE;
        }
        if (channelCallbackResult != null
                && ChannelCallbackKind.FINANCIAL_TRANSACTION.equals(channelCallbackResult.getCallbackKind())) {
            return DEFAULT_CALLBACK_TYPE;
        }
        return resolveCallbackType(commandDTO);
    }

    /**
     * Provider 明确识别为资金事件时清除入口遗留的 3DS event type。
     */
    private String resolveChannelEventType(TransactionChannelCallbackCommandDTO commandDTO,
                                           ChannelCallbackResult channelCallbackResult) {
        if (channelCallbackResult != null
                && ChannelCallbackKind.FINANCIAL_TRANSACTION.equals(channelCallbackResult.getCallbackKind())) {
            return null;
        }
        if (channelCallbackResult != null
                && ChannelCallbackKind.THREE_DS_AUTHENTICATION.equals(channelCallbackResult.getCallbackKind())) {
            return THREE_DS_EVENT_TYPE;
        }
        return commandDTO.getChannelEventType();
    }

    /**
     * 解析回调类型。
     */
    private String resolveCallbackType(TransactionChannelCallbackCommandDTO commandDTO) {
        return StringUtils.hasText(commandDTO.getCallbackType()) ? commandDTO.getCallbackType() : DEFAULT_CALLBACK_TYPE;
    }

    /**
     * 规范化渠道编码。
     */
    private String normalizeChannelCode(String channelCode) {
        return channelCode == null ? null : channelCode.toUpperCase(Locale.ROOT);
    }

    /**
     * 生成只含脱敏字段的审计 JSON。
     */
    private String maskedJson(Object value) {
        if (value == null) {
            return null;
        }
        return SensitiveDataMaskUtils.maskJsonSafely(JsonUtils.toJsonString(value));
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionChannelCallbackLogDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionChannelCallbackDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 将业务时间转换为 UTC 时间。
     */
    private LocalDateTime toUtcTime(LocalDateTime transactionDateTime) {
        return transactionDateTime.atZone(ZoneId.of(DEFAULT_TIME_ZONE)).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    /**
     * 返回当前模式下用于审计日志的表标识，不参与 SQL 拼接。
     *
     * @param logicalTable 逻辑表名
     * @param transactionDateTime 交易分片时间
     * @return 逻辑表名
     */
    private String tableForLog(String logicalTable, LocalDateTime transactionDateTime) {
        return logicalTable;
    }

    /**
     * 解析交易日期时间。
     */
    private LocalDateTime parseTransactionDateTime(String transactionId) {
        return transactionShardingKeyParser.parseTransactionDateTime(transactionId);
    }

    /**
     * 解析动作日期时间。
     */
    private LocalDateTime parseOperationDateTime(String operationId) {
        return transactionShardingKeyParser.parseOperationDateTime(operationId);
    }

    /**
     * 计算从单调时钟起点开始的耗时毫秒数。
     */
    private long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /**
     * 读取入口按原始字节计算的长度与摘要；支付核心不再持有可逆回调正文。
     */
    private CallbackBodyLogMetadata callbackBodyLogMetadata(TransactionChannelCallbackCommandDTO commandDTO) {
        return new CallbackBodyLogMetadata(
                commandDTO.getRequestBodyLength() == null ? 0 : commandDTO.getRequestBodyLength(),
                commandDTO.getRequestBodySha256());
    }

    /**
     * 返回首个非空文本。
     */
    private String firstText(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return null;
    }

    /**
     * 渠道回调正文的安全日志元数据，不保留任何可逆原文。
     */
    private record CallbackBodyLogMetadata(int length, String sha256) {
    }

    /**
     * 校验渠道回调命令及可信安全校验结果。
     */
    private void validate(TransactionChannelCallbackCommandDTO commandDTO) {
        if (commandDTO == null
                || !StringUtils.hasText(commandDTO.getChannelCode())
                || !StringUtils.hasText(commandDTO.getCallbackEventId())
                || !Boolean.TRUE.equals(commandDTO.getSignatureValid())
                || !Boolean.TRUE.equals(commandDTO.getIpAllowed())
                || commandDTO.getRequestBodyLength() == null
                || commandDTO.getRequestBodyLength() < 0
                || !StringUtils.hasText(commandDTO.getRequestBodySha256())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
    }

    /**
     * 封装渠道回调的受控解析载荷。
     */
    private record CallbackPayload(String transactionId, String channelOrderNo, String channelTransactionId) {
    }

    /**
     * 封装渠道回调处理上下文。
     */
    private record CallbackContext(String transactionId,
                                   String operationId,
                                   String channelOrderNo,
                                   String channelTransactionId,
                                   LocalDateTime transactionDateTime,
                                   boolean transactionIdResolved,
                                   TransactionOperationDO operationDO,
                                   TransactionOrderDO orderDO) {
    }

    /**
     * 封装渠道回调状态解析结果。
     */
    private record ParsedCallbackStatus(String targetStatus,
                                        String failReasonCode,
                                        String failReasonMessage,
                                        String channelStatus,
                                        String channelResponseCode,
                                        String channelResponseMessage) {
    }

    /**
     * 封装渠道回调处理结果。
     */
    private record CallbackProcessOutcome(String callbackStatus,
                                          String processResult,
                                          String failReason) {
    }
}
