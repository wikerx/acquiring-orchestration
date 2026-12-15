package com.scott.payment.admin.api.merchant;

import com.scott.payment.admin.api.system.AdminUserController;
import com.scott.payment.admin.api.system.AdminUserMfaController;
import com.scott.payment.admin.application.merchant.AdminMerchantInfoApplicationService;
import com.scott.payment.admin.application.system.AdminOperLogApplicationService;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantInfoService;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.security.openapi.OpenApiKeyAuditService;
import com.scott.payment.component.security.openapi.OpenApiKeyExportRequest;
import com.scott.payment.component.security.openapi.OpenApiKeyType;
import com.scott.payment.component.security.openapi.OpenApiMerchantKeyMaterialService;
import com.scott.payment.component.web.auth.annotation.OperationMfa;
import com.scott.payment.component.web.operation.annotation.OperationLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** 覆盖功能权限和商户数据范围的交集，以及旧版兼容入口。 */
class AdminMerchantMaterialAccessTests {

    private final AdminMerchantInfoService info = mock(AdminMerchantInfoService.class);
    private final OpenApiMerchantKeyMaterialService keys = mock(OpenApiMerchantKeyMaterialService.class);
    private final AdminOperLogApplicationService logs = mock(AdminOperLogApplicationService.class);
    private AdminMerchantDataScope scope = AdminMerchantDataScope.limited(Set.of("200045"));
    private final AdminMerchantInfoApplicationService app = new AdminMerchantInfoApplicationService(info, actor -> scope);
    private final AdminOpenApiMerchantKeyController controller =
            new AdminOpenApiMerchantKeyController(keys, new OpenApiKeyAuditService(), app, logs);

    @AfterEach
    void clear() {
        InternalAuthContextHolder.clear();
    }

    private void login(String... permissions) {
        InternalAuthAccount actor = new InternalAuthAccount();
        actor.setPermissions(List.of(permissions));
        InternalAuthContextHolder.set(actor);
    }

    @Test
    void wildcardPermissionNeverWidensScopeOrMakesAnEmptyTargetValid() {
        login("*:*:*");
        assertThatThrownBy(() -> controller.getMaterial("200046")).isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> controller.logs("200046", null)).isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> controller.download("200046", OpenApiKeyType.SDK_KIT, null))
                .isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> app.provisionSecurityMaterial("200046")).isInstanceOf(ServiceException.class);
        scope = AdminMerchantDataScope.limited(Set.of());
        assertThatThrownBy(() -> app.getMerchantKeys("200045")).isInstanceOf(ServiceException.class);
        scope = AdminMerchantDataScope.all();
        assertThatThrownBy(() -> app.getMerchantKeys(" ")).isInstanceOf(ServiceException.class);
        verifyNoInteractions(info, keys, logs);
        app.getMerchantKeys("200045");
        verify(info).getMerchantKeys("200045");
    }

    @Test
    void initializationRequiresAllThreePermissionsAndEveryWriteChecksItsOwnType() {
        login("merchant:material:view", "merchant:key:rotate");
        assertThatThrownBy(() -> app.provisionSecurityMaterial("200045")).isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> controller.updateStatus("200045", OpenApiKeyType.PLATFORM_PUBLIC_KEY, false))
                .isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> app.rotateMerchantResponseKey("200045")).isInstanceOf(ServiceException.class);
        verifyNoInteractions(info);
        controller.updateStatus("200045", OpenApiKeyType.JWT_KEY, true);
        verify(info).setOpenApiKeyEnabled("200045", OpenApiKeyType.JWT_KEY, true);
        login("merchant:key:rotate", "merchant:platform-payload-key:rotate", "merchant:response-key:update");
        app.provisionSecurityMaterial("200045");
        verify(info).provisionSecurityMaterial("200045");
    }

    @Test
    void jwtAndKitRequireAdditionalPermissionAndPlatformPrivateKeyIsNeverAccessible() {
        login("merchant:material:copy", "merchant:material:download");
        OpenApiKeyExportRequest jwt = new OpenApiKeyExportRequest();
        jwt.setKeyType(OpenApiKeyType.JWT_KEY);
        assertThatThrownBy(() -> controller.view("200045", jwt)).isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> controller.download("200045", OpenApiKeyType.SDK_KIT, null))
                .isInstanceOf(ServiceException.class);
        login("*:*:*");
        assertThatThrownBy(() -> controller.download("200045", OpenApiKeyType.PLATFORM_PRIVATE_KEY, null))
                .isInstanceOf(ServiceException.class);
        verifyNoInteractions(keys);
        controller.copy("200045", jwt);
        verify(keys).copy("200045", jwt);
    }

    @Test
    void sensitiveRoutesRequireOperationMfaAndExcludePayloadsFromLogs() {
        assertGuarded(AdminUserController.class,
                "resetPassword");
        assertGuarded(AdminUserMfaController.class,
                "requireMfa", "resetMfa", "unlockMfa");
        assertGuarded(AdminMerchantInfoController.class,
                "provisionSecurityMaterial", "rotateJwtKey", "rotatePlatformPayloadKey", "rotateMerchantResponseKey", "updateMerchantResponseKey");
        assertGuarded(AdminOpenApiMerchantKeyController.class,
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
