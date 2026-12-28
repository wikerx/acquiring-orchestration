package com.scott.payment.admin.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.component.db.constant.DataSourceName;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.scott.payment.admin.constant.SystemConfigKeys;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailAccountQuery;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailAccountResponse;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailAccountSaveRequest;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailAccountTestRequest;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailRecordQuery;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailRecordResponse;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailSendRequest;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailSendResult;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailTemplatePreviewRequest;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailTemplatePreviewResponse;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailTemplateQuery;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailTemplateResponse;
import com.scott.payment.admin.dto.email.EmailDTOs.EmailTemplateSaveRequest;
import com.scott.payment.admin.entity.email.EmailEntities.EmailAccountDO;
import com.scott.payment.admin.entity.email.EmailEntities.EmailSendRecordDO;
import com.scott.payment.admin.entity.email.EmailEntities.EmailTemplateDO;
import com.scott.payment.admin.mapper.EmailAccountMapper;
import com.scott.payment.admin.mapper.EmailSendRecordMapper;
import com.scott.payment.admin.mapper.EmailTemplateMapper;
import com.scott.payment.admin.service.AdminConfigService;
import com.scott.payment.admin.service.AdminEmailService;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.cache.PaymentCacheNames;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.db.cache.service.ManagedCacheInvalidationCoordinator;
import com.scott.payment.component.db.email.model.EnabledEmailTemplateSnapshot;
import com.scott.payment.component.db.email.service.EnabledEmailTemplateCacheReader;
import com.scott.payment.component.db.email.support.EmailTemplateCacheKey;
import com.scott.payment.component.mq.email.EmailDeliveryFailureSummary;
import com.scott.payment.component.mq.email.EmailPayloadCrypto;
import com.scott.payment.component.mq.enums.EmailDeliveryStatus;
import com.scott.payment.component.mq.properties.EmailDeliveryProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 管理邮件账户、模板和发送记录；业务邮件只冻结加密记录与 Outbox，测试邮箱保留显式同步发送
 */
@Service
public class AdminEmailServiceImpl implements AdminEmailService {

    private static final long NOT_DELETED = 0L;
    private static final int ENABLED = 1;
    private static final int DISABLED = 0;
    private static final int YES = 1;
    private static final int NO = 0;
    private static final int VERIFY_UNVERIFIED = 0;
    private static final int VERIFY_SUCCESS = 1;
    private static final int VERIFY_FAILED = 2;
    private static final int SEND_PENDING = EmailDeliveryStatus.PENDING.getCode();
    /**
     * 同步测试邮件发送过程中使用的中间状态。
     */
    private static final int SEND_SENDING = EmailDeliveryStatus.SENDING.getCode();
    private static final int SEND_SUCCESS = EmailDeliveryStatus.SUCCESS.getCode();
    private static final int SEND_FAILED = EmailDeliveryStatus.CLOSED.getCode();
    private static final String COMMON_SCENE = "COMMON";
    /**
     * 全局通用发件账户应用编码，用于没有应用专属发件账户时兜底。
     */
    private static final String APP_COMMON = "COMMON";
    private static final String SCOPE_SYSTEM = "SYSTEM";
    private static final String SCOPE_MERCHANT = "MERCHANT";
    private static final String SMTP_PROVIDER = "SMTP";
    private static final String DEFAULT_LOCALE = "zh-CN";
    private static final String CONTENT_HTML = "HTML";
    private static final Pattern TEMPLATE_VARIABLE_PATTERN = Pattern.compile("\\$\\{([A-Za-z][A-Za-z0-9_]*)}");

    /**
     * 邮件模板变量名称允许的格式，防止无效敏感变量配置绕过快照脱敏。
     */
    private static final Pattern VARIABLE_NAME_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private final EmailAccountMapper accountMapper;
    private final EmailTemplateMapper templateMapper;
    private final EmailSendRecordMapper recordMapper;
    /**
     * 系统参数配置服务，用于邮件模板注入平台访问地址等公共变量。
     */
    private final AdminConfigService adminConfigService;
    /**
     * 邮件正文和 SMTP 密码的运行时密钥加密组件。
     */
    private final EmailPayloadCrypto payloadCrypto;
    /**
     * Admin 邮件异步投递编排。
     */
    private final AdminEmailDeliveryService deliveryService;
    /**
     * 测试邮箱场景使用的同步 SMTP 边界。
     */
    private final AdminSmtpEmailSender smtpEmailSender;
    /**
     * 邮件默认重试配置。
     */
    private final EmailDeliveryProperties deliveryProperties;
    /**
     * 跨系统已启用邮件模板快照读取器。
     */
    private final EnabledEmailTemplateCacheReader enabledTemplateCacheReader;
    /**
     * 已启用邮件模板缓存的事务门禁与 Outbox 可靠失效协调器。
     */
    private final ManagedCacheInvalidationCoordinator cacheInvalidationCoordinator;
    /**
     * 邮件准备事务失败后的独立失败记录器。
     */
    private final AdminEmailPreparationFailureRecorder preparationFailureRecorder;

    /**
     * 创建管理端邮件配置与发送记录服务。
     */
    public AdminEmailServiceImpl(EmailAccountMapper accountMapper,
                                 EmailTemplateMapper templateMapper,
                                 EmailSendRecordMapper recordMapper,
                                 AdminConfigService adminConfigService,
                                 EmailPayloadCrypto payloadCrypto,
                                 AdminEmailDeliveryService deliveryService,
                                 AdminSmtpEmailSender smtpEmailSender,
                                 EmailDeliveryProperties deliveryProperties,
                                 EnabledEmailTemplateCacheReader enabledTemplateCacheReader,
                                 ManagedCacheInvalidationCoordinator cacheInvalidationCoordinator,
                                 AdminEmailPreparationFailureRecorder preparationFailureRecorder) {
        this.accountMapper = accountMapper;
        this.templateMapper = templateMapper;
        this.recordMapper = recordMapper;
        this.adminConfigService = adminConfigService;
        this.payloadCrypto = payloadCrypto;
        this.deliveryService = deliveryService;
        this.smtpEmailSender = smtpEmailSender;
        this.deliveryProperties = deliveryProperties;
        this.enabledTemplateCacheReader = enabledTemplateCacheReader;
        this.cacheInvalidationCoordinator = cacheInvalidationCoordinator;
        this.preparationFailureRecorder = preparationFailureRecorder;
    }

    /**
     * 分页查询发件账户并转换为不含 SMTP 密码明文的管理端视图。
     *
     * @param query 账户编码、应用、商户、状态和分页条件
     * @return 发件账户分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<EmailAccountResponse> pageAccounts(EmailAccountQuery query) {
        EmailAccountQuery safeQuery = query == null ? new EmailAccountQuery() : query;
        Page<EmailAccountDO> page = accountMapper.selectPage(
                new Page<>(safeQuery.safePageNo(), safeQuery.safePageSize()),
                accountQueryWrapper(safeQuery)
        );
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), page.getRecords().stream().map(this::toAccountResponse).toList());
    }

    /**
     * 查询指定发件账户并返回脱敏配置。
     *
     * @param id 发件账户主键
     * @return 不包含 SMTP 密码明文的账户详情
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public EmailAccountResponse getAccount(Long id) {
        return toAccountResponse(requireAccount(id));
    }

    /**
     * 创建发件账户，生成稳定账户编码并维护同维度唯一默认账户。
     *
     * @param request 发件账户、服务器和敏感认证配置
     * @return 创建后的脱敏账户详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public EmailAccountResponse createAccount(EmailAccountSaveRequest request) {
        LocalDateTime now = LocalDateTime.now();
        EmailAccountDO row = new EmailAccountDO();
        row.setAccountCode(generateCode("EMAIL_ACC"));
        fillAccount(row, request, true, now);
        row.setCreateBy(currentOperatorName());
        row.setCreateTime(now);
        row.setDeleted(NOT_DELETED);
        ensureAccountCodeUnique(row.getAccountCode(), null);
        if (row.getDefaultFlag() == YES) {
            clearDefaultAccount(row, null);
        }
        accountMapper.insert(row);
        return toAccountResponse(row);
    }

    /**
     * 更新发件账户；请求未提供新密码时保留既有敏感凭证。
     *
     * @param id 发件账户主键
     * @param request 账户配置更新请求
     * @return 更新后的脱敏账户详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public EmailAccountResponse updateAccount(Long id, EmailAccountSaveRequest request) {
        EmailAccountDO row = requireAccount(id);
        LocalDateTime previousUpdate = row.getUpdateTime();
        String previousBinding = row.deliveryBinding().fingerprint();
        LocalDateTime now = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        fillAccount(row, request, false, previousUpdate != null && !now.isAfter(previousUpdate)
                ? previousUpdate.plusNanos(1_000_000) : now);
        boolean changed = !previousBinding.equals(row.deliveryBinding().fingerprint());
        if (changed) {
            row.setVerifyStatus(VERIFY_UNVERIFIED);
            row.setLastTestTime(null);
            row.setLastErrorMessage(null);
        }
        if (row.getDefaultFlag() == YES) {
            clearDefaultAccount(row, id);
        }
        // MyBatis 默认忽略空值。显式清除旧验证信息、已停用的凭据和撤销的可选路由字段。
        var update = Wrappers.<EmailAccountDO>lambdaUpdate()
                .eq(EmailAccountDO::getId, id)
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .eq(EmailAccountDO::getUpdateTime, previousUpdate)
                .set(changed, EmailAccountDO::getLastTestTime, null)
                .set(changed, EmailAccountDO::getLastErrorMessage, null)
                .set(row.getSmtpPasswordCipher() == null, EmailAccountDO::getSmtpPasswordCipher, null)
                .set(row.getPasswordUpdatedTime() == null, EmailAccountDO::getPasswordUpdatedTime, null)
                .set(row.getReplyToEmail() == null, EmailAccountDO::getReplyToEmail, null)
                .set(row.getMerchantId() == null, EmailAccountDO::getMerchantId, null);
        if (accountMapper.update(row, update) != 1) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "发件配置已更新，请刷新后重试");
        }
        return toAccountResponse(row);
    }

    /**
     * 更新发件账户启停状态并记录操作人。
     *
     * @param id 发件账户主键
     * @param status 目标状态
     * @return 更新后的脱敏账户详情
     */
    @Override
    public EmailAccountResponse updateAccountStatus(Long id, Integer status) {
        EmailAccountDO row = requireAccount(id);
        row.setStatus(normalizeStatus(status));
        row.setUpdateBy(currentOperatorName());
        row.setUpdateTime(LocalDateTime.now());
        accountMapper.update(null, Wrappers.<EmailAccountDO>lambdaUpdate()
                .eq(EmailAccountDO::getId, id)
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .set(EmailAccountDO::getStatus, row.getStatus())
                .set(EmailAccountDO::getUpdateBy, row.getUpdateBy())
                .set(EmailAccountDO::getUpdateTime, row.getUpdateTime()));
        return toAccountResponse(row);
    }

    /**
     * 将指定账户设为其应用、商户和场景维度的唯一默认账户。
     *
     * @param id 发件账户主键
     * @return 更新后的默认账户详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public EmailAccountResponse setDefaultAccount(Long id) {
        EmailAccountDO row = requireAccount(id);
        row.setDefaultFlag(YES);
        row.setUpdateBy(currentOperatorName());
        row.setUpdateTime(LocalDateTime.now());
        clearDefaultAccount(row, id);
        accountMapper.update(null, Wrappers.<EmailAccountDO>lambdaUpdate()
                .eq(EmailAccountDO::getId, id)
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .set(EmailAccountDO::getDefaultFlag, row.getDefaultFlag())
                .set(EmailAccountDO::getUpdateBy, row.getUpdateBy())
                .set(EmailAccountDO::getUpdateTime, row.getUpdateTime()));
        return toAccountResponse(row);
    }

    /**
     * 逻辑删除发件账户并清除默认标记。
     *
     * @param id 发件账户主键
     */
    @Override
    public void deleteAccount(Long id) {
        EmailAccountDO row = requireAccount(id);
        row.setDeleted(row.getId());
        row.setDefaultFlag(NO);
        row.setUpdateBy(currentOperatorName());
        row.setUpdateTime(LocalDateTime.now());
        accountMapper.update(null, Wrappers.<EmailAccountDO>lambdaUpdate()
                .eq(EmailAccountDO::getId, id)
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .set(EmailAccountDO::getDeleted, row.getDeleted())
                .set(EmailAccountDO::getDefaultFlag, NO)
                .set(EmailAccountDO::getUpdateBy, row.getUpdateBy())
                .set(EmailAccountDO::getUpdateTime, row.getUpdateTime()));
    }

    /**
     * 使用指定账户发送测试邮件并持久化完整发送状态。
     *
     * <p>收件地址以 JSON 结构持久化，SMTP 密码不写发送记录；
     * 发送结果同步更新账户验证状态和最近错误摘要。</p>
     *
     * @param accountId 发件账户主键
     * @param request 测试收件地址、主题和正文
     * @return 测试邮件发送结果
     */
    @Override
    public EmailSendResult sendTestEmail(Long accountId, EmailAccountTestRequest request) {
        EmailAccountDO account = requireAccount(accountId);
        LocalDateTime now = LocalDateTime.now();
        EmailSendRecordDO record = new EmailSendRecordDO();
        record.setEmailNo(generateCode("EMAIL"));
        record.setAppCode(account.getAppCode());
        record.setMerchantId(account.getMerchantId());
        record.setMerchantNo(account.getMerchantNo());
        record.setMerchantName(account.getMerchantName());
        record.setSceneCode(COMMON_SCENE);
        record.setLocale(DEFAULT_LOCALE);
        fillAccountSnapshot(record, account);
        record.setToEmails(JSON.toJSONString(List.of(trim(request.getToEmail()))));
        record.setSubject(defaultIfBlank(trim(request.getSubject()), "Vexra 邮件服务测试"));
        record.setContentSnapshot(defaultIfBlank(trim(request.getContent()), "这是一封邮件服务测试邮件。"));
        record.setBizType("EMAIL_TEST");
        record.setBizNo(account.getAccountCode());
        record.setSendStatus(SEND_SENDING);
        record.setRetryCount(0);
        record.setMaxRetryCount(0);
        fillOperator(record);
        record.setCreateBy(currentOperatorName());
        record.setUpdateBy(currentOperatorName());
        record.setCreateTime(now);
        record.setUpdateTime(now);
        record.setDeleted(NOT_DELETED);
        recordMapper.insert(record);
        EmailSendResult result = doSend(record, account, record.getContentSnapshot(), true);
        LocalDateTime completedAt = LocalDateTime.now();
        int verified = accountMapper.update(null, Wrappers.<EmailAccountDO>lambdaUpdate()
                .eq(EmailAccountDO::getId, account.getId())
                .eq(EmailAccountDO::getUpdateTime, account.getUpdateTime())
                .eq(EmailAccountDO::getSmtpHost, account.getSmtpHost())
                .eq(EmailAccountDO::getSmtpPort, account.getSmtpPort())
                .eq(EmailAccountDO::getEncryptionType, account.getEncryptionType())
                .eq(EmailAccountDO::getSmtpAuthRequired, account.getSmtpAuthRequired())
                .eq(EmailAccountDO::getSmtpUsername, account.getSmtpUsername())
                .apply("BINARY smtp_password_cipher <=> BINARY {0}", account.getSmtpPasswordCipher())
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .set(EmailAccountDO::getVerifyStatus,
                        result.getSendStatus() == SEND_SUCCESS ? VERIFY_SUCCESS : VERIFY_FAILED)
                .set(EmailAccountDO::getLastTestTime, completedAt)
                .set(EmailAccountDO::getLastErrorMessage,
                        result.getSendStatus() == SEND_SUCCESS ? null : result.getErrorMessage())
                .set(EmailAccountDO::getUpdateBy, currentOperatorName())
                .set(EmailAccountDO::getUpdateTime, completedAt));
        if (verified != 1) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "测试期间发件配置已更新，请刷新后重新验证");
        }
        return result;
    }

    /**
     * 查询模板；筛选条件、分页上限和数据范围由方法参数共同限定。
     * <p>
     * 只读操作；实现必须沿用 运营后台服务 既有权限、数据范围和空结果约定。
     * </p>
     * @param query 查询条件对象，包含筛选字段、时间范围、分页参数和数据范围
     * @return 查询得到的业务对象、分页结果或空结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<EmailTemplateResponse> pageTemplates(EmailTemplateQuery query) {
        EmailTemplateQuery safeQuery = query == null ? new EmailTemplateQuery() : query;
        Page<EmailTemplateDO> page = templateMapper.selectPage(
                new Page<>(safeQuery.safePageNo(), safeQuery.safePageSize()),
                templateQueryWrapper(safeQuery)
        );
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), page.getRecords().stream().map(this::toTemplateResponse).toList());
    }

    /**
     * 查询指定邮件模板详情。
     *
     * @param id 邮件模板主键
     * @return 模板详情
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public EmailTemplateResponse getTemplate(Long id) {
        EmailTemplateDO row = requireTemplate(id);
        if (Integer.valueOf(ENABLED).equals(row.getStatus())) {
            enabledTemplateCacheReader.findEnabled(row.getTemplateCode(), row.getLocale());
        }
        return toTemplateResponse(row);
    }

    /**
     * 创建自定义邮件模板并校验模板编码与语言组合唯一。
     *
     * @param request 模板主题、正文、变量定义和语言
     * @return 创建后的模板详情
    */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public EmailTemplateResponse createTemplate(EmailTemplateSaveRequest request) {
        LocalDateTime now = LocalDateTime.now();
        EmailTemplateDO row = new EmailTemplateDO();
        fillTemplate(row, request, now);
        row.setSystemBuiltin(NO);
        row.setVersionNo(1);
        row.setCreateBy(currentOperatorName());
        row.setCreateTime(now);
        row.setDeleted(NOT_DELETED);
        ensureTemplateUnique(row.getTemplateCode(), row.getLocale(), null);
        prepareEnabledTemplateInvalidation(row.getTemplateCode(), row.getLocale());
        templateMapper.insert(row);
        return toTemplateResponse(row);
    }

    /**
     * 更新邮件模板并递增版本号，编码或语言变化时重新校验唯一性。
     *
     * @param id 邮件模板主键
     * @param request 模板更新请求
     * @return 更新后的模板详情
    */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public EmailTemplateResponse updateTemplate(Long id, EmailTemplateSaveRequest request) {
        EmailTemplateDO row = requireTemplate(id);
        String oldCode = row.getTemplateCode();
        String oldLocale = row.getLocale();
        fillTemplate(row, request, LocalDateTime.now());
        if (!oldCode.equals(row.getTemplateCode()) || !oldLocale.equals(row.getLocale())) {
            ensureTemplateUnique(row.getTemplateCode(), row.getLocale(), id);
        }
        row.setVersionNo(defaultIfNull(row.getVersionNo(), 1) + 1);
        prepareEnabledTemplateInvalidations(oldCode, oldLocale, row.getTemplateCode(), row.getLocale());
        templateMapper.updateById(row);
        return toTemplateResponse(row);
    }

    /**
     * 复制邮件模板为默认停用的新记录，避免副本立即参与业务发送。
     *
     * @param id 源邮件模板主键
     * @return 新建的模板副本
    */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public EmailTemplateResponse copyTemplate(Long id) {
        EmailTemplateDO source = requireTemplate(id);
        EmailTemplateDO row = new EmailTemplateDO();
        row.setTemplateCode(source.getTemplateCode() + "_COPY_" + System.currentTimeMillis());
        row.setTemplateName(source.getTemplateName() + " Copy");
        row.setAppCode(source.getAppCode());
        row.setSceneCode(source.getSceneCode());
        row.setLocale(source.getLocale());
        row.setSubjectTemplate(source.getSubjectTemplate());
        row.setContentType(source.getContentType());
        row.setContentTemplate(source.getContentTemplate());
        row.setVariableSchema(source.getVariableSchema());
        row.setSensitiveVariableNames(source.getSensitiveVariableNames());
        row.setStatus(DISABLED);
        row.setSystemBuiltin(NO);
        row.setVersionNo(1);
        row.setRemark(source.getRemark());
        row.setCreateBy(currentOperatorName());
        row.setUpdateBy(currentOperatorName());
        row.setCreateTime(LocalDateTime.now());
        row.setUpdateTime(LocalDateTime.now());
        row.setDeleted(NOT_DELETED);
        prepareEnabledTemplateInvalidation(row.getTemplateCode(), row.getLocale());
        templateMapper.insert(row);
        return toTemplateResponse(row);
    }

    /**
     * 切换邮件模板启停状态。
     *
     * @param id 邮件模板主键
     * @param status 目标状态
     * @return 更新后的模板详情
    */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public EmailTemplateResponse updateTemplateStatus(Long id, Integer status) {
        EmailTemplateDO row = requireTemplate(id);
        row.setStatus(normalizeStatus(status));
        row.setUpdateBy(currentOperatorName());
        row.setUpdateTime(LocalDateTime.now());
        prepareEnabledTemplateInvalidation(row.getTemplateCode(), row.getLocale());
        templateMapper.updateById(row);
        return toTemplateResponse(row);
    }

    /**
     * 逻辑删除指定邮件模板。
     *
     * @param id 邮件模板主键
    */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public void deleteTemplate(Long id) {
        EmailTemplateDO row = requireTemplate(id);
        row.setDeleted(row.getId());
        row.setUpdateBy(currentOperatorName());
        row.setUpdateTime(LocalDateTime.now());
        prepareEnabledTemplateInvalidation(row.getTemplateCode(), row.getLocale());
        templateMapper.updateById(row);
    }

    /**
     * 使用调用方变量预览模板，并单独生成敏感变量脱敏后的正文。
     *
     * @param request 主题模板、正文模板、变量值和敏感变量名称
     * @return 缺失变量集合；变量完整时同时返回渲染结果和脱敏正文
     */
    @Override
    public EmailTemplatePreviewResponse previewTemplate(EmailTemplatePreviewRequest request) {
        Map<String, Object> variables = enrichSystemVariables(request.getVariables());
        Set<String> missing = missingVariables(request.getSubjectTemplate() + request.getContentTemplate(), variables);
        EmailTemplatePreviewResponse response = new EmailTemplatePreviewResponse();
        response.getMissingVariables().addAll(missing);
        if (missing.isEmpty()) {
            response.setSubject(render(request.getSubjectTemplate(), variables));
            response.setContent(render(request.getContentTemplate(), variables));
            response.setMaskedContent(maskSensitiveContent(request.getContentTemplate(), variables, parseStringList(request.getSensitiveVariableNames())));
        }
        return response;
    }

    /**
     * 分页查询邮件发送记录并转换为管理端视图。
     *
     * @param query 邮件号、模板、业务号、状态、时间范围和分页条件
     * @return 邮件发送记录分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<EmailRecordResponse> pageRecords(EmailRecordQuery query) {
        EmailRecordQuery safeQuery = query == null ? new EmailRecordQuery() : query;
        Page<EmailSendRecordDO> page = recordMapper.selectPage(
                new Page<>(safeQuery.safePageNo(), safeQuery.safePageSize()),
                recordQueryWrapper(safeQuery)
        );
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), page.getRecords().stream().map(this::toRecordResponse).toList());
    }

    /**
     * 查询指定邮件发送记录详情。
     *
     * @param id 邮件发送记录主键
     * @return 发送记录详情
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public EmailRecordResponse getRecord(Long id) {
        return toRecordResponse(requireRecord(id));
    }

    /**
     * 在独立事务中冻结模板、地址和加密正文，并写入同事务 Outbox。
     *
     * @param request 模板编码、收件地址、业务标识和渲染变量
     * @return 新建发送记录的标识和 PENDING 状态
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public EmailSendResult sendByTemplate(EmailSendRequest request) {
        if (AdminEmailDeliveryService.PAYMENT_CAPABILITY_BIZ_TYPE.equals(trimUpper(request.getBizType()))) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "payment capability notification requires a business key");
        }
        return createTemplateEmail(request, null, null);
    }

    /** 支付方式通知按业务事件和受众去重，与适用性锁和投递意图同事务。 */
    @Transactional(rollbackFor = Exception.class)
    public EmailSendResult sendPaymentCapabilityNotification(EmailSendRequest request, byte[] key, byte[] payloadHash) {
        if (!AdminEmailDeliveryService.PAYMENT_CAPABILITY_BIZ_TYPE.equals(request.getBizType())
                || key == null || key.length != 32 || payloadHash == null || payloadHash.length != 32) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        EmailSendRecordDO existing = recordMapper.findBusinessNotification(key);
        if (existing != null) {
            return existingBusinessNotification(existing, payloadHash);
        }
        try {
            return createTemplateEmail(request, key, payloadHash);
        } catch (org.springframework.dao.DuplicateKeyException exception) {
            existing = recordMapper.lockBusinessNotification(key);
            if (existing == null) {
                throw exception;
            }
            return existingBusinessNotification(existing, payloadHash);
        }
    }

    private EmailSendResult existingBusinessNotification(EmailSendRecordDO existing, byte[] payloadHash) {
        if (!java.util.Arrays.equals(existing.getBusinessNotificationPayloadHash(), payloadHash)) {
            throw new ServiceException(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT);
        }
        return toSendResult(existing);
    }

    private EmailSendResult createTemplateEmail(EmailSendRequest request, byte[] key, byte[] payloadHash) {
        try {
            EmailTemplateDO template = requireEnabledTemplate(request.getTemplateCode(), defaultIfBlank(request.getLocale(), DEFAULT_LOCALE));
            Map<String, Object> variables = enrichSystemVariables(request.getVariables());
            Set<String> missing = missingVariables(template.getSubjectTemplate() + template.getContentTemplate(), variables);
            EmailAccountDO account = selectAccount(request.getAppCode(), request.getMerchantId(), defaultIfBlank(request.getSceneCode(), template.getSceneCode()));
            // 支付方式边界可能同毫秒产生多个业务事件，展示编号不能随毫秒时间重复。
            String emailNo = key == null ? generateCode("EMAIL") : "EMAIL_" + UUID.randomUUID();
            EmailSendRecordDO record = buildRecord(request, template, account, emailNo);
            record.setBusinessNotificationKey(key);
            record.setBusinessNotificationPayloadHash(payloadHash);
            if (!missing.isEmpty()) {
                if (key != null) {
                    throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "payment capability notification template is incomplete");
                }
                record.setSubject(template.getSubjectTemplate());
                record.setContentSnapshot("模板变量缺失：" + String.join(",", missing));
                record.setSendStatus(SEND_FAILED);
                record.setErrorCode("EMAIL_VARIABLE_MISSING");
                record.setErrorMessage("模板变量缺失：" + String.join(",", missing));
                recordMapper.insert(record);
                return toSendResult(record);
            }
            Map<String, Object> bodyVariables = variables;
            if (request.isHtmlEscapeVariables() && CONTENT_HTML.equalsIgnoreCase(template.getContentType())) {
                bodyVariables = new LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : variables.entrySet()) {
                    bodyVariables.put(entry.getKey(), entry.getValue() == null ? "" :
                            org.springframework.web.util.HtmlUtils.htmlEscape(String.valueOf(entry.getValue())));
                }
            }
            String content = render(template.getContentTemplate(), bodyVariables);
            record.setSubject(render(template.getSubjectTemplate(), variables));
            record.setContentSnapshot(maskSensitiveContent(template.getContentTemplate(), bodyVariables, parseStringList(template.getSensitiveVariableNames())));
            record.setVariablesSnapshot(JSON.toJSONString(maskVariables(variables, parseStringList(template.getSensitiveVariableNames()))));
            record.setDeliveryContentCipher(account.deliveryBinding().seal(payloadCrypto, content));
            record.setContentType(defaultIfBlank(trimUpper(template.getContentType()), CONTENT_HTML));
            recordMapper.insert(record);
            deliveryService.enqueue(record);
            return toSendResult(record);
        } catch (RuntimeException exception) {
            if (key == null) {
                preparationFailureRecorder.record(request, preparationErrorCode(exception));
            }
            throw exception;
        }
    }

    /**
     * 将内部异常分类为稳定错误码，不把异常原文或敏感数据写入发送记录。
     */
    private String preparationErrorCode(RuntimeException exception) {
        if (exception instanceof ServiceException) {
            return "EMAIL_CONFIGURATION_INVALID";
        }
        return "EMAIL_PREPARATION_FAILED";
    }

    /**
     * 从 CLOSED 或 CANCELLED 历史记录创建全新发送任务，验证码和密码重置邮件禁止重放。
     * @param id 业务记录主键或主键集合，用于定位本次操作的目标记录
     * @return 新建重发任务及初始投递状态
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public EmailSendResult resend(Long id) {
        EmailSendRecordDO source = requireRecord(id);
        if (source.getBusinessNotificationKey() != null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    "payment capability notification must be recovered using its original business key");
        }
        EmailDeliveryStatus sourceStatus = EmailDeliveryStatus.fromCode(source.getSendStatus());
        if (sourceStatus != EmailDeliveryStatus.CLOSED && sourceStatus != EmailDeliveryStatus.CANCELLED) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "仅关闭或取消的邮件允许重新创建发送任务");
        }
        if ("LOGIN_OTP".equals(source.getSceneCode()) || "PASSWORD_RESET".equals(source.getSceneCode())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "验证码和找回密码邮件请通过原业务流程重新发送");
        }
        EmailAccountDO account = requireAccount(source.getAccountId());
        if (!StringUtils.hasText(source.getDeliveryContentCipher())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "邮件记录缺少可投递正文，请通过原业务流程重新创建");
        }
        if ("SMTP_CONFIG_REVIEW".equals(source.getErrorCode())
                || account.deliveryBinding().open(payloadCrypto, source.getDeliveryContentCipher()) == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    "原投递配置无法确认，请核对发件账户后通过原业务流程重新创建邮件");
        }
        EmailSendRecordDO record = copyRetryRecord(source);
        recordMapper.insert(record);
        deliveryService.enqueue(record);
        return toSendResult(record);
    }

    /**
     * 构建管理账户查询条件。
     */
    private LambdaQueryWrapper<EmailAccountDO> accountQueryWrapper(EmailAccountQuery query) {
        return Wrappers.<EmailAccountDO>lambdaQuery()
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .like(StringUtils.hasText(query.getAccountName()), EmailAccountDO::getAccountName, trim(query.getAccountName()))
                .eq(StringUtils.hasText(query.getAppCode()), EmailAccountDO::getAppCode, trimUpper(query.getAppCode()))
                .eq(StringUtils.hasText(query.getScopeType()), EmailAccountDO::getScopeType, trimUpper(query.getScopeType()))
                .like(StringUtils.hasText(query.getMerchantId()), EmailAccountDO::getMerchantId, trim(query.getMerchantId()))
                .like(StringUtils.hasText(query.getMerchantName()), EmailAccountDO::getMerchantName, trim(query.getMerchantName()))
                .like(StringUtils.hasText(query.getFromEmail()), EmailAccountDO::getFromEmail, trim(query.getFromEmail()))
                .eq(StringUtils.hasText(query.getSceneCode()), EmailAccountDO::getSceneCode, trimUpper(query.getSceneCode()))
                .eq(query.getStatus() != null, EmailAccountDO::getStatus, query.getStatus())
                .eq(query.getVerifyStatus() != null, EmailAccountDO::getVerifyStatus, query.getVerifyStatus())
                .ge(query.getCreateStartTime() != null, EmailAccountDO::getCreateTime, query.getCreateStartTime())
                .le(query.getCreateEndTime() != null, EmailAccountDO::getCreateTime, query.getCreateEndTime())
                .orderByAsc(EmailAccountDO::getSortOrder)
                .orderByDesc(EmailAccountDO::getUpdateTime);
    }

    /**
     * 构建邮件模板查询条件。
     */
    private LambdaQueryWrapper<EmailTemplateDO> templateQueryWrapper(EmailTemplateQuery query) {
        return Wrappers.<EmailTemplateDO>lambdaQuery()
                .eq(EmailTemplateDO::getDeleted, NOT_DELETED)
                .like(StringUtils.hasText(query.getTemplateName()), EmailTemplateDO::getTemplateName, trim(query.getTemplateName()))
                .like(StringUtils.hasText(query.getTemplateCode()), EmailTemplateDO::getTemplateCode, trimUpper(query.getTemplateCode()))
                .eq(StringUtils.hasText(query.getAppCode()), EmailTemplateDO::getAppCode, trimUpper(query.getAppCode()))
                .eq(StringUtils.hasText(query.getSceneCode()), EmailTemplateDO::getSceneCode, trimUpper(query.getSceneCode()))
                .eq(StringUtils.hasText(query.getLocale()), EmailTemplateDO::getLocale, trim(query.getLocale()))
                .eq(query.getStatus() != null, EmailTemplateDO::getStatus, query.getStatus())
                .eq(query.getSystemBuiltin() != null, EmailTemplateDO::getSystemBuiltin, query.getSystemBuiltin())
                .orderByDesc(EmailTemplateDO::getUpdateTime)
                .orderByDesc(EmailTemplateDO::getId);
    }

    /**
     * 构建邮件记录分页查询条件。
     */
    private LambdaQueryWrapper<EmailSendRecordDO> recordQueryWrapper(EmailRecordQuery query) {
        return Wrappers.<EmailSendRecordDO>lambdaQuery()
                // 列表只读取展示字段，避免投递密文进入查询结果，并降低分页查询的网络与内存开销。
                .select(
                        EmailSendRecordDO::getId,
                        EmailSendRecordDO::getEmailNo,
                        EmailSendRecordDO::getAppCode,
                        EmailSendRecordDO::getMerchantId,
                        EmailSendRecordDO::getMerchantNo,
                        EmailSendRecordDO::getMerchantName,
                        EmailSendRecordDO::getSceneCode,
                        EmailSendRecordDO::getTemplateCode,
                        EmailSendRecordDO::getTemplateName,
                        EmailSendRecordDO::getLocale,
                        EmailSendRecordDO::getAccountId,
                        EmailSendRecordDO::getAccountCode,
                        EmailSendRecordDO::getProviderType,
                        EmailSendRecordDO::getFromName,
                        EmailSendRecordDO::getFromEmail,
                        EmailSendRecordDO::getReplyToEmail,
                        EmailSendRecordDO::getToEmails,
                        EmailSendRecordDO::getCcEmails,
                        EmailSendRecordDO::getBccEmails,
                        EmailSendRecordDO::getSubject,
                        EmailSendRecordDO::getContentSnapshot,
                        EmailSendRecordDO::getVariablesSnapshot,
                        EmailSendRecordDO::getBizType,
                        EmailSendRecordDO::getBizNo,
                        EmailSendRecordDO::getSendStatus,
                        EmailSendRecordDO::getRetryCount,
                        EmailSendRecordDO::getMaxRetryCount,
                        EmailSendRecordDO::getNextRetryTime,
                        EmailSendRecordDO::getSendStartTime,
                        EmailSendRecordDO::getSendEndTime,
                        EmailSendRecordDO::getSendSuccessTime,
                        EmailSendRecordDO::getCostMs,
                        EmailSendRecordDO::getErrorCode,
                        EmailSendRecordDO::getErrorMessage,
                        EmailSendRecordDO::getOperatorId,
                        EmailSendRecordDO::getOperatorName,
                        EmailSendRecordDO::getCreateBy,
                        EmailSendRecordDO::getCreateTime,
                        EmailSendRecordDO::getUpdateBy,
                        EmailSendRecordDO::getUpdateTime,
                        EmailSendRecordDO::getDeleted)
                .eq(EmailSendRecordDO::getDeleted, NOT_DELETED)
                .like(StringUtils.hasText(query.getEmailNo()), EmailSendRecordDO::getEmailNo, trim(query.getEmailNo()))
                .eq(StringUtils.hasText(query.getAppCode()), EmailSendRecordDO::getAppCode, trimUpper(query.getAppCode()))
                .like(StringUtils.hasText(query.getMerchantId()), EmailSendRecordDO::getMerchantId, trim(query.getMerchantId()))
                .like(StringUtils.hasText(query.getMerchantName()), EmailSendRecordDO::getMerchantName, trim(query.getMerchantName()))
                .eq(StringUtils.hasText(query.getSceneCode()), EmailSendRecordDO::getSceneCode, trimUpper(query.getSceneCode()))
                .like(StringUtils.hasText(query.getTemplateCode()), EmailSendRecordDO::getTemplateCode, trimUpper(query.getTemplateCode()))
                .like(StringUtils.hasText(query.getToEmail()), EmailSendRecordDO::getToEmails, trim(query.getToEmail()))
                .eq(query.getSendStatus() != null, EmailSendRecordDO::getSendStatus, query.getSendStatus())
                .like(StringUtils.hasText(query.getBizNo()), EmailSendRecordDO::getBizNo, trim(query.getBizNo()))
                .ge(query.getCreateStartTime() != null, EmailSendRecordDO::getCreateTime, query.getCreateStartTime())
                .le(query.getCreateEndTime() != null, EmailSendRecordDO::getCreateTime, query.getCreateEndTime())
                .ge(query.getSendStartTime() != null, EmailSendRecordDO::getSendSuccessTime, query.getSendStartTime())
                .le(query.getSendEndTime() != null, EmailSendRecordDO::getSendSuccessTime, query.getSendEndTime())
                .orderByDesc(EmailSendRecordDO::getCreateTime);
    }

    /**
     * 填充账户。
     */
    private void fillAccount(EmailAccountDO row, EmailAccountSaveRequest request, boolean create, LocalDateTime now) {
        String original = row.deliveryBinding().fingerprint();
        row.setAccountName(trim(request.getAccountName()));
        row.setAppCode(trimUpper(request.getAppCode()));
        row.setScopeType(trimUpper(request.getScopeType()));
        row.setMerchantId(trim(request.getMerchantId()));
        row.setMerchantNo(defaultIfBlank(trim(request.getMerchantNo()), row.getMerchantId()));
        row.setMerchantName(trim(request.getMerchantName()));
        row.setSceneCode(defaultIfBlank(trimUpper(request.getSceneCode()), COMMON_SCENE));
        row.setProviderType(defaultIfBlank(trimUpper(request.getProviderType()), SMTP_PROVIDER));
        row.setFromName(trim(request.getFromName()));
        row.setFromEmail(trim(request.getFromEmail()));
        row.setReplyToEmail(trim(request.getReplyToEmail()));
        row.setSmtpHost(trim(request.getSmtpHost()));
        row.setSmtpPort(request.getSmtpPort());
        row.setEncryptionType(defaultIfBlank(trimUpper(request.getEncryptionType()), "SSL"));
        row.setSmtpAuthRequired(defaultIfNull(request.getSmtpAuthRequired(), YES));
        row.setSmtpUsername(trim(request.getSmtpUsername()));
        validateAccountScope(row);
        if (NO == row.getSmtpAuthRequired()) {
            row.setSmtpPasswordCipher(null);
            row.setPasswordUpdatedTime(null);
        } else if (YES != row.getSmtpAuthRequired()) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        } else if (StringUtils.hasText(request.getSmtpPassword())) {
            row.setSmtpPasswordCipher(encryptSecret(request.getSmtpPassword()));
            row.setPasswordUpdatedTime(now);
        } else if (create || !original.equals(row.deliveryBinding().fingerprint())
                || !StringUtils.hasText(row.getSmtpPasswordCipher())) {
            throw new ServiceException(ApiResultEnum.PARAM_MISSING.getCode(), "发件配置变更后，请重新输入 SMTP 授权码或密码");
        }
        row.setConnectTimeoutMs(defaultIfNull(request.getConnectTimeoutMs(), 10000));
        row.setReadTimeoutMs(defaultIfNull(request.getReadTimeoutMs(), 30000));
        row.setDefaultFlag(defaultIfNull(request.getDefaultFlag(), NO));
        row.setStatus(defaultIfNull(request.getStatus(), ENABLED));
        row.setVerifyStatus(defaultIfNull(row.getVerifyStatus(), VERIFY_UNVERIFIED));
        row.setMinuteLimit(defaultIfNull(request.getMinuteLimit(), 60));
        row.setDailyLimit(defaultIfNull(request.getDailyLimit(), 10000));
        row.setRemark(trim(request.getRemark()));
        row.setSortOrder(defaultIfNull(request.getSortOrder(), 0));
        row.setUpdateBy(currentOperatorName());
        row.setUpdateTime(now);
    }

    /**
     * 校验账户范围。
     */
    private void validateAccountScope(EmailAccountDO row) {
        if (SCOPE_MERCHANT.equals(row.getScopeType()) && !StringUtils.hasText(row.getMerchantId())) {
            throw new ServiceException(ApiResultEnum.PARAM_MISSING.getCode(), "merchantId is required");
        }
        if (SCOPE_SYSTEM.equals(row.getScopeType())) {
            row.setMerchantId(null);
            row.setMerchantNo(null);
            row.setMerchantName(null);
        }
    }

    /**
     * 填充模板。
     */
    private void fillTemplate(EmailTemplateDO row, EmailTemplateSaveRequest request, LocalDateTime now) {
        row.setTemplateCode(trimUpper(request.getTemplateCode()));
        row.setTemplateName(trim(request.getTemplateName()));
        row.setAppCode(trimUpper(request.getAppCode()));
        row.setSceneCode(trimUpper(request.getSceneCode()));
        row.setLocale(defaultIfBlank(trim(request.getLocale()), DEFAULT_LOCALE));
        row.setSubjectTemplate(trim(request.getSubjectTemplate()));
        row.setContentType(defaultIfBlank(trimUpper(request.getContentType()), CONTENT_HTML));
        row.setContentTemplate(request.getContentTemplate());
        row.setVariableSchema(trim(request.getVariableSchema()));
        row.setSensitiveVariableNames(normalizeJsonArray(request.getSensitiveVariableNames()));
        row.setStatus(defaultIfNull(request.getStatus(), ENABLED));
        row.setRemark(trim(request.getRemark()));
        row.setUpdateBy(currentOperatorName());
        row.setUpdateTime(now);
    }

    /**
     * 构建记录。
     */
    private EmailSendRecordDO buildRecord(EmailSendRequest request, EmailTemplateDO template, EmailAccountDO account,
                                          String emailNo) {
        LocalDateTime now = LocalDateTime.now();
        EmailSendRecordDO record = new EmailSendRecordDO();
        record.setEmailNo(emailNo);
        record.setAppCode(trimUpper(request.getAppCode()));
        record.setMerchantId(trim(request.getMerchantId()));
        record.setMerchantNo(defaultIfBlank(trim(request.getMerchantNo()), record.getMerchantId()));
        record.setMerchantName(trim(request.getMerchantName()));
        record.setSceneCode(defaultIfBlank(trimUpper(request.getSceneCode()), template.getSceneCode()));
        record.setTemplateCode(template.getTemplateCode());
        record.setTemplateName(template.getTemplateName());
        record.setLocale(template.getLocale());
        fillAccountSnapshot(record, account);
        record.setToEmails(JSON.toJSONString(request.getToEmails()));
        record.setCcEmails(JSON.toJSONString(defaultList(request.getCcEmails())));
        record.setBccEmails(JSON.toJSONString(defaultList(request.getBccEmails())));
        record.setBizType(trimUpper(request.getBizType()));
        record.setBizNo(trim(request.getBizNo()));
        record.setSendStatus(SEND_PENDING);
        record.setRetryCount(0);
        record.setMaxRetryCount(defaultIfNull(request.getMaxRetryCount(), deliveryProperties.getDefaultMaxRetryCount()));
        fillOperator(record);
        record.setCreateBy(currentOperatorName());
        record.setUpdateBy(currentOperatorName());
        record.setCreateTime(now);
        record.setUpdateTime(now);
        record.setDeleted(NOT_DELETED);
        return record;
    }

    /**
     * 填充账户快照。
     */
    private void fillAccountSnapshot(EmailSendRecordDO record, EmailAccountDO account) {
        record.setAccountId(account.getId());
        record.setAccountCode(account.getAccountCode());
        record.setProviderType(account.getProviderType());
        record.setFromName(account.getFromName());
        record.setFromEmail(account.getFromEmail());
        record.setReplyToEmail(account.getReplyToEmail());
    }

    /**
     * 执行邮件发送并记录最终发送事实。
     */
    private EmailSendResult doSend(EmailSendRecordDO record, EmailAccountDO account, String content, boolean html) {
        LocalDateTime start = LocalDateTime.now();
        record.setSendStartTime(start);
        record.setSendStatus(SEND_SENDING);
        recordMapper.updateById(record);
        try {
            smtpEmailSender.send(account, record, content, html);
            record.setSendStatus(SEND_SUCCESS);
            record.setSendEndTime(LocalDateTime.now());
            record.setSendSuccessTime(record.getSendEndTime());
            record.setCostMs(Duration.between(start, record.getSendEndTime()).toMillis());
            record.setErrorCode(null);
            record.setErrorMessage(null);
        } catch (Exception ex) {
            record.setSendStatus(SEND_FAILED);
            record.setSendEndTime(LocalDateTime.now());
            record.setCostMs(Duration.between(start, record.getSendEndTime()).toMillis());
            record.setErrorCode("EMAIL_SEND_FAILED");
            record.setErrorMessage(EmailDeliveryFailureSummary.summarize(ex));
        }
        record.setUpdateBy(currentOperatorName());
        record.setUpdateTime(LocalDateTime.now());
        recordMapper.updateById(record);
        return toSendResult(record);
    }

    /**
     * 查询账户。
     */
    private EmailAccountDO selectAccount(String appCode, String merchantId, String sceneCode) {
        String normalizedAppCode = defaultIfBlank(trimUpper(appCode), APP_COMMON);
        String normalizedSceneCode = defaultIfBlank(trimUpper(sceneCode), COMMON_SCENE);
        List<LambdaQueryWrapper<EmailAccountDO>> candidates = new ArrayList<>();
        if (StringUtils.hasText(merchantId)) {
            candidates.add(accountRouteWrapper(normalizedAppCode, SCOPE_MERCHANT, merchantId, normalizedSceneCode));
            candidates.add(accountRouteWrapper(normalizedAppCode, SCOPE_MERCHANT, merchantId, COMMON_SCENE));
        }
        candidates.add(accountRouteWrapper(normalizedAppCode, SCOPE_SYSTEM, null, normalizedSceneCode));
        candidates.add(accountRouteWrapper(normalizedAppCode, SCOPE_SYSTEM, null, COMMON_SCENE));
        if (!APP_COMMON.equals(normalizedAppCode)) {
            candidates.add(accountRouteWrapper(APP_COMMON, SCOPE_SYSTEM, null, normalizedSceneCode));
            candidates.add(accountRouteWrapper(APP_COMMON, SCOPE_SYSTEM, null, COMMON_SCENE));
        }
        for (LambdaQueryWrapper<EmailAccountDO> wrapper : candidates) {
            EmailAccountDO account = accountMapper.selectOne(wrapper.last("LIMIT 1"));
            if (account != null) {
                return account;
            }
        }
        throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "未找到可用发件账户");
    }

    /**
     * 构建账户路由关系查询条件。
     */
    private LambdaQueryWrapper<EmailAccountDO> accountRouteWrapper(String appCode, String scopeType, String merchantId, String sceneCode) {
        return Wrappers.<EmailAccountDO>lambdaQuery()
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .eq(EmailAccountDO::getStatus, ENABLED)
                .eq(EmailAccountDO::getVerifyStatus, VERIFY_SUCCESS)
                .eq(EmailAccountDO::getDefaultFlag, YES)
                .eq(EmailAccountDO::getAppCode, trimUpper(appCode))
                .eq(EmailAccountDO::getScopeType, scopeType)
                .eq(StringUtils.hasText(merchantId), EmailAccountDO::getMerchantId, trim(merchantId))
                .eq(EmailAccountDO::getSceneCode, defaultIfBlank(trimUpper(sceneCode), COMMON_SCENE))
                .orderByDesc(EmailAccountDO::getUpdateTime);
    }

    /**
     * 清除同维度的既有默认资金账户标记。
     */
    private void clearDefaultAccount(EmailAccountDO row, Long excludeId) {
        accountMapper.update(null, Wrappers.<EmailAccountDO>lambdaUpdate()
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .eq(EmailAccountDO::getAppCode, row.getAppCode())
                .eq(EmailAccountDO::getScopeType, row.getScopeType())
                .eq(EmailAccountDO::getSceneCode, row.getSceneCode())
                .eq(StringUtils.hasText(row.getMerchantId()), EmailAccountDO::getMerchantId, row.getMerchantId())
                .ne(excludeId != null, EmailAccountDO::getId, excludeId)
                .set(EmailAccountDO::getDefaultFlag, NO)
                .set(EmailAccountDO::getUpdateBy, currentOperatorName())
                .set(EmailAccountDO::getUpdateTime, LocalDateTime.now()));
    }

    /**
     * 计算邮件模板缺失的必填变量。
     */
    private Set<String> missingVariables(String template, Map<String, Object> variables) {
        Set<String> required = extractVariables(template);
        required.removeIf(key -> variables != null && variables.containsKey(key) && variables.get(key) != null);
        return required;
    }

    /**
     * 为邮件模板补充平台公共访问地址变量，业务传入变量优先，避免开户和订单邮件硬编码域名。
     *
     * @param variables 业务变量
     * @return 合并后的变量
     */
    private Map<String, Object> enrichSystemVariables(Map<String, Object> variables) {
        Map<String, Object> enriched = new LinkedHashMap<>();
        Map<String, String> configValues = adminConfigService.enabledConfigValues(Set.copyOf(SystemConfigKeys.EMAIL_BASE_URL_VARIABLE_KEYS.values()));
        SystemConfigKeys.EMAIL_BASE_URL_VARIABLE_KEYS.forEach((variableName, configKey) -> {
            String value = configValues.get(configKey);
            if (StringUtils.hasText(value)) {
                enriched.put(variableName, value);
            }
        });
        if (variables != null) {
            enriched.putAll(variables);
        }
        return enriched;
    }

    /**
     * 从邮件模板中提取变量占位符集合。
     */
    private Set<String> extractVariables(String template) {
        Set<String> variables = new LinkedHashSet<>();
        if (!StringUtils.hasText(template)) {
            return variables;
        }
        Matcher matcher = TEMPLATE_VARIABLE_PATTERN.matcher(template);
        while (matcher.find()) {
            variables.add(matcher.group(1));
        }
        return variables;
    }

    /**
     * 使用受控变量渲染邮件模板内容。
     */
    private String render(String template, Map<String, Object> variables) {
        Matcher matcher = TEMPLATE_VARIABLE_PATTERN.matcher(template);
        StringBuilder builder = new StringBuilder();
        while (matcher.find()) {
            Object value = variables.get(matcher.group(1));
            matcher.appendReplacement(builder, Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    /**
     * 脱敏邮件主题和正文中的敏感内容。
     */
    private String maskSensitiveContent(String template, Map<String, Object> variables, List<String> sensitiveNames) {
        if (CollectionUtils.isEmpty(sensitiveNames)) {
            return render(template, variables);
        }
        Map<String, Object> masked = new LinkedHashMap<>(variables);
        for (String name : sensitiveNames) {
            if (masked.containsKey(name)) {
                masked.put(name, "******");
            }
        }
        return render(template, masked);
    }

    /**
     * 脱敏邮件模板变量中的敏感值。
     */
    private Map<String, Object> maskVariables(Map<String, Object> variables, List<String> sensitiveNames) {
        Map<String, Object> masked = new LinkedHashMap<>(variables);
        for (String name : sensitiveNames) {
            if (masked.containsKey(name)) {
                masked.put(name, "******");
            }
        }
        return masked;
    }

    /**
     * 将敏感变量 JSON 数组解析为经过格式校验的变量名列表。
     *
     * <p>非法配置不能降级为空列表，否则敏感变量会按普通变量写入邮件快照。</p>
     *
     * @param json 敏感变量名称 JSON 数组
     * @return 去除首尾空格和重复项后的变量名列表
     * @throws ServiceException JSON 结构或变量名格式非法
     */
    private List<String> parseStringList(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            List<String> names = JSON.parseArray(json, String.class);
            if (names == null || names.stream().anyMatch(name -> !StringUtils.hasText(name)
                    || !VARIABLE_NAME_PATTERN.matcher(name.trim()).matches())) {
                throw invalidSensitiveVariableNames();
            }
            return names.stream().map(String::trim).distinct().toList();
        } catch (ServiceException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw invalidSensitiveVariableNames();
        }
    }

    /**
     * 创建不包含原始配置内容的敏感变量配置异常。
     *
     * @return 参数格式异常
     */
    private ServiceException invalidSensitiveVariableNames() {
        return new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                "Sensitive variable names must be a JSON array of valid variable names");
    }

    /**
     * 规范化 JSONArray。
     */
    private String normalizeJsonArray(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            JSONArray array = JSON.parseArray(value);
            return array.toJSONString();
        } catch (Exception ex) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "JSON array format is invalid");
        }
    }

    /**
     * 基于原邮件记录创建独立的重试记录。
     */
    private EmailSendRecordDO copyRetryRecord(EmailSendRecordDO source) {
        LocalDateTime now = LocalDateTime.now();
        EmailSendRecordDO record = new EmailSendRecordDO();
        record.setEmailNo(generateCode("EMAIL"));
        record.setAppCode(source.getAppCode());
        record.setMerchantId(source.getMerchantId());
        record.setMerchantNo(source.getMerchantNo());
        record.setMerchantName(source.getMerchantName());
        record.setSceneCode(source.getSceneCode());
        record.setTemplateCode(source.getTemplateCode());
        record.setTemplateName(source.getTemplateName());
        record.setLocale(source.getLocale());
        record.setAccountId(source.getAccountId());
        record.setAccountCode(source.getAccountCode());
        record.setProviderType(source.getProviderType());
        record.setFromName(source.getFromName());
        record.setFromEmail(source.getFromEmail());
        record.setReplyToEmail(source.getReplyToEmail());
        record.setToEmails(source.getToEmails());
        record.setCcEmails(source.getCcEmails());
        record.setBccEmails(source.getBccEmails());
        record.setSubject(source.getSubject());
        record.setContentSnapshot(source.getContentSnapshot());
        record.setDeliveryContentCipher(source.getDeliveryContentCipher());
        record.setContentType(source.getContentType());
        record.setVariablesSnapshot(source.getVariablesSnapshot());
        record.setBizType(source.getBizType());
        record.setBizNo(source.getBizNo());
        record.setSendStatus(SEND_PENDING);
        record.setRetryCount(0);
        record.setMaxRetryCount(source.getMaxRetryCount());
        fillOperator(record);
        record.setCreateBy(currentOperatorName());
        record.setUpdateBy(currentOperatorName());
        record.setCreateTime(now);
        record.setUpdateTime(now);
        record.setDeleted(NOT_DELETED);
        return record;
    }

    /**
     * 校验并获取账户。
     */
    private EmailAccountDO requireAccount(Long id) {
        if (id == null) {
            throw new ServiceException(ApiResultEnum.PARAM_MISSING.getCode(), "id is required");
        }
        EmailAccountDO row = accountMapper.selectOne(Wrappers.<EmailAccountDO>lambdaQuery()
                .eq(EmailAccountDO::getId, id)
                .eq(EmailAccountDO::getDeleted, NOT_DELETED));
        if (row == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "邮件发件账户不存在");
        }
        return row;
    }

    /**
     * 校验并获取模板。
     */
    private EmailTemplateDO requireTemplate(Long id) {
        EmailTemplateDO row = templateMapper.selectOne(Wrappers.<EmailTemplateDO>lambdaQuery()
                .eq(EmailTemplateDO::getId, id)
                .eq(EmailTemplateDO::getDeleted, NOT_DELETED));
        if (row == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "邮件模板不存在");
        }
        return row;
    }

    /**
     * 从启用模板缓存读取指定语言模板，不存在时返回业务错误。
     */
    private EmailTemplateDO requireEnabledTemplate(String templateCode, String locale) {
        EnabledEmailTemplateSnapshot snapshot = enabledTemplateCacheReader.findEnabled(
                trimUpper(templateCode),
                locale
        );
        if (snapshot == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "启用邮件模板不存在");
        }
        EmailTemplateDO row = new EmailTemplateDO();
        row.setId(snapshot.getId());
        row.setTemplateCode(snapshot.getTemplateCode());
        row.setTemplateName(snapshot.getTemplateName());
        row.setAppCode(snapshot.getAppCode());
        row.setSceneCode(snapshot.getSceneCode());
        row.setLocale(snapshot.getLocale());
        row.setSubjectTemplate(snapshot.getSubjectTemplate());
        row.setContentType(snapshot.getContentType());
        row.setContentTemplate(snapshot.getContentTemplate());
        row.setVariableSchema(snapshot.getVariableSchema());
        row.setSensitiveVariableNames(snapshot.getSensitiveVariableNames());
        row.setStatus(ENABLED);
        return row;
    }

    /**
     * 在当前业务事务内登记指定已启用邮件模板快照的可靠失效。
     */
    private void prepareEnabledTemplateInvalidation(String templateCode, String locale) {
        cacheInvalidationCoordinator.prepare(
                PaymentCacheNames.EMAIL_TEMPLATE_ENABLED,
                EmailTemplateCacheKey.of(templateCode, locale));
    }

    /**
     * 模板身份未变化时协调器自动去重，发生变化时同时登记新旧精确业务键。
     */
    private void prepareEnabledTemplateInvalidations(String previousCode,
                                                      String previousLocale,
                                                      String currentCode,
                                                      String currentLocale) {
        String previousKey = EmailTemplateCacheKey.of(previousCode, previousLocale);
        String currentKey = EmailTemplateCacheKey.of(currentCode, currentLocale);
        cacheInvalidationCoordinator.prepare(PaymentCacheNames.EMAIL_TEMPLATE_ENABLED, previousKey);
        if (!previousKey.equals(currentKey)) {
            cacheInvalidationCoordinator.prepare(PaymentCacheNames.EMAIL_TEMPLATE_ENABLED, currentKey);
        }
    }

    /**
     * 校验并获取记录。
     */
    private EmailSendRecordDO requireRecord(Long id) {
        EmailSendRecordDO row = recordMapper.selectOne(Wrappers.<EmailSendRecordDO>lambdaQuery()
                .eq(EmailSendRecordDO::getId, id)
                .eq(EmailSendRecordDO::getDeleted, NOT_DELETED));
        if (row == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "邮件发送记录不存在");
        }
        return row;
    }

    /**
     * 校验资金账户编码不存在重复记录。
     */
    private void ensureAccountCodeUnique(String code, Long excludeId) {
        Long count = accountMapper.selectCount(Wrappers.<EmailAccountDO>lambdaQuery()
                .eq(EmailAccountDO::getAccountCode, code)
                .eq(EmailAccountDO::getDeleted, NOT_DELETED)
                .ne(excludeId != null, EmailAccountDO::getId, excludeId));
        if (count != null && count > 0) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "发件账户编码不能重复");
        }
    }

    /**
     * 校验邮件模板编码不存在重复配置。
     */
    private void ensureTemplateUnique(String code, String locale, Long excludeId) {
        Long count = templateMapper.selectCount(Wrappers.<EmailTemplateDO>lambdaQuery()
                .eq(EmailTemplateDO::getTemplateCode, code)
                .eq(EmailTemplateDO::getLocale, locale)
                .eq(EmailTemplateDO::getDeleted, NOT_DELETED)
                .ne(excludeId != null, EmailTemplateDO::getId, excludeId));
        if (count != null && count > 0) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "同一语言下模板编码不能重复");
        }
    }

    /**
     * 转换为账户响应。
     */
    private EmailAccountResponse toAccountResponse(EmailAccountDO row) {
        EmailAccountResponse response = new EmailAccountResponse();
        response.setId(row.getId());
        response.setAccountCode(row.getAccountCode());
        response.setAccountName(row.getAccountName());
        response.setAppCode(row.getAppCode());
        response.setScopeType(row.getScopeType());
        response.setMerchantId(row.getMerchantId());
        response.setMerchantNo(row.getMerchantNo());
        response.setMerchantName(row.getMerchantName());
        response.setSceneCode(row.getSceneCode());
        response.setProviderType(row.getProviderType());
        response.setFromName(row.getFromName());
        response.setFromEmail(row.getFromEmail());
        response.setReplyToEmail(row.getReplyToEmail());
        response.setSmtpHost(row.getSmtpHost());
        response.setSmtpPort(row.getSmtpPort());
        response.setEncryptionType(row.getEncryptionType());
        response.setSmtpAuthRequired(row.getSmtpAuthRequired());
        response.setSmtpUsername(row.getSmtpUsername());
        response.setPasswordConfigured(StringUtils.hasText(row.getSmtpPasswordCipher()) ? YES : NO);
        response.setPasswordUpdatedTime(row.getPasswordUpdatedTime());
        response.setConnectTimeoutMs(row.getConnectTimeoutMs());
        response.setReadTimeoutMs(row.getReadTimeoutMs());
        response.setDefaultFlag(row.getDefaultFlag());
        response.setStatus(row.getStatus());
        response.setVerifyStatus(row.getVerifyStatus());
        response.setLastTestTime(row.getLastTestTime());
        response.setLastErrorMessage(row.getLastErrorMessage());
        response.setMinuteLimit(row.getMinuteLimit());
        response.setDailyLimit(row.getDailyLimit());
        response.setRemark(row.getRemark());
        response.setSortOrder(row.getSortOrder());
        response.setCreateBy(row.getCreateBy());
        response.setCreateTime(row.getCreateTime());
        response.setUpdateBy(row.getUpdateBy());
        response.setUpdateTime(row.getUpdateTime());
        return response;
    }

    /**
     * 转换为模板响应。
     */
    private EmailTemplateResponse toTemplateResponse(EmailTemplateDO row) {
        EmailTemplateResponse response = new EmailTemplateResponse();
        response.setId(row.getId());
        response.setTemplateCode(row.getTemplateCode());
        response.setTemplateName(row.getTemplateName());
        response.setAppCode(row.getAppCode());
        response.setSceneCode(row.getSceneCode());
        response.setLocale(row.getLocale());
        response.setSubjectTemplate(row.getSubjectTemplate());
        response.setContentType(row.getContentType());
        response.setContentTemplate(row.getContentTemplate());
        response.setVariableSchema(row.getVariableSchema());
        response.setSensitiveVariableNames(row.getSensitiveVariableNames());
        response.setStatus(row.getStatus());
        response.setSystemBuiltin(row.getSystemBuiltin());
        response.setVersionNo(row.getVersionNo());
        response.setRemark(row.getRemark());
        response.setCreateBy(row.getCreateBy());
        response.setCreateTime(row.getCreateTime());
        response.setUpdateBy(row.getUpdateBy());
        response.setUpdateTime(row.getUpdateTime());
        return response;
    }

    /**
     * 转换为记录响应。
     */
    private EmailRecordResponse toRecordResponse(EmailSendRecordDO row) {
        EmailRecordResponse response = new EmailRecordResponse();
        response.setId(row.getId());
        response.setEmailNo(row.getEmailNo());
        response.setAppCode(row.getAppCode());
        response.setMerchantId(row.getMerchantId());
        response.setMerchantNo(row.getMerchantNo());
        response.setMerchantName(row.getMerchantName());
        response.setSceneCode(row.getSceneCode());
        response.setTemplateCode(row.getTemplateCode());
        response.setTemplateName(row.getTemplateName());
        response.setLocale(row.getLocale());
        response.setAccountId(row.getAccountId());
        response.setAccountCode(row.getAccountCode());
        response.setProviderType(row.getProviderType());
        response.setFromName(row.getFromName());
        response.setFromEmail(row.getFromEmail());
        response.setReplyToEmail(row.getReplyToEmail());
        response.setToEmails(row.getToEmails());
        response.setCcEmails(row.getCcEmails());
        response.setBccEmails(row.getBccEmails());
        response.setSubject(row.getSubject());
        response.setContentSnapshot(row.getContentSnapshot());
        response.setVariablesSnapshot(row.getVariablesSnapshot());
        response.setBizType(row.getBizType());
        response.setBizNo(row.getBizNo());
        response.setSendStatus(row.getSendStatus());
        response.setRetryCount(row.getRetryCount());
        response.setMaxRetryCount(row.getMaxRetryCount());
        response.setNextRetryTime(row.getNextRetryTime());
        response.setSendStartTime(row.getSendStartTime());
        response.setSendEndTime(row.getSendEndTime());
        response.setSendSuccessTime(row.getSendSuccessTime());
        response.setCostMs(row.getCostMs());
        response.setErrorCode(row.getErrorCode());
        response.setErrorMessage(row.getErrorMessage());
        response.setOperatorId(row.getOperatorId());
        response.setOperatorName(row.getOperatorName());
        response.setCreateBy(row.getCreateBy());
        response.setCreateTime(row.getCreateTime());
        response.setUpdateBy(row.getUpdateBy());
        response.setUpdateTime(row.getUpdateTime());
        return response;
    }

    /**
     * 将邮件记录实体转换为发送结果响应。
     */
    private EmailSendResult toSendResult(EmailSendRecordDO record) {
        EmailSendResult result = new EmailSendResult();
        result.setRecordId(record.getId());
        result.setEmailNo(record.getEmailNo());
        result.setSendStatus(record.getSendStatus());
        result.setErrorCode(record.getErrorCode());
        result.setErrorMessage(record.getErrorMessage());
        return result;
    }

    /**
     * 填充操作人。
     */
    private void fillOperator(EmailSendRecordDO record) {
        InternalAuthAccount account = InternalAuthContextHolder.get();
        if (account == null) {
            record.setOperatorName("system");
            return;
        }
        record.setOperatorId(account.getAccountId());
        record.setOperatorName(currentOperatorName());
    }

    /**
     * 从可信认证上下文解析当前操作人名称。
     */
    private String currentOperatorName() {
        InternalAuthAccount account = InternalAuthContextHolder.get();
        if (account == null) {
            return "system";
        }
        if (StringUtils.hasText(account.getRealName())) {
            return account.getRealName();
        }
        if (StringUtils.hasText(account.getLoginAccount())) {
            return account.getLoginAccount();
        }
        return "system";
    }

    /**
     * 规范化状态。
     */
    private Integer normalizeStatus(Integer status) {
        return status != null && status == ENABLED ? ENABLED : DISABLED;
    }

    /**
     * 解析收件人 JSON 数组。
     */
    private String[] parseEmailArray(String json) {
        if (!StringUtils.hasText(json)) {
            return new String[0];
        }
        try {
            return JSON.parseArray(json, String.class).stream().filter(StringUtils::hasText).toArray(String[]::new);
        } catch (Exception ignored) {
            return new String[0];
        }
    }

    /**
     * 返回默认列表。
     */
    private <T> List<T> defaultList(List<T> source) {
        return source == null ? List.of() : source;
    }

    /**
     * 去除文本首尾空白并保留空值语义。
     */
    private String trim(String value) {
        return value == null ? null : value.trim();
    }

    /**
     * 去除文本空白并规范化为大写编码。
     */
    private String trimUpper(String value) {
        String trimmed = trim(value);
        return trimmed == null ? null : trimmed.toUpperCase();
    }

    /**
     * 在文本为空时返回默认值。
     */
    private String defaultIfBlank(String value, String defaultValue) {
        return StringUtils.hasText(value) ? value : defaultValue;
    }

    /**
     * 在值为空时返回默认值。
     */
    private Integer defaultIfNull(Integer value, Integer defaultValue) {
        return value == null ? defaultValue : value;
    }

    /**
     * 按持久化字段上限截断文本。
     */
    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    /**
     * 生成全局唯一的业务编码。
     */
    private String generateCode(String prefix) {
        return prefix + "_" + System.currentTimeMillis();
    }

    /**
     * 加密待持久化的敏感配置值。
     */
    private String encryptSecret(String plainText) {
        try {
            return payloadCrypto.encrypt(plainText);
        } catch (Exception ex) {
            throw new ServiceException(ApiResultEnum.COMMON_FAILED.getCode(), "邮件加密密钥未配置或不可用");
        }
    }
}
