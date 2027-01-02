package com.scott.payment.clearing.mq;

import com.scott.payment.clearing.application.ClearingProcessingApplicationService;
import com.scott.payment.clearing.application.ClearingProcessingResult;
import com.scott.payment.clearing.config.ClearingProperties;
import com.scott.payment.clearing.support.ClearingOperationalMetrics;
import com.scott.payment.clearing.support.ClearingTimeSupport;
import com.scott.payment.component.core.id.GlobalIdGenerator;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.trace.TraceContext;
import com.scott.payment.component.mq.constant.MqTag;
import com.scott.payment.component.mq.constant.MqTopic;
import com.scott.payment.component.mq.message.PaymentTransactionEventMessage;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.spring.annotation.ConsumeMode;
import org.apache.rocketmq.spring.annotation.MessageModel;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQPushConsumerLifecycleListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Clock;

/**
 * 交易终态清分消费者。
 *
 * <p>同一操作使用顺序消费，消息仅作为触发信号，数据库中的动作状态和消费幂等才是财务权威事实。
 * 受控业务失败完成落库后可以 ACK；未知技术异常继续抛给 RocketMQ 重试。</p>
 */
@Slf4j
@Component
@RocketMQMessageListener(
        topic = MqTopic.PAYMENT_TRANSACTION_FIFO,
        consumerGroup = "service-clearing-transaction-terminal",
        selectorExpression = MqTag.TRANSACTION_STATUS_CHANGED + " || " + MqTag.TRANSACTION_CALLBACK_PROCESSED,
        consumeMode = ConsumeMode.ORDERLY,
        messageModel = MessageModel.CLUSTERING,
        maxReconsumeTimes = 16)
public class TransactionTerminalClearingConsumer
        implements RocketMQListener<String>, RocketMQPushConsumerLifecycleListener {

    private final ClearingProcessingApplicationService applicationService;
    private final GlobalIdGenerator idGenerator;
    private final ClearingProperties properties;
    private final ClearingOperationalMetrics metrics;
    private final Clock clock;

    /**
     * 创建交易终态清分消费者。
     *
     * @param applicationService 清分应用编排服务
     * @param idGenerator 单次处理租约编号生成器
     * @param properties 清分消费线程参数
     * @param metrics 清分低基数运行指标
     */
    @Autowired
    public TransactionTerminalClearingConsumer(ClearingProcessingApplicationService applicationService,
                                               GlobalIdGenerator idGenerator,
                                               ClearingProperties properties,
                                               ClearingOperationalMetrics metrics) {
        this(applicationService, idGenerator, properties, metrics, Clock.systemUTC());
    }

    /**
     * 创建可注入时钟的交易终态清分消费者，供测试固定跨日和跨季度时点。
     *
     * @param applicationService 清分应用编排服务
     * @param idGenerator 单次处理租约编号生成器
     * @param properties 清分消费线程参数
     * @param metrics 清分低基数运行指标
     * @param clock 当前绝对时刻来源
     */
    TransactionTerminalClearingConsumer(ClearingProcessingApplicationService applicationService,
                                        GlobalIdGenerator idGenerator,
                                        ClearingProperties properties,
                                        ClearingOperationalMetrics metrics,
                                        Clock clock) {
        this.applicationService = applicationService;
        this.idGenerator = idGenerator;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    /**
     * 消费单条交易终态事件。
     *
     * @param payload 不含卡数据、费用配置或渠道凭据的交易事件 JSON
     */
    @Override
    public void onMessage(String payload) {
        PaymentTransactionEventMessage message = parse(payload);
        TraceContext.setTraceId(TraceContext.resolveOrCreate(message.getTraceId()));
        try {
            ClearingProcessingResult result = applicationService.process(
                    message, processingOwner(), ClearingTimeSupport.now(clock));
            log.info("交易终态清分消息处理完成, event: TRANSACTION_CLEARING_TERMINAL_CONSUMED, traceId: {}, messageId: {}, transactionId: {}, operationId: {}, result: {}",
                    TraceContext.getTraceId(), message.getMessageId(), message.getTransactionId(),
                    message.getOperationId(), result);
        } finally {
            TraceContext.clear();
        }
    }

    /**
     * 按清分配置调整 RocketMQ 消费线程，配置校验由启动门禁统一执行。
     *
     * @param consumer 即将启动的交易 FIFO 消费者
     */
    @Override
    public void prepareStart(DefaultMQPushConsumer consumer) {
        consumer.setConsumeThreadMin(properties.getConsumerMinThreads());
        consumer.setConsumeThreadMax(properties.getConsumerMaxThreads());
    }

    /**
     * 反序列化并校验交易终态消息外壳；业务身份和状态规则由应用层继续校验。
     *
     * @param payload Broker 投递的非敏感 JSON
     * @return 非空交易终态消息
     * @throws IllegalArgumentException 载荷为空、反序列化失败或结果为空时抛出
     */
    private PaymentTransactionEventMessage parse(String payload) {
        if (!StringUtils.hasText(payload)) {
            metrics.recordMessageRejected("TERMINAL", "EMPTY");
            throw new IllegalArgumentException("transaction terminal clearing payload is empty");
        }
        PaymentTransactionEventMessage message;
        try {
            message = JsonUtils.parseObject(
                    payload, PaymentTransactionEventMessage.class);
        } catch (RuntimeException exception) {
            metrics.recordMessageRejected("TERMINAL", "DESERIALIZATION");
            throw new IllegalArgumentException("transaction terminal clearing payload is invalid", exception);
        }
        if (message == null) {
            metrics.recordMessageRejected("TERMINAL", "NULL_MESSAGE");
            throw new IllegalArgumentException("transaction terminal clearing payload is invalid");
        }
        return message;
    }

    /**
     * 为本次消息生成唯一处理租约持有者标识。
     *
     * @return 本次数据库处理租约的唯一执行者标识。
     */
    private String processingOwner() {
        return "service-clearing:" + idGenerator.nextId();
    }
}
