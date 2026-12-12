package com.scott.payment.admin.application.transaction;

import com.scott.payment.admin.dto.transaction.MerchantNotificationRetryRequest;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.admin.service.AdminTransactionQueryService;
import com.scott.payment.admin.service.AdminTransactionQueryService.RetryableMerchantNotification;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ApiException;
import com.scott.payment.component.mq.constant.MqTag;
import com.scott.payment.component.mq.constant.MqTopic;
import com.scott.payment.component.mq.message.MerchantNotificationRetryMessage;
import com.scott.payment.component.mq.publisher.ReliableMqPublisher;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.UUID;

/**
 * 管理后台人工重发商户终态回调应用服务，只写主库 Outbox，由 service-data 消费后执行外部 HTTP 回调
 */
@Service
public class AdminMerchantNotificationRetryApplicationService {

    /**
     * 人工重发 Outbox 事件号前缀。
     */
    private static final String EVENT_ID_PREFIX = "MNR-";

    /**
     * 可靠 MQ Outbox 发布器。
     */
    private final ReliableMqPublisher reliableMqPublisher;

    /**
     * 交易逻辑表强一致查询服务，用于人工重发前校验终态和通知任务。
     */
    private final AdminTransactionQueryService transactionQueryService;
    private final AdminMerchantDataScopeResolver merchantDataScopeResolver;

    /**
     * 创建人工重发应用服务。
     *
     * @param reliableMqPublisher 主库可靠消息发布器
     * @param transactionQueryService 交易逻辑表强一致查询服务
     * @param merchantDataScopeResolver 当前 Admin 账号的商户范围解析器
     */
    public AdminMerchantNotificationRetryApplicationService(ReliableMqPublisher reliableMqPublisher,
                                                            AdminTransactionQueryService transactionQueryService,
                                                            AdminMerchantDataScopeResolver merchantDataScopeResolver) {
        this.reliableMqPublisher = reliableMqPublisher;
        this.transactionQueryService = transactionQueryService;
        this.merchantDataScopeResolver = merchantDataScopeResolver;
    }

    /**
     * 将人工重发请求冻结为可靠 MQ 事件。
     *
     * <p>该方法不读取密钥、不构造 JWT、不访问商户 URL。消息提交后由 service-data 立即消费并执行一次
     * 独立人工回调，以事件号作为回调 JWT eventId/jti 和 Header 事件 ID；该操作不进入自动五次计划。</p>
     *
     * @param request 交易号、真实分片时间和可选请求号
     * @return 已写入 Outbox 的稳定事件号
     */
    public String retry(MerchantNotificationRetryRequest request) {
        if (request == null
                || !StringUtils.hasText(request.getTransactionId())
                || request.getTransactionDateTime() == null) {
            throw new IllegalArgumentException("transactionId and transactionDateTime are required");
        }
        String transactionId = request.getTransactionId().trim();
        InternalAuthAccount account = InternalAuthContextHolder.get();
        RetryableMerchantNotification target = transactionQueryService.findRetryableMerchantNotification(
                transactionId, request.getTransactionDateTime(), merchantDataScopeResolver.resolve(account));
        if (target == null) {
            throw new ApiException(
                    ApiResultEnum.PARAM_INVALID,
                    "only a terminal transaction with a retryable merchant notification can be resent");
        }
        String requestId = StringUtils.hasText(request.getRequestId())
                ? request.getRequestId().trim()
                : UUID.randomUUID().toString();
        // 沿用已有事件号，Outbox 唯一键及业务快照同时校验目标和操作者，阻止同一请求号改投。
        String eventId = EVENT_ID_PREFIX + requestId;
        MerchantNotificationRetryMessage message = new MerchantNotificationRetryMessage();
        message.setMessageId(eventId);
        message.setEventType(MqTag.MERCHANT_NOTIFICATION_RETRY_REQUESTED);
        message.setTransactionId(transactionId);
        message.setNotifyId(target.notifyId());
        message.setMerchantId(target.merchantId());
        message.setTransactionDateTime(request.getTransactionDateTime());
        message.setRequestId(requestId);
        message.setRequestedBy("admin:" + account.getAppId() + ":" + account.getAccountId());
        return reliableMqPublisher.publish(
                MqTopic.PAYMENT_EVENT,
                MqTag.MERCHANT_NOTIFICATION_RETRY_REQUESTED,
                message);
    }
}
