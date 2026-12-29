package com.scott.payment.payment.service.impl;

import com.scott.payment.channel.payment.dto.response.ChannelPaymentResponse;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.payment.api.internal.dto.PaymentCreateCommandDTO;
import com.scott.payment.payment.api.internal.dto.TransactionChannelMatchCommandDTO;
import com.scott.payment.payment.api.internal.dto.TransactionChannelMatchResultDTO;
import com.scott.payment.payment.config.ChannelMatchAbnormalProperties;
import com.scott.payment.payment.config.ChannelMatchRecoveryProperties;
import com.scott.payment.payment.domain.reconciliation.ChannelMatchAbnormalTypeEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionTypeEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.entity.TransactionChannelRequestDO;
import com.scott.payment.payment.entity.TransactionOperationDO;
import com.scott.payment.payment.service.ChannelTransactionStatusResolver;
import com.scott.payment.payment.service.ChannelMatchAbnormalService;
import com.scott.payment.payment.service.PaymentChannelInvokeService;
import com.scott.payment.payment.service.PaymentChannelRouteService;
import com.scott.payment.payment.service.TransactionChannelMatchService;
import com.scott.payment.payment.service.TransactionChannelMatchResultTransactionService;
import com.scott.payment.payment.service.TransactionRecordService;
import com.scott.payment.payment.service.dto.ChannelTransactionStatusResolution;
import com.scott.payment.payment.service.dto.PaymentChannelInvokeResultDTO;
import com.scott.payment.payment.service.dto.PaymentPreparedChannelRequestDTO;
import com.scott.payment.payment.service.dto.PaymentRouteResultDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;

/**
 * 渠道交易主动查询与状态勾兑服务。
 *
 * <p>始终按原动作单保存的渠道和 MID 快照发起 QUERY。平台非终态交易仅在渠道明确确认终态时推进；
 * 查询异常、未知状态和身份缺失只安排后续重查。平台已终态交易只更新勾兑摘要，不允许迟到查询覆盖终态。</p>
 */
@Service
@Slf4j
public class DefaultTransactionChannelMatchService implements TransactionChannelMatchService {

    /**
     * 未指定批量大小时的扫描条数，兼顾恢复速度与渠道 QUERY 限流。
     */
    private static final int DEFAULT_LIMIT = 100;

    /**
     * 单批扫描硬上限，防止管理端参数绕过任务流量控制。
     */
    private static final int MAX_LIMIT = 500;

    /**
     * 缺少渠道查询身份时按天重试，等待迟到回调或人工补齐渠道身份，避免无效高频查询。
     */
    private static final long MISSING_IDENTITY_RETRY_HOURS = 24L;

    /**
     * 已取得同步结果或明确超时/失败的资金请求允许直接进入渠道状态查询。
     */
    private static final Set<String> QUERYABLE_ORIGINAL_REQUEST_STATUSES = Set.of(
            "SUCCESS", "TIMEOUT", "FAILED");

    /**
     * 管理端允许主动重查的勾兑状态；空值、无需勾兑和已匹配均禁止重复发起。
     */
    private static final Set<String> REQUERYABLE_CHANNEL_MATCH_STATUSES = Set.of(
            "PENDING", "REVIEW_REQUIRED", "MISMATCHED", "FAILED");

    /**
     * 平台终态与渠道查询终态一致。
     */
    private static final String CHANNEL_MATCH_MATCHED = "MATCHED";

    /**
     * 平台终态与渠道查询终态冲突，需要人工复核但不得自动改写资金终态。
     */
    private static final String CHANNEL_MATCH_MISMATCHED = "MISMATCHED";

    private final TransactionRecordService transactionRecordService;

    private final PaymentChannelInvokeService paymentChannelInvokeService;

    private final TransactionChannelMatchResultTransactionService matchResultTransactionService;

    private final PaymentChannelRouteService paymentChannelRouteService;

    private final ChannelTransactionStatusResolver channelStatusResolver;

    /**
     * 自动异常升级配置。
     */
    private final ChannelMatchAbnormalProperties abnormalProperties;

    /**
     * 历史 INIT/SENT 请求恢复查询配置。
     */
    private final ChannelMatchRecoveryProperties recoveryProperties;

    /**
     * 延迟获取异常服务，避免人工重查服务与自动勾兑服务形成构造器环。
     */
    private final ObjectProvider<ChannelMatchAbnormalService> abnormalServiceProvider;

    /**
     * 创建默认渠道交易查询勾兑服务。
     *
     * @param transactionRecordService 交易事实记录服务
     * @param paymentChannelInvokeService 渠道调用服务
     * @param paymentChannelRouteService 渠道路由服务
     * @param channelStatusResolver 渠道状态解析服务
     */
    @Autowired
    public DefaultTransactionChannelMatchService(TransactionRecordService transactionRecordService,
                                                PaymentChannelInvokeService paymentChannelInvokeService,
                                                TransactionChannelMatchResultTransactionService matchResultTransactionService,
                                                PaymentChannelRouteService paymentChannelRouteService,
                                                ChannelTransactionStatusResolver channelStatusResolver,
                                                ChannelMatchAbnormalProperties abnormalProperties,
                                                ChannelMatchRecoveryProperties recoveryProperties,
                                                ObjectProvider<ChannelMatchAbnormalService> abnormalServiceProvider) {
        this.transactionRecordService = transactionRecordService;
        this.paymentChannelInvokeService = paymentChannelInvokeService;
        this.matchResultTransactionService = matchResultTransactionService;
        this.paymentChannelRouteService = paymentChannelRouteService;
        this.channelStatusResolver = channelStatusResolver;
        this.abnormalProperties = abnormalProperties;
        this.recoveryProperties = recoveryProperties;
        this.abnormalServiceProvider = abnormalServiceProvider;
    }

    /**
     * 保留既有单元测试和非 Spring 构造方式；该路径不启用异常自动建案。
     */
    public DefaultTransactionChannelMatchService(TransactionRecordService transactionRecordService,
                                                 PaymentChannelInvokeService paymentChannelInvokeService,
                                                 TransactionChannelMatchResultTransactionService matchResultTransactionService,
                                                 PaymentChannelRouteService paymentChannelRouteService,
                                                 ChannelTransactionStatusResolver channelStatusResolver) {
        this.transactionRecordService = transactionRecordService;
        this.paymentChannelInvokeService = paymentChannelInvokeService;
        this.matchResultTransactionService = matchResultTransactionService;
        this.paymentChannelRouteService = paymentChannelRouteService;
        this.channelStatusResolver = channelStatusResolver;
        this.abnormalProperties = new ChannelMatchAbnormalProperties();
        this.recoveryProperties = new ChannelMatchRecoveryProperties();
        this.abnormalServiceProvider = null;
    }

    /**
     * 处理待渠道查询确认的交易动作。
     *
     * @param commandDTO 查询勾兑命令
     * @return 本次处理结果
     */
    @Override
    public TransactionChannelMatchResultDTO matchDue(TransactionChannelMatchCommandDTO commandDTO) {
        LocalDateTime transactionDateTime = commandDTO == null ? null : commandDTO.getTransactionDateTime();
        LocalDateTime now = LocalDateTime.now();
        int limit = normalizeLimit(commandDTO == null ? null : commandDTO.getLimit());
        TransactionChannelMatchResultDTO resultDTO = new TransactionChannelMatchResultDTO();
        for (TransactionOperationDO operationDO : transactionRecordService.listPendingChannelMatch(
                transactionDateTime,
                commandDTO == null ? null : commandDTO.getChannelCode(),
                now,
                limit)) {
            resultDTO.setScannedCount(resultDTO.getScannedCount() + 1);
            processOne(operationDO, now, resultDTO);
        }
        if (resultDTO.getScannedCount() > 0) {
            log.info("渠道交易批量勾兑完成, event: CHANNEL_TRANSACTION_MATCH_BATCH_COMPLETED, scannedCount: {}, matchedCount: {}, pendingCount: {}, failedCount: {}",
                    resultDTO.getScannedCount(), resultDTO.getMatchedCount(),
                    resultDTO.getPendingCount(), resultDTO.getFailedCount());
        }
        return resultDTO;
    }

    /**
     * 使用交易号和真实分片时间主动查询单笔可勾兑动作。
     *
     * @param transactionId 平台交易号
     * @param transactionDateTime 动作真实分片时间
     * @return 单笔勾兑处理结果
     */
    @Override
    public TransactionChannelMatchResultDTO matchOne(String transactionId,
                                                      LocalDateTime transactionDateTime) {
        TransactionChannelMatchResultDTO resultDTO = new TransactionChannelMatchResultDTO();
        TransactionOperationDO operationDO = transactionRecordService.findSourceOperationByTransactionId(
                transactionId, transactionDateTime);
        if (operationDO == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        if (CheckoutWalletSimulationService.isSimulationOrder(operationDO.getChannelCode(), operationDO.getChannelOrderNo())) {
            throw new ServiceException(ApiResultEnum.ORIGINAL_TRANSACTION_REJECTED);
        }
        resultDTO.setScannedCount(1);
        String channelMatchStatus = operationDO.getChannelMatchStatus();
        if (!StringUtils.hasText(channelMatchStatus)
                || !REQUERYABLE_CHANNEL_MATCH_STATUSES.contains(channelMatchStatus.trim().toUpperCase(java.util.Locale.ROOT))) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    "current channel match status does not allow requery");
        }
        processOne(operationDO, LocalDateTime.now(), resultDTO);
        log.info("渠道交易单笔勾兑完成, event: CHANNEL_TRANSACTION_MATCH_ONE_COMPLETED, transactionId: {}, matchedCount: {}, pendingCount: {}, failedCount: {}",
                transactionId, resultDTO.getMatchedCount(), resultDTO.getPendingCount(), resultDTO.getFailedCount());
        return resultDTO;
    }

    /**
     * 查询并处理单笔待勾兑动作。
     * <p>
     * 只有渠道查询结果被解析为 SUCCESS/FAILED 终态时才推进交易；未识别、处理中、网络异常和解析异常都保留为待勾兑，
     * 避免把渠道可能已经成功的资金动作误标失败。
     *
     * @param operationDO 待查询动作单
     * @param now 本次勾兑时间
     * @param resultDTO 本次任务统计结果
     */
    private void processOne(TransactionOperationDO operationDO,
                            LocalDateTime now,
                            TransactionChannelMatchResultDTO resultDTO) {
        if (CheckoutWalletSimulationService.isSimulationOrder(operationDO.getChannelCode(), operationDO.getChannelOrderNo())) {
            return;
        }
        TransactionChannelRequestDO originalRequestDO = transactionRecordService.findOriginalChannelRequestForQuery(operationDO);
        if (isUnsubmittedMpgsCheckout(operationDO, originalRequestDO)
                || (originalRequestDO != null && !isQueryableOriginalRequest(originalRequestDO, now))) {
            resultDTO.setPendingCount(resultDTO.getPendingCount() + 1);
            return;
        }
        try {
            PaymentPreparedChannelRequestDTO preparedQueryRequest = buildQueryReference(operationDO, originalRequestDO);
            PaymentCreateCommandDTO queryCommand = toQueryCommand(operationDO);
            PaymentRouteResultDTO routeResult = restoreRouteResult(operationDO);
            if (!hasSupportedQueryIdentity(queryCommand, routeResult, operationDO, preparedQueryRequest)) {
                // 缺少渠道支持的查询身份时延长重试间隔，避免无意义高频调用耗尽渠道配额。
                markPending(operationDO, originalRequestDO, now, now.plusHours(MISSING_IDENTITY_RETRY_HOURS), null,
                        "QUERY_IDENTITY_MISSING",
                        missingIdentityReason(operationDO, originalRequestDO));
                log.warn("渠道交易缺少可用查询身份, event: CHANNEL_TRANSACTION_QUERY_IDENTITY_MISSING, transactionId: {}, channelCode: {}",
                        operationDO.getTransactionId(), operationDO.getChannelCode());
                resultDTO.setFailedCount(resultDTO.getFailedCount() + 1);
                return;
            }
            PaymentChannelInvokeResultDTO invokeResultDTO = paymentChannelInvokeService.invoke(
                    queryCommand,
                    routeResult,
                    operationDO.getOperationId(),
                    operationDO.getTransactionId(),
                    preparedQueryRequest);
            ChannelPaymentResponse response = invokeResultDTO == null ? null : invokeResultDTO.getChannelResponse();
            if ("SCOTT_CHANNEL_A".equalsIgnoreCase(operationDO.getChannelCode())
                    && originalRequestDO != null && StringUtils.hasText(originalRequestDO.getChannelMerchantReference())
                    && !matchesScottQueryResponse(operationDO, originalRequestDO, response)) {
                markPending(operationDO, originalRequestDO, now, null, "Scott query action identity is unconfirmed");
                resultDTO.setPendingCount(resultDTO.getPendingCount() + 1);
                return;
            }
            ChannelTransactionStatusResolution resolution = channelStatusResolver.resolveSync(
                    operationDO.getChannelCode(),
                    operationDO.getTransactionType(),
                    response);
            if (!resolution.resolved()) {
                markPending(operationDO, originalRequestDO, now, invokeResultDTO, "channel query status can not be mapped yet");
                resultDTO.setPendingCount(resultDTO.getPendingCount() + 1);
                return;
            }
            // 同步结果存疑后，查单也必须提供本次退款金额与币种，避免缺字段的成功再次推进累计。
            if ("SCOTT_CHANNEL_A".equalsIgnoreCase(operationDO.getChannelCode())
                    && PaymentTransactionTypeEnum.REFUND.getCode().equals(operationDO.getTransactionType())
                    && PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resolution.getTargetStatus())
                    && (response == null || response.getChannelAmount() == null
                    || !StringUtils.hasText(response.getChannelCurrency()) || operationDO.getTransactionAmount() == null
                    || !StringUtils.hasText(operationDO.getTransactionCurrency()))) {
                markPending(operationDO, originalRequestDO, now, invokeResultDTO, "Scott refund money is unconfirmed");
                resultDTO.setPendingCount(resultDTO.getPendingCount() + 1);
                return;
            }
            String mismatchType = moneyMismatchType(operationDO, response);
            if (mismatchType != null) {
                // 金额或币种不一致时绝不推进终态，保留原平台事实并进入人工复核。
                markMoneyMismatch(operationDO, originalRequestDO, now, invokeResultDTO, mismatchType);
                log.warn("渠道交易金额或币种勾兑不一致, event: CHANNEL_TRANSACTION_MONEY_MISMATCH, transactionId: {}, abnormalType: {}",
                        operationDO.getTransactionId(), mismatchType);
                resultDTO.setFailedCount(resultDTO.getFailedCount() + 1);
                return;
            }
            if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resolution.getTargetStatus())
                    || PaymentTransactionStatusEnum.FAILED.getCode().equals(resolution.getTargetStatus())) {
                if (isTerminalTransaction(operationDO)) {
                    reconcileTerminal(operationDO, originalRequestDO, invokeResultDTO, resolution, now, resultDTO);
                    return;
                }
                if (complete(operationDO, originalRequestDO, invokeResultDTO, resolution, now)) {
                    resultDTO.setMatchedCount(resultDTO.getMatchedCount() + 1);
                    return;
                }
                resultDTO.setPendingCount(resultDTO.getPendingCount() + 1);
                return;
            }
            markPending(operationDO, originalRequestDO, now, invokeResultDTO, resolution.getTargetStatus());
            resultDTO.setPendingCount(resultDTO.getPendingCount() + 1);
        } catch (RuntimeException exception) {
            // 查询异常无法证明渠道失败，不得据此改变平台交易状态，等待下一次查询或回调确认。
            markPending(operationDO, originalRequestDO, now, null,
                    "QUERY_EXCEPTION", exception.getClass().getSimpleName());
            resultDTO.setFailedCount(resultDTO.getFailedCount() + 1);
            log.warn("渠道交易查询勾兑异常, event: CHANNEL_TRANSACTION_MATCH_QUERY_EXCEPTION, transactionId: {}, exceptionType: {}",
                    operationDO.getTransactionId(), exception.getClass().getSimpleName());
        }
    }

    /**
     * 对平台已终态交易只更新勾兑摘要；一致时关闭异常案件，不一致时建人工复核案件。
     */
    private void reconcileTerminal(TransactionOperationDO operationDO,
                                   TransactionChannelRequestDO originalRequestDO,
                                   PaymentChannelInvokeResultDTO invokeResultDTO,
                                   ChannelTransactionStatusResolution resolution,
                                   LocalDateTime now,
                                   TransactionChannelMatchResultDTO resultDTO) {
        boolean statusMatched = operationDO.getTransactionStatus().equals(resolution.getTargetStatus());
        String matchStatus = statusMatched ? CHANNEL_MATCH_MATCHED : CHANNEL_MATCH_MISMATCHED;
        String failReason = statusMatched ? null : ChannelMatchAbnormalTypeEnum.STATUS_MISMATCH.getCode();
        boolean updated = matchResultTransactionService.updateTerminalByQuery(
                operationDO,
                originalRequestDO,
                invokeResultDTO,
                matchStatus,
                resolution.getTargetStatus(),
                now,
                failReason);
        if (!updated) {
            resultDTO.setPendingCount(resultDTO.getPendingCount() + 1);
            return;
        }
        ChannelMatchAbnormalService abnormalService = abnormalService();
        if (statusMatched) {
            resultDTO.setMatchedCount(resultDTO.getMatchedCount() + 1);
            if (abnormalService != null) {
                abnormalService.autoResolve(
                        operationDO.getTransactionId(),
                        operationDO.getTransactionDateTime(),
                        originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                        now);
            }
            return;
        }
        resultDTO.setFailedCount(resultDTO.getFailedCount() + 1);
        log.warn("平台终态与渠道终态不一致, event: CHANNEL_TRANSACTION_TERMINAL_MISMATCH, transactionId: {}, platformStatus: {}, channelStatus: {}",
                operationDO.getTransactionId(), operationDO.getTransactionStatus(), resolution.getTargetStatus());
        if (abnormalService != null) {
            String mismatch = "platformStatus=" + operationDO.getTransactionStatus()
                    + ", channelStatus=" + resolution.getTargetStatus();
            abnormalService.recordReviewRequired(
                    operationDO,
                    ChannelMatchAbnormalTypeEnum.STATUS_MISMATCH.getCode(),
                    mismatch,
                    resolution.getTargetStatus(),
                    originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                    invokeResultDTO == null ? null : invokeResultDTO.getChannelResponse(),
                    now);
        }
    }

    /**
     * 判断交易是否已进入终态。
     */
    private boolean isTerminalTransaction(TransactionOperationDO operationDO) {
        return operationDO != null
                && (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(operationDO.getTransactionStatus())
                || PaymentTransactionStatusEnum.FAILED.getCode().equals(operationDO.getTransactionStatus()));
    }

    /**
     * 判断原渠道请求是否具备查询条件。
     */
    private boolean isQueryableOriginalRequest(TransactionChannelRequestDO originalRequestDO,
                                               LocalDateTime now) {
        if (originalRequestDO == null || !StringUtils.hasText(originalRequestDO.getRequestStatus())) {
            return false;
        }
        String requestStatus = originalRequestDO.getRequestStatus().trim().toUpperCase(java.util.Locale.ROOT);
        if (QUERYABLE_ORIGINAL_REQUEST_STATUSES.contains(requestStatus)) {
            return true;
        }
        if (!"INIT".equals(requestStatus) && !"SENT".equals(requestStatus)) {
            return false;
        }
        LocalDateTime createTime = originalRequestDO.getCreateTime();
        LocalDateTime actualNow = now == null ? LocalDateTime.now() : now;
        long graceSeconds = Math.max(0L, recoveryProperties.getInitRequestGraceSeconds());
        return createTime == null || !createTime.isAfter(actualNow.minusSeconds(graceSeconds));
    }

    /** 收银台认证期间只准备资金请求，抢占提交将请求推进为 SENT 前不可查询该笔资金交易。 */
    private boolean isUnsubmittedMpgsCheckout(TransactionOperationDO operation,
                                               TransactionChannelRequestDO request) {
        return "MPGS".equalsIgnoreCase(operation.getChannelCode())
                && "HOSTED_CHECKOUT".equalsIgnoreCase(operation.getRequestSource())
                && (request == null || "INIT".equalsIgnoreCase(request.getRequestStatus()));
    }

    /**
     * 比较渠道查询响应明确返回的币种；缺少结构化金额信息时不推断异常。
     */
    private String moneyMismatchType(TransactionOperationDO operationDO, ChannelPaymentResponse response) {
        if (operationDO == null || response == null
                || !StringUtils.hasText(operationDO.getTransactionCurrency())
                || !StringUtils.hasText(response.getChannelCurrency())) {
            return null;
        }
        if (!operationDO.getTransactionCurrency().trim().equalsIgnoreCase(response.getChannelCurrency().trim())) {
            return ChannelMatchAbnormalTypeEnum.CURRENCY_MISMATCH.getCode();
        }
        if (operationDO.getTransactionAmount() != null && response.getChannelAmount() != null
                && operationDO.getTransactionAmount().compareTo(response.getChannelAmount()) != 0) {
            return ChannelMatchAbnormalTypeEnum.AMOUNT_MISMATCH.getCode();
        }
        return null;
    }

    /**
     * 金额或币种不一致属于确定性异常，首次发现即转人工复核并阻止终态推进。
     */
    private void markMoneyMismatch(TransactionOperationDO operationDO,
                                   TransactionChannelRequestDO originalRequestDO,
                                   LocalDateTime now,
                                   PaymentChannelInvokeResultDTO invokeResultDTO,
                                   String abnormalType) {
        boolean updated = matchResultTransactionService.markPendingByQuery(
                operationDO,
                originalRequestDO,
                invokeResultDTO,
                "MISMATCHED",
                abnormalType,
                now,
                nextMatchTime(operationDO, now),
                null);
        if (!updated) {
            return;
        }
        ChannelMatchAbnormalService abnormalService = abnormalService();
        if (abnormalService != null) {
            abnormalService.recordReviewRequired(
                    operationDO,
                    abnormalType,
                    abnormalType,
                    abnormalType,
                    originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                    invokeResultDTO == null ? null : invokeResultDTO.getChannelResponse(),
                    now);
        }
    }

    /**
     * 构建查询引用。
     */
    private PaymentPreparedChannelRequestDTO buildQueryReference(TransactionOperationDO operationDO,
                                                                TransactionChannelRequestDO originalRequestDO) {
        PaymentPreparedChannelRequestDTO prepared = new PaymentPreparedChannelRequestDTO();
        prepared.setRequestId(originalRequestDO == null ? operationDO.getLastChannelMatchRequestId() : originalRequestDO.getRequestId());
        prepared.setChannelOrderNo(firstText(operationDO.getChannelOrderNo(),
                originalRequestDO == null ? null : originalRequestDO.getChannelOrderNo()));
        prepared.setChannelTransactionId(firstText(operationDO.getChannelTransactionId(),
                originalRequestDO == null ? null : originalRequestDO.getChannelTransactionId()));
        prepared.getExtension().put("originalTransactionType", operationDO.getTransactionType());
        if ("SCOTT_CHANNEL_A".equalsIgnoreCase(operationDO.getChannelCode()) && originalRequestDO != null
                && StringUtils.hasText(originalRequestDO.getChannelMerchantReference())) {
            boolean refund = PaymentTransactionTypeEnum.REFUND.getCode().equals(operationDO.getTransactionType());
            String providerId = operationDO.getChannelTransactionId();
            if (refund) {
                if (providerId != null && providerId.startsWith("CMR")) {
                    prepared.getExtension().put("refundId", providerId);
                } else {
                    prepared.getExtension().put("merchantRefundNo", originalRequestDO.getChannelMerchantReference());
                }
            } else {
                prepared.setChannelTransactionId(providerId != null && providerId.startsWith("CMT") ? providerId : null);
                prepared.getExtension().put("channelMerchantReference", originalRequestDO.getChannelMerchantReference());
            }
            return prepared;
        }
        if (PaymentTransactionTypeEnum.REFUND.getCode().equals(operationDO.getTransactionType())) {
            if ("MPGS".equalsIgnoreCase(operationDO.getChannelCode())) {
                if (StringUtils.hasText(operationDO.getSourceTransactionId())) {
                    TransactionOperationDO source = refundQuerySource(operationDO);
                    if (source != null && ("PAYMENT".equals(source.getTransactionType())
                            || "CAPTURE".equals(source.getTransactionType())
                            || "PRE_AUTH_COMPLETION".equals(source.getTransactionType()))
                            && StringUtils.hasText(source.getChannelTransactionId())) {
                        prepared.getExtension().put("targetTransactionId", source.getChannelTransactionId());
                    }
                }
                return prepared;
            }
            String merchantRefundNo = firstText(operationDO.getMerchantOrderId(), operationDO.getMerchantOperationNo());
            if (StringUtils.hasText(merchantRefundNo)) {
                prepared.getExtension().put("merchantRefundNo", merchantRefundNo);
            }
        }
        return prepared;
    }

    /** 按退款引用查找原操作，仅在原交易不存在时返回空值，其他业务异常继续向上传递。 */
    private TransactionOperationDO refundQuerySource(TransactionOperationDO refund) {
        try {
            return transactionRecordService.findSourceOperationByTransactionId(refund.getSourceTransactionId());
        } catch (ServiceException exception) {
            if (ApiResultEnum.ORDER_NOT_FOUND.getCode().equals(exception.getCode())) {
                return null;
            }
            throw exception;
        }
    }

    private boolean matchesScottQueryResponse(TransactionOperationDO operation, TransactionChannelRequestDO request,
                                              ChannelPaymentResponse response) {
        if (response == null || !StringUtils.hasText(response.getChannelTransactionId())) {
            return false;
        }
        boolean refund = PaymentTransactionTypeEnum.REFUND.getCode().equals(operation.getTransactionType());
        String known = operation.getChannelTransactionId();
        String prefix = refund ? "CMR" : "CMT";
        if (!response.getChannelTransactionId().startsWith(prefix)
                || (known != null && known.startsWith(prefix) && !known.equals(response.getChannelTransactionId()))) {
            return false;
        }
        Map<String, String> evidence = response.getRawResponse();
        if (evidence == null || !request.getChannelMerchantReference().equals(
                evidence.get(refund ? "merchantRefundNo" : "merchantOrderNo"))) {
            return false;
        }
        if (!refund || !StringUtils.hasText(evidence.get("transactionId"))) {
            return true;
        }
        TransactionOperationDO source = refundQuerySource(operation);
        return source != null && evidence.get("transactionId").equals(source.getChannelTransactionId());
    }

    /**
     * 判断交易是否具备渠道查询身份。
     */
    private boolean hasSupportedQueryIdentity(PaymentCreateCommandDTO queryCommand,
                                              PaymentRouteResultDTO routeResult,
                                              TransactionOperationDO operationDO,
                                              PaymentPreparedChannelRequestDTO preparedQueryRequest) {
        if (operationDO == null || preparedQueryRequest == null) {
            return false;
        }
        return paymentChannelInvokeService.supportsQueryReference(queryCommand,
                routeResult,
                operationDO.getOperationId(),
                operationDO.getTransactionId(),
                preparedQueryRequest);
    }

    /**
     * 生成渠道身份缺失原因。
     */
    private String missingIdentityReason(TransactionOperationDO operationDO, TransactionChannelRequestDO originalRequestDO) {
        String requestId = firstText(originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                operationDO == null ? null : operationDO.getLastChannelMatchRequestId());
        String transactionId = operationDO == null ? null : operationDO.getTransactionId();
        String channelCode = operationDO == null ? null : operationDO.getChannelCode();
        Long channelMidConfigId = operationDO == null ? null : operationDO.getChannelMidConfigId();
        return "no supported channel query identity, transactionId=" + transactionId
                + ", requestId=" + requestId
                + ", channelCode=" + channelCode
                + ", channelMidConfigId=" + channelMidConfigId;
    }

    /**
     * 使用渠道查询确认结果推进交易终态。
     * <p>
     * 这里进入独立结果事务并复用回调终态推进服务，以保持 CAS、状态历史、金额汇总和商户通知激活口径一致。
     *
     * @param operationDO 待推进动作单
     * @param originalRequestDO 原资金动作渠道请求记录
     * @param invokeResultDTO 渠道查询调用结果
     * @param resolution 渠道查询解析出的终态结果
     * @param now 当前处理时间
     * @return true 表示终态推进成功
     */
    private boolean complete(TransactionOperationDO operationDO,
                             TransactionChannelRequestDO originalRequestDO,
                             PaymentChannelInvokeResultDTO invokeResultDTO,
                             ChannelTransactionStatusResolution resolution,
                             LocalDateTime now) {
        boolean completed = matchResultTransactionService.completeByQuery(
                operationDO,
                originalRequestDO,
                invokeResultDTO,
                resolution,
                now);
        if (completed) {
            log.info("渠道查询已确认并推进交易终态, event: CHANNEL_TRANSACTION_MATCH_TERMINAL_COMPLETED, transactionId: {}, targetStatus: {}",
                    operationDO.getTransactionId(), resolution.getTargetStatus());
            ChannelMatchAbnormalService abnormalService = abnormalService();
            if (abnormalService != null) {
                abnormalService.autoResolve(operationDO.getTransactionId(), operationDO.getTransactionDateTime(),
                        originalRequestDO == null ? null : originalRequestDO.getRequestId(), now);
            }
        }
        return completed;
    }

    /**
     * 标记动作单继续等待渠道查询或回调确认。
     *
     * @param operationDO 待更新动作单
     * @param originalRequestDO 原资金动作渠道请求记录，可为空
     * @param now 本次勾兑时间
     * @param invokeResultDTO 本次渠道查询调用上下文，可为空
     * @param reason 勾兑结果摘要
     */
    private void markPending(TransactionOperationDO operationDO,
                             TransactionChannelRequestDO originalRequestDO,
                             LocalDateTime now,
                             PaymentChannelInvokeResultDTO invokeResultDTO,
                             String reason) {
        markPending(operationDO, originalRequestDO, now, invokeResultDTO, reason, null);
    }

    /**
     * 标记动作单继续等待并记录异常摘要。
     * <p>
     * QUERY 异常、响应无法解析、身份缺失或非终态结果都不能证明资金失败，因此只更新勾兑摘要、原请求号和下次查询时间。
     *
     * @param operationDO 待更新动作单
     * @param originalRequestDO 原资金动作渠道请求记录，可为空
     * @param now 本次勾兑时间
     * @param invokeResultDTO 本次渠道查询调用上下文，可为空
     * @param reason 勾兑结果摘要
     * @param failReason 技术异常摘要，可为空
     */
    private void markPending(TransactionOperationDO operationDO,
                             TransactionChannelRequestDO originalRequestDO,
                             LocalDateTime now,
                             PaymentChannelInvokeResultDTO invokeResultDTO,
                             String reason,
                             String failReason) {
        markPending(operationDO,
                originalRequestDO,
                now,
                nextMatchTime(operationDO, now),
                invokeResultDTO,
                reason,
                failReason);
    }

    /**
     * 保存渠道查询仍未终结的结果，并使用指定时间安排后续补偿扫描。
     *
     * @param operationDO       当前 QUERY 动作单
     * @param originalRequestDO 原渠道请求
     * @param now               本次查询时间
     * @param nextMatchTime     下次允许补匹配的时间
     * @param invokeResultDTO   渠道查询结果
     * @param reason            待处理原因编码
     * @param failReason        脱敏失败说明
     */
    private void markPending(TransactionOperationDO operationDO,
                             TransactionChannelRequestDO originalRequestDO,
                             LocalDateTime now,
                             LocalDateTime nextMatchTime,
                             PaymentChannelInvokeResultDTO invokeResultDTO,
                             String reason,
                             String failReason) {
        boolean manualReviewRequired = shouldEscalate(operationDO);
        String matchStatus = manualReviewRequired ? "FAILED" : "PENDING";
        boolean updated = matchResultTransactionService.markPendingByQuery(operationDO,
                originalRequestDO,
                invokeResultDTO,
                matchStatus,
                reason,
                now,
                nextMatchTime,
                failReason);
        if (updated && manualReviewRequired) {
            ChannelMatchAbnormalService abnormalService = abnormalService();
            if (abnormalService != null) {
                String abnormalType = "QUERY_IDENTITY_MISSING".equals(reason)
                        ? ChannelMatchAbnormalTypeEnum.QUERY_IDENTITY_MISSING.getCode()
                        : ChannelMatchAbnormalTypeEnum.QUERY_RESULT_UNKNOWN.getCode();
                abnormalService.recordReviewRequired(operationDO, abnormalType,
                        reason, reason,
                        originalRequestDO == null ? null : originalRequestDO.getRequestId(), now);
            }
        }
    }

    /**
     * 判断勾兑异常是否需要升级处理。
     */
    private boolean shouldEscalate(TransactionOperationDO operationDO) {
        if (!abnormalProperties.isEnabled()) {
            return false;
        }
        int threshold = Math.max(1, abnormalProperties.getReviewRequiredThreshold());
        int currentCount = operationDO == null || operationDO.getChannelMatchCount() == null
                ? 0 : operationDO.getChannelMatchCount();
        return currentCount + 1 >= threshold;
    }

    /**
     * 创建渠道勾兑异常服务测试实例。
     */
    private ChannelMatchAbnormalService abnormalService() {
        return abnormalServiceProvider == null ? null : abnormalServiceProvider.getIfAvailable();
    }

    /**
     * 构造渠道 QUERY 命令。
     * <p>
     * 查询勾兑复用 payment 的渠道调用服务，但交易类型固定为 QUERY，金额和币种只作为渠道查询上下文，
     * 不会创建新的支付动作或重新计算金额。
     *
     * @param operationDO 待查询动作单
     * @return 查询命令
     */
    private PaymentCreateCommandDTO toQueryCommand(TransactionOperationDO operationDO) {
        PaymentCreateCommandDTO commandDTO = new PaymentCreateCommandDTO();
        commandDTO.setMerchantId(operationDO.getMerchantId());
        commandDTO.setMerchantOrderNo(operationDO.getMerchantOrderNo());
        commandDTO.setMerchantOrderId(firstText(operationDO.getMerchantOrderId(), operationDO.getMerchantOperationNo()));
        commandDTO.setTransactionType("QUERY");
        commandDTO.setTransactionDateTime(operationDO.getTransactionDateTime());
        commandDTO.setAmount(operationDO.getTransactionAmount());
        commandDTO.setCurrency(operationDO.getTransactionCurrency());
        commandDTO.setTransactionAmount(operationDO.getTransactionAmount());
        commandDTO.setTransactionCurrency(operationDO.getTransactionCurrency());
        return commandDTO;
    }

    /**
     * 返回首个非空文本。
     */
    private String firstText(String first, String second) {
        return StringUtils.hasText(first) ? first : second;
    }

    /**
     * 恢复原交易动作的渠道路由快照。
     * <p>
     * 勾兑查询必须使用原动作单上的 channel_id、channel_mid_config_id、channel_order_no 和 channel_transaction_id；
     * 不能重新路由，否则渠道配置变更后可能查错 MID，导致误判交易状态。
     *
     * @param operationDO 待查询动作单
     * @return 原渠道调用参数
     */
    private PaymentRouteResultDTO restoreRouteResult(TransactionOperationDO operationDO) {
        PaymentRouteResultDTO frozenRoute = OriginalTransactionRouteResolver.snapshot(null, operationDO);
        if (StringUtils.hasText(operationDO.getChannelRouteSnapshotJson())) {
            return OriginalTransactionRouteResolver.resolveExecutionRoute(
                    paymentChannelRouteService, operationDO, frozenRoute);
        }
        return paymentChannelRouteService.restore(
                operationDO.getChannelCode(),
                operationDO.getChannelId(),
                operationDO.getChannelMidConfigId(),
                operationDO.getChannelTerminalId());
    }

    /**
     * 计算下一次查询时间。
     * <p>
     * 前 12 次按 5 分钟递增，之后降为每 6 小时；超过 48 次后每天查询一次。
     * 未确认资金结果不能按重试次数自动判失败，因此长期交易仍保留自动恢复入口。
     *
     * @param operationDO 待查询动作单
     * @param now 当前处理时间
     * @return 下一次查询时间
     */
    static LocalDateTime nextMatchTime(TransactionOperationDO operationDO, LocalDateTime now) {
        int matchCount = operationDO.getChannelMatchCount() == null ? 0 : operationDO.getChannelMatchCount();
        if (matchCount >= 48) {
            return now.plusHours(24);
        }
        if (matchCount >= 12) {
            return now.plusHours(6);
        }
        long minutes = Math.min(60L, Math.max(1L, matchCount + 1L) * 5L);
        return now.plusMinutes(minutes);
    }

    /**
     * 规范化单次扫描数量。
     *
     * @param limit 外部传入扫描数量
     * @return 限制后的扫描数量
     */
    private int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit <= 0) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "limit must be greater than zero");
        }
        return Math.min(limit, MAX_LIMIT);
    }
}
