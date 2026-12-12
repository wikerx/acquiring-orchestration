package com.scott.payment.admin.service.impl;

import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.TypeReference;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackDetailResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackDeliveryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackLogResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelInteractionLogResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelLogQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelRequestResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantApiInteractionLogResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationDeliveryLogResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationDetailResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.OpenApiAdmissionAttemptQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.OpenApiAdmissionAttemptResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionAmountSummaryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionAmountChangeResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionContactInfoResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionDetailRecordResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionDetailResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionFlowEventResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOperationResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOperationSearchResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOperationSummaryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOrderResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOrderSearchResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOrderSummaryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionPageQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionPaymentMethodSummaryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionPayerInfoResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.RiskTimelineEventResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionStatusHistoryResponse;
import com.scott.payment.admin.service.AdminTransactionQueryService;
import com.scott.payment.admin.service.AdminRiskTimelineQueryService;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ApiException;
import com.scott.payment.component.core.iso.IsoCurrencyResolver;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.model.PageRequest;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.core.openapi.result.OpenApiMessageAudience;
import com.scott.payment.component.core.openapi.result.OpenApiMessageLocale;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.core.openapi.result.OpenApiResultMessageCatalog;
import com.scott.payment.component.core.openapi.result.OpenApiTransactionProjection;
import com.scott.payment.component.core.openapi.result.OpenApiTransactionResultProjector;
import com.scott.payment.component.db.sharding.TransactionLogicalReadExecutor;
import com.scott.payment.component.db.sharding.TransactionQueryJdbcTemplateFactory;
import com.scott.payment.component.db.sharding.TransactionShardingProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.io.Serializable;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 管理后台交易只读查询服务。
 *
 * <p>服务通过 ShardingSphere 逻辑表执行跨季度查询、详情强一致读取和结果行数控制；
 * 管理端展示可包含经过过滤的渠道诊断摘要，但不得返回敏感报文或改变支付核心交易事实。</p>
 */
@Service
public class JdbcAdminTransactionQueryService implements AdminTransactionQueryService {

    private static final String DETAIL_SECTION_TIMELINE = "TIMELINE";
    private static final String DETAIL_SECTION_CHANNEL = "CHANNEL";
    private static final String DETAIL_SECTION_CALLBACK = "CALLBACK";
    private static final String DETAIL_SECTION_NOTIFICATION = "NOTIFICATION";
    private static final String DETAIL_SECTION_MERCHANT_API = "MERCHANT_API";

    private static final String DETAIL_RECORD_STATUS_HISTORY = "STATUS_HISTORY";
    private static final String DETAIL_RECORD_FLOW_EVENT = "FLOW_EVENT";
    private static final String DETAIL_RECORD_RISK_EVENT = "RISK_EVENT";
    private static final String DETAIL_RECORD_CHANNEL_REQUEST = "CHANNEL_REQUEST";
    private static final String DETAIL_RECORD_CHANNEL_INTERACTION = "CHANNEL_INTERACTION";
    private static final String DETAIL_RECORD_CHANNEL_CALLBACK = "CHANNEL_CALLBACK";
    private static final String DETAIL_RECORD_CHANNEL_CALLBACK_LOG = "CHANNEL_CALLBACK_LOG";
    private static final String DETAIL_RECORD_CHANNEL_CALLBACK_DELIVERY = "CHANNEL_CALLBACK_DELIVERY";

    private static final String CALLBACK_DELIVERY_COLUMNS = """
            d.delivery_id, d.received_time, d.signature_valid, d.accept_result, d.http_status,
            d.response_body, d.duration_millis, d.request_body_masked, d.request_body_sha256
            """;
    private static final String DETAIL_RECORD_MERCHANT_NOTIFICATION = "MERCHANT_NOTIFICATION";
    private static final String DETAIL_RECORD_MERCHANT_NOTIFICATION_LOG = "MERCHANT_NOTIFICATION_LOG";
    private static final String DETAIL_RECORD_MERCHANT_API = "MERCHANT_API";

    private static final Set<String> DETAIL_SECTIONS = Set.of(
            DETAIL_SECTION_TIMELINE,
            DETAIL_SECTION_CHANNEL,
            DETAIL_SECTION_CALLBACK,
            DETAIL_SECTION_NOTIFICATION,
            DETAIL_SECTION_MERCHANT_API);

    private static final Set<String> DETAIL_PAYLOAD_RECORD_TYPES = Set.of(
            DETAIL_RECORD_CHANNEL_INTERACTION,
            DETAIL_RECORD_CHANNEL_CALLBACK_LOG,
            DETAIL_RECORD_CHANNEL_CALLBACK_DELIVERY,
            DETAIL_RECORD_MERCHANT_NOTIFICATION,
            DETAIL_RECORD_MERCHANT_NOTIFICATION_LOG,
            DETAIL_RECORD_MERCHANT_API);

    /**
     * 交易生命周期主单逻辑表名。
     */
    private static final String TRANSACTION_ORDER_TABLE = "transaction_order";
    /**
     * 交易动作逻辑表名。
     */
    private static final String TRANSACTION_OPERATION_TABLE = "transaction_operation";
    /**
     * 交易支付方式快照逻辑表名。
     */
    private static final String TRANSACTION_PAYMENT_METHOD_INFO_TABLE = "transaction_payment_method_info";
    /**
     * 主单查询稳定显式投影，避免分片元数据刷新期间 SELECT * 产生列序错读。
     */
    private static final String ORDER_QUERY_COLUMNS = """
            operation_id, root_transaction_id, latest_transaction_id, merchant_id,
            merchant_order_no, merchant_order_id, merchant_website, payment_method, payment_brand,
            transaction_type, transaction_status, process_stage, pending_reason_code, fail_reason_code,
            label_currency, label_amount, label_currency_exponent, transaction_currency, transaction_amount,
            currency_exponent, transaction_rate, dcc_enabled, edc_enabled,
            label_authorized_amount, label_captured_amount, label_refunded_amount,
            label_available_capture_amount, label_available_refund_amount,
            authorized_amount, captured_amount, refunded_amount,
            available_capture_amount, available_refund_amount,
            settlement_currency, settlement_amount, settlement_rate, settlement_date,
            settlement_batch_no, settlement_transaction_id, settlement_transaction_date_time,
            settlement_status, reconciliation_status, accounting_status, channel_match_status,
            channel_code, channel_order_no, transaction_date_time, transaction_time_zone
            """;
    /**
     * 动作查询稳定显式投影，完整返回交易汇率和最终结算快照。
     */
    private static final String OPERATION_QUERY_COLUMNS = """
            o.operation_id, o.transaction_id, o.source_transaction_id, o.merchant_id,
            o.merchant_order_no, o.merchant_order_id, o.operation_sequence,
            o.transaction_type, o.transaction_status, o.process_stage, o.pending_reason_code, o.fail_reason_code,
            o.label_currency, o.label_amount, o.label_currency_exponent,
            o.transaction_currency, o.transaction_amount,
            o.currency_exponent, o.transaction_rate, o.dcc_enabled, o.edc_enabled,
            o.channel_code, o.channel_order_no, o.channel_transaction_id,
            o.channel_response_code, o.channel_response_message, o.auth_code,
            o.acquirer_reference_no, o.settlement_currency, o.settlement_amount,
            o.settlement_rate, o.settlement_date, o.settlement_batch_no,
            o.settlement_status, o.reconciliation_status, o.accounting_status,
            o.channel_match_status, o.transaction_date_time, o.operation_time, o.request_source,
            o.ingress_client_ip
            """;
    /**
     * 付款人、账单和收货信息均按交易时间路由到季度分片。
     */
    private static final String TRANSACTION_PAYER_INFO_TABLE = "transaction_payer_info";
    /**
     * 交易账单联系人快照逻辑表名。
     */
    private static final String TRANSACTION_BILLING_INFO_TABLE = "transaction_billing_info";
    /**
     * 交易收货联系人快照逻辑表名。
     */
    private static final String TRANSACTION_SHIPPING_INFO_TABLE = "transaction_shipping_info";
    /**
     * 商户直连接口接入类型。
     */
    private static final String ACCESS_TYPE_DIRECT_API = "DIRECT_API";
    /**
     * 托管收银台接入类型。
     */
    private static final String ACCESS_TYPE_HOSTED_CHECKOUT = "HOSTED_CHECKOUT";
    /**
     * 渠道 HTTP 交互日志逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE = "transaction_channel_interaction_log";
    /**
     * 渠道回调业务处理记录逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_CALLBACK_TABLE = "transaction_channel_callback";
    /**
     * 交易状态变更历史逻辑表名。
     */
    private static final String TRANSACTION_STATUS_HISTORY_TABLE = "transaction_status_history";
    /**
     * 交易流程事件逻辑表名。
     */
    private static final String TRANSACTION_FLOW_EVENT_TABLE = "transaction_flow_event";
    /**
     * 交易生命周期金额变更日志逻辑表名。
     */
    private static final String TRANSACTION_AMOUNT_CHANGE_LOG_TABLE = "transaction_amount_change_log";
    /**
     * 渠道请求业务记录逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_REQUEST_TABLE = "transaction_channel_request";
    /**
     * 渠道回调原文日志逻辑表名。
     */
    private static final String TRANSACTION_CHANNEL_CALLBACK_LOG_TABLE = "transaction_channel_callback_log";
    /**
     * 商户通知任务逻辑表名。
     */
    private static final String TRANSACTION_MERCHANT_NOTIFICATION_TABLE = "transaction_merchant_notification";

    /**
     * 管理端状态历史详情显式投影，固定状态机审计字段的接口边界。
     */
    private static final String TRANSACTION_STATUS_HISTORY_DETAIL_PROJECTION = """
            id, status_history_id, transaction_id, operation_id, status_object,
            from_status, to_status, trigger_type, trigger_id, transition_result,
            fail_reason, version_before, version_after, status_time,
            transaction_date_time, transaction_utc_time, transaction_time_zone, create_time
            """;

    /**
     * 管理端流程事件详情显式投影，避免内部表字段自动进入 API 响应。
     */
    private static final String TRANSACTION_FLOW_EVENT_DETAIL_PROJECTION = """
            id, flow_event_id, transaction_id, operation_id, event_type, event_stage,
            event_status, event_name, event_content, previous_status, current_status,
            operator_type, operator_id, reference_type, reference_id, error_code, error_message,
            event_time, transaction_date_time, transaction_utc_time, transaction_time_zone, create_time
            """;

    /**
     * 管理端金额变动详情显式投影，保留持久化的金额生命周期快照。
     */
    private static final String TRANSACTION_AMOUNT_CHANGE_DETAIL_PROJECTION = """
            id, amount_change_id, transaction_id, operation_id,
            source_transaction_id, source_operation_id, change_type, amount_currency, change_amount,
            label_amount_currency, label_change_amount,
            label_authorized_before, label_authorized_after,
            label_captured_before, label_captured_after,
            label_refunded_before, label_refunded_after,
            label_available_capture_before, label_available_capture_after,
            label_available_refund_before, label_available_refund_after,
            authorized_before, authorized_after, captured_before, captured_after,
            refunded_before, refunded_after, available_capture_before, available_capture_after,
            available_refund_before, available_refund_after, change_reason, change_time,
            transaction_date_time, transaction_utc_time, transaction_time_zone, create_time
            """;

    /**
     * 管理端渠道请求详情显式投影，只返回核心请求字段和渠道响应摘要。
     */
    private static final String TRANSACTION_CHANNEL_REQUEST_DETAIL_PROJECTION = """
            id, request_id, transaction_id, operation_id, channel_id, channel_code,
            channel_mid_config_id, transaction_type, request_scene, channel_match_flag,
            request_status, http_method, request_url_masked, request_currency, request_amount,
            channel_order_no, channel_transaction_id, gateway_result, gateway_code,
            acquirer_code, acquirer_message, channel_status, platform_success,
            platform_result_code, platform_fail_reason, request_start_time, response_time,
            duration_millis, transaction_date_time, transaction_utc_time, transaction_time_zone,
            version, deleted, create_time, update_time
            """;

    /**
     * 管理端渠道交互详情显式投影，仅包含日志表已经脱敏的字段。
     */
    private static final String TRANSACTION_CHANNEL_INTERACTION_DETAIL_PROJECTION = """
            id, interaction_log_id, request_id, transaction_id, operation_id, channel_code,
            interaction_type, http_method, request_url_masked, http_status,
            request_header_json_masked, request_body_json_masked,
            response_header_json_masked, response_body_json_masked,
            exception_type, exception_message, duration_millis, trace_id, interaction_time,
            transaction_date_time, transaction_utc_time, transaction_time_zone, create_time,
            NULL AS transaction_type, NULL AS request_status, NULL AS gateway_result,
            NULL AS gateway_code, NULL AS acquirer_code, NULL AS acquirer_message,
            NULL AS channel_trade_status, NULL AS channel_order_no,
            NULL AS channel_transaction_id, NULL AS platform_result_code,
            NULL AS platform_fail_reason, NULL AS channel_response_code,
            NULL AS channel_response_message
            """;

    /**
     * 渠道交互分页摘要，不在列表接口返回请求头、请求体和响应正文。
     */
    private static final String TRANSACTION_CHANNEL_INTERACTION_SUMMARY_PROJECTION = """
            id, interaction_log_id, request_id, transaction_id, operation_id, channel_code,
            interaction_type, http_method, request_url_masked, http_status,
            NULL AS request_header_json_masked, NULL AS request_body_json_masked,
            NULL AS response_header_json_masked, NULL AS response_body_json_masked,
            exception_type, LEFT(exception_message, 512) AS exception_message,
            duration_millis, trace_id, interaction_time,
            transaction_date_time, transaction_utc_time, transaction_time_zone, create_time,
            NULL AS transaction_type, NULL AS request_status, NULL AS gateway_result,
            NULL AS gateway_code, NULL AS acquirer_code, NULL AS acquirer_message,
            NULL AS channel_trade_status, NULL AS channel_order_no,
            NULL AS channel_transaction_id, NULL AS platform_result_code,
            NULL AS platform_fail_reason, NULL AS channel_response_code,
            NULL AS channel_response_message
            """;

    /**
     * 管理端渠道回调原文日志显式投影，只返回脱敏报文和校验结果。
     */
    private static final String TRANSACTION_CHANNEL_CALLBACK_LOG_DETAIL_PROJECTION = """
            id, callback_log_id, transaction_id, operation_id, channel_code, callback_type,
            channel_order_no, channel_transaction_id, request_uri, http_method, source_ip,
            request_header_json_masked, request_body_json_masked, signature_valid, ip_allowed,
            platform_response_code, platform_response_body, callback_received_time,
            transaction_date_time, transaction_utc_time, transaction_time_zone, create_time
            """;

    /**
     * 渠道回调原文分页摘要，完整脱敏报文仅允许通过单条详情接口读取。
     */
    private static final String TRANSACTION_CHANNEL_CALLBACK_LOG_SUMMARY_PROJECTION = """
            id, callback_log_id, transaction_id, operation_id, channel_code, callback_type,
            channel_order_no, channel_transaction_id, request_uri, http_method, source_ip,
            NULL AS request_header_json_masked, NULL AS request_body_json_masked,
            signature_valid, ip_allowed, platform_response_code,
            NULL AS platform_response_body, callback_received_time,
            transaction_date_time, transaction_utc_time, transaction_time_zone, create_time
            """;

    /**
     * 管理端商户 OpenAPI 日志显式投影，只返回安全摘要、掩码和脱敏明文。
     */
    private static final String TRANSACTION_MERCHANT_API_LOG_DETAIL_PROJECTION = """
            id, api_log_id, request_id, transaction_id, operation_id, merchant_id,
            merchant_order_no, merchant_order_id, api_operation, request_path, request_time,
            request_result, request_cipher_digest, request_cipher_masked, request_plain_json_masked,
            response_time, response_result, merchant_response_code, merchant_response_message,
            response_plain_json_masked, response_cipher_digest, response_cipher_masked,
            duration_millis, trace_id, transaction_date_time, transaction_utc_time,
            transaction_time_zone, create_time
            """;

    /**
     * Merchant API 分页摘要，保留摘要、结果和链路字段，不携带脱敏正文。
     */
    private static final String TRANSACTION_MERCHANT_API_LOG_SUMMARY_PROJECTION = """
            id, api_log_id, request_id, transaction_id, operation_id, merchant_id,
            merchant_order_no, merchant_order_id, api_operation, request_path, request_time,
            request_result, request_cipher_digest, NULL AS request_cipher_masked,
            NULL AS request_plain_json_masked, response_time, response_result,
            merchant_response_code, merchant_response_message,
            NULL AS response_plain_json_masked, response_cipher_digest,
            NULL AS response_cipher_masked, duration_millis, trace_id,
            transaction_date_time, transaction_utc_time, transaction_time_zone, create_time
            """;

    /**
     * 管理端渠道交互日志显式投影，只返回已脱敏的 HTTP 报文和状态诊断字段。
     */
    private static final String TRANSACTION_CHANNEL_LOG_ADMIN_PROJECTION = """
            l.id, l.interaction_log_id, l.request_id, l.transaction_id, l.operation_id,
            l.channel_code, l.interaction_type, l.http_method, l.request_url_masked, l.http_status,
            l.request_header_json_masked, l.request_body_json_masked,
            l.response_header_json_masked, l.response_body_json_masked,
            l.exception_type, l.exception_message, l.duration_millis, l.trace_id,
            l.interaction_time, l.transaction_date_time, l.transaction_utc_time,
            l.transaction_time_zone, l.create_time,
            COALESCE(r.transaction_type, o.transaction_type) AS transaction_type,
            r.request_status AS request_status,
            r.gateway_result AS gateway_result,
            r.gateway_code AS gateway_code,
            r.acquirer_code AS acquirer_code,
            r.acquirer_message AS acquirer_message,
            r.channel_status AS channel_trade_status,
            COALESCE(r.channel_order_no, o.channel_order_no) AS channel_order_no,
            COALESCE(r.channel_transaction_id, o.channel_transaction_id) AS channel_transaction_id,
            COALESCE(r.platform_result_code, o.transaction_status) AS platform_result_code,
            r.platform_fail_reason AS platform_fail_reason,
            COALESCE(r.acquirer_code, r.gateway_code, o.channel_response_code) AS channel_response_code,
            COALESCE(r.acquirer_message, o.channel_response_message, r.platform_fail_reason)
                AS channel_response_message
            """;

    /**
     * 管理端渠道回调记录显式投影，固定回调状态和状态推进字段的接口契约。
     */
    private static final String TRANSACTION_CHANNEL_CALLBACK_ADMIN_PROJECTION = """
            id, callback_id, callback_log_id, transaction_id, operation_id,
            channel_code, channel_order_no, channel_transaction_id,
            callback_type, channel_event_type, callback_status, idempotency_key,
            signature_valid, ip_allowed, parsed_transaction_status,
            previous_transaction_status, target_transaction_status,
            process_result, fail_reason, callback_received_time, processed_time,
            transaction_date_time, transaction_utc_time, transaction_time_zone,
            version, deleted, create_time, update_time
            """;

    /**
     * 管理端商户通知安全投影，排除完整回调地址、明文通知载荷和历史配置快照。
     */
    private static final String TRANSACTION_MERCHANT_NOTIFICATION_ADMIN_PROJECTION = """
            id, notify_id, transaction_id, operation_id, merchant_id, merchant_order_no,
            notify_type, event_type, notify_status, notify_config_version,
            target_url_hash, target_url_masked, payload_json_masked, sign_type,
            last_attempt_no, max_retry_count, next_retry_time, success_time, fail_reason,
            transaction_date_time, transaction_utc_time, transaction_time_zone,
            version, deleted, create_time, update_time
            """;

    /**
     * 商户通知任务分页摘要，不在页签列表返回通知载荷正文。
     */
    private static final String TRANSACTION_MERCHANT_NOTIFICATION_SUMMARY_PROJECTION = """
            id, notify_id, transaction_id, operation_id, merchant_id, merchant_order_no,
            notify_type, event_type, notify_status, notify_config_version,
            target_url_hash, target_url_masked, NULL AS payload_json_masked, sign_type,
            last_attempt_no, max_retry_count, next_retry_time, success_time, fail_reason,
            transaction_date_time, transaction_utc_time, transaction_time_zone,
            version, deleted, create_time, update_time
            """;

    /**
     * 管理端商户通知投递日志显式投影，只返回脱敏请求、响应和投递结果。
     */
    private static final String TRANSACTION_MERCHANT_NOTIFICATION_LOG_ADMIN_PROJECTION = """
            id, notify_log_id, notify_id, callback_event_id, delivery_mode,
            transaction_id, operation_id, merchant_id, attempt_no, target_url_hash,
            http_status, request_header_json_masked, request_body_json_masked,
            response_body_json_masked, success, error_message, notify_time,
            duration_millis, transaction_date_time, transaction_utc_time,
            transaction_time_zone, create_time
            """;

    /**
     * 商户通知投递分页摘要，完整脱敏请求和响应正文按单条记录加载。
     */
    private static final String TRANSACTION_MERCHANT_NOTIFICATION_LOG_SUMMARY_PROJECTION = """
            id, notify_log_id, notify_id, callback_event_id, delivery_mode,
            transaction_id, operation_id, merchant_id, attempt_no, target_url_hash,
            http_status, NULL AS request_header_json_masked, NULL AS request_body_json_masked,
            NULL AS response_body_json_masked, success, LEFT(error_message, 512) AS error_message,
            notify_time, duration_millis, transaction_date_time, transaction_utc_time,
            transaction_time_zone, create_time
            """;
    /**
     * 商户通知单次投递日志逻辑表名。
     */
    private static final String TRANSACTION_MERCHANT_NOTIFICATION_LOG_TABLE = "transaction_merchant_notification_log";
    /**
     * 商户 OpenAPI 交互日志逻辑表名。
     */
    private static final String TRANSACTION_MERCHANT_API_INTERACTION_LOG_TABLE = "transaction_merchant_api_interaction_log";
    /**
     * 管理端未指定查询时区时使用的默认 IANA 时区。
     */
    private static final String DEFAULT_QUERY_TIME_ZONE = "Asia/Shanghai";

    /**
     * 包含 {@code deleted} 字段、查询时必须过滤软删除记录的交易逻辑表。
     */
    private static final Set<String> SOFT_DELETE_LOGICAL_TABLES = Set.of(
            TRANSACTION_ORDER_TABLE,
            TRANSACTION_OPERATION_TABLE,
            TRANSACTION_CHANNEL_REQUEST_TABLE,
            TRANSACTION_CHANNEL_CALLBACK_TABLE,
            TRANSACTION_MERCHANT_NOTIFICATION_TABLE
    );

    /**
     * 交易查询专用命名参数 JDBC 模板。
     */
    private final NamedParameterJdbcTemplate jdbcTemplate;
    /**
     * 在 transaction 逻辑数据源上执行普通读和强一致读。
     */
    private final TransactionLogicalReadExecutor transactionLogicalReadExecutor;
    /**
     * 单次同步查询允许返回的最大记录数。
     */
    private final int maxResultRows;
    /**
     * 当前版本已登记物理节点中的最早季度，用于受控批量定位生命周期主单。
     */
    private final LocalDateTime registeredNodeBegin;

    /**
     * 风控审计时间轴查询服务。
     */
    private final AdminRiskTimelineQueryService riskTimelineQueryService;

    /**
     * 创建测试或本地调用使用的管理端交易查询服务。
     *
     * @param jdbcTemplate 命名参数 JDBC 模板
     * @param riskTimelineQueryService 风控时间轴查询服务
     */
    public JdbcAdminTransactionQueryService(NamedParameterJdbcTemplate jdbcTemplate,
                                            AdminRiskTimelineQueryService riskTimelineQueryService) {
        this(jdbcTemplate, riskTimelineQueryService, new TransactionLogicalReadExecutor(),
                new TransactionShardingProperties());
    }

    /**
     * 创建生产环境管理端交易查询服务，并为每条 JDBC Statement 应用同步查询超时。
     *
     * @param dataSource dynamic-datasource 外层路由数据源
     * @param riskTimelineQueryService 风控时间轴查询服务
     * @param transactionLogicalReadExecutor 交易逻辑数据源只读执行器
     * @param shardingProperties 查询资源预算配置
     * @param queryJdbcTemplateFactory 查询专用 JDBC 模板工厂
     */
    @Autowired
    public JdbcAdminTransactionQueryService(DataSource dataSource,
                                            AdminRiskTimelineQueryService riskTimelineQueryService,
                                            TransactionLogicalReadExecutor transactionLogicalReadExecutor,
                                            TransactionShardingProperties shardingProperties,
                                            TransactionQueryJdbcTemplateFactory queryJdbcTemplateFactory) {
        this(queryJdbcTemplateFactory.create(dataSource, shardingProperties),
                riskTimelineQueryService, transactionLogicalReadExecutor, shardingProperties);
    }

    /**
     * 创建同时执行逻辑路由和结果行数预算的管理端交易查询服务。
     *
     * @param jdbcTemplate 命名参数 JDBC 模板
     * @param riskTimelineQueryService 风控时间轴查询服务
     * @param transactionLogicalReadExecutor 交易逻辑数据源只读执行器
     * @param shardingProperties 查询资源预算配置
     */
    public JdbcAdminTransactionQueryService(NamedParameterJdbcTemplate jdbcTemplate,
                                            AdminRiskTimelineQueryService riskTimelineQueryService,
                                            TransactionLogicalReadExecutor transactionLogicalReadExecutor,
                                            TransactionShardingProperties shardingProperties) {
        this.jdbcTemplate = jdbcTemplate;
        this.riskTimelineQueryService = riskTimelineQueryService;
        this.transactionLogicalReadExecutor = transactionLogicalReadExecutor;
        this.maxResultRows = shardingProperties.getQueryBudget().getMaxResultRows();
        this.registeredNodeBegin = resolveRegisteredNodeBegin(shardingProperties.getPhysicalNodes());
    }

    /**
     * 从开放接口准入记录回读未进入正常交易流水的受理结果。
     */
    @Override
    public OpenApiAdmissionAttemptResponse findOpenApiAdmissionAttempt(OpenApiAdmissionAttemptQuery query,
                                                                       AdminMerchantDataScope scope) {
        String merchantId = query.merchantId().trim();
        if (scope == null || scope.empty() || !scopeAllowsMerchantFilter(merchantId, scope)) {
            throw new ApiException(ApiResultEnum.NOT_FOUND);
        }
        return executeRead(true, () -> {
            MapSqlParameterSource params = new MapSqlParameterSource("merchantId", merchantId)
                    .addValue("merchantOrderId", query.merchantOrderId())
                    .addValue("transactionType", query.transactionType());
            var references = jdbcTemplate.query("""
                    SELECT transaction_date_time, result_snapshot
                    FROM transaction_idempotency
                    WHERE merchant_id = :merchantId AND merchant_order_id = :merchantOrderId
                      AND transaction_type = :transactionType AND idempotency_scope = 'TRANSACTION_OPERATION'
                      AND transaction_id IS NULL AND operation_id IS NULL
                      AND transaction_status = 'FAILED' AND deleted = 0
                    LIMIT 2
                    """, params, (rs, row) -> new AdmissionAttemptReference(
                    rs.getObject("transaction_date_time", LocalDateTime.class), rs.getString("result_snapshot")));
            if (references.size() != 1) {
                throw new ApiException(ApiResultEnum.NOT_FOUND);
            }
            AdmissionAttemptReference reference = references.get(0);
            JSONObject context = JsonUtils.parseObject(reference.contextJson(), JSONObject.class);
            if (context == null || context.getIntValue("schemaVersion") != 1
                    || !"OPENAPI".equals(context.getString("entry"))
                    || !"ADMISSION".equals(context.getString("admissionStage"))
                    || !"REJECTED".equals(context.getString("outcome"))) {
                throw new ApiException(ApiResultEnum.NOT_FOUND);
            }
            params.addValue("attemptId", context.getString("attemptKey"))
                    .addValue("transactionDateTime", reference.transactionDateTime());
            return jdbcTemplate.query("""
                    SELECT api_log_id, merchant_id, merchant_order_no, merchant_order_id, api_operation,
                           request_time, merchant_response_code
                    FROM transaction_merchant_api_interaction_log
                    WHERE api_log_id = :attemptId AND merchant_id = :merchantId
                      AND merchant_order_id = :merchantOrderId AND api_operation = :transactionType
                      AND transaction_date_time = :transactionDateTime
                      AND transaction_id IS NULL AND operation_id IS NULL
                      AND admission_context_json IS NOT NULL AND merchant_response_code = 'F409001'
                    """, params, (rs, row) -> new OpenApiAdmissionAttemptResponse(rs.getString("api_log_id"),
                            rs.getString("merchant_id"), rs.getString("merchant_order_no"),
                            rs.getString("merchant_order_id"), rs.getString("api_operation"),
                            context.getString("itemKey"), context.getString("admissionStage"),
                            context.getString("outcome"), context.getString("reasonCode"),
                            context.getString("authorizationRevision"), rs.getString("merchant_response_code"),
                            rs.getObject("request_time", LocalDateTime.class), null))
                    .stream().findFirst().orElseThrow(() -> new ApiException(ApiResultEnum.NOT_FOUND));
        });
    }

    private record AdmissionAttemptReference(LocalDateTime transactionDateTime, String contextJson) {
    }

    /**
     * 在 transaction 逻辑数据源按时间范围分页查询交易主单。
     *
     * @param query 商户、交易号、状态、金额、时间范围和分页条件
     * @return ShardingSphere 归并后的交易主单分页结果
     */
    @Override
    public PageResult<TransactionOrderResponse> pageOrders(TransactionPageQuery query) {
        TransactionPageQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            return emptyPage(safeQuery);
        }
        return executeRead(false, () -> pageOrdersNormalized(safeQuery));
    }

    /**
     * 按任务创建时冻结的商户范围分页查询交易主单，有限范围绝不回退全量。
     */
    @Override
    public PageResult<TransactionOrderResponse> pageOrdersForExport(
            TransactionPageQuery query, AdminMerchantDataScope dataScope) {
        TransactionPageQuery safeQuery = normalize(query);
        AdminMerchantDataScope scope = requireExportScope(dataScope);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())
                || scope.empty() || !scopeAllowsMerchantFilter(safeQuery.getMerchantId(), scope)) {
            return emptyPage(safeQuery);
        }
        return executeRead(false, () -> pageOrdersNormalized(safeQuery, scope));
    }

    /**
     * 查询生命周期主单分页结果及相同条件下的全量统计。
     *
     * @param query 交易筛选和分页条件
     * @return 主单分页和全量统计
     */
    @Override
    public TransactionOrderSearchResponse searchOrders(TransactionPageQuery query) {
        TransactionPageQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            TransactionOrderSearchResponse response = new TransactionOrderSearchResponse();
            response.setPage(emptyPage(safeQuery));
            response.setSummary(new TransactionOrderSummaryResponse());
            return response;
        }
        return executeRead(false, () -> searchOrdersNormalized(safeQuery));
    }

    @Override
    public TransactionOrderSummaryResponse summarizeOrders(TransactionPageQuery query) {
        TransactionPageQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            return new TransactionOrderSummaryResponse();
        }
        return executeRead(false, () -> orderSummary(safeQuery));
    }

    /**
     * 分页查询并规范化交易订单摘要。
     */
    private TransactionOrderSearchResponse searchOrdersNormalized(TransactionPageQuery safeQuery) {
        TransactionOrderSummaryResponse summary = orderSummary(safeQuery);
        long offset = offset(safeQuery);
        long limit = safeQuery.safePageSize();
        List<TransactionOrderResponse> rows = offset < summary.getTotalCount()
                ? selectOrders(TRANSACTION_ORDER_TABLE, safeQuery, offset, limit)
                : List.of();
        enrichOrderThreeDs(rows);
        TransactionOrderSearchResponse response = new TransactionOrderSearchResponse();
        response.setPage(PageResult.of(
                summary.getTotalCount(), safeQuery.safePageNo(), safeQuery.safePageSize(), rows));
        response.setSummary(summary);
        return response;
    }

    /**
     * 在已归一化时间范围内执行逻辑表分页。
     *
     * @param safeQuery 已校验页码、页大小和 transaction_date_time 范围的查询
     * @return 全季度总数和当前页记录
     */
    private PageResult<TransactionOrderResponse> pageOrdersNormalized(TransactionPageQuery safeQuery) {
        long offset = offset(safeQuery);
        long limit = safeQuery.safePageSize();
        long total = count(TRANSACTION_ORDER_TABLE, orderWhereSql(safeQuery), orderParams(safeQuery));
        List<TransactionOrderResponse> rows = offset < total
                ? selectOrders(TRANSACTION_ORDER_TABLE, safeQuery, offset, limit)
                : List.of();
        enrichOrderThreeDs(rows);
        return PageResult.of(total, safeQuery.safePageNo(), safeQuery.safePageSize(), rows);
    }

    /**
     * 在冻结商户范围内执行交易主单计数和分页查询。
     */
    private PageResult<TransactionOrderResponse> pageOrdersNormalized(
            TransactionPageQuery safeQuery, AdminMerchantDataScope scope) {
        long offset = offset(safeQuery);
        long limit = safeQuery.safePageSize();
        long total = count(TRANSACTION_ORDER_TABLE,
                orderWhereSql(safeQuery, scope), orderParams(safeQuery, scope));
        List<TransactionOrderResponse> rows = offset < total
                ? selectOrders(TRANSACTION_ORDER_TABLE, safeQuery, offset, limit, scope)
                : List.of();
        enrichOrderThreeDs(rows);
        return PageResult.of(total, safeQuery.safePageNo(), safeQuery.safePageSize(), rows);
    }

    /**
     * 在只读数据源分页查询交易操作单。
     *
     * @param query 交易筛选和分页条件
     * @return ShardingSphere 归并后的操作单分页结果
     */
    @Override
    public PageResult<TransactionOperationResponse> pageOperations(TransactionPageQuery query) {
        TransactionPageQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            return emptyPage(safeQuery);
        }
        return executeRead(false, () -> pageOperationsNormalized(safeQuery));
    }

    /**
     * 按任务创建时冻结的商户范围分页查询交易操作流水，有限范围绝不回退全量。
     */
    @Override
    public PageResult<TransactionOperationResponse> pageOperationsForExport(
            TransactionPageQuery query, AdminMerchantDataScope dataScope) {
        TransactionPageQuery safeQuery = normalize(query);
        AdminMerchantDataScope scope = requireExportScope(dataScope);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())
                || scope.empty() || !scopeAllowsMerchantFilter(safeQuery.getMerchantId(), scope)) {
            return emptyPage(safeQuery);
        }
        return executeRead(false, () -> pageOperationsNormalized(safeQuery, scope));
    }

    /**
     * 查询交易操作单分页结果及相同条件下的汇总指标。
     *
     * @param query 交易筛选和分页条件
     * @return 操作单分页数据与汇总信息
     */
    @Override
    public TransactionOperationSearchResponse searchOperations(TransactionPageQuery query) {
        TransactionPageQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            TransactionOperationSearchResponse response = new TransactionOperationSearchResponse();
            response.setPage(emptyPage(safeQuery));
            response.setSummary(new TransactionOperationSummaryResponse());
            return response;
        }
        return executeRead(false, () -> {
            TransactionOperationSearchResponse response = new TransactionOperationSearchResponse();
            response.setPage(pageOperationsNormalized(safeQuery));
            response.setSummary(operationSummary(safeQuery));
            return response;
        });
    }

    @Override
    public TransactionOperationSummaryResponse summarizeOperations(TransactionPageQuery query) {
        TransactionPageQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            return new TransactionOperationSummaryResponse();
        }
        return executeRead(false, () -> operationSummary(safeQuery));
    }

    /**
     * 使用列表返回的真实交易时间聚合交易主单、操作单和全链路时间轴。
     *
     * <p>详情包含状态、金额、风控、渠道交互、回调和商户通知等记录；
     * 主记录不存在时统一返回订单不存在。</p>
     *
     * @param transactionId 平台交易号，仅作为交易业务标识
     * @param transactionDateTime 列表查询返回的真实交易分片时间
     * @return 管理端交易聚合详情
     */
    @Override
    public TransactionDetailResponse detail(String transactionId,
                                            LocalDateTime transactionDateTime,
                                            LocalDateTime rootTransactionDateTime) {
        if (!StringUtils.hasText(transactionId)
                || transactionDateTime == null
                || rootTransactionDateTime == null) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
        return executeRead(true,
                () -> detailNormalized(transactionId, transactionDateTime, rootTransactionDateTime,
                        true, AdminMerchantDataScope.all()));
    }

    @Override
    public TransactionDetailResponse detailForAction(String transactionId,
                                                     LocalDateTime transactionDateTime,
                                                     LocalDateTime rootTransactionDateTime,
                                                     AdminMerchantDataScope scope) {
        validateDetailLocator(transactionId, transactionDateTime, rootTransactionDateTime);
        if (scope == null || scope.empty()) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        return executeRead(true,
                () -> detailNormalized(transactionId, transactionDateTime, rootTransactionDateTime, true, scope));
    }

    /**
     * 查询页面首屏核心详情，避免打开抽屉时同步读取所有高量日志。
     */
    @Override
    public TransactionDetailResponse detailSummary(String transactionId,
                                                   LocalDateTime transactionDateTime,
                                                   LocalDateTime rootTransactionDateTime) {
        validateDetailLocator(transactionId, transactionDateTime, rootTransactionDateTime);
        return executeRead(true,
                () -> detailNormalized(transactionId, transactionDateTime, rootTransactionDateTime,
                        false, AdminMerchantDataScope.all()));
    }

    /**
     * 在强一致读作用域内按交易分片时间装配详情，避免回调后立即查询读到副本旧状态。
     *
     * @param transactionId 平台交易号
     * @param transactionDateTime 列表返回的真实交易分片时间
     * @return 主单、动作单和时间线聚合详情
     */
    private TransactionDetailResponse detailNormalized(String transactionId,
                                                       LocalDateTime transactionDateTime,
                                                       LocalDateTime rootTransactionDateTime,
                                                       boolean includeHighVolumeRecords,
                                                       AdminMerchantDataScope scope) {
        TransactionOperationResponse sourceOperation = selectOperationByTransactionId(
                TRANSACTION_OPERATION_TABLE, transactionId, transactionDateTime, scope);
        if (sourceOperation == null
                || (!scope.allMerchants() && (!StringUtils.hasText(sourceOperation.getMerchantId())
                    || !scope.merchantIds().contains(sourceOperation.getMerchantId())))) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        TransactionOrderResponse order = selectOrderByOperationId(
                TRANSACTION_ORDER_TABLE, sourceOperation.getOperationId(), rootTransactionDateTime);
        if (order == null) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        LocalDateTime beginTime = order.getTransactionDateTime() == null ? sourceOperation.getTransactionDateTime() : order.getTransactionDateTime();
        LocalDateTime endTime = LocalDateTime.now();
        List<TransactionOperationResponse> operations = selectOperationsByOperationId(sourceOperation.getOperationId(), beginTime, endTime);
        if (operations.stream().noneMatch(item -> Objects.equals(item.getTransactionId(), sourceOperation.getTransactionId()))) {
            operations = new ArrayList<>(operations);
            operations.add(sourceOperation);
        }
        enrichOperationLifecycles(operations);
        enrichOrderThreeDs(List.of(order));
        TransactionDetailResponse detail = new TransactionDetailResponse();
        detail.setOrder(order);
        detail.setOperations(operations);
        detail.setBillingCardHolderInfo(selectBillingCardHolderInfo(
                sourceOperation.getTransactionId(), sourceOperation.getTransactionDateTime()));
        detail.setPayerInfo(selectPayerInfo(
                sourceOperation.getTransactionId(), sourceOperation.getTransactionDateTime()));
        detail.setShippingInfo(selectShippingInfo(
                sourceOperation.getTransactionId(), sourceOperation.getTransactionDateTime()));
        List<TransactionStatusHistoryResponse> statusHistory = selectDetailRowsByOperationId(
                TRANSACTION_STATUS_HISTORY_TABLE, TRANSACTION_STATUS_HISTORY_DETAIL_PROJECTION,
                beginTime, endTime, order.getOperationId(), statusHistoryMapper());
        detail.setAmountChanges(withInitialAmountChange(order, operations, statusHistory,
                selectDetailRowsByOperationId(
                        TRANSACTION_AMOUNT_CHANGE_LOG_TABLE, TRANSACTION_AMOUNT_CHANGE_DETAIL_PROJECTION,
                        beginTime, endTime, order.getOperationId(), amountChangeMapper())));
        if (!includeHighVolumeRecords) {
            return detail;
        }
        detail.setStatusHistory(statusHistory);
        detail.setFlowEvents(selectDetailRowsByOperationId(
                TRANSACTION_FLOW_EVENT_TABLE, TRANSACTION_FLOW_EVENT_DETAIL_PROJECTION,
                beginTime, endTime, order.getOperationId(), flowEventMapper()));
        detail.setRiskEvents(riskTimelineQueryService.findRiskEvents(sourceOperation.getTransactionId()));
        detail.setChannelRequests(selectDetailRowsByOperationId(
                TRANSACTION_CHANNEL_REQUEST_TABLE, TRANSACTION_CHANNEL_REQUEST_DETAIL_PROJECTION,
                beginTime, endTime, order.getOperationId(), channelRequestMapper()));
        detail.setChannelInteractionLogs(selectDetailRowsByOperationId(
                TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE, TRANSACTION_CHANNEL_INTERACTION_DETAIL_PROJECTION,
                beginTime, endTime, order.getOperationId(), channelInteractionLogMapper()));
        detail.setChannelCallbacks(selectDetailRowsByOperationId(
                TRANSACTION_CHANNEL_CALLBACK_TABLE, TRANSACTION_CHANNEL_CALLBACK_ADMIN_PROJECTION,
                beginTime, endTime, order.getOperationId(), channelCallbackMapper()));
        detail.setChannelCallbackLogs(selectDetailRowsByOperationId(
                TRANSACTION_CHANNEL_CALLBACK_LOG_TABLE, TRANSACTION_CHANNEL_CALLBACK_LOG_DETAIL_PROJECTION,
                beginTime, endTime, order.getOperationId(), channelCallbackLogMapper()));
        detail.setMerchantNotifications(selectDetailRowsByOperationId(
                TRANSACTION_MERCHANT_NOTIFICATION_TABLE, TRANSACTION_MERCHANT_NOTIFICATION_ADMIN_PROJECTION,
                beginTime, endTime, order.getOperationId(), merchantNotificationMapper()));
        detail.setMerchantNotificationLogs(selectDetailRowsByOperationId(
                TRANSACTION_MERCHANT_NOTIFICATION_LOG_TABLE, TRANSACTION_MERCHANT_NOTIFICATION_LOG_ADMIN_PROJECTION,
                beginTime, endTime, order.getOperationId(), merchantNotificationDeliveryLogMapper()));
        detail.setMerchantApiInteractionLogs(selectDetailRowsByOperationId(
                TRANSACTION_MERCHANT_API_INTERACTION_LOG_TABLE, TRANSACTION_MERCHANT_API_LOG_DETAIL_PROJECTION,
                beginTime, endTime, order.getOperationId(), merchantApiInteractionLogMapper()));
        return detail;
    }

    /**
     * 校验交易详情定位参数，所有详情页签必须使用列表返回的双分片时间。
     */
    private void validateDetailLocator(String transactionId,
                                       LocalDateTime transactionDateTime,
                                       LocalDateTime rootTransactionDateTime) {
        if (!StringUtils.hasText(transactionId)
                || transactionDateTime == null
                || rootTransactionDateTime == null) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
    }

    /**
     * 按详情板块分页读取脱敏摘要。跨类型分页先在每个受控逻辑表中读取当前查询窗口所需的前 N 条，
     * 再按统一事件时间归并，避免主详情一次性返回全部日志。
     */
    @Override
    public PageResult<TransactionDetailRecordResponse> pageDetailRecords(
            String transactionId,
            LocalDateTime transactionDateTime,
            LocalDateTime rootTransactionDateTime,
            String section,
            long pageNo,
            long pageSize) {
        validateDetailPage(transactionId, transactionDateTime, rootTransactionDateTime, section, pageNo, pageSize);
        return executeRead(true, () -> pageDetailRecordsNormalized(
                transactionId, transactionDateTime, rootTransactionDateTime,
                section.trim().toUpperCase(Locale.ROOT), pageNo, pageSize));
    }

    /**
     * 读取单条日志的完整脱敏正文。表名、业务号列、投影和映射器均由稳定记录类型白名单决定。
     */
    @Override
    public TransactionDetailRecordResponse detailRecordPayload(
            String transactionId,
            LocalDateTime transactionDateTime,
            LocalDateTime rootTransactionDateTime,
            String recordType,
            String recordId) {
        validateDetailLocator(transactionId, transactionDateTime, rootTransactionDateTime);
        if (!StringUtils.hasText(recordType) || !StringUtils.hasText(recordId)) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
        String normalizedRecordType = recordType.trim().toUpperCase(Locale.ROOT);
        if (!DETAIL_PAYLOAD_RECORD_TYPES.contains(normalizedRecordType)) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
        return executeRead(true, () -> detailRecordPayloadNormalized(
                transactionId, transactionDateTime, rootTransactionDateTime,
                normalizedRecordType, recordId.trim()));
    }

    private PageResult<TransactionDetailRecordResponse> pageDetailRecordsNormalized(
            String transactionId,
            LocalDateTime transactionDateTime,
            LocalDateTime rootTransactionDateTime,
            String section,
            long pageNo,
            long pageSize) {
        DetailContext context = resolveDetailContext(transactionId, transactionDateTime, rootTransactionDateTime);
        long offset = (pageNo - 1L) * pageSize;
        long scanLimit = offset + pageSize;
        List<TransactionDetailRecordResponse> candidates = new ArrayList<>();
        long total = switch (section) {
            case DETAIL_SECTION_TIMELINE -> appendTimelineRecords(candidates, context, scanLimit);
            case DETAIL_SECTION_CHANNEL -> appendChannelRecords(candidates, context, scanLimit);
            case DETAIL_SECTION_CALLBACK -> appendCallbackRecords(candidates, context, scanLimit);
            case DETAIL_SECTION_NOTIFICATION -> appendNotificationRecords(candidates, context, scanLimit);
            case DETAIL_SECTION_MERCHANT_API -> appendMerchantApiRecords(candidates, context, scanLimit);
            default -> throw new ApiException(ApiResultEnum.PARAM_INVALID);
        };
        candidates.sort(Comparator
                .comparing(TransactionDetailRecordResponse::getRecordTime,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(TransactionDetailRecordResponse::getRecordType)
                .thenComparing(TransactionDetailRecordResponse::getRecordId));
        int fromIndex = (int) Math.min(offset, candidates.size());
        int toIndex = (int) Math.min(offset + pageSize, candidates.size());
        return PageResult.of(total, pageNo, pageSize,
                fromIndex >= toIndex ? List.of() : new ArrayList<>(candidates.subList(fromIndex, toIndex)));
    }

    private long appendTimelineRecords(List<TransactionDetailRecordResponse> target,
                                       DetailContext context,
                                       long scanLimit) {
        long total = appendDetailSource(target, context,
                TRANSACTION_STATUS_HISTORY_TABLE, TRANSACTION_STATUS_HISTORY_DETAIL_PROJECTION,
                "status_time", DETAIL_RECORD_STATUS_HISTORY, false, scanLimit,
                statusHistoryMapper(), TransactionStatusHistoryResponse::getStatusHistoryId,
                TransactionStatusHistoryResponse::getStatusTime);
        total += appendDetailSource(target, context,
                TRANSACTION_FLOW_EVENT_TABLE, TRANSACTION_FLOW_EVENT_DETAIL_PROJECTION,
                "event_time", DETAIL_RECORD_FLOW_EVENT, false, scanLimit,
                flowEventMapper(), TransactionFlowEventResponse::getFlowEventId,
                TransactionFlowEventResponse::getEventTime);
        List<RiskTimelineEventResponse> riskEvents = riskTimelineQueryService.findRiskEvents(
                context.sourceOperation().getTransactionId());
        total += riskEvents.size();
        riskEvents.stream()
                .sorted(Comparator.comparing(RiskTimelineEventResponse::getEventTime,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(scanLimit)
                .map(row -> detailRecord(
                        DETAIL_RECORD_RISK_EVENT,
                        row.getRiskEventId() == null ? row.getRiskRecordNo() : String.valueOf(row.getRiskEventId()),
                        row.getEventTime(), false, row))
                .forEach(target::add);
        return total;
    }

    private long appendChannelRecords(List<TransactionDetailRecordResponse> target,
                                      DetailContext context,
                                      long scanLimit) {
        long total = appendDetailSource(target, context,
                TRANSACTION_CHANNEL_REQUEST_TABLE, TRANSACTION_CHANNEL_REQUEST_DETAIL_PROJECTION,
                "request_start_time", DETAIL_RECORD_CHANNEL_REQUEST, false, scanLimit,
                channelRequestMapper(), ChannelRequestResponse::getRequestId,
                ChannelRequestResponse::getRequestStartTime);
        total += appendDetailSource(target, context,
                TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE, TRANSACTION_CHANNEL_INTERACTION_SUMMARY_PROJECTION,
                "interaction_time", DETAIL_RECORD_CHANNEL_INTERACTION, true, scanLimit,
                channelInteractionLogMapper(), ChannelInteractionLogResponse::getInteractionLogId,
                ChannelInteractionLogResponse::getInteractionTime);
        return total;
    }

    private long appendCallbackRecords(List<TransactionDetailRecordResponse> target,
                                       DetailContext context,
                                       long scanLimit) {
        long total = appendDetailSource(target, context,
                TRANSACTION_CHANNEL_CALLBACK_TABLE, TRANSACTION_CHANNEL_CALLBACK_ADMIN_PROJECTION,
                "callback_received_time", DETAIL_RECORD_CHANNEL_CALLBACK, false, scanLimit,
                channelCallbackMapper(), ChannelCallbackResponse::getCallbackId,
                ChannelCallbackResponse::getCallbackReceivedTime);
        total += appendDetailSource(target, context,
                TRANSACTION_CHANNEL_CALLBACK_LOG_TABLE, TRANSACTION_CHANNEL_CALLBACK_LOG_SUMMARY_PROJECTION,
                "callback_received_time", DETAIL_RECORD_CHANNEL_CALLBACK_LOG, true, scanLimit,
                channelCallbackLogMapper(), ChannelCallbackLogResponse::getCallbackLogId,
                ChannelCallbackLogResponse::getCallbackReceivedTime);
        List<String> callbackIds = detailCallbackIds(context);
        if (callbackIds.isEmpty()) {
            return total;
        }
        MapSqlParameterSource params = new MapSqlParameterSource("callbackIds", callbackIds).addValue("limit", scanLimit);
        Long deliveryCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM transaction_callback_inbox i
                JOIN transaction_callback_delivery d ON d.inbox_id = i.inbox_id
                WHERE i.callback_id IN (:callbackIds)
                """, params, Long.class);
        if (deliveryCount == null || deliveryCount == 0L) {
            return total;
        }
        jdbcTemplate.query("""
                SELECT d.delivery_id, d.received_time, d.signature_valid, d.accept_result, d.http_status,
                       NULL AS response_body, d.duration_millis,
                       NULL AS request_body_masked, d.request_body_sha256
                FROM transaction_callback_inbox i
                JOIN transaction_callback_delivery d ON d.inbox_id = i.inbox_id
                WHERE i.callback_id IN (:callbackIds)
                ORDER BY d.received_time DESC, d.delivery_id
                LIMIT :limit
                """, params, this::callbackDelivery).forEach(delivery ->
                target.add(detailRecord(DETAIL_RECORD_CHANNEL_CALLBACK_DELIVERY,
                        delivery.deliveryId(), delivery.receivedTime(), true, delivery)));
        return total + deliveryCount;
    }

    private List<String> detailCallbackIds(DetailContext context) {
        return jdbcTemplate.queryForList("""
                SELECT callback_id
                FROM transaction_channel_callback
                WHERE deleted = 0
                  AND operation_id = :operationId
                  AND transaction_date_time >= :beginTime
                  AND transaction_date_time < :endTime
                """, detailParams(context), String.class);
    }

    private TransactionDetailRecordResponse detailCallbackDelivery(DetailContext context, String deliveryId) {
        List<String> callbackIds = detailCallbackIds(context);
        if (callbackIds.isEmpty()) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        MapSqlParameterSource params = new MapSqlParameterSource("callbackIds", callbackIds)
                .addValue("deliveryId", deliveryId);
        ChannelCallbackDeliveryResponse delivery = jdbcTemplate.query("""
                SELECT %s
                FROM transaction_callback_inbox i
                JOIN transaction_callback_delivery d ON d.inbox_id = i.inbox_id
                WHERE i.callback_id IN (:callbackIds) AND d.delivery_id = :deliveryId
                LIMIT 1
                """.formatted(CALLBACK_DELIVERY_COLUMNS), params, this::callbackDelivery)
                .stream().findFirst().orElseThrow(() -> new ApiException(ApiResultEnum.ORDER_NOT_FOUND));
        return detailRecord(DETAIL_RECORD_CHANNEL_CALLBACK_DELIVERY, deliveryId, delivery.receivedTime(), false, delivery);
    }

    private long appendNotificationRecords(List<TransactionDetailRecordResponse> target,
                                           DetailContext context,
                                           long scanLimit) {
        long total = appendDetailSource(target, context,
                TRANSACTION_MERCHANT_NOTIFICATION_TABLE, TRANSACTION_MERCHANT_NOTIFICATION_SUMMARY_PROJECTION,
                "create_time", DETAIL_RECORD_MERCHANT_NOTIFICATION, true, scanLimit,
                merchantNotificationMapper(), MerchantNotificationResponse::getNotifyId,
                MerchantNotificationResponse::getCreateTime);
        total += appendDetailSource(target, context,
                TRANSACTION_MERCHANT_NOTIFICATION_LOG_TABLE, TRANSACTION_MERCHANT_NOTIFICATION_LOG_SUMMARY_PROJECTION,
                "notify_time", DETAIL_RECORD_MERCHANT_NOTIFICATION_LOG, true, scanLimit,
                merchantNotificationDeliveryLogMapper(), MerchantNotificationDeliveryLogResponse::getNotifyLogId,
                MerchantNotificationDeliveryLogResponse::getNotifyTime);
        return total;
    }

    private long appendMerchantApiRecords(List<TransactionDetailRecordResponse> target,
                                          DetailContext context,
                                          long scanLimit) {
        return appendDetailSource(target, context,
                TRANSACTION_MERCHANT_API_INTERACTION_LOG_TABLE, TRANSACTION_MERCHANT_API_LOG_SUMMARY_PROJECTION,
                "request_time", DETAIL_RECORD_MERCHANT_API, true, scanLimit,
                merchantApiInteractionLogMapper(), MerchantApiInteractionLogResponse::getApiLogId,
                MerchantApiInteractionLogResponse::getRequestTime);
    }

    private <T extends Serializable> long appendDetailSource(
            List<TransactionDetailRecordResponse> target,
            DetailContext context,
            String logicalTable,
            String projection,
            String orderColumn,
            String recordType,
            boolean payloadAvailable,
            long scanLimit,
            RowMapper<T> rowMapper,
            Function<T, String> idExtractor,
            Function<T, LocalDateTime> timeExtractor) {
        long total = countDetailRowsByOperationId(logicalTable, context);
        if (total == 0L) {
            return 0L;
        }
        selectDetailRowsPageByOperationId(
                logicalTable, projection, orderColumn, context, scanLimit, rowMapper).stream()
                .map(row -> detailRecord(recordType, idExtractor.apply(row), timeExtractor.apply(row),
                        payloadAvailable, row))
                .forEach(target::add);
        return total;
    }

    private TransactionDetailRecordResponse detailRecordPayloadNormalized(
            String transactionId,
            LocalDateTime transactionDateTime,
            LocalDateTime rootTransactionDateTime,
            String recordType,
            String recordId) {
        DetailContext context = resolveDetailContext(transactionId, transactionDateTime, rootTransactionDateTime);
        return switch (recordType) {
            case DETAIL_RECORD_CHANNEL_INTERACTION -> payloadRecord(context,
                    TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE, TRANSACTION_CHANNEL_INTERACTION_DETAIL_PROJECTION,
                    "interaction_log_id", recordId, DETAIL_RECORD_CHANNEL_INTERACTION,
                    channelInteractionLogMapper(), ChannelInteractionLogResponse::getInteractionLogId,
                    ChannelInteractionLogResponse::getInteractionTime);
            case DETAIL_RECORD_CHANNEL_CALLBACK_DELIVERY -> detailCallbackDelivery(context, recordId);
            case DETAIL_RECORD_CHANNEL_CALLBACK_LOG -> payloadRecord(context,
                    TRANSACTION_CHANNEL_CALLBACK_LOG_TABLE, TRANSACTION_CHANNEL_CALLBACK_LOG_DETAIL_PROJECTION,
                    "callback_log_id", recordId, DETAIL_RECORD_CHANNEL_CALLBACK_LOG,
                    channelCallbackLogMapper(), ChannelCallbackLogResponse::getCallbackLogId,
                    ChannelCallbackLogResponse::getCallbackReceivedTime);
            case DETAIL_RECORD_MERCHANT_NOTIFICATION -> payloadRecord(context,
                    TRANSACTION_MERCHANT_NOTIFICATION_TABLE, TRANSACTION_MERCHANT_NOTIFICATION_ADMIN_PROJECTION,
                    "notify_id", recordId, DETAIL_RECORD_MERCHANT_NOTIFICATION,
                    merchantNotificationMapper(), MerchantNotificationResponse::getNotifyId,
                    MerchantNotificationResponse::getCreateTime);
            case DETAIL_RECORD_MERCHANT_NOTIFICATION_LOG -> payloadRecord(context,
                    TRANSACTION_MERCHANT_NOTIFICATION_LOG_TABLE, TRANSACTION_MERCHANT_NOTIFICATION_LOG_ADMIN_PROJECTION,
                    "notify_log_id", recordId, DETAIL_RECORD_MERCHANT_NOTIFICATION_LOG,
                    merchantNotificationDeliveryLogMapper(), MerchantNotificationDeliveryLogResponse::getNotifyLogId,
                    MerchantNotificationDeliveryLogResponse::getNotifyTime);
            case DETAIL_RECORD_MERCHANT_API -> payloadRecord(context,
                    TRANSACTION_MERCHANT_API_INTERACTION_LOG_TABLE, TRANSACTION_MERCHANT_API_LOG_DETAIL_PROJECTION,
                    "api_log_id", recordId, DETAIL_RECORD_MERCHANT_API,
                    merchantApiInteractionLogMapper(), MerchantApiInteractionLogResponse::getApiLogId,
                    MerchantApiInteractionLogResponse::getRequestTime);
            default -> throw new ApiException(ApiResultEnum.PARAM_INVALID);
        };
    }

    private <T extends Serializable> TransactionDetailRecordResponse payloadRecord(
            DetailContext context,
            String logicalTable,
            String projection,
            String businessIdColumn,
            String businessId,
            String recordType,
            RowMapper<T> rowMapper,
            Function<T, String> idExtractor,
            Function<T, LocalDateTime> timeExtractor) {
        MapSqlParameterSource params = detailParams(context)
                .addValue("businessId", businessId);
        List<T> rows = jdbcTemplate.query("""
                SELECT %s
                FROM %s
                WHERE %s
                  AND operation_id = :operationId
                  AND transaction_date_time >= :beginTime
                  AND transaction_date_time < :endTime
                  AND %s = :businessId
                LIMIT 1
                """.formatted(projection, logicalTable,
                softDeleteCondition(hasSoftDeleteColumn(logicalTable)), businessIdColumn), params, rowMapper);
        if (rows.isEmpty()) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        T row = rows.get(0);
        return detailRecord(recordType, idExtractor.apply(row), timeExtractor.apply(row), false, row);
    }

    private long countDetailRowsByOperationId(String logicalTable, DetailContext context) {
        Long total = jdbcTemplate.queryForObject("""
                SELECT COUNT(1)
                FROM %s
                WHERE %s
                  AND operation_id = :operationId
                  AND transaction_date_time >= :beginTime
                  AND transaction_date_time < :endTime
                """.formatted(logicalTable, softDeleteCondition(hasSoftDeleteColumn(logicalTable))),
                detailParams(context), Long.class);
        return total == null ? 0L : total;
    }

    private <T> List<T> selectDetailRowsPageByOperationId(
            String logicalTable,
            String projection,
            String orderColumn,
            DetailContext context,
            long limit,
            RowMapper<T> rowMapper) {
        MapSqlParameterSource params = detailParams(context).addValue("limit", limit);
        return jdbcTemplate.query("""
                SELECT %s
                FROM %s
                WHERE %s
                  AND operation_id = :operationId
                  AND transaction_date_time >= :beginTime
                  AND transaction_date_time < :endTime
                ORDER BY %s DESC, id DESC
                LIMIT :limit
                """.formatted(projection, logicalTable,
                softDeleteCondition(hasSoftDeleteColumn(logicalTable)), orderColumn), params, rowMapper);
    }

    private DetailContext resolveDetailContext(String transactionId,
                                               LocalDateTime transactionDateTime,
                                               LocalDateTime rootTransactionDateTime) {
        TransactionOperationResponse sourceOperation = selectOperationByTransactionId(
                TRANSACTION_OPERATION_TABLE, transactionId, transactionDateTime);
        if (sourceOperation == null) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        TransactionOrderResponse order = selectOrderByOperationId(
                TRANSACTION_ORDER_TABLE, sourceOperation.getOperationId(), rootTransactionDateTime);
        if (order == null) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        LocalDateTime beginTime = order.getTransactionDateTime() == null
                ? sourceOperation.getTransactionDateTime() : order.getTransactionDateTime();
        return new DetailContext(sourceOperation, order, beginTime, LocalDateTime.now());
    }

    private MapSqlParameterSource detailParams(DetailContext context) {
        return baseParams(context.beginTime(), context.endTime())
                .addValue("operationId", context.order().getOperationId());
    }

    private TransactionDetailRecordResponse detailRecord(
            String recordType,
            String recordId,
            LocalDateTime recordTime,
            boolean payloadAvailable,
            Serializable record) {
        TransactionDetailRecordResponse response = new TransactionDetailRecordResponse();
        response.setRecordType(recordType);
        response.setRecordId(recordId);
        response.setRecordTime(recordTime);
        response.setPayloadAvailable(payloadAvailable);
        response.setRecord(record);
        return response;
    }

    private void validateDetailPage(String transactionId,
                                    LocalDateTime transactionDateTime,
                                    LocalDateTime rootTransactionDateTime,
                                    String section,
                                    long pageNo,
                                    long pageSize) {
        validateDetailLocator(transactionId, transactionDateTime, rootTransactionDateTime);
        long maxPageSize = Math.min(100L, maxResultRows);
        String normalizedSection = section == null ? "" : section.trim().toUpperCase(Locale.ROOT);
        if (!DETAIL_SECTIONS.contains(normalizedSection)
                || pageNo < 1L
                || pageSize < 1L
                || pageSize > maxPageSize
                || pageNo > maxResultRows
                || (pageNo - 1L) * pageSize + pageSize > maxResultRows) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
    }

    private record DetailContext(
            TransactionOperationResponse sourceOperation,
            TransactionOrderResponse order,
            LocalDateTime beginTime,
            LocalDateTime endTime) {
    }

    /**
     * 历史首次成功动作没有金额日志；用已持久化的根动作事实补齐详情展示。
     */
    static List<TransactionAmountChangeResponse> withInitialAmountChange(
            TransactionOrderResponse order,
            List<TransactionOperationResponse> operations,
            List<TransactionStatusHistoryResponse> statusHistory,
            List<TransactionAmountChangeResponse> amountChanges) {
        if (order == null || !StringUtils.hasText(order.getRootTransactionId())) {
            return amountChanges;
        }
        TransactionOperationResponse initial = operations.stream()
                .filter(item -> order.getRootTransactionId().equals(item.getTransactionId()))
                .findFirst().orElse(null);
        if (initial == null || !"SUCCESS".equals(initial.getTransactionStatus())
                || initial.getTransactionAmount() == null || initial.getTransactionAmount().signum() <= 0
                || !("PAYMENT".equals(initial.getTransactionType())
                || "AUTHORIZATION".equals(initial.getTransactionType())
                || "PRE_AUTHORIZATION".equals(initial.getTransactionType()))
                || amountChanges.stream().anyMatch(row -> initial.getTransactionId().equals(row.getTransactionId()))) {
            return amountChanges;
        }
        BigDecimal zero = BigDecimal.ZERO;
        BigDecimal amount = initial.getTransactionAmount();
        BigDecimal labelAmount = initial.getLabelAmount() == null ? amount : initial.getLabelAmount();
        boolean payment = "PAYMENT".equals(initial.getTransactionType());
        LocalDateTime successTime = statusHistory.stream()
                .filter(row -> initial.getTransactionId().equals(row.getTransactionId())
                        && "SUCCESS".equals(row.getToStatus())
                        && "OPERATION".equals(row.getStatusObject()))
                .map(TransactionStatusHistoryResponse::getStatusTime)
                .filter(Objects::nonNull)
                .findFirst().orElse(initial.getOperationTime());
        TransactionAmountChangeResponse row = new TransactionAmountChangeResponse();
        row.setAmountChangeId("INITIAL:" + initial.getTransactionId());
        row.setTransactionId(initial.getTransactionId());
        row.setOperationId(initial.getOperationId());
        row.setChangeType(initial.getTransactionType());
        row.setChangeSource("INITIAL_OPERATION");
        row.setAmountCurrency(initial.getTransactionCurrency());
        row.setChangeAmount(amount);
        row.setLabelAmountCurrency(StringUtils.hasText(initial.getLabelCurrency())
                ? initial.getLabelCurrency() : initial.getTransactionCurrency());
        row.setLabelChangeAmount(labelAmount);
        row.setLabelAuthorizedBefore(zero);
        row.setLabelAuthorizedAfter(labelAmount);
        row.setLabelCapturedBefore(zero);
        row.setLabelCapturedAfter(payment ? labelAmount : zero);
        row.setLabelRefundedBefore(zero);
        row.setLabelRefundedAfter(zero);
        row.setLabelAvailableCaptureBefore(zero);
        row.setLabelAvailableCaptureAfter(payment ? zero : labelAmount);
        row.setLabelAvailableRefundBefore(zero);
        row.setLabelAvailableRefundAfter(payment ? labelAmount : zero);
        row.setAuthorizedBefore(zero);
        row.setAuthorizedAfter(amount);
        row.setCapturedBefore(zero);
        row.setCapturedAfter(payment ? amount : zero);
        row.setRefundedBefore(zero);
        row.setRefundedAfter(zero);
        row.setAvailableCaptureBefore(zero);
        row.setAvailableCaptureAfter(payment ? zero : amount);
        row.setAvailableRefundBefore(zero);
        row.setAvailableRefundAfter(payment ? amount : zero);
        row.setChangeTime(successTime);
        List<TransactionAmountChangeResponse> result = new ArrayList<>(amountChanges.size() + 1);
        result.add(row);
        result.addAll(amountChanges);
        return result;
    }

    /**
     * 按交易号和精确分片时间读取持卡人账单信息，不返回表主键、哈希和审计字段。
     */
    private TransactionContactInfoResponse selectBillingCardHolderInfo(String transactionId,
                                                                        LocalDateTime transactionDateTime) {
        List<TransactionContactInfoResponse> rows = jdbcTemplate.query("""
                SELECT first_name, last_name, phone, email,
                       billing_country AS country, billing_state AS state, billing_city AS city,
                       street, billing_postal_code AS postal
                FROM %s
                WHERE transaction_id = :transactionId
                  AND transaction_date_time = :transactionDateTime
                LIMIT 1
                """.formatted(TRANSACTION_BILLING_INFO_TABLE),
                partyInfoParams(transactionId, transactionDateTime), contactInfoMapper());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 按交易号和精确分片时间读取付款人信息，不返回检索哈希和内部标识。
     */
    private TransactionPayerInfoResponse selectPayerInfo(String transactionId,
                                                          LocalDateTime transactionDateTime) {
        List<TransactionPayerInfoResponse> rows = jdbcTemplate.query("""
                SELECT payer_id, first_name, last_name, phone, email, country, state, city, street, postal,
                       ip_address, session_id, browser_info_json, user_agent
                FROM %s
                WHERE transaction_id = :transactionId
                  AND transaction_date_time = :transactionDateTime
                LIMIT 1
                """.formatted(TRANSACTION_PAYER_INFO_TABLE),
                partyInfoParams(transactionId, transactionDateTime), payerInfoMapper());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 按交易号和精确分片时间读取收货信息，不返回表主键和审计字段。
     */
    private TransactionContactInfoResponse selectShippingInfo(String transactionId,
                                                               LocalDateTime transactionDateTime) {
        List<TransactionContactInfoResponse> rows = jdbcTemplate.query("""
                SELECT first_name, last_name, phone, email, country, state, city, street, postal
                FROM %s
                WHERE transaction_id = :transactionId
                  AND transaction_date_time = :transactionDateTime
                LIMIT 1
                """.formatted(TRANSACTION_SHIPPING_INFO_TABLE),
                partyInfoParams(transactionId, transactionDateTime), contactInfoMapper());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 构造交易附属信息精确分片查询参数。
     */
    private MapSqlParameterSource partyInfoParams(String transactionId,
                                                  LocalDateTime transactionDateTime) {
        return new MapSqlParameterSource()
                .addValue("transactionId", transactionId)
                .addValue("transactionDateTime", transactionDateTime);
    }

    /**
     * 映射账单和收货联系人业务字段。
     */
    private RowMapper<TransactionContactInfoResponse> contactInfoMapper() {
        return (resultSet, rowNumber) -> {
            TransactionContactInfoResponse response = new TransactionContactInfoResponse();
            fillContactInfo(response, resultSet);
            return response;
        };
    }

    /**
     * 映射付款人业务字段及浏览器上下文。
     */
    private RowMapper<TransactionPayerInfoResponse> payerInfoMapper() {
        return (resultSet, rowNumber) -> {
            TransactionPayerInfoResponse response = new TransactionPayerInfoResponse();
            fillContactInfo(response, resultSet);
            response.setPayerId(resultSet.getString("payer_id"));
            response.setIpAddress(resultSet.getString("ip_address"));
            response.setSessionId(resultSet.getString("session_id"));
            String browserInfoJson = resultSet.getString("browser_info_json");
            if (StringUtils.hasText(browserInfoJson)) {
                response.setBrowserInfo(JsonUtils.parseObject(
                        browserInfoJson, new TypeReference<Map<String, Object>>() {
                        }));
            }
            response.setUserAgent(resultSet.getString("user_agent"));
            return response;
        };
    }

    /**
     * 填充账单、付款人和收货信息共享的身份、联系方式及地址字段。
     */
    private void fillContactInfo(TransactionContactInfoResponse response,
                                 ResultSet resultSet) throws SQLException {
        response.setFirstName(resultSet.getString("first_name"));
        response.setLastName(resultSet.getString("last_name"));
        response.setPhone(resultSet.getString("phone"));
        response.setEmail(resultSet.getString("email"));
        response.setCountry(resultSet.getString("country"));
        response.setState(resultSet.getString("state"));
        response.setCity(resultSet.getString("city"));
        response.setStreet(resultSet.getString("street"));
        response.setPostal(resultSet.getString("postal"));
    }

    /**
     * 分页查询渠道请求与响应交互日志。
     *
     * @param query 渠道、交易、状态、时间范围和分页条件
     * @return 渠道交互日志分页结果
     */
    @Override
    public PageResult<ChannelInteractionLogResponse> pageChannelLogs(ChannelLogQuery query) {
        ChannelLogQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            return emptyPage(safeQuery);
        }
        return executeRead(false, () -> pageChannelLogsNormalized(safeQuery));
    }

    /**
     * 分页查询渠道回调记录。
     *
     * @param query 渠道回调筛选和分页条件
     * @return ShardingSphere 归并后的渠道回调分页结果
     */
    @Override
    public PageResult<ChannelCallbackResponse> pageChannelCallbacks(ChannelCallbackQuery query) {
        ChannelCallbackQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            return emptyPage(safeQuery);
        }
        return executeRead(false, () -> {
            PageResult<ChannelCallbackResponse> page = pageRecords(
                    TRANSACTION_CHANNEL_CALLBACK_TABLE,
                    TRANSACTION_CHANNEL_CALLBACK_ADMIN_PROJECTION,
                    channelCallbackWhereSql(safeQuery),
                    channelCallbackParams(safeQuery),
                    safeQuery,
                    channelCallbackMapper());
            loadCallbackDeliverySummaries(page.getRecords());
            return page;
        });
    }

    /** 查询已授权单条回调及关联脱敏报文，按列表返回的分片时间定位。 */
    @Override
    public ChannelCallbackDetailResponse channelCallbackDetail(String callbackId, LocalDateTime transactionDateTime,
                                                               int deliveryPage, AdminMerchantDataScope dataScope) {
        if (!StringUtils.hasText(callbackId) || transactionDateTime == null) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
        AdminMerchantDataScope scope = requireExportScope(dataScope);
        if (scope.empty()) {
            throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        return executeRead(true, () -> {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("callbackId", callbackId.trim())
                    .addValue("transactionDateTime", transactionDateTime);
            ChannelCallbackResponse callback = jdbcTemplate.query("""
                    SELECT %s
                    FROM transaction_channel_callback
                    WHERE callback_id = :callbackId
                      AND transaction_date_time = :transactionDateTime
                      AND deleted = 0
                    LIMIT 1
                    """.formatted(TRANSACTION_CHANNEL_CALLBACK_ADMIN_PROJECTION), params, channelCallbackMapper())
                    .stream().findFirst().orElseThrow(() -> new ApiException(ApiResultEnum.ORDER_NOT_FOUND));
            if (!scope.allMerchants()) {
                TransactionOperationResponse operation = selectOperationByTransactionId(
                        TRANSACTION_OPERATION_TABLE, callback.getTransactionId(), transactionDateTime);
                if (operation == null || !scope.merchantIds().contains(operation.getMerchantId())) {
                    throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
                }
            }
            params.addValue("callbackLogId", callback.getCallbackLogId())
                    .addValue("transactionId", callback.getTransactionId())
                    .addValue("channelCode", callback.getChannelCode());
            ChannelCallbackLogResponse log = jdbcTemplate.query("""
                    SELECT %s
                    FROM transaction_channel_callback_log
                    WHERE callback_log_id = :callbackLogId
                      AND transaction_id = :transactionId
                      AND channel_code = :channelCode
                      AND transaction_date_time = :transactionDateTime
                    LIMIT 1
                    """.formatted(TRANSACTION_CHANNEL_CALLBACK_LOG_DETAIL_PROJECTION),
                    params, channelCallbackLogMapper()).stream().findFirst().orElse(null);
            loadCallbackDeliverySummaries(List.of(callback));
            return new ChannelCallbackDetailResponse(
                    callback, log, pageCallbackDeliveries(callback, deliveryPage));
        });
    }

    private void loadCallbackDeliverySummaries(List<ChannelCallbackResponse> callbacks) {
        if (callbacks.isEmpty()) {
            return;
        }
        Map<String, ChannelCallbackResponse> byId = new LinkedHashMap<>();
        callbacks.forEach(callback -> byId.put(callback.getCallbackId(), callback));
        jdbcTemplate.query("""
                SELECT i.callback_id, COUNT(*) AS delivery_count, MAX(d.received_time) AS latest_delivery_time
                FROM transaction_callback_inbox i
                JOIN transaction_callback_delivery d ON d.inbox_id = i.inbox_id
                WHERE i.callback_id IN (:callbackIds)
                GROUP BY i.callback_id
                """, new MapSqlParameterSource("callbackIds", byId.keySet()), rs -> {
            ChannelCallbackResponse callback = byId.get(rs.getString("callback_id"));
            callback.setDeliveryCount(rs.getLong("delivery_count"));
            callback.setLatestDeliveryTime(rs.getObject("latest_delivery_time", LocalDateTime.class));
        });
    }

    private PageResult<ChannelCallbackDeliveryResponse> pageCallbackDeliveries(
            ChannelCallbackResponse callback, int pageNo) {
        long total = callback.getDeliveryCount() == null ? 0 : callback.getDeliveryCount();
        int pageSize = 20;
        long offset = (Math.max(1L, pageNo) - 1) * pageSize;
        if (offset >= total) {
            return PageResult.of(total, Math.max(1, pageNo), pageSize, List.of());
        }
        MapSqlParameterSource params = new MapSqlParameterSource("callbackId", callback.getCallbackId())
                .addValue("pageSize", pageSize)
                .addValue("offset", offset);
        List<ChannelCallbackDeliveryResponse> records = jdbcTemplate.query("""
                SELECT %s
                FROM transaction_callback_inbox i
                JOIN transaction_callback_delivery d ON d.inbox_id = i.inbox_id
                WHERE i.callback_id = :callbackId
                ORDER BY d.received_time, d.delivery_id
                LIMIT :pageSize OFFSET :offset
                """.formatted(CALLBACK_DELIVERY_COLUMNS), params, this::callbackDelivery);
        return PageResult.of(total, Math.max(1, pageNo), pageSize, records);
    }

    private ChannelCallbackDeliveryResponse callbackDelivery(ResultSet rs, int rowNum) throws SQLException {
        return new ChannelCallbackDeliveryResponse(
                rs.getString("delivery_id"), rs.getObject("received_time", LocalDateTime.class),
                rs.getBoolean("signature_valid"), rs.getString("accept_result"),
                rs.getObject("http_status", Integer.class), rs.getString("response_body"),
                rs.getObject("duration_millis", Long.class), rs.getString("request_body_masked"),
                rs.getString("request_body_sha256"));
    }

    /**
     * 分页查询向商户发送的交易通知任务.
     *
     * @param query 商户通知筛选和分页条件
     * @return ShardingSphere 归并后的商户通知分页结果
     */
    @Override
    public PageResult<MerchantNotificationResponse> pageMerchantNotifications(MerchantNotificationQuery query) {
        MerchantNotificationQuery safeQuery = normalize(query);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())) {
            return emptyPage(safeQuery);
        }
        return executeRead(false,
                () -> pageRecords(
                        TRANSACTION_MERCHANT_NOTIFICATION_TABLE,
                        TRANSACTION_MERCHANT_NOTIFICATION_ADMIN_PROJECTION,
                        merchantNotificationWhereSql(safeQuery),
                        merchantNotificationParams(safeQuery),
                        safeQuery,
                        merchantNotificationMapper()));
    }

    /**
     * 按任务创建时冻结的商户范围分页查询商户通知记录，有限范围绝不回退全量。
     */
    @Override
    public PageResult<MerchantNotificationResponse> pageMerchantNotificationsForExport(
            MerchantNotificationQuery query, AdminMerchantDataScope dataScope) {
        MerchantNotificationQuery safeQuery = normalize(query);
        AdminMerchantDataScope scope = requireExportScope(dataScope);
        if (isEmptyTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime())
                || scope.empty() || !scopeAllowsMerchantFilter(safeQuery.getMerchantId(), scope)) {
            return emptyPage(safeQuery);
        }
        return executeRead(false,
                () -> pageRecords(
                        TRANSACTION_MERCHANT_NOTIFICATION_TABLE,
                        TRANSACTION_MERCHANT_NOTIFICATION_ADMIN_PROJECTION,
                        merchantNotificationWhereSql(safeQuery, scope),
                        merchantNotificationParams(safeQuery, scope),
                        safeQuery,
                        merchantNotificationMapper()));
    }

    /**
     * 按通知任务号和精确分片时间读取通知任务快照。
     *
     * @param notifyId 通知任务号
     * @param transactionDateTime 页面列表返回的真实交易分片时间
     * @return 脱敏任务快照；投递日志由独立分页接口返回
     */
    @Override
    public MerchantNotificationDetailResponse merchantNotificationDetail(
            String notifyId,
            LocalDateTime transactionDateTime) {
        if (!StringUtils.hasText(notifyId) || transactionDateTime == null) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
        return executeRead(true, () -> {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("notifyId", notifyId.trim())
                    .addValue("transactionDateTime", transactionDateTime);
            List<MerchantNotificationResponse> notifications = jdbcTemplate.query("""
                    SELECT %s
                    FROM transaction_merchant_notification
                    WHERE notify_id = :notifyId
                      AND transaction_date_time = :transactionDateTime
                      AND deleted = 0
                    LIMIT 1
                    """.formatted(TRANSACTION_MERCHANT_NOTIFICATION_ADMIN_PROJECTION),
                    params,
                    merchantNotificationMapper());
            if (notifications.isEmpty()) {
                throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
            }
            MerchantNotificationDetailResponse detail = new MerchantNotificationDetailResponse();
            detail.setNotification(notifications.get(0));
            return detail;
        });
    }

    /**
     * 强一致分页读取通知投递日志，保证人工重发完成后最新尝试可以立即查询。
     */
    @Override
    public PageResult<MerchantNotificationDeliveryLogResponse> pageMerchantNotificationDeliveryLogs(
            String notifyId,
            LocalDateTime transactionDateTime,
            long pageNo,
            long pageSize) {
        validateMerchantNotificationDeliveryLogPage(notifyId, transactionDateTime, pageNo, pageSize);
        return executeRead(true, () -> {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("notifyId", notifyId.trim())
                    .addValue("transactionDateTime", transactionDateTime)
                    .addValue("offset", (pageNo - 1) * pageSize)
                    .addValue("limit", pageSize);
            Long notificationCount = jdbcTemplate.queryForObject("""
                    SELECT COUNT(1)
                    FROM transaction_merchant_notification
                    WHERE notify_id = :notifyId
                      AND transaction_date_time = :transactionDateTime
                      AND deleted = 0
                    """, params, Long.class);
            if (notificationCount == null || notificationCount == 0L) {
                throw new ApiException(ApiResultEnum.ORDER_NOT_FOUND);
            }
            Long total = jdbcTemplate.queryForObject("""
                    SELECT COUNT(1)
                    FROM transaction_merchant_notification_log
                    WHERE notify_id = :notifyId
                      AND transaction_date_time = :transactionDateTime
                    """, params, Long.class);
            if (total == null || total == 0L) {
                return PageResult.of(0L, pageNo, pageSize, List.of());
            }
            List<MerchantNotificationDeliveryLogResponse> records = jdbcTemplate.query("""
                    SELECT %s
                    FROM transaction_merchant_notification_log
                    WHERE notify_id = :notifyId
                      AND transaction_date_time = :transactionDateTime
                    ORDER BY attempt_no DESC, id DESC
                    LIMIT :offset, :limit
                    """.formatted(TRANSACTION_MERCHANT_NOTIFICATION_LOG_ADMIN_PROJECTION),
                    params,
                    merchantNotificationDeliveryLogMapper());
            return PageResult.of(total, pageNo, pageSize, records);
        });
    }

    /**
     * 校验通知投递日志分页定位和查询预算。
     */
    private void validateMerchantNotificationDeliveryLogPage(
            String notifyId,
            LocalDateTime transactionDateTime,
            long pageNo,
            long pageSize) {
        long maxPageSize = Math.min(100L, maxResultRows);
        if (!StringUtils.hasText(notifyId)
                || transactionDateTime == null
                || pageNo < 1L
                || pageSize < 1L
                || pageSize > maxPageSize) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID);
        }
    }

    /**
     * 判断指定交易是否存在可重试的终态商户通知记录。
     */
    @Override
    public boolean existsRetryableTerminalMerchantNotification(String transactionId,
                                                               LocalDateTime transactionDateTime) {
        if (!StringUtils.hasText(transactionId) || transactionDateTime == null) {
            return false;
        }
        return executeRead(true, () -> Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM transaction_operation operation_record
                    JOIN transaction_merchant_notification notification
                      ON notification.transaction_id = operation_record.transaction_id
                     AND notification.transaction_date_time = operation_record.transaction_date_time
                    WHERE operation_record.transaction_id = :transactionId
                      AND operation_record.transaction_date_time = :transactionDateTime
                      AND operation_record.transaction_status IN ('SUCCESS', 'FAILED')
                      AND operation_record.deleted = 0
                      AND notification.deleted = 0
                      AND (
                            notification.notify_status IN ('SUCCESS', 'CLOSED')
                            OR (notification.notify_status = 'FAILED'
                                AND notification.next_retry_time IS NULL)
                          )
                )
                """, new MapSqlParameterSource()
                .addValue("transactionId", transactionId.trim())
                .addValue("transactionDateTime", transactionDateTime), Boolean.class)));
    }

    /**
     * 使用已规范化查询在操作单及支付信息逻辑表上执行分页。
     *
     * @param safeQuery 已校验页码并补齐时间范围的查询
     * @return ShardingSphere 归并后的操作单分页结果
     */
    private PageResult<TransactionOperationResponse> pageOperationsNormalized(TransactionPageQuery safeQuery) {
        long offset = offset(safeQuery);
        long limit = safeQuery.safePageSize();
        long total = countOperations(
                TRANSACTION_OPERATION_TABLE, TRANSACTION_PAYMENT_METHOD_INFO_TABLE, safeQuery);
        List<TransactionOperationResponse> rows = offset < total
                ? selectOperations(
                        TRANSACTION_OPERATION_TABLE,
                        TRANSACTION_PAYMENT_METHOD_INFO_TABLE,
                        safeQuery,
                        offset,
                        limit)
                : List.of();
        enrichOperationLifecycles(rows);
        return PageResult.of(total, safeQuery.safePageNo(), safeQuery.safePageSize(), rows);
    }

    /**
     * 使用已规范化查询和冻结商户范围执行交易操作分页。
     */
    private PageResult<TransactionOperationResponse> pageOperationsNormalized(
            TransactionPageQuery safeQuery, AdminMerchantDataScope scope) {
        long offset = offset(safeQuery);
        long limit = safeQuery.safePageSize();
        long total = countOperations(
                TRANSACTION_OPERATION_TABLE, TRANSACTION_PAYMENT_METHOD_INFO_TABLE, safeQuery, scope);
        List<TransactionOperationResponse> rows = offset < total
                ? selectOperations(
                        TRANSACTION_OPERATION_TABLE,
                        TRANSACTION_PAYMENT_METHOD_INFO_TABLE,
                        safeQuery,
                        offset,
                        limit,
                        scope)
                : List.of();
        enrichOperationLifecycles(rows);
        return PageResult.of(total, safeQuery.safePageNo(), safeQuery.safePageSize(), rows);
    }

    /**
     * 按固定字段投影和行映射器分页查询交易附属记录。
     *
     * @param logicalTable 交易逻辑表名
     * @param projection 管理端允许返回的字段投影
     * @param whereSql 已使用命名参数的筛选片段
     * @param params 查询参数
     * @param query 分页条件
     * @param rowMapper 强类型行映射器
     * @param <T> 响应记录类型
     * @return 当前页强类型记录
     */
    private <T> PageResult<T> pageRecords(String logicalTable,
                                          String projection,
                                          String whereSql,
                                          MapSqlParameterSource params,
                                          PageRequest query,
                                          RowMapper<T> rowMapper) {
        long offset = offset(query);
        long limit = query.safePageSize();
        boolean softDeleteTable = hasSoftDeleteColumn(logicalTable);
        long total = countMaps(logicalTable, whereSql, params, softDeleteTable);
        List<T> rows = offset < total
                ? selectRecords(logicalTable, projection, whereSql, params, offset, limit,
                        softDeleteTable, rowMapper)
                : List.of();
        return PageResult.of(total, query.safePageNo(), query.safePageSize(), rows);
    }

    /**
     * 分页查询并规范化渠道交互日志。
     *
     * @param query 已补齐时间范围的渠道日志查询
     * @return 包含渠道状态诊断字段的交互日志分页
     */
    private PageResult<ChannelInteractionLogResponse> pageChannelLogsNormalized(ChannelLogQuery query) {
        long offset = offset(query);
        long limit = query.safePageSize();
        long total = countChannelLogs(
                TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE,
                TRANSACTION_CHANNEL_REQUEST_TABLE,
                TRANSACTION_OPERATION_TABLE,
                query);
        List<ChannelInteractionLogResponse> rows = offset < total
                ? selectChannelLogs(
                        TRANSACTION_CHANNEL_INTERACTION_LOG_TABLE,
                        TRANSACTION_CHANNEL_REQUEST_TABLE,
                        TRANSACTION_OPERATION_TABLE,
                        query,
                        offset,
                        limit)
                : List.of();
        return PageResult.of(total, query.safePageNo(), query.safePageSize(), rows);
    }

    /**
     * 统计带软删除条件的交易记录数量，并将数据库空值转换为零。
     *
     * @param table 交易逻辑表名
     * @param whereSql 查询筛选片段
     * @param params 查询参数
     * @return 命中记录数
     */
    private long count(String table, String whereSql, MapSqlParameterSource params) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT COUNT(1)
                FROM %s
                WHERE deleted = 0
                %s
                """.formatted(table, whereSql), params, Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 统计交易附属表记录数量，按表结构决定是否过滤软删除数据。
     *
     * @param table 交易逻辑表名
     * @param whereSql 查询筛选片段
     * @param params 查询参数
     * @param softDeleteTable 当前表是否包含软删除字段
     * @return 命中记录数
     */
    private long countMaps(String table, String whereSql, MapSqlParameterSource params, boolean softDeleteTable) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT COUNT(1)
                FROM %s
                WHERE %s
                %s
                """.formatted(table, softDeleteCondition(softDeleteTable), whereSql), params, Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 使用显式字段投影读取一页交易附属记录。
     *
     * @param table 交易逻辑表名
     * @param projection 管理端允许返回的字段投影
     * @param whereSql 查询筛选片段
     * @param params 查询参数
     * @param offset 分页偏移量
     * @param limit 单页记录上限
     * @param softDeleteTable 当前表是否包含软删除字段
     * @param rowMapper 强类型行映射器
     * @param <T> 响应记录类型
     * @return 按交易时间倒序排列的记录
     */
    private <T> List<T> selectRecords(String table,
                                      String projection,
                                      String whereSql,
                                      MapSqlParameterSource params,
                                      long offset,
                                      long limit,
                                      boolean softDeleteTable,
                                      RowMapper<T> rowMapper) {
        MapSqlParameterSource pageParams = copy(params).addValue("offset", offset).addValue("limit", limit);
        return jdbcTemplate.query("""
                SELECT %s
                FROM %s
                WHERE %s
                %s
                ORDER BY transaction_date_time DESC, id DESC
                LIMIT :offset, :limit
                """.formatted(projection, table, softDeleteCondition(softDeleteTable), whereSql),
                pageParams,
                rowMapper);
    }

    /**
     * 统计渠道交互日志数量。
     *
     * @param table 渠道交互日志逻辑表
     * @param requestTable 渠道请求逻辑表
     * @param operationTable 交易动作逻辑表
     * @param query 渠道日志筛选条件
     * @return 命中日志数
     */
    private long countChannelLogs(String table, String requestTable, String operationTable, ChannelLogQuery query) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT COUNT(1)
                FROM %s l
                LEFT JOIN %s r ON r.request_id = l.request_id AND r.deleted = 0
                LEFT JOIN %s o ON o.transaction_id = l.transaction_id AND o.deleted = 0
                WHERE l.transaction_date_time >= :beginTime
                  AND l.transaction_date_time < :endTime
                %s
                """.formatted(table, requestTable, operationTable, channelLogWhereSql(query)), channelLogParams(query), Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 查询渠道交互日志，并关联渠道请求与交易动作补齐统一返回码和状态字段。
     *
     * @param table 渠道交互日志逻辑表
     * @param requestTable 渠道请求逻辑表
     * @param operationTable 交易动作逻辑表
     * @param query 渠道日志筛选条件
     * @param offset 分页偏移量
     * @param limit 单页记录上限
     * @return 渠道交互日志
     */
    private List<ChannelInteractionLogResponse> selectChannelLogs(String table,
                                                                  String requestTable,
                                                                  String operationTable,
                                                                  ChannelLogQuery query,
                                                                  long offset,
                                                                  long limit) {
        MapSqlParameterSource params = channelLogParams(query)
                .addValue("offset", offset)
                .addValue("limit", limit);
        return jdbcTemplate.query("""
                SELECT %s
                FROM %s l
                LEFT JOIN %s r ON r.request_id = l.request_id AND r.deleted = 0
                LEFT JOIN %s o ON o.transaction_id = l.transaction_id AND o.deleted = 0
                WHERE l.transaction_date_time >= :beginTime
                  AND l.transaction_date_time < :endTime
                %s
                ORDER BY l.interaction_time DESC, l.id DESC
                LIMIT :offset, :limit
                """.formatted(TRANSACTION_CHANNEL_LOG_ADMIN_PROJECTION,
                        table, requestTable, operationTable, channelLogWhereSql(query)),
                params,
                channelInteractionLogMapper());
    }

    /**
     * 查询一页交易生命周期主单。
     *
     * @param table 交易主单逻辑表
     * @param query 主单筛选条件
     * @param offset 分页偏移量
     * @param limit 单页记录上限
     * @return 交易生命周期主单
     */
    private List<TransactionOrderResponse> selectOrders(String table, TransactionPageQuery query, long offset, long limit) {
        MapSqlParameterSource params = orderParams(query).addValue("offset", offset).addValue("limit", limit);
        return jdbcTemplate.query("""
                SELECT %s
                FROM %s
                WHERE deleted = 0
                %s
                ORDER BY transaction_date_time DESC, id DESC
                LIMIT :offset, :limit
                """.formatted(ORDER_QUERY_COLUMNS, table, orderWhereSql(query)), params, orderMapper());
    }

    /**
     * 在冻结商户范围内查询一页交易生命周期主单。
     */
    private List<TransactionOrderResponse> selectOrders(String table,
                                                         TransactionPageQuery query,
                                                         long offset,
                                                         long limit,
                                                         AdminMerchantDataScope scope) {
        MapSqlParameterSource params = orderParams(query, scope)
                .addValue("offset", offset).addValue("limit", limit);
        return jdbcTemplate.query("""
                SELECT %s
                FROM %s
                WHERE deleted = 0
                %s
                ORDER BY transaction_date_time DESC, id DESC
                LIMIT :offset, :limit
                """.formatted(ORDER_QUERY_COLUMNS, table, orderWhereSql(query, scope)), params, orderMapper());
    }

    /**
     * 统计符合筛选条件的交易动作数量。
     *
     * @param table 交易动作逻辑表
     * @param paymentTable 支付方式快照逻辑表
     * @param query 动作筛选条件
     * @return 命中动作数
     */
    private long countOperations(String table, String paymentTable, TransactionPageQuery query) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT COUNT(1)
                FROM %s o
                WHERE o.deleted = 0
                %s
                """.formatted(table, operationWhereSql(query, paymentTable)), operationParams(query), Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 在冻结商户范围内统计符合筛选条件的交易操作数量。
     */
    private long countOperations(String table,
                                 String paymentTable,
                                 TransactionPageQuery query,
                                 AdminMerchantDataScope scope) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT COUNT(1)
                FROM %s o
                WHERE o.deleted = 0
                %s
                """.formatted(table, operationWhereSql(query, paymentTable, scope)),
                operationParams(query, scope), Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 查询一页交易动作并关联支付方式快照。
     *
     * @param table 交易动作逻辑表
     * @param paymentTable 支付方式快照逻辑表
     * @param query 动作筛选条件
     * @param offset 分页偏移量
     * @param limit 单页记录上限
     * @return 交易动作记录
     */
    private List<TransactionOperationResponse> selectOperations(String table, String paymentTable, TransactionPageQuery query, long offset, long limit) {
        MapSqlParameterSource params = operationParams(query).addValue("offset", offset).addValue("limit", limit);
        return jdbcTemplate.query("""
                SELECT %s,
                       p.payment_method AS joined_payment_method,
                       p.payment_brand AS joined_payment_brand,
                       p.card_bin AS joined_card_bin,
                       p.card_number_masked AS joined_card_number_masked
                FROM %s o
                LEFT JOIN %s p ON p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time
                WHERE o.deleted = 0
                %s
                ORDER BY o.transaction_date_time DESC, o.id DESC
                LIMIT :offset, :limit
                """.formatted(OPERATION_QUERY_COLUMNS, table, paymentTable,
                operationWhereSql(query, paymentTable)), params, operationMapper(true));
    }

    /**
     * 在冻结商户范围内查询一页交易操作并关联支付方式快照。
     */
    private List<TransactionOperationResponse> selectOperations(
            String table,
            String paymentTable,
            TransactionPageQuery query,
            long offset,
            long limit,
            AdminMerchantDataScope scope) {
        MapSqlParameterSource params = operationParams(query, scope)
                .addValue("offset", offset).addValue("limit", limit);
        return jdbcTemplate.query("""
                SELECT %s,
                       p.payment_method AS joined_payment_method,
                       p.payment_brand AS joined_payment_brand,
                       p.card_bin AS joined_card_bin,
                       p.card_number_masked AS joined_card_number_masked
                FROM %s o
                LEFT JOIN %s p ON p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time
                WHERE o.deleted = 0
                %s
                ORDER BY o.transaction_date_time DESC, o.id DESC
                LIMIT :offset, :limit
                """.formatted(OPERATION_QUERY_COLUMNS, table, paymentTable,
                operationWhereSql(query, paymentTable, scope)), params, operationMapper(true));
    }

    /**
     * 批量补齐当前页动作所属的生命周期主单信息。
     * 查询范围只覆盖当前规则已登记节点，不依赖动作时间等于根主单时间，也不会产生无分片键 JOIN。
     */
    private void enrichOperationLifecycles(List<TransactionOperationResponse> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        enrichMerchantNotificationStatuses(rows);
        enrichAccessTypes(rows);
        enrichOperationThreeDs(rows);
        List<String> operationIds = rows.stream()
                .map(TransactionOperationResponse::getOperationId)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        if (operationIds.isEmpty()) {
            return;
        }
        List<TransactionOrderResponse> orders = jdbcTemplate.query("""
                SELECT %s
                FROM transaction_order
                WHERE operation_id IN (:operationIds)
                  AND transaction_date_time >= :registeredNodeBegin
                  AND transaction_date_time < :registeredNodeEnd
                  AND deleted = 0
                """.formatted(ORDER_QUERY_COLUMNS), new MapSqlParameterSource()
                .addValue("operationIds", operationIds)
                .addValue("registeredNodeBegin", registeredNodeBegin)
                .addValue("registeredNodeEnd", exclusiveEnd(LocalDateTime.now())), orderMapper());
        Map<String, TransactionOrderResponse> orderByOperation = orders.stream()
                .collect(java.util.stream.Collectors.toMap(
                        TransactionOrderResponse::getOperationId,
                        java.util.function.Function.identity(),
                        (left, right) -> left,
                        LinkedHashMap::new));
        for (TransactionOperationResponse row : rows) {
            TransactionOrderResponse order = orderByOperation.get(row.getOperationId());
            if (order == null) {
                continue;
            }
            row.setRootTransactionDateTime(order.getTransactionDateTime());
            row.setLabelAuthorizedAmount(order.getLabelAuthorizedAmount());
            row.setLabelCapturedAmount(order.getLabelCapturedAmount());
            row.setLabelRefundedAmount(order.getLabelRefundedAmount());
            row.setLabelAvailableCaptureAmount(order.getLabelAvailableCaptureAmount());
            row.setLabelAvailableRefundAmount(order.getLabelAvailableRefundAmount());
            row.setAuthorizedAmount(order.getAuthorizedAmount());
            row.setCapturedAmount(order.getCapturedAmount());
            row.setRefundedAmount(order.getRefundedAmount());
            row.setAvailableCaptureAmount(order.getAvailableCaptureAmount());
            row.setAvailableRefundAmount(order.getAvailableRefundAmount());
        }
        enrichActionContexts(rows);
    }

    /**
     * 批量补齐当前页交易对应的商户通知任务状态。
     *
     * <p>通知重试更新同一任务，按更新时间和主键顺序覆盖后得到当前状态；
     * 查询同时携带交易号和交易时间范围，使 ShardingSphere 只路由相关季度分片。</p>
     */
    private void enrichMerchantNotificationStatuses(List<TransactionOperationResponse> rows) {
        List<String> transactionIds = rows.stream()
                .map(TransactionOperationResponse::getTransactionId)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        List<LocalDateTime> transactionTimes = rows.stream()
                .map(TransactionOperationResponse::getTransactionDateTime)
                .filter(Objects::nonNull)
                .toList();
        if (transactionIds.isEmpty() || transactionTimes.isEmpty()) {
            return;
        }
        LocalDateTime beginTime = Collections.min(transactionTimes);
        LocalDateTime endTime = Collections.max(transactionTimes);
        Map<String, String> statusByTransactionId = new LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT transaction_id, notify_status
                FROM transaction_merchant_notification
                WHERE deleted = 0
                  AND transaction_id IN (:transactionIds)
                  AND transaction_date_time >= :notificationBeginTime
                  AND transaction_date_time < :notificationEndTime
                ORDER BY update_time ASC, id ASC
                """, new MapSqlParameterSource()
                .addValue("transactionIds", transactionIds)
                .addValue("notificationBeginTime", beginTime)
                .addValue("notificationEndTime", exclusiveEnd(endTime)),
                (resultSet, rowNumber) -> Map.entry(
                        resultSet.getString("transaction_id"),
                        resultSet.getString("notify_status")))
                .forEach(entry -> statusByTransactionId.put(entry.getKey(), entry.getValue()));
        rows.forEach(row -> row.setMerchantNotificationStatus(
                statusByTransactionId.get(row.getTransactionId())));
    }

    /**
     * 按生命周期操作号批量补齐主单 3DS 标识。
     */
    private void enrichOrderThreeDs(List<TransactionOrderResponse> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Set<String> threeDsOperationIds = findThreeDsOperationIds(rows.stream()
                .map(TransactionOrderResponse::getOperationId)
                .filter(StringUtils::hasText)
                .distinct()
                .toList());
        rows.forEach(row -> row.setThreeDsEnabled(threeDsOperationIds.contains(row.getOperationId()) ? 1 : 0));
    }


    /** 查询当前页关联生命周期的完整动作事实，跨页关闭及预占不能遗漏。 */
    private void enrichActionContexts(List<TransactionOperationResponse> rows) {
        List<String> ids = rows.stream().map(TransactionOperationResponse::getOperationId).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("ids", ids)
                .addValue("begin", registeredNodeBegin).addValue("end", exclusiveEnd(LocalDateTime.now()));

        List<TransactionOperationResponse> facts = jdbcTemplate.query("""
                SELECT %s FROM transaction_operation o
                WHERE o.operation_id IN (:ids) AND o.transaction_date_time >= :begin AND o.transaction_date_time < :end
                  AND o.deleted = 0
                """.formatted(OPERATION_QUERY_COLUMNS), params, operationMapper(false));
        com.scott.payment.admin.application.transaction.ConsoleTransactionPolicy.enrich(rows, facts);
    }

    /**
     * 按生命周期操作号批量补齐动作单 3DS 标识。
     */
    private void enrichOperationThreeDs(List<TransactionOperationResponse> rows) {
        Set<String> threeDsOperationIds = findThreeDsOperationIds(rows.stream()
                .map(TransactionOperationResponse::getOperationId)
                .filter(StringUtils::hasText)
                .distinct()
                .toList());
        rows.forEach(row -> row.setThreeDsEnabled(threeDsOperationIds.contains(row.getOperationId()) ? 1 : 0));
    }

    /**
     * 优先读取平台支付方式 3DS 快照，并回退 Hosted Checkout 尝试记录。
     * 查询以当前页操作号和已登记分片范围为界，不逐条查询交易。
     */
    private Set<String> findThreeDsOperationIds(List<String> operationIds) {
        if (operationIds == null || operationIds.isEmpty()) {
            return Set.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("operationIds", operationIds)
                .addValue("registeredNodeBegin", registeredNodeBegin)
                .addValue("registeredNodeEnd", exclusiveEnd(LocalDateTime.now()));
        Set<String> result = new HashSet<>(jdbcTemplate.queryForList("""
                SELECT DISTINCT p.operation_id
                FROM transaction_payment_method_info p
                WHERE p.operation_id IN (:operationIds)
                  AND p.transaction_date_time >= :registeredNodeBegin
                  AND p.transaction_date_time < :registeredNodeEnd
                  AND NULLIF(TRIM(p.three_ds_indicator), '') IS NOT NULL
                """, params, String.class));
        if (result.size() < operationIds.size()) {
            result.addAll(jdbcTemplate.queryForList("""
                    SELECT DISTINCT operation_id
                    FROM payment_checkout_attempt
                    WHERE operation_id IN (:operationIds)
                      AND three_ds_required = 1
                      AND deleted = 0
                    """, new MapSqlParameterSource("operationIds", operationIds), String.class));
        }
        return result;
    }

    /**
     * 批量识别历史收银台交易，避免为每条动作单单独查询。
     */
    private void enrichAccessTypes(List<TransactionOperationResponse> rows) {
        List<String> unresolvedTransactionIds = rows.stream()
                .filter(row -> !ACCESS_TYPE_HOSTED_CHECKOUT.equals(row.getAccessType()))
                .map(TransactionOperationResponse::getTransactionId)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        if (unresolvedTransactionIds.isEmpty()) {
            return;
        }
        Set<String> hostedTransactionIds = new HashSet<>(jdbcTemplate.queryForList("""
                SELECT DISTINCT transaction_id
                FROM payment_checkout_attempt
                WHERE transaction_id IN (:transactionIds)
                  AND deleted = 0
                """, new MapSqlParameterSource("transactionIds", unresolvedTransactionIds), String.class));
        for (TransactionOperationResponse row : rows) {
            if (hostedTransactionIds.contains(row.getTransactionId())) {
                row.setAccessType(ACCESS_TYPE_HOSTED_CHECKOUT);
            } else if (!StringUtils.hasText(row.getAccessType())) {
                row.setAccessType(ACCESS_TYPE_DIRECT_API);
            }
        }
    }

    /**
     * 按标签币种汇总交易操作。标签金额是商户看到的原始金额，不能在 DCC/EDC 场景下
     * 使用交易币种、交易金额或交易币种辅币位替代。
     */
    private TransactionOperationSummaryResponse operationSummary(TransactionPageQuery query) {
        SummaryAccumulator accumulator = new SummaryAccumulator();
        jdbcTemplate.query("""
                    SELECT o.transaction_status AS transaction_status,
                           COALESCE(NULLIF(TRIM(o.label_currency), ''), 'UNKNOWN') AS currency,
                           COUNT(1) AS count,
                           COALESCE(SUM(COALESCE(o.label_amount, 0)), 0) AS amount
                    FROM %s o
                    WHERE o.deleted = 0
                    %s
                    GROUP BY o.transaction_status, COALESCE(NULLIF(TRIM(o.label_currency), ''), 'UNKNOWN')
                    ORDER BY currency ASC
                    """.formatted(TRANSACTION_OPERATION_TABLE,
                    operationWhereSql(query, TRANSACTION_PAYMENT_METHOD_INFO_TABLE)),
                    operationParams(query), summaryMapper())
                    .forEach(accumulator::addAmount);
        jdbcTemplate.query("""
                    SELECT COALESCE(p.payment_method, 'UNKNOWN') AS payment_method,
                           p.payment_brand AS payment_brand,
                           COALESCE(NULLIF(TRIM(o.label_currency), ''), 'UNKNOWN') AS currency,
                           COUNT(1) AS count,
                           COALESCE(SUM(COALESCE(o.label_amount, 0)), 0) AS amount
                    FROM %s o
                    LEFT JOIN %s p ON p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time
                    WHERE o.deleted = 0
                    %s
                    GROUP BY COALESCE(p.payment_method, 'UNKNOWN'), p.payment_brand,
                             COALESCE(NULLIF(TRIM(o.label_currency), ''), 'UNKNOWN')
                    ORDER BY payment_method ASC, payment_brand ASC, currency ASC
                    """.formatted(
                    TRANSACTION_OPERATION_TABLE,
                    TRANSACTION_PAYMENT_METHOD_INFO_TABLE,
                    operationWhereSql(query, TRANSACTION_PAYMENT_METHOD_INFO_TABLE)),
                    operationParams(query), summaryMapper())
                    .forEach(accumulator::addPayment);
        return accumulator.toResponse();
    }

    /**
     * 将交易订单转换为管理端摘要。
     */
    private TransactionOrderSummaryResponse orderSummary(TransactionPageQuery query) {
        OrderSummaryAccumulator accumulator = new OrderSummaryAccumulator();
        jdbcTemplate.query("""
                SELECT COALESCE(transaction_currency, 'UNKNOWN') AS currency,
                       currency_exponent,
                       COUNT(1) AS total_count,
                       COALESCE(SUM(CASE WHEN transaction_status = 'SUCCESS' THEN 1 ELSE 0 END), 0) AS success_count,
                       COALESCE(SUM(CASE WHEN transaction_status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed_count,
                       COALESCE(SUM(CASE WHEN transaction_status IN ('PENDING', 'PROCESSING') THEN 1 ELSE 0 END), 0) AS processing_count,
                       COALESCE(SUM(CASE WHEN captured_amount > 0 THEN 1 ELSE 0 END), 0) AS captured_count,
                       COALESCE(SUM(transaction_amount), 0) AS total_amount,
                       COALESCE(SUM(CASE WHEN transaction_status = 'SUCCESS' THEN transaction_amount ELSE 0 END), 0) AS success_amount,
                       COALESCE(SUM(CASE WHEN captured_amount > 0 THEN captured_amount ELSE 0 END), 0) AS captured_amount,
                       COALESCE(SUM(CASE WHEN transaction_status = 'FAILED' THEN transaction_amount ELSE 0 END), 0) AS failed_amount
                FROM %s
                WHERE deleted = 0
                %s
                GROUP BY COALESCE(transaction_currency, 'UNKNOWN'), currency_exponent
                ORDER BY currency ASC
                """.formatted(TRANSACTION_ORDER_TABLE, orderWhereSql(query)),
                orderParams(query),
                (rs, rowNum) -> new OrderSummaryRow(
                        rs.getString("currency"),
                        nullableInt(rs, "currency_exponent"),
                        rs.getLong("total_count"),
                        rs.getLong("success_count"),
                        rs.getLong("failed_count"),
                        rs.getLong("processing_count"),
                        rs.getLong("captured_count"),
                        rs.getBigDecimal("total_amount"),
                        rs.getBigDecimal("success_amount"),
                        rs.getBigDecimal("captured_amount"),
                        rs.getBigDecimal("failed_amount")))
                .forEach(accumulator::add);
        return accumulator.toResponse();
    }

    /**
     * 构建交易订单查询条件 SQL。
     */
    private String orderWhereSql(TransactionPageQuery query) {
        StringBuilder sql = new StringBuilder(" AND transaction_date_time >= :beginTime AND transaction_date_time < :endTime");
        append(sql, query.getMerchantId(), "AND merchant_id = :merchantId");
        append(sql, query.getMerchantOrderNo(), "AND merchant_order_no = :merchantOrderNo");
        append(sql, query.getTransactionId(), "AND (root_transaction_id = :transactionId OR latest_transaction_id = :transactionId)");
        append(sql, query.getTransactionType(), "AND transaction_type = :transactionType");
        append(sql, query.getTransactionStatus(), "AND transaction_status = :transactionStatus");
        append(sql, query.getChannelCode(), "AND channel_code = :channelCode");
        append(sql, query.getPaymentMethod(), "AND payment_method = :paymentMethod");
        append(sql, query.getPaymentBrand(), "AND payment_brand = :paymentBrand");
        append(sql, query.getChannelOrderNo(), "AND channel_order_no = :channelOrderNo");
        append(sql, query.getChannelMatchStatus(), "AND channel_match_status = :channelMatchStatus");
        append(sql, query.getReconciliationStatus(), "AND reconciliation_status = :reconciliationStatus");
        append(sql, query.getSettlementStatus(), "AND settlement_status = :settlementStatus");
        return sql.toString();
    }

    /**
     * 在普通交易筛选后追加冻结商户集合，显式商户筛选已在入口校验归属。
     */
    private String orderWhereSql(TransactionPageQuery query, AdminMerchantDataScope scope) {
        StringBuilder sql = new StringBuilder(orderWhereSql(query));
        if (!scope.allMerchants() && !StringUtils.hasText(query.getMerchantId())) {
            sql.append(" AND merchant_id IN (:scopeMerchantIds)");
        }
        return sql.toString();
    }

    /**
     * 构建交易动作查询条件 SQL。
     */
    private String operationWhereSql(TransactionPageQuery query, String paymentTable) {
        StringBuilder sql = new StringBuilder(" AND o.transaction_date_time >= :beginTime AND o.transaction_date_time < :endTime");
        append(sql, query.getMerchantId(), "AND o.merchant_id = :merchantId");
        append(sql, query.getMerchantOrderNo(), "AND o.merchant_order_no = :merchantOrderNo");
        append(sql, query.getTransactionId(), "AND o.transaction_id = :transactionId");
        append(sql, query.getSourceTransactionId(), "AND o.source_transaction_id = :sourceTransactionId");
        append(sql, query.getTransactionType(), "AND o.transaction_type = :transactionType");
        append(sql, query.getTransactionStatus(), "AND o.transaction_status = :transactionStatus");
        append(sql, query.getChannelCode(), "AND o.channel_code = :channelCode");
        append(sql, query.getChannelOrderNo(), """
                AND (o.channel_order_no = :channelOrderNo
                     OR (o.channel_code = 'SCOTT_CHANNEL_A' AND o.transaction_type = 'PAYMENT'
                         AND (o.channel_order_no = o.transaction_id OR o.channel_order_no LIKE 'DEV-IW-%')
                         AND o.channel_transaction_id LIKE 'CMT%'
                         AND o.channel_transaction_id = :channelOrderNo))
                """);
        append(sql, query.getChannelResponseCode(), "AND o.channel_response_code = :channelResponseCode");
        append(sql, query.getAuthCode(), "AND o.auth_code = :authCode");
        append(sql, query.getAcquirerReferenceNo(), "AND o.acquirer_reference_no = :acquirerReferenceNo");
        append(sql, query.getChannelMatchStatus(), "AND o.channel_match_status = :channelMatchStatus");
        append(sql, query.getReconciliationStatus(), "AND o.reconciliation_status = :reconciliationStatus");
        append(sql, query.getSettlementStatus(), "AND o.settlement_status = :settlementStatus");
        if (StringUtils.hasText(query.getPaymentMethod())) {
            sql.append(" AND EXISTS (SELECT 1 FROM ").append(paymentTable)
                    .append(" p WHERE p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time AND p.payment_method = :paymentMethod)");
        }
        if (StringUtils.hasText(query.getPaymentBrand())) {
            sql.append(" AND EXISTS (SELECT 1 FROM ").append(paymentTable)
                    .append(" p WHERE p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time AND p.payment_brand = :paymentBrand)");
        }
        if (StringUtils.hasText(query.getCardBin())) {
            sql.append(" AND EXISTS (SELECT 1 FROM ").append(paymentTable)
                    .append(" p WHERE p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time AND p.card_bin LIKE :cardBinLike)");
        }
        return sql.toString();
    }

    /**
     * 在普通交易操作筛选后追加冻结商户集合，显式商户筛选已在入口校验归属。
     */
    private String operationWhereSql(TransactionPageQuery query,
                                     String paymentTable,
                                     AdminMerchantDataScope scope) {
        StringBuilder sql = new StringBuilder(operationWhereSql(query, paymentTable));
        if (!scope.allMerchants() && !StringUtils.hasText(query.getMerchantId())) {
            sql.append(" AND o.merchant_id IN (:scopeMerchantIds)");
        }
        return sql.toString();
    }

    /**
     * 构建渠道交互日志查询条件 SQL。
     */
    private String channelLogWhereSql(ChannelLogQuery query) {
        StringBuilder sql = new StringBuilder();
        append(sql, query.getChannelCode(), "AND l.channel_code = :channelCode");
        append(sql, query.getTransactionId(), "AND l.transaction_id = :transactionId");
        append(sql, query.getChannelOrderNo(), "AND COALESCE(r.channel_order_no, o.channel_order_no) = :channelOrderNo");
        append(sql, query.getRequestStatus(), "AND r.request_status = :requestStatus");
        if (StringUtils.hasText(query.getInteractionType())) {
            if ("REQUEST".equals(query.getInteractionType()) || "RESPONSE".equals(query.getInteractionType())) {
                sql.append(" AND l.interaction_type IN (:interactionType, 'REQUEST_RESPONSE')");
            } else {
                sql.append(" AND l.interaction_type = :interactionType");
            }
        }
        return sql.toString();
    }

    /**
     * 构建渠道回调查询条件 SQL。
     */
    private String channelCallbackWhereSql(ChannelCallbackQuery query) {
        StringBuilder sql = new StringBuilder(" AND transaction_date_time >= :beginTime AND transaction_date_time < :endTime");
        append(sql, query.getChannelCode(), "AND channel_code = :channelCode");
        append(sql, query.getTransactionId(), "AND transaction_id = :transactionId");
        append(sql, query.getChannelOrderNo(), """
                AND (channel_order_no = :channelOrderNo
                     OR (channel_code = 'SCOTT_CHANNEL_A'
                         AND (channel_order_no = transaction_id OR channel_order_no LIKE 'DEV-IW-%')
                         AND channel_transaction_id LIKE 'CMT%' AND channel_transaction_id = :channelOrderNo))
                """);
        append(sql, query.getChannelTransactionId(), "AND channel_transaction_id = :channelTransactionId");
        append(sql, query.getCallbackStatus(), "AND callback_status = :callbackStatus");
        return sql.toString();
    }

    /**
     * 构建商户通知查询条件 SQL。
     */
    private String merchantNotificationWhereSql(MerchantNotificationQuery query) {
        StringBuilder sql = new StringBuilder(" AND transaction_date_time >= :beginTime AND transaction_date_time < :endTime");
        append(sql, query.getMerchantId(), "AND merchant_id = :merchantId");
        append(sql, query.getTransactionId(), "AND transaction_id = :transactionId");
        append(sql, query.getNotifyStatus(), "AND notify_status = :notifyStatus");
        return sql.toString();
    }

    /**
     * 在普通商户通知筛选后追加冻结商户集合，显式商户筛选已在入口校验归属。
     */
    private String merchantNotificationWhereSql(MerchantNotificationQuery query,
                                                AdminMerchantDataScope scope) {
        StringBuilder sql = new StringBuilder(merchantNotificationWhereSql(query));
        if (!scope.allMerchants() && !StringUtils.hasText(query.getMerchantId())) {
            sql.append(" AND merchant_id IN (:scopeMerchantIds)");
        }
        return sql.toString();
    }

    /**
     * 向当前构建结果追加非空字段。
     */
    private void append(StringBuilder sql, String value, String fragment) {
        if (StringUtils.hasText(value)) {
            sql.append(' ').append(fragment);
        }
    }

    /**
     * 构建交易订单查询参数。
     */
    private MapSqlParameterSource orderParams(TransactionPageQuery query) {
        return baseParams(query.getBeginTime(), query.getEndTime())
                .addValue("merchantId", query.getMerchantId())
                .addValue("merchantOrderNo", query.getMerchantOrderNo())
                .addValue("transactionId", query.getTransactionId())
                .addValue("transactionType", query.getTransactionType())
                .addValue("transactionStatus", query.getTransactionStatus())
                .addValue("channelCode", query.getChannelCode())
                .addValue("paymentMethod", query.getPaymentMethod())
                .addValue("paymentBrand", query.getPaymentBrand())
                .addValue("channelOrderNo", query.getChannelOrderNo())
                .addValue("channelMatchStatus", query.getChannelMatchStatus())
                .addValue("reconciliationStatus", query.getReconciliationStatus())
                .addValue("settlementStatus", query.getSettlementStatus());
    }

    /**
     * 构建包含冻结商户集合的交易主单查询参数。
     */
    private MapSqlParameterSource orderParams(TransactionPageQuery query, AdminMerchantDataScope scope) {
        return orderParams(query).addValue("scopeMerchantIds", scope.merchantIds());
    }

    /**
     * 校验异步导出的商户范围对象必须存在。
     */
    private AdminMerchantDataScope requireExportScope(AdminMerchantDataScope scope) {
        if (scope == null) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID, "merchant data scope is required");
        }
        return scope;
    }

    /**
     * 有限范围下显式商户筛选必须属于冻结集合。
     */
    private boolean scopeAllowsMerchantFilter(String merchantId, AdminMerchantDataScope scope) {
        return scope.allMerchants() || !StringUtils.hasText(merchantId)
                || scope.merchantIds().contains(merchantId.trim());
    }

    /**
     * 构建交易动作查询参数。
     */
    private MapSqlParameterSource operationParams(TransactionPageQuery query) {
        return orderParams(query)
                .addValue("sourceTransactionId", query.getSourceTransactionId())
                .addValue("channelResponseCode", query.getChannelResponseCode())
                .addValue("authCode", query.getAuthCode())
                .addValue("acquirerReferenceNo", query.getAcquirerReferenceNo())
                .addValue("cardBinLike", StringUtils.hasText(query.getCardBin()) ? query.getCardBin() + "%" : null);
    }

    /**
     * 构建包含冻结商户集合的交易操作查询参数。
     */
    private MapSqlParameterSource operationParams(TransactionPageQuery query, AdminMerchantDataScope scope) {
        return operationParams(query).addValue("scopeMerchantIds", scope.merchantIds());
    }

    /**
     * 构建渠道交互日志查询参数。
     */
    private MapSqlParameterSource channelLogParams(ChannelLogQuery query) {
        return baseParams(query.getBeginTime(), query.getEndTime())
                .addValue("channelCode", query.getChannelCode())
                .addValue("transactionId", query.getTransactionId())
                .addValue("channelOrderNo", query.getChannelOrderNo())
                .addValue("requestStatus", query.getRequestStatus())
                .addValue("interactionType", query.getInteractionType());
    }

    /**
     * 构建渠道回调查询参数。
     */
    private MapSqlParameterSource channelCallbackParams(ChannelCallbackQuery query) {
        return baseParams(query.getBeginTime(), query.getEndTime())
                .addValue("channelCode", query.getChannelCode())
                .addValue("transactionId", query.getTransactionId())
                .addValue("channelOrderNo", query.getChannelOrderNo())
                .addValue("channelTransactionId", query.getChannelTransactionId())
                .addValue("callbackStatus", query.getCallbackStatus());
    }

    /**
     * 构建商户通知查询参数。
     */
    private MapSqlParameterSource merchantNotificationParams(MerchantNotificationQuery query) {
        return baseParams(query.getBeginTime(), query.getEndTime())
                .addValue("merchantId", query.getMerchantId())
                .addValue("transactionId", query.getTransactionId())
                .addValue("notifyStatus", query.getNotifyStatus());
    }

    /**
     * 构建包含冻结商户集合的商户通知查询参数。
     */
    private MapSqlParameterSource merchantNotificationParams(
            MerchantNotificationQuery query, AdminMerchantDataScope scope) {
        return merchantNotificationParams(query).addValue("scopeMerchantIds", scope.merchantIds());
    }

    /**
     * 构建交易查询基础 SQL 参数。
     */
    private MapSqlParameterSource baseParams(LocalDateTime beginTime, LocalDateTime endTime) {
        return new MapSqlParameterSource().addValue("beginTime", beginTime).addValue("endTime", exclusiveEnd(endTime));
    }

    /**
     * 规范化输入值。
     */
    private TransactionPageQuery normalize(TransactionPageQuery query) {
        TransactionPageQuery safeQuery = query == null ? new TransactionPageQuery() : query;
        fillDefaultTimeRange(safeQuery);
        normalizeMerchantResponseCode(safeQuery);
        return applyResultRowBudget(safeQuery);
    }

    /**
     * 规范化输入值。
     */
    private ChannelLogQuery normalize(ChannelLogQuery query) {
        ChannelLogQuery safeQuery = query == null ? new ChannelLogQuery() : query;
        QueryTimeRange range = normalizeQueryTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime(), safeQuery.getQueryTimeZone());
        safeQuery.setBeginTime(range.beginTime());
        safeQuery.setEndTime(range.endTime());
        safeQuery.setQueryTimeZone(range.queryTimeZone());
        return applyResultRowBudget(safeQuery);
    }

    /**
     * 规范化输入值。
     */
    private ChannelCallbackQuery normalize(ChannelCallbackQuery query) {
        ChannelCallbackQuery safeQuery = query == null ? new ChannelCallbackQuery() : query;
        QueryTimeRange range = normalizeQueryTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime(), safeQuery.getQueryTimeZone());
        safeQuery.setBeginTime(range.beginTime());
        safeQuery.setEndTime(range.endTime());
        safeQuery.setQueryTimeZone(range.queryTimeZone());
        return applyResultRowBudget(safeQuery);
    }

    /**
     * 规范化输入值。
     */
    private MerchantNotificationQuery normalize(MerchantNotificationQuery query) {
        MerchantNotificationQuery safeQuery = query == null ? new MerchantNotificationQuery() : query;
        QueryTimeRange range = normalizeQueryTimeRange(safeQuery.getBeginTime(), safeQuery.getEndTime(), safeQuery.getQueryTimeZone());
        safeQuery.setBeginTime(range.beginTime());
        safeQuery.setEndTime(range.endTime());
        safeQuery.setQueryTimeZone(range.queryTimeZone());
        return applyResultRowBudget(safeQuery);
    }

    /**
     * 将所有管理端交易分页请求收敛到版本化规则声明的单次结果行数上限。
     */
    private <T extends PageRequest> T applyResultRowBudget(T query) {
        query.setPageSize((int) Math.min(query.safePageSize(), maxResultRows));
        return query;
    }

    /**
     * 规范化交易查询时间范围并回填存储时区值。
     */
    private void fillDefaultTimeRange(TransactionPageQuery query) {
        QueryTimeRange range = normalizeQueryTimeRange(query.getBeginTime(), query.getEndTime(), query.getQueryTimeZone());
        query.setBeginTime(range.beginTime());
        query.setEndTime(range.endTime());
        query.setQueryTimeZone(range.queryTimeZone());
    }

    /**
     * 将管理端查询时间转换到交易存储时区并限制在有效节点范围内。
     */
    private QueryTimeRange normalizeQueryTimeRange(LocalDateTime beginTime, LocalDateTime endTime, String queryTimeZone) {
        ZoneId queryZone = resolveQueryZone(queryTimeZone);
        LocalDateTime safeEnd = endTime == null ? LocalDateTime.now(queryZone) : endTime;
        LocalDateTime safeBegin = beginTime == null ? safeEnd.minusDays(30) : beginTime;
        if (safeBegin.isAfter(safeEnd)) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID, "beginTime must not be after endTime");
        }
        ZoneId storageZone = ZoneId.of(DEFAULT_QUERY_TIME_ZONE);
        LocalDateTime storageBegin = convertBetweenZones(safeBegin, queryZone, storageZone);
        LocalDateTime storageEnd = convertBetweenZones(safeEnd, queryZone, storageZone);
        LocalDateTime currentStorageTime = LocalDateTime.now(storageZone);
        return new QueryTimeRange(storageBegin.isBefore(registeredNodeBegin) ? registeredNodeBegin : storageBegin,
                storageEnd.isAfter(currentStorageTime) ? currentStorageTime : storageEnd,
                queryZone.getId());
    }

    /**
     * 判断规范化后的查询时间范围是否为空。
     */
    private boolean isEmptyTimeRange(LocalDateTime beginTime, LocalDateTime endTime) {
        return beginTime != null && endTime != null && beginTime.isAfter(endTime);
    }

    /**
     * 构建保持分页参数的空分页结果。
     */
    private <T> PageResult<T> emptyPage(PageRequest query) {
        return PageResult.of(0L, query.safePageNo(), query.safePageSize(), List.of());
    }

    /**
     * 解析管理端查询时区，空值使用默认时区，非法时区返回参数错误。
     *
     * @param queryTimeZone IANA 时区或受支持的 UTC/GMT 偏移写法
     * @return 已校验的时区
     */
    private ZoneId resolveQueryZone(String queryTimeZone) {
        String zone = StringUtils.hasText(queryTimeZone) ? queryTimeZone.trim() : DEFAULT_QUERY_TIME_ZONE;
        try {
            return ZoneId.of(normalizeZoneId(zone));
        } catch (DateTimeException exception) {
            throw new ApiException(ApiResultEnum.PARAM_INVALID, "queryTimeZone is invalid");
        }
    }

    /**
     * 规范化并校验时区标识。
     */
    private String normalizeZoneId(String zone) {
        String normalized = zone == null ? DEFAULT_QUERY_TIME_ZONE : zone.trim();
        String upper = normalized.toUpperCase(Locale.ROOT);
        if ("UTC".equals(upper) || "GMT".equals(upper)) {
            return upper;
        }
        if (upper.startsWith("UTC+") || upper.startsWith("UTC-") || upper.startsWith("GMT+") || upper.startsWith("GMT-")) {
            String prefix = upper.substring(0, 3);
            String offset = upper.substring(3);
            if (offset.matches("[+-]\\d{1,2}")) {
                return prefix + String.format("%+03d:00", Integer.parseInt(offset));
            }
            if (offset.matches("[+-]\\d{1,2}:\\d{2}")) {
                String[] parts = offset.substring(1).split(":");
                return prefix + offset.charAt(0) + String.format("%02d:%s", Integer.parseInt(parts[0]), parts[1]);
            }
        }
        return normalized;
    }

    /**
     * 在保持同一时间点的前提下将本地时间从源时区换算到目标时区。
     *
     * @param sourceTime 源时区本地时间
     * @param sourceZone 源时区
     * @param targetZone 目标时区
     * @return 目标时区本地时间
     */
    private LocalDateTime convertBetweenZones(LocalDateTime sourceTime, ZoneId sourceZone, ZoneId targetZone) {
        ZonedDateTime source = sourceTime.atZone(sourceZone);
        return source.withZoneSameInstant(targetZone).toLocalDateTime();
    }

    /**
     * 规范化商户响应编码。
     */
    private void normalizeMerchantResponseCode(TransactionPageQuery query) {
        if (!StringUtils.hasText(query.getMerchantResponseCode())) {
            return;
        }
        String mappedStatus = resolveStatusByMerchantResponseCode(query.getMerchantResponseCode());
        if (!StringUtils.hasText(mappedStatus)) {
            query.setTransactionStatus("__NO_MATCH__");
            return;
        }
        if (StringUtils.hasText(query.getTransactionStatus()) && !Objects.equals(query.getTransactionStatus(), mappedStatus)) {
            query.setTransactionStatus("__NO_MATCH__");
            return;
        }
        query.setTransactionStatus(mappedStatus);
    }

    /**
     * 将受支持的商户响应编码映射为平台交易状态筛选值。
     */
    private String resolveStatusByMerchantResponseCode(String code) {
        if (!StringUtils.hasText(code)) {
            return null;
        }
        String safeCode = code.trim();
        if (OpenApiResultCode.TRANSACTION_SUCCESS.getCode().equalsIgnoreCase(safeCode)
                || ApiResultEnum.PAYMENT_SUCCESS.getCode().equalsIgnoreCase(safeCode)
                || ApiResultEnum.SUCCESS.getCode().equalsIgnoreCase(safeCode)) {
            return "SUCCESS";
        }
        if (OpenApiResultCode.TRANSACTION_FAILED.getCode().equalsIgnoreCase(safeCode)
                || ApiResultEnum.PAYMENT_REJECTED.getCode().equalsIgnoreCase(safeCode)
                || ApiResultEnum.PAYMENT_REJECTED_BY_ISSUER.getCode().equalsIgnoreCase(safeCode)) {
            return "FAILED";
        }
        if (OpenApiResultCode.TRANSACTION_PENDING.getCode().equalsIgnoreCase(safeCode)
                || ApiResultEnum.PENDING.getCode().equalsIgnoreCase(safeCode)) {
            return "PENDING";
        }
        if (OpenApiResultCode.TRANSACTION_PROCESSING.getCode().equalsIgnoreCase(safeCode)
                || ApiResultEnum.PROCESSING.getCode().equalsIgnoreCase(safeCode)) {
            return "PROCESSING";
        }
        return null;
    }

    /**
     * 创建订单映射器。
     */
    private RowMapper<TransactionOrderResponse> orderMapper() {
        return (rs, rowNum) -> {
            TransactionOrderResponse row = new TransactionOrderResponse();
            row.setOperationId(rs.getString("operation_id"));
            row.setRootTransactionId(rs.getString("root_transaction_id"));
            row.setLatestTransactionId(rs.getString("latest_transaction_id"));
            row.setMerchantId(rs.getString("merchant_id"));
            row.setMerchantOrderNo(rs.getString("merchant_order_no"));
            row.setMerchantOrderId(rs.getString("merchant_order_id"));
            row.setMerchantWebsite(getStringIfExists(rs, "merchant_website"));
            row.setPaymentMethod(rs.getString("payment_method"));
            row.setPaymentBrand(rs.getString("payment_brand"));
            row.setTransactionType(rs.getString("transaction_type"));
            row.setTransactionStatus(rs.getString("transaction_status"));
            row.setLifecycleStatus(rs.getString("transaction_status"));
            row.setLifecycleStatusMessage(rs.getString("transaction_status"));
            row.setProcessStage(rs.getString("process_stage"));
            row.setLabelCurrency(rs.getString("label_currency"));
            row.setLabelAmount(rs.getBigDecimal("label_amount"));
            row.setLabelCurrencyExponent(nullableInt(rs, "label_currency_exponent"));
            row.setTransactionCurrency(rs.getString("transaction_currency"));
            row.setTransactionAmount(rs.getBigDecimal("transaction_amount"));
            row.setCurrentAmount(rs.getBigDecimal("transaction_amount"));
            row.setCurrentCurrency(rs.getString("transaction_currency"));
            row.setCurrencyExponent(nullableInt(rs, "currency_exponent"));
            row.setTransactionRate(defaultRate(rs.getBigDecimal("transaction_rate")));
            row.setThreeDsEnabled(0);
            row.setDccEnabled(nullableInt(rs, "dcc_enabled"));
            row.setEdcEnabled(nullableInt(rs, "edc_enabled"));
            applyAudienceProjection(row, projectResult(rs, row.getTransactionStatus()), Map.of());
            row.setLabelAuthorizedAmount(rs.getBigDecimal("label_authorized_amount"));
            row.setLabelCapturedAmount(rs.getBigDecimal("label_captured_amount"));
            row.setLabelRefundedAmount(rs.getBigDecimal("label_refunded_amount"));
            row.setLabelAvailableCaptureAmount(rs.getBigDecimal("label_available_capture_amount"));
            row.setLabelAvailableRefundAmount(rs.getBigDecimal("label_available_refund_amount"));
            row.setAuthorizedAmount(rs.getBigDecimal("authorized_amount"));
            row.setCapturedAmount(rs.getBigDecimal("captured_amount"));
            row.setRefundedAmount(rs.getBigDecimal("refunded_amount"));
            row.setAvailableCaptureAmount(rs.getBigDecimal("available_capture_amount"));
            row.setAvailableRefundAmount(rs.getBigDecimal("available_refund_amount"));
            row.setSettlementCurrency(rs.getString("settlement_currency"));
            row.setSettlementAmount(rs.getBigDecimal("settlement_amount"));
            row.setSettlementRate(rs.getBigDecimal("settlement_rate"));
            row.setSettlementDate(rs.getObject("settlement_date", java.time.LocalDate.class));
            row.setSettlementBatchNo(rs.getString("settlement_batch_no"));
            row.setSettlementTransactionId(rs.getString("settlement_transaction_id"));
            row.setSettlementTransactionDateTime(localDateTime(rs, "settlement_transaction_date_time"));
            row.setSettlementStatus(rs.getString("settlement_status"));
            row.setReconciliationStatus(rs.getString("reconciliation_status"));
            row.setAccountingStatus(rs.getString("accounting_status"));
            row.setChannelMatchStatus(rs.getString("channel_match_status"));
            row.setChannelCode(rs.getString("channel_code"));
            row.setChannelOrderNo(rs.getString("channel_order_no"));
            row.setTransactionDateTime(localDateTime(rs, "transaction_date_time"));
            row.setRootTransactionDateTime(row.getTransactionDateTime());
            row.setTransactionTimeZone(rs.getString("transaction_time_zone"));
            return row;
        };
    }

    /**
     * 创建动作映射器。
     */
    private RowMapper<TransactionOperationResponse> operationMapper(boolean joinedPaymentInfo) {
        return (rs, rowNum) -> {
            TransactionOperationResponse row = new TransactionOperationResponse();
            row.setOperationId(rs.getString("operation_id"));
            row.setTransactionId(rs.getString("transaction_id"));
            row.setSourceTransactionId(rs.getString("source_transaction_id"));
            row.setMerchantId(rs.getString("merchant_id"));
            row.setMerchantOrderNo(rs.getString("merchant_order_no"));
            row.setMerchantOrderId(rs.getString("merchant_order_id"));
            row.setOperationSequence(nullableInt(rs, "operation_sequence"));
            row.setTransactionType(rs.getString("transaction_type"));
            row.setTransactionStatus(rs.getString("transaction_status"));
            row.setProcessStage(rs.getString("process_stage"));
            row.setLabelCurrency(rs.getString("label_currency"));
            row.setLabelAmount(rs.getBigDecimal("label_amount"));
            row.setLabelCurrencyExponent(nullableInt(rs, "label_currency_exponent"));
            row.setTransactionCurrency(rs.getString("transaction_currency"));
            row.setTransactionAmount(rs.getBigDecimal("transaction_amount"));
            row.setCurrencyExponent(nullableInt(rs, "currency_exponent"));
            row.setTransactionRate(defaultRate(rs.getBigDecimal("transaction_rate")));
            row.setThreeDsEnabled(0);
            row.setDccEnabled(nullableInt(rs, "dcc_enabled"));
            row.setEdcEnabled(nullableInt(rs, "edc_enabled"));
            OpenApiTransactionProjection projection = projectResult(rs, row.getTransactionStatus());
            applyAudienceProjection(row, projection, internalDiagnosticParameters(rs));
            row.setPaymentMethod(joinedPaymentInfo ? rs.getString("joined_payment_method") : null);
            row.setPaymentBrand(joinedPaymentInfo ? rs.getString("joined_payment_brand") : null);
            row.setCardBin(joinedPaymentInfo ? rs.getString("joined_card_bin") : null);
            row.setCardNumberMasked(joinedPaymentInfo ? rs.getString("joined_card_number_masked") : null);
            row.setLabelAuthorizedAmount(getBigDecimalIfExists(rs, "lifecycle_label_authorized_amount"));
            row.setLabelCapturedAmount(getBigDecimalIfExists(rs, "lifecycle_label_captured_amount"));
            row.setLabelRefundedAmount(getBigDecimalIfExists(rs, "lifecycle_label_refunded_amount"));
            row.setLabelAvailableCaptureAmount(getBigDecimalIfExists(rs, "lifecycle_label_available_capture_amount"));
            row.setLabelAvailableRefundAmount(getBigDecimalIfExists(rs, "lifecycle_label_available_refund_amount"));
            row.setAuthorizedAmount(getBigDecimalIfExists(rs, "lifecycle_authorized_amount"));
            row.setCapturedAmount(getBigDecimalIfExists(rs, "lifecycle_captured_amount"));
            row.setRefundedAmount(getBigDecimalIfExists(rs, "lifecycle_refunded_amount"));
            row.setAvailableCaptureAmount(getBigDecimalIfExists(rs, "lifecycle_available_capture_amount"));
            row.setAvailableRefundAmount(getBigDecimalIfExists(rs, "lifecycle_available_refund_amount"));
            row.setChannelCode(rs.getString("channel_code"));
            row.setChannelTransactionId(rs.getString("channel_transaction_id"));
            String orderNo = rs.getString("channel_order_no");
            row.setChannelOrderNo("PAYMENT".equals(row.getTransactionType())
                    ? displayScottPayinOrder(row.getChannelCode(), row.getTransactionId(), orderNo, row.getChannelTransactionId())
                    : orderNo);
            row.setChannelResponseCode(rs.getString("channel_response_code"));
            row.setChannelResponseMessage(rs.getString("channel_response_message"));
            row.setAuthCode(rs.getString("auth_code"));
            row.setAcquirerReferenceNo(rs.getString("acquirer_reference_no"));
            row.setSettlementCurrency(rs.getString("settlement_currency"));
            row.setSettlementAmount(rs.getBigDecimal("settlement_amount"));
            row.setSettlementRate(rs.getBigDecimal("settlement_rate"));
            row.setSettlementDate(rs.getObject("settlement_date", java.time.LocalDate.class));
            row.setSettlementBatchNo(rs.getString("settlement_batch_no"));
            row.setSettlementStatus(rs.getString("settlement_status"));
            row.setReconciliationStatus(rs.getString("reconciliation_status"));
            row.setAccountingStatus(rs.getString("accounting_status"));
            row.setChannelMatchStatus(rs.getString("channel_match_status"));
            row.setTransactionDateTime(localDateTime(rs, "transaction_date_time"));
            row.setOperationTime(localDateTime(rs, "operation_time"));
            row.setAccessType(resolveAccessType(getStringIfExists(rs, "request_source")));
            row.setIngressClientIp(getStringIfExists(rs, "ingress_client_ip"));
            return row;
        };
    }

    /**
     * 将支付核心可信请求来源映射为管理端接入类型。
     */
    private String resolveAccessType(String requestSource) {
        return ACCESS_TYPE_HOSTED_CHECKOUT.equalsIgnoreCase(requestSource)
                ? ACCESS_TYPE_HOSTED_CHECKOUT
                : ACCESS_TYPE_DIRECT_API;
    }

    /**
     * 映射交易状态流转历史。
     *
     * @return 状态历史行映射器
     */
    private RowMapper<TransactionStatusHistoryResponse> statusHistoryMapper() {
        return (resultSet, rowNumber) -> {
            TransactionStatusHistoryResponse response = new TransactionStatusHistoryResponse();
            response.setId(resultSet.getString("id"));
            response.setStatusHistoryId(resultSet.getString("status_history_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setStatusObject(resultSet.getString("status_object"));
            response.setFromStatus(resultSet.getString("from_status"));
            response.setToStatus(resultSet.getString("to_status"));
            response.setTriggerType(resultSet.getString("trigger_type"));
            response.setTriggerId(resultSet.getString("trigger_id"));
            response.setTransitionResult(resultSet.getString("transition_result"));
            response.setFailReason(resultSet.getString("fail_reason"));
            response.setVersionBefore(nullableInt(resultSet, "version_before"));
            response.setVersionAfter(nullableInt(resultSet, "version_after"));
            response.setStatusTime(localDateTime(resultSet, "status_time"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            return response;
        };
    }

    /**
     * 映射交易流程事件；事件状态不转换为交易终态。
     *
     * @return 流程事件行映射器
     */
    private RowMapper<TransactionFlowEventResponse> flowEventMapper() {
        return (resultSet, rowNumber) -> {
            TransactionFlowEventResponse response = new TransactionFlowEventResponse();
            response.setId(resultSet.getString("id"));
            response.setFlowEventId(resultSet.getString("flow_event_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setEventType(resultSet.getString("event_type"));
            response.setEventStage(resultSet.getString("event_stage"));
            response.setEventStatus(resultSet.getString("event_status"));
            response.setEventName(resultSet.getString("event_name"));
            response.setEventContent(resultSet.getString("event_content"));
            response.setPreviousStatus(resultSet.getString("previous_status"));
            response.setCurrentStatus(resultSet.getString("current_status"));
            response.setOperatorType(resultSet.getString("operator_type"));
            response.setOperatorId(resultSet.getString("operator_id"));
            response.setReferenceType(resultSet.getString("reference_type"));
            response.setReferenceId(resultSet.getString("reference_id"));
            response.setErrorCode(resultSet.getString("error_code"));
            response.setErrorMessage(resultSet.getString("error_message"));
            response.setEventTime(localDateTime(resultSet, "event_time"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            return response;
        };
    }

    /**
     * 映射交易生命周期金额变动快照。
     *
     * @return 金额变动行映射器
     */
    private RowMapper<TransactionAmountChangeResponse> amountChangeMapper() {
        return (resultSet, rowNumber) -> {
            TransactionAmountChangeResponse response = new TransactionAmountChangeResponse();
            response.setId(resultSet.getString("id"));
            response.setAmountChangeId(resultSet.getString("amount_change_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setSourceTransactionId(resultSet.getString("source_transaction_id"));
            response.setSourceOperationId(resultSet.getString("source_operation_id"));
            response.setChangeType(resultSet.getString("change_type"));
            response.setAmountCurrency(resultSet.getString("amount_currency"));
            response.setChangeAmount(resultSet.getBigDecimal("change_amount"));
            response.setLabelAmountCurrency(resultSet.getString("label_amount_currency"));
            response.setLabelChangeAmount(resultSet.getBigDecimal("label_change_amount"));
            response.setLabelAuthorizedBefore(resultSet.getBigDecimal("label_authorized_before"));
            response.setLabelAuthorizedAfter(resultSet.getBigDecimal("label_authorized_after"));
            response.setLabelCapturedBefore(resultSet.getBigDecimal("label_captured_before"));
            response.setLabelCapturedAfter(resultSet.getBigDecimal("label_captured_after"));
            response.setLabelRefundedBefore(resultSet.getBigDecimal("label_refunded_before"));
            response.setLabelRefundedAfter(resultSet.getBigDecimal("label_refunded_after"));
            response.setLabelAvailableCaptureBefore(resultSet.getBigDecimal("label_available_capture_before"));
            response.setLabelAvailableCaptureAfter(resultSet.getBigDecimal("label_available_capture_after"));
            response.setLabelAvailableRefundBefore(resultSet.getBigDecimal("label_available_refund_before"));
            response.setLabelAvailableRefundAfter(resultSet.getBigDecimal("label_available_refund_after"));
            response.setAuthorizedBefore(resultSet.getBigDecimal("authorized_before"));
            response.setAuthorizedAfter(resultSet.getBigDecimal("authorized_after"));
            response.setCapturedBefore(resultSet.getBigDecimal("captured_before"));
            response.setCapturedAfter(resultSet.getBigDecimal("captured_after"));
            response.setRefundedBefore(resultSet.getBigDecimal("refunded_before"));
            response.setRefundedAfter(resultSet.getBigDecimal("refunded_after"));
            response.setAvailableCaptureBefore(resultSet.getBigDecimal("available_capture_before"));
            response.setAvailableCaptureAfter(resultSet.getBigDecimal("available_capture_after"));
            response.setAvailableRefundBefore(resultSet.getBigDecimal("available_refund_before"));
            response.setAvailableRefundAfter(resultSet.getBigDecimal("available_refund_after"));
            response.setChangeReason(resultSet.getString("change_reason"));
            response.setChangeTime(localDateTime(resultSet, "change_time"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            return response;
        };
    }

    /**
     * 映射渠道请求业务记录和渠道同步响应摘要。
     *
     * @return 渠道请求行映射器
     */
    private RowMapper<ChannelRequestResponse> channelRequestMapper() {
        return (resultSet, rowNumber) -> {
            ChannelRequestResponse response = new ChannelRequestResponse();
            response.setId(resultSet.getString("id"));
            response.setRequestId(resultSet.getString("request_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setChannelId(resultSet.getString("channel_id"));
            response.setChannelCode(resultSet.getString("channel_code"));
            response.setChannelMidConfigId(resultSet.getString("channel_mid_config_id"));
            response.setTransactionType(resultSet.getString("transaction_type"));
            response.setRequestScene(resultSet.getString("request_scene"));
            response.setChannelMatchFlag(nullableBoolean(resultSet, "channel_match_flag"));
            response.setRequestStatus(resultSet.getString("request_status"));
            response.setHttpMethod(resultSet.getString("http_method"));
            response.setRequestUrlMasked(resultSet.getString("request_url_masked"));
            response.setRequestCurrency(resultSet.getString("request_currency"));
            response.setRequestAmount(resultSet.getBigDecimal("request_amount"));
            response.setChannelOrderNo(resultSet.getString("channel_order_no"));
            response.setChannelTransactionId(resultSet.getString("channel_transaction_id"));
            response.setGatewayResult(resultSet.getString("gateway_result"));
            response.setGatewayCode(resultSet.getString("gateway_code"));
            response.setAcquirerCode(resultSet.getString("acquirer_code"));
            response.setAcquirerMessage(resultSet.getString("acquirer_message"));
            response.setChannelStatus(resultSet.getString("channel_status"));
            response.setPlatformSuccess(nullableBoolean(resultSet, "platform_success"));
            response.setPlatformResultCode(resultSet.getString("platform_result_code"));
            response.setPlatformFailReason(resultSet.getString("platform_fail_reason"));
            response.setRequestStartTime(localDateTime(resultSet, "request_start_time"));
            response.setResponseTime(localDateTime(resultSet, "response_time"));
            response.setDurationMillis(nullableInt(resultSet, "duration_millis"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setVersion(nullableInt(resultSet, "version"));
            response.setDeleted(nullableBoolean(resultSet, "deleted"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            response.setUpdateTime(localDateTime(resultSet, "update_time"));
            return response;
        };
    }

    /**
     * 映射管理端渠道交互日志及其关联的渠道请求结果。
     *
     * @return 渠道交互日志行映射器
     */
    private RowMapper<ChannelInteractionLogResponse> channelInteractionLogMapper() {
        return (resultSet, rowNumber) -> {
            ChannelInteractionLogResponse response = new ChannelInteractionLogResponse();
            response.setId(resultSet.getString("id"));
            response.setInteractionLogId(resultSet.getString("interaction_log_id"));
            response.setRequestId(resultSet.getString("request_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setChannelCode(resultSet.getString("channel_code"));
            response.setInteractionType(resultSet.getString("interaction_type"));
            response.setHttpMethod(resultSet.getString("http_method"));
            response.setRequestUrlMasked(resultSet.getString("request_url_masked"));
            response.setHttpStatus(nullableInt(resultSet, "http_status"));
            response.setRequestHeaderJsonMasked(resultSet.getString("request_header_json_masked"));
            response.setRequestBodyJsonMasked(resultSet.getString("request_body_json_masked"));
            response.setResponseHeaderJsonMasked(resultSet.getString("response_header_json_masked"));
            response.setResponseBodyJsonMasked(resultSet.getString("response_body_json_masked"));
            response.setExceptionType(resultSet.getString("exception_type"));
            response.setExceptionMessage(resultSet.getString("exception_message"));
            response.setDurationMillis(nullableInt(resultSet, "duration_millis"));
            response.setTraceId(resultSet.getString("trace_id"));
            response.setInteractionTime(localDateTime(resultSet, "interaction_time"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            response.setTransactionType(resultSet.getString("transaction_type"));
            response.setRequestStatus(resultSet.getString("request_status"));
            response.setGatewayResult(resultSet.getString("gateway_result"));
            response.setGatewayCode(resultSet.getString("gateway_code"));
            response.setAcquirerCode(resultSet.getString("acquirer_code"));
            response.setAcquirerMessage(resultSet.getString("acquirer_message"));
            response.setChannelTradeStatus(resultSet.getString("channel_trade_status"));
            response.setChannelOrderNo(resultSet.getString("channel_order_no"));
            response.setChannelTransactionId(resultSet.getString("channel_transaction_id"));
            response.setPlatformResultCode(resultSet.getString("platform_result_code"));
            response.setPlatformFailReason(resultSet.getString("platform_fail_reason"));
            response.setChannelResponseCode(resultSet.getString("channel_response_code"));
            response.setChannelResponseMessage(resultSet.getString("channel_response_message"));
            return response;
        };
    }

    /** Scott 直连和开发钱包保留请求参考号，交易查询优先显示渠道系统订单号。 */
    private String displayScottPayinOrder(String channelCode, String transactionId, String orderNo, String providerId) {
        if (!"SCOTT_CHANNEL_A".equals(channelCode)) {
            return orderNo;
        }
        if (providerId != null && providerId.startsWith("CMT")
                && (Objects.equals(transactionId, orderNo) || (orderNo != null && orderNo.startsWith("DEV-IW-")))) {
            return providerId;
        }
        return orderNo != null && orderNo.matches("CR[0-9]{21}") ? null : orderNo;
    }

    /**
     * 映射管理端渠道回调处理记录。
     *
     * @return 渠道回调记录行映射器
     */
    private RowMapper<ChannelCallbackResponse> channelCallbackMapper() {
        return (resultSet, rowNumber) -> {
            ChannelCallbackResponse response = new ChannelCallbackResponse();
            response.setId(resultSet.getString("id"));
            response.setCallbackId(resultSet.getString("callback_id"));
            response.setCallbackLogId(resultSet.getString("callback_log_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setChannelCode(resultSet.getString("channel_code"));
            response.setChannelTransactionId(resultSet.getString("channel_transaction_id"));
            response.setChannelOrderNo(displayScottPayinOrder(response.getChannelCode(), response.getTransactionId(),
                    resultSet.getString("channel_order_no"), response.getChannelTransactionId()));
            response.setCallbackType(resultSet.getString("callback_type"));
            response.setChannelEventType(resultSet.getString("channel_event_type"));
            response.setCallbackStatus(resultSet.getString("callback_status"));
            response.setIdempotencyKey(resultSet.getString("idempotency_key"));
            response.setSignatureValid(nullableBoolean(resultSet, "signature_valid"));
            response.setIpAllowed(nullableBoolean(resultSet, "ip_allowed"));
            response.setParsedTransactionStatus(resultSet.getString("parsed_transaction_status"));
            response.setPreviousTransactionStatus(resultSet.getString("previous_transaction_status"));
            response.setTargetTransactionStatus(resultSet.getString("target_transaction_status"));
            response.setProcessResult(resultSet.getString("process_result"));
            response.setFailReason(resultSet.getString("fail_reason"));
            response.setCallbackReceivedTime(localDateTime(resultSet, "callback_received_time"));
            response.setProcessedTime(localDateTime(resultSet, "processed_time"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setVersion(nullableInt(resultSet, "version"));
            response.setDeleted(nullableBoolean(resultSet, "deleted"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            response.setUpdateTime(localDateTime(resultSet, "update_time"));
            return response;
        };
    }

    /**
     * 映射已脱敏的渠道回调原文日志。
     *
     * @return 渠道回调原文日志行映射器
     */
    private RowMapper<ChannelCallbackLogResponse> channelCallbackLogMapper() {
        return (resultSet, rowNumber) -> {
            ChannelCallbackLogResponse response = new ChannelCallbackLogResponse();
            response.setId(resultSet.getString("id"));
            response.setCallbackLogId(resultSet.getString("callback_log_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setChannelCode(resultSet.getString("channel_code"));
            response.setCallbackType(resultSet.getString("callback_type"));
            response.setChannelTransactionId(resultSet.getString("channel_transaction_id"));
            response.setChannelOrderNo(displayScottPayinOrder(response.getChannelCode(), response.getTransactionId(),
                    resultSet.getString("channel_order_no"), response.getChannelTransactionId()));
            response.setRequestUri(resultSet.getString("request_uri"));
            response.setHttpMethod(resultSet.getString("http_method"));
            response.setSourceIp(resultSet.getString("source_ip"));
            response.setRequestHeaderJsonMasked(resultSet.getString("request_header_json_masked"));
            response.setRequestBodyJsonMasked(resultSet.getString("request_body_json_masked"));
            response.setSignatureValid(nullableBoolean(resultSet, "signature_valid"));
            response.setIpAllowed(nullableBoolean(resultSet, "ip_allowed"));
            response.setPlatformResponseCode(resultSet.getString("platform_response_code"));
            response.setPlatformResponseBody(resultSet.getString("platform_response_body"));
            response.setCallbackReceivedTime(localDateTime(resultSet, "callback_received_time"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            return response;
        };
    }

    /**
     * 映射管理端商户通知任务，并确保完整回调地址和明文载荷不进入响应对象。
     *
     * @return 商户通知任务行映射器
     */
    private RowMapper<MerchantNotificationResponse> merchantNotificationMapper() {
        return (resultSet, rowNumber) -> {
            MerchantNotificationResponse response = new MerchantNotificationResponse();
            response.setId(resultSet.getString("id"));
            response.setNotifyId(resultSet.getString("notify_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setMerchantId(resultSet.getString("merchant_id"));
            response.setMerchantOrderNo(resultSet.getString("merchant_order_no"));
            response.setNotifyType(resultSet.getString("notify_type"));
            response.setEventType(resultSet.getString("event_type"));
            response.setNotifyStatus(resultSet.getString("notify_status"));
            response.setNotifyConfigVersion(resultSet.getString("notify_config_version"));
            response.setTargetUrlHash(resultSet.getString("target_url_hash"));
            response.setTargetUrlMasked(resultSet.getString("target_url_masked"));
            response.setPayloadJsonMasked(resultSet.getString("payload_json_masked"));
            response.setSignType(resultSet.getString("sign_type"));
            response.setLastAttemptNo(nullableInt(resultSet, "last_attempt_no"));
            response.setMaxRetryCount(nullableInt(resultSet, "max_retry_count"));
            response.setNextRetryTime(localDateTime(resultSet, "next_retry_time"));
            response.setSuccessTime(localDateTime(resultSet, "success_time"));
            response.setFailReason(resultSet.getString("fail_reason"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setVersion(nullableInt(resultSet, "version"));
            response.setDeleted(nullableBoolean(resultSet, "deleted"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            response.setUpdateTime(localDateTime(resultSet, "update_time"));
            return response;
        };
    }

    /**
     * 映射商户通知单次投递日志，并补齐固定的 HTTP 方法和响应完成时间。
     *
     * @return 商户通知投递日志行映射器
     */
    private RowMapper<MerchantNotificationDeliveryLogResponse> merchantNotificationDeliveryLogMapper() {
        return (resultSet, rowNumber) -> {
            MerchantNotificationDeliveryLogResponse response = new MerchantNotificationDeliveryLogResponse();
            response.setId(resultSet.getString("id"));
            response.setNotifyLogId(resultSet.getString("notify_log_id"));
            response.setNotifyId(resultSet.getString("notify_id"));
            response.setCallbackEventId(resultSet.getString("callback_event_id"));
            response.setDeliveryMode(resultSet.getString("delivery_mode"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setMerchantId(resultSet.getString("merchant_id"));
            response.setAttemptNo(nullableInt(resultSet, "attempt_no"));
            response.setTargetUrlHash(resultSet.getString("target_url_hash"));
            response.setHttpStatus(nullableInt(resultSet, "http_status"));
            response.setRequestHeaderJsonMasked(resultSet.getString("request_header_json_masked"));
            response.setRequestBodyJsonMasked(resultSet.getString("request_body_json_masked"));
            response.setResponseBodyJsonMasked(resultSet.getString("response_body_json_masked"));
            response.setSuccess(nullableBoolean(resultSet, "success"));
            response.setErrorMessage(resultSet.getString("error_message"));
            response.setNotifyTime(localDateTime(resultSet, "notify_time"));
            response.setDurationMillis(nullableInt(resultSet, "duration_millis"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            LocalDateTime responseTime = localDateTime(resultSet, "create_time");
            response.setCreateTime(responseTime);
            response.setHttpMethod("POST");
            response.setResponseTime(responseTime);
            return response;
        };
    }

    /**
     * 映射商户 OpenAPI 请求和响应的脱敏审计日志。
     *
     * @return 商户 OpenAPI 交互日志行映射器
     */
    private RowMapper<MerchantApiInteractionLogResponse> merchantApiInteractionLogMapper() {
        return (resultSet, rowNumber) -> {
            MerchantApiInteractionLogResponse response = new MerchantApiInteractionLogResponse();
            response.setId(resultSet.getString("id"));
            response.setApiLogId(resultSet.getString("api_log_id"));
            response.setRequestId(resultSet.getString("request_id"));
            response.setTransactionId(resultSet.getString("transaction_id"));
            response.setOperationId(resultSet.getString("operation_id"));
            response.setMerchantId(resultSet.getString("merchant_id"));
            response.setMerchantOrderNo(resultSet.getString("merchant_order_no"));
            response.setMerchantOrderId(resultSet.getString("merchant_order_id"));
            response.setApiOperation(resultSet.getString("api_operation"));
            response.setRequestPath(resultSet.getString("request_path"));
            response.setRequestTime(localDateTime(resultSet, "request_time"));
            response.setRequestResult(resultSet.getString("request_result"));
            response.setRequestCipherDigest(resultSet.getString("request_cipher_digest"));
            response.setRequestCipherMasked(resultSet.getString("request_cipher_masked"));
            response.setRequestPlainJsonMasked(resultSet.getString("request_plain_json_masked"));
            response.setResponseTime(localDateTime(resultSet, "response_time"));
            response.setResponseResult(resultSet.getString("response_result"));
            response.setMerchantResponseCode(resultSet.getString("merchant_response_code"));
            response.setMerchantResponseMessage(resultSet.getString("merchant_response_message"));
            response.setResponsePlainJsonMasked(resultSet.getString("response_plain_json_masked"));
            response.setResponseCipherDigest(resultSet.getString("response_cipher_digest"));
            response.setResponseCipherMasked(resultSet.getString("response_cipher_masked"));
            response.setDurationMillis(nullableInt(resultSet, "duration_millis"));
            response.setTraceId(resultSet.getString("trace_id"));
            response.setTransactionDateTime(localDateTime(resultSet, "transaction_date_time"));
            response.setTransactionUtcTime(localDateTime(resultSet, "transaction_utc_time"));
            response.setTransactionTimeZone(resultSet.getString("transaction_time_zone"));
            response.setCreateTime(localDateTime(resultSet, "create_time"));
            return response;
        };
    }

    /**
     * 映射按状态、支付方式或币种聚合的交易统计行。
     *
     * @return 交易统计行映射器
     */
    private RowMapper<SummaryRow> summaryMapper() {
        return (rs, rowNum) -> new SummaryRow(
                getStringIfExists(rs, "transaction_status"),
                getStringIfExists(rs, "payment_method"),
                getStringIfExists(rs, "payment_brand"),
                rs.getString("currency"),
                resolveLabelCurrencyExponent(rs.getString("currency")),
                rs.getLong("count"),
                rs.getBigDecimal("amount"));
    }

    /**
     * ISO 4217 辅币位属于标签币种，无法识别时保留为空，禁止静默按两位小数展示。
     */
    private static Integer resolveLabelCurrencyExponent(String currency) {
        return IsoCurrencyResolver.resolve(currency)
                .map(info -> info.defaultFractionDigits())
                .filter(exponent -> exponent >= 0)
                .orElse(null);
    }

    /**
     * 按平台交易号和精确分片时间查询单个交易动作。
     *
     * @param table 交易动作逻辑表
     * @param transactionId 平台交易号
     * @param transactionDateTime 交易分片时间
     * @return 交易动作，不存在时返回 {@code null}
     */
    private TransactionOperationResponse selectOperationByTransactionId(String table,
                                                                         String transactionId,
                                                                         LocalDateTime transactionDateTime) {
        return selectOperationByTransactionId(table, transactionId, transactionDateTime, AdminMerchantDataScope.all());
    }

    private TransactionOperationResponse selectOperationByTransactionId(String table,
                                                                         String transactionId,
                                                                         LocalDateTime transactionDateTime,
                                                                         AdminMerchantDataScope scope) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("transactionId", transactionId)
                .addValue("transactionDateTime", transactionDateTime);
        String merchantPredicate = "";
        if (!scope.allMerchants()) {
            params.addValue("actionMerchantIds", scope.merchantIds());
            merchantPredicate = "AND o.merchant_id IN (:actionMerchantIds)";
        }
        List<TransactionOperationResponse> rows = jdbcTemplate.query("""
                SELECT %s,
                       p.payment_method AS joined_payment_method,
                       p.payment_brand AS joined_payment_brand,
                       p.card_bin AS joined_card_bin,
                       p.card_number_masked AS joined_card_number_masked
                FROM %s o
                LEFT JOIN %s p ON p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time
                WHERE o.deleted = 0
                  AND o.transaction_id = :transactionId
                  AND o.transaction_date_time = :transactionDateTime
                  %s
                LIMIT 1
                """.formatted(OPERATION_QUERY_COLUMNS, table, TRANSACTION_PAYMENT_METHOD_INFO_TABLE, merchantPredicate),
                params, operationMapper(true));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 按生命周期动作号和精确分片时间查询交易主单。
     *
     * @param table 交易主单逻辑表
     * @param operationId 生命周期动作号
     * @param transactionDateTime 交易分片时间
     * @return 交易主单，不存在时返回 {@code null}
     */
    private TransactionOrderResponse selectOrderByOperationId(String table,
                                                               String operationId,
                                                               LocalDateTime transactionDateTime) {
        List<TransactionOrderResponse> rows = jdbcTemplate.query("""
                SELECT %s
                FROM %s
                WHERE deleted = 0
                  AND operation_id = :operationId
                  AND transaction_date_time = :transactionDateTime
                LIMIT 1
                """.formatted(ORDER_QUERY_COLUMNS, table), new MapSqlParameterSource()
                .addValue("operationId", operationId)
                .addValue("transactionDateTime", transactionDateTime), orderMapper());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 按生命周期动作号查询已登记时间范围内的全部交易动作。
     *
     * @param operationId 生命周期动作号
     * @param beginTime 查询开始时间
     * @param endTime 查询结束时间
     * @return 按动作序号和动作时间排列的交易动作
     */
    private List<TransactionOperationResponse> selectOperationsByOperationId(String operationId, LocalDateTime beginTime, LocalDateTime endTime) {
        return jdbcTemplate.query("""
                    SELECT %s,
                           p.payment_method AS joined_payment_method,
                           p.payment_brand AS joined_payment_brand,
                           p.card_bin AS joined_card_bin,
                           p.card_number_masked AS joined_card_number_masked
                    FROM %s o
                    LEFT JOIN %s p ON p.transaction_id = o.transaction_id AND p.transaction_date_time = o.transaction_date_time
                    WHERE o.deleted = 0
                      AND o.operation_id = :operationId
                      AND o.transaction_date_time >= :beginTime
                      AND o.transaction_date_time < :endTime
                    ORDER BY o.operation_sequence ASC, o.operation_time ASC
                    """.formatted(OPERATION_QUERY_COLUMNS,
                            TRANSACTION_OPERATION_TABLE, TRANSACTION_PAYMENT_METHOD_INFO_TABLE),
                    new MapSqlParameterSource()
                            .addValue("operationId", operationId)
                            .addValue("beginTime", beginTime)
                            .addValue("endTime", exclusiveEnd(endTime)), operationMapper(true));
    }

    /**
     * 按生命周期动作号读取强类型详情附属记录。
     *
     * <p>调用方必须传入受控逻辑表常量、显式安全投影和对应行映射器。数据库新增列不会自动进入 API，
     * BIGINT 标识、可空布尔值和时间类型也由各业务模型明确转换。</p>
     *
     * @param logicalTable 受控交易逻辑表常量
     * @param projection 管理端允许返回的显式字段投影
     * @param beginTime 查询开始时间
     * @param endTime 查询结束时间
     * @param operationId 生命周期动作号
     * @param rowMapper 当前表对应的强类型行映射器
     * @param <T> 详情附属记录响应类型
     * @return 按交易时间和物理主键升序排列的强类型记录
     */
    private <T> List<T> selectDetailRowsByOperationId(String logicalTable,
                                                       String projection,
                                                       LocalDateTime beginTime,
                                                       LocalDateTime endTime,
                                                       String operationId,
                                                       RowMapper<T> rowMapper) {
        MapSqlParameterSource params = baseParams(beginTime, endTime).addValue("operationId", operationId);
        return jdbcTemplate.query("""
                    SELECT %s
                    FROM %s
                    WHERE %s
                      AND operation_id = :operationId
                      AND transaction_date_time >= :beginTime
                      AND transaction_date_time < :endTime
                    ORDER BY transaction_date_time ASC, id ASC
                    """.formatted(projection, logicalTable,
                    softDeleteCondition(hasSoftDeleteColumn(logicalTable))), params, rowMapper);
    }

    /**
     * 在 transaction 逻辑数据源执行普通读或主库强一致读。
     */
    private <T> T executeRead(boolean primaryOnly, Supplier<T> query) {
        return primaryOnly
                ? transactionLogicalReadExecutor.readPrimary(query)
                : transactionLogicalReadExecutor.read(query);
    }

    /**
     * 将包含式结束时间转换为 MySQL DATETIME(3) 半开区间上界。
     */
    private LocalDateTime exclusiveEnd(LocalDateTime endTime) {
        LocalDateTime actualEnd = endTime == null ? LocalDateTime.now() : endTime;
        return actualEnd.plusNanos(1_000_000L);
    }

    /**
     * 判断交易逻辑表是否包含软删除字段。
     *
     * @param logicalTable 交易逻辑表名
     * @return true 表示查询时需要追加 deleted = 0
     */
    private boolean hasSoftDeleteColumn(String logicalTable) {
        return SOFT_DELETE_LOGICAL_TABLES.contains(logicalTable);
    }

    /**
     * 生成交易逻辑表查询的基础过滤条件。
     *
     * @param softDeleteTable 当前逻辑表是否有 deleted 字段
     * @return 可直接拼入 WHERE 后的条件
     */
    private String softDeleteCondition(boolean softDeleteTable) {
        return softDeleteTable ? "deleted = 0" : "1 = 1";
    }

    /**
     * 根据页码和页大小计算安全偏移量。
     */
    private long offset(PageRequest query) {
        return (query.safePageNo() - 1) * query.safePageSize();
    }

    /**
     * 读取时间值。
     */
    private LocalDateTime timeValue(MapSqlParameterSource params, String key) {
        Object value = params.getValue(key);
        return value instanceof LocalDateTime localDateTime ? localDateTime : null;
    }

    /**
     * 复制当前业务对象的可修改字段。
     */
    private MapSqlParameterSource copy(MapSqlParameterSource source) {
        MapSqlParameterSource target = new MapSqlParameterSource();
        for (String name : source.getValues().keySet()) {
            target.addValue(name, source.getValue(name));
        }
        return target;
    }

    /**
     * 将动态字段安全转换为可空整数。
     */
    private Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    /**
     * 读取数据库可空布尔标志。
     *
     * @param resultSet 当前查询结果集
     * @param column 数据库列名
     * @return 数据库值为空时返回 {@code null}，否则返回布尔值
     * @throws SQLException 读取结果集失败时抛出
     */
    private Boolean nullableBoolean(ResultSet resultSet, String column) throws SQLException {
        boolean value = resultSet.getBoolean(column);
        return resultSet.wasNull() ? null : value;
    }

    /**
     * 解析本地日期时间。
     */
    private LocalDateTime localDateTime(ResultSet rs, String column) throws SQLException {
        return rs.getTimestamp(column) == null ? null : rs.getTimestamp(column).toLocalDateTime();
    }

    /**
     * 返回默认汇率。
     */
    private BigDecimal defaultRate(BigDecimal rate) {
        return rate == null ? new BigDecimal("1.00000000") : rate;
    }

    /**
     * 从持久化状态和受控原因生成统一 V1.3 投影，渠道原始文案不参与公开码判断。
     *
     * @param resultSet 当前交易查询结果
     * @param transactionStatus 支付核心持久化状态
     * @return 统一公开码和标准化失败原因
     */
    private OpenApiTransactionProjection projectResult(ResultSet resultSet, String transactionStatus) {
        return OpenApiTransactionResultProjector.project(
                transactionStatus,
                getStringIfExists(resultSet, "process_stage"),
                getStringIfExists(resultSet, "fail_reason_code"),
                getStringIfExists(resultSet, "pending_reason_code"),
                null);
    }

    /**
     * 为管理端主单生成内部、商户和付款人三类展示，三者共用同一个标准码但遵循不同信息边界。
     */
    private void applyAudienceProjection(TransactionOrderResponse row,
                                         OpenApiTransactionProjection projection,
                                         Map<String, String> internalParameters) {
        row.setMerchantResponseCode(projection.resultCode().getCode());
        row.setOpenApiResultCode(projection.resultCode().getCode());
        row.setMerchantResponseMessage(projection.message(
                OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US));
        row.setPayerResultMessage(projection.message(
                OpenApiMessageAudience.PAYER, OpenApiMessageLocale.EN_US));
        row.setInternalResultMessage(OpenApiResultMessageCatalog.message(
                projection.resultCode(), OpenApiMessageAudience.INTERNAL,
                OpenApiMessageLocale.EN_US, internalParameters));
    }

    /**
     * 为管理端动作单生成内部、商户和付款人三类展示，渠道诊断参数只允许进入内部模板。
     */
    private void applyAudienceProjection(TransactionOperationResponse row,
                                         OpenApiTransactionProjection projection,
                                         Map<String, String> internalParameters) {
        row.setMerchantResponseCode(projection.resultCode().getCode());
        row.setOpenApiResultCode(projection.resultCode().getCode());
        row.setMerchantResponseMessage(projection.message(
                OpenApiMessageAudience.MERCHANT, OpenApiMessageLocale.EN_US));
        row.setPayerResultMessage(projection.message(
                OpenApiMessageAudience.PAYER, OpenApiMessageLocale.EN_US));
        row.setInternalResultMessage(OpenApiResultMessageCatalog.message(
                projection.resultCode(), OpenApiMessageAudience.INTERNAL,
                OpenApiMessageLocale.EN_US, internalParameters));
    }

    /**
     * 收集文案目录白名单允许的渠道摘要；最终敏感内容过滤仍由消息目录统一执行。
     *
     * @param resultSet 动作单查询结果
     * @return 仅包含非空候选摘要的模板参数
     */
    private Map<String, String> internalDiagnosticParameters(ResultSet resultSet) {
        Map<String, String> parameters = new LinkedHashMap<>();
        putIfText(parameters, "channelName", getStringIfExists(resultSet, "channel_code"));
        putIfText(parameters, "channelResponseCode", getStringIfExists(resultSet, "channel_response_code"));
        putIfText(parameters, "channelResponseMessage", getStringIfExists(resultSet, "channel_response_message"));
        putIfText(parameters, "channelReference", getStringIfExists(resultSet, "channel_order_no"));
        return parameters;
    }

    /**
     * 将非空白候选值规范化后加入内部模板参数，空值不会覆盖已有参数。
     */
    private void putIfText(Map<String, String> target, String key, String value) {
        if (StringUtils.hasText(value)) {
            target.put(key, value.trim());
        }
    }

    /**
     * 兼容主单与动作单不同列集合；可选列不存在时返回 {@code null}，不影响主体查询。
     */
    private String getStringIfExists(ResultSet rs, String column) {
        try {
            return rs.getString(column);
        } catch (SQLException exception) {
            return null;
        }
    }

    /**
     * 读取存在时的高精度金额字段。
     */
    private BigDecimal getBigDecimalIfExists(ResultSet rs, String column) {
        try {
            return rs.getBigDecimal(column);
        } catch (SQLException exception) {
            return null;
        }
    }

    /**
     * 将最早已登记季度转换为 ShardingSphere 可路由的半开范围起点。
     */
    private static LocalDateTime resolveRegisteredNodeBegin(List<String> physicalNodes) {
        return physicalNodes == null ? LocalDateTime.of(1970, 1, 1, 0, 0)
                : physicalNodes.stream()
                .filter(node -> node != null && node.matches("\\d{4}0[1-4]"))
                .min(String::compareTo)
                .map(node -> LocalDateTime.of(
                        Integer.parseInt(node.substring(0, 4)),
                        (Character.digit(node.charAt(5), 10) - 1) * 3 + 1,
                        1, 0, 0))
                .orElse(LocalDateTime.of(1970, 1, 1, 0, 0));
    }

    /**
     * 封装规范化后的查询开始和结束时间。
     */
    private record QueryTimeRange(LocalDateTime beginTime, LocalDateTime endTime, String queryTimeZone) {
    }

    /**
     * 封装交易统计摘要查询行。
     */
    private record SummaryRow(String transactionStatus,
                              String paymentMethod,
                              String paymentBrand,
                              String currency,
                              Integer currencyExponent,
                              long count,
                              BigDecimal amount) {
    }

    /**
     * 封装交易订单摘要及其聚合字段。
     */
    private record OrderSummaryRow(String currency,
                                   Integer currencyExponent,
                                   long totalCount,
                                   long successCount,
                                   long failedCount,
                                   long processingCount,
                                   long capturedCount,
                                   BigDecimal totalAmount,
                                   BigDecimal successAmount,
                                   BigDecimal capturedAmount,
                                   BigDecimal failedAmount) {
    }

    /**
     * 汇总单次分币种查询结果，避免为四类订单指标重复扫描交易主单。
     */
    private static final class OrderSummaryAccumulator {

        private long totalCount;
        private long successCount;
        private long failedCount;
        private long processingCount;
        private long capturedCount;
        private final List<TransactionAmountSummaryResponse> amounts = new ArrayList<>();
        private final List<TransactionAmountSummaryResponse> successAmounts = new ArrayList<>();
        private final List<TransactionAmountSummaryResponse> capturedAmounts = new ArrayList<>();
        private final List<TransactionAmountSummaryResponse> failedAmounts = new ArrayList<>();

        /**
         * 向当前统计结果累加有效值。
         */
        private void add(OrderSummaryRow row) {
            totalCount += row.totalCount();
            successCount += row.successCount();
            failedCount += row.failedCount();
            processingCount += row.processingCount();
            capturedCount += row.capturedCount();
            if (row.totalCount() > 0) {
                amounts.add(amount(row.currency(), row.currencyExponent(), row.totalAmount()));
            }
            if (row.successCount() > 0) {
                successAmounts.add(amount(row.currency(), row.currencyExponent(), row.successAmount()));
            }
            if (row.capturedCount() > 0) {
                capturedAmounts.add(amount(row.currency(), row.currencyExponent(), row.capturedAmount()));
            }
            if (row.failedCount() > 0) {
                failedAmounts.add(amount(row.currency(), row.currencyExponent(), row.failedAmount()));
            }
        }

        /**
         * 读取并校验高精度金额。
         */
        private TransactionAmountSummaryResponse amount(String currency,
                                                        Integer currencyExponent,
                                                        BigDecimal value) {
            TransactionAmountSummaryResponse response = new TransactionAmountSummaryResponse();
            response.setCurrency(currency);
            response.setCurrencyExponent(currencyExponent);
            response.setAmount(value == null ? BigDecimal.ZERO : value);
            return response;
        }

        /**
         * 将生命周期主单统计累加结果组装为接口响应。
         *
         * @return 生命周期主单统计响应
         */
        private TransactionOrderSummaryResponse toResponse() {
            TransactionOrderSummaryResponse response = new TransactionOrderSummaryResponse();
            response.setTotalCount(totalCount);
            response.setSuccessCount(successCount);
            response.setFailedCount(failedCount);
            response.setProcessingCount(processingCount);
            response.setCapturedCount(capturedCount);
            response.setAmountSummaries(amounts);
            response.setSuccessAmountSummaries(successAmounts);
            response.setCapturedAmountSummaries(capturedAmounts);
            response.setFailedAmountSummaries(failedAmounts);
            return response;
        }
    }

    /**
     * 封装交易统计摘要的累加状态。
     */
    private static final class SummaryAccumulator {

        /**
         * 当前筛选条件命中的交易操作单数量。
         */
        private long totalCount;
        /**
         * 当前筛选条件中成功的交易操作单数量。
         */
        private long successCount;
        /**
         * 当前筛选条件中失败的交易操作单数量。
         */
        private long failedCount;
        /**
         * 按标签币种归集的全部标签金额，禁止跨币种相加。
         */
        private final Map<String, TransactionAmountSummaryResponse> amounts = new LinkedHashMap<>();
        /**
         * 按标签币种归集的成功交易标签金额。
         */
        private final Map<String, TransactionAmountSummaryResponse> successAmounts = new LinkedHashMap<>();
        /**
         * 按标签币种归集的失败交易标签金额。
         */
        private final Map<String, TransactionAmountSummaryResponse> failedAmounts = new LinkedHashMap<>();
        /**
         * 按支付方式和支付品牌分组，并在每组内按标签币种归集金额。
         */
        private final Map<String, TransactionPaymentMethodSummaryResponse> payments = new LinkedHashMap<>();

        /**
         * 将一条动作统计行累加到总数及对应交易状态的金额分组。
         *
         * @param row 动作统计行
         */
        private void addAmount(SummaryRow row) {
            totalCount += row.count();
            addAmount(amounts, row);
            if ("SUCCESS".equals(row.transactionStatus())) {
                successCount += row.count();
                addAmount(successAmounts, row);
            }
            if ("FAILED".equals(row.transactionStatus())) {
                failedCount += row.count();
                addAmount(failedAmounts, row);
            }
        }

        /**
         * 按支付方式、支付品牌和币种累加交易笔数及金额。
         *
         * @param row 支付方式统计行
         */
        private void addPayment(SummaryRow row) {
            String key = (row.paymentMethod() == null ? "UNKNOWN" : row.paymentMethod()) + "|" + (row.paymentBrand() == null ? "" : row.paymentBrand());
            TransactionPaymentMethodSummaryResponse payment = payments.computeIfAbsent(key, ignored -> {
                TransactionPaymentMethodSummaryResponse response = new TransactionPaymentMethodSummaryResponse();
                response.setPaymentMethod(row.paymentMethod());
                response.setPaymentBrand(row.paymentBrand());
                response.setAmountSummaries(new ArrayList<>());
                return response;
            });
            payment.setCount(payment.getCount() + row.count());
            Map<String, TransactionAmountSummaryResponse> map = new LinkedHashMap<>();
            payment.getAmountSummaries().forEach(item -> map.put(item.getCurrency(), item));
            addAmount(map, row);
            payment.setAmountSummaries(new ArrayList<>(map.values()));
        }

        /**
         * 将统计行金额累加到指定币种分组。
         *
         * @param map 币种金额分组
         * @param row 动作统计行
         */
        private void addAmount(Map<String, TransactionAmountSummaryResponse> map, SummaryRow row) {
            TransactionAmountSummaryResponse amount = map.computeIfAbsent(row.currency(), ignored -> {
                TransactionAmountSummaryResponse response = new TransactionAmountSummaryResponse();
                response.setCurrency(row.currency());
                response.setAmount(BigDecimal.ZERO);
                response.setCurrencyExponent(row.currencyExponent());
                return response;
            });
            amount.setAmount(amount.getAmount().add(row.amount() == null ? BigDecimal.ZERO : row.amount()));
        }

        /**
         * 将交易动作统计累加结果组装为接口响应。
         *
         * @return 交易动作统计响应
         */
        private TransactionOperationSummaryResponse toResponse() {
            TransactionOperationSummaryResponse response = new TransactionOperationSummaryResponse();
            response.setTotalCount(totalCount);
            response.setSuccessCount(successCount);
            response.setFailedCount(failedCount);
            response.setAmountSummaries(new ArrayList<>(amounts.values()));
            response.setSuccessAmountSummaries(new ArrayList<>(successAmounts.values()));
            response.setFailedAmountSummaries(new ArrayList<>(failedAmounts.values()));
            response.setPaymentMethodSummaries(new ArrayList<>(payments.values()));
            return response;
        }
    }
}
