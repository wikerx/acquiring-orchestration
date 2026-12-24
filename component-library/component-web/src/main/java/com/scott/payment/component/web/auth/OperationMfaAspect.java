package com.scott.payment.component.web.auth;

import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.auth.LoginTokenUtils;
import com.scott.payment.component.core.auth.OperationMaterial;
import com.scott.payment.component.core.auth.OperationMfaVerifier;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.web.auth.annotation.OperationMfa;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * 在登录、CSRF、功能鉴权及参数校验之后、业务日志切面之前验证动态码。
 * 挑战响应不进入业务方法，敏感参数仅在当前请求内参与摘要。
 */
@Aspect
@Component
@Order(80)
public class OperationMfaAspect {

    /** 日志切面只消费本切面生成的非敏感、限定格式字段。 */
    public static final String AUDIT_MERCHANT = OperationMfaAspect.class.getName() + ".merchant";

    /** 在当前请求中传递已核对的接入材料类型，供操作审计记录类别而不读取材料正文。 */
    public static final String AUDIT_MATERIAL = OperationMfaAspect.class.getName() + ".material";

    private final ObjectProvider<OperationMfaVerifier> verifiers;

    public OperationMfaAspect(ObjectProvider<OperationMfaVerifier> verifiers) {
        this.verifiers = verifiers;
    }

    /** 只允许验证通过的原始请求执行一次。HTTP 428 仅表示业务尚未开始。 */
    @Around("@annotation(operationMfa)")
    public Object authorize(ProceedingJoinPoint point, OperationMfa operationMfa) throws Throwable {
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.currentRequestAttributes();
        HttpServletRequest request = attributes.getRequest();
        HttpServletResponse response = Objects.requireNonNull(attributes.getResponse());
        response.setHeader("Cache-Control", "no-store");
        InternalAuthAccount actor = InternalAuthContextHolder.get();
        OperationMfaVerifier verifier = verifiers.getIfAvailable();
        if (actor == null || verifier == null || actor.getAppId() == null || actor.getAccountId() == null) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
        String authorization = BrowserSessionCookieSupport.resolveAuthorization(actor.getAppCode(), request);
        if (!StringUtils.hasText(authorization)) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
        Object[] args = Arrays.stream(point.getArgs())
                .filter(value -> !(value instanceof ServletRequest || value instanceof ServletResponse))
                .toArray();
        String binding = LoginTokenUtils.hashToken(JsonUtils.toJsonString(new Object[]{
                actor.getAppId(), actor.getAccountId(), actor.getMerchantId(), LoginTokenUtils.hashToken(authorization),
                request.getMethod(), request.getRequestURI(), point.getSignature().toLongString(), args
        }));
        String action = operationMfa.value();
        String ticket = request.getHeader("X-Operation-Ticket");
        String code = request.getHeader("X-Operation-Code");
        String status = "REQUIRED";
        if (ticket != null || code != null) {
            OperationMfaVerifier.Result result = verifier.consume(actor, action, binding, ticket, code);
            if (result == OperationMfaVerifier.Result.VERIFIED) {
                attachAuditContext(request, actor, args);
                return point.proceed();
            }
            status = result.name();
        }
        // 仅返回不透明随机数，禁止将验证码、原请求或凭据写入 URL 和审计。
        String next = "REQUIRED".equals(status) || "INVALID".equals(status)
                ? verifier.issue(actor, action, binding) : "";
        response.setStatus(428);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JsonUtils.toJsonString(Map.of(
                "code", "OPERATION_MFA", "status", status, "action", action, "ticket", next)));
        response.flushBuffer();
        return null;
    }

    /** 商户端始终以当前账号归属为准。管理端只记录路由中的单一商户号。 */
    private static void attachAuditContext(HttpServletRequest request, InternalAuthAccount actor, Object[] args) {
        if ("ADMIN".equals(actor.getAppCode())
                && request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> path
                && path.get("merchantId") instanceof String merchant && merchant.matches("[a-zA-Z0-9_-]{1,32}")) {
            request.setAttribute(AUDIT_MERCHANT, merchant);
        }
        for (Object arg : args) {
            if (arg instanceof OperationMaterial subject && subject.auditMaterialType() != null) {
                request.setAttribute(AUDIT_MATERIAL, subject.auditMaterialType().name());
                break;
            }
        }
    }
}
