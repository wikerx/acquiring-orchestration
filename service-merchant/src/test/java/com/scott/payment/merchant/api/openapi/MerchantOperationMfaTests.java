package com.scott.payment.merchant.api.openapi;

import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.security.openapi.OpenApiKeyAuditService;
import com.scott.payment.component.security.openapi.OpenApiKeyExportRequest;
import com.scott.payment.component.security.openapi.OpenApiKeyType;
import com.scott.payment.component.web.auth.annotation.OperationMfa;
import com.scott.payment.component.web.operation.annotation.OperationLog;
import com.scott.payment.merchant.api.system.MerchantSystemController;
import com.scott.payment.merchant.application.openapi.MerchantOpenApiKeyApplicationService;
import com.scott.payment.merchant.service.MerchantOperLogService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** 验证商户端服务只收到会话归属，并且敏感授权不包含平台解密私钥。 */
class MerchantOperationMfaTests {

    private final MerchantOpenApiKeyApplicationService service = mock(MerchantOpenApiKeyApplicationService.class);
    private final MerchantOpenApiKeyController controller = new MerchantOpenApiKeyController(
            service, new OpenApiKeyAuditService(), mock(MerchantOperLogService.class));

    @AfterEach
    void clear() {
        InternalAuthContextHolder.clear();
    }

    @Test
    void publicOnlyAccountCannotReadJwtOrDownloadKit() {
        var actor = new InternalAuthAccount();
        actor.setMerchantId("200045");
        actor.setPermissions(List.of("merchant:openapi:key:copy", "merchant:openapi:key:download"));
        InternalAuthContextHolder.set(actor);
        var request = new OpenApiKeyExportRequest();
        request.setKeyType(OpenApiKeyType.JWT_KEY);
        assertThatThrownBy(() -> controller.view(request)).isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> controller.download(OpenApiKeyType.SDK_KIT, null)).isInstanceOf(ServiceException.class);
        verifyNoInteractions(service);
        request.setKeyType(OpenApiKeyType.PLATFORM_PUBLIC_KEY);
        controller.view(request);
        verify(service).copy("200045", request);
    }

    @Test
    void wildcardCannotExportPlatformPrivateKeyOrOperateWithoutMerchant() {
        var actor = new InternalAuthAccount();
        actor.setPermissions(List.of("*:*:*"));
        InternalAuthContextHolder.set(actor);
        assertThatThrownBy(() -> controller.download(OpenApiKeyType.JWT_KEY, null)).isInstanceOf(ServiceException.class);
        actor.setMerchantId("200045");
        assertThatThrownBy(() -> controller.download(OpenApiKeyType.PLATFORM_PRIVATE_KEY, null))
                .isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> controller.updateStatus(OpenApiKeyType.PLATFORM_PUBLIC_KEY, false))
                .isInstanceOf(ServiceException.class);
        verifyNoInteractions(service);
    }

    @Test
    void sensitiveRoutesRequireOperationMfaAndExcludePayloadsFromLogs() {
        assertGuarded(MerchantSystemController.class,
                "resetAccountPassword", "requireAccountMfa", "resetAccountMfa", "unlockAccountMfa");
        assertGuarded(MerchantOpenApiKeyController.class,
                "copy", "view", "download", "rotate", "updateStatus");
    }

    private static void assertGuarded(Class<?> controller, String... methods) {
        for (String name : methods) {
            var method = Arrays.stream(controller.getDeclaredMethods())
                    .filter(candidate -> name.equals(candidate.getName())).findFirst().orElseThrow();
            assertThat(method.getAnnotation(OperationMfa.class)).as(name).isNotNull();
            OperationLog audit = method.getAnnotation(OperationLog.class);
            assertThat(audit).as(name).isNotNull();
            assertThat(audit.recordRequest()).as(name).isFalse();
            assertThat(audit.recordResponse()).as(name).isFalse();
        }
    }
}
