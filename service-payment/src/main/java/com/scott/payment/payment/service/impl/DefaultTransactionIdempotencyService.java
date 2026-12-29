package com.scott.payment.payment.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.scott.payment.component.db.sharding.TransactionPrimaryRouteScope;
import com.scott.payment.payment.entity.TransactionIdempotencyDO;
import com.scott.payment.payment.mapper.TransactionIdempotencyMapper;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.service.TransactionIdempotencyService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 支付交易请求的持久化幂等服务。
 *
 * <p>幂等身份由 scope 与标准化 key 共同定义，数据库唯一约束是并发请求的最终保护。
 * 记录同时保存请求指纹和首次结果快照，用于区分“相同请求重放”与“同一幂等键参数冲突”；
 * 终态同步使用条件更新，晚到回调或重复查询不得覆盖既有 SUCCESS/FAILED。</p>
 */
@Service
public class DefaultTransactionIdempotencyService implements TransactionIdempotencyService {

    /**
     * 幂等未删除标识。
     */
    private static final int NOT_DELETED = 0;

    /**
     * 初始乐观锁版本。
     */
    private static final int INITIAL_VERSION = 0;

    /**
     * 幂等记录默认保留天数。
     */
    private static final long DEFAULT_EXPIRE_DAYS = 30L;

    /**
     * 一步支付交易类型。
     */
    private static final String PAYMENT = "PAYMENT";

    /**
     * 授权交易类型。
     */
    private static final String AUTHORIZATION = "AUTHORIZATION";

    /**
     * 预授权交易类型。
     */
    private static final String PRE_AUTHORIZATION = "PRE_AUTHORIZATION";

    /**
     * 首次交易请求幂等范围。
     */
    private static final String TRANSACTION_OPERATION_SCOPE = "TRANSACTION_OPERATION";

    /**
     * 商户订单支付流守卫范围。
     */
    private static final String MERCHANT_ORDER_FLOW_SCOPE = "MERCHANT_ORDER_FLOW";

    /**
     * 交易幂等 Mapper。
     */
    private final TransactionIdempotencyMapper idempotencyMapper;

    /**
     * 创建交易幂等服务默认实现。
     *
     * @param idempotencyMapper 交易幂等 Mapper
     */
    public DefaultTransactionIdempotencyService(TransactionIdempotencyMapper idempotencyMapper) {
        this.idempotencyMapper = idempotencyMapper;
    }

    /**
     * 构建交易动作幂等键。
     *
     * @param merchantId      商户号
     * @param merchantOrderId 商户本次 API 请求唯一标识
     * @param transactionType 交易类型
     * @return 幂等键
     */
    @Override
    public String buildTransactionOperationKey(String merchantId, String merchantOrderId, String transactionType) {
        return String.join(":",
                normalize(merchantId),
                normalize(merchantOrderId),
                normalize(transactionType));
    }

    /**
     * 查询幂等记录。
     *
     * @param scope 幂等范围
     * @param key   幂等键
     * @return 幂等记录
     */
    @Override
    public Optional<TransactionIdempotencyDO> find(String scope, String key) {
        return Optional.ofNullable(idempotencyMapper.selectOne(Wrappers.<TransactionIdempotencyDO>lambdaQuery()
                .eq(TransactionIdempotencyDO::getIdempotencyScope, scope)
                .eq(TransactionIdempotencyDO::getIdempotencyKey, key)
                .eq(TransactionIdempotencyDO::getDeleted, NOT_DELETED)
                .last("limit 1")));
    }

    /**
     * 按平台当前交易 ID 查询首次交易幂等记录。
     *
     * @param transactionId 平台当前交易唯一标识
     * @return 首次交易幂等记录
     */
    @Override
    public Optional<TransactionIdempotencyDO> findInitialTransaction(String transactionId) {
        return Optional.ofNullable(idempotencyMapper.selectOne(Wrappers.<TransactionIdempotencyDO>lambdaQuery()
                .eq(TransactionIdempotencyDO::getTransactionId, transactionId)
                .in(TransactionIdempotencyDO::getIdempotencyScope, TRANSACTION_OPERATION_SCOPE, MERCHANT_ORDER_FLOW_SCOPE)
                .in(TransactionIdempotencyDO::getTransactionType, PAYMENT, AUTHORIZATION, PRE_AUTHORIZATION)
                .eq(TransactionIdempotencyDO::getDeleted, NOT_DELETED)
                .orderByAsc(TransactionIdempotencyDO::getCreateTime)
                .last("limit 1")));
    }

    /**
     * 按收银尝试查找已绑定交易的准备记录，供回读恢复原动作。
     */
    @Override
    public List<TransactionIdempotencyDO> findAttachedCheckoutPreparations(String checkoutAnchor) {
        return idempotencyMapper.selectList(Wrappers.<TransactionIdempotencyDO>lambdaQuery()
                .eq(TransactionIdempotencyDO::getOperationId, checkoutAnchor)
                .eq(TransactionIdempotencyDO::getIdempotencyScope, "PAYMENT_PREPARATION")
                .eq(TransactionIdempotencyDO::getTransactionStatus, "ATTACHED")
                .in(TransactionIdempotencyDO::getTransactionType, PAYMENT, AUTHORIZATION, PRE_AUTHORIZATION)
                .eq(TransactionIdempotencyDO::getDeleted, NOT_DELETED)
                .last("limit 2"));
    }

    /**
     * 占用幂等键。
     *
     * @param record 幂等记录
     * @return true 表示首次占用成功
     */
    @Override
    public boolean tryBegin(TransactionIdempotencyDO record) {
        try {
            // 不做先查后插；并发胜负必须由数据库唯一约束原子决定。
            idempotencyMapper.insert(record);
            return true;
        } catch (DataIntegrityViolationException exception) {
            return false;
        }
    }

    /**
     * 只允许 FAILED 流守卫按当前版本重新进入 PROCESSING，并清除上一笔交易的结果引用。
     */
    @Override
    public boolean tryRestartFailedFlow(TransactionIdempotencyDO existingRecord,
                                        TransactionIdempotencyDO replacement) {
        if (existingRecord == null
                || replacement == null
                || replacement.getOperationId() == null || replacement.getTransactionId() == null
                || existingRecord.getId() == null
                || existingRecord.getVersion() == null) {
            return false;
        }
        // 在同一条条件更新内切换持有者并清除旧结果，旧动作无法再推进订单流。
        int affectedRows = idempotencyMapper.update(null, Wrappers.<TransactionIdempotencyDO>lambdaUpdate()
                .set(TransactionIdempotencyDO::getMerchantId, replacement.getMerchantId())
                .set(TransactionIdempotencyDO::getMerchantOrderNo, replacement.getMerchantOrderNo())
                .set(TransactionIdempotencyDO::getMerchantOrderId, replacement.getMerchantOrderId())
                .set(TransactionIdempotencyDO::getTransactionType, replacement.getTransactionType())
                .set(TransactionIdempotencyDO::getTransactionId, replacement.getTransactionId())
                .set(TransactionIdempotencyDO::getOperationId, replacement.getOperationId())
                .set(TransactionIdempotencyDO::getTransactionStatus, PaymentTransactionStatusEnum.PROCESSING.getCode())
                .set(TransactionIdempotencyDO::getRequestAmount, null)
                .set(TransactionIdempotencyDO::getRequestCurrency, null)
                .set(TransactionIdempotencyDO::getTransactionAmount, null)
                .set(TransactionIdempotencyDO::getTransactionCurrency, null)
                .set(TransactionIdempotencyDO::getTransactionDateTime, replacement.getTransactionDateTime())
                .set(TransactionIdempotencyDO::getTransactionUtcTime, replacement.getTransactionUtcTime())
                .set(TransactionIdempotencyDO::getTransactionTimeZone, replacement.getTransactionTimeZone())
                .set(TransactionIdempotencyDO::getTransactionTimezoneOffset, replacement.getTransactionTimezoneOffset())
                .set(TransactionIdempotencyDO::getRequestFingerprint, replacement.getRequestFingerprint())
                .set(TransactionIdempotencyDO::getResultSnapshot, null)
                .set(TransactionIdempotencyDO::getExpireTime, replacement.getExpireTime())
                .set(TransactionIdempotencyDO::getUpdateTime, replacement.getUpdateTime())
                .setSql("version = version + 1")
                .eq(TransactionIdempotencyDO::getId, existingRecord.getId())
                .eq(TransactionIdempotencyDO::getIdempotencyScope, MERCHANT_ORDER_FLOW_SCOPE)
                .eq(TransactionIdempotencyDO::getIdempotencyKey, existingRecord.getIdempotencyKey())
                .eq(TransactionIdempotencyDO::getTransactionStatus, PaymentTransactionStatusEnum.FAILED.getCode())
                .eq(TransactionIdempotencyDO::getVersion, existingRecord.getVersion())
                .eq(TransactionIdempotencyDO::getDeleted, NOT_DELETED));
        return affectedRows == 1;
    }

    /**
     * 渠道回调或主动查询只可把非终态交易幂等记录推进到终态，不能覆盖既有 SUCCESS/FAILED。
     *
     * <p>TRANSACTION_OPERATION 覆盖首次支付和全部后续动作；MERCHANT_ORDER_FLOW 只会由首次交易创建。
     * 不能按交易类型过滤前者，否则 Capture、Refund、Void 等异步终态仍会返回旧 PROCESSING 快照。</p>
     */
    @Override
    public int synchronizeInitialTransactionStatus(String transactionId, String transactionStatus) {
        if (transactionId == null || transactionId.isBlank()
                || (!PaymentTransactionStatusEnum.SUCCESS.getCode().equals(transactionStatus)
                && !PaymentTransactionStatusEnum.FAILED.getCode().equals(transactionStatus))) {
            return 0;
        }
        // 仅更新非终态记录；终态不可被晚到渠道结果或重复消费反向覆盖。
        return idempotencyMapper.update(null, Wrappers.<TransactionIdempotencyDO>lambdaUpdate()
                .set(TransactionIdempotencyDO::getTransactionStatus, transactionStatus)
                .set(TransactionIdempotencyDO::getUpdateTime, LocalDateTime.now())
                .setSql("version = version + 1")
                .eq(TransactionIdempotencyDO::getTransactionId, transactionId)
                .in(TransactionIdempotencyDO::getIdempotencyScope,
                        TRANSACTION_OPERATION_SCOPE, MERCHANT_ORDER_FLOW_SCOPE)
                .notIn(TransactionIdempotencyDO::getTransactionStatus,
                        PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentTransactionStatusEnum.FAILED.getCode())
                .eq(TransactionIdempotencyDO::getDeleted, NOT_DELETED));
    }

    /**
     * 保存首次处理结果快照。
     *
     * @param scope                  幂等范围
     * @param key                    幂等键
     * @param operationId            内部生命周期关联标识
     * @param transactionId          平台当前交易 ID
     * @param transactionStatus      交易状态
     * @param transactionAmount      交易金额，主币种单位
     * @param transactionCurrency    交易币种
     * @param resultSnapshot         返回结果 JSON 快照
     */
    @Override
    public void complete(String scope,
                         String key,
                         String operationId,
                         String transactionId,
                         String transactionStatus,
                         BigDecimal transactionAmount,
                         String transactionCurrency,
                         String resultSnapshot) {
        boolean orderFlow = MERCHANT_ORDER_FLOW_SCOPE.equals(scope);
        Integer ownerVersion = null;
        if (orderFlow) {
            // 单次动作仍可保存自身结果。订单流已被接管时，迟到结果不得修改共享行。
            TransactionIdempotencyDO owner;
            try (TransactionPrimaryRouteScope ignored = TransactionPrimaryRouteScope.open()) {
                owner = find(scope, key).orElse(null);
            }
            if (owner == null || operationId == null || transactionId == null || owner.getVersion() == null
                    || !operationId.equals(owner.getOperationId()) || !transactionId.equals(owner.getTransactionId())) {
                return;
            }
            ownerVersion = owner.getVersion();
        }
        // 读后仍可能发生终态同步或接管。版本竞争失败时保留新事实，不重试覆盖。
        idempotencyMapper.update(null, Wrappers.<TransactionIdempotencyDO>lambdaUpdate()
                .set(TransactionIdempotencyDO::getOperationId, operationId)
                .set(TransactionIdempotencyDO::getTransactionId, transactionId)
                .set(TransactionIdempotencyDO::getTransactionStatus, transactionStatus)
                .set(TransactionIdempotencyDO::getTransactionAmount, transactionAmount)
                .set(TransactionIdempotencyDO::getTransactionCurrency, transactionCurrency)
                .set(TransactionIdempotencyDO::getResultSnapshot, resultSnapshot)
                .set(TransactionIdempotencyDO::getUpdateTime, LocalDateTime.now())
                .setSql("version = version + 1")
                .eq(TransactionIdempotencyDO::getIdempotencyScope, scope)
                .eq(TransactionIdempotencyDO::getIdempotencyKey, key)
                .eq(orderFlow, TransactionIdempotencyDO::getOperationId, operationId)
                .eq(orderFlow, TransactionIdempotencyDO::getTransactionId, transactionId)
                .eq(orderFlow, TransactionIdempotencyDO::getVersion, ownerVersion)
                .and(wrapper -> wrapper
                        .notIn(TransactionIdempotencyDO::getTransactionStatus,
                                PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentTransactionStatusEnum.FAILED.getCode())
                        .or()
                        .eq(TransactionIdempotencyDO::getTransactionStatus, transactionStatus))
                .eq(TransactionIdempotencyDO::getDeleted, NOT_DELETED));
    }

    /**
     * 创建幂等占位记录。
     *
     * @param scope               幂等范围
     * @param key                 幂等键
     * @param merchantId          商户号
     * @param merchantOrderNo     商户订单号
     * @param merchantOrderId     商户本次 API 请求唯一标识
     * @param transactionType     交易类型
     * @param transactionDateTime 交易业务时间
     * @param timeZone            交易业务时区
     * @param requestFingerprint  请求体安全摘要
     * @param now                 当前系统时间
     * @return 幂等占位记录
     */
    @Override
    public TransactionIdempotencyDO newProcessingRecord(String scope,
                                                        String key,
                                                        String merchantId,
                                                        String merchantOrderNo,
                                                        String merchantOrderId,
                                                        String transactionType,
                                                        LocalDateTime transactionDateTime,
                                                        String timeZone,
                                                        String requestFingerprint,
                                                        LocalDateTime now) {
        // 占位记录先进入 PROCESSING，业务结果必须在同一事务编排中通过 complete 补齐。
        TransactionIdempotencyDO record = new TransactionIdempotencyDO();
        record.setIdempotencyScope(scope);
        record.setIdempotencyKey(key);
        record.setMerchantId(merchantId);
        record.setMerchantOrderNo(merchantOrderNo);
        record.setMerchantOrderId(merchantOrderId);
        record.setTransactionType(transactionType);
        record.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        record.setTransactionDateTime(transactionDateTime);
        record.setTransactionTimeZone(timeZone);
        record.setTransactionUtcTime(toUtcTime(transactionDateTime, timeZone));
        record.setRequestFingerprint(requestFingerprint);
        record.setExpireTime(now.plusDays(DEFAULT_EXPIRE_DAYS));
        record.setVersion(INITIAL_VERSION);
        record.setDeleted(NOT_DELETED);
        record.setCreateTime(now);
        record.setUpdateTime(now);
        return record;
    }

    /**
     * 规范化幂等键组成部分。
     */
    private String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 按业务时区把交易时间换算为 UTC，供幂等记录跨时区定位。
     *
     * @param transactionDateTime 无时区交易业务时间
     * @param timeZone            IANA 时区；为空时使用 Asia/Shanghai
     * @return 同一时刻对应的 UTC 本地时间
     */
    private LocalDateTime toUtcTime(LocalDateTime transactionDateTime, String timeZone) {
        ZoneId zoneId = ZoneId.of(timeZone == null || timeZone.isBlank() ? "Asia/Shanghai" : timeZone);
        return transactionDateTime.atZone(zoneId).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}
