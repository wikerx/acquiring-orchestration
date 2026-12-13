package com.scott.payment.admin.api.auth;

import com.scott.payment.admin.api.email.AdminEmailAccountController;
import com.scott.payment.admin.api.merchant.AdminMerchantInfoController;
import com.scott.payment.admin.application.email.AdminEmailApplicationService;
import com.scott.payment.admin.application.merchant.AdminMerchantInfoApplicationService;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailAccountSaveRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantResponseKeyRequest;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.web.operation.aspect.OperationLogAspect;
import com.scott.payment.component.web.operation.dto.OperationLogRecord;
import com.scott.payment.component.web.operation.service.OperationLogPublisher;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 凭据维护接口经过正式审计切面后只发布操作元数据。
 */
class AdminCredentialAuditContractTest {

    /**
     * 成功新增、成功修改及失败的密钥维护都继续发布审计，凭据不会进入审计消息。
     */
    @Test
    void publishesMetadataWithoutCredentialBodiesOnSuccessOrFailure() {
        var publisher = mock(OperationLogPublisher.class);
        var beans = new StaticListableBeanFactory(Map.of("publisher", publisher));
        var aspect = new OperationLogAspect(beans.getBeanProvider(OperationLogPublisher.class));
        var emailApplication = mock(AdminEmailApplicationService.class);
        AdminEmailAccountController email = audited(new AdminEmailAccountController(emailApplication), aspect);
        var merchantApplication = mock(AdminMerchantInfoApplicationService.class);
        AdminMerchantInfoController merchant = audited(new AdminMerchantInfoController(merchantApplication), aspect);

        var emailRequest = new EmailAccountSaveRequest();
        emailRequest.setSmtpPassword("synthetic-smtp-test-value");
        var merchantRequest = new AdminMerchantResponseKeyRequest();
        merchantRequest.setPrivateKeyPkcs8Base64("synthetic-private-test-value");
        when(merchantApplication.updateMerchantResponseKey("M1001", merchantRequest)).thenThrow(
                new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "synthetic-private-test-value"));
        var operator = new InternalAuthAccount();
        operator.setAccountId(77L);
        operator.setAppCode("ADMIN");
        InternalAuthContextHolder.set(operator);
        try {
            email.createAccount(emailRequest);
            email.updateAccount(12L, emailRequest);
            assertThatThrownBy(() -> merchant.updateMerchantResponseKey("M1001", merchantRequest))
                    .isInstanceOf(ServiceException.class);
        } finally {
            InternalAuthContextHolder.clear();
        }

        var records = ArgumentCaptor.forClass(OperationLogRecord.class);
        verify(publisher, times(3)).publish(records.capture());
        assertThat(records.getAllValues()).extracting(OperationLogRecord::getOperationName)
                .containsExactly("新增邮件发件账户", "修改邮件发件账户", "更新商户响应公钥");
        assertThat(records.getAllValues()).allSatisfy(record -> {
            assertThat(record.getOperatorId()).isEqualTo("77");
            assertThat(record.getRequestParam()).isNull();
            assertThat(record.getResponseResult()).isNull();
        });
        assertThat(records.getValue().getErrorMsg()).isEqualTo("ServiceException");
    }

    /**
     * 直接通过 Spring 审计代理调用真实控制器方法，外部业务使用测试替身。
     */
    private <T> T audited(T controller, OperationLogAspect aspect) {
        var factory = new AspectJProxyFactory(controller);
        factory.addAspect(aspect);
        return factory.getProxy();
    }
}
