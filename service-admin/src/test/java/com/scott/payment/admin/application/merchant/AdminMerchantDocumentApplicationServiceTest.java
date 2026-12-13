package com.scott.payment.admin.application.merchant;

import com.scott.payment.admin.dto.merchant.MerchantOnboardingDTOs;
import com.scott.payment.admin.mapper.AdminRoleDataScopeMapper;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.admin.service.impl.AdminMerchantDataScopeResolverImpl;
import com.scott.payment.admin.service.impl.MerchantDocumentService;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证资料操作以当前登录态的商户权限为准，越权时不进入资料服务。 */
class AdminMerchantDocumentApplicationServiceTest {

    private static final String MERCHANT_ID = "M-TEST-001";
    private static final String DOCUMENT_TYPE = "BUSINESS_LICENSE";
    private static final long DOCUMENT_ID = 10L;

    private final InternalAuthAccount operator = new InternalAuthAccount();
    private final MerchantDocumentService documents = mock(MerchantDocumentService.class);
    private final AdminMerchantDataScopeResolver scopes = mock(AdminMerchantDataScopeResolver.class);
    private final AdminMerchantDocumentApplicationService service = new AdminMerchantDocumentApplicationService(documents, scopes);

    @BeforeEach
    void setAdminSession() {
        operator.setAppId(1L);
        operator.setAppCode("ADMIN");
        operator.setAccountId(100L);
        InternalAuthContextHolder.set(operator);
    }

    @AfterEach
    void clearSession() {
        InternalAuthContextHolder.clear();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void allowsTheSameDocumentOperationsForAuthorizedAndAllMerchantAccounts(boolean allMerchants) {
        var scope = allMerchants ? AdminMerchantDataScope.all() : AdminMerchantDataScope.limited(Set.of(MERCHANT_ID));
        var file = syntheticFile();
        var uploaded = new MerchantOnboardingDTOs.Document();
        var downloaded = new MerchantDocumentService.DocumentDownload("fixture.pdf", "application/pdf", new byte[]{1});
        when(scopes.resolve(operator)).thenReturn(scope);
        when(documents.upload(MERCHANT_ID, DOCUMENT_TYPE, file)).thenReturn(uploaded);
        when(documents.download(MERCHANT_ID, DOCUMENT_ID)).thenReturn(downloaded);

        String pathMerchantId = " " + MERCHANT_ID + " ";
        assertThat(service.upload(pathMerchantId, DOCUMENT_TYPE, file)).isSameAs(uploaded);
        assertThat(service.download(pathMerchantId, DOCUMENT_ID)).isSameAs(downloaded);
        service.delete(pathMerchantId, DOCUMENT_ID);

        verify(documents).delete(MERCHANT_ID, DOCUMENT_ID);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsEveryDocumentOperationBeforeStorageForAnEmptyOrDifferentMerchantScope(boolean emptyScope) {
        var scope = AdminMerchantDataScope.limited(emptyScope ? Set.of() : Set.of("M-TEST-002"));
        when(scopes.resolve(operator)).thenReturn(scope);

        assertForbidden(() -> service.upload(MERCHANT_ID, DOCUMENT_TYPE, syntheticFile()));
        assertForbidden(() -> service.download(MERCHANT_ID, DOCUMENT_ID));
        assertForbidden(() -> service.delete(MERCHANT_ID, DOCUMENT_ID));

        verifyNoInteractions(documents);
    }

    @Test
    void rechecksAuthorizationOnTheNextDownloadInTheSameSession() {
        when(scopes.resolve(operator)).thenReturn(AdminMerchantDataScope.limited(Set.of(MERCHANT_ID)),
                AdminMerchantDataScope.limited(Set.of()));

        service.download(MERCHANT_ID, DOCUMENT_ID);
        assertForbidden(() -> service.download(MERCHANT_ID, DOCUMENT_ID));

        verify(documents).download(MERCHANT_ID, DOCUMENT_ID);
    }

    @Test
    void rejectsRequestsWithoutAnAdminSessionBeforeLoadingDocuments() {
        var mapper = mock(AdminRoleDataScopeMapper.class);
        var application = new AdminMerchantDocumentApplicationService(documents, new AdminMerchantDataScopeResolverImpl(mapper));
        InternalAuthContextHolder.clear();

        assertThatThrownBy(() -> application.download(MERCHANT_ID, DOCUMENT_ID))
                .isInstanceOfSatisfying(ServiceException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ApiResultEnum.UNAUTHORIZED.getCode()));
        verifyNoInteractions(mapper, documents);
    }

    @Test
    void preservesBlankMerchantValidationBeforeCallingDependencies() {
        assertThatThrownBy(() -> service.delete(" ", DOCUMENT_ID))
                .isInstanceOfSatisfying(ServiceException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ApiResultEnum.PARAM_INVALID.getCode()));
        verifyNoInteractions(scopes, documents);
    }

    private void assertForbidden(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ServiceException.class,
                error -> assertThat(error.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
    }

    private MockMultipartFile syntheticFile() {
        return new MockMultipartFile("file", "fixture.pdf", "application/pdf",
                "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII));
    }
}
