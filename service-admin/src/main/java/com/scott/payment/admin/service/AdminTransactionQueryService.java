package com.scott.payment.admin.service;

import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackDetailResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelInteractionLogResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelLogQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationDetailResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationDeliveryLogResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.OpenApiAdmissionAttemptQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.OpenApiAdmissionAttemptResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionDetailResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionDetailRecordResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOperationResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOperationSummaryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOperationSearchResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOrderSummaryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOrderSearchResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOrderResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionPageQuery;
import com.scott.payment.component.core.model.PageResult;

import java.time.LocalDateTime;

/**
 * 管理后台交易只读查询服务，位于 service-admin 服务层，直接读取交易备库分表。
 */
public interface AdminTransactionQueryService {

    /** 用原动作幂等定位固定分片并读取建单前 OpenAPI 拒绝事实。 */
    OpenApiAdmissionAttemptResponse findOpenApiAdmissionAttempt(OpenApiAdmissionAttemptQuery query,
                                                              AdminMerchantDataScope scope);

    /**
     * 查询交易主单；筛选条件、分页上限和数据范围由方法参数共同限定。
     * <p>
     * 只读操作；实现必须沿用 运营后台服务 既有权限、数据范围和空结果约定。
     * </p>
     * @param query 查询条件对象，包含筛选字段、时间范围、分页参数和数据范围
     * @return 查询得到的业务对象、分页结果或空结果
     */
    PageResult<TransactionOrderResponse> pageOrders(TransactionPageQuery query, AdminMerchantDataScope scope);

    /**
     * 按异步任务冻结的管理端商户范围分页查询交易主单。
     *
     * @param query 冻结筛选和内部页码
     * @param dataScope 任务创建时冻结的商户范围
     * @return 范围收紧后的交易主单分页
     */
    PageResult<TransactionOrderResponse> pageOrdersForExport(
            TransactionPageQuery query, AdminMerchantDataScope dataScope);

    /**
     * 查询交易生命周期主单分页及相同条件下的全量统计。
     *
     * @param query 查询条件对象，包含筛选字段、时间范围、分页参数和数据范围
     * @return 主单分页和全量统计
     */
    TransactionOrderSearchResponse searchOrders(TransactionPageQuery query, AdminMerchantDataScope scope);

    /** 查询交易主单全量统计。 */
    TransactionOrderSummaryResponse summarizeOrders(TransactionPageQuery query, AdminMerchantDataScope scope);

    /**
     * 查询交易动作；筛选条件、分页上限和数据范围由方法参数共同限定。
     * <p>
     * 只读操作；实现必须沿用 运营后台服务 既有权限、数据范围和空结果约定。
     * </p>
     * @param query 查询条件对象，包含筛选字段、时间范围、分页参数和数据范围
     * @return 查询得到的业务对象、分页结果或空结果
     */
    PageResult<TransactionOperationResponse> pageOperations(TransactionPageQuery query, AdminMerchantDataScope scope);

    /**
     * 按异步任务冻结的管理端商户范围分页查询交易操作流水。
     *
     * @param query 冻结筛选和内部页码
     * @param dataScope 任务创建时冻结的商户范围
     * @return 范围收紧后的交易操作分页
     */
    PageResult<TransactionOperationResponse> pageOperationsForExport(
            TransactionPageQuery query, AdminMerchantDataScope dataScope);

    /**
     * 查询交易动作；筛选条件、分页上限和数据范围由方法参数共同限定。
     * <p>
     * 只读操作；实现必须沿用 运营后台服务 既有权限、数据范围和空结果约定。
     * </p>
     * @param query 查询条件对象，包含筛选字段、时间范围、分页参数和数据范围
     * @return 查询得到的业务对象、分页结果或空结果
     */
    TransactionOperationSearchResponse searchOperations(TransactionPageQuery query, AdminMerchantDataScope scope);

    /** 查询交易动作全量统计。 */
    TransactionOperationSummaryResponse summarizeOperations(TransactionPageQuery query, AdminMerchantDataScope scope);

    /**
     * 为已定位业务对象的内部聚合查询交易详情。
     * @param transactionId 平台交易号，用于定位主单、动作单、渠道请求和回调记录
     * @param transactionDateTime 时间值，使用系统约定时区或调用方传入的业务时区解释
     * @param rootTransactionDateTime 时间值，使用系统约定时区或调用方传入的业务时区解释
     * @return 包含主单、动作、金额、支付工具和状态时间线的交易详情
     */
    TransactionDetailResponse detail(String transactionId,
                                     LocalDateTime transactionDateTime,
                                     LocalDateTime rootTransactionDateTime);

    /** 按当前操作员的可信商户范围查询完整交易详情。 */
    TransactionDetailResponse detail(String transactionId,
                                     LocalDateTime transactionDateTime,
                                     LocalDateTime rootTransactionDateTime,
                                     AdminMerchantDataScope scope);

    /**
     * 按可信商户范围读取后台资金动作需要的原交易事实，范围外动作不装配聚合详情。
     */
    TransactionDetailResponse detailForAction(String transactionId,
                                              LocalDateTime transactionDateTime,
                                              LocalDateTime rootTransactionDateTime,
                                              AdminMerchantDataScope scope);

    /**
     * 查询管理端页面首屏所需的交易核心详情，不装配高量日志集合。
     *
     * @param transactionId 平台交易号
     * @param transactionDateTime 列表返回的真实交易分片时间
     * @param rootTransactionDateTime 生命周期根主单真实分片时间
     * @return 订单、动作、参与方和金额等核心详情
     */
    TransactionDetailResponse detailSummary(String transactionId,
                                            LocalDateTime transactionDateTime,
                                            LocalDateTime rootTransactionDateTime,
                                            AdminMerchantDataScope scope);

    /**
     * 分页查询交易详情指定板块的脱敏摘要记录。
     *
     * @param transactionId 平台交易号
     * @param transactionDateTime 列表返回的真实交易分片时间
     * @param rootTransactionDateTime 生命周期根主单真实分片时间
     * @param section 详情板块：TIMELINE、CHANNEL、CALLBACK、NOTIFICATION 或 MERCHANT_API
     * @param pageNo 页码，从 1 开始
     * @param pageSize 每页记录数，最大 100
     * @return 按发生时间倒序排列的详情记录分页
     */
    PageResult<TransactionDetailRecordResponse> pageDetailRecords(
            String transactionId,
            LocalDateTime transactionDateTime,
            LocalDateTime rootTransactionDateTime,
            String section,
            long pageNo,
            long pageSize,
            AdminMerchantDataScope scope);

    /**
     * 按业务号读取单条日志的完整脱敏正文。
     *
     * @param transactionId 平台交易号
     * @param transactionDateTime 列表返回的真实交易分片时间
     * @param rootTransactionDateTime 生命周期根主单真实分片时间
     * @param recordType 允许加载正文的稳定记录类型
     * @param recordId 记录业务号
     * @return 单条完整脱敏记录
     */
    TransactionDetailRecordResponse detailRecordPayload(
            String transactionId,
            LocalDateTime transactionDateTime,
            LocalDateTime rootTransactionDateTime,
            String recordType,
            String recordId,
            AdminMerchantDataScope scope);

    /**
     * 查询渠道日志；筛选条件、分页上限和数据范围由方法参数共同限定。
     * <p>
     * 只读操作；实现必须沿用 运营后台服务 既有权限、数据范围和空结果约定。
     * </p>
     * @param query 查询条件对象，包含筛选字段、时间范围、分页参数和数据范围
     * @return 查询得到的业务对象、分页结果或空结果
     */
    PageResult<ChannelInteractionLogResponse> pageChannelLogs(ChannelLogQuery query);

    /**
     * 分页查询渠道回调记录。
     * <p>
     * 只读操作；实现必须沿用 运营后台服务 既有权限、数据范围和空结果约定。
     * </p>
     * @param query 筛选字段、时间范围和分页参数
     * @param dataScope 当前操作员的商户数据范围
     * @return 查询得到的业务对象、分页结果或空结果
     */
    PageResult<ChannelCallbackResponse> pageChannelCallbacks(ChannelCallbackQuery query,
                                                            AdminMerchantDataScope dataScope);

    /** 按回调业务号、分片时间和操作员商户范围查询单条脱敏记录。 */
    ChannelCallbackDetailResponse channelCallbackDetail(String callbackId, LocalDateTime transactionDateTime,
                                                        int deliveryPage,
                                                        AdminMerchantDataScope dataScope);

    /**
     * 查询商户通知任务；筛选条件、分页上限和数据范围由方法参数共同限定。
     * <p>
     * 只读操作；实现必须沿用 运营后台服务 既有权限、数据范围和空结果约定。
     * </p>
     * @param query 查询条件对象，包含筛选字段、时间范围、分页参数和数据范围
     * @return 查询得到的业务对象、分页结果或空结果
     */
    PageResult<MerchantNotificationResponse> pageMerchantNotifications(
            MerchantNotificationQuery query, AdminMerchantDataScope scope);

    /**
     * 按异步任务冻结的管理端商户范围分页查询商户通知记录。
     *
     * @param query 冻结筛选和内部页码
     * @param dataScope 任务创建时冻结的商户范围
     * @return 范围收紧后的商户通知分页
     */
    PageResult<MerchantNotificationResponse> pageMerchantNotificationsForExport(
            MerchantNotificationQuery query, AdminMerchantDataScope dataScope);

    /**
     * 查询单个商户通知任务快照。
     *
     * @param notifyId 通知任务号
     * @param transactionDateTime 页面列表返回的真实交易分片时间
     * @return 通知任务详情；兼容字段 deliveryLogs 固定为空，投递记录使用独立分页接口查询
     */
    MerchantNotificationDetailResponse merchantNotificationDetail(String notifyId,
                                                                   LocalDateTime transactionDateTime,
                                                                   AdminMerchantDataScope scope);

    /**
     * 分页查询单个商户通知任务的投递尝试日志，最新尝试优先。
     *
     * @param notifyId 通知任务号
     * @param transactionDateTime 页面列表返回的真实交易分片时间
     * @param pageNo 页码，从 1 开始
     * @param pageSize 每页记录数，最大 100
     * @return 投递日志分页
     */
    PageResult<MerchantNotificationDeliveryLogResponse> pageMerchantNotificationDeliveryLogs(
            String notifyId,
            LocalDateTime transactionDateTime,
            long pageNo,
            long pageSize,
            AdminMerchantDataScope scope);

    /**
     * 按当前操作员的数据权限定位可重发的确切终态通知任务。
     */
    RetryableMerchantNotification findRetryableMerchantNotification(
            String transactionId, LocalDateTime transactionDateTime, AdminMerchantDataScope scope);

    /** 人工重发命令使用的真实通知任务号及归属商户。 */
    record RetryableMerchantNotification(String notifyId, String merchantId) {
    }
}
