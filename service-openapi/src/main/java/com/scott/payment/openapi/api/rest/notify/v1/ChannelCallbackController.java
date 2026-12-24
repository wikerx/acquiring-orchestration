package com.scott.payment.openapi.api.rest.notify.v1;

import com.scott.payment.component.core.exception.ApiException;
import com.scott.payment.component.core.id.GlobalIdConstants;
import com.scott.payment.component.core.model.ApiResult;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.core.trace.TraceContext;
import com.scott.payment.channel.payment.dto.callback.ChannelCallbackAcknowledgement;
import com.scott.payment.channel.payment.dto.callback.VerifiedChannelEvent;
import com.scott.payment.channel.payment.enums.ChannelCallbackScene;
import com.scott.payment.openapi.client.payment.PaymentInternalClient;
import com.scott.payment.openapi.client.payment.dto.TransactionChannelCallbackClientRequestDTO;
import com.scott.payment.openapi.support.OpenApiCallbackSecuritySupport;
import com.scott.payment.openapi.support.CallbackDeliveryAuditInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Enumeration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.scott.payment.component.core.model.ApiResult.success;

/**
 * 渠道公网回调入口，完成协议验签和来源校验后将标准事件写入支付核心 Inbox。
 */
@RestController
@RequestMapping("/channel/v1/callbacks")
@Slf4j
public class ChannelCallbackController {

    /**
     * 普通渠道异步通知的内部回调分类。
     */
    private static final String CHANNEL_CALLBACK_TYPE = "CHANNEL_CALLBACK";

    /**
     * 3DS 认证通知的统一内部回调分类。
     */
    private static final String THREE_DS_CALLBACK_TYPE = "THREE_DS_AUTHENTICATION_CALLBACK";

    /**
     * 3DS 回调写入支付核心时使用的统一渠道事件类型。
     */
    private static final String THREE_DS_EVENT_TYPE = "THREE_DS_CALLBACK";

    /**
     * 回调类入口安全校验组件。
     */
    private final OpenApiCallbackSecuritySupport callbackSecuritySupport;

    private final PaymentInternalClient paymentInternalClient;

    /**
     * 创建渠道回调控制器。
     *
     * @param callbackSecuritySupport 回调类入口安全校验组件
     * @param paymentInternalClient 支付核心内部客户端
     */
    public ChannelCallbackController(OpenApiCallbackSecuritySupport callbackSecuritySupport,
                                     PaymentInternalClient paymentInternalClient) {
        this.callbackSecuritySupport = callbackSecuritySupport;
        this.paymentInternalClient = paymentInternalClient;
    }

    /**
     * 接收渠道侧回调通知。
     *
     * @param channelCode 渠道编码
     * @param request HTTP 请求上下文
     * @param rawBody 渠道回调原文
     * @return 回调受理结果
     */
    @RequestMapping("/{channelCode}")
    public ResponseEntity<?> receive(@PathVariable("channelCode") String channelCode,
                                     HttpServletRequest request,
                                     @RequestBody(required = false) byte[] rawBody) {
        return receiveStandard(channelCode, null, request, rawBody);
    }

    /**
     * 从 Scott 回调路径提取交易定位信息，原始报文仍进入统一渠道校验和投递流程。
     */
    @RequestMapping({"/SCOTT_CHANNEL_A/{transactionId:[A-Za-z0-9_-]{16,64}}",
            "/SCOTT_CHANNEL_A/{transactionId:[A-Za-z0-9_-]{16,64}}/"})
    public ResponseEntity<?> receiveScottTransaction(@PathVariable("transactionId") String transactionId,
                                                     HttpServletRequest request,
                                                     @RequestBody(required = false) byte[] rawBody) {
        return receiveStandard("SCOTT_CHANNEL_A", transactionId, request, rawBody);
    }

    private ResponseEntity<?> receiveStandard(String channelCode, String transactionId,
                                               HttpServletRequest request, byte[] rawBody) {
        long startNanos = System.nanoTime();
        log.info("OpenAPI渠道回调接收开始, event: OPENAPI_CHANNEL_CALLBACK_RECEIVE_START, stage: CALLBACK_RECEIVE, traceId: {}, channelCode: {}, method: {}, path: {}, sourceIpHash: {}, headerCount: {}, bodyLength: {}, bodyDigest: {}",
                TraceContext.getTraceId(),
                channelCode,
                request.getMethod(),
                request.getRequestURI(),
                digest16(resolveClientIp(request)),
                headerCount(request),
                bodyLength(rawBody),
                digest16(rawBody));
        OpenApiCallbackSecuritySupport.CallbackSecurityResult securityResult =
                callbackSecuritySupport.verifyChannelCallback(
                        channelCode, ChannelCallbackScene.STANDARD, request, rawBody);
        TransactionChannelCallbackClientRequestDTO command = buildCallbackRequest(channelCode,
                CHANNEL_CALLBACK_TYPE, null, request, rawBody, securityResult);
        command.setPathTransactionId(transactionId);
        acceptDelivery(command, request);
        log.info("OpenAPI渠道回调接收完成, event: OPENAPI_CHANNEL_CALLBACK_RECEIVE_END, stage: CALLBACK_RECEIVE, traceId: {}, channelCode: {}, signatureValid: {}, ipAllowed: {}, durationMs: {}",
                TraceContext.getTraceId(),
                channelCode,
                securityResult.signatureValid(),
                securityResult.ipAllowed(),
                elapsedMillis(startNanos));
        return callbackAcknowledgement(securityResult.acknowledgement());
    }

    /**
     * 接收渠道 3DS 认证回调通知。
     *
     * @param channelCode 渠道编码
     * @param request HTTP 请求上下文
     * @param rawBody 渠道 3DS 回调原文
     * @return 回调受理结果
     */
    @RequestMapping("/{channelCode}/3ds")
    public ResponseEntity<?> receiveThreeDs(@PathVariable("channelCode") String channelCode,
                                            HttpServletRequest request,
                                            @RequestBody(required = false) byte[] rawBody) {
        long startNanos = System.nanoTime();
        log.info("OpenAPI渠道3DS回调接收开始, event: OPENAPI_CHANNEL_3DS_CALLBACK_RECEIVE_START, stage: CALLBACK_RECEIVE, traceId: {}, channelCode: {}, method: {}, path: {}, sourceIpHash: {}, headerCount: {}, bodyLength: {}, bodyDigest: {}",
                TraceContext.getTraceId(),
                channelCode,
                request.getMethod(),
                request.getRequestURI(),
                digest16(resolveClientIp(request)),
                headerCount(request),
                bodyLength(rawBody),
                digest16(rawBody));
        OpenApiCallbackSecuritySupport.CallbackSecurityResult securityResult =
                callbackSecuritySupport.verifyChannelCallback(
                        channelCode, ChannelCallbackScene.THREE_DS, request, rawBody);
        acceptDelivery(buildCallbackRequest(channelCode, THREE_DS_CALLBACK_TYPE,
                THREE_DS_EVENT_TYPE, request, rawBody, securityResult), request);
        log.info("OpenAPI渠道3DS回调接收完成, event: OPENAPI_CHANNEL_3DS_CALLBACK_RECEIVE_END, stage: CALLBACK_RECEIVE, traceId: {}, channelCode: {}, signatureValid: {}, ipAllowed: {}, durationMs: {}",
                TraceContext.getTraceId(),
                channelCode,
                securityResult.signatureValid(),
                securityResult.ipAllowed(),
                elapsedMillis(startNanos));
        return callbackAcknowledgement(securityResult.acknowledgement());
    }

    private void acceptDelivery(TransactionChannelCallbackClientRequestDTO command, HttpServletRequest request) {
        CallbackDeliveryAuditInterceptor.Delivery delivery = CallbackDeliveryAuditInterceptor.delivery(request);
        if (delivery != null) {
            command.setDeliveryId(delivery.id());
            command.setReceivedTime(delivery.receivedTime());
        }
        paymentInternalClient.acceptChannelCallback(command);
        if (delivery != null && "SUCCESS".equals(command.getGatewayAckBody())) {
            delivery.recordSafeBody(command.getGatewayAckHttpStatus(), command.getGatewayAckBody());
        }
    }

    /**
     * 按渠道回调协议生成成功确认正文。
     *
     * @param acknowledgement 渠道协议声明的 HTTP 状态、内容类型和响应体
     * @return 渠道要求的成功响应
     */
    private ResponseEntity<?> callbackAcknowledgement(ChannelCallbackAcknowledgement acknowledgement) {
        Object body = acknowledgement.bodyMode()
                == ChannelCallbackAcknowledgement.BodyMode.PLATFORM_SUCCESS_ENVELOPE
                ? success(acknowledgement.body())
                : acknowledgement.body();
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(acknowledgement.statusCode());
        if (StringUtils.hasText(acknowledgement.contentType())) {
            builder.contentType(MediaType.parseMediaType(acknowledgement.contentType()));
        }
        return builder.body(body);
    }

    /**
     * Webhook providers determine delivery from HTTP status, so callback failures must not be wrapped in HTTP 200.
     */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResult<Void>> handleCallbackApiException(ApiException exception) {
        HttpStatus status = switch (exception.getCode()) {
            case "A2002" -> HttpStatus.UNAUTHORIZED;
            case "F2000" -> HttpStatus.INTERNAL_SERVER_ERROR;
            default -> exception.getCode() != null && exception.getCode().startsWith("A1")
                    ? HttpStatus.BAD_REQUEST : HttpStatus.SERVICE_UNAVAILABLE;
        };
        String safeMessage = OpenApiResultCode.fromCode(exception.getCode())
                .map(OpenApiResultCode::getMessage)
                .orElse("Callback processing failed.");
        return ResponseEntity.status(status).body(ApiResult.fail(exception.getCode(), safeMessage));
    }

    /**
     * 组装发送至支付核心的渠道回调记录请求。
     *
     * <p>请求只携带已验证标准事件、受控请求头摘要、原文长度和不可逆摘要，
     * 由支付核心负责可靠持久化、幂等处理及后续状态流转；原始报文不会跨服务传输或写入 Inbox。</p>
     *
     * @param channelCode     渠道编码
     * @param callbackType    内部回调分类
     * @param channelEventType 渠道事件类型；普通回调可为空
     * @param request         当前 HTTP 请求
     * @param rawBody         渠道回调原始报文
     * @param securityResult  渠道签名与来源 IP 校验结果
     * @return 支付核心回调记录请求
     */
    private TransactionChannelCallbackClientRequestDTO buildCallbackRequest(
            String channelCode,
            String callbackType,
            String channelEventType,
            HttpServletRequest request,
            byte[] rawBody,
            OpenApiCallbackSecuritySupport.CallbackSecurityResult securityResult) {
        VerifiedChannelEvent event = securityResult.event();
        TransactionChannelCallbackClientRequestDTO requestDTO = new TransactionChannelCallbackClientRequestDTO();
        requestDTO.setChannelCode(channelCode);
        requestDTO.setCallbackType(resolveCallbackType(callbackType, event));
        requestDTO.setChannelEventType(resolveChannelEventType(channelEventType, event));
        requestDTO.setChannelCredentialHint(event.credentialHint());
        requestDTO.setCallbackEventId(event.callbackEventId());
        requestDTO.setCallbackKind(event.callbackKind() == null ? null : event.callbackKind().name());
        requestDTO.setChannelOrderNo(event.channelOrderNo());
        requestDTO.setChannelTransactionId(event.channelTransactionId());
        requestDTO.setRawChannelStatus(event.rawChannelStatus());
        requestDTO.setChannelTradeStatus(event.channelTradeStatus());
        requestDTO.setAmount(event.amount());
        requestDTO.setCurrency(event.currency());
        requestDTO.setChannelResponseCode(event.channelResponseCode());
        requestDTO.setChannelResponseMessage(event.channelResponseMessage());
        requestDTO.setExtension(event.extension());
        requestDTO.setRequestUri(request.getRequestURI());
        requestDTO.setHttpMethod(request.getMethod());
        requestDTO.setSourceIp(resolveClientIp(request));
        requestDTO.setRequestHeaders(headers(request));
        requestDTO.setRequestBodyLength(bodyLength(rawBody));
        requestDTO.setRequestBodySha256(sha256(rawBody));
        ChannelCallbackAcknowledgement acknowledgement = securityResult.acknowledgement();
        if ("SCOTT_CHANNEL_A".equalsIgnoreCase(channelCode)
                && acknowledgement.bodyMode() == ChannelCallbackAcknowledgement.BodyMode.RAW) {
            requestDTO.setGatewayAckHttpStatus(acknowledgement.statusCode());
            requestDTO.setGatewayAckBody(acknowledgement.body());
        }
        if ("SCOTT_CHANNEL_A".equalsIgnoreCase(channelCode)
                && securityResult.signatureValid() && securityResult.ipAllowed()) {
            requestDTO.setDeliveryRequestBodyMasked(ScottCallbackAuditBody.mask(rawBody));
        }
        requestDTO.setSignatureValid(securityResult.signatureValid());
        requestDTO.setIpAllowed(securityResult.ipAllowed());
        requestDTO.setReceivedTime(LocalDateTime.now(GlobalIdConstants.DEFAULT_ZONE_ID));
        return requestDTO;
    }

    /**
     * 根据渠道协议解析出的回调场景确定内部回调分类。
     *
     * @param endpointType 当前入口的默认回调分类
     * @param event 已验签并标准化的渠道事件
     * @return 财务交易或 3DS 回调分类
     */
    private String resolveCallbackType(String endpointType, VerifiedChannelEvent event) {
        if (event.callbackKind() == null) {
            return endpointType;
        }
        return event.callbackKind() == com.scott.payment.channel.payment.enums.ChannelCallbackKind.THREE_DS_AUTHENTICATION
                ? THREE_DS_CALLBACK_TYPE : CHANNEL_CALLBACK_TYPE;
    }

    /**
     * 为 3DS 事件补充支付核心识别的事件类型，普通财务回调保持为空。
     *
     * @param endpointEventType 当前入口的默认事件类型
     * @param event 已验签并标准化的渠道事件
     * @return 支付核心渠道事件类型
     */
    private String resolveChannelEventType(String endpointEventType, VerifiedChannelEvent event) {
        if (event.callbackKind() == null) {
            return endpointEventType;
        }
        return event.callbackKind() == com.scott.payment.channel.payment.enums.ChannelCallbackKind.THREE_DS_AUTHENTICATION
                ? THREE_DS_EVENT_TYPE : null;
    }

    /**
     * 提取数量和长度受控的回调请求头摘要。
     *
     * <p>认证、会话和签名类请求头只保留存在性、长度及不可逆摘要，不回传明文凭据；
     * 最多采集 32 个请求头，防止异常请求制造无界持久化数据。</p>
     *
     * @param request 当前 HTTP 请求
     * @return 可写入受控回调审计记录的请求头摘要
     */
    private Map<String, String> headers(HttpServletRequest request) {
        Enumeration<String> headerNames = request.getHeaderNames();
        if (headerNames == null) {
            return Collections.emptyMap();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        while (headerNames.hasMoreElements()) {
            String headerName = headerNames.nextElement();
            if (headers.size() >= 32) {
                break;
            }
            headers.put(headerName, safeHeaderValue(headerName, request.getHeader(headerName)));
        }
        return headers;
    }

    /**
     * 统计回调请求头数量，普通日志只记录数量，不输出任何请求头名称或值。
     *
     * @param request 当前 HTTP 请求
     * @return 非负请求头数量
     */
    private int headerCount(HttpServletRequest request) {
        Enumeration<String> headerNames = request.getHeaderNames();
        if (headerNames == null) {
            return 0;
        }
        int count = 0;
        while (headerNames.hasMoreElements()) {
            headerNames.nextElement();
            count++;
        }
        return count;
    }

    /**
     * 计算回调原文的 UTF-8 字节数，避免多字节文本使用字符数造成审计偏差。
     *
     * @param value 回调原文
     * @return UTF-8 字节数；空值返回 0
     */
    private int bodyLength(byte[] value) {
        return value == null ? 0 : value.length;
    }

    /**
     * 生成渠道回调请求头安全摘要。
     *
     * @param headerName 请求头名称
     * @param headerValue 请求头原始值
     * @return 可写入日志和回调日志表的摘要值
     */
    private String safeHeaderValue(String headerName, String headerValue) {
        if (!StringUtils.hasText(headerValue)) {
            return headerValue;
        }
        if (isSecretHeader(headerName)) {
            return "present,length=" + headerValue.length() + ",digest=" + digest16(headerValue);
        }
        if (isSignatureHeader(headerName)) {
            return "length=" + headerValue.length() + ",digest=" + digest16(headerValue);
        }
        return safeLength(headerValue, 160);
    }

    /**
     * 判断是否为认证或会话请求头。
     *
     * @param headerName 请求头名称
     * @return true 表示只能记录存在性、长度和摘要
     */
    private boolean isSecretHeader(String headerName) {
        return headerName != null
                && ("authorization".equalsIgnoreCase(headerName)
                || "cookie".equalsIgnoreCase(headerName)
                || "set-cookie".equalsIgnoreCase(headerName)
                || "x-api-key".equalsIgnoreCase(headerName)
                || "api-key".equalsIgnoreCase(headerName)
                || "x-notification-secret".equalsIgnoreCase(headerName));
    }

    /**
     * 判断是否为渠道签名类请求头。
     *
     * @param headerName 请求头名称
     * @return true 表示只记录摘要
     */
    private boolean isSignatureHeader(String headerName) {
        if (headerName == null) {
            return false;
        }
        String normalized = headerName.toLowerCase();
        return normalized.contains("signature")
                || normalized.contains("sign")
                || normalized.contains("hmac")
                || normalized.contains("digest");
    }

    /**
     * 截断日志摘要文本。
     *
     * @param value 原始文本
     * @param maxLength 最大长度
     * @return 长度受控的摘要
     */
    private String safeLength(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    /**
     * 计算文本 SHA-256 短摘要，用于关联渠道回调报文而不暴露原文。
     *
     * @param value 原始文本
     * @return 16 位十六进制摘要
     */
    private String digest16(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes).substring(0, 16);
        } catch (NoSuchAlgorithmException exception) {
            return "sha256_unavailable";
        }
    }

    /**
     * 计算回调原始字节的 SHA-256 短摘要，用于日志关联。
     *
     * @param value 回调原始字节
     * @return 16 位十六进制摘要；空报文返回 {@code null}
     */
    private String digest16(byte[] value) {
        if (value == null || value.length == 0) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value);
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException exception) {
            return "sha256_unavailable";
        }
    }

    /**
     * 计算回调原始字节的完整 SHA-256，跨服务仅传递该不可逆摘要。
     */
    private String sha256(byte[] value) {
        byte[] bytes = value == null ? new byte[0] : value;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", exception);
        }
    }

    /**
     * 通过统一可信代理策略解析渠道回调来源 IP。
     *
     * @param request 渠道回调 HTTP 请求
     * @return 可信网关来源 IP 或直连地址
     */
    private String resolveClientIp(HttpServletRequest request) {
        return callbackSecuritySupport.resolveClientIp(request);
    }

    /**
     * 使用单调时钟计算渠道回调处理耗时。
     *
     * @param startNanos 入口记录的单调时钟纳秒值
     * @return 非负毫秒耗时
     */
    private long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
