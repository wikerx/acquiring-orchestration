package com.scott.payment.merchant.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scott.payment.component.mq.email.EmailPayloadCrypto;
import com.scott.payment.component.db.email.model.EnabledEmailTemplateSnapshot;
import com.scott.payment.component.db.email.service.EnabledEmailTemplateCacheReader;
import com.scott.payment.component.mq.enums.EmailDeliveryStatus;
import com.scott.payment.component.mq.properties.EmailDeliveryProperties;
import com.scott.payment.merchant.entity.email.MerchantEmailEntities.MerchantEmailAccountDO;
import com.scott.payment.merchant.entity.email.MerchantEmailEntities.MerchantEmailSendRecordDO;
import com.scott.payment.merchant.entity.email.MerchantEmailEntities.MerchantEmailTemplateDO;
import com.scott.payment.merchant.mapper.MerchantEmailAccountMapper;
import com.scott.payment.merchant.mapper.MerchantEmailSendRecordMapper;
import com.scott.payment.merchant.service.MerchantTemplateEmailService.MerchantEmailSendCommand;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 Merchant 模板邮件只保存加密记录并进入可靠队列。
 */
class MerchantTemplateEmailServiceAsyncTests {

    @Test
    void shouldPersistEncryptedPendingRecordAndEnqueue() {
        MerchantEmailAccountMapper accountMapper = mock(MerchantEmailAccountMapper.class);
        MerchantEmailSendRecordMapper recordMapper = mock(MerchantEmailSendRecordMapper.class);
        EnabledEmailTemplateCacheReader enabledTemplateCacheReader =
                mock(EnabledEmailTemplateCacheReader.class);
        EmailPayloadCrypto payloadCrypto = mock(EmailPayloadCrypto.class);
        MerchantEmailDeliveryService deliveryService = mock(MerchantEmailDeliveryService.class);
        EmailDeliveryProperties properties = new EmailDeliveryProperties();
        properties.setDefaultMaxRetryCount(3);
        MerchantTemplateEmailServiceImpl service = new MerchantTemplateEmailServiceImpl(
                accountMapper, recordMapper, new ObjectMapper(), payloadCrypto,
                deliveryService, properties, enabledTemplateCacheReader);
        when(enabledTemplateCacheReader.findEnabled("MFA_CODE", "zh-CN"))
                .thenReturn(templateSnapshot());
        when(accountMapper.selectOne(any())).thenReturn(account());
        when(payloadCrypto.encrypt("smtp1:" + account().deliveryBinding().fingerprint() + ":Code 123456")).thenReturn("cipher-content");
        doAnswer(invocation -> {
            MerchantEmailSendRecordDO record = invocation.getArgument(0);
            record.setId(10L);
            return 1;
        }).when(recordMapper).insert(any(MerchantEmailSendRecordDO.class));

        service.sendByTemplate(new MerchantEmailSendCommand(
                "MERCHANT", "M100", "M100", "Merchant", "MFA_CODE", "MERCHANT_MFA", "zh-CN",
                List.of("masked@example.invalid"), Map.of("otp", "123456"), "MERCHANT_MFA", "10"));

        ArgumentCaptor<MerchantEmailSendRecordDO> recordCaptor = ArgumentCaptor.forClass(MerchantEmailSendRecordDO.class);
        verify(recordMapper).insert(recordCaptor.capture());
        MerchantEmailSendRecordDO record = recordCaptor.getValue();
        assertThat(record.getSendStatus()).isEqualTo(EmailDeliveryStatus.PENDING.getCode());
        assertThat(record.getMaxRetryCount()).isEqualTo(3);
        assertThat(record.getDeliveryContentCipher()).isEqualTo("smtp1:cipher-content");
        assertThat(record.getContentSnapshot()).isEqualTo("Code ******");
        assertThat(record.getVariablesSnapshot()).doesNotContain("123456");
        verify(deliveryService).enqueue(record);
    }

    @Test
    void shouldEscapeDynamicValuesInHtmlContentButKeepSubjectPlainText() {
        MerchantEmailAccountMapper accountMapper = mock(MerchantEmailAccountMapper.class);
        MerchantEmailSendRecordMapper recordMapper = mock(MerchantEmailSendRecordMapper.class);
        EnabledEmailTemplateCacheReader templateReader = mock(EnabledEmailTemplateCacheReader.class);
        EmailPayloadCrypto payloadCrypto = mock(EmailPayloadCrypto.class);
        MerchantEmailDeliveryService deliveryService = mock(MerchantEmailDeliveryService.class);
        MerchantTemplateEmailServiceImpl service = new MerchantTemplateEmailServiceImpl(
                accountMapper, recordMapper, new ObjectMapper(), payloadCrypto,
                deliveryService, new EmailDeliveryProperties(), templateReader);
        EnabledEmailTemplateSnapshot template = templateSnapshot();
        template.setSubjectTemplate("Hello ${name}");
        template.setContentTemplate("<p>${name}</p><a href=\"${verificationUrl}\">open</a>");
        template.setSensitiveVariableNames("[]");
        when(templateReader.findEnabled("MFA_CODE", "zh-CN")).thenReturn(template);
        when(accountMapper.selectOne(any())).thenReturn(account());
        when(payloadCrypto.encrypt(anyString())).thenReturn("cipher-content");

        service.sendByTemplate(new MerchantEmailSendCommand(
                "MERCHANT", "M100", "M100", "Merchant", "MFA_CODE", "MERCHANT_MFA", "zh-CN",
                List.of("masked@example.invalid"),
                Map.of("name", "<img src=x onerror=\"alert(1)\">",
                        "verificationUrl", "https://merchant.example/verify?requestId=1&source=email"),
                "MERCHANT_MFA", "11"));

        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(payloadCrypto).encrypt(contentCaptor.capture());
        assertThat(contentCaptor.getValue())
                .contains("&lt;img src=x onerror=&quot;alert(1)&quot;&gt;")
                .contains("requestId=1&amp;source=email")
                .doesNotContain("<img");
        ArgumentCaptor<MerchantEmailSendRecordDO> recordCaptor = ArgumentCaptor.forClass(MerchantEmailSendRecordDO.class);
        verify(recordMapper).insert(recordCaptor.capture());
        assertThat(recordCaptor.getValue().getSubject())
                .isEqualTo("Hello <img src=x onerror=\"alert(1)\">");
    }

    @Test
    void shouldPersistSuppressedEmailAsCancelledAndStillWriteOutbox() {
        MerchantEmailAccountMapper accountMapper = mock(MerchantEmailAccountMapper.class);
        MerchantEmailSendRecordMapper recordMapper = mock(MerchantEmailSendRecordMapper.class);
        EnabledEmailTemplateCacheReader templateReader = mock(EnabledEmailTemplateCacheReader.class);
        EmailPayloadCrypto payloadCrypto = mock(EmailPayloadCrypto.class);
        MerchantEmailDeliveryService deliveryService = mock(MerchantEmailDeliveryService.class);
        MerchantTemplateEmailServiceImpl service = new MerchantTemplateEmailServiceImpl(
                accountMapper, recordMapper, new ObjectMapper(), payloadCrypto,
                deliveryService, new EmailDeliveryProperties(), templateReader);
        when(templateReader.findEnabled("MFA_CODE", "zh-CN")).thenReturn(templateSnapshot());
        when(accountMapper.selectOne(any())).thenReturn(account());
        when(payloadCrypto.encrypt("smtp1:" + account().deliveryBinding().fingerprint() + ":Code 123456")).thenReturn("cipher-content");

        service.prepareSuppressedByTemplate(new MerchantEmailSendCommand(
                "MERCHANT", "M100", "M100", "Merchant", "MFA_CODE", "MERCHANT_MFA", "zh-CN",
                List.of(), Map.of("otp", "123456"), "PASSWORD_RESET", "virtual-1"));

        ArgumentCaptor<MerchantEmailSendRecordDO> recordCaptor = ArgumentCaptor.forClass(MerchantEmailSendRecordDO.class);
        verify(recordMapper).insert(recordCaptor.capture());
        MerchantEmailSendRecordDO record = recordCaptor.getValue();
        assertThat(record.getSendStatus()).isEqualTo(EmailDeliveryStatus.CANCELLED.getCode());
        assertThat(record.getToEmails()).isEqualTo("[]");
        assertThat(record.getMaxRetryCount()).isZero();
        assertThat(record.getDeliveryContentCipher()).isEqualTo("smtp1:cipher-content");
        verify(deliveryService).enqueue(record);
    }

    /**
     * 非法敏感变量配置必须形成明确的准备失败记录，不能按无敏感字段继续发送。
     */
    @Test
    void shouldRecordPreparationFailureWhenSensitiveVariableConfigurationIsInvalid() {
        MerchantEmailAccountMapper accountMapper = mock(MerchantEmailAccountMapper.class);
        MerchantEmailSendRecordMapper recordMapper = mock(MerchantEmailSendRecordMapper.class);
        EnabledEmailTemplateCacheReader templateReader = mock(EnabledEmailTemplateCacheReader.class);
        EmailPayloadCrypto payloadCrypto = mock(EmailPayloadCrypto.class);
        MerchantEmailDeliveryService deliveryService = mock(MerchantEmailDeliveryService.class);
        MerchantTemplateEmailServiceImpl service = new MerchantTemplateEmailServiceImpl(
                accountMapper, recordMapper, new ObjectMapper(), payloadCrypto,
                deliveryService, new EmailDeliveryProperties(), templateReader);
        EnabledEmailTemplateSnapshot template = templateSnapshot();
        template.setSensitiveVariableNames("not-json");
        when(templateReader.findEnabled("MFA_CODE", "zh-CN")).thenReturn(template);
        when(accountMapper.selectOne(any())).thenReturn(account());

        service.sendByTemplate(new MerchantEmailSendCommand(
                "MERCHANT", "M100", "M100", "Merchant", "MFA_CODE", "MERCHANT_MFA", "zh-CN",
                List.of("masked@example.invalid"), Map.of("otp", "123456"), "MERCHANT_MFA", "12"));

        ArgumentCaptor<MerchantEmailSendRecordDO> recordCaptor =
                ArgumentCaptor.forClass(MerchantEmailSendRecordDO.class);
        verify(recordMapper).insert(recordCaptor.capture());
        MerchantEmailSendRecordDO record = recordCaptor.getValue();
        assertThat(record.getSendStatus()).isEqualTo(EmailDeliveryStatus.CLOSED.getCode());
        assertThat(record.getErrorCode()).isEqualTo("EMAIL_PREPARATION_FAILED");
        assertThat(record.getErrorMessage()).contains("sensitive variable configuration is invalid");
        verify(payloadCrypto, never()).encrypt(anyString());
        verify(deliveryService, never()).enqueue(any());
    }

    private MerchantEmailTemplateDO template() {
        MerchantEmailTemplateDO template = new MerchantEmailTemplateDO();
        template.setTemplateCode("MFA_CODE");
        template.setTemplateName("MFA code");
        template.setSceneCode("MERCHANT_MFA");
        template.setLocale("zh-CN");
        template.setSubjectTemplate("Code ${otp}");
        template.setContentTemplate("Code ${otp}");
        template.setContentType("HTML");
        template.setSensitiveVariableNames("[\"otp\"]");
        return template;
    }

    private EnabledEmailTemplateSnapshot templateSnapshot() {
        MerchantEmailTemplateDO template = template();
        EnabledEmailTemplateSnapshot snapshot = new EnabledEmailTemplateSnapshot();
        snapshot.setId(template.getId());
        snapshot.setTemplateCode(template.getTemplateCode());
        snapshot.setTemplateName(template.getTemplateName());
        snapshot.setAppCode(template.getAppCode());
        snapshot.setSceneCode(template.getSceneCode());
        snapshot.setLocale(template.getLocale());
        snapshot.setSubjectTemplate(template.getSubjectTemplate());
        snapshot.setContentType(template.getContentType());
        snapshot.setContentTemplate(template.getContentTemplate());
        snapshot.setSensitiveVariableNames(template.getSensitiveVariableNames());
        return snapshot;
    }

    private MerchantEmailAccountDO account() {
        MerchantEmailAccountDO account = new MerchantEmailAccountDO();
        account.setId(20L);
        account.setDeleted(0L);
        account.setVerifyStatus(1);
        account.setStatus(1);
        account.setAccountCode("MERCHANT_DEFAULT");
        account.setProviderType("SMTP");
        account.setFromName("System");
        account.setFromEmail("masked@example.invalid");
        return account;
    }
}
