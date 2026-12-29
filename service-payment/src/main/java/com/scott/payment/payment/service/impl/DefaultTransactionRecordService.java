package com.scott.payment.payment.service.impl;

import com.scott.payment.channel.payment.dto.request.ChannelPaymentRequest;
import com.scott.payment.channel.payment.dto.request.ChannelRequestReference;
import com.scott.payment.payment.api.internal.dto.TransactionChannelCallbackCommandDTO;
import com.scott.payment.channel.payment.dto.response.ChannelPaymentResponse;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.id.GlobalIdValidator;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.openapi.result.OpenApiMessageAudience;
import com.scott.payment.component.core.openapi.result.OpenApiMessageLocale;
import com.scott.payment.component.core.openapi.result.OpenApiTransactionProjection;
import com.scott.payment.component.core.openapi.result.OpenApiTransactionResultProjector;
import com.scott.payment.component.core.trace.TraceContext;
import com.scott.payment.component.core.util.SensitiveDataMaskUtils;
import com.scott.payment.component.core.util.identity.PaymentOrderNoGenerator;
import com.scott.payment.payment.api.internal.dto.PaymentCreateCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCreateResultDTO;
import com.scott.payment.payment.api.internal.dto.TransactionMerchantApiResponseLogUpdateCommandDTO;
import com.scott.payment.payment.config.MerchantNotificationProperties;
import com.scott.payment.payment.domain.state.PaymentFailureReasonEnum;
import com.scott.payment.payment.domain.refund.RefundRequestSourceEnum;
import com.scott.payment.payment.domain.state.PaymentProcessStageEnum;
import com.scott.payment.payment.domain.state.PaymentRiskDecisionEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionTypeEnum;
import com.scott.payment.payment.entity.TransactionAmountChangeLogDO;
import com.scott.payment.payment.entity.TransactionChannelInteractionLogDO;
import com.scott.payment.payment.entity.TransactionChannelRequestDO;
import com.scott.payment.payment.entity.TransactionFlowEventDO;
import com.scott.payment.payment.entity.TransactionMerchantNotificationDO;
import com.scott.payment.payment.entity.TransactionMerchantApiInteractionLogDO;
import com.scott.payment.payment.entity.TransactionIdempotencyDO;
import com.scott.payment.payment.entity.TransactionLocatorDO;
import com.scott.payment.payment.entity.TransactionOperationDO;
import com.scott.payment.payment.entity.TransactionOrderDO;
import com.scott.payment.payment.entity.TransactionPaymentMethodInfoDO;
import com.scott.payment.payment.entity.TransactionStatusHistoryDO;
import com.scott.payment.payment.mapper.TransactionAmountChangeLogMapper;
import com.scott.payment.payment.mapper.TransactionChannelInteractionLogMapper;
import com.scott.payment.payment.mapper.TransactionChannelRequestMapper;
import com.scott.payment.payment.mapper.TransactionFlowEventMapper;
import com.scott.payment.payment.mapper.TransactionMerchantNotificationMapper;
import com.scott.payment.payment.mapper.TransactionMerchantApiInteractionLogMapper;
import com.scott.payment.payment.mapper.TransactionLocatorMapper;
import com.scott.payment.payment.mapper.TransactionOperationMapper;
import com.scott.payment.payment.mapper.TransactionOrderMapper;
import com.scott.payment.payment.mapper.TransactionPaymentMethodInfoMapper;
import com.scott.payment.payment.mapper.TransactionStatusHistoryMapper;
import com.scott.payment.payment.model.notification.MerchantNotificationPayload;
import com.scott.payment.payment.service.TransactionIdempotencyService;
import com.scott.payment.payment.service.MerchantTransactionSnapshotService;
import com.scott.payment.payment.service.TransactionRecordService;
import com.scott.payment.payment.service.dto.PaymentChannelInvokeResultDTO;
import com.scott.payment.payment.service.dto.PaymentRouteResultDTO;
import com.scott.payment.payment.service.dto.TransactionFollowUpRecordDTO;
import com.scott.payment.payment.support.ProcessorNodeIdentity;
import com.scott.payment.component.db.constant.DataSourceName;
import com.scott.payment.component.db.sharding.TransactionPrimaryRouteScope;
import com.scott.payment.component.db.sharding.TransactionShardingKeyParser;
import com.scott.payment.component.db.sharding.TransactionShardingProperties;
import com.baomidou.dynamic.datasource.annotation.DS;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 持久化支付生命周期主单、交易动作单及其审计事实。
 *
 * <p>同一生命周期内的记录共享真实 {@code transactionDateTime} 作为分片路由键。状态和金额副作用
 * 必须以动作版本 CAS 成功为前提，终态、累计金额、状态历史、通知任务和出站事件由同一结果事务协调，
 * 避免重复回调、查询勾兑或迟到同步响应造成终态覆盖和金额重复累计。</p>
 */
@Service
@Slf4j
public class DefaultTransactionRecordService implements TransactionRecordService {

    /**
     * 节点身份来自进程启动时的显式部署环境，未完成迁移时默认关闭持久化。
     */
    private static final ProcessorNodeIdentity PROCESSOR_NODE_IDENTITY = ProcessorNodeIdentity.fromEnvironment();

    /**
     * 交易生命周期主单逻辑表名。
     */
    private static final String TRANSACTION_ORDER_TABLE = "transaction_order";

    /**
     * 交易动作单逻辑表名。
     */
    private static final String TRANSACTION_OPERATION_TABLE = "transaction_operation";

    /**
     * 交易状态历史逻辑表名。
     */
    private static final String TRANSACTION_STATUS_HISTORY_TABLE = "transaction_status_history";

    /**
     * 渠道请求逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_REQUEST_TABLE = "transaction_channel_request";

    /**
     * 渠道交互日志逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE = "transaction_channel_interaction_log";

    /**
     * 交易流程事件逻辑表名。
     */
    private static final String TRANSACTION_FLOW_EVENT_TABLE = "transaction_flow_event";

    /**
     * 交易金额变动日志逻辑表名。
     */
    private static final String TRANSACTION_AMOUNT_CHANGE_LOG_TABLE = "transaction_amount_change_log";

    /**
     * 交易支付工具摘要逻辑表名。
     */
    private static final String TRANSACTION_PAYMENT_METHOD_INFO_TABLE = "transaction_payment_method_info";

    /**
     * 商户通知任务逻辑表名。
     */
    private static final String TRANSACTION_MERCHANT_NOTIFICATION_TABLE = "transaction_merchant_notification";

    /**
     * 商户 OpenAPI 交互日志逻辑表名。
     */
    private static final String TRANSACTION_MERCHANT_API_INTERACTION_LOG_TABLE = "transaction_merchant_api_interaction_log";

    /**
     * 状态历史编号前缀。
     */
    private static final String STATUS_HISTORY_PREFIX = "TSH";

    /**
     * 流程事件编号前缀。
     */
    private static final String FLOW_EVENT_PREFIX = "TFE";

    /**
     * 渠道交互日志编号前缀。
     */
    private static final String CHANNEL_INTERACTION_LOG_PREFIX = "CIL";

    /**
     * 金额变动编号前缀。
     */
    private static final String AMOUNT_CHANGE_PREFIX = "TAC";

    /**
     * 支付工具摘要编号前缀。
     */
    private static final String PAYMENT_INFO_PREFIX = "TPM";

    /**
     * 商户通知任务编号前缀。
     */
    private static final String MERCHANT_NOTIFICATION_PREFIX = "TMN";

    /**
     * 商户 OpenAPI 交互日志编号前缀。
     */
    private static final String MERCHANT_API_LOG_PREFIX = "MAL";

    /**
     * 渠道适配器生成真实 HTTP 请求后写入请求扩展的 HTTP 方法。
     */
    private static final String RAW_HTTP_METHOD = "httpMethod";

    /**
     * 渠道适配器写入的脱敏请求头扩展键；授权凭证、签名和 Cookie 不得以明文进入该字段。
     */
    private static final String RAW_REQUEST_HEADER_JSON_MASKED = "requestHeaderJsonMasked";

    /**
     * 渠道适配器写入的脱敏请求体扩展键；PAN、CVV、密钥和完整认证数据禁止持久化。
     */
    private static final String RAW_REQUEST_BODY_JSON_MASKED = "requestBodyJsonMasked";

    /**
     * 渠道适配器写入的脱敏响应头扩展键；只保存排障需要的最小头部集合。
     */
    private static final String RAW_RESPONSE_HEADER_JSON_MASKED = "responseHeaderJsonMasked";

    /**
     * 渠道适配器写入的脱敏响应体扩展键；原始敏感载荷不得作为审计日志保存。
     */
    private static final String RAW_RESPONSE_BODY_JSON_MASKED = "responseBodyJsonMasked";

    /**
     * 脱敏请求地址扩展键；查询参数中的令牌、签名和客户标识必须在进入持久层前移除。
     */
    private static final String RAW_REQUEST_URL_MASKED = "requestUrlMasked";

    /**
     * 首次类交易动作序号。
     */
    private static final int INITIAL_OPERATION_SEQUENCE = 1;

    /**
     * 初始版本号。
     */
    private static final int INITIAL_VERSION = 0;

    /**
     * 未删除标识。
     */
    private static final int NOT_DELETED = 0;

    /**
     * 未启用标识。
     */
    private static final int DISABLED = 0;

    /**
     * 已启用标识。
     */
    private static final int ENABLED = 1;

    /**
     * 默认卡交易支付方式。
     */
    private static final String DEFAULT_PAYMENT_METHOD = "BANK_CARD";

    /**
     * 默认交易业务时区。
     */
    private static final String DEFAULT_TIME_ZONE = "Asia/Shanghai";

    /**
     * 未结算状态。
     */
    private static final String NOT_SETTLED = "NOT_SETTLED";

    /**
     * 未对账状态。
     */
    private static final String NOT_RECONCILED = "NOT_RECONCILED";

    /**
     * 未入账状态。
     */
    private static final String NOT_ACCOUNTED = "NOT_ACCOUNTED";

    /**
     * 当前不需要渠道勾兑。
     */
    private static final String CHANNEL_MATCH_NOT_REQUIRED = "NOT_REQUIRED";

    /**
     * 等待渠道查询勾兑确认。
     */
    private static final String CHANNEL_MATCH_PENDING = "PENDING";

    /**
     * 渠道查询或回调已确认最终结果。
     */
    private static final String CHANNEL_MATCH_MATCHED = "MATCHED";

    /**
     * 初始商户通知任务状态。
     */
    private static final String NOTIFY_STATUS_INIT = "INIT";

    /**
     * 状态对象：订单。
     */
    private static final String STATUS_OBJECT_ORDER = "ORDER";

    /**
     * 状态对象：动作。
     */
    private static final String STATUS_OBJECT_OPERATION = "OPERATION";

    /**
     * API 触发状态变化。
     */
    private static final String TRIGGER_TYPE_API = "API";

    /**
     * 渠道回调触发状态变化。
     */
    private static final String TRIGGER_TYPE_CHANNEL_CALLBACK = "CHANNEL_CALLBACK";

    /**
     * 退款审批拒绝或过期触发类型。
     */
    private static final String TRIGGER_TYPE_REFUND_APPROVAL = "REFUND_APPROVAL";

    /**
     * 状态流转成功。
     */
    private static final String TRANSITION_SUCCESS = "SUCCESS";

    /**
     * 状态流转被忽略。
     */
    private static final String TRANSITION_IGNORED = "IGNORED";

    /**
     * 交易生命周期主单 Mapper。
     */
    private final TransactionOrderMapper transactionOrderMapper;

    /**
     * 交易动作单 Mapper。
     */
    private final TransactionOperationMapper transactionOperationMapper;

    /**
     * 状态历史 Mapper。
     */
    private final TransactionStatusHistoryMapper transactionStatusHistoryMapper;

    /**
     * 渠道请求 Mapper。
     */
    private final TransactionChannelRequestMapper transactionChannelRequestMapper;

    /**
     * 渠道交互日志 Mapper。
     */
    private final TransactionChannelInteractionLogMapper transactionChannelInteractionLogMapper;

    /**
     * 交易流程事件 Mapper。
     */
    private final TransactionFlowEventMapper transactionFlowEventMapper;

    /**
     * 金额变动日志 Mapper。
     */
    private final TransactionAmountChangeLogMapper transactionAmountChangeLogMapper;

    /**
     * 商户通知任务 Mapper。
     */
    private final TransactionMerchantNotificationMapper transactionMerchantNotificationMapper;

    /**
     * 商户 OpenAPI 交互日志 Mapper。
     */
    private final TransactionMerchantApiInteractionLogMapper transactionMerchantApiInteractionLogMapper;

    /**
     * 支付工具摘要 Mapper。
     */
    private final TransactionPaymentMethodInfoMapper transactionPaymentMethodInfoMapper;

    /**
     * 非分表交易定位 Mapper，为商户后续动作保存可验证的分片路由索引。
     */
    private final TransactionLocatorMapper transactionLocatorMapper;

    /**
     * 首次交易商户可见快照服务，与主单、动作单共享本地事务。
     */
    private final MerchantTransactionSnapshotService merchantTransactionSnapshotService;

    /**
     * 交易分表键解析器。
     */
    private final TransactionShardingKeyParser transactionShardingKeyParser;

    /**
     * 已验证逻辑节点与查询边界配置。
     */
    private final TransactionShardingProperties transactionShardingProperties;

    /**
     * 商户通知重试策略；在任务创建时固化到交易通知记录。
     */
    private final MerchantNotificationProperties merchantNotificationProperties;

    /**
     * 首次交易请求幂等和商户订单流守卫状态同步服务。
     */
    private final TransactionIdempotencyService transactionIdempotencyService;

    /**
     * 终态通知首次五秒延时事件调度服务。
     */
    private final MerchantNotificationInitialDeliveryService merchantNotificationInitialDeliveryService;

    /**
     * 创建交易事实记录服务默认实现。
     *
     * @param transactionOrderMapper         交易生命周期主单 Mapper
     * @param transactionOperationMapper     交易动作单 Mapper
     * @param transactionStatusHistoryMapper 状态历史 Mapper
     * @param transactionChannelRequestMapper        渠道请求 Mapper
     * @param transactionChannelInteractionLogMapper 渠道交互日志 Mapper
     * @param transactionFlowEventMapper             交易流程事件 Mapper
     * @param transactionAmountChangeLogMapper       金额变动日志 Mapper
     * @param transactionMerchantNotificationMapper  商户通知任务 Mapper
     * @param transactionMerchantApiInteractionLogMapper 商户 OpenAPI 交互日志 Mapper
     * @param transactionPaymentMethodInfoMapper     支付工具摘要 Mapper
     * @param transactionLocatorMapper               非分表交易定位 Mapper
     * @param merchantTransactionSnapshotService     商户可见交易快照服务
     * @param transactionShardingKeyParser           交易分表键解析器
     * @param transactionShardingProperties          已验证逻辑节点配置
     * @param merchantNotificationProperties         商户通知重试策略
     */
    @Autowired
    public DefaultTransactionRecordService(TransactionOrderMapper transactionOrderMapper,
                                           TransactionOperationMapper transactionOperationMapper,
                                           TransactionStatusHistoryMapper transactionStatusHistoryMapper,
                                           TransactionChannelRequestMapper transactionChannelRequestMapper,
                                           TransactionChannelInteractionLogMapper transactionChannelInteractionLogMapper,
                                           TransactionFlowEventMapper transactionFlowEventMapper,
                                           TransactionAmountChangeLogMapper transactionAmountChangeLogMapper,
                                           TransactionMerchantNotificationMapper transactionMerchantNotificationMapper,
                                           TransactionMerchantApiInteractionLogMapper transactionMerchantApiInteractionLogMapper,
                                           TransactionPaymentMethodInfoMapper transactionPaymentMethodInfoMapper,
                                           TransactionLocatorMapper transactionLocatorMapper,
                                           MerchantTransactionSnapshotService merchantTransactionSnapshotService,
                                           TransactionShardingKeyParser transactionShardingKeyParser,
                                           TransactionShardingProperties transactionShardingProperties,
                                           MerchantNotificationProperties merchantNotificationProperties,
                                           TransactionIdempotencyService transactionIdempotencyService,
                                           MerchantNotificationInitialDeliveryService merchantNotificationInitialDeliveryService) {
        this.transactionOrderMapper = transactionOrderMapper;
        this.transactionOperationMapper = transactionOperationMapper;
        this.transactionStatusHistoryMapper = transactionStatusHistoryMapper;
        this.transactionChannelRequestMapper = transactionChannelRequestMapper;
        this.transactionChannelInteractionLogMapper = transactionChannelInteractionLogMapper;
        this.transactionFlowEventMapper = transactionFlowEventMapper;
        this.transactionAmountChangeLogMapper = transactionAmountChangeLogMapper;
        this.transactionMerchantNotificationMapper = transactionMerchantNotificationMapper;
        this.transactionMerchantApiInteractionLogMapper = transactionMerchantApiInteractionLogMapper;
        this.transactionPaymentMethodInfoMapper = transactionPaymentMethodInfoMapper;
        this.transactionLocatorMapper = transactionLocatorMapper;
        this.merchantTransactionSnapshotService = merchantTransactionSnapshotService;
        this.transactionShardingKeyParser = transactionShardingKeyParser;
        this.transactionShardingProperties = transactionShardingProperties;
        this.merchantNotificationProperties = merchantNotificationProperties;
        this.transactionIdempotencyService = transactionIdempotencyService;
        this.merchantNotificationInitialDeliveryService = merchantNotificationInitialDeliveryService;
    }

    /**
     * 测试构造入口，使用与生产默认值一致的有界通知策略。
     */
    DefaultTransactionRecordService(TransactionOrderMapper transactionOrderMapper,
                                    TransactionOperationMapper transactionOperationMapper,
                                    TransactionStatusHistoryMapper transactionStatusHistoryMapper,
                                    TransactionChannelRequestMapper transactionChannelRequestMapper,
                                    TransactionChannelInteractionLogMapper transactionChannelInteractionLogMapper,
                                    TransactionFlowEventMapper transactionFlowEventMapper,
                                    TransactionAmountChangeLogMapper transactionAmountChangeLogMapper,
                                    TransactionMerchantNotificationMapper transactionMerchantNotificationMapper,
                                    TransactionMerchantApiInteractionLogMapper transactionMerchantApiInteractionLogMapper,
                                    TransactionPaymentMethodInfoMapper transactionPaymentMethodInfoMapper,
                                    TransactionShardingKeyParser transactionShardingKeyParser,
                                    TransactionShardingProperties transactionShardingProperties) {
        this(transactionOrderMapper,
                transactionOperationMapper,
                transactionStatusHistoryMapper,
                transactionChannelRequestMapper,
                transactionChannelInteractionLogMapper,
                transactionFlowEventMapper,
                transactionAmountChangeLogMapper,
                transactionMerchantNotificationMapper,
                transactionMerchantApiInteractionLogMapper,
                transactionPaymentMethodInfoMapper,
                null,
                transactionShardingKeyParser,
                transactionShardingProperties);
    }

    /**
     * 测试构造入口，可显式验证固定表定位记录与交易事实同批写入。
     */
    DefaultTransactionRecordService(TransactionOrderMapper transactionOrderMapper,
                                    TransactionOperationMapper transactionOperationMapper,
                                    TransactionStatusHistoryMapper transactionStatusHistoryMapper,
                                    TransactionChannelRequestMapper transactionChannelRequestMapper,
                                    TransactionChannelInteractionLogMapper transactionChannelInteractionLogMapper,
                                    TransactionFlowEventMapper transactionFlowEventMapper,
                                    TransactionAmountChangeLogMapper transactionAmountChangeLogMapper,
                                    TransactionMerchantNotificationMapper transactionMerchantNotificationMapper,
                                    TransactionMerchantApiInteractionLogMapper transactionMerchantApiInteractionLogMapper,
                                    TransactionPaymentMethodInfoMapper transactionPaymentMethodInfoMapper,
                                    TransactionLocatorMapper transactionLocatorMapper,
                                    TransactionShardingKeyParser transactionShardingKeyParser,
                                    TransactionShardingProperties transactionShardingProperties) {
        this(transactionOrderMapper,
                transactionOperationMapper,
                transactionStatusHistoryMapper,
                transactionChannelRequestMapper,
                transactionChannelInteractionLogMapper,
                transactionFlowEventMapper,
                transactionAmountChangeLogMapper,
                transactionMerchantNotificationMapper,
                transactionMerchantApiInteractionLogMapper,
                transactionPaymentMethodInfoMapper,
                transactionLocatorMapper,
                null,
                transactionShardingKeyParser,
                transactionShardingProperties,
                new MerchantNotificationProperties(),
                null,
                null);
    }

    /**
     * 记录首次类交易事实。
     *
     * @param commandDTO       创建交易命令
     * @param routeResultDTO   渠道路由结果
     * @param channelInvokeResultDTO 渠道调用结果
     * @param resultDTO        交易结果
     * @param riskDecisionEnum 内风控决策
     * @param currencyExponent 交易币种默认小数位
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public void recordInitialTransaction(PaymentCreateCommandDTO commandDTO,
                                         PaymentRouteResultDTO routeResultDTO,
                                         PaymentChannelInvokeResultDTO channelInvokeResultDTO,
                                         PaymentCreateResultDTO resultDTO,
                                         PaymentRiskDecisionEnum riskDecisionEnum,
                                         int currencyExponent) {
        validate(commandDTO, resultDTO);
        LocalDateTime now = LocalDateTime.now();
        ChannelPaymentResponse channelResponse = channelInvokeResultDTO == null ? null : channelInvokeResultDTO.getChannelResponse();
        TransactionOrderDO orderDO = buildOrder(commandDTO, routeResultDTO, channelInvokeResultDTO, channelResponse,
                resultDTO, riskDecisionEnum, currencyExponent, now);
        TransactionOperationDO operationDO = buildOperation(commandDTO, routeResultDTO, channelInvokeResultDTO,
                channelResponse, resultDTO, currencyExponent, now);
        boolean walletSimulation = CheckoutWalletSimulationService.isSimulationOrder(
                operationDO.getChannelCode(), operationDO.getChannelOrderNo());
        if (walletSimulation) {
            orderDO.setChannelMatchStatus(CHANNEL_MATCH_NOT_REQUIRED);
            operationDO.setChannelMatchStatus(CHANNEL_MATCH_NOT_REQUIRED);
        }
        TransactionStatusHistoryDO orderHistoryDO = buildStatusHistory(commandDTO, resultDTO, STATUS_OBJECT_ORDER, commandDTO.getTransactionDateTime(), now);
        TransactionStatusHistoryDO operationHistoryDO = buildStatusHistory(commandDTO, resultDTO, STATUS_OBJECT_OPERATION, commandDTO.getTransactionDateTime(), now);

        int orderRows = transactionOrderMapper.insert(orderDO);
        int operationRows = transactionOperationMapper.insert(operationDO);
        int locatorRows = insertTransactionLocator(operationDO, resultDTO.getTransactionId(),
                commandDTO.getTransactionDateTime(), now);
        if (merchantTransactionSnapshotService != null) {
            merchantTransactionSnapshotService.recordInitialSnapshots(commandDTO, resultDTO, now);
        }
        int orderHistoryRows = transactionStatusHistoryMapper.insertLogical(orderHistoryDO);
        int operationHistoryRows = transactionStatusHistoryMapper.insertLogical(operationHistoryDO);
        log.info("支付首次交易本地准备已提交, event: PAYMENT_LOCAL_PREPARE_COMMIT, stage: LOCAL_PREPARE, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, transactionType: {}, paymentMethod: {}, currency: {}, amount: {}, channelCode: {}, channelMidId: {}, platformStatus: {}, logicalTable: {}, affectedRows: {}, statusBefore: {}, statusAfter: {}",
                TraceContext.getTraceId(),
                commandDTO.getMerchantId(),
                commandDTO.getMerchantOrderNo(),
                resultDTO.getTransactionId(),
                resultDTO.getOperationId(),
                resultDTO.getTransactionType(),
                commandDTO.getPaymentMethod(),
                resultDTO.getCurrency(),
                resultDTO.getAmount(),
                routeResultDTO == null ? null : routeResultDTO.getChannelCode(),
                routeResultDTO == null ? null : routeResultDTO.getMidConfigId(),
                resultDTO.getStatus(),
                TRANSACTION_ORDER_TABLE + "," + TRANSACTION_OPERATION_TABLE + "," + TRANSACTION_STATUS_HISTORY_TABLE,
                orderRows + operationRows + locatorRows + orderHistoryRows + operationHistoryRows,
                null,
                resultDTO.getStatus());
        recordChannelAudit(commandDTO, routeResultDTO, channelInvokeResultDTO, resultDTO, now);
        recordPaymentMethodInfo(commandDTO, resultDTO, resultDTO.getOperationId(), resultDTO.getTransactionId(),
                commandDTO.getTransactionDateTime(), now);
        recordFlowEvents(commandDTO, routeResultDTO, channelInvokeResultDTO, resultDTO, riskDecisionEnum, now);
        recordMerchantApiInteraction(commandDTO, resultDTO, now);
        recordMerchantNotificationIfNeeded(commandDTO, resultDTO, now);
    }

    /**
     * 记录首次类交易渠道同步结果。
     *
     * @param commandDTO       创建交易命令
     * @param routeResultDTO   渠道路由结果
     * @param channelInvokeResultDTO 渠道调用结果
     * @param resultDTO        渠道映射后的平台结果
     * @param riskDecisionEnum 内风控决策
     * @param currencyExponent 交易币种默认小数位
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public void completeInitialChannelResult(PaymentCreateCommandDTO commandDTO,
                                             PaymentRouteResultDTO routeResultDTO,
                                             PaymentChannelInvokeResultDTO channelInvokeResultDTO,
                                             PaymentCreateResultDTO resultDTO,
                                             PaymentRiskDecisionEnum riskDecisionEnum,
                                             int currencyExponent) {
        completeInitialChannelResultAndReport(
                commandDTO,
                routeResultDTO,
                channelInvokeResultDTO,
                resultDTO,
                riskDecisionEnum,
                currencyExponent);
    }

    /**
     * 持久化首次交易渠道结果并返回状态是否真正发生变化。
     *
     * <p>先读取已准备的订单和动作事实，再通过 CAS 推进状态并写渠道请求、支付工具、
     * 风控、商户交互和通知记录；重复或迟到结果不能覆盖既有终态。</p>
     *
     * @return true 表示动作状态由本次结果成功推进
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean completeInitialChannelResultAndReport(
            PaymentCreateCommandDTO commandDTO,
            PaymentRouteResultDTO routeResultDTO,
            PaymentChannelInvokeResultDTO channelInvokeResultDTO,
            PaymentCreateResultDTO resultDTO,
            PaymentRiskDecisionEnum riskDecisionEnum,
            int currencyExponent) {
        validate(commandDTO, resultDTO);
        if (channelInvokeResultDTO == null || channelInvokeResultDTO.getChannelRequest() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        TransactionOperationDO operationDO = findSourceOperationByTransactionIdPrimary(
                resultDTO.getTransactionId(), commandDTO.getTransactionDateTime());
        TransactionOrderDO orderDO = findOrderPrimary(
                commandDTO.getTransactionDateTime(), resultDTO.getOperationId());
        if (operationDO == null || orderDO == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        LocalDateTime now = LocalDateTime.now();
        // 终态检查先快速拒绝已完成动作；真正的并发保护仍由下面带版本条件的更新承担。
        if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(operationDO.getTransactionStatus())
                || PaymentTransactionStatusEnum.FAILED.getCode().equals(operationDO.getTransactionStatus())) {
            recordCallbackStatusHistory(operationDO, channelInvokeResultDTO.getRequestId(), resultDTO.getStatus(), TRANSITION_IGNORED,
                    "operation is already terminal or state has changed");
            return false;
        }
        updateInitialChannelRequest(commandDTO, routeResultDTO, channelInvokeResultDTO, resultDTO, now);
        boolean statusChanged = isTerminal(resultDTO)
                ? completeInitialTerminalStatus(operationDO, orderDO, channelInvokeResultDTO, resultDTO)
                : updateInitialNonTerminalStatus(operationDO, channelInvokeResultDTO, resultDTO, now);
        if (statusChanged) {
            updateOperationChannelIdentity(operationDO, channelInvokeResultDTO);
        }
        if (!statusChanged) {
            recordCallbackStatusHistory(operationDO, channelInvokeResultDTO.getRequestId(), resultDTO.getStatus(), TRANSITION_IGNORED,
                    "operation is already terminal or state has changed");
            return false;
        }
        insertCallbackStateAndFlow(
                mergeOperationResult(operationDO, channelInvokeResultDTO, resultDTO),
                orderDO,
                channelInvokeResultDTO.getRequestId(),
                resultDTO.getStatus(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonMessage(),
                isTerminal(resultDTO),
                now);
        if (isTerminal(resultDTO)) {
            String walletMethod = CheckoutWalletSimulationService.isSimulationOrder(
                    operationDO.getChannelCode(), operationDO.getChannelOrderNo()) ? commandDTO.getPaymentMethod() : null;
            activateMerchantNotification(operationDO, resultDTO.getStatus(), resultDTO.getFailReasonCode(),
                    resultDTO.getFailReasonMessage(), now, walletMethod);
        }
        updateMerchantApiFinalResult(commandDTO, resultDTO, now);
        synchronizeTerminalIdempotencyStatus(resultDTO.getTransactionId(), resultDTO.getStatus());
        return true;
    }

    /**
     * 通过数据库状态抢占保证一次已准备交易只会发起一次外部资金请求。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean claimInitialChannelSubmission(String requestId, LocalDateTime transactionDateTime) {
        if (!StringUtils.hasText(requestId) || transactionDateTime == null) {
            return false;
        }
        return transactionChannelRequestMapper.claimSubmissionLogical(
                requestId, transactionDateTime, LocalDateTime.now()) == 1;
    }

    /**
     * 通过 INIT 状态抢占 3DS 等渠道调用前失败收敛。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean claimInitialPreChannelFailure(String requestId, LocalDateTime transactionDateTime) {
        if (!StringUtils.hasText(requestId) || transactionDateTime == null) {
            return false;
        }
        return transactionChannelRequestMapper.claimPreChannelFailureLogical(
                requestId, transactionDateTime, LocalDateTime.now()) == 1;
    }

    /**
     * 更新通用交易支付工具表中的 3DS 使用标识，不依赖收银台过程表。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public int markThreeDsIndicator(String transactionId,
                                    LocalDateTime transactionDateTime,
                                    String indicator) {
        if (!StringUtils.hasText(transactionId)
                || transactionDateTime == null
                || !StringUtils.hasText(indicator)) {
            return 0;
        }
        return transactionPaymentMethodInfoMapper.updateThreeDsIndicator(
                transactionId, transactionDateTime, indicator.trim(), LocalDateTime.now());
    }

    /**
     * 按原交易业务时间和 operation_id 定位交易生命周期主单。
     *
     * @param transactionDateTime 原交易业务时间
     * @param operationId         平台内部生命周期关联标识
     * @return 交易生命周期主单
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOrderDO findOrder(LocalDateTime transactionDateTime, String operationId) {
        if (transactionDateTime == null || !StringUtils.hasText(operationId)) {
            throw new ServiceException(ApiResultEnum.PARAM_MISSING.getCode(), "transaction_date_time and operation_id are required");
        }
        return transactionOrderMapper.selectByOperationId(operationId, transactionDateTime);
    }

    /**
     * 在主库路由作用域内读取状态推进前或 CAS 冲突后的生命周期资金汇总。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOrderDO findOrderPrimary(LocalDateTime transactionDateTime, String operationId) {
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            if (transactionDateTime == null || !StringUtils.hasText(operationId)) {
                throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
            }
            TransactionOrderDO orderDO = transactionOrderMapper.selectByOperationId(
                    operationId, transactionDateTime);
            if (orderDO == null) {
                throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
            }
            return orderDO;
        }
    }

    /**
     * 按平台交易号和精确分片时间查询单笔支付工具摘要。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionPaymentMethodInfoDO findPaymentMethodInfo(
            String transactionId,
            LocalDateTime transactionDateTime) {
        if (!StringUtils.hasText(transactionId) || transactionDateTime == null) {
            return null;
        }
        return transactionPaymentMethodInfoMapper.selectByTransactionId(transactionId, transactionDateTime);
    }

    /**
     * 批量查询交易动作对应的支付工具摘要，并以平台交易号建立索引。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public Map<String, TransactionPaymentMethodInfoDO> findPaymentMethodInfos(
            List<TransactionOperationDO> operations) {
        if (operations == null || operations.isEmpty()) {
            return Map.of();
        }
        Map<String, TransactionPaymentMethodInfoDO> result = new LinkedHashMap<>();
        operations.stream()
                .filter(Objects::nonNull)
                .filter(operation -> StringUtils.hasText(operation.getOperationId()))
                .collect(Collectors.groupingBy(TransactionOperationDO::getOperationId))
                .forEach((operationId, lifecycleOperations) -> {
                    LocalDateTime beginTime = lifecycleOperations.stream()
                            .map(TransactionOperationDO::getTransactionDateTime)
                            .filter(Objects::nonNull)
                            .min(LocalDateTime::compareTo)
                            .orElse(null);
                    LocalDateTime maxTime = lifecycleOperations.stream()
                            .map(TransactionOperationDO::getTransactionDateTime)
                            .filter(Objects::nonNull)
                            .max(LocalDateTime::compareTo)
                            .orElse(null);
                    if (beginTime == null || maxTime == null) {
                        return;
                    }
                    transactionPaymentMethodInfoMapper.selectByOperationId(
                                    operationId, beginTime, maxTime.plusSeconds(1L))
                            .forEach(info -> {
                                if (StringUtils.hasText(info.getTransactionId())) {
                                    result.put(info.getTransactionId(), info);
                                }
                            });
                });
        return result;
    }

    /**
     * 按 operation_id 锁定交易生命周期主单。
     *
     * @param transactionDateTime 原交易业务时间
     * @param operationId         平台内部生命周期关联标识
     * @return 加锁后的交易生命周期主单
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOrderDO lockOrder(LocalDateTime transactionDateTime, String operationId) {
        if (transactionDateTime == null || !StringUtils.hasText(operationId)) {
            throw new ServiceException(ApiResultEnum.PARAM_MISSING.getCode(), "transaction_date_time and operation_id are required");
        }
        TransactionOrderDO orderDO = transactionOrderMapper.selectByOperationIdForUpdate(
                operationId, transactionDateTime);
        if (orderDO == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        return orderDO;
    }

    /**
     * 按平台当前交易 ID 定位原交易生命周期主单。
     *
     * @param sourceTransactionId 原平台交易 ID
     * @return 原交易生命周期主单
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOrderDO findSourceOrderByTransactionId(String sourceTransactionId) {
        TransactionOperationDO sourceOperationDO = findSourceOperationByTransactionId(sourceTransactionId);
        if (sourceOperationDO == null || !StringUtils.hasText(sourceOperationDO.getOperationId())) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        LocalDateTime orderTransactionDateTime = parseOperationDateTime(sourceOperationDO.getOperationId());
        if (orderTransactionDateTime == null) {
            orderTransactionDateTime = sourceOperationDO.getTransactionDateTime();
        }
        TransactionOrderDO sourceOrderDO = findOrder(orderTransactionDateTime, sourceOperationDO.getOperationId());
        if (sourceOrderDO == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        return sourceOrderDO;
    }

    /**
     * 使用显式动作时间和根主单时间定位生命周期，支付热链路不得从平台编号恢复分片时间。
     *
     * @param sourceTransactionId       源平台交易 ID
     * @param sourceTransactionDateTime 源动作单分片时间
     * @param rootTransactionDateTime   生命周期根主单分片时间
     * @return 原交易生命周期主单
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOrderDO findSourceOrderByTransactionId(String sourceTransactionId,
                                                             LocalDateTime sourceTransactionDateTime,
                                                             LocalDateTime rootTransactionDateTime) {
        TransactionOperationDO sourceOperationDO = findSourceOperationByTransactionId(
                sourceTransactionId, sourceTransactionDateTime);
        if (!StringUtils.hasText(sourceOperationDO.getOperationId()) || rootTransactionDateTime == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        TransactionOrderDO sourceOrderDO = findOrder(rootTransactionDateTime, sourceOperationDO.getOperationId());
        if (sourceOrderDO == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        return sourceOrderDO;
    }

    /**
     * 按平台当前交易 ID 定位原交易动作单。
     *
     * @param sourceTransactionId 原平台交易 ID
     * @return 原交易动作单
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOperationDO findSourceOperationByTransactionId(String sourceTransactionId) {
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            return findSourceOperationByTransactionId(sourceTransactionId,
                    resolveSourceTransactionDateTime(sourceTransactionId));
        }
    }

    /**
     * 使用调用链中冻结的原始分片时间定位动作单，避免交易号时间精度低于数据库时间而误报订单不存在。
     *
     * @param sourceTransactionId       平台交易 ID
     * @param sourceTransactionDateTime 原始交易分片时间
     * @return 原交易动作单
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOperationDO findSourceOperationByTransactionId(
            String sourceTransactionId,
            LocalDateTime sourceTransactionDateTime) {
        if (sourceTransactionDateTime == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        TransactionOperationDO sourceOperationDO = transactionOperationMapper.selectByTransactionId(
                sourceTransactionId, sourceTransactionDateTime);
        if (sourceOperationDO == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        return sourceOperationDO;
    }

    /**
     * 在主库路由作用域内读取状态推进前或 CAS 冲突后的当前动作事实，作用域关闭时必须清理线程 Hint。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOperationDO findSourceOperationByTransactionIdPrimary(
            String sourceTransactionId,
            LocalDateTime sourceTransactionDateTime) {
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            if (sourceTransactionDateTime == null) {
                throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
            }
            TransactionOperationDO operationDO = transactionOperationMapper.selectByTransactionId(
                    sourceTransactionId, sourceTransactionDateTime);
            if (operationDO == null) {
                throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
            }
            return operationDO;
        }
    }

    /**
     * 按商户订单号查询交易动作单。
     *
     * @param merchantId      平台商户号
     * @param merchantOrderNo 商户订单号
     * @param transactionId   平台交易 ID，可为空
     * @return 交易动作单列表
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> findOperationsByMerchantOrder(String merchantId,
                                                                      String merchantOrderNo,
                                                                      String transactionId,
                                                                      LocalDateTime transactionDateTime,
                                                                      LocalDateTime rootTransactionDateTime) {
        if (!StringUtils.hasText(merchantId)
                || !StringUtils.hasText(merchantOrderNo)
                || transactionDateTime == null
                || rootTransactionDateTime == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        if (StringUtils.hasText(transactionId)) {
            LocalDateTime quarterBegin = quarterBegin(transactionDateTime);
            return transactionOperationMapper.selectByMerchantOrder(
                    merchantId, merchantOrderNo, transactionId, quarterBegin, quarterBegin.plusMonths(3));
        }
        LocalDateTime now = LocalDateTime.now();
        return transactionOperationMapper.selectByMerchantOrder(
                merchantId, merchantOrderNo, transactionId, logicalBegin(rootTransactionDateTime), exclusiveEnd(now));
    }

    /**
     * 按生命周期关联标识查询全部动作事实。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> findOperationsByOperationId(String operationId,
                                                                    LocalDateTime beginTime,
                                                                    LocalDateTime endTime) {
        if (!StringUtils.hasText(operationId) || beginTime == null || endTime == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        return transactionOperationMapper.selectByOperationId(
                operationId, logicalBegin(beginTime), exclusiveEnd(endTime));
    }

    /**
     * 按商户订单号查询首次起点动作单。
     * <p>
     * 首次起点动作可能分布在历史季度分表，必须按当前分表规则从最小可查表扫描到当前表；调用方只用于创建前互斥校验，
     * 结果集规模受 merchant_id + merchant_order_no + transaction_type 条件约束。
     *
     * @param merchantId      平台商户号
     * @param merchantOrderNo 商户订单号
     * @return 首次起点动作单列表
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> findInitialOperationsByMerchantOrder(String merchantId, String merchantOrderNo) {
        if (!StringUtils.hasText(merchantId) || !StringUtils.hasText(merchantOrderNo)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime now = LocalDateTime.now();
        return transactionOperationMapper.selectInitialByMerchantOrder(
                merchantId, merchantOrderNo, logicalBegin(null), exclusiveEnd(now));
    }

    /**
     * 查询同一授权生命周期下未恢复为明确结果的 Capture 动作。
     *
     * @param merchantId          平台商户号
     * @param operationId         平台内部生命周期关联标识
     * @param sourceTransactionId 原授权或预授权平台交易 ID
     * @param beginTime           查询开始时间
     * @param endTime             查询结束时间
     * @return 未终态 Capture 动作列表
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> findNonTerminalCaptures(String merchantId,
                                                                String operationId,
                                                                String sourceTransactionId,
                                                                LocalDateTime beginTime,
                                                                LocalDateTime endTime) {
        if (!StringUtils.hasText(merchantId)
                || !StringUtils.hasText(operationId)
                || !StringUtils.hasText(sourceTransactionId)
                || beginTime == null
                || endTime == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        return transactionOperationMapper.selectNonTerminalCaptures(
                merchantId, operationId, sourceTransactionId, logicalBegin(beginTime), exclusiveEnd(endTime));
    }

    /**
     * 查询同一交易生命周期下未恢复为明确结果的 Refund 动作。
     *
     * @param merchantId  平台商户号
     * @param operationId 平台内部生命周期关联标识
     * @param beginTime   查询开始时间
     * @param endTime     查询结束时间
     * @return 未终态 Refund 动作列表
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> findNonTerminalRefunds(String merchantId,
                                                               String operationId,
                                                               LocalDateTime beginTime,
                                                               LocalDateTime endTime) {
        if (!StringUtils.hasText(merchantId)
                || !StringUtils.hasText(operationId)
                || beginTime == null
                || endTime == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        return transactionOperationMapper.selectNonTerminalRefunds(
                merchantId, operationId, logicalBegin(beginTime), exclusiveEnd(endTime));
    }

    /**
     * 查询同一交易生命周期下未恢复为明确结果的 Void 动作。
     *
     * @param merchantId  平台商户号
     * @param operationId 平台内部生命周期关联标识
     * @param beginTime   查询开始时间
     * @param endTime     查询结束时间
     * @return 未终态 Void 动作列表
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> findNonTerminalVoids(String merchantId,
                                                             String operationId,
                                                             LocalDateTime beginTime,
                                                             LocalDateTime endTime) {
        if (!StringUtils.hasText(merchantId)
                || !StringUtils.hasText(operationId)
                || beginTime == null
                || endTime == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        return transactionOperationMapper.selectNonTerminalVoids(
                merchantId, operationId, logicalBegin(beginTime), exclusiveEnd(endTime));
    }

    /**
     * 查询同一授权生命周期下未恢复为明确结果的 Incremental Authorization 动作。
     *
     * @param merchantId  平台商户号
     * @param operationId 平台内部生命周期关联标识
     * @param beginTime   查询开始时间
     * @param endTime     查询结束时间
     * @return 未终态 Incremental Authorization 动作列表
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> findNonTerminalIncrementalAuthorizations(String merchantId,
                                                                                 String operationId,
                                                                                 LocalDateTime beginTime,
                                                                                 LocalDateTime endTime) {
        if (!StringUtils.hasText(merchantId)
                || !StringUtils.hasText(operationId)
                || beginTime == null
                || endTime == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        return transactionOperationMapper.selectNonTerminalIncrementalAuthorizations(
                merchantId, operationId, logicalBegin(beginTime), exclusiveEnd(endTime));
    }

    /**
     * 按渠道订单号和渠道交易 ID 定位动作单。
     *
     * @param channelCode          渠道编码
     * @param channelOrderNo       渠道订单号
     * @param channelTransactionId 渠道交易 ID
     * @return 动作单
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOperationDO findOperationByChannelTransaction(
            String channelCode, String channelOrderNo, String channelTransactionId) {
        if (!StringUtils.hasText(channelCode) || !StringUtils.hasText(channelOrderNo)
                || !StringUtils.hasText(channelTransactionId)) {
            throw new ServiceException(ApiResultEnum.PARAM_MISSING.getCode(), "channel_order_no and channel_transaction_id are required");
        }
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            LocalDateTime sourceTransactionDateTime = resolveSourceTransactionDateTime(channelOrderNo);
            if (sourceTransactionDateTime == null) {
                throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
            }
            return uniqueChannelOperation(channelCode, channelOrderNo, channelTransactionId, sourceTransactionDateTime);
        }
    }

    /** 只接受唯一匹配的渠道动作，禁止用时间排序消解重复渠道身份。 */
    private TransactionOperationDO uniqueChannelOperation(String channelCode, String orderNo, String actionId,
                                                           LocalDateTime start) {
        List<TransactionOperationDO> matches = transactionOperationMapper.selectByChannelTransaction(
                channelCode, orderNo, actionId, start, exclusiveEnd(LocalDateTime.now()));
        return matches != null && matches.size() == 1 ? matches.get(0) : null;
    }

    /**
     * 在主库按已持久化的 Scott 请求编号定位原支付，再结合渠道身份核对支付或退款操作。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOperationDO findOperationByScottPayinReference(
            String reference, String channelOrderNo, String channelTransactionId, String credentialHint, boolean refund) {
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            return findScottPreparedPayin(reference, channelOrderNo, channelTransactionId, credentialHint, refund);
        }
    }

    private TransactionOperationDO findScottPreparedPayin(String reference, String channelOrderNo,
                                                           String channelTransactionId, String credentialHint, boolean refund) {
        if (!ChannelRequestReference.isPrepared(reference)) {
            return null;
        }
        LocalDateTime time = transactionShardingKeyParser.parseTransactionDateTime(reference.substring(2));
        if (time == null) {
            return null;
        }
        TransactionChannelRequestDO request = transactionChannelRequestMapper.selectByRequestId(reference, time);
        if (request == null || !"SCOTT_CHANNEL_A".equalsIgnoreCase(request.getChannelCode())
                || !"PAYMENT".equals(request.getTransactionType())) {
            return null;
        }
        TransactionOperationDO payment = transactionOperationMapper.selectByTransactionId(
                request.getTransactionId(), request.getTransactionDateTime());
        if (payment == null || !"SCOTT_CHANNEL_A".equalsIgnoreCase(payment.getChannelCode())
                || !Objects.equals(request.getOperationId(), payment.getOperationId())) {
            return null;
        }
        if (!StringUtils.hasText(credentialHint) || !StringUtils.hasText(payment.getChannelRouteSnapshotJson())) {
            return null;
        }
        PaymentRouteResultDTO route = JsonUtils.parseObject(payment.getChannelRouteSnapshotJson(), PaymentRouteResultDTO.class);
        if (route == null || !credentialHint.equals(route.getMidNo())) {
            return null;
        }
        if (refund) {
            List<TransactionOperationDO> matches = transactionOperationMapper.selectByChannelTransactionInLifecycle(
                    "SCOTT_CHANNEL_A", channelOrderNo, channelTransactionId, payment.getOperationId(),
                    payment.getTransactionDateTime(), exclusiveEnd(LocalDateTime.now()));
            return matches.size() == 1 && "REFUND".equals(matches.get(0).getTransactionType()) ? matches.get(0) : null;
        }
        // 在同步应答到达前，动作单仍使用准备时保存的 CR；应答到达后只接受同一个渠道订单。
        return reference.equals(payment.getChannelOrderNo())
                || (StringUtils.hasText(channelOrderNo) && channelOrderNo.equals(payment.getChannelOrderNo()))
                ? payment : null;
    }

    /**
     * 结合回调路径、渠道商户身份和原请求引用定位操作，身份冲突时不向交易状态机提供候选记录。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOperationDO findScottCallbackOperation(TransactionChannelCallbackCommandDTO command) {
        Map<String, String> fields = command.getExtension() == null ? Map.of() : command.getExtension();
        String pathId = command.getPathTransactionId();
        String refundId = fields.get("refundId");
        String merchantReference = fields.get("merchantOrderNo");
        String refundReference = fields.get("merchantRefundNo");
        if (StringUtils.hasText(refundReference) && !StringUtils.hasText(refundId)) {
            return null;
        }
        String mid = command.getChannelCredentialHint();
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            if (StringUtils.hasText(pathId)) {
                TransactionOperationDO candidate = findSourceOperationByTransactionId(pathId, resolveSourceTransactionDateTime(pathId));
                if (!scottMidMatches(candidate, mid)) {
                    return null;
                }
                TransactionChannelRequestDO request = findOriginalChannelRequestForQuery(candidate);
                if (request == null || !StringUtils.hasText(request.getChannelMerchantReference())) {
                    return null;
                }
                if ("REFUND".equals(candidate.getTransactionType())) {
                    if (!StringUtils.hasText(refundId)
                            || !Objects.equals(request.getChannelMerchantReference(), refundReference)
                            || !knownScottIdentityMatches(candidate, refundId, "CMR")) {
                        return null;
                    }
                    TransactionOperationDO source = findSourceOperationByTransactionId(candidate.getSourceTransactionId(), resolveSourceTransactionDateTime(candidate.getSourceTransactionId()));
                    return matchesScottSource(source, merchantReference, fields.get("originalChannelTransactionId"), mid)
                            ? candidate : null;
                }
                return !StringUtils.hasText(refundId)
                        && Objects.equals(request.getChannelMerchantReference(), merchantReference)
                        && knownScottIdentityMatches(candidate, command.getChannelTransactionId(), "CMT")
                        && scottCallbackTypeMatches(candidate, fields.get("operationType"))
                        && scottAuthorizationMatches(candidate, fields.get("authorizationId"))
                        ? candidate : null;
            }
            if (StringUtils.hasText(refundId)) {
                TransactionOperationDO source = ChannelRequestReference.isPrepared(merchantReference)
                        ? findScottPreparedPayin(merchantReference, fields.get("originalChannelTransactionId"),
                                fields.get("originalChannelTransactionId"), mid, false)
                        : findSourceOperationByTransactionId(merchantReference, resolveSourceTransactionDateTime(merchantReference));
                String sourceProviderId = fields.get("originalChannelTransactionId");
                if (!matchesScottSource(source, merchantReference,
                        firstText(sourceProviderId, source == null ? null : source.getChannelTransactionId()), mid)) {
                    return null;
                }
                List<TransactionOperationDO> matches = transactionOperationMapper.selectScottRefundCallbackCandidates(
                        source.getOperationId(), source.getTransactionId(), source.getTransactionDateTime(),
                        exclusiveEnd(LocalDateTime.now()), refundId, refundReference);
                if (matches.size() != 1) {
                    return null;
                }
                TransactionOperationDO refund = matches.get(0);
                TransactionChannelRequestDO request = findOriginalChannelRequestForQuery(refund);
                String frozenReference = request == null ? null : request.getChannelMerchantReference();
                String expectedReference = firstText(frozenReference, refund.getMerchantOrderId(), refund.getMerchantOperationNo());
                return scottMidMatches(refund, mid) && knownScottIdentityMatches(refund, refundId, "CMR")
                        && (StringUtils.hasText(sourceProviderId) || refundId.equals(refund.getChannelTransactionId()))
                        && (!StringUtils.hasText(refundReference) || Objects.equals(expectedReference, refundReference))
                        ? refund : null;
            }
            if (ChannelRequestReference.isPrepared(merchantReference)) {
                return findScottPreparedPayin(merchantReference, command.getChannelOrderNo(),
                        command.getChannelTransactionId(), mid, false);
            }
            if (!StringUtils.hasText(merchantReference)) {
                return null;
            }
            TransactionOperationDO candidate = findSourceOperationByTransactionId(merchantReference, resolveSourceTransactionDateTime(merchantReference));
            return scottMidMatches(candidate, mid)
                    && knownScottIdentityMatches(candidate, command.getChannelTransactionId(), "CMT")
                    && scottCallbackTypeMatches(candidate, fields.get("operationType")) ? candidate : null;
        } catch (ServiceException exception) {
            if (ApiResultEnum.ORDER_NOT_FOUND.getCode().equals(exception.getCode())) {
                return null;
            }
            throw exception;
        }
    }

    /**
     * 区分直接支付与授权链路，授权编号优先取根订单的独立字段，兼容旧记录的渠道订单号。
     */
    private boolean scottAuthorizationMatches(TransactionOperationDO candidate, String authorizationId) {
        if ("PAYMENT".equals(candidate.getTransactionType())) {
            return !StringUtils.hasText(authorizationId);
        }
        if (authorizationId == null || !authorizationId.startsWith("CMA")) {
            return false;
        }
        TransactionOrderDO root = findOrder(resolveOrderDateTime(candidate), candidate.getOperationId());
        if (root == null) {
            return false;
        }
        String storedId = root.getChannelAuthorizationId();
        if (!StringUtils.hasText(storedId) && root.getChannelOrderNo() != null
                && root.getChannelOrderNo().startsWith("CMA")) {
            storedId = root.getChannelOrderNo();
        }
        return StringUtils.hasText(storedId) ? storedId.equals(authorizationId)
                : isAuthorizationLike(candidate.getTransactionType());
    }

    private boolean matchesScottSource(TransactionOperationDO source, String reference, String providerId, String mid) {
        if (!scottMidMatches(source, mid)
                || !knownScottIdentityMatches(source, providerId, "CMT")) {
            return false;
        }
        if (ChannelRequestReference.isPrepared(reference)) {
            TransactionChannelRequestDO request = transactionChannelRequestMapper.selectByRequestId(
                    reference, source.getTransactionDateTime());
            return request != null && Objects.equals(source.getTransactionId(), request.getTransactionId());
        }
        return StringUtils.hasText(reference) && reference.equals(source.getTransactionId());
    }

    private boolean scottMidMatches(TransactionOperationDO operation, String mid) {
        if (operation == null || !"SCOTT_CHANNEL_A".equalsIgnoreCase(operation.getChannelCode())
                || !StringUtils.hasText(mid) || !StringUtils.hasText(operation.getChannelRouteSnapshotJson())) {
            return false;
        }
        PaymentRouteResultDTO route = JsonUtils.parseObject(operation.getChannelRouteSnapshotJson(), PaymentRouteResultDTO.class);
        return route != null && mid.equals(route.getMidNo());
    }

    private boolean knownScottIdentityMatches(TransactionOperationDO operation, String providerId, String prefix) {
        String known = operation.getChannelTransactionId();
        return providerId != null && providerId.startsWith(prefix)
                && (known == null || !known.startsWith(prefix) || known.equals(providerId));
    }

    /** 将渠道动作别名归一后核对原操作类型，未提供动作仅兼容直接支付。 */
    private boolean scottCallbackTypeMatches(TransactionOperationDO operation, String callbackOperation) {
        if (!StringUtils.hasText(callbackOperation)) {
            return "PAYMENT".equals(operation.getTransactionType());
        }
        String expected = switch (callbackOperation.trim().toUpperCase(Locale.ROOT)) {
            case "AUTH", "AUTHORIZE" -> "AUTHORIZATION";
            case "PREAUTH", "PREAUTHORIZE", "PRE_AUTHORIZE" -> "PRE_AUTHORIZATION";
            case "INCREMENT" -> "INCREMENTAL_AUTHORIZATION";
            case "COMPLETE", "PREAUTH_COMPLETE", "PRE_AUTH_COMPLETE" -> "PRE_AUTH_COMPLETION";
            case "CANCEL" -> "VOID";
            default -> callbackOperation.trim().toUpperCase(Locale.ROOT);
        };
        return expected.equals(operation.getTransactionType());
    }

    /**
     * 用可信渠道回调上下文定位已存在的 MPGS 动作记录。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionOperationDO findOperationByTrustedMpgsCallback(String channelOrderNo, String channelTransactionId) {
        if (!GlobalIdValidator.isValid(channelOrderNo) || !StringUtils.hasText(channelTransactionId)) {
            return findOperationByChannelTransaction("MPGS", channelOrderNo, channelTransactionId);
        }
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            LocalDateTime ordinaryTime = resolveSourceTransactionDateTime(channelOrderNo);
            if (ordinaryTime != null) {
                return uniqueChannelOperation("MPGS", channelOrderNo, channelTransactionId, ordinaryTime);
            }
            TransactionLocatorDO origin = resolveAttachedCheckoutOrigin(channelOrderNo);
            List<TransactionOperationDO> actions = transactionOperationMapper.selectByChannelTransactionInLifecycle(
                    "MPGS", channelOrderNo, channelTransactionId, origin.getOperationId(),
                    origin.getTransactionDateTime(), exclusiveEnd(LocalDateTime.now()));
            if (actions.size() != 1) {
                throw new CheckoutChannelTupleUnresolvedException();
            }
            return actions.get(0);
        }
    }

    private TransactionLocatorDO resolveAttachedCheckoutOrigin(String checkoutAnchor) {
        if (transactionIdempotencyService == null || transactionLocatorMapper == null) {
            throw new CheckoutChannelTupleUnresolvedException();
        }
        List<TransactionIdempotencyDO> attached = transactionIdempotencyService.findAttachedCheckoutPreparations(checkoutAnchor);
        if (attached.size() != 1) {
            throw new CheckoutChannelTupleUnresolvedException();
        }
        TransactionIdempotencyDO head = attached.get(0);
        if (!StringUtils.hasText(head.getTransactionId()) || checkoutAnchor.equals(head.getTransactionId())) {
            throw new CheckoutChannelTupleUnresolvedException();
        }
        TransactionLocatorDO origin = transactionLocatorMapper.selectByTransactionIdForTrustedService(head.getTransactionId());
        if (origin == null || !StringUtils.hasText(origin.getOperationId())
                || !Objects.equals(head.getTransactionId(), origin.getTransactionId())
                || !Objects.equals(head.getMerchantId(), origin.getMerchantId())
                || !Objects.equals(head.getMerchantOrderNo(), origin.getMerchantOrderNo())
                || origin.getTransactionDateTime() == null
                || !Objects.equals(head.getTransactionDateTime(), origin.getTransactionDateTime())) {
            throw new CheckoutChannelTupleUnresolvedException();
        }
        return origin;
    }

    /** Checkout 锚点回退失败时不得去掉渠道交易号重查原付款。 */
    static final class CheckoutChannelTupleUnresolvedException extends ServiceException {
        CheckoutChannelTupleUnresolvedException() {
            super(ApiResultEnum.ORDER_NOT_FOUND);
        }
    }

    /**
     * 查询待渠道查询确认的动作单。
     *
     * @param transactionDateTime 交易业务时间，用于 ShardingSphere 精确定位季度
     * @param channelCode 渠道编码，可为空
     * @param now 当前时间
     * @param limit 最大查询数量
     * @return 待勾兑动作单列表
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public List<TransactionOperationDO> listPendingChannelMatch(LocalDateTime transactionDateTime,
                                                                String channelCode,
                                                                LocalDateTime now,
                                                                int limit) {
        if (transactionDateTime == null) {
            throw new ServiceException(ApiResultEnum.PARAM_MISSING.getCode(), "transactionDateTime is required");
        }
        LocalDateTime beginTime = quarterBegin(transactionDateTime);
        return transactionOperationMapper.selectPendingChannelMatch(
                channelCode,
                beginTime,
                beginTime.plusMonths(3),
                now == null ? LocalDateTime.now() : now,
                limit);
    }

    /**
     * 定位主动查询需要关联的原资金动作渠道请求记录。
     * <p>
     * 优先使用动作单最近保存的 request_id；缺失时用平台 transaction_id + channel_code 找原资金动作请求；
     * 再缺失时才使用完整渠道身份查找。该方法只读取既有记录，不构造新的渠道身份。
     *
     * @param operationDO 待恢复交易动作单
     * @return 原资金动作渠道请求记录，不存在时返回 null
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionChannelRequestDO findOriginalChannelRequestForQuery(TransactionOperationDO operationDO) {
        return findOriginalChannelRequest(operationDO);
    }

    /**
     * 在主库路由作用域内恢复已准备交易使用的原渠道请求。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public TransactionChannelRequestDO findOriginalChannelRequestForQueryPrimary(
            TransactionOperationDO operationDO) {
        try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
            return findOriginalChannelRequest(operationDO);
        }
    }

    /**
     * 查询原始渠道请求。
     */
    private TransactionChannelRequestDO findOriginalChannelRequest(TransactionOperationDO operationDO) {
        if (operationDO == null || operationDO.getTransactionDateTime() == null) {
            return null;
        }
        if (StringUtils.hasText(operationDO.getLastChannelMatchRequestId())) {
            TransactionChannelRequestDO requestDO = transactionChannelRequestMapper.selectByRequestId(
                    operationDO.getLastChannelMatchRequestId(), operationDO.getTransactionDateTime());
            if (requestDO != null) {
                return requestDO;
            }
        }
        if (StringUtils.hasText(operationDO.getTransactionId()) && StringUtils.hasText(operationDO.getChannelCode())) {
            TransactionChannelRequestDO requestDO = transactionChannelRequestMapper.selectOriginalByTransaction(
                    operationDO.getTransactionId(), operationDO.getChannelCode(), operationDO.getTransactionDateTime());
            if (requestDO != null) {
                return requestDO;
            }
        }
        if (StringUtils.hasText(operationDO.getChannelCode())
                && StringUtils.hasText(operationDO.getChannelOrderNo())
                && StringUtils.hasText(operationDO.getChannelTransactionId())) {
            LocalDateTime beginTime = quarterBegin(operationDO.getTransactionDateTime());
            return transactionChannelRequestMapper.selectByChannelTransaction(
                    operationDO.getChannelCode(),
                    operationDO.getChannelOrderNo(),
                    operationDO.getChannelTransactionId(),
                    beginTime,
                    beginTime.plusMonths(3));
        }
        return null;
    }

    /**
     * 记录后续交易动作事实，并在渠道同步成功时推进主单金额汇总。
     *
     * @param recordDTO 后续交易动作记录上下文
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public void recordFollowUpTransaction(TransactionFollowUpRecordDTO recordDTO) {
        validateFollowUpRecord(recordDTO);
        LocalDateTime now = LocalDateTime.now();
        PaymentCreateCommandDTO commandDTO = recordDTO.getCommandDTO();
        PaymentCreateResultDTO resultDTO = recordDTO.getResultDTO();
        TransactionOrderDO sourceOrderDO = recordDTO.getSourceOrderDO();
        LocalDateTime actionTransactionDateTime = commandDTO.getTransactionDateTime();
        TransactionOperationDO operationDO = buildFollowUpOperation(recordDTO, now,
                countExistingOperations(sourceOrderDO.getOperationId(), sourceOrderDO.getTransactionDateTime(), actionTransactionDateTime) + 1);
        int operationRows = transactionOperationMapper.insert(operationDO);
        int locatorRows = insertTransactionLocator(operationDO, sourceOrderDO.getRootTransactionId(),
                sourceOrderDO.getTransactionDateTime(), now);
        if (merchantTransactionSnapshotService != null) {
            merchantTransactionSnapshotService.recordActionSnapshot(commandDTO, resultDTO, now);
        }
        int orderRows = 0;
        if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus())) {
            orderRows = updateSourceOrderAmount(
                    sourceOrderDO,
                    resultDTO,
                    resolveLabelAmount(commandDTO),
                    resolveTransactionAmount(commandDTO));
            recordAmountChange(recordDTO, now);
        }
        TransactionStatusHistoryDO orderHistory = buildStatusHistory(
                commandDTO, resultDTO, STATUS_OBJECT_ORDER, actionTransactionDateTime, now);
        TransactionStatusHistoryDO operationHistory = buildStatusHistory(
                commandDTO, resultDTO, STATUS_OBJECT_OPERATION, actionTransactionDateTime, now);
        int orderHistoryRows = transactionStatusHistoryMapper.insertLogical(orderHistory);
        int operationHistoryRows = transactionStatusHistoryMapper.insertLogical(operationHistory);
        log.info("支付后续动作本地准备已提交, event: PAYMENT_LOCAL_PREPARE_COMMIT, stage: LOCAL_PREPARE, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, sourceTransactionId: {}, transactionType: {}, paymentMethod: {}, currency: {}, amount: {}, channelCode: {}, channelMidId: {}, platformStatus: {}, logicalTable: {}, affectedRows: {}, statusBefore: {}, statusAfter: {}",
                TraceContext.getTraceId(),
                commandDTO.getMerchantId(),
                commandDTO.getMerchantOrderNo(),
                resultDTO.getTransactionId(),
                sourceOrderDO.getOperationId(),
                resultDTO.getSourceTransactionId(),
                resultDTO.getTransactionType(),
                commandDTO.getPaymentMethod(),
                resultDTO.getCurrency(),
                resultDTO.getAmount(),
                recordDTO.getRouteResultDTO() == null ? null : recordDTO.getRouteResultDTO().getChannelCode(),
                recordDTO.getRouteResultDTO() == null ? null : recordDTO.getRouteResultDTO().getMidConfigId(),
                resultDTO.getStatus(),
                TRANSACTION_OPERATION_TABLE + "," + TRANSACTION_ORDER_TABLE + "," + TRANSACTION_STATUS_HISTORY_TABLE,
                operationRows + locatorRows + orderRows + orderHistoryRows + operationHistoryRows,
                sourceOrderDO.getTransactionStatus(),
                resultDTO.getStatus());
        recordChannelAudit(commandDTO, recordDTO.getRouteResultDTO(), recordDTO.getChannelInvokeResultDTO(), resultDTO, now);
        recordPaymentMethodInfo(commandDTO, resultDTO, sourceOrderDO.getOperationId(), resultDTO.getTransactionId(),
                actionTransactionDateTime, now, sourceOrderDO);
        recordFlowEvents(commandDTO, recordDTO.getRouteResultDTO(), recordDTO.getChannelInvokeResultDTO(), resultDTO,
                resolveFollowUpRiskDecision(recordDTO), now);
        recordMerchantApiInteraction(commandDTO, resultDTO, now);
        recordMerchantNotificationIfNeeded(commandDTO, resultDTO, now);
    }

    /**
     * 持久化请款渠道结果并按 CAS 更新原订单累计金额。
     *
     * @return true 表示请款动作状态成功推进；false 表示终态或并发冲突
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean completeCaptureChannelResult(TransactionOperationDO operationDO,
                                                TransactionOrderDO sourceOrderDO,
                                                PaymentCreateCommandDTO commandDTO,
                                                PaymentRouteResultDTO routeResultDTO,
                                                PaymentChannelInvokeResultDTO invokeResultDTO,
                                                PaymentCreateResultDTO resultDTO,
                                                int currencyExponent) {
        if (operationDO == null || sourceOrderDO == null || commandDTO == null || resultDTO == null
                || invokeResultDTO == null || invokeResultDTO.getChannelRequest() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime now = LocalDateTime.now();
        updateInitialChannelRequest(commandDTO, routeResultDTO, invokeResultDTO, resultDTO, now);
        boolean statusChanged = isTerminal(resultDTO)
                ? completeCaptureTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now)
                : updateCaptureNonTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now);
        if (!statusChanged) {
            recordCallbackStatusHistory(operationDO, invokeResultDTO.getRequestId(), resultDTO.getStatus(), TRANSITION_IGNORED,
                    "operation is already terminal or state has changed");
        }
        return statusChanged;
    }

    /**
     * 持久化退款渠道结果并按 CAS 更新原订单累计退款金额。
     *
     * @return true 表示退款动作状态成功推进；false 表示终态或并发冲突
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean completeRefundChannelResult(TransactionOperationDO operationDO,
                                               TransactionOrderDO sourceOrderDO,
                                               PaymentCreateCommandDTO commandDTO,
                                               PaymentRouteResultDTO routeResultDTO,
                                               PaymentChannelInvokeResultDTO invokeResultDTO,
                                               PaymentCreateResultDTO resultDTO,
                                               int currencyExponent) {
        if (operationDO == null || sourceOrderDO == null || commandDTO == null || resultDTO == null
                || invokeResultDTO == null || invokeResultDTO.getChannelRequest() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime now = LocalDateTime.now();
        updateInitialChannelRequest(commandDTO, routeResultDTO, invokeResultDTO, resultDTO, now);
        boolean statusChanged = isTerminal(resultDTO)
                ? completeCaptureTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now)
                : updateCaptureNonTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now);
        if (!statusChanged) {
            recordCallbackStatusHistory(operationDO, invokeResultDTO.getRequestId(), resultDTO.getStatus(), TRANSITION_IGNORED,
                    "operation is already terminal or state has changed");
        }
        return statusChanged;
    }

    /**
     * 在渠道请求发出前终结被拒绝或过期的退款动作。
     *
     * <p>动作从 PENDING/WAITING_APPROVAL 原子推进到 FAILED/FINISHED 后，其金额自然不再参与
     * 非终态退款求和；该方法禁止修改原主单的 refunded_amount 或 available_refund_amount。</p>
     *
     * @return true 表示动作终态 CAS 成功
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean terminateRefundBeforeChannel(TransactionOperationDO operationDO,
                                                String reasonCode,
                                                String reasonMessage,
                                                String triggerType,
                                                String triggerId,
                                                String operatorType,
                                                String operatorId,
                                                LocalDateTime now) {
        if (operationDO == null || operationDO.getVersion() == null
                || operationDO.getTransactionDateTime() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime actualNow = now == null ? LocalDateTime.now() : now;
        int updated = transactionOperationMapper.terminatePendingRefundApproval(
                operationDO.getTransactionId(), operationDO.getTransactionDateTime(), operationDO.getVersion(),
                safeLength(reasonCode, 64), safeLength(reasonMessage, 512), actualNow);
        if (updated != 1) {
            return false;
        }
        TransactionStatusHistoryDO historyDO = new TransactionStatusHistoryDO();
        historyDO.setStatusHistoryId(PaymentOrderNoGenerator.nextOrderNo(
                STATUS_HISTORY_PREFIX, operationDO.getTransactionDateTime()));
        historyDO.setTransactionId(operationDO.getTransactionId());
        historyDO.setOperationId(operationDO.getOperationId());
        historyDO.setStatusObject(STATUS_OBJECT_OPERATION);
        historyDO.setFromStatus(operationDO.getTransactionStatus());
        historyDO.setToStatus(PaymentTransactionStatusEnum.FAILED.getCode());
        historyDO.setTriggerType(StringUtils.hasText(triggerType) ? triggerType : TRIGGER_TYPE_REFUND_APPROVAL);
        historyDO.setTriggerId(triggerId);
        historyDO.setTransitionResult(TRANSITION_SUCCESS);
        historyDO.setFailReason(safeLength(reasonMessage, 512));
        historyDO.setVersionBefore(operationDO.getVersion());
        historyDO.setVersionAfter(operationDO.getVersion() + 1);
        historyDO.setStatusTime(actualNow);
        fillTransactionTime(historyDO, operationDO.getTransactionDateTime());
        historyDO.setCreateTime(actualNow);
        transactionStatusHistoryMapper.insertLogical(historyDO);

        operationDO.setTransactionStatus(PaymentTransactionStatusEnum.FAILED.getCode());
        operationDO.setProcessStage(PaymentProcessStageEnum.FINISHED.getCode());
        operationDO.setFailReasonCode(reasonCode);
        operationDO.setFailReasonMessage(reasonMessage);
        operationDO.setCompleteTime(actualNow);
        operationDO.setVersion(operationDO.getVersion() + 1);
        activateMerchantNotification(operationDO, PaymentTransactionStatusEnum.FAILED.getCode(),
                reasonCode, reasonMessage, actualNow);
        log.info("退款审核动作已终止, event: REFUND_APPROVAL_TERMINATED, stage: REFUND_APPROVAL, traceId: {}, transactionId: {}, operationId: {}, merchantId: {}, triggerId: {}, operatorType: {}, operatorId: {}, affectedRows: {}",
                TraceContext.getTraceId(), operationDO.getTransactionId(), operationDO.getOperationId(),
                operationDO.getMerchantId(), triggerId, operatorType, operatorId, updated);
        return true;
    }

    /**
     * 持久化撤销渠道结果并按 CAS 更新原订单状态及累计字段。
     *
     * @return true 表示撤销动作状态成功推进；false 表示终态或并发冲突
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean completeVoidChannelResult(TransactionOperationDO operationDO,
                                             TransactionOrderDO sourceOrderDO,
                                             PaymentCreateCommandDTO commandDTO,
                                             PaymentRouteResultDTO routeResultDTO,
                                             PaymentChannelInvokeResultDTO invokeResultDTO,
                                             PaymentCreateResultDTO resultDTO,
                                             int currencyExponent) {
        if (operationDO == null || sourceOrderDO == null || commandDTO == null || resultDTO == null
                || invokeResultDTO == null || invokeResultDTO.getChannelRequest() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime now = LocalDateTime.now();
        updateInitialChannelRequest(commandDTO, routeResultDTO, invokeResultDTO, resultDTO, now);
        boolean statusChanged = isTerminal(resultDTO)
                ? completeCaptureTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now)
                : updateCaptureNonTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now);
        if (!statusChanged) {
            recordCallbackStatusHistory(operationDO, invokeResultDTO.getRequestId(), resultDTO.getStatus(), TRANSITION_IGNORED,
                    "operation is already terminal or state has changed");
        }
        return statusChanged;
    }

    /**
     * 将增量授权渠道结果写入交易主单、动作单和认证事实，并按状态机推进交易状态。
     * @param operationDO 待完成的增量授权动作单，版本用于状态 CAS
     * @param sourceOrderDO 被增额的授权主单，累计金额只在动作成功时更新
     * @param commandDTO 已归一到原授权币种的增量授权命令
     * @param routeResultDTO 原授权冻结的渠道和 MID 快照
     * @param invokeResultDTO 本次渠道请求身份、发送状态及结构化响应
     * @param resultDTO 状态解析后的商户响应和累计金额投影
     * @param currencyExponent 交易币种 ISO 4217 小数位数
     * @return 动作状态 CAS 成功并完成事实写入时返回 true，否则返回 false
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean completeIncrementalAuthorizationChannelResult(TransactionOperationDO operationDO,
                                                                 TransactionOrderDO sourceOrderDO,
                                                                 PaymentCreateCommandDTO commandDTO,
                                                                 PaymentRouteResultDTO routeResultDTO,
                                                                 PaymentChannelInvokeResultDTO invokeResultDTO,
                                                                 PaymentCreateResultDTO resultDTO,
                                                                 int currencyExponent) {
        if (operationDO == null || sourceOrderDO == null || commandDTO == null || resultDTO == null
                || invokeResultDTO == null || invokeResultDTO.getChannelRequest() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime now = LocalDateTime.now();
        updateInitialChannelRequest(commandDTO, routeResultDTO, invokeResultDTO, resultDTO, now);
        boolean statusChanged = isTerminal(resultDTO)
                ? completeCaptureTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now)
                : updateCaptureNonTerminalStatus(operationDO, sourceOrderDO, commandDTO, routeResultDTO, invokeResultDTO, resultDTO, currencyExponent, now);
        if (!statusChanged) {
            recordCallbackStatusHistory(operationDO, invokeResultDTO.getRequestId(), resultDTO.getStatus(), TRANSITION_IGNORED,
                    "operation is already terminal or state has changed");
        }
        return statusChanged;
    }

    /**
     * 按渠道回调结果推进交易动作终态，并补齐状态历史、流程事件和商户通知激活。
     *
     * @param operationDO             被推进的交易动作单
     * @param orderDO                 所属交易生命周期主单
     * @param callbackId              渠道回调业务 ID
     * @param targetTransactionStatus 目标交易状态
     * @param failReasonCode          失败原因码
     * @param failReasonMessage       后台可见失败原因
     * @param channelStatus           渠道原始状态
     * @param channelResponseCode     渠道响应码
     * @param channelResponseMessage  渠道响应描述
     * @return true 表示推进成功
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean completeByChannelCallback(TransactionOperationDO operationDO,
                                             TransactionOrderDO orderDO,
                                             String callbackId,
                                             String targetTransactionStatus,
                                             String failReasonCode,
                                             String failReasonMessage,
                                             String channelStatus,
                                             String channelResponseCode,
                                             String channelResponseMessage) {
        if (operationDO == null || orderDO == null || !StringUtils.hasText(targetTransactionStatus)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(operationDO.getTransactionStatus())
                || PaymentTransactionStatusEnum.FAILED.getCode().equals(operationDO.getTransactionStatus())) {
            recordCallbackStatusHistory(operationDO, callbackId, targetTransactionStatus, TRANSITION_IGNORED,
                    "operation is already terminal");
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        // 动作单是回调推进的竞争点，只有版本和当前状态仍匹配的线程才能取得后续副作用执行权。
        int operationUpdated = transactionOperationMapper.completeStatus(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion(),
                targetTransactionStatus,
                "FINISHED",
                failReasonCode,
                failReasonMessage,
                channelStatus,
                channelResponseCode,
                channelResponseMessage,
                operationDO.getAuthCode(),
                operationDO.getRrn(),
                operationDO.getAcquirerReferenceNo(),
                CHANNEL_MATCH_MATCHED);
        if (operationUpdated != 1) {
            recordCallbackStatusHistory(operationDO, callbackId, targetTransactionStatus, TRANSITION_IGNORED,
                    "operation state has changed");
            return false;
        }
        transactionOperationMapper.updateChannelIdentityLogical(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion() + 1,
                operationDO.getChannelOrderNo(),
                operationDO.getChannelTransactionId());
        updateInitialOrderChannelIdentity(operationDO, operationDO.getChannelOrderNo());
        persistScottAuthorization(operationDO, operationDO.getCallbackAuthorizationId());
        if ("SCOTT_CHANNEL_A".equalsIgnoreCase(operationDO.getChannelCode())
                && StringUtils.hasText(operationDO.getChannelTransactionId())) {
            transactionChannelRequestMapper.bindScottCallbackIdentity(
                    operationDO.getTransactionId(), operationDO.getTransactionDateTime(),
                    operationDO.getChannelOrderNo(), operationDO.getChannelTransactionId());
        }
        boolean success = PaymentTransactionStatusEnum.SUCCESS.getCode().equals(targetTransactionStatus);
        // 主单只承载生命周期累计事实；后续动作允许主单状态不变化，但首次动作必须成功推进主单。
        boolean orderUpdated = updateOrderByCallback(orderDO, operationDO, success,
                targetTransactionStatus, failReasonCode, failReasonMessage);
        boolean followUpOperation = StringUtils.hasText(operationDO.getSourceTransactionId());
        if (!followUpOperation && !orderUpdated) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "order state has changed");
        }
        log.info("支付回调交易事实已更新, event: PAYMENT_CALLBACK_DB_UPDATE, stage: CALLBACK_RESULT, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, sourceTransactionId: {}, transactionType: {}, currency: {}, amount: {}, channelCode: {}, channelTransactionId: {}, platformStatus: {}, channelResultCode: {}, logicalTable: {}, affectedRows: {}, statusBefore: {}, statusAfter: {}",
                TraceContext.getTraceId(),
                operationDO.getMerchantId(),
                operationDO.getMerchantOrderNo(),
                operationDO.getTransactionId(),
                operationDO.getOperationId(),
                operationDO.getSourceTransactionId(),
                operationDO.getTransactionType(),
                operationDO.getTransactionCurrency(),
                operationDO.getTransactionAmount(),
                operationDO.getChannelCode(),
                operationDO.getChannelTransactionId(),
                targetTransactionStatus,
                channelResponseCode,
                TRANSACTION_OPERATION_TABLE + "," + TRANSACTION_ORDER_TABLE,
                operationUpdated + (orderUpdated ? 1 : 0),
                operationDO.getTransactionStatus(),
                targetTransactionStatus);
        // 只有 CAS 胜出且主单累计字段确实更新时才记录金额变化，重复回调不得重复累计。
        if (success && orderUpdated && StringUtils.hasText(operationDO.getSourceTransactionId())) {
            recordAmountChange(operationDO, orderDO, now);
        }
        insertCallbackStateAndFlow(operationDO, orderDO, callbackId, targetTransactionStatus,
                failReasonCode, failReasonMessage, orderUpdated, now);
        activateMerchantNotification(operationDO, targetTransactionStatus, failReasonCode, failReasonMessage, now);
        synchronizeTerminalIdempotencyStatus(operationDO.getTransactionId(), targetTransactionStatus);
        return true;
    }

    /**
     * 在回调事务内登记终态冲突，勾兑任务随后使用原渠道与 MID 查询。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean enqueueTerminalCallbackMatch(TransactionOperationDO operationDO,
                                                 TransactionOrderDO orderDO,
                                                 String callbackStatus,
                                                 LocalDateTime now) {
        if (transactionOperationMapper.enqueueTerminalCallbackMatch(
                operationDO.getId(), operationDO.getTransactionDateTime(), operationDO.getChannelCode(),
                callbackStatus, now) != 1) {
            return false;
        }
        transactionOrderMapper.enqueueLatestTerminalCallbackMatch(
                orderDO.getOperationId(), orderDO.getTransactionDateTime(), operationDO.getTransactionId(), now);
        return true;
    }

    /**
     * 优先使用交易定位表保存的根主单时间，避免后续动作用自身时间定位生命周期主单。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public LocalDateTime resolveOrderDateTime(TransactionOperationDO operationDO) {
        TransactionLocatorDO locator = transactionLocatorMapper == null ? null
                : transactionLocatorMapper.selectByTransactionIdForTrustedService(operationDO.getTransactionId());
        if (locator != null && locator.getRootTransactionDateTime() != null) {
            return locator.getRootTransactionDateTime();
        }
        LocalDateTime legacyOrderDateTime = parseOperationDateTime(operationDO.getOperationId());
        return legacyOrderDateTime == null ? operationDO.getTransactionDateTime() : legacyOrderDateTime;
    }

    /**
     * 更新渠道查询勾兑摘要。
     *
     * @param operationDO 被勾兑的动作单
     * @param matchStatus 勾兑状态
     * @param matchResult 勾兑结果摘要
     * @param requestId 最近一次渠道查询请求 ID
     * @param matchTime 最近一次查询时间
     * @param nextMatchTime 下一次查询时间
     * @param failReason 失败原因
     * @return true 表示更新成功
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean updateChannelMatch(TransactionOperationDO operationDO,
                                      String matchStatus,
                                      String matchResult,
                                      String requestId,
                                      LocalDateTime matchTime,
                                      LocalDateTime nextMatchTime,
                                      String failReason) {
        if (operationDO == null || operationDO.getId() == null || operationDO.getTransactionDateTime() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime actualMatchTime = matchTime == null ? LocalDateTime.now() : matchTime;
        int updated = transactionOperationMapper.updateChannelMatch(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion(),
                matchStatus,
                safeLength(matchResult, 256),
                requestId,
                actualMatchTime,
                nextMatchTime,
                safeLength(failReason, 512));
        if (updated == 1) {
            transactionOrderMapper.updateLatestChannelMatch(
                    operationDO.getOperationId(),
                    operationDO.getTransactionDateTime(),
                    operationDO.getTransactionId(),
                    matchStatus,
                    safeLength(matchResult, 256),
                    actualMatchTime,
                    nextMatchTime,
                    safeLength(failReason, 512));
        }
        return updated == 1;
    }

    /**
     * 更新平台终态交易的渠道勾兑摘要；交易终态、金额和通知状态保持不变。
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean updateTerminalChannelMatch(TransactionOperationDO operationDO,
                                              String matchStatus,
                                              String matchResult,
                                              String requestId,
                                              LocalDateTime matchTime,
                                              LocalDateTime nextMatchTime,
                                              String failReason) {
        if (operationDO == null || operationDO.getId() == null || operationDO.getTransactionDateTime() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime actualMatchTime = matchTime == null ? LocalDateTime.now() : matchTime;
        int updated = transactionOperationMapper.updateTerminalChannelMatch(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion(),
                matchStatus,
                safeLength(matchResult, 256),
                requestId,
                actualMatchTime,
                nextMatchTime,
                safeLength(failReason, 512));
        if (updated == 1) {
            LocalDateTime orderDateTime = "SCOTT_CHANNEL_A".equalsIgnoreCase(operationDO.getChannelCode())
                    ? resolveOrderDateTime(operationDO) : operationDO.getTransactionDateTime();
            transactionOrderMapper.updateLatestChannelMatch(
                    operationDO.getOperationId(),
                    orderDateTime,
                    operationDO.getTransactionId(),
                    matchStatus,
                    safeLength(matchResult, 256),
                    actualMatchTime,
                    nextMatchTime,
                    safeLength(failReason, 512));
        }
        return updated == 1;
    }

    /**
     * 根据主动查询结果回写原资金动作渠道请求。
     *
     * @param operationDO 待恢复交易动作单
     * @param originalRequestDO 原资金动作渠道请求记录
     * @param invokeResultDTO 渠道查询调用结果
     * @param platformResultCode 平台解析结果
     * @param failReason 平台失败或待恢复原因
     * @return true 表示更新成功或没有可更新原请求
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean updateOriginalChannelRequestByQuery(TransactionOperationDO operationDO,
                                                       TransactionChannelRequestDO originalRequestDO,
                                                       PaymentChannelInvokeResultDTO invokeResultDTO,
                                                       String platformResultCode,
                                                       String failReason) {
        if (operationDO == null || operationDO.getTransactionDateTime() == null) {
            return true;
        }
        ChannelPaymentResponse response = invokeResultDTO == null ? null : invokeResultDTO.getChannelResponse();
        updateOperationChannelReferences(operationDO, response, operationDO.getVersion());
        updateInitialOrderChannelIdentity(
                operationDO,
                response == null ? null : response.getChannelOrderNo());
        if (originalRequestDO == null || !StringUtils.hasText(originalRequestDO.getRequestId())) {
            return true;
        }
        Map<String, String> rawResponse = response == null ? Map.of() : response.getRawResponse();
        String requestStatus = invokeResultDTO == null ? originalRequestDO.getRequestStatus() : invokeResultDTO.getRequestStatus();
        int updated = transactionChannelRequestMapper.updateStatusLogical(
                originalRequestDO.getRequestId(),
                operationDO.getTransactionDateTime(),
                originalRequestDO.getVersion(),
                List.of("INIT", "SENT", "TIMEOUT", "FAILED"),
                requestStatus,
                rawResponse.get("result"),
                rawResponse.get("gatewayCode"),
                rawResponse.get("acquirerCode"),
                rawResponse.get("acquirerMessage"),
                response == null ? originalRequestDO.getChannelStatus() : response.getRawChannelStatus(),
                PaymentTransactionStatusEnum.SUCCESS.getCode().equals(platformResultCode) ? 1 : 0,
                platformResultCode,
                firstText(failReason,
                        invokeResultDTO == null ? null : invokeResultDTO.getExceptionMessage(),
                        originalRequestDO.getPlatformFailReason()),
                invokeResultDTO == null || invokeResultDTO.getResponseTime() == null
                        ? LocalDateTime.now() : invokeResultDTO.getResponseTime(),
                invokeResultDTO == null ? null : invokeResultDTO.getDurationMillis());
        if (updated == 1 && response != null) {
            transactionChannelRequestMapper.updateChannelIdentityLogical(
                    originalRequestDO.getRequestId(),
                    operationDO.getTransactionDateTime(),
                    originalRequestDO.getVersion() + 1,
                    response.getChannelOrderNo(),
                    response.getChannelTransactionId());
        }
        return updated == 1 || !isOriginalRequestResultConflict(originalRequestDO, platformResultCode);
    }

    /**
     * 补写查询返回的渠道身份和卡交易参考字段，不参与平台状态竞争。
     */
    private void updateOperationChannelReferences(TransactionOperationDO operationDO,
                                                  ChannelPaymentResponse response,
                                                  Integer expectedVersion) {
        if (operationDO == null || response == null || operationDO.getId() == null
                || operationDO.getTransactionDateTime() == null || expectedVersion == null) {
            return;
        }
        persistScottAuthorization(operationDO, rawResponseValue(response, "authorizationId"));
        transactionOperationMapper.updateChannelReferencesLogical(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                expectedVersion,
                response.getChannelOrderNo(),
                response.getChannelTransactionId(),
                response.getAuthCode(),
                response.getRrn(),
                response.getAcquirerReferenceNo());
    }

    private void persistScottAuthorization(TransactionOperationDO operation, String authorizationId) {
        if (operation != null && "SCOTT_CHANNEL_A".equalsIgnoreCase(operation.getChannelCode())
                && isAuthorizationLike(operation.getTransactionType())
                && StringUtils.hasText(authorizationId)) {
            transactionOrderMapper.updateScottAuthorizationId(
                    operation.getOperationId(), operation.getTransactionDateTime(), authorizationId);
        }
    }

    /**
     * 首次交易只在渠道身份尚未解析时补写生命周期授权号。
     */
    private void updateInitialOrderChannelIdentity(TransactionOperationDO operationDO,
                                                   String channelOrderNo) {
        if (operationDO == null || StringUtils.hasText(operationDO.getSourceTransactionId())
                || !StringUtils.hasText(operationDO.getOperationId())
                || operationDO.getTransactionDateTime() == null
                || !StringUtils.hasText(channelOrderNo)) {
            return;
        }
        transactionOrderMapper.updateInitialChannelOrderNoIfUnresolved(
                operationDO.getOperationId(),
                operationDO.getTransactionDateTime(),
                channelOrderNo);
    }

    /**
     * 回写商户 OpenAPI 响应加密后的密文摘要。
     *
     * @param commandDTO 响应日志回写命令
     * @return true 表示命中并更新日志，false 表示未找到对应记录
     */
    @Override
    @DS(DataSourceName.TRANSACTION)
    public boolean updateMerchantApiResponseLog(TransactionMerchantApiResponseLogUpdateCommandDTO commandDTO) {
        if (commandDTO == null
                || !StringUtils.hasText(commandDTO.getTransactionId())
                || commandDTO.getTransactionDateTime() == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        LocalDateTime transactionDateTime = commandDTO.getTransactionDateTime();
        int updated = transactionMerchantApiInteractionLogMapper.updateResponseCipherLogical(
                commandDTO.getTransactionId(),
                transactionDateTime,
                commandDTO.getRequestId(),
                safeLength(commandDTO.getResponsePlainJsonMasked(), 16_000),
                commandDTO.getResponseCipherDigest(),
                commandDTO.getResponseCipherMasked(),
                commandDTO.getResponseTime() == null ? LocalDateTime.now() : commandDTO.getResponseTime());
        log.info("支付商户API响应审计已更新, event: PAYMENT_MERCHANT_API_LOG_RESPONSE_UPDATED, stage: RESPONSE_LOG, traceId: {}, transactionId: {}, requestId: {}, logicalTable: {}, affectedRows: {}, responseCipherDigest: {}, responseCipherMasked: {}, responsePlainLength: {}",
                TraceContext.getTraceId(),
                commandDTO.getTransactionId(),
                commandDTO.getRequestId(),
                TRANSACTION_MERCHANT_API_INTERACTION_LOG_TABLE,
                updated,
                commandDTO.getResponseCipherDigest(),
                commandDTO.getResponseCipherMasked(),
                commandDTO.getResponsePlainJsonMasked() == null ? 0 : commandDTO.getResponsePlainJsonMasked().length());
        return updated > 0;
    }

    /**
     * 构造首次交易订单事实记录。
     *
     * <p>金额按币种精度统一填充，渠道失败原文先归一化和脱敏；交易业务时间同时保存平台时区和 UTC。</p>
     *
     * @return 待持久化交易订单
     */
    private TransactionOrderDO buildOrder(PaymentCreateCommandDTO commandDTO,
                                          PaymentRouteResultDTO routeResultDTO,
                                          PaymentChannelInvokeResultDTO invokeResultDTO,
                                          ChannelPaymentResponse channelResponse,
                                          PaymentCreateResultDTO resultDTO,
                                          PaymentRiskDecisionEnum riskDecisionEnum,
                                          int currencyExponent,
                                          LocalDateTime now) {
        TransactionOrderDO orderDO = new TransactionOrderDO();
        orderDO.setOperationId(resultDTO.getOperationId());
        orderDO.setRootTransactionId(resultDTO.getTransactionId());
        orderDO.setLatestTransactionId(resultDTO.getTransactionId());
        orderDO.setMerchantId(commandDTO.getMerchantId());
        orderDO.setMerchantOrderNo(commandDTO.getMerchantOrderNo());
        orderDO.setMerchantOrderId(commandDTO.getMerchantOrderId());
        orderDO.setSourceTransactionId(commandDTO.getTransactionInfo() == null ? null : commandDTO.getTransactionInfo().getSourceTransactionId());
        orderDO.setPaymentMethod(resolvePaymentMethod(commandDTO));
        orderDO.setPaymentBrand(resultDTO.getPaymentBrand());
        orderDO.setTransactionType(resultDTO.getTransactionType());
        orderDO.setTransactionStatus(resultDTO.getStatus());
        orderDO.setProcessStage(resultDTO.getProcessStage());
        orderDO.setPendingReasonCode(resultDTO.getPendingReasonCode());
        orderDO.setFailReasonCode(resultDTO.getFailReasonCode());
        orderDO.setFailReasonMessage(resolveFailureMessage(resultDTO, channelResponse));
        OpenApiTransactionProjection publicResult = projectTransactionResult(resultDTO);
        orderDO.setMerchantVisibleMessage(failureMessage(
                publicResult, OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US));
        // 持久化公开快照必须稳定为英文；收银台界面本地化不能改变商户回调或查询契约。
        orderDO.setPayerVisibleMessage(failureMessage(
                publicResult, OpenApiMessageAudience.PAYER, OpenApiMessageLocale.EN_US));
        fillAmountFields(orderDO, commandDTO, resultDTO, currencyExponent);
        fillOrderRouteFields(orderDO, routeResultDTO, channelResponse, riskDecisionEnum);
        orderDO.setInternalRiskRecordNo(commandDTO.getRiskRecordNo());
        fillOrderRouteFieldsFromRequest(orderDO, invokeResultDTO);
        orderDO.setMerchantWebsite(commandDTO.getTransactionInfo() == null
                ? null : commandDTO.getTransactionInfo().getMerchantWebsite());
        String callbackUrl = resolveCallbackUrl(commandDTO);
        orderDO.setCallbackUrl(callbackUrl);
        String redirectUrl = commandDTO.getTransactionInfo() == null
                ? null : commandDTO.getTransactionInfo().getRedirectUrl();
        orderDO.setRedirectUrl(redirectUrl);
        orderDO.setLanguage(commandDTO.getTransactionInfo() == null
                ? null : commandDTO.getTransactionInfo().getLanguage());
        orderDO.setTransactionDateTime(commandDTO.getTransactionDateTime());
        orderDO.setTransactionUtcTime(toUtcTime(commandDTO.getTransactionDateTime(), DEFAULT_TIME_ZONE));
        orderDO.setTransactionTimeZone(DEFAULT_TIME_ZONE);
        orderDO.setTransactionTimezoneOffset("+08:00");
        orderDO.setLastStatusTime(now);
        orderDO.setVersion(INITIAL_VERSION);
        orderDO.setDeleted(NOT_DELETED);
        orderDO.setCreateTime(now);
        orderDO.setUpdateTime(now);
        return orderDO;
    }

    /**
     * 构造首次交易动作事实记录。
     *
     * <p>动作记录承载本次状态、金额和渠道关联，不保存完整 PAN、CVV、密钥或渠道敏感原文。</p>
     *
     * @return 待持久化交易动作
     */
    private TransactionOperationDO buildOperation(PaymentCreateCommandDTO commandDTO,
                                                  PaymentRouteResultDTO routeResultDTO,
                                                  PaymentChannelInvokeResultDTO invokeResultDTO,
                                                  ChannelPaymentResponse channelResponse,
                                                  PaymentCreateResultDTO resultDTO,
                                                  int currencyExponent,
                                                  LocalDateTime now) {
        TransactionOperationDO operationDO = new TransactionOperationDO();
        operationDO.setOperationId(resultDTO.getOperationId());
        operationDO.setTransactionId(resultDTO.getTransactionId());
        operationDO.setSourceTransactionId(commandDTO.getTransactionInfo() == null ? null : commandDTO.getTransactionInfo().getSourceTransactionId());
        operationDO.setMerchantId(commandDTO.getMerchantId());
        operationDO.setMerchantOrderNo(commandDTO.getMerchantOrderNo());
        operationDO.setMerchantOrderId(commandDTO.getMerchantOrderId());
        operationDO.setMerchantOperationNo(commandDTO.getMerchantOrderNo());
        operationDO.setRequestSource(commandDTO.getRequestSource());
        operationDO.setIngressClientIp(commandDTO.getIngressClientIp());
        operationDO.setIngressClientIpHash(sha256Hex(commandDTO.getIngressClientIp()));
        operationDO.setDescription(commandDTO.getTransactionInfo() == null
                ? null : commandDTO.getTransactionInfo().getDescription());
        operationDO.setOperationSequence(INITIAL_OPERATION_SEQUENCE);
        operationDO.setTransactionType(resultDTO.getTransactionType());
        operationDO.setTransactionStatus(resultDTO.getStatus());
        operationDO.setProcessStage(resultDTO.getProcessStage());
        operationDO.setPendingReasonCode(resultDTO.getPendingReasonCode());
        operationDO.setFailReasonCode(resultDTO.getFailReasonCode());
        operationDO.setFailReasonMessage(resolveFailureMessage(resultDTO, channelResponse));
        fillAmountFields(operationDO, commandDTO, resultDTO, currencyExponent);
        fillOperationRouteFields(operationDO, routeResultDTO, channelResponse);
        fillOperationRouteFieldsFromRequest(operationDO, invokeResultDTO);
        operationDO.setSettlementStatus(NOT_SETTLED);
        operationDO.setReconciliationStatus(NOT_RECONCILED);
        operationDO.setAccountingStatus(NOT_ACCOUNTED);
        operationDO.setChannelMatchStatus(resolveChannelMatchStatus(resultDTO));
        operationDO.setChannelMatchCount(0);
        operationDO.setTransactionDateTime(commandDTO.getTransactionDateTime());
        operationDO.setTransactionUtcTime(toUtcTime(commandDTO.getTransactionDateTime(), DEFAULT_TIME_ZONE));
        operationDO.setTransactionTimeZone(DEFAULT_TIME_ZONE);
        operationDO.setOperationTime(now);
        operationDO.setCompleteTime(isTerminal(resultDTO) ? now : null);
        operationDO.setVersion(INITIAL_VERSION);
        operationDO.setDeleted(NOT_DELETED);
        operationDO.setCreateTime(now);
        operationDO.setUpdateTime(now);
        return operationDO;
    }

    /**
     * 构建后续交易动作记录。
     */
    private TransactionOperationDO buildFollowUpOperation(TransactionFollowUpRecordDTO recordDTO,
                                                          LocalDateTime now,
                                                          int operationSequence) {
        TransactionOrderDO sourceOrderDO = recordDTO.getSourceOrderDO();
        PaymentCreateCommandDTO commandDTO = recordDTO.getCommandDTO();
        PaymentCreateResultDTO resultDTO = recordDTO.getResultDTO();
        TransactionOperationDO operationDO = new TransactionOperationDO();
        operationDO.setOperationId(sourceOrderDO.getOperationId());
        operationDO.setTransactionId(resultDTO.getTransactionId());
        operationDO.setSourceTransactionId(resultDTO.getSourceTransactionId());
        operationDO.setSourceOperationId(sourceOrderDO.getOperationId());
        operationDO.setMerchantId(commandDTO.getMerchantId());
        operationDO.setMerchantOrderNo(sourceOrderDO.getMerchantOrderNo());
        operationDO.setMerchantOrderId(commandDTO.getMerchantOrderId());
        operationDO.setMerchantOperationNo(commandDTO.getMerchantOrderId());
        RefundRequestSourceEnum requestSource = RefundRequestSourceEnum.from(commandDTO.getRequestSource());
        operationDO.setRequestSource(requestSource.getCode());
        operationDO.setIngressClientIp(commandDTO.getIngressClientIp());
        operationDO.setIngressClientIpHash(sha256Hex(commandDTO.getIngressClientIp()));
        operationDO.setRefundScope(commandDTO.getRefundScope());
        operationDO.setRequestReason(commandDTO.getRequestReason());
        operationDO.setDescription(commandDTO.getTransactionInfo() == null
                ? null : commandDTO.getTransactionInfo().getDescription());
        operationDO.setApplicantType(requestSource.getApplicantType());
        operationDO.setApplicantId(commandDTO.getApplicantId());
        operationDO.setApplicantName(commandDTO.getApplicantName());
        operationDO.setExecutionMode(PaymentTransactionTypeEnum.REFUND.getCode().equals(resultDTO.getTransactionType())
                || PaymentTransactionTypeEnum.VOID.getCode().equals(resultDTO.getTransactionType()) ? "CHANNEL" : null);
        operationDO.setOperationSequence(operationSequence);
        operationDO.setTransactionType(resultDTO.getTransactionType());
        operationDO.setTransactionStatus(resultDTO.getStatus());
        operationDO.setProcessStage(resultDTO.getProcessStage());
        operationDO.setPendingReasonCode(resultDTO.getPendingReasonCode());
        operationDO.setFailReasonCode(resultDTO.getFailReasonCode());
        operationDO.setFailReasonMessage(recordDTO.getChannelResponse() == null
                ? resultDTO.getFailReasonMessage()
                : recordDTO.getChannelResponse().getChannelResponseMessage());
        fillFollowUpAmountFields(operationDO, sourceOrderDO, commandDTO, resultDTO, recordDTO.getCurrencyExponent());
        fillOperationRouteFields(operationDO, recordDTO.getRouteResultDTO(), recordDTO.getChannelResponse());
        fillOperationRouteFieldsFromRequest(operationDO, recordDTO.getChannelInvokeResultDTO());
        operationDO.setSettlementStatus(NOT_SETTLED);
        operationDO.setReconciliationStatus(NOT_RECONCILED);
        operationDO.setAccountingStatus(NOT_ACCOUNTED);
        operationDO.setChannelMatchStatus(PaymentProcessStageEnum.WAITING_APPROVAL.getCode().equals(resultDTO.getProcessStage())
                ? CHANNEL_MATCH_NOT_REQUIRED : resolveChannelMatchStatus(resultDTO));
        operationDO.setChannelMatchCount(0);
        operationDO.setTransactionDateTime(commandDTO.getTransactionDateTime());
        operationDO.setTransactionUtcTime(toUtcTime(commandDTO.getTransactionDateTime(), DEFAULT_TIME_ZONE));
        operationDO.setTransactionTimeZone(DEFAULT_TIME_ZONE);
        operationDO.setOperationTime(now);
        operationDO.setCompleteTime(isTerminal(resultDTO) ? now : null);
        operationDO.setVersion(INITIAL_VERSION);
        operationDO.setDeleted(NOT_DELETED);
        operationDO.setCreateTime(now);
        operationDO.setUpdateTime(now);
        return operationDO;
    }

    /**
     * 写入交易固定表定位记录。
     * <p>
     * 该写入与动作事实共享调用方本地事务；transaction_id 唯一索引同时作为交易定位幂等兜底。
     * 测试构造入口允许 Mapper 为空，以保持只验证旧事实表行为的测试隔离。
     * </p>
     *
     * @param operationDO 当前交易动作事实
     * @param rootTransactionId 生命周期首笔平台交易 ID
     * @param rootTransactionDateTime 生命周期根主单分片时间
     * @param now 当前持久化时间
     * @return 新增定位记录行数
     */
    private int insertTransactionLocator(TransactionOperationDO operationDO,
                                         String rootTransactionId,
                                         LocalDateTime rootTransactionDateTime,
                                         LocalDateTime now) {
        if (transactionLocatorMapper == null) {
            return 0;
        }
        TransactionLocatorDO locatorDO = new TransactionLocatorDO();
        locatorDO.setTransactionId(operationDO.getTransactionId());
        locatorDO.setOperationId(operationDO.getOperationId());
        locatorDO.setRootTransactionId(rootTransactionId);
        locatorDO.setMerchantId(operationDO.getMerchantId());
        locatorDO.setMerchantOrderNo(operationDO.getMerchantOrderNo());
        locatorDO.setTransactionType(operationDO.getTransactionType());
        locatorDO.setTransactionDateTime(operationDO.getTransactionDateTime());
        locatorDO.setRootTransactionDateTime(rootTransactionDateTime);
        locatorDO.setCreateTime(now);
        locatorDO.setUpdateTime(now);
        return transactionLocatorMapper.insert(locatorDO);
    }

    /**
     * 从原渠道请求恢复动作路由字段。
     */
    private void fillOperationRouteFieldsFromRequest(TransactionOperationDO operationDO,
                                                     PaymentChannelInvokeResultDTO invokeResultDTO) {
        if (operationDO == null || invokeResultDTO == null || invokeResultDTO.getChannelRequest() == null) {
            return;
        }
        operationDO.setChannelCode(firstText(operationDO.getChannelCode(), invokeResultDTO.getChannelRequest().getChannelCode()));
        if ("SCOTT_CHANNEL_A".equalsIgnoreCase(invokeResultDTO.getChannelRequest().getChannelCode())
                && !CheckoutWalletSimulationService.isSimulationOrder(invokeResultDTO.getChannelRequest().getChannelCode(),
                        invokeResultDTO.getChannelRequest().getChannelOrderNo())) {
            return;
        }
        operationDO.setChannelOrderNo(firstText(operationDO.getChannelOrderNo(), invokeResultDTO.getChannelRequest().getChannelOrderNo()));
        operationDO.setChannelTransactionId(firstText(operationDO.getChannelTransactionId(), invokeResultDTO.getChannelRequest().getChannelTransactionId()));
    }

    /**
     * 从原渠道请求恢复主单路由字段。
     */
    private void fillOrderRouteFieldsFromRequest(TransactionOrderDO orderDO,
                                                 PaymentChannelInvokeResultDTO invokeResultDTO) {
        if (orderDO == null || invokeResultDTO == null || invokeResultDTO.getChannelRequest() == null) {
            return;
        }
        orderDO.setChannelCode(firstText(orderDO.getChannelCode(), invokeResultDTO.getChannelRequest().getChannelCode()));
        if ("SCOTT_CHANNEL_A".equalsIgnoreCase(invokeResultDTO.getChannelRequest().getChannelCode())
                && !CheckoutWalletSimulationService.isSimulationOrder(invokeResultDTO.getChannelRequest().getChannelCode(),
                        invokeResultDTO.getChannelRequest().getChannelOrderNo())) {
            return;
        }
        orderDO.setChannelOrderNo(firstText(orderDO.getChannelOrderNo(), invokeResultDTO.getChannelRequest().getChannelOrderNo()));
    }

    /**
     * 构建交易状态历史记录。
     */
    private TransactionStatusHistoryDO buildStatusHistory(PaymentCreateCommandDTO commandDTO,
                                                          PaymentCreateResultDTO resultDTO,
                                                          String statusObject,
                                                          LocalDateTime transactionDateTime,
                                                          LocalDateTime now) {
        TransactionStatusHistoryDO historyDO = new TransactionStatusHistoryDO();
        historyDO.setStatusHistoryId(PaymentOrderNoGenerator.nextOrderNo(STATUS_HISTORY_PREFIX, transactionDateTime));
        historyDO.setTransactionId(resultDTO.getTransactionId());
        historyDO.setOperationId(resultDTO.getOperationId());
        historyDO.setStatusObject(statusObject);
        historyDO.setToStatus(resultDTO.getStatus());
        historyDO.setTriggerType(TRIGGER_TYPE_API);
        historyDO.setTriggerId(resultDTO.getTransactionId());
        historyDO.setTransitionResult(TRANSITION_SUCCESS);
        historyDO.setVersionBefore(null);
        historyDO.setVersionAfter(INITIAL_VERSION);
        historyDO.setStatusTime(now);
        historyDO.setTransactionDateTime(transactionDateTime);
        historyDO.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        historyDO.setTransactionTimeZone(DEFAULT_TIME_ZONE);
        historyDO.setCreateTime(now);
        return historyDO;
    }

    /**
     * 初始化交易主单的标签金额、交易金额、汇率及生命周期累计金额。
     * <p>
     * 标签口径和实际交易口径必须同时固化；只有成功的支付或授权类交易才增加对应累计值，
     * 结算币种和结算金额由后续清分结算流程写入，创建阶段不得预填。
     */
    private void fillAmountFields(TransactionOrderDO orderDO,
                                  PaymentCreateCommandDTO commandDTO,
                                  PaymentCreateResultDTO resultDTO,
                                  int currencyExponent) {
        BigDecimal zero = BigDecimal.ZERO;
        boolean success = PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus());
        BigDecimal transactionAmount = resolveTransactionAmount(commandDTO);
        String transactionCurrency = resolveTransactionCurrency(commandDTO);
        BigDecimal labelAmount = resolveLabelAmount(commandDTO);
        orderDO.setLabelCurrency(resolveLabelCurrency(commandDTO));
        orderDO.setLabelAmount(labelAmount);
        orderDO.setLabelCurrencyExponent(resolveLabelCurrencyExponent(commandDTO, currencyExponent));
        orderDO.setTransactionCurrency(transactionCurrency);
        orderDO.setTransactionAmount(transactionAmount);
        orderDO.setChannelRequestCurrency(transactionCurrency);
        orderDO.setChannelRequestAmount(transactionAmount);
        orderDO.setSettlementCurrency(null);
        orderDO.setSettlementAmount(null);
        orderDO.setCurrencyExponent(currencyExponent);
        orderDO.setDccEnabled(flagValue(commandDTO.getDccEnabled()));
        orderDO.setEdcEnabled(flagValue(commandDTO.getEdcEnabled()));
        orderDO.setTransactionRate(resolveTransactionRate(commandDTO));
        orderDO.setRateSource(commandDTO.getRateSource());
        orderDO.setRateTime(commandDTO.getRateTime());
        orderDO.setLabelAuthorizedAmount(success && (isAuthorizationLike(resultDTO.getTransactionType())
                || PaymentTransactionTypeEnum.PAYMENT.getCode().equals(resultDTO.getTransactionType())) ? labelAmount : zero);
        orderDO.setLabelAuthorizedCancelAmount(zero);
        orderDO.setLabelCapturedAmount(success && PaymentTransactionTypeEnum.PAYMENT.getCode().equals(resultDTO.getTransactionType()) ? labelAmount : zero);
        orderDO.setLabelRefundedAmount(zero);
        orderDO.setLabelChargebackAmount(zero);
        orderDO.setLabelAvailableCaptureAmount(success && isAuthorizationLike(resultDTO.getTransactionType()) ? labelAmount : zero);
        orderDO.setLabelAvailableRefundAmount(success && PaymentTransactionTypeEnum.PAYMENT.getCode().equals(resultDTO.getTransactionType()) ? labelAmount : zero);
        orderDO.setAuthorizedAmount(success && (isAuthorizationLike(resultDTO.getTransactionType())
                || PaymentTransactionTypeEnum.PAYMENT.getCode().equals(resultDTO.getTransactionType())) ? transactionAmount : zero);
        orderDO.setAuthorizedCancelAmount(zero);
        orderDO.setCapturedAmount(success && PaymentTransactionTypeEnum.PAYMENT.getCode().equals(resultDTO.getTransactionType()) ? transactionAmount : zero);
        orderDO.setRefundedAmount(zero);
        orderDO.setChargebackAmount(zero);
        orderDO.setAvailableCaptureAmount(success && isAuthorizationLike(resultDTO.getTransactionType()) ? transactionAmount : zero);
        orderDO.setAvailableRefundAmount(success && PaymentTransactionTypeEnum.PAYMENT.getCode().equals(resultDTO.getTransactionType()) ? transactionAmount : zero);
    }

    /**
     * 将本次动作的标签金额、交易金额和交易汇率快照同步写入交易动作单。
     * <p>
     * approved 金额只在动作成功时产生，结算字段仍由结算投影负责，避免动作单与主单使用不同金额口径。
     */
    private void fillAmountFields(TransactionOperationDO operationDO,
                                  PaymentCreateCommandDTO commandDTO,
                                  PaymentCreateResultDTO resultDTO,
                                  int currencyExponent) {
        BigDecimal transactionAmount = resolveTransactionAmount(commandDTO);
        String transactionCurrency = resolveTransactionCurrency(commandDTO);
        boolean success = PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus());
        operationDO.setLabelCurrency(resolveLabelCurrency(commandDTO));
        operationDO.setLabelAmount(resolveLabelAmount(commandDTO));
        operationDO.setLabelCurrencyExponent(resolveLabelCurrencyExponent(commandDTO, currencyExponent));
        operationDO.setTransactionCurrency(transactionCurrency);
        operationDO.setTransactionAmount(transactionAmount);
        operationDO.setApprovedCurrency(success ? transactionCurrency : null);
        operationDO.setApprovedAmount(success ? transactionAmount : null);
        operationDO.setChannelRequestCurrency(transactionCurrency);
        operationDO.setChannelRequestAmount(transactionAmount);
        operationDO.setSettlementCurrency(null);
        operationDO.setSettlementAmount(null);
        operationDO.setCurrencyExponent(currencyExponent);
        operationDO.setDccEnabled(flagValue(commandDTO.getDccEnabled()));
        operationDO.setEdcEnabled(flagValue(commandDTO.getEdcEnabled()));
        operationDO.setTransactionRate(resolveTransactionRate(commandDTO));
    }

    /**
     * 同步后续交易动作单的标签金额、交易金额、币种、汇率和渠道请求金额。
     *
     * <p>交易币种固定沿用原交易主单；只有成功结果才写入已批准金额。
     * 结算金额在清分/结算阶段确定，此处保持为空，禁止提前混入口径。</p>
     *
     * @param operationDO 待写入的后续交易动作单
     * @param sourceOrderDO 原交易主单，提供锁定交易币种
     * @param commandDTO 已完成金额与汇率归一的后续交易命令
     * @param resultDTO 当前渠道或本地处理结果
     * @param currencyExponent 交易币种的 ISO 4217 小数位数
     */
    private void fillFollowUpAmountFields(TransactionOperationDO operationDO,
                                          TransactionOrderDO sourceOrderDO,
                                          PaymentCreateCommandDTO commandDTO,
                                          PaymentCreateResultDTO resultDTO,
                                          int currencyExponent) {
        BigDecimal transactionAmount = resolveTransactionAmount(commandDTO);
        boolean success = PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus());
        operationDO.setLabelCurrency(resolveLabelCurrency(commandDTO));
        operationDO.setLabelAmount(resolveLabelAmount(commandDTO));
        operationDO.setLabelCurrencyExponent(resolveFollowUpLabelCurrencyExponent(
                sourceOrderDO, commandDTO, currencyExponent));
        operationDO.setTransactionCurrency(sourceOrderDO.getTransactionCurrency());
        operationDO.setTransactionAmount(transactionAmount);
        operationDO.setApprovedCurrency(success ? sourceOrderDO.getTransactionCurrency() : null);
        operationDO.setApprovedAmount(success ? transactionAmount : null);
        operationDO.setChannelRequestCurrency(sourceOrderDO.getTransactionCurrency());
        operationDO.setChannelRequestAmount(transactionAmount);
        operationDO.setSettlementCurrency(null);
        operationDO.setSettlementAmount(null);
        operationDO.setCurrencyExponent(currencyExponent);
        operationDO.setDccEnabled(flagValue(commandDTO.getDccEnabled()));
        operationDO.setEdcEnabled(flagValue(commandDTO.getEdcEnabled()));
        operationDO.setTransactionRate(resolveTransactionRate(commandDTO));
    }

    /**
     * 解析标签币种。
     */
    private String resolveLabelCurrency(PaymentCreateCommandDTO commandDTO) {
        return StringUtils.hasText(commandDTO.getLabelCurrency()) ? commandDTO.getLabelCurrency() : commandDTO.getCurrency();
    }

    /**
     * 解析标签金额。
     */
    private BigDecimal resolveLabelAmount(PaymentCreateCommandDTO commandDTO) {
        return commandDTO.getLabelAmount() == null ? commandDTO.getAmount() : commandDTO.getLabelAmount();
    }

    /**
     * 解析首次动作标签币种精度；同币种兼容旧调用方，跨币种缺失精度时拒绝静默套用渠道精度。
     */
    private int resolveLabelCurrencyExponent(PaymentCreateCommandDTO commandDTO, int transactionCurrencyExponent) {
        if (commandDTO.getLabelCurrencyExponent() != null) {
            return commandDTO.getLabelCurrencyExponent();
        }
        if (Objects.equals(resolveLabelCurrency(commandDTO), resolveTransactionCurrency(commandDTO))) {
            return transactionCurrencyExponent;
        }
        throw new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR.getCode(),
                "label currency exponent is missing for cross-currency transaction");
    }

    /**
     * 后续动作优先继承主单标签精度，确保 JPY 等零小数币种不会按渠道币种精度格式化。
     */
    private int resolveFollowUpLabelCurrencyExponent(TransactionOrderDO sourceOrderDO,
                                                     PaymentCreateCommandDTO commandDTO,
                                                     int transactionCurrencyExponent) {
        if (sourceOrderDO.getLabelCurrencyExponent() != null) {
            return sourceOrderDO.getLabelCurrencyExponent();
        }
        return resolveLabelCurrencyExponent(commandDTO, transactionCurrencyExponent);
    }

    /**
     * 解析交易币种。
     */
    private String resolveTransactionCurrency(PaymentCreateCommandDTO commandDTO) {
        return StringUtils.hasText(commandDTO.getTransactionCurrency()) ? commandDTO.getTransactionCurrency() : commandDTO.getCurrency();
    }

    /**
     * 解析交易金额。
     */
    private BigDecimal resolveTransactionAmount(PaymentCreateCommandDTO commandDTO) {
        BigDecimal amount = commandDTO.getTransactionAmount() == null ? commandDTO.getAmount() : commandDTO.getTransactionAmount();
        return amount == null ? BigDecimal.ZERO : amount;
    }

    /**
     * 解析交易汇率。
     */
    private BigDecimal resolveTransactionRate(PaymentCreateCommandDTO commandDTO) {
        return commandDTO.getTransactionRate() == null ? new BigDecimal("1.00000000") : commandDTO.getTransactionRate();
    }

    /**
     * 把可空开关值规范化为持久化标志。
     */
    private int flagValue(Integer value) {
        return value != null && ENABLED == value ? ENABLED : DISABLED;
    }

    /**
     * 填充交易主单路由字段。
     */
    private void fillOrderRouteFields(TransactionOrderDO orderDO,
                                      PaymentRouteResultDTO routeResultDTO,
                                      ChannelPaymentResponse channelResponse,
                                      PaymentRiskDecisionEnum riskDecisionEnum) {
        orderDO.setSettlementStatus(NOT_SETTLED);
        orderDO.setReconciliationStatus(NOT_RECONCILED);
        orderDO.setAccountingStatus(NOT_ACCOUNTED);
        orderDO.setChannelMatchStatus(resolveChannelMatchStatus(orderDO.getTransactionStatus()));
        orderDO.setChannelMatchCount(0);
        if (routeResultDTO != null) {
            orderDO.setChannelId(routeResultDTO.getChannelId());
            orderDO.setChannelCode(routeResultDTO.getChannelCode());
            orderDO.setChannelMidConfigId(routeResultDTO.getMidConfigId());
            orderDO.setChannelMerchantId(routeResultDTO.getMidNo());
        }
        if (channelResponse != null) {
            orderDO.setChannelCode(channelResponse.getChannelCode());
            orderDO.setChannelOrderNo(channelResponse.getChannelOrderNo());
            if ("SCOTT_CHANNEL_A".equalsIgnoreCase(channelResponse.getChannelCode())
                    && isAuthorizationLike(orderDO.getTransactionType())) {
                orderDO.setChannelAuthorizationId(rawResponseValue(channelResponse, "authorizationId"));
            }
        }
        orderDO.setInternalRiskDecision(riskDecisionEnum == null ? PaymentRiskDecisionEnum.UNKNOWN.getCode() : riskDecisionEnum.getCode());
    }

    /**
     * 填充交易动作路由字段。
     */
    private void fillOperationRouteFields(TransactionOperationDO operationDO,
                                          PaymentRouteResultDTO routeResultDTO,
                                          ChannelPaymentResponse channelResponse) {
        if (routeResultDTO != null) {
            operationDO.setChannelId(routeResultDTO.getChannelId());
            operationDO.setChannelCode(routeResultDTO.getChannelCode());
            operationDO.setChannelMidConfigId(routeResultDTO.getMidConfigId());
            operationDO.setChannelRouteSnapshotJson(OriginalTransactionRouteResolver.store(routeResultDTO));
        }
        if (channelResponse != null) {
            operationDO.setChannelCode(channelResponse.getChannelCode());
            operationDO.setChannelOrderNo(channelResponse.getChannelOrderNo());
            operationDO.setChannelTransactionId(channelResponse.getChannelTransactionId());
            operationDO.setChannelStatus(channelResponse.getRawChannelStatus());
            operationDO.setChannelResponseCode(channelResponse.getChannelResponseCode());
            operationDO.setChannelResponseMessage(channelResponse.getChannelResponseMessage());
            operationDO.setAuthCode(channelResponse.getAuthCode());
            operationDO.setRrn(channelResponse.getRrn());
            operationDO.setAcquirerReferenceNo(channelResponse.getAcquirerReferenceNo());
        }
    }

    /**
     * 解析支付方式。
     */
    private String resolvePaymentMethod(PaymentCreateCommandDTO commandDTO) {
        return StringUtils.hasText(commandDTO.getPaymentMethod()) ? commandDTO.getPaymentMethod() : DEFAULT_PAYMENT_METHOD;
    }

    /**
     * 判断交易是否属于授权类动作。
     */
    private boolean isAuthorizationLike(String transactionType) {
        return Objects.equals(PaymentTransactionTypeEnum.AUTHORIZATION.getCode(), transactionType)
                || Objects.equals(PaymentTransactionTypeEnum.PRE_AUTHORIZATION.getCode(), transactionType);
    }

    /**
     * 判断是否终态。
     */
    private boolean isTerminal(PaymentCreateResultDTO resultDTO) {
        return PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus())
                || PaymentTransactionStatusEnum.FAILED.getCode().equals(resultDTO.getStatus());
    }

    /**
     * 按回调或查询勾兑结果更新生命周期主单。
     * <p>
     * 首次交易成功直接标记主单成功；后续交易成功只更新对应授权、请款、退款或撤销汇总金额；
     * 失败终态通过 CAS 更新主单状态，避免终态被重复回调覆盖。
     *
     * @param orderDO 生命周期主单
     * @param operationDO 被确认的动作单
     * @param success true 表示动作成功终态
     * @param targetTransactionStatus 目标交易状态
     * @param failReasonCode 失败原因码
     * @param failReasonMessage 失败原因描述
     * @return true 表示主单更新成功
     */
    private boolean updateOrderByCallback(TransactionOrderDO orderDO,
                                          TransactionOperationDO operationDO,
                                          boolean success,
                                          String targetTransactionStatus,
                                          String failReasonCode,
                                          String failReasonMessage) {
        if (success) {
            if (!StringUtils.hasText(operationDO.getSourceTransactionId())) {
                int updated = transactionOrderMapper.markInitialSuccess(
                        orderDO.getOperationId(),
                        orderDO.getTransactionDateTime(),
                        operationDO.getTransactionId(),
                        operationDO.getLabelAmount() == null
                                ? BigDecimal.ZERO : operationDO.getLabelAmount(),
                        operationDO.getTransactionAmount() == null
                                ? BigDecimal.ZERO : operationDO.getTransactionAmount(),
                        orderDO.getVersion(),
                        CHANNEL_MATCH_MATCHED);
                return updated == 1;
            }
            PaymentCreateResultDTO resultDTO = new PaymentCreateResultDTO();
            resultDTO.setTransactionId(operationDO.getTransactionId());
            resultDTO.setTransactionType(operationDO.getTransactionType());
            resultDTO.setAmount(operationDO.getTransactionAmount() == null
                    ? null
                    : operationDO.getTransactionAmount().movePointRight(orderDO.getCurrencyExponent() == null ? 0 : orderDO.getCurrencyExponent()).longValue());
            updateSourceOrderAmount(
                    orderDO,
                    resultDTO,
                    zeroIfNull(operationDO.getLabelAmount()),
                    zeroIfNull(operationDO.getTransactionAmount()));
            return true;
        }
        if (StringUtils.hasText(operationDO.getSourceTransactionId())) {
            return false;
        }
        int updated = transactionOrderMapper.completeStatus(
                orderDO.getOperationId(),
                orderDO.getTransactionDateTime(),
                operationDO.getTransactionId(),
                orderDO.getVersion(),
                targetTransactionStatus,
                PaymentProcessStageEnum.FINISHED.getCode(),
                failReasonCode,
                failReasonMessage,
                failReasonCode,
                failReasonCode,
                CHANNEL_MATCH_MATCHED);
        return updated == 1;
    }

    /**
     * 更新首次交易渠道请求记录。
     */
    private void updateInitialChannelRequest(PaymentCreateCommandDTO commandDTO,
                                             PaymentRouteResultDTO routeResultDTO,
                                             PaymentChannelInvokeResultDTO invokeResultDTO,
                                             PaymentCreateResultDTO resultDTO,
                                             LocalDateTime now) {
        TransactionChannelRequestDO requestDO = transactionChannelRequestMapper.selectByRequestId(
                invokeResultDTO.getRequestId(), commandDTO.getTransactionDateTime());
        if (requestDO == null) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND.getCode(), "channel request fact can not be found");
        }
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        Map<String, String> rawResponse = response == null ? Map.of() : response.getRawResponse();
        int updated = transactionChannelRequestMapper.updateStatusLogical(
                invokeResultDTO.getRequestId(),
                commandDTO.getTransactionDateTime(),
                requestDO.getVersion(),
                List.of("INIT", "SENT", "TIMEOUT", "FAILED"),
                invokeResultDTO.getRequestStatus(),
                rawResponse.get("result"),
                rawResponse.get("gatewayCode"),
                rawResponse.get("acquirerCode"),
                rawResponse.get("acquirerMessage"),
                response == null ? null : response.getRawChannelStatus(),
                PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus()) ? 1 : 0,
                resultDTO.getStatus(),
                firstText(invokeResultDTO.getExceptionMessage(), resultDTO.getFailReasonCode(), resultDTO.getFailReasonMessage()),
                invokeResultDTO.getResponseTime() == null ? now : invokeResultDTO.getResponseTime(),
                invokeResultDTO.getDurationMillis());
        boolean preChannelFailureAlreadyClaimed = "FAILED".equals(requestDO.getRequestStatus())
                && "FAILED".equals(invokeResultDTO.getRequestStatus())
                && invokeResultDTO.getChannelResponse() == null
                && PaymentTransactionStatusEnum.FAILED.getCode().equals(resultDTO.getStatus());
        if (updated != 1 && !preChannelFailureAlreadyClaimed) {
            TransactionChannelRequestDO currentRequestDO = transactionChannelRequestMapper.selectByRequestId(
                    invokeResultDTO.getRequestId(), commandDTO.getTransactionDateTime());
            if (isRequestResultConflict(currentRequestDO, invokeResultDTO, resultDTO)) {
                throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "channel request state has changed");
            }
        }
        updateChannelRequestIdentity(invokeResultDTO, commandDTO.getTransactionDateTime(), requestDO, updated);
        log.info("支付渠道请求结果已更新, event: PAYMENT_CHANNEL_REQUEST_DB_UPDATED, stage: CHANNEL_RESULT, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, transactionType: {}, currency: {}, amount: {}, channelCode: {}, channelRequestId: {}, channelTransactionId: {}, requestStatus: {}, platformStatus: {}, channelResultCode: {}, acquirerCode: {}, logicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                commandDTO.getMerchantId(),
                commandDTO.getMerchantOrderNo(),
                resultDTO.getTransactionId(),
                resultDTO.getOperationId(),
                resultDTO.getTransactionType(),
                resultDTO.getCurrency(),
                resultDTO.getAmount(),
                routeResultDTO == null ? null : routeResultDTO.getChannelCode(),
                invokeResultDTO.getRequestId(),
                invokeResultDTO.getChannelRequest().getChannelTransactionId(),
                invokeResultDTO.getRequestStatus(),
                resultDTO.getStatus(),
                response == null ? null : response.getChannelResponseCode(),
                response == null ? null : response.getAcquirerReferenceNo(),
                TRANSACTION_CHANNEL_REQUEST_TABLE,
                updated);
        updateChannelInteractionLog(commandDTO, invokeResultDTO, resultDTO, now);
    }

    /**
     * 将渠道响应返回的真实订单身份写回渠道请求事实。
     *
     * <p>状态更新已通过版本 CAS 后，身份回写只接受更新后的版本；响应缺少身份时保留原占位值，
     * 由后续查询或回调继续补齐。</p>
     */
    private void updateChannelRequestIdentity(PaymentChannelInvokeResultDTO invokeResultDTO,
                                              LocalDateTime transactionDateTime,
                                              TransactionChannelRequestDO requestDO,
                                              int statusUpdated) {
        if (statusUpdated != 1
                || invokeResultDTO == null
                || invokeResultDTO.getChannelResponse() == null
                || requestDO == null) {
            return;
        }
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        String channelOrderNo = response.getChannelOrderNo();
        String channelTransactionId = response.getChannelTransactionId();
        if (!StringUtils.hasText(channelOrderNo) && !StringUtils.hasText(channelTransactionId)) {
            return;
        }
        transactionChannelRequestMapper.updateChannelIdentityLogical(
                invokeResultDTO.getRequestId(),
                transactionDateTime,
                requestDO.getVersion() + 1,
                channelOrderNo,
                channelTransactionId);
    }

    /**
     * 更新渠道交互审计日志。
     */
    private void updateChannelInteractionLog(PaymentCreateCommandDTO commandDTO,
                                             PaymentChannelInvokeResultDTO invokeResultDTO,
                                             PaymentCreateResultDTO resultDTO,
                                             LocalDateTime now) {
        if (commandDTO == null || invokeResultDTO == null || !StringUtils.hasText(invokeResultDTO.getRequestId())) {
            return;
        }
        TransactionChannelInteractionLogDO logDO = buildChannelInteractionLog(commandDTO, invokeResultDTO, resultDTO, now);
        int updated = transactionChannelInteractionLogMapper.updateByRequestIdLogical(
                invokeResultDTO.getRequestId(),
                commandDTO.getTransactionDateTime(),
                logDO.getInteractionType(),
                logDO.getHttpMethod(),
                logDO.getRequestUrlMasked(),
                logDO.getHttpStatus(),
                logDO.getRequestHeaderJsonMasked(),
                logDO.getRequestBodyJsonMasked(),
                logDO.getResponseHeaderJsonMasked(),
                logDO.getResponseBodyJsonMasked(),
                logDO.getExceptionType(),
                logDO.getExceptionMessage(),
                logDO.getDurationMillis(),
                logDO.getInteractionTime());
        if (updated > 1) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "duplicate channel interaction facts found");
        }
        int affectedRows = updated;
        if (updated == 0) {
            TransactionChannelInteractionLogDO current = transactionChannelInteractionLogMapper.selectByRequestId(
                    invokeResultDTO.getRequestId(), commandDTO.getTransactionDateTime());
            if (current == null) {
                throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND.getCode(), "channel interaction fact can not be found");
            }
            if (!hasSameChannelInteractionResult(current, logDO)) {
                throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "channel interaction result has changed");
            }
        }
        log.info("支付渠道交互审计已保存, event: PAYMENT_CHANNEL_INTERACTION_LOG_SAVED, stage: CHANNEL_RESULT, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, transactionType: {}, channelRequestId: {}, httpStatus: {}, durationMs: {}, logicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                commandDTO.getMerchantId(),
                commandDTO.getMerchantOrderNo(),
                resultDTO == null ? null : resultDTO.getTransactionId(),
                resultDTO == null ? null : resultDTO.getOperationId(),
                resultDTO == null ? null : resultDTO.getTransactionType(),
                invokeResultDTO.getRequestId(),
                logDO.getHttpStatus(),
                logDO.getDurationMillis(),
                TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE,
                affectedRows);
    }

    /**
     * 判断已落库的首个渠道结果是否与本次重复结果完全一致。
     * 交互时间属于落库审计时间，不参与业务幂等比较；其余结果字段发生差异时必须拒绝覆盖。
     *
     * @param current 已落库渠道交互事实
     * @param incoming 本次准备回填的渠道结果
     * @return true 表示本次为同结果幂等重放
     */
    private boolean hasSameChannelInteractionResult(TransactionChannelInteractionLogDO current,
                                                    TransactionChannelInteractionLogDO incoming) {
        return Objects.equals(current.getInteractionType(), incoming.getInteractionType())
                && Objects.equals(current.getHttpMethod(), incoming.getHttpMethod())
                && Objects.equals(current.getRequestUrlMasked(), incoming.getRequestUrlMasked())
                && Objects.equals(current.getHttpStatus(), incoming.getHttpStatus())
                && Objects.equals(current.getRequestHeaderJsonMasked(), incoming.getRequestHeaderJsonMasked())
                && Objects.equals(current.getRequestBodyJsonMasked(), incoming.getRequestBodyJsonMasked())
                && Objects.equals(current.getResponseHeaderJsonMasked(), incoming.getResponseHeaderJsonMasked())
                && Objects.equals(current.getResponseBodyJsonMasked(), incoming.getResponseBodyJsonMasked())
                && Objects.equals(current.getExceptionType(), incoming.getExceptionType())
                && Objects.equals(current.getExceptionMessage(), incoming.getExceptionMessage())
                && Objects.equals(current.getDurationMillis(), incoming.getDurationMillis());
    }

    /**
     * 判断渠道请求结果是否发生并发冲突。
     */
    private boolean isRequestResultConflict(TransactionChannelRequestDO requestDO,
                                            PaymentChannelInvokeResultDTO invokeResultDTO,
                                            PaymentCreateResultDTO resultDTO) {
        return requestDO == null
                || !"SUCCESS".equals(requestDO.getRequestStatus())
                || !PaymentTransactionStatusEnum.SUCCESS.getCode().equals(requestDO.getPlatformResultCode())
                || invokeResultDTO == null
                || !"SUCCESS".equals(invokeResultDTO.getRequestStatus())
                || resultDTO == null
                || !PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus());
    }

    /**
     * 更新商户 API 最终响应事实。
     */
    private void updateMerchantApiFinalResult(PaymentCreateCommandDTO commandDTO,
                                              PaymentCreateResultDTO resultDTO,
                                              LocalDateTime now) {
        if (transactionMerchantApiInteractionLogMapper == null
                || commandDTO == null
                || resultDTO == null
                || !StringUtils.hasText(commandDTO.getMerchantRequestPlainJsonMasked())) {
            return;
        }
        transactionMerchantApiInteractionLogMapper.updateFinalResultLogical(
                resultDTO.getTransactionId(),
                commandDTO.getTransactionDateTime(),
                commandDTO.getRequestId(),
                resultDTO.getStatus(),
                resultDTO.getStatus(),
                resolveMerchantResponseCode(resultDTO),
                resolveMerchantResponseMessage(resultDTO),
                safeLength(transactionInteractionJson(merchantVisiblePayload(commandDTO, resultDTO)), 16_000),
                now,
                resolveDurationMillis(commandDTO.getOpenApiRequestTime(), now));
    }

    /**
     * 判断原渠道请求结果是否发生并发冲突。
     */
    private boolean isOriginalRequestResultConflict(TransactionChannelRequestDO requestDO, String platformResultCode) {
        return requestDO == null
                || !PaymentTransactionStatusEnum.SUCCESS.getCode().equals(requestDO.getPlatformResultCode())
                || !PaymentTransactionStatusEnum.SUCCESS.getCode().equals(platformResultCode);
    }

    /**
     * 以动作版本 CAS 收口首次交易终态。
     *
     * <p>只有动作 CAS 胜出方才能继续更新主单、金额累计、状态历史和通知；失败方必须回读权威结果。</p>
     */
    private boolean completeInitialTerminalStatus(TransactionOperationDO operationDO,
                                                  TransactionOrderDO orderDO,
                                                  PaymentChannelInvokeResultDTO invokeResultDTO,
                                                  PaymentCreateResultDTO resultDTO) {
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        int operationUpdated = transactionOperationMapper.completeStatus(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion(),
                resultDTO.getStatus(),
                resultDTO.getProcessStage(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonMessage(),
                response == null ? null : response.getRawChannelStatus(),
                response == null ? null : response.getChannelResponseCode(),
                response == null ? null : response.getChannelResponseMessage(),
                response == null ? null : response.getAuthCode(),
                response == null ? null : response.getRrn(),
                response == null ? null : response.getAcquirerReferenceNo(),
                CHANNEL_MATCH_NOT_REQUIRED);
        if (operationUpdated != 1) {
            return false;
        }
        updateOperationChannelIdentity(operationDO, invokeResultDTO);
        updateInitialOrderChannelIdentity(
                operationDO,
                response == null ? null : response.getChannelOrderNo());
        boolean success = PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus());
        if (success) {
            int orderUpdated = transactionOrderMapper.markInitialSuccess(
                    orderDO.getOperationId(),
                    orderDO.getTransactionDateTime(),
                    resultDTO.getTransactionId(),
                    operationDO.getLabelAmount() == null
                            ? BigDecimal.ZERO : operationDO.getLabelAmount(),
                    operationDO.getTransactionAmount() == null
                            ? BigDecimal.ZERO : operationDO.getTransactionAmount(),
                    orderDO.getVersion(),
                    CHANNEL_MATCH_NOT_REQUIRED);
            if (orderUpdated != 1) {
                throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "order state has changed");
            }
            return true;
        }
        int orderUpdated = transactionOrderMapper.completeStatus(
                orderDO.getOperationId(),
                orderDO.getTransactionDateTime(),
                resultDTO.getTransactionId(),
                orderDO.getVersion(),
                resultDTO.getStatus(),
                resultDTO.getProcessStage(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonMessage(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonCode(),
                CHANNEL_MATCH_NOT_REQUIRED);
        if (orderUpdated != 1) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "order state has changed");
        }
        return true;
    }

    /**
     * 更新首次交易的非终态结果。
     */
    private boolean updateInitialNonTerminalStatus(TransactionOperationDO operationDO,
                                                   PaymentChannelInvokeResultDTO invokeResultDTO,
                                                   PaymentCreateResultDTO resultDTO,
                                                   LocalDateTime now) {
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        int updated = transactionOperationMapper.updateNonTerminalChannelResult(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion(),
                resultDTO.getStatus(),
                resultDTO.getProcessStage(),
                resultDTO.getPendingReasonCode(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonMessage(),
                response == null ? null : response.getRawChannelStatus(),
                response == null ? null : response.getChannelResponseCode(),
                response == null ? null : response.getChannelResponseMessage(),
                invokeResultDTO.getRequestId(),
                now);
        if (updated == 1) {
            updateOperationChannelIdentity(operationDO, invokeResultDTO);
            updateInitialOrderChannelIdentity(
                    operationDO,
                    response == null ? null : response.getChannelOrderNo());
        }
        log.info("支付交易状态已更新, event: PAYMENT_STATUS_DB_UPDATED, stage: STATUS_RESULT, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, sourceTransactionId: {}, transactionType: {}, currency: {}, amount: {}, channelCode: {}, channelRequestId: {}, channelTransactionId: {}, platformStatus: {}, channelResultCode: {}, logicalTable: {}, affectedRows: {}, statusBefore: {}, statusAfter: {}",
                TraceContext.getTraceId(),
                operationDO.getMerchantId(),
                operationDO.getMerchantOrderNo(),
                operationDO.getTransactionId(),
                operationDO.getOperationId(),
                operationDO.getSourceTransactionId(),
                operationDO.getTransactionType(),
                operationDO.getTransactionCurrency(),
                operationDO.getTransactionAmount(),
                operationDO.getChannelCode(),
                invokeResultDTO.getRequestId(),
                operationDO.getChannelTransactionId(),
                resultDTO.getStatus(),
                response == null ? null : response.getChannelResponseCode(),
                TRANSACTION_OPERATION_TABLE,
                updated,
                operationDO.getTransactionStatus(),
                resultDTO.getStatus());
        return updated == 1;
    }

    /**
     * 以动作版本 CAS 完成请款终态，并在成功后同步原交易可用金额、金额变动事实、状态历史和通知任务。
     * <p>
     * 只有动作单 CAS 更新成功才允许修改原主单累计金额；返回 false 表示并发回调或查询已抢先完成，
     * 调用方必须复用数据库终态，禁止再次累计请款金额。
     */
    private boolean completeCaptureTerminalStatus(TransactionOperationDO operationDO,
                                                  TransactionOrderDO sourceOrderDO,
                                                  PaymentCreateCommandDTO commandDTO,
                                                  PaymentRouteResultDTO routeResultDTO,
                                                  PaymentChannelInvokeResultDTO invokeResultDTO,
                                                  PaymentCreateResultDTO resultDTO,
                                                  int currencyExponent,
                                                  LocalDateTime now) {
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        int operationUpdated = transactionOperationMapper.completeStatus(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion(),
                resultDTO.getStatus(),
                resultDTO.getProcessStage(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonMessage(),
                response == null ? null : response.getRawChannelStatus(),
                response == null ? null : response.getChannelResponseCode(),
                response == null ? null : response.getChannelResponseMessage(),
                response == null ? null : response.getAuthCode(),
                response == null ? null : response.getRrn(),
                response == null ? null : response.getAcquirerReferenceNo(),
                CHANNEL_MATCH_NOT_REQUIRED);
        if (operationUpdated != 1) {
            return false;
        }
        updateOperationChannelIdentity(operationDO, invokeResultDTO);
        TransactionOperationDO mergedOperation = mergeOperationResult(operationDO, invokeResultDTO, resultDTO);
        if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus())) {
            updateSourceOrderAmount(
                    sourceOrderDO,
                    resultDTO,
                    zeroIfNull(mergedOperation.getLabelAmount()),
                    zeroIfNull(mergedOperation.getTransactionAmount()));
            recordAmountChange(mergedOperation, sourceOrderDO, now);
        }
        insertCallbackStateAndFlow(mergedOperation,
                sourceOrderDO,
                invokeResultDTO.getRequestId(),
                resultDTO.getStatus(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonMessage(),
                PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus()),
                now);
        activateMerchantNotification(operationDO, resultDTO.getStatus(), resultDTO.getFailReasonCode(), resultDTO.getFailReasonMessage(), now);
        synchronizeTerminalIdempotencyStatus(resultDTO.getTransactionId(), resultDTO.getStatus());
        return true;
    }

    /**
     * 在交易终态事实所在事务内同步幂等状态，避免进程在事务提交后、响应快照补写前退出时遗留 PROCESSING。
     *
     * <p>这里只推进稳定终态；完整响应快照仍由外层请求编排补写。重复请求会以幂等表终态覆盖旧快照状态。</p>
     */
    private void synchronizeTerminalIdempotencyStatus(String transactionId, String transactionStatus) {
        if (transactionIdempotencyService == null
                || (!PaymentTransactionStatusEnum.SUCCESS.getCode().equals(transactionStatus)
                && !PaymentTransactionStatusEnum.FAILED.getCode().equals(transactionStatus))) {
            return;
        }
        transactionIdempotencyService.synchronizeInitialTransactionStatus(transactionId, transactionStatus);
    }

    /**
     * 保存请款类非终态渠道结果。
     *
     * <p>先用动作版本 CAS 保持 PROCESSING/PENDING，再写渠道身份和审计事实；不会提前累计请款金额。</p>
     */
    private boolean updateCaptureNonTerminalStatus(TransactionOperationDO operationDO,
                                                   TransactionOrderDO sourceOrderDO,
                                                   PaymentCreateCommandDTO commandDTO,
                                                   PaymentRouteResultDTO routeResultDTO,
                                                   PaymentChannelInvokeResultDTO invokeResultDTO,
                                                   PaymentCreateResultDTO resultDTO,
                                                   int currencyExponent,
                                                   LocalDateTime now) {
        boolean updated = updateInitialNonTerminalStatus(operationDO, invokeResultDTO, resultDTO, now);
        if (!updated) {
            return false;
        }
        updateOperationChannelIdentity(operationDO, invokeResultDTO);
        insertCallbackStateAndFlow(mergeOperationResult(operationDO, invokeResultDTO, resultDTO),
                sourceOrderDO,
                invokeResultDTO.getRequestId(),
                resultDTO.getStatus(),
                resultDTO.getFailReasonCode(),
                resultDTO.getFailReasonMessage(),
                false,
                now);
        return true;
    }

    /**
     * 合并交易动作事实与渠道调用结果。
     */
    private TransactionOperationDO mergeOperationResult(TransactionOperationDO source,
                                                       PaymentChannelInvokeResultDTO invokeResultDTO,
                                                       PaymentCreateResultDTO resultDTO) {
        TransactionOperationDO target = new TransactionOperationDO();
        target.setId(source.getId());
        target.setOperationId(source.getOperationId());
        target.setTransactionId(source.getTransactionId());
        target.setSourceTransactionId(source.getSourceTransactionId());
        target.setMerchantId(source.getMerchantId());
        target.setMerchantOrderNo(source.getMerchantOrderNo());
        target.setMerchantOrderId(source.getMerchantOrderId());
        target.setMerchantOperationNo(source.getMerchantOperationNo());
        target.setIngressClientIp(source.getIngressClientIp());
        target.setIngressClientIpHash(source.getIngressClientIpHash());
        target.setDescription(source.getDescription());
        target.setTransactionType(source.getTransactionType());
        target.setTransactionStatus(resultDTO.getStatus());
        target.setProcessStage(resultDTO.getProcessStage());
        target.setPendingReasonCode(resultDTO.getPendingReasonCode());
        target.setFailReasonCode(resultDTO.getFailReasonCode());
        target.setFailReasonMessage(resultDTO.getFailReasonMessage());
        target.setLabelAmount(source.getLabelAmount());
        target.setLabelCurrency(source.getLabelCurrency());
        target.setLabelCurrencyExponent(source.getLabelCurrencyExponent());
        target.setTransactionAmount(source.getTransactionAmount());
        target.setTransactionCurrency(source.getTransactionCurrency());
        target.setCurrencyExponent(source.getCurrencyExponent());
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        target.setChannelCode(firstText(response == null ? null : response.getChannelCode(), source.getChannelCode()));
        target.setChannelOrderNo(firstText(response == null ? null : response.getChannelOrderNo(), source.getChannelOrderNo()));
        target.setChannelTransactionId(firstText(response == null ? null : response.getChannelTransactionId(), source.getChannelTransactionId()));
        target.setChannelStatus(response == null ? source.getChannelStatus() : response.getRawChannelStatus());
        target.setChannelResponseCode(response == null ? source.getChannelResponseCode() : response.getChannelResponseCode());
        target.setChannelResponseMessage(response == null ? source.getChannelResponseMessage() : response.getChannelResponseMessage());
        target.setAuthCode(response == null ? source.getAuthCode() : response.getAuthCode());
        target.setRrn(response == null ? source.getRrn() : response.getRrn());
        target.setAcquirerReferenceNo(response == null ? source.getAcquirerReferenceNo() : response.getAcquirerReferenceNo());
        target.setTransactionDateTime(source.getTransactionDateTime());
        target.setVersion(source.getVersion());
        return target;
    }

    /**
     * 状态 CAS 成功后补写渠道真实身份、授权码和 ARN。
     */
    private void updateOperationChannelIdentity(TransactionOperationDO operationDO,
                                               PaymentChannelInvokeResultDTO invokeResultDTO) {
        if (operationDO == null
                || invokeResultDTO == null
                || invokeResultDTO.getChannelResponse() == null
                || operationDO.getId() == null
                || operationDO.getVersion() == null) {
            return;
        }
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        persistScottAuthorization(operationDO, rawResponseValue(response, "authorizationId"));
        transactionOperationMapper.updateChannelReferencesLogical(
                operationDO.getId(),
                operationDO.getTransactionDateTime(),
                operationDO.getVersion() + 1,
                response.getChannelOrderNo(),
                response.getChannelTransactionId(),
                response.getAuthCode(),
                response.getRrn(),
                response.getAcquirerReferenceNo());
    }

    /**
     * 记录回调或查询勾兑触发的状态历史和流程事件。
     *
     * @param operationDO 被确认动作单
     * @param orderDO 生命周期主单
     * @param callbackId 回调或勾兑事件 ID
     * @param targetTransactionStatus 目标交易状态
     * @param failReasonCode 失败原因码
     * @param failReasonMessage 失败原因描述
     * @param orderUpdated 生命周期主单是否实际完成了状态或金额更新
     * @param now 当前处理时间
     */
    private void insertCallbackStateAndFlow(TransactionOperationDO operationDO,
                                            TransactionOrderDO orderDO,
                                            String callbackId,
                                            String targetTransactionStatus,
                                            String failReasonCode,
                                            String failReasonMessage,
                                            boolean orderUpdated,
                                            LocalDateTime now) {
        boolean followUpOperation = StringUtils.hasText(operationDO.getSourceTransactionId());
        boolean terminal = PaymentTransactionStatusEnum.SUCCESS.getCode().equals(targetTransactionStatus)
                || PaymentTransactionStatusEnum.FAILED.getCode().equals(targetTransactionStatus);
        boolean orderChangeRequired = followUpOperation
                ? PaymentTransactionStatusEnum.SUCCESS.getCode().equals(targetTransactionStatus)
                : terminal;
        String orderTransitionReason = orderUpdated
                ? null
                : orderChangeRequired
                        ? "order state has changed"
                        : "lifecycle order change is not required for this operation result";
        TransactionStatusHistoryDO operationHistory = buildCallbackStatusHistory(
                operationDO, STATUS_OBJECT_OPERATION, callbackId, targetTransactionStatus,
                TRANSITION_SUCCESS, null, now);
        TransactionStatusHistoryDO orderHistory = buildCallbackStatusHistory(
                operationDO, STATUS_OBJECT_ORDER, callbackId, targetTransactionStatus,
                orderUpdated ? TRANSITION_SUCCESS : TRANSITION_IGNORED,
                orderTransitionReason, now);
        transactionStatusHistoryMapper.insertLogical(operationHistory);
        transactionStatusHistoryMapper.insertLogical(orderHistory);
        TransactionFlowEventDO eventDO = new TransactionFlowEventDO();
        eventDO.setFlowEventId(PaymentOrderNoGenerator.nextOrderNo(FLOW_EVENT_PREFIX, operationDO.getTransactionDateTime()));
        eventDO.setTransactionId(operationDO.getTransactionId());
        eventDO.setOperationId(operationDO.getOperationId());
        eventDO.setEventType("CHANNEL_CALLBACK_PROCESSED");
        eventDO.setEventStage("CHANNEL");
        eventDO.setEventStatus("SUCCESS");
        eventDO.setEventName("渠道回调处理");
        eventDO.setEventContent(safeLength("回调状态：" + targetTransactionStatus, 1024));
        eventDO.setPreviousStatus(operationDO.getTransactionStatus());
        eventDO.setCurrentStatus(targetTransactionStatus);
        eventDO.setOperatorType("CHANNEL");
        eventDO.setReferenceType("CALLBACK");
        eventDO.setReferenceId(callbackId);
        eventDO.setErrorCode(failReasonCode);
        eventDO.setErrorMessage(safeLength(failReasonMessage, 512));
        fillProcessorNodeAudit(eventDO);
        eventDO.setEventTime(now);
        fillTransactionTime(eventDO, operationDO.getTransactionDateTime());
        eventDO.setCreateTime(now);
        transactionFlowEventMapper.insertLogical(eventDO);
    }

    /**
     * 记录被终态保护或版本冲突拦截的回调状态历史。
     *
     * @param operationDO 被回调动作单
     * @param callbackId 回调或勾兑事件 ID
     * @param targetTransactionStatus 目标状态
     * @param transitionResult 流转结果
     * @param failReason 拦截原因
     */
    private void recordCallbackStatusHistory(TransactionOperationDO operationDO,
                                             String callbackId,
                                             String targetTransactionStatus,
                                             String transitionResult,
                                             String failReason) {
        if (operationDO == null || operationDO.getTransactionDateTime() == null) {
            return;
        }
        TransactionStatusHistoryDO historyDO = buildCallbackStatusHistory(
                operationDO, STATUS_OBJECT_OPERATION, callbackId, targetTransactionStatus,
                transitionResult, failReason, LocalDateTime.now());
        transactionStatusHistoryMapper.insertLogical(historyDO);
    }

    /**
     * 构造回调或查询勾兑对应的状态历史。
     *
     * @param operationDO 交易动作单
     * @param statusObject 状态对象，主单或动作单
     * @param callbackId 回调或勾兑事件 ID
     * @param targetTransactionStatus 目标状态
     * @param transitionResult 流转结果
     * @param failReason 失败或忽略原因
     * @param now 当前处理时间
     * @return 状态历史记录
     */
    private TransactionStatusHistoryDO buildCallbackStatusHistory(TransactionOperationDO operationDO,
                                                                  String statusObject,
                                                                  String callbackId,
                                                                  String targetTransactionStatus,
                                                                  String transitionResult,
                                                                  String failReason,
                                                                  LocalDateTime now) {
        TransactionStatusHistoryDO historyDO = new TransactionStatusHistoryDO();
        historyDO.setStatusHistoryId(PaymentOrderNoGenerator.nextOrderNo(STATUS_HISTORY_PREFIX, operationDO.getTransactionDateTime()));
        historyDO.setTransactionId(operationDO.getTransactionId());
        historyDO.setOperationId(operationDO.getOperationId());
        historyDO.setStatusObject(statusObject);
        historyDO.setFromStatus(operationDO.getTransactionStatus());
        historyDO.setToStatus(targetTransactionStatus);
        historyDO.setTriggerType(TRIGGER_TYPE_CHANNEL_CALLBACK);
        historyDO.setTriggerId(callbackId);
        historyDO.setTransitionResult(transitionResult);
        historyDO.setFailReason(safeLength(failReason, 512));
        historyDO.setVersionBefore(operationDO.getVersion());
        historyDO.setVersionAfter(operationDO.getVersion() == null ? null : operationDO.getVersion() + 1);
        historyDO.setStatusTime(now);
        fillTransactionTime(historyDO, operationDO.getTransactionDateTime());
        historyDO.setCreateTime(now);
        return historyDO;
    }

    /**
     * 激活待发送商户通知。
     * <p>
     * 只有主单状态或动作终态被成功推进后才激活通知，避免 AUTHORIZED 这类非终态事件提前通知商户成功。
     *
     * @param operationDO 交易动作单
     * @param targetTransactionStatus 目标交易状态
     * @param failReasonCode 失败原因码
     * @param failReasonMessage 失败原因描述
     * @param now 当前处理时间
     */
    private void activateMerchantNotification(TransactionOperationDO operationDO,
                                              String targetTransactionStatus,
                                              String failReasonCode,
                                              String failReasonMessage,
                                              LocalDateTime now) {
        activateMerchantNotification(operationDO, targetTransactionStatus, failReasonCode, failReasonMessage, now, null);
    }

    private void activateMerchantNotification(TransactionOperationDO operationDO,
                                              String targetTransactionStatus,
                                              String failReasonCode,
                                              String failReasonMessage,
                                              LocalDateTime now,
                                              String walletMethod) {
        TransactionMerchantNotificationDO pendingNotification =
                transactionMerchantNotificationMapper.selectPendingActivation(
                        operationDO.getTransactionId(), operationDO.getTransactionDateTime(), INITIAL_VERSION);
        // 通知载荷只使用商户受众投影，禁止携带渠道原始 message、内部异常或管理端诊断细节。
        MerchantNotificationPayload payload = merchantVisiblePayload(operationDO, targetTransactionStatus, failReasonCode);
        if (StringUtils.hasText(walletMethod)) {
            payload.getTransactionInfo().setPaymentMethod(walletMethod);
        }
        String callbackPayloadJson = JsonUtils.toJsonString(payload);
        LocalDateTime firstDeliveryTime = now.plusSeconds(
                MerchantNotificationInitialDeliveryService.INITIAL_DELIVERY_DELAY_SECONDS);
        // 初始版本条件保证通知只激活一次；调度器仅在激活成功后登记提交后发送任务。
        int affectedRows = transactionMerchantNotificationMapper.activateByTransactionId(
                pendingNotification == null ? null : pendingNotification.getId(),
                operationDO.getTransactionId(),
                operationDO.getTransactionDateTime(),
                INITIAL_VERSION,
                callbackPayloadJson,
                SensitiveDataMaskUtils.maskJsonSafely(callbackPayloadJson),
                firstDeliveryTime,
                now);
        if (affectedRows == 1
                && pendingNotification != null
                && merchantNotificationInitialDeliveryService != null) {
            merchantNotificationInitialDeliveryService.schedule(
                    pendingNotification, INITIAL_VERSION + 1, now);
        }
        log.info("支付商户通知已激活, event: PAYMENT_MERCHANT_NOTIFY_ACTIVATED, stage: NOTIFY_CREATE, traceId: {}, transactionId: {}, operationId: {}, merchantId: {}, merchantOrderNo: {}, platformStatus: {}, logicalTable: {}, affectedRows: {}, willNotify: {}",
                TraceContext.getTraceId(),
                operationDO.getTransactionId(),
                operationDO.getOperationId(),
                operationDO.getMerchantId(),
                operationDO.getMerchantOrderNo(),
                targetTransactionStatus,
                TRANSACTION_MERCHANT_NOTIFICATION_TABLE,
                affectedRows,
                affectedRows > 0);
    }

    /**
     * 根据交易结果判断是否还需要渠道查询勾兑。
     *
     * @param resultDTO 交易结果
     * @return 勾兑状态
     */
    private String resolveChannelMatchStatus(PaymentCreateResultDTO resultDTO) {
        return resultDTO == null ? CHANNEL_MATCH_PENDING : resolveChannelMatchStatus(resultDTO.getStatus());
    }

    /**
     * 根据平台状态判断是否还需要渠道查询勾兑。
     *
     * @param transactionStatus 平台交易状态
     * @return 勾兑状态
     */
    private String resolveChannelMatchStatus(String transactionStatus) {
        return PaymentTransactionStatusEnum.SUCCESS.getCode().equals(transactionStatus)
                || PaymentTransactionStatusEnum.FAILED.getCode().equals(transactionStatus)
                ? CHANNEL_MATCH_NOT_REQUIRED
                : CHANNEL_MATCH_PENDING;
    }

    /**
     * 成功后续交易回写生命周期汇总金额。
     *
     * @param sourceOrderDO 原生命周期主单
     * @param resultDTO 后续交易结果
     * @param labelAmount 本次动作标签金额
     * @param transactionAmount 本次动作渠道交易金额
     */
    private int updateSourceOrderAmount(TransactionOrderDO sourceOrderDO,
                                        PaymentCreateResultDTO resultDTO,
                                        BigDecimal labelAmount,
                                        BigDecimal transactionAmount) {
        int updated;
        if (PaymentTransactionTypeEnum.CAPTURE.getCode().equals(resultDTO.getTransactionType())
                || PaymentTransactionTypeEnum.PRE_AUTH_COMPLETION.getCode().equals(resultDTO.getTransactionType())) {
            updated = transactionOrderMapper.increaseCapturedAmount(
                    sourceOrderDO.getOperationId(), sourceOrderDO.getTransactionDateTime(),
                    resultDTO.getTransactionId(), labelAmount, transactionAmount, sourceOrderDO.getVersion());
        } else if (PaymentTransactionTypeEnum.REFUND.getCode().equals(resultDTO.getTransactionType())) {
            updated = transactionOrderMapper.increaseRefundedAmount(
                    sourceOrderDO.getOperationId(), sourceOrderDO.getTransactionDateTime(),
                    resultDTO.getTransactionId(), labelAmount, transactionAmount, sourceOrderDO.getVersion());
        } else if (PaymentTransactionTypeEnum.INCREMENTAL_AUTHORIZATION.getCode().equals(resultDTO.getTransactionType())) {
            updated = transactionOrderMapper.increaseAuthorizedAmount(
                    sourceOrderDO.getOperationId(), sourceOrderDO.getTransactionDateTime(),
                    resultDTO.getTransactionId(), labelAmount, transactionAmount, sourceOrderDO.getVersion());
        } else if (PaymentTransactionTypeEnum.VOID.getCode().equals(resultDTO.getTransactionType())) {
            BigDecimal labelCancelAmount = remainingLabelAuthorizedAmount(sourceOrderDO);
            BigDecimal transactionCancelAmount = remainingAuthorizedAmount(sourceOrderDO);
            updated = transactionOrderMapper.markVoidSuccess(
                    sourceOrderDO.getOperationId(), sourceOrderDO.getTransactionDateTime(),
                    resultDTO.getTransactionId(), labelCancelAmount, transactionCancelAmount, sourceOrderDO.getVersion());
        } else {
            updated = 1;
        }
        if (updated != 1) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "source transaction state has changed");
        }
        log.info("支付生命周期双口径累计金额已更新, event: PAYMENT_AMOUNT_CHANGED, stage: AMOUNT_UPDATE, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, sourceTransactionId: {}, transactionType: {}, labelCurrency: {}, labelAmount: {}, transactionCurrency: {}, transactionAmount: {}, logicalTable: {}, affectedRows: {}, labelAuthorizedBefore: {}, labelCapturedBefore: {}, labelRefundedBefore: {}, labelAvailableCaptureBefore: {}, labelAvailableRefundBefore: {}, authorizedBefore: {}, capturedBefore: {}, refundedBefore: {}, availableCaptureBefore: {}, availableRefundBefore: {}",
                TraceContext.getTraceId(),
                sourceOrderDO.getMerchantId(),
                sourceOrderDO.getMerchantOrderNo(),
                resultDTO.getTransactionId(),
                sourceOrderDO.getOperationId(),
                resultDTO.getSourceTransactionId(),
                resultDTO.getTransactionType(),
                sourceOrderDO.getLabelCurrency(),
                labelAmount,
                sourceOrderDO.getTransactionCurrency(),
                transactionAmount,
                TRANSACTION_ORDER_TABLE,
                updated,
                sourceOrderDO.getLabelAuthorizedAmount(),
                sourceOrderDO.getLabelCapturedAmount(),
                sourceOrderDO.getLabelRefundedAmount(),
                sourceOrderDO.getLabelAvailableCaptureAmount(),
                sourceOrderDO.getLabelAvailableRefundAmount(),
                sourceOrderDO.getAuthorizedAmount(),
                sourceOrderDO.getCapturedAmount(),
                sourceOrderDO.getRefundedAmount(),
                sourceOrderDO.getAvailableCaptureAmount(),
                sourceOrderDO.getAvailableRefundAmount());
        return updated;
    }

    /**
     * 计算原交易剩余可授权金额。
     */
    private BigDecimal remainingAuthorizedAmount(TransactionOrderDO sourceOrderDO) {
        BigDecimal authorizedAmount = sourceOrderDO.getAuthorizedAmount() == null
                ? BigDecimal.ZERO : sourceOrderDO.getAuthorizedAmount();
        BigDecimal authorizedCancelAmount = sourceOrderDO.getAuthorizedCancelAmount() == null
                ? BigDecimal.ZERO : sourceOrderDO.getAuthorizedCancelAmount();
        return authorizedAmount.subtract(authorizedCancelAmount);
    }

    /**
     * 计算原交易标签口径剩余可撤销授权金额。
     */
    private BigDecimal remainingLabelAuthorizedAmount(TransactionOrderDO sourceOrderDO) {
        BigDecimal authorizedAmount = zeroIfNull(sourceOrderDO.getLabelAuthorizedAmount());
        BigDecimal authorizedCancelAmount = zeroIfNull(sourceOrderDO.getLabelAuthorizedCancelAmount());
        return authorizedAmount.subtract(authorizedCancelAmount);
    }

    /**
     * 记录渠道请求和交互审计。
     * <p>
     * 即使渠道请求异常也要保留请求摘要和脱敏日志，便于后续查询勾兑、人工排查和资金状态追踪。
     *
     * @param commandDTO 交易命令
     * @param routeResultDTO 渠道路由结果
     * @param invokeResultDTO 渠道调用上下文
     * @param resultDTO 平台交易结果
     * @param now 当前处理时间
     */
    private void recordChannelAudit(PaymentCreateCommandDTO commandDTO,
                                    PaymentRouteResultDTO routeResultDTO,
                                    PaymentChannelInvokeResultDTO invokeResultDTO,
                                    PaymentCreateResultDTO resultDTO,
                                    LocalDateTime now) {
        if (invokeResultDTO == null || invokeResultDTO.getChannelRequest() == null) {
            return;
        }
        TransactionChannelRequestDO requestDO = buildChannelRequest(
                commandDTO, routeResultDTO, invokeResultDTO, resultDTO, now);
        TransactionChannelInteractionLogDO interactionDO = buildChannelInteractionLog(
                commandDTO, invokeResultDTO, resultDTO, now);
        int requestRows = transactionChannelRequestMapper.insertLogical(requestDO);
        int interactionRows = transactionChannelInteractionLogMapper.insertLogical(interactionDO);
        log.info("支付渠道审计事实已保存, event: PAYMENT_CHANNEL_AUDIT_SAVED, stage: CHANNEL_AUDIT, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, transactionType: {}, currency: {}, amount: {}, channelCode: {}, channelMidId: {}, channelRequestId: {}, channelTransactionId: {}, platformStatus: {}, logicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                commandDTO.getMerchantId(),
                commandDTO.getMerchantOrderNo(),
                resultDTO.getTransactionId(),
                resultDTO.getOperationId(),
                resultDTO.getTransactionType(),
                resultDTO.getCurrency(),
                resultDTO.getAmount(),
                routeResultDTO == null ? null : routeResultDTO.getChannelCode(),
                routeResultDTO == null ? null : routeResultDTO.getMidConfigId(),
                invokeResultDTO.getRequestId(),
                invokeResultDTO.getChannelRequest().getChannelTransactionId(),
                resultDTO.getStatus(),
                TRANSACTION_CHANNEL_REQUEST_TABLE + "," + TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE,
                requestRows + interactionRows);
    }

    /**
     * 记录交易支付工具摘要。
     * <p>
     * 首次授权/支付从商户请求卡信息提取 BIN、last4 和 hash；后续请款、退款、撤销通常不再上传卡号，
     * 需要从原生命周期支付工具摘要继承，确保交易查询列表每个动作都能展示卡品牌和卡号摘要。
     *
     * @param commandDTO           支付核心交易命令
     * @param resultDTO           交易结果
     * @param operationId         平台内部生命周期关联标识
     * @param transactionId       平台当前交易 ID
     * @param transactionDateTime 交易业务时间
     * @param now                 当前处理时间
     */
    private void recordPaymentMethodInfo(PaymentCreateCommandDTO commandDTO,
                                         PaymentCreateResultDTO resultDTO,
                                         String operationId,
                                         String transactionId,
                                         LocalDateTime transactionDateTime,
                                         LocalDateTime now) {
        recordPaymentMethodInfo(commandDTO, resultDTO, operationId, transactionId, transactionDateTime, now, null);
    }

    /**
     * 记录交易支付工具摘要，并可从原主单继承卡摘要。
     *
     * @param commandDTO          支付核心交易命令
     * @param resultDTO           交易结果
     * @param operationId         平台内部生命周期关联标识
     * @param transactionId       平台当前交易 ID
     * @param transactionDateTime 交易业务时间
     * @param now                 当前处理时间
     * @param sourceOrderDO       原生命周期主单，后续动作可为空
     */
    private void recordPaymentMethodInfo(PaymentCreateCommandDTO commandDTO,
                                         PaymentCreateResultDTO resultDTO,
                                         String operationId,
                                         String transactionId,
                                         LocalDateTime transactionDateTime,
                                         LocalDateTime now,
                                         TransactionOrderDO sourceOrderDO) {
        if (transactionPaymentMethodInfoMapper == null || !StringUtils.hasText(transactionId)) {
            return;
        }
        TransactionPaymentMethodInfoDO infoDO = new TransactionPaymentMethodInfoDO();
        infoDO.setPaymentInfoId(PaymentOrderNoGenerator.nextOrderNo(PAYMENT_INFO_PREFIX, transactionDateTime));
        infoDO.setTransactionId(transactionId);
        infoDO.setOperationId(operationId);
        infoDO.setPaymentMethod(resolvePaymentMethod(commandDTO));
        infoDO.setPaymentBrand(resolvePaymentBrand(commandDTO, resultDTO, sourceOrderDO));
        fillCardSummary(infoDO, commandDTO);
        fillChannelPaymentMethodSummary(infoDO, resultDTO);
        inheritPaymentMethodInfo(infoDO, sourceOrderDO, transactionDateTime);
        fillTransactionTime(infoDO, transactionDateTime);
        infoDO.setCreateTime(now);
        infoDO.setUpdateTime(now);
        int affectedRows = transactionPaymentMethodInfoMapper.insertLogical(infoDO);
        log.info("支付工具脱敏摘要已保存, event: PAYMENT_METHOD_INFO_SAVED, stage: PAYMENT_METHOD, traceId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, transactionType: {}, paymentMethod: {}, paymentBrand: {}, cardBin: {}, cardLast4: {}, logicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                commandDTO == null ? null : commandDTO.getMerchantId(),
                commandDTO == null ? null : commandDTO.getMerchantOrderNo(),
                transactionId,
                operationId,
                resultDTO == null ? null : resultDTO.getTransactionType(),
                infoDO.getPaymentMethod(),
                infoDO.getPaymentBrand(),
                infoDO.getCardBin(),
                infoDO.getCardLast4(),
                TRANSACTION_PAYMENT_METHOD_INFO_TABLE,
                affectedRows);
    }

    /**
     * 从原生命周期支付工具摘要继承卡信息。
     * <p>
     * 请款、退款、撤销等后续动作不会再次携带 PAN/CVV，后台列表和详情需要展示同一张卡的摘要；
     * 这里只复制脱敏或 hash 后的信息，禁止恢复完整卡号。
     *
     * @param target              当前动作支付工具摘要
     * @param sourceOrderDO       原生命周期主单
     * @param transactionDateTime 当前动作交易时间
     */
    private void inheritPaymentMethodInfo(TransactionPaymentMethodInfoDO target,
                                          TransactionOrderDO sourceOrderDO,
                                          LocalDateTime transactionDateTime) {
        if (sourceOrderDO == null || hasCardSummary(target) || !StringUtils.hasText(sourceOrderDO.getOperationId())) {
            return;
        }
        TransactionPaymentMethodInfoDO source = findSourcePaymentMethodInfo(sourceOrderDO, transactionDateTime);
        if (source == null) {
            return;
        }
        target.setPaymentMethod(firstText(target.getPaymentMethod(), source.getPaymentMethod(), sourceOrderDO.getPaymentMethod()));
        target.setPaymentBrand(firstText(target.getPaymentBrand(), source.getPaymentBrand(), sourceOrderDO.getPaymentBrand()));
        target.setCardBin(source.getCardBin());
        target.setCardLast4(source.getCardLast4());
        target.setCardNumberMasked(source.getCardNumberMasked());
        target.setCardholderNameMasked(source.getCardholderNameMasked());
        target.setExpiryMonth(source.getExpiryMonth());
        target.setExpiryYear(source.getExpiryYear());
        target.setTokenId(source.getTokenId());
        target.setWalletType(source.getWalletType());
        target.setPaymentAccountHash(source.getPaymentAccountHash());
        target.setIssuerCountry(source.getIssuerCountry());
        target.setFundingMethod(source.getFundingMethod());
        target.setThreeDsIndicator(source.getThreeDsIndicator());
        target.setCscResult(source.getCscResult());
        target.setAvsResult(source.getAvsResult());
    }

    /**
     * 查询原生命周期最早可用的支付工具摘要。
     *
     * @param sourceOrderDO             原生命周期主单
     * @param actionTransactionDateTime 当前动作交易时间
     * @return 原支付工具摘要
     */
    private TransactionPaymentMethodInfoDO findSourcePaymentMethodInfo(TransactionOrderDO sourceOrderDO,
                                                                       LocalDateTime actionTransactionDateTime) {
        LocalDateTime beginTime = sourceOrderDO.getTransactionDateTime();
        LocalDateTime endTime = actionTransactionDateTime == null ? LocalDateTime.now() : actionTransactionDateTime;
        List<TransactionPaymentMethodInfoDO> rows = transactionPaymentMethodInfoMapper.selectByOperationId(
                sourceOrderDO.getOperationId(), logicalBegin(beginTime), exclusiveEnd(endTime));
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        return rows.stream()
                .filter(this::hasCardSummary)
                .findFirst()
                .orElse(rows.get(0));
    }

    /**
     * 判断支付工具摘要是否包含卡号摘要。
     *
     * @param infoDO 支付工具摘要
     * @return true 表示存在 BIN、last4 或脱敏卡号
     */
    private boolean hasCardSummary(TransactionPaymentMethodInfoDO infoDO) {
        return infoDO != null && (StringUtils.hasText(infoDO.getCardBin())
                || StringUtils.hasText(infoDO.getCardLast4())
                || StringUtils.hasText(infoDO.getCardNumberMasked()));
    }

    /**
     * 解析支付品牌；首次交易优先使用支付核心识别结果，后续动作继承原生命周期主单。
     *
     * @param commandDTO     支付核心交易命令
     * @param sourceOrderDO  原生命周期主单，首次交易为空
     * @return 统一支付品牌枚举
     */
    private String resolvePaymentBrand(PaymentCreateCommandDTO commandDTO,
                                       PaymentCreateResultDTO resultDTO,
                                       TransactionOrderDO sourceOrderDO) {
        return firstText(
                resultDTO == null ? null : resultDTO.getPaymentBrand(),
                commandDTO.getTransactionInfo() == null ? null : commandDTO.getTransactionInfo().getCardBrand(),
                sourceOrderDO == null ? null : sourceOrderDO.getPaymentBrand());
    }

    /**
     * 使用渠道返回的支付工具摘要补充落库字段。
     * <p>
     * MPGS 等渠道会在响应中返回卡品牌、资金类型、发卡国家、CSC 校验结果和脱敏卡号；
     * 这些字段用于后台查询、争议和对账排查，禁止从中恢复完整 PAN。
     *
     * @param infoDO    支付工具摘要
     * @param resultDTO 当前交易结果
     */
    private void fillChannelPaymentMethodSummary(TransactionPaymentMethodInfoDO infoDO,
                                                 PaymentCreateResultDTO resultDTO) {
        if (infoDO == null || resultDTO == null) {
            return;
        }
        infoDO.setPaymentBrand(firstText(resultDTO.getPaymentBrand(), infoDO.getPaymentBrand()));
        infoDO.setCardNumberMasked(firstText(resultDTO.getCardNumberMasked(), infoDO.getCardNumberMasked()));
        fillCardPartsFromMaskedNumber(infoDO, resultDTO.getCardNumberMasked());
        infoDO.setExpiryMonth(firstText(resultDTO.getExpiryMonth(), infoDO.getExpiryMonth()));
        infoDO.setExpiryYear(firstText(resultDTO.getExpiryYear(), infoDO.getExpiryYear()));
        infoDO.setIssuerCountry(firstText(resultDTO.getIssuerCountry(), infoDO.getIssuerCountry()));
        infoDO.setFundingMethod(firstText(resultDTO.getFundingMethod(), infoDO.getFundingMethod()));
        infoDO.setCscResult(firstText(resultDTO.getCscResult(), infoDO.getCscResult()));
    }

    /**
     * 从脱敏卡号解析 BIN 和卡尾号。
     */
    private void fillCardPartsFromMaskedNumber(TransactionPaymentMethodInfoDO infoDO, String cardNumberMasked) {
        if (!StringUtils.hasText(cardNumberMasked)) {
            return;
        }
        String digits = cardNumberMasked.replaceAll("[^0-9]", "");
        if (digits.length() >= 10) {
            infoDO.setCardBin(firstText(infoDO.getCardBin(), digits.substring(0, 6)));
            infoDO.setCardLast4(firstText(infoDO.getCardLast4(), digits.substring(digits.length() - 4)));
        }
    }

    /**
     * 返回第一个有文本内容的字符串。
     *
     * @param values 候选字符串
     * @return 第一个非空白字符串
     */
    private String firstText(String... values) {
        for (String value : values) {
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return null;
    }

    /**
     * 从商户请求卡信息提取脱敏卡摘要。
     * <p>
     * 卡号原文只允许在内存中流向渠道，落库只保存 BIN、last4、脱敏卡号和 SHA-256 hash。
     *
     * @param infoDO     支付工具摘要
     * @param commandDTO 支付核心交易命令
     */
    private void fillCardSummary(TransactionPaymentMethodInfoDO infoDO, PaymentCreateCommandDTO commandDTO) {
        PaymentCreateCommandDTO.CardInfoDTO cardInfoDTO = commandDTO.getCardInfo();
        if (cardInfoDTO == null || !StringUtils.hasText(cardInfoDTO.getCardNo())) {
            return;
        }
        String cardNo = cardInfoDTO.getCardNo().trim();
        infoDO.setCardBin(cardNo.length() >= 6 ? cardNo.substring(0, Math.min(8, cardNo.length())) : cardNo);
        infoDO.setCardLast4(cardNo.length() >= 4 ? cardNo.substring(cardNo.length() - 4) : null);
        infoDO.setCardNumberMasked(SensitiveDataMaskUtils.maskPan(cardNo));
        infoDO.setPaymentAccountHash(sha256Hex(cardNo));
        infoDO.setExpiryMonth(cardInfoDTO.getExpirationMonth());
        infoDO.setExpiryYear(cardInfoDTO.getExpirationYear());
        if (commandDTO.getTransactionInfo() != null) {
            infoDO.setIssuerCountry(commandDTO.getTransactionInfo().getIssuerCountry());
        }
        if (commandDTO.getThreeDsInfo() != null) {
            infoDO.setThreeDsIndicator(commandDTO.getThreeDsInfo().getEci());
        }
    }

    /**
     * 构造渠道请求摘要。
     * <p>
     * 该记录用于后台展示、查询勾兑关联和渠道问题排查，只保存脱敏 URL、请求状态、渠道订单号和响应摘要，
     * 不保存完整卡号、CVV 或渠道密钥。
     *
     * @param commandDTO 交易命令
     * @param routeResultDTO 渠道路由结果
     * @param invokeResultDTO 渠道调用上下文
     * @param resultDTO 平台交易结果
     * @param now 当前处理时间
     * @return 渠道请求摘要
     */
    private TransactionChannelRequestDO buildChannelRequest(PaymentCreateCommandDTO commandDTO,
                                                            PaymentRouteResultDTO routeResultDTO,
                                                            PaymentChannelInvokeResultDTO invokeResultDTO,
                                                            PaymentCreateResultDTO resultDTO,
                                                            LocalDateTime now) {
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        TransactionChannelRequestDO requestDO = new TransactionChannelRequestDO();
        requestDO.setRequestId(invokeResultDTO.getRequestId());
        requestDO.setTransactionId(resultDTO.getTransactionId());
        requestDO.setOperationId(resultDTO.getOperationId());
        requestDO.setChannelId(routeResultDTO == null ? null : routeResultDTO.getChannelId());
        requestDO.setChannelCode(resolveChannelCode(routeResultDTO, response));
        requestDO.setChannelMidConfigId(routeResultDTO == null ? null : routeResultDTO.getMidConfigId());
        requestDO.setTransactionType(resultDTO.getTransactionType());
        requestDO.setRequestScene(invokeResultDTO.getRequestScene());
        requestDO.setChannelMatchFlag(0);
        requestDO.setRequestStatus(invokeResultDTO.getRequestStatus());
        boolean walletSimulation = CheckoutWalletSimulationService.isSimulationOrder(
                requestDO.getChannelCode(), invokeResultDTO.getChannelRequest().getChannelOrderNo());
        boolean scottInitialRequest = "SCOTT_CHANNEL_A".equalsIgnoreCase(requestDO.getChannelCode())
                && "INIT".equals(requestDO.getRequestStatus());
        if (walletSimulation) {
            requestDO.setChannelMerchantReference(invokeResultDTO.getChannelRequest().getExtension().get("channelMerchantReference"));
            requestDO.setChannelNotifyUrl(invokeResultDTO.getChannelRequest().getChannelCallbackUrl());
        } else if (scottInitialRequest) {
            requestDO.setChannelMerchantReference(resultDTO.getTransactionId());
        }
        requestDO.setHttpMethod(resolveChannelHttpMethod(invokeResultDTO));
        requestDO.setRequestUrlMasked(resolveChannelRequestUrl(invokeResultDTO));
        requestDO.setRequestCurrency(invokeResultDTO.getChannelRequest().getCurrency());
        requestDO.setRequestAmount(invokeResultDTO.getChannelRequest().getAmount());
        requestDO.setChannelOrderNo(response == null ? invokeResultDTO.getChannelRequest().getChannelOrderNo() : response.getChannelOrderNo());
        requestDO.setChannelTransactionId(response == null ? invokeResultDTO.getChannelRequest().getChannelTransactionId() : response.getChannelTransactionId());
        if (scottInitialRequest && response == null) {
            requestDO.setChannelOrderNo(null);
            requestDO.setChannelTransactionId(null);
        }
        Map<String, String> rawResponse = response == null ? Map.of() : response.getRawResponse();
        requestDO.setGatewayResult(rawResponse.get("result"));
        requestDO.setGatewayCode(rawResponse.get("gatewayCode"));
        requestDO.setAcquirerCode(rawResponse.get("acquirerCode"));
        requestDO.setAcquirerMessage(rawResponse.get("acquirerMessage"));
        requestDO.setChannelStatus(response == null ? null : response.getRawChannelStatus());
        requestDO.setPlatformSuccess(PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus()) ? 1 : 0);
        requestDO.setPlatformResultCode(resultDTO.getStatus());
        requestDO.setPlatformFailReason(StringUtils.hasText(invokeResultDTO.getExceptionMessage())
                ? invokeResultDTO.getExceptionMessage() : resultDTO.getFailReasonCode());
        requestDO.setRequestStartTime(invokeResultDTO.getRequestStartTime() == null ? now : invokeResultDTO.getRequestStartTime());
        requestDO.setResponseTime(invokeResultDTO.getResponseTime());
        requestDO.setDurationMillis(invokeResultDTO.getDurationMillis());
        fillTransactionTime(requestDO, commandDTO.getTransactionDateTime());
        requestDO.setVersion(INITIAL_VERSION);
        requestDO.setDeleted(NOT_DELETED);
        requestDO.setCreateTime(now);
        requestDO.setUpdateTime(now);
        return requestDO;
    }

    /**
     * 构造渠道交互日志。
     * <p>
     * 当前采用一行保存请求和响应，requestBody/responseBody 使用统一 JSON 脱敏后直接落库，
     * 便于后台复制到 JSON 工具排查；完整 PAN、CVV、认证令牌和渠道密钥不得进入该字段。
     *
     * @param commandDTO      支付核心交易命令
     * @param invokeResultDTO 渠道调用上下文
     * @param resultDTO       平台交易结果
     * @param now             当前处理时间
     * @return 渠道交互日志
     */
    private TransactionChannelInteractionLogDO buildChannelInteractionLog(PaymentCreateCommandDTO commandDTO,
                                                                          PaymentChannelInvokeResultDTO invokeResultDTO,
                                                                          PaymentCreateResultDTO resultDTO,
                                                                          LocalDateTime now) {
        TransactionChannelInteractionLogDO logDO = new TransactionChannelInteractionLogDO();
        logDO.setInteractionLogId(PaymentOrderNoGenerator.nextOrderNo(CHANNEL_INTERACTION_LOG_PREFIX, commandDTO.getTransactionDateTime()));
        logDO.setRequestId(invokeResultDTO.getRequestId());
        logDO.setTransactionId(resultDTO.getTransactionId());
        logDO.setOperationId(resultDTO.getOperationId());
        logDO.setChannelCode(invokeResultDTO.getChannelRequest().getChannelCode());
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        if (StringUtils.hasText(invokeResultDTO.getExceptionType())) {
            logDO.setInteractionType("EXCEPTION");
        } else if (response == null && invokeResultDTO.getResponseTime() == null && invokeResultDTO.getDurationMillis() == null) {
            logDO.setInteractionType("REQUEST");
        } else {
            logDO.setInteractionType("REQUEST_RESPONSE");
        }
        logDO.setHttpMethod(resolveChannelHttpMethod(invokeResultDTO));
        logDO.setRequestUrlMasked(resolveChannelRequestUrl(invokeResultDTO));
        logDO.setHttpStatus(resolveChannelHttpStatus(invokeResultDTO));
        logDO.setRequestHeaderJsonMasked(safeLength(firstText(
                channelRawAudit(response, RAW_REQUEST_HEADER_JSON_MASKED),
                channelRequestRawAudit(invokeResultDTO.getChannelRequest(), RAW_REQUEST_HEADER_JSON_MASKED)), 16_000));
        logDO.setRequestBodyJsonMasked(safeLength(firstText(
                channelRawAudit(response, RAW_REQUEST_BODY_JSON_MASKED),
                channelRequestRawAudit(invokeResultDTO.getChannelRequest(), RAW_REQUEST_BODY_JSON_MASKED)), 16_000));
        logDO.setResponseHeaderJsonMasked(safeLength(channelRawAudit(response, RAW_RESPONSE_HEADER_JSON_MASKED), 16_000));
        logDO.setResponseBodyJsonMasked(firstText(
                safeLength(channelRawAudit(response, RAW_RESPONSE_BODY_JSON_MASKED), 16_000),
                transactionInteractionJson(response)));
        logDO.setExceptionType(invokeResultDTO.getExceptionType());
        logDO.setExceptionMessage(safeLength(invokeResultDTO.getExceptionMessage(), 1024));
        logDO.setDurationMillis(invokeResultDTO.getDurationMillis());
        logDO.setInteractionTime(defaultTime(invokeResultDTO.getResponseTime(),
                defaultTime(invokeResultDTO.getRequestStartTime(), now)));
        fillTransactionTime(logDO, commandDTO.getTransactionDateTime());
        logDO.setCreateTime(now);
        return logDO;
    }

    /**
     * 从渠道统一响应原始字段中解析 HTTP 状态码。
     *
     * @param invokeResultDTO 渠道调用上下文
     * @return HTTP 状态码，无法解析时为空
     */
    private Integer resolveChannelHttpStatus(PaymentChannelInvokeResultDTO invokeResultDTO) {
        if (invokeResultDTO == null || invokeResultDTO.getChannelResponse() == null) {
            return null;
        }
        if (invokeResultDTO.getChannelResponse().getHttpStatus() != null) {
            return invokeResultDTO.getChannelResponse().getHttpStatus();
        }
        String httpStatus = invokeResultDTO.getChannelResponse().getRawResponse() == null
                ? null
                : invokeResultDTO.getChannelResponse().getRawResponse().get("httpStatus");
        if (!StringUtils.hasText(httpStatus)) {
            return null;
        }
        try {
            return Integer.valueOf(httpStatus);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * 解析渠道 HTTP方式。
     */
    private String resolveChannelHttpMethod(PaymentChannelInvokeResultDTO invokeResultDTO) {
        if (invokeResultDTO == null) {
            return null;
        }
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        return firstText(
                response == null ? null : response.getHttpMethod(),
                channelRequestRawAudit(invokeResultDTO.getChannelRequest(), RAW_HTTP_METHOD),
                invokeResultDTO.getHttpMethod());
    }

    /**
     * 解析渠道请求 URL。
     */
    private String resolveChannelRequestUrl(PaymentChannelInvokeResultDTO invokeResultDTO) {
        if (invokeResultDTO == null) {
            return null;
        }
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        return firstText(
                response == null ? null : response.getRequestUrlMasked(),
                channelRawAudit(response, RAW_REQUEST_URL_MASKED),
                channelRequestRawAudit(invokeResultDTO.getChannelRequest(), RAW_REQUEST_URL_MASKED),
                invokeResultDTO.getRequestUrlMasked());
    }

    /**
     * 读取渠道适配器在真实报文生成后写入统一请求扩展的脱敏审计字段。
     */
    private String channelRequestRawAudit(ChannelPaymentRequest request, String key) {
        if (request == null || request.getExtension() == null || !StringUtils.hasText(key)) {
            return null;
        }
        return request.getExtension().get(key);
    }

    /**
     * 读取渠道交互扩展中的脱敏审计字段。
     */
    private String channelRawAudit(ChannelPaymentResponse response, String key) {
        if (response == null || !StringUtils.hasText(key)) {
            return null;
        }
        if (RAW_REQUEST_HEADER_JSON_MASKED.equals(key)) {
            return firstText(response.getRequestHeaderJsonMasked(), rawResponseValue(response, key));
        }
        if (RAW_REQUEST_BODY_JSON_MASKED.equals(key)) {
            return firstText(response.getRequestBodyJsonMasked(), rawResponseValue(response, key));
        }
        if (RAW_RESPONSE_HEADER_JSON_MASKED.equals(key)) {
            return firstText(response.getResponseHeaderJsonMasked(), rawResponseValue(response, key));
        }
        if (RAW_RESPONSE_BODY_JSON_MASKED.equals(key)) {
            return firstText(response.getResponseBodyJsonMasked(), rawResponseValue(response, key));
        }
        return rawResponseValue(response, key);
    }

    /**
     * 读取渠道原始响应中的指定字段。
     */
    private String rawResponseValue(ChannelPaymentResponse response, String key) {
        if (response == null || response.getRawResponse() == null || !StringUtils.hasText(key)) {
            return null;
        }
        return response.getRawResponse().get(key);
    }

    /**
     * 记录交易流程时间轴事件。
     * <p>
     * 时间轴事件只记录业务节点和摘要，不替代渠道交互日志；渠道请求节点必须根据渠道交易状态、
     * raw status 和平台结果判断颜色，不能把 HTTP 调用成功误当交易成功。
     *
     * @param commandDTO       支付核心交易命令
     * @param routeResultDTO   渠道路由结果
     * @param invokeResultDTO  渠道调用上下文
     * @param resultDTO        平台交易结果
     * @param riskDecisionEnum 风控决策
     * @param now              当前处理时间
     */
    private void recordFlowEvents(PaymentCreateCommandDTO commandDTO,
                                  PaymentRouteResultDTO routeResultDTO,
                                  PaymentChannelInvokeResultDTO invokeResultDTO,
                                  PaymentCreateResultDTO resultDTO,
                                  PaymentRiskDecisionEnum riskDecisionEnum,
                                  LocalDateTime now) {
        insertFlowEvent(commandDTO, resultDTO, "API_ACCEPTED", "API", "SUCCESS",
                "API受理", "交易请求已进入支付核心", null, resultDTO.getStatus(), "MERCHANT",
                commandDTO.getMerchantId(), "TRANSACTION", resultDTO.getTransactionId(), null, null, now);
        ChannelPaymentResponse response = invokeResultDTO == null ? null : invokeResultDTO.getChannelResponse();
        if (response == null || !CheckoutWalletSimulationService.isSimulationOrder(
                response.getChannelCode(), response.getChannelOrderNo())) {
            insertFlowEvent(commandDTO, resultDTO, "RISK_CHECKED", "RISK",
                    PaymentRiskDecisionSupport.flowEventStatus(riskDecisionEnum),
                    "内风控检查", riskFlowEventContent(commandDTO, riskDecisionEnum),
                    null, resultDTO.getStatus(), "SYSTEM", null, "TRANSACTION", resultDTO.getTransactionId(),
                    resultDTO.getFailReasonCode(), null, now);
        }
        if (routeResultDTO != null) {
            insertFlowEvent(commandDTO, resultDTO, "ROUTE_SELECTED", "ROUTE", "SUCCESS",
                    "渠道路由", "命中渠道：" + routeResultDTO.getChannelCode(), null, resultDTO.getStatus(),
                    "SYSTEM", null, "CHANNEL_MID", routeResultDTO.getMidConfigId() == null ? null : String.valueOf(routeResultDTO.getMidConfigId()),
                    null, null, now);
        }
        if (invokeResultDTO != null) {
            String channelEventStatus = resolveChannelFlowEventStatus(invokeResultDTO, resultDTO);
            insertFlowEvent(commandDTO, resultDTO, "CHANNEL_CALLED", "CHANNEL",
                    channelEventStatus,
                    "渠道请求", buildChannelFlowEventContent(invokeResultDTO, resultDTO), null, resultDTO.getStatus(),
                    "SYSTEM", null, "REQUEST", invokeResultDTO.getRequestId(),
                    PaymentTransactionStatusEnum.FAILED.getCode().equals(channelEventStatus) ? resultDTO.getFailReasonCode() : null,
                    PaymentTransactionStatusEnum.FAILED.getCode().equals(channelEventStatus) ? resolveChannelFlowErrorMessage(invokeResultDTO, resultDTO) : null,
                    now);
        }
        String merchantResponseCode = resolveMerchantResponseCode(resultDTO);
        String merchantResponseMessage = resolveMerchantResponseMessage(resultDTO);
        boolean transactionFailed = PaymentTransactionStatusEnum.FAILED.getCode().equals(resultDTO.getStatus());
        insertFlowEvent(commandDTO, resultDTO, "STATUS_RECORDED", "STATUS", TRANSITION_SUCCESS,
                resultFlowEventName(resultDTO.getStatus()),
                resultFlowEventContent(resultDTO.getStatus(), merchantResponseCode, merchantResponseMessage),
                null, resultDTO.getStatus(),
                "SYSTEM", null, "STATUS_HISTORY", resultDTO.getTransactionId(),
                transactionFailed ? merchantResponseCode : null,
                transactionFailed ? merchantResponseMessage : null,
                now);
    }

    /**
     * 返回交易结果流程节点名称。
     *
     * @param transactionStatus 平台交易状态
     * @return 面向管理端时间轴的交易结果名称
     */
    private String resultFlowEventName(String transactionStatus) {
        if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(transactionStatus)) {
            return "交易成功";
        }
        if (PaymentTransactionStatusEnum.FAILED.getCode().equals(transactionStatus)) {
            return "交易失败";
        }
        if (PaymentTransactionStatusEnum.PENDING.getCode().equals(transactionStatus)) {
            return "交易待确认";
        }
        return "交易处理中";
    }

    /**
     * 构造交易结果流程摘要，响应码和响应说明必须与返回商户的内容一致。
     *
     * @param transactionStatus       平台交易状态
     * @param merchantResponseCode    商户响应码
     * @param merchantResponseMessage 商户响应说明
     * @return 时间轴结果摘要
     */
    private String resultFlowEventContent(String transactionStatus,
                                          String merchantResponseCode,
                                          String merchantResponseMessage) {
        if (StringUtils.hasText(merchantResponseCode) && StringUtils.hasText(merchantResponseMessage)) {
            return merchantResponseCode + "：" + merchantResponseMessage;
        }
        if (StringUtils.hasText(merchantResponseCode)) {
            return merchantResponseCode;
        }
        if (StringUtils.hasText(merchantResponseMessage)) {
            return merchantResponseMessage;
        }
        return "交易状态：" + transactionStatus;
    }

    /**
     * 解析渠道请求时间轴状态。
     * <p>
     * MPGS 等渠道可能 HTTP 成功但业务失败，必须结合 channelTradeStatus、rawChannelStatus
     * 和平台最终状态判断，否则交易失败时前端时间轴会错误显示绿色成功。
     *
     * @param invokeResultDTO 渠道调用上下文
     * @param resultDTO       平台交易结果
     * @return transaction_status 字典值
     */
    private String resolveChannelFlowEventStatus(PaymentChannelInvokeResultDTO invokeResultDTO,
                                                 PaymentCreateResultDTO resultDTO) {
        if (invokeResultDTO == null) {
            return PaymentTransactionStatusEnum.PROCESSING.getCode();
        }
        if (invokeResultDTO.isOutcomeUncertain()) {
            return PaymentTransactionStatusEnum.PROCESSING.getCode();
        }
        if (StringUtils.hasText(invokeResultDTO.getExceptionType())
                || "FAILED".equals(invokeResultDTO.getRequestStatus())
                || "TIMEOUT".equals(invokeResultDTO.getRequestStatus())) {
            return PaymentTransactionStatusEnum.FAILED.getCode();
        }
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        if (response != null && ("FAILED".equals(response.getChannelTradeStatus())
                || "ERROR".equals(response.getRawChannelStatus())
                || "DECLINED".equals(response.getRawChannelStatus()))) {
            return PaymentTransactionStatusEnum.FAILED.getCode();
        }
        if (resultDTO != null && PaymentTransactionStatusEnum.FAILED.getCode().equals(resultDTO.getStatus())) {
            return PaymentTransactionStatusEnum.FAILED.getCode();
        }
        if (response != null && "SUCCESS".equals(response.getChannelTradeStatus())) {
            return PaymentTransactionStatusEnum.SUCCESS.getCode();
        }
        return resultDTO == null || !StringUtils.hasText(resultDTO.getStatus())
                ? PaymentTransactionStatusEnum.PROCESSING.getCode()
                : resultDTO.getStatus();
    }

    /**
     * 构造渠道请求时间轴摘要。
     *
     * @param invokeResultDTO 渠道调用上下文
     * @param resultDTO       平台交易结果
     * @return 面向后台的渠道请求摘要
     */
    private String buildChannelFlowEventContent(PaymentChannelInvokeResultDTO invokeResultDTO,
                                                PaymentCreateResultDTO resultDTO) {
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        StringBuilder builder = new StringBuilder("渠道请求状态：")
                .append(invokeResultDTO.getRequestStatus() == null ? "UNKNOWN" : invokeResultDTO.getRequestStatus());
        if (response != null && StringUtils.hasText(response.getRawChannelStatus())) {
            builder.append("；渠道原始状态：").append(response.getRawChannelStatus());
        }
        if (response != null && StringUtils.hasText(response.getChannelTradeStatus())) {
            builder.append("；渠道交易状态：").append(response.getChannelTradeStatus());
        }
        if (response != null && StringUtils.hasText(response.getChannelResponseCode())) {
            builder.append("；渠道响应码：").append(response.getChannelResponseCode());
        }
        if (resultDTO != null && StringUtils.hasText(resultDTO.getStatus())) {
            builder.append("；平台交易状态：").append(resultDTO.getStatus());
        }
        return builder.toString();
    }

    /**
     * 解析渠道请求时间轴失败原因。
     *
     * @param invokeResultDTO 渠道调用上下文
     * @param resultDTO       平台交易结果
     * @return 后台可见失败原因
     */
    private String resolveChannelFlowErrorMessage(PaymentChannelInvokeResultDTO invokeResultDTO,
                                                  PaymentCreateResultDTO resultDTO) {
        ChannelPaymentResponse response = invokeResultDTO.getChannelResponse();
        return firstText(
                invokeResultDTO.getExceptionMessage(),
                response == null ? null : response.getChannelResponseMessage(),
                resultDTO == null ? null : resultDTO.getFailReasonMessage(),
                resultDTO == null ? null : resultDTO.getFailReasonCode());
    }

    /**
     * 记录商户 OpenAPI 请求与平台同步响应日志。
     * <p>
     * 请求密文只保存摘要和掩码，解密明文保存前必须脱敏；响应明文按商户可见结构生成，
     * 响应密文摘要由 service-openapi 响应加密切面完成后回写。
     *
     * @param commandDTO 支付核心交易命令
     * @param resultDTO  平台交易结果
     * @param now        当前处理时间
     */
    private void recordMerchantApiInteraction(PaymentCreateCommandDTO commandDTO,
                                              PaymentCreateResultDTO resultDTO,
                                              LocalDateTime now) {
        if (transactionMerchantApiInteractionLogMapper == null || !StringUtils.hasText(commandDTO.getMerchantRequestPlainJsonMasked())) {
            return;
        }
        TransactionMerchantApiInteractionLogDO logDO = new TransactionMerchantApiInteractionLogDO();
        logDO.setApiLogId(PaymentOrderNoGenerator.nextOrderNo(MERCHANT_API_LOG_PREFIX, commandDTO.getTransactionDateTime()));
        logDO.setRequestId(commandDTO.getRequestId());
        logDO.setTransactionId(resultDTO.getTransactionId());
        logDO.setOperationId(resultDTO.getOperationId());
        logDO.setMerchantId(commandDTO.getMerchantId());
        logDO.setMerchantOrderNo(commandDTO.getMerchantOrderNo());
        logDO.setMerchantOrderId(commandDTO.getMerchantOrderId());
        logDO.setApiOperation(resultDTO.getTransactionType());
        logDO.setRequestPath(commandDTO.getOpenApiRequestPath());
        logDO.setRequestTime(defaultTime(commandDTO.getOpenApiRequestTime(), commandDTO.getTransactionDateTime()));
        logDO.setRequestResult(resultDTO.getStatus());
        logDO.setRequestCipherDigest(commandDTO.getRequestFingerprint());
        logDO.setRequestCipherMasked(commandDTO.getMerchantRequestCipherMasked());
        logDO.setRequestPlainJsonMasked(safeLength(commandDTO.getMerchantRequestPlainJsonMasked(), 16_000));
        logDO.setResponseTime(now);
        logDO.setResponseResult(resultDTO.getStatus());
        logDO.setMerchantResponseCode(resolveMerchantResponseCode(resultDTO));
        logDO.setMerchantResponseMessage(resolveMerchantResponseMessage(resultDTO));
        logDO.setResponsePlainJsonMasked(safeLength(transactionInteractionJson(merchantVisiblePayload(commandDTO, resultDTO)), 16_000));
        logDO.setDurationMillis(resolveDurationMillis(commandDTO.getOpenApiRequestTime(), now));
        fillTransactionTime(logDO, commandDTO.getTransactionDateTime());
        logDO.setCreateTime(now);
        int affectedRows = transactionMerchantApiInteractionLogMapper.insertLogical(logDO);
        log.info("支付商户API请求审计已保存, event: PAYMENT_MERCHANT_API_LOG_SAVED, stage: REQUEST_LOG, traceId: {}, apiLogId: {}, merchantId: {}, merchantOrderNo: {}, transactionId: {}, operationId: {}, requestId: {}, apiOperation: {}, logicalTable: {}, affectedRows: {}, requestCipherDigest: {}, requestCipherMasked: {}, requestPlainLength: {}, responsePlainLength: {}, durationMs: {}",
                TraceContext.getTraceId(),
                logDO.getApiLogId(),
                logDO.getMerchantId(),
                logDO.getMerchantOrderNo(),
                logDO.getTransactionId(),
                logDO.getOperationId(),
                logDO.getRequestId(),
                logDO.getApiOperation(),
                TRANSACTION_MERCHANT_API_INTERACTION_LOG_TABLE,
                affectedRows,
                logDO.getRequestCipherDigest(),
                logDO.getRequestCipherMasked(),
                logDO.getRequestPlainJsonMasked() == null ? 0 : logDO.getRequestPlainJsonMasked().length(),
                logDO.getResponsePlainJsonMasked() == null ? 0 : logDO.getResponsePlainJsonMasked().length(),
                logDO.getDurationMillis());
    }

    /**
     * 计算处理耗时。
     *
     * @param startTime 开始时间
     * @param endTime   结束时间
     * @return 耗时毫秒，无法计算时为空
     */
    private Integer resolveDurationMillis(LocalDateTime startTime, LocalDateTime endTime) {
        if (startTime == null || endTime == null || endTime.isBefore(startTime)) {
            return null;
        }
        long millis = ChronoUnit.MILLIS.between(startTime, endTime);
        return millis > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) millis;
    }

    /**
     * 写入单个流程时间轴事件。
     *
     * @param commandDTO     支付核心交易命令
     * @param resultDTO      平台交易结果
     * @param eventType      事件类型
     * @param eventStage     事件阶段
     * @param eventStatus    事件状态
     * @param eventName      事件中文名称
     * @param eventContent   事件摘要
     * @param previousStatus 前置状态
     * @param currentStatus  当前状态
     * @param operatorType   操作方类型
     * @param operatorId     操作方 ID
     * @param referenceType  关联对象类型
     * @param referenceId    关联对象 ID
     * @param errorCode      错误码
     * @param errorMessage   错误摘要
     * @param now            当前处理时间
     */
    private void insertFlowEvent(PaymentCreateCommandDTO commandDTO,
                                 PaymentCreateResultDTO resultDTO,
                                 String eventType,
                                 String eventStage,
                                 String eventStatus,
                                 String eventName,
                                 String eventContent,
                                 String previousStatus,
                                 String currentStatus,
                                 String operatorType,
                                 String operatorId,
                                 String referenceType,
                                 String referenceId,
                                 String errorCode,
                                 String errorMessage,
                                 LocalDateTime now) {
        TransactionFlowEventDO eventDO = new TransactionFlowEventDO();
        eventDO.setFlowEventId(PaymentOrderNoGenerator.nextOrderNo(FLOW_EVENT_PREFIX, commandDTO.getTransactionDateTime()));
        eventDO.setTransactionId(resultDTO.getTransactionId());
        eventDO.setOperationId(resultDTO.getOperationId());
        eventDO.setEventType(eventType);
        eventDO.setEventStage(eventStage);
        eventDO.setEventStatus(eventStatus);
        eventDO.setEventName(eventName);
        eventDO.setEventContent(safeLength(eventContent, 1024));
        eventDO.setPreviousStatus(previousStatus);
        eventDO.setCurrentStatus(currentStatus);
        eventDO.setOperatorType(operatorType);
        eventDO.setOperatorId(operatorId);
        eventDO.setReferenceType(referenceType);
        eventDO.setReferenceId(referenceId);
        eventDO.setErrorCode(errorCode);
        eventDO.setErrorMessage(safeLength(errorMessage, 512));
        fillProcessorNodeAudit(eventDO);
        eventDO.setEventTime(now);
        fillTransactionTime(eventDO, commandDTO.getTransactionDateTime());
        eventDO.setCreateTime(now);
        transactionFlowEventMapper.insertLogical(eventDO);
    }

    /**
     * 迁移完成并显式开启时，为流程事件写入当前支付节点的内部审计快照。
     */
    private void fillProcessorNodeAudit(TransactionFlowEventDO eventDO) {
        if (!PROCESSOR_NODE_IDENTITY.persistenceEnabled()) {
            return;
        }
        eventDO.setProcessorService(PROCESSOR_NODE_IDENTITY.serviceName());
        eventDO.setProcessorInstanceId(PROCESSOR_NODE_IDENTITY.instanceId());
        eventDO.setProcessorHostName(PROCESSOR_NODE_IDENTITY.hostName());
        eventDO.setProcessorPrivateIp(PROCESSOR_NODE_IDENTITY.privateIp());
        eventDO.setTraceId(safeLength(TraceContext.getTraceId(), 64));
    }

    /**
     * 记录后续动作金额变动日志。
     * <p>
     * 增量授权、请款、退款和撤销成功时，主单累计金额会同步更新，本日志保存更新前后快照用于审计。
     *
     * @param recordDTO 后续交易记录上下文
     * @param now       当前处理时间
     */
    private void recordAmountChange(TransactionFollowUpRecordDTO recordDTO, LocalDateTime now) {
        LocalDateTime actionTransactionDateTime = recordDTO.getCommandDTO().getTransactionDateTime();
        TransactionOrderDO source = recordDTO.getSourceOrderDO();
        PaymentCreateResultDTO result = recordDTO.getResultDTO();
        BigDecimal labelAmount = resolveLabelAmount(recordDTO.getCommandDTO());
        BigDecimal transactionAmount = resolveTransactionAmount(recordDTO.getCommandDTO());
        TransactionAmountChangeLogDO logDO = new TransactionAmountChangeLogDO();
        logDO.setAmountChangeId(PaymentOrderNoGenerator.nextOrderNo(AMOUNT_CHANGE_PREFIX, actionTransactionDateTime));
        logDO.setTransactionId(result.getTransactionId());
        logDO.setOperationId(source.getOperationId());
        logDO.setSourceTransactionId(result.getSourceTransactionId());
        logDO.setChangeType(result.getTransactionType());
        logDO.setAmountCurrency(source.getTransactionCurrency());
        logDO.setChangeAmount(transactionAmount);
        logDO.setLabelAmountCurrency(source.getLabelCurrency());
        logDO.setLabelChangeAmount(labelAmount);
        fillAmountBeforeAfter(logDO, source, result.getTransactionType(), labelAmount, transactionAmount);
        logDO.setChangeReason("交易动作成功：" + result.getTransactionType());
        logDO.setChangeTime(now);
        fillTransactionTime(logDO, actionTransactionDateTime);
        logDO.setCreateTime(now);
        int affectedRows = transactionAmountChangeLogMapper.insertLogical(logDO);
        log.info("支付双口径金额变动审计已保存, event: PAYMENT_AMOUNT_CHANGE_LOG_SAVED, stage: AMOUNT_UPDATE, traceId: {}, transactionId: {}, operationId: {}, sourceTransactionId: {}, transactionType: {}, labelCurrency: {}, labelAmount: {}, transactionCurrency: {}, transactionAmount: {}, logicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                result.getTransactionId(),
                source.getOperationId(),
                result.getSourceTransactionId(),
                result.getTransactionType(),
                logDO.getLabelAmountCurrency(),
                logDO.getLabelChangeAmount(),
                logDO.getAmountCurrency(),
                logDO.getChangeAmount(),
                TRANSACTION_AMOUNT_CHANGE_LOG_TABLE,
                affectedRows);
    }

    /**
     * 记录渠道回调确认后的金额变动日志。
     *
     * @param operationDO    被渠道回调确认的交易动作
     * @param sourceOrderDO  所属生命周期主单
     * @param now            当前处理时间
     */
    private void recordAmountChange(TransactionOperationDO operationDO,
                                    TransactionOrderDO sourceOrderDO,
                                    LocalDateTime now) {
        LocalDateTime actionTransactionDateTime = operationDO.getTransactionDateTime();
        BigDecimal labelAmount = zeroIfNull(operationDO.getLabelAmount());
        BigDecimal transactionAmount = zeroIfNull(operationDO.getTransactionAmount());
        TransactionAmountChangeLogDO logDO = new TransactionAmountChangeLogDO();
        logDO.setAmountChangeId(PaymentOrderNoGenerator.nextOrderNo(AMOUNT_CHANGE_PREFIX, actionTransactionDateTime));
        logDO.setTransactionId(operationDO.getTransactionId());
        logDO.setOperationId(sourceOrderDO.getOperationId());
        logDO.setSourceTransactionId(operationDO.getSourceTransactionId());
        logDO.setChangeType(operationDO.getTransactionType());
        logDO.setAmountCurrency(sourceOrderDO.getTransactionCurrency());
        logDO.setChangeAmount(transactionAmount);
        logDO.setLabelAmountCurrency(sourceOrderDO.getLabelCurrency());
        logDO.setLabelChangeAmount(labelAmount);
        fillAmountBeforeAfter(
                logDO, sourceOrderDO, operationDO.getTransactionType(), labelAmount, transactionAmount);
        logDO.setChangeReason("渠道回调确认交易动作成功：" + operationDO.getTransactionType());
        logDO.setChangeTime(now);
        fillTransactionTime(logDO, actionTransactionDateTime);
        logDO.setCreateTime(now);
        int affectedRows = transactionAmountChangeLogMapper.insertLogical(logDO);
        log.info("支付回调双口径金额变动审计已保存, event: PAYMENT_AMOUNT_CHANGE_LOG_SAVED, stage: CALLBACK_AMOUNT_UPDATE, traceId: {}, transactionId: {}, operationId: {}, sourceTransactionId: {}, transactionType: {}, labelCurrency: {}, labelAmount: {}, transactionCurrency: {}, transactionAmount: {}, logicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                operationDO.getTransactionId(),
                sourceOrderDO.getOperationId(),
                operationDO.getSourceTransactionId(),
                operationDO.getTransactionType(),
                logDO.getLabelAmountCurrency(),
                logDO.getLabelChangeAmount(),
                logDO.getAmountCurrency(),
                logDO.getChangeAmount(),
                TRANSACTION_AMOUNT_CHANGE_LOG_TABLE,
                affectedRows);
    }

    /**
     * 填充金额变动前后快照。
     *
     * @param logDO           金额变动日志
     * @param source          原生命周期主单
     * @param transactionType 当前动作类型
     * @param labelAmount 当前动作标签金额
     * @param transactionAmount 当前动作渠道交易金额
     */
    private void fillAmountBeforeAfter(TransactionAmountChangeLogDO logDO,
                                       TransactionOrderDO source,
                                       String transactionType,
                                       BigDecimal labelAmount,
                                       BigDecimal transactionAmount) {
        BigDecimal labelAuthorized = zeroIfNull(source.getLabelAuthorizedAmount());
        BigDecimal labelCaptured = zeroIfNull(source.getLabelCapturedAmount());
        BigDecimal labelRefunded = zeroIfNull(source.getLabelRefundedAmount());
        BigDecimal labelAvailableCapture = zeroIfNull(source.getLabelAvailableCaptureAmount());
        BigDecimal labelAvailableRefund = zeroIfNull(source.getLabelAvailableRefundAmount());
        logDO.setLabelAuthorizedBefore(labelAuthorized);
        logDO.setLabelCapturedBefore(labelCaptured);
        logDO.setLabelRefundedBefore(labelRefunded);
        logDO.setLabelAvailableCaptureBefore(labelAvailableCapture);
        logDO.setLabelAvailableRefundBefore(labelAvailableRefund);
        logDO.setLabelAuthorizedAfter(labelAuthorized);
        logDO.setLabelCapturedAfter(labelCaptured);
        logDO.setLabelRefundedAfter(labelRefunded);
        logDO.setLabelAvailableCaptureAfter(labelAvailableCapture);
        logDO.setLabelAvailableRefundAfter(labelAvailableRefund);
        BigDecimal authorized = zeroIfNull(source.getAuthorizedAmount());
        BigDecimal captured = zeroIfNull(source.getCapturedAmount());
        BigDecimal refunded = zeroIfNull(source.getRefundedAmount());
        BigDecimal availableCapture = zeroIfNull(source.getAvailableCaptureAmount());
        BigDecimal availableRefund = zeroIfNull(source.getAvailableRefundAmount());
        logDO.setAuthorizedBefore(authorized);
        logDO.setCapturedBefore(captured);
        logDO.setRefundedBefore(refunded);
        logDO.setAvailableCaptureBefore(availableCapture);
        logDO.setAvailableRefundBefore(availableRefund);
        logDO.setAuthorizedAfter(authorized);
        logDO.setCapturedAfter(captured);
        logDO.setRefundedAfter(refunded);
        logDO.setAvailableCaptureAfter(availableCapture);
        logDO.setAvailableRefundAfter(availableRefund);
        if (PaymentTransactionTypeEnum.CAPTURE.getCode().equals(transactionType)
                || PaymentTransactionTypeEnum.PRE_AUTH_COMPLETION.getCode().equals(transactionType)) {
            logDO.setLabelCapturedAfter(labelCaptured.add(labelAmount));
            logDO.setLabelAvailableCaptureAfter(labelAvailableCapture.subtract(labelAmount));
            logDO.setLabelAvailableRefundAfter(labelAvailableRefund.add(labelAmount));
            logDO.setCapturedAfter(captured.add(transactionAmount));
            logDO.setAvailableCaptureAfter(availableCapture.subtract(transactionAmount));
            logDO.setAvailableRefundAfter(availableRefund.add(transactionAmount));
        } else if (PaymentTransactionTypeEnum.REFUND.getCode().equals(transactionType)) {
            logDO.setLabelRefundedAfter(labelRefunded.add(labelAmount));
            logDO.setLabelAvailableRefundAfter(labelAvailableRefund.subtract(labelAmount));
            logDO.setRefundedAfter(refunded.add(transactionAmount));
            logDO.setAvailableRefundAfter(availableRefund.subtract(transactionAmount));
        } else if (PaymentTransactionTypeEnum.INCREMENTAL_AUTHORIZATION.getCode().equals(transactionType)) {
            logDO.setLabelAuthorizedAfter(labelAuthorized.add(labelAmount));
            logDO.setLabelAvailableCaptureAfter(labelAvailableCapture.add(labelAmount));
            logDO.setAuthorizedAfter(authorized.add(transactionAmount));
            logDO.setAvailableCaptureAfter(availableCapture.add(transactionAmount));
        } else if (PaymentTransactionTypeEnum.VOID.getCode().equals(transactionType)) {
            logDO.setLabelAvailableCaptureAfter(BigDecimal.ZERO);
            logDO.setAvailableCaptureAfter(BigDecimal.ZERO);
        }
    }

    /**
     * 根据商户回调地址创建商户通知任务。
     * <p>
     * 非终态交易只落通知任务但不设置 nextRetryTime；交易进入 SUCCESS/FAILED 后再由 MQ/定时任务触发通知。
     *
     * @param commandDTO 支付核心交易命令
     * @param resultDTO  平台交易结果
     * @param now        当前处理时间
     */
    private void recordMerchantNotificationIfNeeded(PaymentCreateCommandDTO commandDTO,
                                                    PaymentCreateResultDTO resultDTO,
                                                    LocalDateTime now) {
        String callbackUrl = resolveCallbackUrl(commandDTO);
        if (!StringUtils.hasText(callbackUrl)) {
            return;
        }
        TransactionMerchantNotificationDO notificationDO = new TransactionMerchantNotificationDO();
        notificationDO.setNotifyId(PaymentOrderNoGenerator.nextOrderNo(MERCHANT_NOTIFICATION_PREFIX, commandDTO.getTransactionDateTime()));
        notificationDO.setTransactionId(resultDTO.getTransactionId());
        notificationDO.setOperationId(resultDTO.getOperationId());
        notificationDO.setMerchantId(commandDTO.getMerchantId());
        notificationDO.setMerchantOrderNo(commandDTO.getMerchantOrderNo());
        notificationDO.setNotifyType(resultDTO.getTransactionType() + "_RESULT");
        notificationDO.setEventType("TRANSACTION_CREATED");
        notificationDO.setNotifyStatus(NOTIFY_STATUS_INIT);
        MerchantNotificationPayload callbackPayload = merchantVisiblePayload(commandDTO, resultDTO);
        String callbackPayloadJson = JsonUtils.toJsonString(callbackPayload);
        notificationDO.setCallbackUrl(callbackUrl);
        notificationDO.setPayloadJson(callbackPayloadJson);
        notificationDO.setTargetUrlHash(sha256Hex(callbackUrl));
        notificationDO.setTargetUrlMasked(maskUrl(callbackUrl));
        notificationDO.setPayloadJsonMasked(SensitiveDataMaskUtils.maskJsonSafely(callbackPayloadJson));
        notificationDO.setLastAttemptNo(0);
        notificationDO.setMaxRetryCount(merchantNotificationProperties.getMaxRetryCount());
        boolean terminal = !isNonTerminal(resultDTO);
        notificationDO.setNextRetryTime(terminal
                ? now.plusSeconds(MerchantNotificationInitialDeliveryService.INITIAL_DELIVERY_DELAY_SECONDS)
                : null);
        fillTransactionTime(notificationDO, commandDTO.getTransactionDateTime());
        notificationDO.setVersion(INITIAL_VERSION);
        notificationDO.setDeleted(NOT_DELETED);
        notificationDO.setCreateTime(now);
        notificationDO.setUpdateTime(now);
        int affectedRows = transactionMerchantNotificationMapper.insertLogical(notificationDO);
        if (affectedRows == 1 && terminal && merchantNotificationInitialDeliveryService != null) {
            merchantNotificationInitialDeliveryService.schedule(notificationDO, INITIAL_VERSION, now);
        }
        log.info("支付商户通知任务已创建, event: PAYMENT_MERCHANT_NOTIFY_CREATED, stage: NOTIFY_CREATE, traceId: {}, notifyId: {}, transactionId: {}, operationId: {}, merchantId: {}, merchantOrderNo: {}, targetUrlHash: {}, notifyStatus: {}, nextRetryTime: {}, logicalTable: {}, affectedRows: {}",
                TraceContext.getTraceId(),
                notificationDO.getNotifyId(),
                notificationDO.getTransactionId(),
                notificationDO.getOperationId(),
                notificationDO.getMerchantId(),
                notificationDO.getMerchantOrderNo(),
                notificationDO.getTargetUrlHash(),
                notificationDO.getNotifyStatus(),
                notificationDO.getNextRetryTime(),
                TRANSACTION_MERCHANT_NOTIFICATION_TABLE,
                affectedRows);
    }

    /**
     * 构造商户可见的交易结果载荷。
     * <p>
     * 该结构同时用于同步 OpenAPI 响应日志和异步商户通知，字段命名与商户接入文档保持一致；
     * 内部 operation_id、渠道交易 ID、DCC/EDC 布尔标识不进入商户载荷。
     *
     * @param commandDTO 商户请求命令
     * @param resultDTO  交易处理结果
     * @return 已剔除空字段的商户可见载荷
     */
    private MerchantNotificationPayload merchantVisiblePayload(PaymentCreateCommandDTO commandDTO,
                                                               PaymentCreateResultDTO resultDTO) {
        MerchantNotificationPayload payload = new MerchantNotificationPayload();
        payload.setMerchantInfo(merchantInfoPayload(commandDTO, resultDTO));
        payload.setOrderInfo(orderInfoPayload(commandDTO, resultDTO));
        payload.setTransactionInfo(transactionInfoPayload(commandDTO, resultDTO));
        payload.setBillingInfo(billingInfoPayload(commandDTO, resultDTO));
        return payload;
    }

    /**
     * 构建商户可见交易载荷。
     */
    private MerchantNotificationPayload merchantVisiblePayload(TransactionOperationDO operationDO,
                                                               String targetTransactionStatus,
                                                               String failReasonCode) {
        MerchantNotificationPayload payload = new MerchantNotificationPayload();
        MerchantNotificationPayload.MerchantInfo merchantInfo =
                new MerchantNotificationPayload.MerchantInfo();
        merchantInfo.setMerchantId(operationDO.getMerchantId());
        payload.setMerchantInfo(merchantInfo);

        MerchantNotificationPayload.OrderInfo orderInfo = new MerchantNotificationPayload.OrderInfo();
        orderInfo.setOrderNo(operationDO.getMerchantOrderNo());
        orderInfo.setOrderId(firstText(
                operationDO.getMerchantOrderId(), operationDO.getMerchantOperationNo()));
        orderInfo.setAmount(operationDO.getLabelAmount());
        orderInfo.setCurrency(operationDO.getLabelCurrency());
        payload.setOrderInfo(orderInfo);

        MerchantNotificationPayload.TransactionInfo transactionInfo =
                new MerchantNotificationPayload.TransactionInfo();
        OpenApiTransactionProjection publicResult = projectTransactionResult(
                targetTransactionStatus, PaymentProcessStageEnum.FINISHED.getCode(), failReasonCode, null, null);
        transactionInfo.setCode(publicResult.resultCode().getCode());
        transactionInfo.setMessage(publicResult.message(
                OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US));
        transactionInfo.setTransactionId(operationDO.getTransactionId());
        transactionInfo.setSourceTransactionId(operationDO.getSourceTransactionId());
        transactionInfo.setTransactionType(operationDO.getTransactionType());
        transactionInfo.setTransactionStatus(targetTransactionStatus);
        transactionInfo.setProcessStage(PaymentProcessStageEnum.FINISHED.getCode());
        transactionInfo.setTransactionDateTime(offsetDateTimeString(
                operationDO.getTransactionDateTime(), operationDO.getTransactionTimeZone()));
        transactionInfo.setAuthCode(operationDO.getAuthCode());
        transactionInfo.setArn(operationDO.getAcquirerReferenceNo());
        transactionInfo.setFailReasonCode(publicResult.failureReasonCode());
        transactionInfo.setFailReasonMessage(failureMessage(
                publicResult, OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US));
        payload.setTransactionInfo(transactionInfo);

        MerchantNotificationPayload.BillingInfo billingInfo =
                new MerchantNotificationPayload.BillingInfo();
        billingInfo.setLabelAmount(operationDO.getLabelAmount());
        billingInfo.setLabelCurrency(operationDO.getLabelCurrency());
        billingInfo.setSettlementCurrency(operationDO.getSettlementCurrency());
        billingInfo.setSettlementAmount(operationDO.getSettlementAmount());
        payload.setBillingInfo(billingInfo);
        return payload;
    }

    /**
     * 构建商户信息载荷。
     */
    private MerchantNotificationPayload.MerchantInfo merchantInfoPayload(
            PaymentCreateCommandDTO commandDTO,
            PaymentCreateResultDTO resultDTO) {
        MerchantNotificationPayload.MerchantInfo merchantInfo =
                new MerchantNotificationPayload.MerchantInfo();
        merchantInfo.setMerchantId(firstText(resultDTO.getMerchantId(), commandDTO.getMerchantId()));
        merchantInfo.setSubMerchantInfo(subMerchantInfoPayload(resultDTO.getSubMerchantInfo()));
        return merchantInfo;
    }

    /**
     * 构建子商户信息载荷。
     */
    private MerchantNotificationPayload.SubMerchantInfo subMerchantInfoPayload(
            PaymentCreateResultDTO.SubMerchantInfoDTO source) {
        if (source == null) {
            return null;
        }
        MerchantNotificationPayload.SubMerchantInfo subMerchantInfo =
                new MerchantNotificationPayload.SubMerchantInfo();
        subMerchantInfo.setSubId(source.getSubId());
        subMerchantInfo.setSubName(source.getSubName());
        subMerchantInfo.setSubCompanyName(source.getSubCompanyName());
        subMerchantInfo.setSubCountryCode(source.getSubCountryCode());
        subMerchantInfo.setSubState(source.getSubState());
        subMerchantInfo.setSubCity(source.getSubCity());
        subMerchantInfo.setSubStreet(source.getSubStreet());
        subMerchantInfo.setMerchantCategory(source.getMerchantCategory());
        subMerchantInfo.setIntesCode(source.getIntesCode());
        subMerchantInfo.setChargeType(source.getChargeType());
        return subMerchantInfo;
    }

    /**
     * 构建订单信息载荷。
     */
    private MerchantNotificationPayload.OrderInfo orderInfoPayload(PaymentCreateCommandDTO commandDTO,
                                                                    PaymentCreateResultDTO resultDTO) {
        MerchantNotificationPayload.OrderInfo orderInfo = new MerchantNotificationPayload.OrderInfo();
        orderInfo.setOrderNo(firstText(resultDTO.getMerchantOrderNo(), commandDTO.getMerchantOrderNo()));
        orderInfo.setOrderId(firstText(resultDTO.getMerchantOrderId(), commandDTO.getMerchantOrderId()));
        orderInfo.setAmount(firstAmount(
                resultDTO.getOrderAmount(), commandDTO.getLabelAmount(), commandDTO.getAmount()));
        orderInfo.setCurrency(firstText(
                resultDTO.getOrderCurrency(), commandDTO.getLabelCurrency(), commandDTO.getCurrency()));
        orderInfo.setTotalAuthorizedAmount(resultDTO.getTotalAuthorizedAmount());
        orderInfo.setTotalAuthorizedCancelAmount(resultDTO.getTotalAuthorizedCancelAmount());
        orderInfo.setTotalCapturedAmount(resultDTO.getTotalCapturedAmount());
        orderInfo.setTotalRefundAmount(resultDTO.getTotalRefundAmount());
        orderInfo.setTotalRefuseAmount(resultDTO.getTotalRefuseAmount());
        return orderInfo;
    }

    /**
     * 构建交易信息载荷。
     */
    private MerchantNotificationPayload.TransactionInfo transactionInfoPayload(
            PaymentCreateCommandDTO commandDTO,
            PaymentCreateResultDTO resultDTO) {
        MerchantNotificationPayload.TransactionInfo transactionInfo =
                new MerchantNotificationPayload.TransactionInfo();
        transactionInfo.setCode(resolveMerchantResponseCode(resultDTO));
        transactionInfo.setMessage(resolveMerchantResponseMessage(resultDTO));
        transactionInfo.setTransactionId(resultDTO.getTransactionId());
        transactionInfo.setSourceTransactionId(resultDTO.getSourceTransactionId());
        transactionInfo.setTransactionType(resultDTO.getTransactionType());
        transactionInfo.setTransactionStatus(resultDTO.getStatus());
        transactionInfo.setProcessStage(resultDTO.getProcessStage());
        transactionInfo.setTransactionDateTime(offsetDateTimeString(
                resultDTO.getTransactionDateTime(), resultDTO.getTransactionTimeZone()));
        transactionInfo.setPaymentMethod(firstText(
                resultDTO.getPaymentMethod(), commandDTO.getPaymentMethod()));
        transactionInfo.setCardBrand(resultDTO.getPaymentBrand());
        transactionInfo.setCardBin(resultDTO.getCardBin());
        transactionInfo.setAuthCode(resultDTO.getAuthCode());
        transactionInfo.setArn(resultDTO.getAcquirerReferenceNo());
        transactionInfo.setDescription(resultDTO.getDescription());
        transactionInfo.setCallbackUrl(resultDTO.getCallbackUrl());
        OpenApiTransactionProjection publicResult = projectTransactionResult(resultDTO);
        transactionInfo.setFailReasonCode(publicResult.failureReasonCode());
        transactionInfo.setFailReasonMessage(failureMessage(
                publicResult, OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US));
        transactionInfo.setPendingReasonCode(resultDTO.getPendingReasonCode());
        return transactionInfo;
    }

    /**
     * 构建账单信息载荷。
     */
    private MerchantNotificationPayload.BillingInfo billingInfoPayload(
            PaymentCreateCommandDTO commandDTO,
            PaymentCreateResultDTO resultDTO) {
        MerchantNotificationPayload.BillingInfo billingInfo =
                new MerchantNotificationPayload.BillingInfo();
        billingInfo.setLabelAmount(firstAmount(
                resultDTO.getLabelAmount(), commandDTO.getLabelAmount(), commandDTO.getAmount()));
        billingInfo.setLabelCurrency(firstText(
                resultDTO.getLabelCurrency(), commandDTO.getLabelCurrency(), commandDTO.getCurrency()));
        billingInfo.setSettlementCurrency(resultDTO.getSettlementCurrency());
        billingInfo.setSettlementAmount(resultDTO.getSettlementAmount());
        return billingInfo;
    }

    /**
     * 按参数优先级返回首个非空金额，不执行换汇或舍入。
     *
     * @param values 按优先级排列的金额候选值
     * @return 首个非空金额；全部为空时返回 {@code null}
     */
    private BigDecimal firstAmount(BigDecimal... values) {
        for (BigDecimal value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /**
     * 将交易时间转换为带时区偏移的文本。
     */
    private String offsetDateTimeString(LocalDateTime dateTime, String timeZone) {
        if (dateTime == null) {
            return null;
        }
        ZoneId zoneId = ZoneId.of(StringUtils.hasText(timeZone) ? timeZone : DEFAULT_TIME_ZONE);
        return dateTime.atZone(zoneId).toOffsetDateTime().toString();
    }

    /**
     * 解析商户响应编码。
     */
    private String resolveMerchantResponseCode(PaymentCreateResultDTO resultDTO) {
        return projectTransactionResult(resultDTO).resultCode().getCode();
    }

    /**
     * 解析商户响应说明。
     */
    private String resolveMerchantResponseMessage(PaymentCreateResultDTO resultDTO) {
        return projectTransactionResult(resultDTO).message(
                OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US);
    }

    /**
     * 解析交易失败说明：风控拒绝统一脱敏，其余情况优先使用渠道说明再回退内部失败说明。
     *
     * @param resultDTO       支付处理结果
     * @param channelResponse 渠道响应
     * @return 可持久化并向商户展示的失败说明
     */
    private String resolveFailureMessage(PaymentCreateResultDTO resultDTO, ChannelPaymentResponse channelResponse) {
        if (resultDTO == null) {
            return null;
        }
        if (PaymentRiskDecisionSupport.isRiskRejected(resultDTO.getFailReasonCode())) {
            return PaymentRiskDecisionSupport.MERCHANT_RISK_BLOCKED_MESSAGE;
        }
        if (channelResponse != null && StringUtils.hasText(channelResponse.getChannelResponseMessage())) {
            return channelResponse.getChannelResponseMessage();
        }
        return resultDTO.getFailReasonMessage();
    }

    /**
     * 解析商户响应编码。
     */
    private String resolveMerchantResponseCode(String transactionStatus) {
        return projectTransactionResult(transactionStatus, null, null, null, null)
                .resultCode().getCode();
    }

    /**
     * 解析商户响应说明。
     */
    private String resolveMerchantResponseMessage(String transactionStatus) {
        return projectTransactionResult(transactionStatus, null, null, null, null)
                .message(OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US);
    }

    /**
     * 根据交易状态和失败原因生成商户响应说明，风控拒绝不暴露具体命中规则。
     *
     * @param transactionStatus 交易状态
     * @param failReasonCode    内部失败原因码
     * @return 商户可见响应说明
     */
    private String resolveMerchantResponseMessage(String transactionStatus, String failReasonCode) {
        return projectTransactionResult(transactionStatus, null, failReasonCode, null, null)
                .message(OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US);
    }

    /**
     * 将支付核心受控事实投影为统一 V1.3 结果，不采信旧商户码推断渠道责任。
     */
    private OpenApiTransactionProjection projectTransactionResult(PaymentCreateResultDTO resultDTO) {
        if (resultDTO == null) {
            return projectTransactionResult(null, null, null, null, null);
        }
        return projectTransactionResult(resultDTO.getStatus(), resultDTO.getProcessStage(),
                resultDTO.getFailReasonCode(), resultDTO.getPendingReasonCode(),
                resultDTO.getMerchantResponseCode());
    }

    /**
     * 按状态、阶段和受控原因生成同一标准码，调用方再按可信对象选择文案。
     */
    private OpenApiTransactionProjection projectTransactionResult(String transactionStatus,
                                                                  String processStage,
                                                                  String failureReasonCode,
                                                                  String pendingReasonCode,
                                                                  String legacyMerchantCode) {
        return OpenApiTransactionResultProjector.project(transactionStatus, processStage,
                failureReasonCode, pendingReasonCode, legacyMerchantCode);
    }

    /**
     * 只有失败类投影才填写原接口既有失败说明字段，成功和普通在途结果保持为空。
     */
    private String failureMessage(OpenApiTransactionProjection projection,
                                  OpenApiMessageAudience audience,
                                  OpenApiMessageLocale locale) {
        return projection.failureReasonCode() == null ? null : projection.message(audience, locale);
    }

    /**
     * 解析渠道编码。
     */
    private String resolveChannelCode(PaymentRouteResultDTO routeResultDTO, ChannelPaymentResponse response) {
        if (response != null && StringUtils.hasText(response.getChannelCode())) {
            return response.getChannelCode();
        }
        return routeResultDTO == null ? null : routeResultDTO.getChannelCode();
    }

    /**
     * 本次请求未指定回调地址时，后续动作按原交易精确分片身份继承回调地址。
     */
    private String resolveCallbackUrl(PaymentCreateCommandDTO commandDTO) {
        if (StringUtils.hasText(commandDTO.getCallbackUrl())) {
            return commandDTO.getCallbackUrl();
        }
        if (commandDTO.getTransactionInfo() != null && StringUtils.hasText(commandDTO.getTransactionInfo().getCallbackUrl())) {
            return commandDTO.getTransactionInfo().getCallbackUrl();
        }
        return resolveSourceTransactionCallbackUrl(commandDTO);
    }

    /**
     * 后续动作按源交易精确分片时间继承 Payment 内部保存的通知地址。
     */
    private String resolveSourceTransactionCallbackUrl(PaymentCreateCommandDTO commandDTO) {
        PaymentCreateCommandDTO.TransactionInfoDTO transactionInfo = commandDTO.getTransactionInfo();
        if (transactionInfo == null
                || !StringUtils.hasText(transactionInfo.getSourceTransactionId())
                || transactionInfo.getSourceTransactionDateTime() == null
                || !StringUtils.hasText(commandDTO.getMerchantId())) {
            return null;
        }
        TransactionMerchantNotificationDO sourceNotification =
                transactionMerchantNotificationMapper.selectLatestConfigByTransactionId(
                        commandDTO.getMerchantId(),
                        transactionInfo.getSourceTransactionId(),
                        transactionInfo.getSourceTransactionDateTime());
        return sourceNotification == null ? null : sourceNotification.getCallbackUrl();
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
     * 对管理端交易交互正文执行最小脱敏，保留普通业务字段用于排障。
     *
     * @param value 待写入商户/渠道交互审计正文的对象
     * @return 最小脱敏后的 JSON 文本
     */
    private String transactionInteractionJson(Object value) {
        if (value == null) {
            return null;
        }
        return SensitiveDataMaskUtils.maskTransactionInteractionJsonSafely(JsonUtils.toJsonString(value));
    }

    /**
     * 移除请求地址中的敏感查询参数。
     */
    private String maskUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return null;
        }
        int queryIndex = url.indexOf('?');
        return queryIndex < 0 ? url : url.substring(0, queryIndex) + "?***";
    }

    /**
     * 计算文本的 SHA-256 十六进制摘要。
     */
    private String sha256Hex(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) {
                builder.append(String.format("%02x", item));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR.getCode(), "SHA-256 digest unavailable");
        }
    }

    /**
     * 返回默认时间。
     */
    private LocalDateTime defaultTime(LocalDateTime value, LocalDateTime fallback) {
        return value == null ? fallback : value;
    }

    /**
     * 将文本截断到持久化字段允许的长度。
     */
    private String safeLength(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    /**
     * 判断交易结果是否仍处于非终态。
     */
    private boolean isNonTerminal(PaymentCreateResultDTO resultDTO) {
        return !PaymentTransactionStatusEnum.SUCCESS.getCode().equals(resultDTO.getStatus())
                && !PaymentTransactionStatusEnum.FAILED.getCode().equals(resultDTO.getStatus());
    }

    /**
     * 将空金额转换为零值。
     */
    private BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 将业务时间转换为 UTC 时间。
     */
    private LocalDateTime toUtcTime(LocalDateTime transactionDateTime, String timeZone) {
        ZoneId zoneId = ZoneId.of(timeZone == null || timeZone.isBlank() ? DEFAULT_TIME_ZONE : timeZone);
        return transactionDateTime.atZone(zoneId).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionChannelRequestDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionChannelInteractionLogDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionFlowEventDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionStatusHistoryDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionAmountChangeLogDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionMerchantNotificationDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionMerchantApiInteractionLogDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 填充交易发生时间和分片时间。
     */
    private void fillTransactionTime(TransactionPaymentMethodInfoDO target, LocalDateTime transactionDateTime) {
        target.setTransactionDateTime(transactionDateTime);
        target.setTransactionUtcTime(toUtcTime(transactionDateTime, DEFAULT_TIME_ZONE));
        target.setTransactionTimeZone(DEFAULT_TIME_ZONE);
    }

    /**
     * 校验交易记录命令与结果包含完整业务身份。
     */
    private void validate(PaymentCreateCommandDTO commandDTO, PaymentCreateResultDTO resultDTO) {
        if (commandDTO == null
                || resultDTO == null
                || commandDTO.getTransactionDateTime() == null
                || !StringUtils.hasText(commandDTO.getMerchantId())
                || !StringUtils.hasText(commandDTO.getMerchantOrderNo())
                || commandDTO.getAmount() == null
                || !StringUtils.hasText(commandDTO.getCurrency())
                || !StringUtils.hasText(resultDTO.getOperationId())
                || !StringUtils.hasText(resultDTO.getTransactionId())
                || !StringUtils.hasText(resultDTO.getTransactionType())
                || !StringUtils.hasText(resultDTO.getStatus())
                || !StringUtils.hasText(resultDTO.getProcessStage())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
    }

    /**
     * 校验后续动作记录。
     */
    private void validateFollowUpRecord(TransactionFollowUpRecordDTO recordDTO) {
        if (recordDTO == null
                || recordDTO.getSourceOrderDO() == null
                || recordDTO.getCommandDTO() == null
                || recordDTO.getResultDTO() == null
                || !StringUtils.hasText(recordDTO.getSourceOrderDO().getOperationId())
                || recordDTO.getSourceOrderDO().getTransactionDateTime() == null
                || recordDTO.getCommandDTO().getTransactionDateTime() == null
                || !StringUtils.hasText(recordDTO.getResultDTO().getTransactionId())
                || !StringUtils.hasText(recordDTO.getResultDTO().getOperationId())
                || !StringUtils.hasText(recordDTO.getResultDTO().getTransactionType())
                || !StringUtils.hasText(recordDTO.getResultDTO().getStatus())
                || !StringUtils.hasText(recordDTO.getResultDTO().getProcessStage())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
    }

    /**
     * 后续交易不重复占用首次交易的累计限额预占，因此固定跳过本次风险预占。
     *
     * @param recordDTO 后续交易记录上下文
     * @return {@link PaymentRiskDecisionEnum#SKIP}
     */
    private PaymentRiskDecisionEnum resolveFollowUpRiskDecision(TransactionFollowUpRecordDTO recordDTO) {
        return PaymentRiskDecisionEnum.SKIP;
    }

    /**
     * 构造支付流程中的风控审计文本，仅记录决策、记录号和原因摘要，不包含卡号等敏感值。
     *
     * @param commandDTO       支付命令
     * @param riskDecisionEnum 风控决策
     * @return 可写入交易流程事件的脱敏文本
     */
    private String riskFlowEventContent(PaymentCreateCommandDTO commandDTO, PaymentRiskDecisionEnum riskDecisionEnum) {
        if (PaymentRiskDecisionEnum.SKIP == riskDecisionEnum) {
            return "内风控决策：SKIP（当前交易类型不适用）";
        }
        StringBuilder content = new StringBuilder("内风控决策：")
                .append(riskDecisionEnum == null ? "UNKNOWN" : riskDecisionEnum.getCode());
        if (commandDTO != null && StringUtils.hasText(commandDTO.getRiskRecordNo())) {
            content.append("；风控记录号：").append(commandDTO.getRiskRecordNo());
        }
        if (commandDTO != null && StringUtils.hasText(commandDTO.getRiskCode())) {
            content.append("；风控原因码：").append(commandDTO.getRiskCode());
        }
        if (commandDTO != null && StringUtils.hasText(commandDTO.getRiskMessage())) {
            content.append("；风控原因：").append(commandDTO.getRiskMessage());
        }
        return content.toString();
    }

    /**
     * 计算交易时间所属季度的开始时刻。
     *
     * @param transactionDateTime 交易分片时间
     * @return 季度开始时刻
     */
    private LocalDateTime quarterBegin(LocalDateTime transactionDateTime) {
        int firstMonth = ((transactionDateTime.getMonthValue() - 1) / 3) * 3 + 1;
        return LocalDateTime.of(transactionDateTime.getYear(), firstMonth, 1, 0, 0);
    }

    /**
     * 返回逻辑查询开始时间；未指定时使用最早已验证物理节点。
     *
     * @param requestedBegin 调用方指定开始时间，可为空
     * @return 可用于 ShardingSphere 路由的开始时间
     */
    private LocalDateTime logicalBegin(LocalDateTime requestedBegin) {
        if (requestedBegin != null) {
            return requestedBegin;
        }
        String earliestSuffix = transactionShardingProperties.getPhysicalNodes().stream()
                .min(String::compareTo)
                .orElseThrow(() -> new ServiceException(
                        ApiResultEnum.COMMON_FAILED.getCode(), "transaction sharding has no verified physical node"));
        if (!earliestSuffix.matches("\\d{4}0[1-4]")) {
            throw new ServiceException(
                    ApiResultEnum.COMMON_FAILED.getCode(), "transaction sharding physical node is invalid");
        }
        int year = Integer.parseInt(earliestSuffix.substring(0, 4));
        int quarter = Integer.parseInt(earliestSuffix.substring(5));
        return LocalDateTime.of(year, (quarter - 1) * 3 + 1, 1, 0, 0);
    }

    /**
     * 将现有包含式结束时间转换为 DATETIME(3) 半开区间上界。
     *
     * @param endTime 现有查询结束时间
     * @return 不包含的结束时间
     */
    private LocalDateTime exclusiveEnd(LocalDateTime endTime) {
        LocalDateTime actualEnd = endTime == null ? LocalDateTime.now() : endTime;
        return actualEnd.plusNanos(1_000_000L);
    }

    /**
     * 统计生命周期内的既有交易动作。
     */
    private int countExistingOperations(String operationId, LocalDateTime sourceTransactionDateTime, LocalDateTime actionTransactionDateTime) {
        LocalDateTime beginTime = sourceTransactionDateTime.isAfter(actionTransactionDateTime)
                ? actionTransactionDateTime
                : sourceTransactionDateTime;
        LocalDateTime endTime = sourceTransactionDateTime.isAfter(actionTransactionDateTime)
                ? sourceTransactionDateTime
                : actionTransactionDateTime;
        return transactionOperationMapper.countByOperationId(
                operationId, logicalBegin(beginTime), exclusiveEnd(endTime));
    }

    /**
     * 解析交易日期时间。
     */
    private LocalDateTime resolveSourceTransactionDateTime(String transactionId) {
        if (!StringUtils.hasText(transactionId)) {
            return null;
        }
        TransactionLocatorDO locator = transactionLocatorMapper == null ? null
                : transactionLocatorMapper.selectByTransactionIdForTrustedService(transactionId);
        if (locator != null) {
            return locator.getTransactionDateTime();
        }
        // 全局号中的时间只是分配时间，不能用来推断真实交易的分片。
        return GlobalIdValidator.isValid(transactionId)
                ? null : transactionShardingKeyParser.parseTransactionDateTime(transactionId);
    }

    /**
     * 解析动作日期时间。
     */
    private LocalDateTime parseOperationDateTime(String operationId) {
        return transactionShardingKeyParser.parseOperationDateTime(operationId);
    }

}
