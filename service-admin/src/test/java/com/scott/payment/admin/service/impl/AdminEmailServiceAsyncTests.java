package com.scott.payment.admin.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailAccountSaveRequest;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailAccountTestRequest;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailSendRequest;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailSendResult;
import com.scott.payment.admin.entity.email.EmailEntities.EmailAccountDO;
import com.scott.payment.admin.entity.email.EmailEntities.EmailSendRecordDO;
import com.scott.payment.admin.entity.email.EmailEntities.EmailTemplateDO;
import com.scott.payment.admin.mapper.EmailAccountMapper;
import com.scott.payment.admin.mapper.EmailSendRecordMapper;
import com.scott.payment.admin.mapper.EmailTemplateMapper;
import com.scott.payment.admin.service.AdminConfigService;
import com.scott.payment.component.mq.email.EmailPayloadCrypto;
import com.scott.payment.component.db.email.model.EnabledEmailTemplateSnapshot;
import com.scott.payment.component.db.email.service.EnabledEmailTemplateCacheReader;
import com.scott.payment.component.mq.enums.EmailDeliveryStatus;
import com.scott.payment.component.mq.properties.EmailDeliveryProperties;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 Admin 业务邮件只写记录与 Outbox，不在请求线程调用 SMTP。
 */
class AdminEmailServiceAsyncTests {

    /**
     * 邮件账户查询依赖。
     */
    private EmailAccountMapper accountMapper;
    /**
     * 邮件模板查询依赖。
     */
    private EmailTemplateMapper templateMapper;
    /**
     * 邮件发送记录持久化依赖。
     */
    private EmailSendRecordMapper recordMapper;
    /**
     * 可靠 Outbox 入队依赖。
     */
    private AdminEmailDeliveryService deliveryService;
    /**
     * 用于断言请求线程未调用 SMTP 的适配器。
     */
    private AdminSmtpEmailSender smtpEmailSender;
    /**
     * 邮件正文加密依赖。
     */
    private EmailPayloadCrypto payloadCrypto;
    /**
     * 被测 Admin 邮件服务。
     */
    private AdminEmailServiceImpl emailService;
    private EnabledEmailTemplateCacheReader enabledTemplateCacheReader;
    /**
     * 准备阶段失败记录器，用于断言模板或账户配置异常仍可追踪。
     */
    private AdminEmailPreparationFailureRecorder preparationFailureRecorder;

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "email-service-test"),
                EmailAccountDO.class);
        accountMapper = mock(EmailAccountMapper.class);
        templateMapper = mock(EmailTemplateMapper.class);
        recordMapper = mock(EmailSendRecordMapper.class);
        deliveryService = mock(AdminEmailDeliveryService.class);
        smtpEmailSender = mock(AdminSmtpEmailSender.class);
        payloadCrypto = mock(EmailPayloadCrypto.class);
        enabledTemplateCacheReader = mock(EnabledEmailTemplateCacheReader.class);
        preparationFailureRecorder = mock(AdminEmailPreparationFailureRecorder.class);
        AdminConfigService configService = mock(AdminConfigService.class);
        when(configService.enabledConfigValues(any())).thenReturn(Map.of());
        EmailDeliveryProperties properties = new EmailDeliveryProperties();
        properties.setDefaultMaxRetryCount(3);
        emailService = new AdminEmailServiceImpl(accountMapper, templateMapper, recordMapper, configService,
                payloadCrypto, deliveryService, smtpEmailSender, properties,
                enabledTemplateCacheReader,
                mock(com.scott.payment.component.db.cache.service.ManagedCacheInvalidationCoordinator.class),
                preparationFailureRecorder);
    }

    @Test
    void shouldRecordClosedAuditWhenTemplatePreparationFails() {
        EmailSendRequest request = request();
        when(enabledTemplateCacheReader.findEnabled("LOGIN_NOTICE", "zh-CN")).thenReturn(null);

        assertThatThrownBy(() -> emailService.sendByTemplate(request))
                .isInstanceOf(RuntimeException.class);

        verify(preparationFailureRecorder).record(request, "EMAIL_CONFIGURATION_INVALID");
        verify(deliveryService, never()).enqueue(any());
    }

    @Test
    void paymentCapabilityEventReusesOriginalEmailAndRejectsDifferentPayload() {
        EmailSendRequest request = request();
        request.setBizType(AdminEmailDeliveryService.PAYMENT_CAPABILITY_BIZ_TYPE);
        byte[] key = new byte[32];
        byte[] payload = new byte[32];
        EmailSendRecordDO original = new EmailSendRecordDO();
        original.setId(91L);
        original.setBusinessNotificationPayloadHash(payload);
        when(recordMapper.findBusinessNotification(key)).thenReturn(original);

        assertThat(emailService.sendPaymentCapabilityNotification(request, key, payload).getRecordId()).isEqualTo(91L);
        byte[] changed = new byte[32];
        changed[0] = 1;
        assertThatThrownBy(() -> emailService.sendPaymentCapabilityNotification(request, key, changed))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class);
        assertThatThrownBy(() -> emailService.sendByTemplate(request))
                .hasMessageContaining("requires a business key");
        verify(recordMapper, never()).insert(any(EmailSendRecordDO.class));
        verify(deliveryService, never()).enqueue(any());
    }

    @Test
    void differentPaymentCapabilityEventsUseIndependentEmailNumbers() {
        EmailSendRequest request = request();
        request.setBizType(AdminEmailDeliveryService.PAYMENT_CAPABILITY_BIZ_TYPE);
        when(enabledTemplateCacheReader.findEnabled("LOGIN_NOTICE", "zh-CN")).thenReturn(templateSnapshot());
        when(accountMapper.selectOne(any())).thenReturn(account());
        byte[] first = new byte[32];
        byte[] second = new byte[32];
        second[0] = 1;

        emailService.sendPaymentCapabilityNotification(request, first, first);
        emailService.sendPaymentCapabilityNotification(request, second, second);

        var records = ArgumentCaptor.forClass(EmailSendRecordDO.class);
        verify(recordMapper, times(2)).insert(records.capture());
        assertThat(records.getAllValues()).extracting(EmailSendRecordDO::getEmailNo)
                .doesNotHaveDuplicates()
                .allSatisfy(number -> assertThat(number).matches("EMAIL_[0-9a-f-]{36}"));
        verify(deliveryService, times(2)).enqueue(any());
    }

    /**
     * 敏感变量配置非法时必须终止邮件准备并记录失败，不能把敏感值写入普通快照。
     */
    @Test
    void shouldRejectInvalidSensitiveVariableConfiguration() {
        EnabledEmailTemplateSnapshot snapshot = templateSnapshot();
        snapshot.setSensitiveVariableNames("{invalid-json");
        EmailSendRequest request = request();
        when(enabledTemplateCacheReader.findEnabled("LOGIN_NOTICE", "zh-CN")).thenReturn(snapshot);
        when(accountMapper.selectOne(any())).thenReturn(account());

        assertThatThrownBy(() -> emailService.sendByTemplate(request))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Sensitive variable names");

        verify(preparationFailureRecorder).record(request, "EMAIL_CONFIGURATION_INVALID");
        verify(recordMapper, never()).insert(any(EmailSendRecordDO.class));
        verify(deliveryService, never()).enqueue(any());
        verify(payloadCrypto, never()).encrypt(any());
    }

    @Test
    void shouldPersistEncryptedPendingRecordAndEnqueueWithoutSmtp() {
        when(enabledTemplateCacheReader.findEnabled("LOGIN_NOTICE", "zh-CN"))
                .thenReturn(templateSnapshot());
        when(accountMapper.selectOne(any())).thenReturn(account());
        when(payloadCrypto.encrypt("smtp1:" + account().deliveryBinding().fingerprint() + ":Hello 123456")).thenReturn("cipher-content");
        doAnswer(invocation -> {
            EmailSendRecordDO record = invocation.getArgument(0);
            record.setId(10L);
            return 1;
        }).when(recordMapper).insert(any(EmailSendRecordDO.class));

        EmailSendResult result = emailService.sendByTemplate(request());

        ArgumentCaptor<EmailSendRecordDO> recordCaptor = ArgumentCaptor.forClass(EmailSendRecordDO.class);
        verify(recordMapper).insert(recordCaptor.capture());
        EmailSendRecordDO record = recordCaptor.getValue();
        assertThat(record.getSendStatus()).isEqualTo(EmailDeliveryStatus.PENDING.getCode());
        assertThat(record.getMaxRetryCount()).isEqualTo(3);
        assertThat(record.getDeliveryContentCipher()).isEqualTo("smtp1:cipher-content");
        assertThat(record.getContentSnapshot()).isEqualTo("Hello ******");
        assertThat(record.getVariablesSnapshot()).doesNotContain("123456");
        ArgumentCaptor<Wrapper<EmailAccountDO>> accountQueryCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(accountMapper).selectOne(accountQueryCaptor.capture());
        assertThat(accountQueryCaptor.getValue().getSqlSegment()).contains("verify_status");
        verify(deliveryService).enqueue(record);
        verify(smtpEmailSender, never()).send(any(), any(), any(), any(Boolean.class));
        assertThat(result.getRecordId()).isEqualTo(10L);
        assertThat(result.getSendStatus()).isEqualTo(EmailDeliveryStatus.PENDING.getCode());
    }

    @Test
    void paymentInvitationEscapesBodyButKeepsSubjectAndSecretMasking() {
        var template = templateSnapshot();
        template.setContentType("HTML");
        template.setContentTemplate("<p>${name}</p><a href=\"${paymentUrl}\">Pay</a>");
        template.setSubjectTemplate("${name}");
        template.setSensitiveVariableNames("[\"paymentUrl\"]");
        when(enabledTemplateCacheReader.findEnabled("LOGIN_NOTICE", "zh-CN")).thenReturn(template);
        when(accountMapper.selectOne(any())).thenReturn(account());
        EmailSendRequest request = request();
        request.setHtmlEscapeVariables(true);
        request.setVariables(Map.of("name", "<script>alert(1)</script>", "paymentUrl", "https://pay.example.invalid/l/private"));
        emailService.sendByTemplate(request);
        var content = ArgumentCaptor.forClass(String.class);
        verify(payloadCrypto).encrypt(content.capture());
        assertThat(content.getValue()).contains("&lt;script&gt;").doesNotContain("<script>");
        var row = ArgumentCaptor.forClass(EmailSendRecordDO.class);
        verify(recordMapper).insert(row.capture());
        assertThat(row.getValue().getSubject()).isEqualTo("<script>alert(1)</script>");
        assertThat(row.getValue().getContentSnapshot()).doesNotContain("/l/private", "<script>");
        assertThat(row.getValue().getVariablesSnapshot()).doesNotContain("/l/private");
    }

    @Test
    void shouldExplicitlyClearPreviousAccountErrorAfterSuccessfulTestEmail() {
        EmailAccountDO account = account();
        account.setLastErrorMessage("previous failure");
        when(accountMapper.update(isNull(EmailAccountDO.class), any())).thenReturn(1);
        when(accountMapper.selectOne(any())).thenReturn(account);
        doAnswer(invocation -> {
            EmailSendRecordDO record = invocation.getArgument(0);
            record.setId(11L);
            return 1;
        }).when(recordMapper).insert(any(EmailSendRecordDO.class));

        EmailAccountTestRequest request = new EmailAccountTestRequest();
        request.setToEmail("masked@example.invalid");

        EmailSendResult result = emailService.sendTestEmail(20L, request);

        assertThat(result.getSendStatus()).isEqualTo(EmailDeliveryStatus.SUCCESS.getCode());
        ArgumentCaptor<LambdaUpdateWrapper<EmailAccountDO>> updateCaptor = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(accountMapper).update(isNull(EmailAccountDO.class), updateCaptor.capture());
        assertThat(updateCaptor.getValue().getSqlSet())
                .contains("verify_status", "last_test_time", "last_error_message");
        verify(accountMapper, never()).updateById(account);
    }

    private EmailTemplateDO template() {
        EmailTemplateDO template = new EmailTemplateDO();
        template.setTemplateCode("LOGIN_NOTICE");
        template.setTemplateName("Login notice");
        template.setSceneCode("COMMON");
        template.setLocale("zh-CN");
        template.setSubjectTemplate("Notice ${otp}");
        template.setContentTemplate("Hello ${otp}");
        template.setContentType("HTML");
        template.setSensitiveVariableNames("[\"otp\"]");
        template.setStatus(1);
        template.setDeleted(0L);
        return template;
    }

    private EnabledEmailTemplateSnapshot templateSnapshot() {
        EmailTemplateDO template = template();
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
        snapshot.setVariableSchema(template.getVariableSchema());
        snapshot.setSensitiveVariableNames(template.getSensitiveVariableNames());
        return snapshot;
    }

    private EmailAccountDO account() {
        EmailAccountDO account = new EmailAccountDO();
        account.setId(20L);
        account.setDeleted(0L);
        account.setVerifyStatus(1);
        account.setStatus(1);
        account.setAccountCode("ADMIN_DEFAULT");
        account.setAppCode("ADMIN");
        account.setProviderType("SMTP");
        account.setFromName("System");
        account.setFromEmail("masked@example.invalid");
        return account;
    }

    private EmailSendRequest request() {
        EmailSendRequest request = new EmailSendRequest();
        request.setAppCode("ADMIN");
        request.setTemplateCode("LOGIN_NOTICE");
        request.setSceneCode("COMMON");
        request.setLocale("zh-CN");
        request.setToEmails(List.of("masked@example.invalid"));
        request.setVariables(Map.of("otp", "123456"));
        return request;
    }
    /**
     * 编辑认证目的端必须主动提供凭据，并在重新验证之前停止正常投递。
     */
    @Test
    void editingDestinationRequiresCredentialAndRevokesVerification() {
        EmailAccountSaveRequest edit = new EmailAccountSaveRequest();
        edit.setSmtpHost("new.example.invalid");
        edit.setSmtpPort(465);
        edit.setSmtpAuthRequired(1);
        edit.setSmtpUsername("qa");
        when(accountMapper.selectOne(any())).thenAnswer(invocation -> account());
        assertThatThrownBy(() -> emailService.updateAccount(20L, edit)).hasMessageContaining("SMTP");
        verify(accountMapper, never()).update(any(EmailAccountDO.class), any());
        when(accountMapper.update(any(EmailAccountDO.class), any())).thenReturn(1);
        edit.setSmtpPassword("synthetic");
        when(payloadCrypto.encrypt("synthetic")).thenReturn("synthetic-cipher");
        assertThat(emailService.updateAccount(20L, edit).getVerifyStatus()).isZero();
    }

    /**
     * 测试期间配置被修改时，旧测试结果不能覆盖新配置。
     */
    @Test
    void staleConnectionTestCannotApproveChangedAccount() {
        when(accountMapper.selectOne(any())).thenReturn(account());
        EmailAccountTestRequest request = new EmailAccountTestRequest();
        request.setToEmail("fixture@example.invalid");
        assertThatThrownBy(() -> emailService.sendTestEmail(20L, request)).hasMessageContaining("重新验证");
    }

    /**
     * 模拟已排队邮件在认证信息切换后被消费。仅同一已验证配置能打开正文，不能按账号 ID 重新绑定。
     */
    @Test
    void queuedBodyIsBoundToVerifiedTransportAndCredential() {
        EmailAccountDO sender = account();
        sender.setSmtpAuthRequired(1);
        sender.setSmtpHost("first.example.invalid");
        sender.setSmtpPort(465);
        sender.setEncryptionType("SSL");
        sender.setSmtpUsername("qa");
        sender.setSmtpPasswordCipher("synthetic-v1");
        EmailPayloadCrypto crypto = new EmailPayloadCrypto("test-key-never-used-for-delivery");
        String envelope = sender.deliveryBinding().seal(crypto, "synthetic-body");
        assertThat(envelope).doesNotContain("synthetic-body", "first.example.invalid", "synthetic-v1");
        sender.setAccountName("renamed");
        assertThat(sender.deliveryBinding().open(crypto, envelope)).isEqualTo("synthetic-body");
        sender.setSmtpHost("second.example.invalid");
        assertThat(sender.deliveryBinding().open(crypto, envelope)).isNull();
        sender.setSmtpHost("first.example.invalid");
        sender.setVerifyStatus(0);
        assertThat(sender.deliveryBinding().open(crypto, envelope)).isNull();
        sender.setVerifyStatus(1);
        sender.setSmtpPasswordCipher("synthetic-v2");
        assertThat(sender.deliveryBinding().open(crypto, envelope)).isNull();
        assertThat(sender.deliveryBinding().open(crypto, crypto.encrypt("old-content"))).isNull();
    }
}
