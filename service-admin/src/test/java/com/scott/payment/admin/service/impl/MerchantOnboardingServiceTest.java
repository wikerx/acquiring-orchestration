package com.scott.payment.admin.service.impl;

import com.scott.payment.capability.governance.MerchantPaymentCapabilityReadinessService;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.scott.payment.admin.dto.merchant.AdminMerchantInfoDTO;
import com.scott.payment.admin.dto.merchant.MerchantOnboardingDTOs;
import com.scott.payment.admin.client.settlement.SettlementInternalClient;
import com.scott.payment.admin.dto.transaction.AdminSettlementDTOs.ProfileReadinessResponse;
import com.scott.payment.admin.entity.channel.ChannelEntities.MerchantChannelMidBindingDO;
import com.scott.payment.admin.entity.fee.FeeEntities.FeePlanDO;
import com.scott.payment.admin.entity.fee.FeeEntities.FeePlanVersionDO;
import com.scott.payment.admin.entity.merchant.MerchantOnboardingEntities.BizDocumentDO;
import com.scott.payment.admin.entity.merchant.MerchantOnboardingEntities.MerchantRelatedPersonDO;
import com.scott.payment.admin.entity.merchant.MerchantOnboardingEntities.MerchantReviewRecordDO;
import com.scott.payment.admin.mapper.BizDocumentMapper;
import com.scott.payment.admin.mapper.FeePlanMapper;
import com.scott.payment.admin.mapper.FeePlanVersionMapper;
import com.scott.payment.admin.mapper.MerchantChannelMidBindingMapper;
import com.scott.payment.admin.mapper.MerchantRelatedPersonMapper;
import com.scott.payment.admin.mapper.MerchantReviewRecordMapper;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.auth.entity.BaseMerchantInfoDO;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商户开户状态机单元测试，覆盖草稿初始化、审核决策和激活门禁
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
class MerchantOnboardingServiceTest {

    /**
     * 商户相关人员数据访问替身。
     */
    @Mock
    private MerchantRelatedPersonMapper relatedPersonMapper;

    /**
     * 合规资料元数据访问替身。
     */
    @Mock
    private BizDocumentMapper documentMapper;

    /**
     * 审核不可变记录数据访问替身。
     */
    @Mock
    private MerchantReviewRecordMapper reviewRecordMapper;

    /**
     * 商户费率方案数据访问替身。
     */
    @Mock
    private FeePlanMapper feePlanMapper;

    /**
     * 生效费率版本数据访问替身。
     */
    @Mock
    private FeePlanVersionMapper feePlanVersionMapper;

    /**
     * 商户渠道绑定数据访问替身。
     */
    @Mock
    private MerchantChannelMidBindingMapper channelMidBindingMapper;

    /**
     * 商户实际支付能力就绪检查替身。
     */
    @Mock
    private MerchantPaymentCapabilityReadinessService paymentCapabilityReadinessService;

    /**
     * 商户风险、限额和 3DS 就绪检查替身。
     */
    @Mock
    private MerchantRiskConfigurationReadinessService riskConfigurationReadinessService;

    /**
     * OpenAPI 技术接入就绪检查替身。
     */
    @Mock
    private MerchantTechnicalAccessReadinessService technicalAccessReadinessService;

    /**
     * 相关人员敏感字段加密替身。
     */
    @Mock
    private MerchantProfileSensitiveCrypto sensitiveCrypto;

    /**
     * 商户主账号开户替身。
     */
    @Mock
    private AdminMerchantPrimaryAccountProvisioningService primaryAccountProvisioningService;

    /**
     * 商户资金账户开户替身。
     */
    @Mock
    private AdminMerchantFundAccountProvisioningService fundAccountProvisioningService;

    /**
     * 结算档案 readiness 客户端替身。
     */
    @Mock
    private SettlementInternalClient settlementInternalClient;

    /**
     * 被测商户开户领域服务。
     */
    private MerchantOnboardingService service;

    /**
     * 初始化 MyBatis-Plus 元数据和被测服务。
     */
    @BeforeEach
    void setUp() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        assistant.setCurrentNamespace(getClass().getName());
        TableInfoHelper.initTableInfo(assistant, MerchantRelatedPersonDO.class);
        TableInfoHelper.initTableInfo(assistant, BizDocumentDO.class);
        TableInfoHelper.initTableInfo(assistant, MerchantReviewRecordDO.class);
        TableInfoHelper.initTableInfo(assistant, FeePlanDO.class);
        TableInfoHelper.initTableInfo(assistant, MerchantChannelMidBindingDO.class);
        service = new MerchantOnboardingService(
                relatedPersonMapper,
                documentMapper,
                reviewRecordMapper,
                feePlanMapper,
                feePlanVersionMapper,
                channelMidBindingMapper,
                paymentCapabilityReadinessService,
                riskConfigurationReadinessService,
                technicalAccessReadinessService,
                sensitiveCrypto,
                primaryAccountProvisioningService,
                fundAccountProvisioningService,
                settlementInternalClient);
    }

    /**
     * 只更改人员的居住国家时，保留同一商户该人员的其他历史目录值和证件密文。
     */
    @Test
    void shouldPreserveUnchangedDirectoryValuesWhenApprovingRelatedPersonUpdate() {
        MerchantRelatedPersonDO previous = new MerchantRelatedPersonDO();
        previous.setId(41L);
        previous.setNationality("uSa");
        previous.setResidenceCountry("CAN");
        previous.setIdType("legacyType");
        previous.setIdNumberCipher("synthetic-cipher");
        previous.setIdNumberMasked("X***1");
        MerchantOnboardingDTOs.RelatedPerson proposed = new MerchantOnboardingDTOs.RelatedPerson();
        proposed.setId(previous.getId());
        proposed.setFullName("Fixture Person");
        proposed.setNationality("uSa");
        proposed.setResidenceCountry("gbr");
        proposed.setIdType("legacyType");
        when(relatedPersonMapper.selectList(any())).thenReturn(List.of(previous));

        service.replaceApprovedRelatedPersons("M-TEST", List.of(proposed), LocalDateTime.of(2026, 1, 1, 0, 0));

        ArgumentCaptor<MerchantRelatedPersonDO> inserted = ArgumentCaptor.forClass(MerchantRelatedPersonDO.class);
        verify(relatedPersonMapper).insert(inserted.capture());
        assertThat(inserted.getValue().getNationality()).isEqualTo("uSa");
        assertThat(inserted.getValue().getResidenceCountry()).isEqualTo("GBR");
        assertThat(inserted.getValue().getIdType()).isEqualTo("legacyType");
        assertThat(inserted.getValue().getIdNumberCipher()).isEqualTo("synthetic-cipher");
        assertThat(inserted.getValue().getIdNumberMasked()).isEqualTo("X***1");
    }

    /**
     * 新商户必须以冻结草稿开始，不能在创建时直接成为运行态。
     */
    @Test
    void shouldInitializeMerchantAsFrozenDraft() {
        log.info("测试商户草稿初始化，关键输入: 后台新增商户");
        BaseMerchantInfoDO merchant = new BaseMerchantInfoDO();

        service.initializeDraft(merchant);

        assertThat(merchant.getApplicationNo()).startsWith("APP");
        assertThat(merchant.getOnboardingSource()).isEqualTo("ADMIN");
        assertThat(merchant.getOnboardingStatus()).isEqualTo(MerchantOnboardingService.ONBOARDING_DRAFT);
        assertThat(merchant.getReviewStatus()).isEqualTo(MerchantOnboardingService.REVIEW_NOT_SUBMITTED);
        assertThat(merchant.getActivationStatus()).isEqualTo(MerchantOnboardingService.ACTIVATION_NOT_READY);
        assertThat(merchant.getMerchantStatus()).isEqualTo(2);
        log.info("商户草稿初始化完成，结果: 冻结、未提交审核、未满足激活条件");
    }

    /**
     * 审核通过只改变审核状态，内部配置不完整时不能提前标记为可激活。
     */
    @Test
    void shouldKeepActivationNotReadyWhenReviewPassesWithoutConfiguration() {
        log.info("测试商户审核通过状态，关键输入: decision=PASS, 未配置费率和渠道");
        BaseMerchantInfoDO merchant = pendingMerchant();
        MerchantOnboardingDTOs.ReviewRequest request = new MerchantOnboardingDTOs.ReviewRequest();
        request.setDecision("PASS");

        login(9, 19);
        request.setReviewSubmissionId("42");
        when(reviewRecordMapper.selectList(any())).thenReturn(List.of(submission()));
        when(reviewRecordMapper.insert(any(MerchantReviewRecordDO.class))).thenReturn(1);
        service.review(merchant, request);

        assertThat(merchant.getOnboardingStatus()).isEqualTo(MerchantOnboardingService.ONBOARDING_APPROVED);
        assertThat(merchant.getReviewStatus()).isEqualTo(MerchantOnboardingService.REVIEW_PASSED);
        assertThat(merchant.getActivationStatus()).isEqualTo(MerchantOnboardingService.ACTIVATION_NOT_READY);
        verify(reviewRecordMapper).insert(org.mockito.ArgumentMatchers.argThat((MerchantReviewRecordDO row) ->
                "ONBOARDING_DECISION:42".equals(row.getCommandRequestId()) && "9".equals(row.getOperatorId())));
        verify(primaryAccountProvisioningService, never()).activateFullAccess(any());
        verify(fundAccountProvisioningService, never()).provision(any());
        log.info("商户审核通过状态完成，结果: 审核通过但激活仍被内部配置门禁阻止");
    }

    /**
     * 未通过审核时激活必须失败，且不得产生账号或资金账户副作用。
     */
    @Test
    void shouldRejectActivationBeforeReviewPasses() {
        log.info("测试商户激活审核门禁，关键输入: reviewStatus=PENDING");
        BaseMerchantInfoDO merchant = pendingMerchant();

        assertThatThrownBy(() -> service.activate(merchant))
                .hasMessageContaining("审核尚未通过");

        verify(primaryAccountProvisioningService, never()).activateFullAccess(any());
        verify(fundAccountProvisioningService, never()).provision(any());
        log.info("商户激活审核门禁完成，结果: 未通过审核不创建账号和资金账户");
    }

    /**
     * 审核、MCC、结算币种、风险、费率和渠道均就绪后才能完成激活。
     */
    @Test
    void shouldActivateMerchantAfterAllReadinessChecksPass() {
        log.info("测试商户完整激活，关键输入: 审核、费率和渠道均已就绪");
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_PASSED);
        merchant.setMerchantCategoryCode("5411");
        merchant.setSettlementCurrency("USD");
        merchant.setRiskLevel(2);
        FeePlanDO feePlan = new FeePlanDO();
        feePlan.setCurrentVersionId(8L);
        when(feePlanMapper.selectOne(any())).thenReturn(feePlan);
        when(feePlanVersionMapper.selectById(8L)).thenReturn(activeFeeVersion());
        when(channelMidBindingMapper.selectCount(any())).thenReturn(1L);
        when(paymentCapabilityReadinessService.evaluate(any(), any(), any()))
                .thenReturn(new MerchantPaymentCapabilityReadinessService.ReadinessResult(
                        1, 0, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
        ProfileReadinessResponse readiness = new ProfileReadinessResponse();
        readiness.setMerchantId(merchant.getMerchantId());
        readiness.setReady(true);
        when(settlementInternalClient.getProfileReadiness(merchant.getMerchantId())).thenReturn(readiness);
        when(technicalAccessReadinessService.evaluate(any(), any())).thenReturn(List.of());

        when(reviewRecordMapper.insert(any(MerchantReviewRecordDO.class))).thenReturn(1);
        service.activate(merchant);

        InOrder order = inOrder(primaryAccountProvisioningService, fundAccountProvisioningService, reviewRecordMapper);
        order.verify(primaryAccountProvisioningService).activateFullAccess(merchant);
        order.verify(fundAccountProvisioningService).provision(merchant);
        order.verify(reviewRecordMapper).insert(any(MerchantReviewRecordDO.class));
        assertThat(merchant.getMerchantStatus()).isEqualTo(1);
        assertThat(merchant.getOnboardingStatus()).isEqualTo(MerchantOnboardingService.ONBOARDING_ACTIVE);
        assertThat(merchant.getActivationStatus()).isEqualTo(MerchantOnboardingService.ACTIVATION_ACTIVE);
        log.info("商户完整激活完成，结果: 账号和资金账户按顺序幂等开户并进入运行态");
    }

    /**
     * 技术接入条件不完整时不得激活，即使业务配置已经全部就绪。
     */
    @Test
    void shouldRejectActivationWhenTechnicalAccessIsNotReady() {
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_PASSED);
        merchant.setMerchantCategoryCode("5411");
        merchant.setSettlementCurrency("USD");
        merchant.setRiskLevel(2);
        FeePlanDO feePlan = new FeePlanDO();
        feePlan.setCurrentVersionId(8L);
        when(feePlanMapper.selectOne(any())).thenReturn(feePlan);
        when(feePlanVersionMapper.selectById(8L)).thenReturn(activeFeeVersion());
        when(channelMidBindingMapper.selectCount(any())).thenReturn(1L);
        when(paymentCapabilityReadinessService.evaluate(any(), any(), any()))
                .thenReturn(new MerchantPaymentCapabilityReadinessService.ReadinessResult(
                        1, 0, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
        when(technicalAccessReadinessService.evaluate(any(), any()))
                .thenReturn(List.of("OPENAPI_IP_WHITELIST_NOT_READY"));
        ProfileReadinessResponse readiness = new ProfileReadinessResponse();
        readiness.setReady(true);
        when(settlementInternalClient.getProfileReadiness(merchant.getMerchantId())).thenReturn(readiness);

        assertThatThrownBy(() -> service.activate(merchant))
                .hasMessageContaining("IP 白名单");
        verify(primaryAccountProvisioningService, never()).activateFullAccess(any());
        verify(fundAccountProvisioningService, never()).provision(any());
    }

    /**
     * 支付能力数据暂不可读时，详情应返回稳定阻塞码且最终激活必须失败关闭。
     */
    @Test
    void shouldFailClosedWithoutBreakingDetailWhenPaymentReadinessIsUnavailable() {
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_PASSED);
        merchant.setMerchantCategoryCode("5411");
        merchant.setSettlementCurrency("USD");
        merchant.setRiskLevel(2);
        FeePlanDO feePlan = new FeePlanDO();
        feePlan.setCurrentVersionId(8L);
        when(feePlanMapper.selectOne(any())).thenReturn(feePlan);
        when(feePlanVersionMapper.selectById(8L)).thenReturn(activeFeeVersion());
        when(channelMidBindingMapper.selectCount(any())).thenReturn(1L);
        when(paymentCapabilityReadinessService.evaluate(any(), any(), any()))
                .thenThrow(new IllegalStateException("readiness storage unavailable"));
        ProfileReadinessResponse readiness = new ProfileReadinessResponse();
        readiness.setReady(true);
        when(settlementInternalClient.getProfileReadiness(merchant.getMerchantId())).thenReturn(readiness);
        AdminMerchantInfoDTO dto = new AdminMerchantInfoDTO();

        service.enrich(merchant, dto);

        assertThat(dto.getActivationReady()).isFalse();
        assertThat(dto.getReadinessIssues()).containsExactly("PAYMENT_CAPABILITY_READINESS_UNAVAILABLE");
        assertThatThrownBy(() -> service.activate(merchant))
                .hasMessageContaining("支付能力检查服务暂不可用");
        verify(primaryAccountProvisioningService, never()).activateFullAccess(any());
        verify(fundAccountProvisioningService, never()).provision(any());
    }

    /**
     * 已激活商户详情不应再次显示激活前配置问题。
     */
    @Test
    void shouldNotRecalculateReadinessForActiveMerchant() {
        log.info("测试已激活商户详情就绪状态，关键输入: activationStatus=ACTIVE");
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_PASSED);
        merchant.setOnboardingStatus(MerchantOnboardingService.ONBOARDING_ACTIVE);
        merchant.setActivationStatus(MerchantOnboardingService.ACTIVATION_ACTIVE);
        AdminMerchantInfoDTO dto = new AdminMerchantInfoDTO();

        service.enrich(merchant, dto);

        assertThat(dto.getActivationReady()).isTrue();
        assertThat(dto.getReadinessIssues()).isEmpty();
        verify(feePlanMapper, never()).selectOne(any());
        verify(channelMidBindingMapper, never()).selectCount(any());
        log.info("已激活商户详情就绪状态完成，结果: 不再重复执行激活门禁或展示阻塞项");
    }

    @Test
    void currentCapabilityProjectionKeepsActiveStatusAndDoesNotCoerceUnknownCount() {
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setActivationStatus(MerchantOnboardingService.ACTIVATION_ACTIVE);
        AdminMerchantInfoDTO dto = new AdminMerchantInfoDTO();
        var payout = new MerchantPaymentCapabilityReadinessService.ReadinessResult(
                1, 0, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        when(paymentCapabilityReadinessService.evaluateCurrent(any(), any(), any()))
                .thenReturn(new MerchantPaymentCapabilityReadinessService.CurrentReadinessResult(null, payout));

        service.enrich(merchant, dto);
        service.enrichCurrentPaymentCapabilities(merchant.getMerchantId(), dto);

        assertThat(dto.getActivationReady()).isTrue();
        assertThat(dto.getReadinessIssues()).isEmpty();
        assertThat(dto.getPaymentCapabilityReadiness()).isNull();
        var current = dto.getCurrentPaymentCapabilities();
        assertThat(current.acquiring().getEvaluationStatus().name()).isEqualTo("UNAVAILABLE");
        assertThat(current.acquiring().getActiveBindingCount()).isNull();
        assertThat(current.payout().getEvaluationStatus().name()).isEqualTo("EVALUATED");
        assertThat(current.payout().getActiveBindingCount()).isEqualTo(1);
        assertThat(current.payout().getExecutionStatus().name()).isEqualTo("NOT_CONNECTED");
        verify(paymentCapabilityReadinessService, never()).evaluate(any(), any(), any());
    }

    /**
     * 联系人资料未补齐时不得提交审核，草稿状态和审核记录均保持不变。
     */
    @Test
    void shouldRejectReviewSubmissionWithoutContactDetails() {
        log.info("测试商户提交审核联系人门禁，关键输入: 联系人姓名和邮箱为空");
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_NOT_SUBMITTED);
        merchant.setOnboardingStatus(MerchantOnboardingService.ONBOARDING_DRAFT);

        assertThatThrownBy(() -> service.submitForReview(merchant))
                .hasMessageContaining("联系人姓名")
                .hasMessageContaining("联系邮箱");

        assertThat(merchant.getOnboardingStatus()).isEqualTo(MerchantOnboardingService.ONBOARDING_DRAFT);
        assertThat(merchant.getReviewStatus()).isEqualTo(MerchantOnboardingService.REVIEW_NOT_SUBMITTED);
        verify(reviewRecordMapper, never()).insert(any(MerchantReviewRecordDO.class));
        log.info("商户提交审核联系人门禁完成，结果: 不完整草稿未进入待审核状态");
    }

    /**
     * 详情接口必须返回稳定问题编码，避免把中文展示文案固化到国际化接口契约。
     */
    @Test
    void shouldExposeStableReadinessIssueCodes() {
        log.info("测试商户详情就绪问题编码，关键输入: 未补齐开户资料的冻结草稿");
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_NOT_SUBMITTED);
        merchant.setOnboardingStatus(MerchantOnboardingService.ONBOARDING_DRAFT);
        AdminMerchantInfoDTO dto = new AdminMerchantInfoDTO();

        service.enrich(merchant, dto);

        assertThat(dto.getReadinessIssues())
                .contains("OPERATING_COUNTRY", "CONTACT_NAME", "BUSINESS_REGISTRATION_DOCUMENT")
                .doesNotContain("实际经营国家", "联系人姓名", "公司注册证书/营业执照");
        log.info("商户详情就绪问题编码完成，结果: DTO 仅返回稳定编码供前端国际化展示");
    }

    /**
     * 完整国际电话号码已包含国家区号，不应再要求历史拆分字段。
     */
    @Test
    void shouldAcceptCompleteContactPhoneWithoutLegacyCountryCode() {
        log.info("测试完整国际电话号码门禁，关键输入: contactPhone 已包含国家区号");
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_NOT_SUBMITTED);
        merchant.setOnboardingStatus(MerchantOnboardingService.ONBOARDING_DRAFT);
        merchant.setContactPhone("+14085550100");
        merchant.setPhoneCountryCode(null);
        AdminMerchantInfoDTO dto = new AdminMerchantInfoDTO();

        service.enrich(merchant, dto);

        assertThat(dto.getReadinessIssues()).doesNotContain("CONTACT_PHONE", "PHONE_COUNTRY_CODE");
        log.info("完整国际电话号码门禁完成，结果: 不再要求独立电话国家区号");
    }

    /**
     * 构造待审核商户，避免测试包含任何真实商户或联系信息。
     */
    private BaseMerchantInfoDO pendingMerchant() {
        BaseMerchantInfoDO merchant = new BaseMerchantInfoDO();
        merchant.setMerchantId("MTEST0001");
        merchant.setMerchantName("Test Merchant");
        merchant.setReviewStatus(MerchantOnboardingService.REVIEW_PENDING);
        merchant.setOnboardingStatus(MerchantOnboardingService.ONBOARDING_PENDING_REVIEW);
        merchant.setActivationStatus(MerchantOnboardingService.ACTIVATION_NOT_READY);
        merchant.setMerchantStatus(2);
        return merchant;
    }

    /**
     * 构造结算周期完整且已生效的商户费率版本。
     */
    private FeePlanVersionDO activeFeeVersion() {
        FeePlanVersionDO version = new FeePlanVersionDO();
        version.setVersionStatus("ACTIVE");
        version.setSettlementCurrency("USD");
        version.setInitialDelayUnit("T");
        version.setInitialDelayDays(2);
        version.setRegularDelayDays(2);
        version.setSettlementFrequency("DAILY");
        version.setFrequencyDay(null);
        return version;
    }

    /** 清理当前用例的认证上下文。 */
    @AfterEach
    void clearOperator() {
        InternalAuthContextHolder.clear();
    }

    /** 构造持有审核权的管理端操作者。 */
    private void login(long accountId, long userId) {
        InternalAuthAccount operator = new InternalAuthAccount();
        operator.setAppCode("ADMIN");
        operator.setAccountId(accountId);
        operator.setUserId(userId);
        operator.setPermissions(List.of("merchant:info:review"));
        InternalAuthContextHolder.set(operator);
    }

    /** 第一次提交的不可变开户轨迹。 */
    private MerchantReviewRecordDO submission() {
        MerchantReviewRecordDO record = new MerchantReviewRecordDO();
        record.setId(42L);
        record.setReviewScope("ONBOARDING");
        record.setReviewAction("SUBMIT");
        record.setFromStatus("NOT_SUBMITTED");
        record.setToStatus("PENDING");
        record.setOperatorAppCode("ADMIN");
        record.setOperatorId("8");
        record.setOperatorUserId(18L);
        return record;
    }

    /** 构造从详情取得指定提交编号的审核请求。 */
    private MerchantOnboardingDTOs.ReviewRequest decision(String id, String action) {
        MerchantOnboardingDTOs.ReviewRequest request = new MerchantOnboardingDTOs.ReviewRequest();
        request.setReviewSubmissionId(id);
        request.setDecision(action);
        request.setComment("资料核对");
        return request;
    }

    /** 同账号、同自然人以及未独立授权的账号均不能改变状态或准备资金账户。 */
    @Test
    void blocksMakerAndUnassignedReviewerBeforeProvisioning() {
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setSettlementCurrency("USD");
        when(reviewRecordMapper.selectList(any())).thenReturn(List.of(submission()));
        for (String action : List.of("PASS", "REJECT", "SUPPLEMENT")) {
            login(8, 18);
            assertThatThrownBy(() -> service.review(merchant, decision("42", action))).hasMessageContaining("提交人不能");
            login(9, 18);
            assertThatThrownBy(() -> service.review(merchant, decision("42", action))).hasMessageContaining("提交人不能");
        }
        login(9, 19);
        InternalAuthContextHolder.get().setPermissions(List.of("merchant:info:edit", "*:*:*"));
        assertThatThrownBy(() -> service.review(merchant, decision("42", "PASS"))).isInstanceOf(ServiceException.class);
        InternalAuthContextHolder.clear();
        assertThatThrownBy(() -> service.review(merchant, decision("42", "PASS"))).hasMessageContaining("操作人");
        assertThat(merchant.getReviewStatus()).isEqualTo("PENDING");
        verify(reviewRecordMapper, never()).insert(any(MerchantReviewRecordDO.class));
        verify(fundAccountProvisioningService, never()).provision(any());
    }

    /** 旧页面不能决定新轮次，无法核实的历史账号仅进入核对流程。 */
    @Test
    void verifiesHistoricalMakerAndRefusesStaleDecisions() {
        login(9, 19);
        BaseMerchantInfoDO merchant = pendingMerchant();
        MerchantReviewRecordDO historic = submission();
        historic.setOperatorAppCode(null);
        historic.setOperatorUserId(null);
        when(reviewRecordMapper.selectList(any())).thenReturn(List.of(historic));
        when(reviewRecordMapper.findHistoricalAdminUserId(8L)).thenReturn(null, 19L, 18L);
        assertThatThrownBy(() -> service.review(merchant, decision("42", "PASS"))).hasMessageContaining("人工核对");
        assertThatThrownBy(() -> service.review(merchant, decision("42", "PASS"))).hasMessageContaining("提交人不能");
        assertThatThrownBy(() -> service.review(merchant, decision(null, "PASS"))).hasMessageContaining("刷新");
        assertThatThrownBy(() -> service.review(merchant, decision("41", "PASS"))).hasMessageContaining("刷新");
        when(reviewRecordMapper.insert(any(MerchantReviewRecordDO.class))).thenReturn(1);
        service.review(merchant, decision("42", "SUPPLEMENT"));
        assertThat(merchant.getReviewStatus()).isEqualTo("SUPPLEMENT");
        assertThat(historic.getOperatorUserId()).isNull();
        assertThatThrownBy(() -> service.review(merchant, decision("42", "PASS"))).hasMessageContaining("待审核");
        verify(reviewRecordMapper).insert(any(MerchantReviewRecordDO.class));
    }

    /** 重复提交、轨迹缺失和非管理端身份都不能被解释为有效提交。 */
    @Test
    void refusesAmbiguousHistory() {
        login(9, 19);
        BaseMerchantInfoDO merchant = pendingMerchant();
        MerchantReviewRecordDO malformed = submission();
        malformed.setOperatorId("9999999999999999999");
        MerchantReviewRecordDO foreign = submission();
        foreign.setOperatorAppCode("MERCHANT");
        for (List<MerchantReviewRecordDO> rows : List.of(List.<MerchantReviewRecordDO>of(),
                List.of(malformed), List.of(foreign), List.of(submission(), submission()))) {
            when(reviewRecordMapper.selectList(any())).thenReturn(rows);
            assertThatThrownBy(() -> service.review(merchant, decision("42", "PASS"))).hasMessageContaining("人工核对");
        }
        verify(reviewRecordMapper, never()).insert(any(MerchantReviewRecordDO.class));
    }

    /** 补件重提保存新提交人，上一轮提交人可在单独获权后审核新轮次。 */
    @Test
    void resubmissionBindsDecisionToNewMaker() {
        login(9, 19);
        BaseMerchantInfoDO merchant = pendingMerchant();
        merchant.setReviewStatus("SUPPLEMENT");
        merchant.setOnboardingStatus("SUPPLEMENT_REQUIRED");
        merchant.setMerchantType("SOLE_TRADER");
        merchant.setIncorporationDate(LocalDate.of(2020, 1, 1));
        merchant.setExpectedMonthlyVolume(BigDecimal.TEN);
        merchant.setAverageTicket(BigDecimal.ONE);
        merchant.setRecurringPaymentFlag(0);
        merchant.setPresaleFlag(0);
        merchant.setDigitalGoodsFlag(0);
        merchant.setRestrictedBusinessFlag(0);
        merchant.setWebsiteLiveFlag(0);
        merchant.setOtherSalesUrl("https://example.test");
        merchant.setOperatingCountry("QA");
        merchant.setMerchantDescription("QA");
        merchant.setRegistrationNumber("QA");
        merchant.setLegalEntityType("QA");
        merchant.setIncorporationCountry("QA");
        merchant.setRegisteredCity("QA");
        merchant.setRegisteredAddress("QA");
        merchant.setContactName("QA");
        merchant.setContactEmail("QA");
        merchant.setContactPhone("QA");
        merchant.setBusinessModel("QA");
        merchant.setSalesChannels("QA");
        merchant.setProductsServices("QA");
        merchant.setTargetMarkets("QA");
        merchant.setCustomerType("QA");
        merchant.setTransactionCurrencies("QA");
        merchant.setExpectedVolumeCurrency("QA");
        MerchantRelatedPersonDO person = new MerchantRelatedPersonDO();
        person.setPersonRoles("LEGAL_REPRESENTATIVE");
        person.setIdNumberMasked("***");
        BizDocumentDO license = new BizDocumentDO();
        license.setDocumentType("BUSINESS_LICENSE");
        BizDocumentDO identity = new BizDocumentDO();
        identity.setDocumentType("LEGAL_REPRESENTATIVE_ID");
        when(relatedPersonMapper.selectList(any())).thenReturn(List.of(person));
        when(documentMapper.selectList(any())).thenReturn(List.of(license, identity));
        when(reviewRecordMapper.insert(any(MerchantReviewRecordDO.class))).thenReturn(1);
        service.submitForReview(merchant);
        ArgumentCaptor<MerchantReviewRecordDO> captor = ArgumentCaptor.forClass(MerchantReviewRecordDO.class);
        verify(reviewRecordMapper).insert(captor.capture());
        MerchantReviewRecordDO current = captor.getValue();
        assertThat(current.getOperatorId()).isEqualTo("9");
        assertThat(current.getOperatorUserId()).isEqualTo(19L);
        assertThat(current.getOperatorAppCode()).isEqualTo("ADMIN");
        current.setId(44L);
        MerchantReviewRecordDO previous = submission();
        previous.setReviewAction("SUPPLEMENT");
        previous.setToStatus("SUPPLEMENT");
        when(reviewRecordMapper.selectList(any())).thenReturn(List.of(current, previous));
        AdminMerchantInfoDTO dto = new AdminMerchantInfoDTO();
        service.enrich(merchant, dto);
        assertThat(dto.getReviewSubmissionId()).isEqualTo("44");
        assertThat(dto.getCurrentReviewSubmitter()).isTrue();
        assertThatThrownBy(() -> service.review(merchant, decision("44", "PASS"))).hasMessageContaining("提交人不能");
        login(8, 18);
        assertThatThrownBy(() -> service.review(merchant, decision("42", "PASS"))).hasMessageContaining("刷新");
        service.review(merchant, decision("44", "REJECT"));
        assertThat(merchant.getReviewStatus()).isEqualTo("REJECTED");
    }
}
