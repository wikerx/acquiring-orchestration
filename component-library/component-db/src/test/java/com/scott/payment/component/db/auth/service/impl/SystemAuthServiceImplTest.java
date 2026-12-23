package com.scott.payment.component.db.auth.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.LoginTokenUtils;
import com.scott.payment.component.core.auth.OperationMfaVerifier.Result;
import com.scott.payment.component.core.auth.OperationMfaVerifier;
import com.scott.payment.component.core.auth.PasswordHashUtils;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.auth.constant.AuthConstants;
import com.scott.payment.component.db.auth.dto.AuthLoginRequest;
import com.scott.payment.component.db.auth.dto.AuthLoginResponse;
import com.scott.payment.component.db.auth.dto.AuthMfaBindConfirmRequest;
import com.scott.payment.component.db.auth.dto.AuthMfaVerifyRequest;
import com.scott.payment.component.db.auth.dto.AuthPasswordChangeRequest;
import com.scott.payment.component.db.auth.dto.AuthProfileUpdateRequest;
import com.scott.payment.component.db.auth.dto.AuthRegisterRequest;
import com.scott.payment.component.db.auth.dto.AuthVerifyCodeSendRequest;
import com.scott.payment.component.db.auth.dto.AuthVerifyCodeSendResponse;
import com.scott.payment.component.db.auth.entity.BaseMerchantInfoDO;
import com.scott.payment.component.db.auth.entity.SysAccountDO;
import com.scott.payment.component.db.auth.entity.SysAccountMfaDO;
import com.scott.payment.component.db.auth.entity.SysAccountRoleDO;
import com.scott.payment.component.db.auth.entity.SysAppDO;
import com.scott.payment.component.db.auth.entity.SysLoginSessionDO;
import com.scott.payment.component.db.auth.entity.SysMenuDO;
import com.scott.payment.component.db.auth.entity.SysMerchantUserDO;
import com.scott.payment.component.db.auth.entity.SysMerchantUserRoleDO;
import com.scott.payment.component.db.auth.entity.SysPermissionDO;
import com.scott.payment.component.db.auth.entity.SysRoleDO;
import com.scott.payment.component.db.auth.entity.SysRoleMenuDO;
import com.scott.payment.component.db.auth.entity.SysRolePermissionDO;
import com.scott.payment.component.db.auth.entity.SysUserDO;
import com.scott.payment.component.db.auth.entity.SysVerifyCodeDO;
import com.scott.payment.component.db.auth.event.AccountEmailChangedEvent;
import com.scott.payment.component.db.auth.event.LoginAuditEvent;
import com.scott.payment.component.db.auth.mapper.BaseMerchantInfoMapper;
import com.scott.payment.component.db.auth.mapper.SysAccountMapper;
import com.scott.payment.component.db.auth.mapper.SysAccountMfaLogMapper;
import com.scott.payment.component.db.auth.mapper.SysAccountMfaMapper;
import com.scott.payment.component.db.auth.mapper.SysAccountMfaTokenMapper;
import com.scott.payment.component.db.auth.mapper.SysAccountRoleMapper;
import com.scott.payment.component.db.auth.mapper.SysAppMapper;
import com.scott.payment.component.db.auth.mapper.SysLoginLogMapper;
import com.scott.payment.component.db.auth.mapper.SysLoginSessionMapper;
import com.scott.payment.component.db.auth.mapper.SysMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysMerchantGrantStateMapper;
import com.scott.payment.component.db.auth.mapper.SysMerchantUserMapper;
import com.scott.payment.component.db.auth.mapper.SysMerchantUserRoleMapper;
import com.scott.payment.component.db.auth.mapper.SysPermissionMapper;
import com.scott.payment.component.db.auth.mapper.SysRoleMapper;
import com.scott.payment.component.db.auth.mapper.SysRoleMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysRolePermissionMapper;
import com.scott.payment.component.db.auth.mapper.SysUserMapper;
import com.scott.payment.component.db.auth.mapper.SysVerifyCodeMapper;
import com.scott.payment.component.db.auth.model.MerchantRuntimeProfile;
import com.scott.payment.component.db.auth.service.AccountPasswordHistoryService;
import com.scott.payment.component.db.auth.service.MerchantRuntimeProfileCacheService;
import com.scott.payment.component.db.auth.service.SystemAuthService;
import com.scott.payment.component.db.auth.support.MfaSecretCrypto;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 系统auth服务实现，位于 公共组件库，执行该业务的规则校验和数据读写，并保持现有事务与异常边界。
 */
class SystemAuthServiceImplTest {

    private static final String RAW_TOKEN = "mfa.v1.token-for-test";
    private static final String TEST_LOGIN_PASSWORD = "Fixture@123456";
    private static final String TEST_TOTP_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    private SysAppMapper sysAppMapper;
    private SysUserMapper sysUserMapper;
    private SysAccountMapper sysAccountMapper;
    private SysAccountRoleMapper sysAccountRoleMapper;
    /**
     * 系统角色 Mapper，用于验证登录响应中的角色名称展示。
     */
    private SysRoleMapper sysRoleMapper;
    private SysLoginSessionMapper sysLoginSessionMapper;
    /**
     * 登录页图形验证码 Mapper，用于验证验证码生成与校验规则。
     */
    private SysVerifyCodeMapper sysVerifyCodeMapper;
    /**
     * 系统账号 MFA Mapper，用于验证停用后的商户账号登录不再触发 OTP。
     */
    private SysAccountMfaMapper sysAccountMfaMapper;
    private SysAccountMfaTokenMapper sysAccountMfaTokenMapper;
    private SysAccountMfaLogMapper sysAccountMfaLogMapper;
    /**
     * 商户用户 Mapper，用于商户端登录账号解析。
     */
    private SysMerchantUserMapper sysMerchantUserMapper;
    /**
     * 商户用户角色 Mapper，用于商户端登录响应组装。
     */
    private SysMerchantUserRoleMapper sysMerchantUserRoleMapper;
    /**
     * 商户基础信息 Mapper，用于商户端登录商户有效性校验。
     */
    private BaseMerchantInfoMapper baseMerchantInfoMapper;
    /**
     * 商户基础资料缓存服务，用于商户端登录商户有效性校验。
     */
    private MerchantRuntimeProfileCacheService merchantRuntimeProfileCacheService;
    /**
     * 登录审计事件发布器，用于验证失败审计不再依赖认证事务直接落库。
     */
    private ApplicationEventPublisher applicationEventPublisher;
    /**
     * 密码历史服务，用于验证改密入口会检查并保存最近密码。
     */
    private AccountPasswordHistoryService accountPasswordHistoryService;
    /**
     * 登录日志 Mapper，仅用于断言认证服务不再同步写审计表。
     */
    private SysLoginLogMapper sysLoginLogMapper;
    private SystemAuthServiceImpl systemAuthService;
    private SysMerchantGrantStateMapper merchantGrantStateMapper;
    private SysRoleMenuMapper sysRoleMenuMapper;
    private SysRolePermissionMapper sysRolePermissionMapper;
    private SysMenuMapper sysMenuMapper;
    private SysPermissionMapper sysPermissionMapper;

    /**
     * 构造认证服务的 mapper mock，测试只关注登录会话生命周期。
     */
    @BeforeEach
    void setUp() {
        MfaSecretCrypto.configure("component-db-system-auth-test-secret-32-bytes");
        sysAppMapper = mock(SysAppMapper.class);
        sysUserMapper = mock(SysUserMapper.class);
        sysAccountMapper = mock(SysAccountMapper.class);
        sysRoleMapper = mock(SysRoleMapper.class);
        sysAccountRoleMapper = mock(SysAccountRoleMapper.class);
        sysRoleMenuMapper = mock(SysRoleMenuMapper.class);
        sysRolePermissionMapper = mock(SysRolePermissionMapper.class);
        sysMenuMapper = mock(SysMenuMapper.class);
        sysPermissionMapper = mock(SysPermissionMapper.class);
        merchantGrantStateMapper = mock(SysMerchantGrantStateMapper.class);
        sysMerchantUserMapper = mock(SysMerchantUserMapper.class);
        sysMerchantUserRoleMapper = mock(SysMerchantUserRoleMapper.class);
        sysLoginLogMapper = mock(SysLoginLogMapper.class);
        sysLoginSessionMapper = mock(SysLoginSessionMapper.class);
        sysVerifyCodeMapper = mock(SysVerifyCodeMapper.class);
        sysAccountMfaMapper = mock(SysAccountMfaMapper.class);
        sysAccountMfaTokenMapper = mock(SysAccountMfaTokenMapper.class);
        sysAccountMfaLogMapper = mock(SysAccountMfaLogMapper.class);
        baseMerchantInfoMapper = mock(BaseMerchantInfoMapper.class);
        merchantRuntimeProfileCacheService = mock(MerchantRuntimeProfileCacheService.class);
        applicationEventPublisher = mock(ApplicationEventPublisher.class);
        accountPasswordHistoryService = mock(AccountPasswordHistoryService.class);

        systemAuthService = createService();
    }

    /**
     * 复用认证业务入口，持久化测试只替换实际参与认证事务的 Mapper。
     */
    private SystemAuthServiceImpl createService() {
        return new SystemAuthServiceImpl(
                sysAppMapper,
                sysUserMapper,
                sysAccountMapper,
                sysRoleMapper,
                sysAccountRoleMapper,
                sysRoleMenuMapper,
                sysRolePermissionMapper,
                sysMenuMapper,
                sysPermissionMapper,
                merchantGrantStateMapper,
                sysMerchantUserMapper,
                sysMerchantUserRoleMapper,
                sysLoginSessionMapper,
                sysVerifyCodeMapper,
                sysAccountMfaMapper,
                sysAccountMfaTokenMapper,
                sysAccountMfaLogMapper,
                baseMerchantInfoMapper,
                merchantRuntimeProfileCacheService,
                applicationEventPublisher,
                accountPasswordHistoryService
        );
    }

    /**
     * 保留受权注册入口，新账号会与现有角色一起写入待绑定配置。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registeredAccountsStartWithRequiredMfa(boolean merchant) {
        SysAppDO app = merchant ? merchantApp() : adminApp();
        when(sysAppMapper.selectOne(any())).thenReturn(app);
        when(sysRoleMapper.selectOne(any())).thenReturn(adminRole());
        when(sysUserMapper.insert(any(SysUserDO.class))).thenAnswer(call -> {
            call.getArgument(0, SysUserDO.class).setId(71L);
            return 1;
        });
        when(sysAccountMapper.insert(any(SysAccountDO.class))).thenAnswer(call -> {
            call.getArgument(0, SysAccountDO.class).setId(61L);
            return 1;
        });
        if (merchant) {
            when(merchantRuntimeProfileCacheService.findRuntimeProfile("200045")).thenReturn(activeMerchantInfo());
            when(sysMerchantUserMapper.selectOne(any())).thenReturn(merchantAccountUser());
        }
        var request = new AuthRegisterRequest();
        request.setLoginAccount("fixture-new-account");
        request.setRealName("Fixture");
        request.setEmail("fixture@example.invalid");
        request.setPassword(TEST_LOGIN_PASSWORD);
        request.setRoleCode("FIXTURE_ROLE");
        request.setMerchantId(merchant ? "200045" : null);

        assertThat(systemAuthService.register(app.getAppCode(), request).getAccountId()).isEqualTo(61L);
        verify(sysAccountMfaMapper).insert(argThat((SysAccountMfaDO mfa) ->
                mfa.getAccountId().equals(61L) && mfa.getAppId().equals(app.getId())
                && AuthConstants.MFA_POLICY_REQUIRED.equals(mfa.getMfaPolicy())
                && AuthConstants.MFA_STATUS_PENDING_BIND.equals(mfa.getMfaStatus())));
    }

    /**
     * 两套应用的错误验证码应累计，正确验证码在密码错误后也已经消费。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedLoginCommitsCaptchaAttemptsAndPasswordFailure(boolean merchant) throws Exception {
        try (LoginDatabase database = loginDatabase(merchant)) {
            AuthLoginRequest request = loginRequest(merchant);
            request.setVerifyCode("wrong-captcha");
            assertThatThrownBy(() -> database.service().login(database.appCode(), request, "127.0.0.1", "fixture"))
                    .isInstanceOf(ServiceException.class).hasMessage("verify code is invalid or expired");
            assertThat(database.jdbc().queryForObject("SELECT verify_count FROM sys_verify_code", Integer.class)).isEqualTo(1);
            assertThat(database.jdbc().queryForObject("SELECT used FROM sys_verify_code", Integer.class)).isZero();

            request.setVerifyCode("abcde");
            request.setPassword("Wrong@123456");
            assertThatThrownBy(() -> database.service().login(database.appCode(), request, "127.0.0.1", "fixture"))
                    .isInstanceOf(ServiceException.class).hasMessage("account or password is invalid");
            assertThat(database.jdbc().queryForObject("SELECT used FROM sys_verify_code", Integer.class)).isEqualTo(1);
            assertThat(database.jdbc().queryForObject("SELECT failed_login_count FROM sys_account", Integer.class)).isEqualTo(1);
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isZero();
        }
    }

    /**
     * 找回密码流程后续事务回滚时，独立验证码事务仍会提交消费结果。
     */
    @Test
    void captchaConsumptionSurvivesEnclosingResetTransactionRollback() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            assertThatThrownBy(() -> database.transaction().execute(status -> {
                database.service().verifyLoginCaptcha(database.appCode(), "900", "abcde", "127.0.0.1");
                throw new IllegalStateException("reset aborted after captcha");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(database.jdbc().queryForObject("SELECT used FROM sys_verify_code", Integer.class)).isEqualTo(1);
        }
    }

    /**
     * 反复读取绑定信息不能清零错误次数，锁定必须与失败审计一起提交。
     */
    @Test
    void bindingFailureCommitsLockAndCannotBeClearedByReadingBindInfo() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            SysAccountMfaDO pending = enabledAdminMfa(TEST_TOTP_SECRET);
            pending.setMfaStatus(AuthConstants.MFA_STATUS_PENDING_BIND);
            pending.setPendingSecretCipher(pending.getSecretCipher());
            pending.setSecretCipher(null);
            pending.setUserId(20L);
            sysAccountMfaMapper.insert(pending);
            var login = database.service().login(database.appCode(), loginRequest(false), "127.0.0.1", "fixture");
            var request = new AuthMfaBindConfirmRequest();
            request.setLoginTicket(login.getLoginTicket());
            request.setTotpCode("not-a-code");
            for (int attempt = 1; attempt <= 5; attempt++) {
                database.service().mfaBindInfo(database.appCode(), login.getLoginTicket());
                assertThatThrownBy(() -> database.service().mfaBindConfirm(database.appCode(), request, "127.0.0.1", "fixture"))
                        .isInstanceOf(ServiceException.class).hasMessage("mfa code is invalid");
                assertThat(database.jdbc().queryForObject("SELECT failed_verify_count FROM sys_account_mfa", Integer.class))
                        .isEqualTo(attempt);
            }
            assertThatThrownBy(() -> database.service().mfaBindInfo(database.appCode(), login.getLoginTicket()))
                    .isInstanceOf(ServiceException.class).hasMessage("mfa is temporarily locked");
            assertThat(database.jdbc().queryForObject("SELECT mfa_status FROM sys_account_mfa", String.class)).isEqualTo("LOCKED");
            assertThat(database.jdbc().queryForObject("SELECT locked_until FROM sys_account_mfa", LocalDateTime.class))
                    .isAfter(LocalDateTime.now());
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_account_mfa_log WHERE result='FAILED'", Integer.class))
                    .isEqualTo(5);
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isZero();
        }
    }

    /**
     * 已绑定账号的验证失败和锁定也要落库；锁定期间正确验证码仍被拒绝。
     */
    @Test
    void verificationFailuresCommitAndLockEvenWhenNextCodeIsCorrect() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            AuthMfaVerifyRequest request = issueVerifyChallenge(database);
            String correctCode = request.getTotpCode();
            request.setTotpCode("not-a-code");
            for (int attempt = 0; attempt < 5; attempt++) {
                assertThatThrownBy(() -> database.service().mfaVerify(database.appCode(), request, "127.0.0.1", "fixture"))
                        .isInstanceOf(ServiceException.class).hasMessage("mfa code is invalid");
            }
            request.setTotpCode(correctCode);
            assertThatThrownBy(() -> database.service().mfaVerify(database.appCode(), request, "127.0.0.1", "fixture"))
                    .isInstanceOf(ServiceException.class).hasMessage("mfa is temporarily locked");
            assertThat(database.jdbc().queryForObject("SELECT failed_verify_count FROM sys_account_mfa", Integer.class))
                    .isEqualTo(5);
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_account_mfa_log WHERE result='FAILED'", Integer.class))
                    .isEqualTo(6);
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isZero();
        }
    }

    /**
     * 绑定成功后清理待绑定密钥并消费票据，重复确认不能再创建会话。
     */
    @Test
    void bindingCommitsSessionAndClearsPendingSecretOnlyOnce() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            var pending = enabledAdminMfa(TEST_TOTP_SECRET);
            pending.setMfaStatus(AuthConstants.MFA_STATUS_PENDING_BIND);
            pending.setPendingSecretCipher(pending.getSecretCipher());
            pending.setSecretCipher(null);
            pending.setUserId(20L);
            sysAccountMfaMapper.insert(pending);
            var login = database.service().login(database.appCode(), loginRequest(false), "127.0.0.1", "fixture");
            var request = new AuthMfaBindConfirmRequest();
            request.setLoginTicket(login.getLoginTicket());
            request.setTotpCode(generateTotp("12345678901234567890".getBytes(StandardCharsets.US_ASCII),
                    Instant.now().getEpochSecond() / 30));

            assertThat(database.service().mfaBindConfirm(database.appCode(), request, "127.0.0.1", "fixture").getLoginStatus())
                    .isEqualTo(AuthConstants.LOGIN_STATUS_SUCCESS);
            assertThatThrownBy(() -> database.service().mfaBindConfirm(database.appCode(), request, "127.0.0.1", "fixture"))
                    .isInstanceOf(ServiceException.class).hasMessage("loginTicket is invalid or expired");
            assertThat(database.jdbc().queryForObject("SELECT pending_secret_cipher FROM sys_account_mfa", String.class)).isNull();
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isEqualTo(1);
        }
    }

    /**
     * 两个独立事务同时提交同一正确挑战，数据库中只保留一个成功会话。
     */
    @Test
    void concurrentMfaVerificationCommitsOnlyOneSession() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            AuthMfaVerifyRequest request = issueVerifyChallenge(database);
            CountDownLatch start = new CountDownLatch(1);
            var executor = Executors.newFixedThreadPool(2);
            try {
                var first = executor.submit(() -> verifyAfterStart(database, request, start));
                var second = executor.submit(() -> verifyAfterStart(database, request, start));
                start.countDown();
                assertThat(List.of(first.get(8, TimeUnit.SECONDS), second.get(8, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(true, false);
            } finally {
                executor.shutdownNow();
            }
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isEqualTo(1);
            assertThat(database.jdbc().queryForObject("SELECT used FROM sys_account_mfa_token", Integer.class)).isEqualTo(1);
            assertThat(database.jdbc().queryForObject("SELECT failed_verify_count FROM sys_account_mfa", Integer.class)).isZero();
        }
    }

    /**
     * 改密时间推进后，已经通过首阶段验证的旧票据同样失效。
     */
    @Test
    void oldMfaChallengeCannotIssueSessionAfterPasswordChange() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            AuthMfaVerifyRequest request = issueVerifyChallenge(database);
            database.jdbc().update("UPDATE sys_account SET password_updated_at = ?", LocalDateTime.now().plusSeconds(1));
            assertThatThrownBy(() -> database.service().mfaVerify(database.appCode(), request, "127.0.0.1", "fixture"))
                    .isInstanceOf(ServiceException.class).hasMessage("loginTicket is invalid or expired");
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isZero();
        }
    }

    /**
     * 正式改密提交时注销现有会话，并在同一事务消费待验证的登录票据。
     */
    @Test
    void passwordChangeCommitsSessionAndChallengeRevocationTogether() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            AuthMfaVerifyRequest request = issueVerifyChallenge(database);
            sysLoginSessionMapper.insert(activeSession(LocalDateTime.now()));

            database.service().changeCurrentPassword(database.appCode(), "Bearer " + RAW_TOKEN,
                    passwordChangeRequest(TEST_LOGIN_PASSWORD, "NewFixture@123456"));

            assertThat(database.jdbc().queryForObject("SELECT used FROM sys_account_mfa_token", Integer.class)).isEqualTo(1);
            assertThat(database.jdbc().queryForObject("SELECT logout FROM sys_login_session", Integer.class)).isEqualTo(1);
            assertThatThrownBy(() -> database.service().mfaVerify(database.appCode(), request, "127.0.0.1", "fixture"))
                    .isInstanceOf(ServiceException.class).hasMessage("loginTicket is invalid or expired");
        }
    }

    /**
     * 用正式 Mapper 和 Spring 事务代理验证提交结果，应用和角色目录使用固定测试身份。
     */
    private LoginDatabase loginDatabase(boolean merchant) throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("auth/login-transaction-schema.sql")).execute(source);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(SysAccountMapper.class, SysVerifyCodeMapper.class, SysAccountMfaMapper.class,
                SysAccountMfaTokenMapper.class, SysAccountMfaLogMapper.class, SysLoginSessionMapper.class,
                SysMerchantGrantStateMapper.class)) {
            configuration.addMapper(mapper);
        }
        factory.setConfiguration(configuration);
        var session = new SqlSessionTemplate(factory.getObject());
        sysAccountMapper = session.getMapper(SysAccountMapper.class);
        sysVerifyCodeMapper = session.getMapper(SysVerifyCodeMapper.class);
        sysAccountMfaMapper = session.getMapper(SysAccountMfaMapper.class);
        sysAccountMfaTokenMapper = session.getMapper(SysAccountMfaTokenMapper.class);
        sysAccountMfaLogMapper = session.getMapper(SysAccountMfaLogMapper.class);
        sysLoginSessionMapper = session.getMapper(SysLoginSessionMapper.class);
        if (merchant) {
            new ResourceDatabasePopulator(new ClassPathResource("auth/merchant-grant-schema.sql")).execute(source);
            merchantGrantStateMapper = session.getMapper(SysMerchantGrantStateMapper.class);
        }

        var account = merchant ? merchantAccountWithPassword(TEST_LOGIN_PASSWORD) : adminAccountWithPassword(TEST_LOGIN_PASSWORD);
        account.setEmail("fixture@example.invalid");
        sysAccountMapper.insert(account);
        var captcha = validLoginCaptcha();
        captcha.setAppId(account.getAppId());
        sysVerifyCodeMapper.insert(captcha);
        var app = merchant ? merchantApp() : adminApp();
        when(sysAppMapper.selectOne(any())).thenReturn(app);
        when(sysUserMapper.selectById(account.getUserId())).thenReturn(merchant ? merchantUser() : adminUser());
        if (merchant) {
            when(merchantRuntimeProfileCacheService.findRuntimeProfile("200045")).thenReturn(activeMerchantInfo());
            when(sysMerchantUserMapper.selectOne(any())).thenReturn(merchantAccountUser());
        }

        var manager = new DataSourceTransactionManager(source);
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(manager);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(createService());
        proxy.addAdvice(advice);
        return new LoginDatabase((SystemAuthService) proxy.getProxy(), new JdbcTemplate(source),
                new TransactionTemplate(manager), app.getAppCode());
    }

    /**
     * 生成测试应用的正常登录请求。
     */
    private AuthLoginRequest loginRequest(boolean merchant) {
        if (merchant) {
            return merchantLoginRequest(TEST_LOGIN_PASSWORD);
        }
        var request = new AuthLoginRequest();
        request.setLoginAccount("admin");
        request.setPassword(TEST_LOGIN_PASSWORD);
        request.setVerifyCodeId("900");
        request.setVerifyCode("abcde");
        return request;
    }

    /**
     * 通过正常登录入口签发测试挑战，并使用专用测试密钥计算当期验证码。
     */
    private AuthMfaVerifyRequest issueVerifyChallenge(LoginDatabase database) throws Exception {
        var mfa = enabledAdminMfa(TEST_TOTP_SECRET);
        mfa.setUserId(20L);
        sysAccountMfaMapper.insert(mfa);
        var login = database.service().login(database.appCode(), loginRequest(false), "127.0.0.1", "fixture");
        var request = new AuthMfaVerifyRequest();
        request.setLoginTicket(login.getLoginTicket());
        request.setTotpCode(generateTotp("12345678901234567890".getBytes(StandardCharsets.US_ASCII),
                Instant.now().getEpochSecond() / 30));
        return request;
    }

    /**
     * 将正常完成与票据已消费区分，其他数据库异常直接使并发用例失败。
     */
    private boolean verifyAfterStart(LoginDatabase database, AuthMfaVerifyRequest request, CountDownLatch start)
            throws InterruptedException {
        assertThat(start.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            database.service().mfaVerify(database.appCode(), request, "127.0.0.1", "fixture");
            return true;
        } catch (ServiceException rejected) {
            assertThat(rejected).hasMessage("loginTicket is invalid or expired");
            return false;
        }
    }

    /**
     * 独立内存数据库仅存放合成账号及其认证状态。
     */
    private record LoginDatabase(SystemAuthService service, JdbcTemplate jdbc,
                                 TransactionTemplate transaction, String appCode) implements AutoCloseable {
        /**
         * 释放当前用例独占的内存数据库。
         */
        @Override
        public void close() {
            jdbc.execute("SHUTDOWN");
        }
    }

    /**
     * 有效会话被访问时应刷新最后活跃时间，避免用户持续操作时被误踢。
     */
    @Test
    void currentUserShouldTouchActiveSession() {
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(5));
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);
        when(sysAccountMapper.selectById(eq(10L))).thenReturn(adminAccount());
        when(sysUserMapper.selectById(eq(20L))).thenReturn(adminUser());
        when(sysAccountRoleMapper.selectList(any())).thenReturn(List.of(adminAccountRole()));
        when(sysRoleMapper.selectList(any())).thenReturn(List.of(adminRole()));

        AuthLoginResponse response = systemAuthService.currentUser(AuthConstants.APP_ADMIN, "Bearer " + RAW_TOKEN);

        assertThat(response.getAccount().getLoginAccount()).isEqualTo("admin");
        assertThat(response.getAccount().getMobile()).isEqualTo("13800138000");
        assertThat(response.getAccount().getEmail()).isEqualTo("admin@example.com");
        assertThat(response.getAccount().getRoleNames()).containsExactly("超级管理员");
        assertThat(response.getAccount().getCreatedAt()).isEqualTo(LocalDateTime.of(2026, 7, 11, 10, 20, 30));
        assertThat(response.getRoles()).containsExactly("SUPER_ADMIN");
        assertThat(session.getLogout()).isEqualTo(0);
        assertThat(session.getUpdatedAt()).isAfter(LocalDateTime.now().minusMinutes(1));
        verify(sysLoginSessionMapper).updateById(session);
    }

    /**
     * 超过 30 分钟无操作的会话再次访问时应直接失效并返回 401 业务码。
     */
    @Test
    void currentUserShouldRejectIdleExpiredSession() {
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(31));
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);

        assertThatThrownBy(() -> systemAuthService.currentUser(AuthConstants.APP_ADMIN, RAW_TOKEN))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.UNAUTHORIZED.getCode());
        assertThat(session.getLogout()).isEqualTo(1);
        assertThat(session.getLogoutAt()).isNotNull();
        verify(sysLoginSessionMapper).updateById(session);
    }

    /**
     * 当前账号修改个人资料时，应只更新本人用户主体和账号冗余联系方式。
     */
    @Test
    void updateCurrentProfileShouldPersistCurrentUserProfile() {
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(5));
        SysUserDO user = adminUser();
        SysAccountDO account = adminAccount();
        account.setPendingEmail("stale@example.com");
        AuthProfileUpdateRequest request = new AuthProfileUpdateRequest();
        request.setNickname("Scott Admin");
        request.setMobile("18777777777");
        request.setEmail(account.getEmail());
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);
        when(sysAccountMapper.selectByIdForUpdate(eq(10L))).thenReturn(account);
        when(sysUserMapper.selectById(eq(20L))).thenReturn(user);
        when(sysAccountRoleMapper.selectList(any())).thenReturn(List.of(adminAccountRole()));
        when(sysRoleMapper.selectList(any())).thenReturn(List.of(adminRole()));

        AuthLoginResponse response = systemAuthService.updateCurrentProfile(AuthConstants.APP_ADMIN, "Bearer " + RAW_TOKEN, request);

        assertThat(response.getAccount().getRealName()).isEqualTo("Admin");
        assertThat(response.getAccount().getNickname()).isEqualTo("Scott Admin");
        assertThat(response.getAccount().getMobile()).isEqualTo("18777777777");
        assertThat(response.getAccount().getEmail()).isEqualTo("account@example.com");
        assertThat(user.getNickname()).isEqualTo("Scott Admin");
        assertThat(user.getUpdatedBy()).isEqualTo(10L);
        assertThat(account.getMobile()).isEqualTo("18777777777");
        assertThat(account.getEmail()).isEqualTo("account@example.com");
        assertThat(account.getPendingEmail()).isNull();
        verify(sysUserMapper).updateById(user);
        verify(sysAccountMapper).updateById(account);
    }

    @Test
    void updateCurrentProfileShouldRequireAndConsumeMfaBeforeChangingAdminEmail() throws Exception {
        String secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
        long timeStep = Instant.now().getEpochSecond() / 30;
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(5));
        SysAccountDO account = adminAccount();
        SysUserDO user = adminUser();
        SysAccountMfaDO mfa = enabledAdminMfa(secret);
        AuthProfileUpdateRequest request = new AuthProfileUpdateRequest();
        request.setNickname("Scott Admin");
        request.setMobile("18777777777");
        request.setEmail("pending@example.com");
        request.setMfaCode(generateTotp("12345678901234567890".getBytes(StandardCharsets.US_ASCII), timeStep));
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);
        when(sysAccountMapper.selectByIdForUpdate(10L)).thenReturn(account);
        when(sysUserMapper.selectById(20L)).thenReturn(user);
        when(sysAccountMfaMapper.selectByAccountForUpdate(1L, 10L)).thenReturn(mfa);
        when(sysAccountRoleMapper.selectList(any())).thenReturn(List.of(adminAccountRole()));
        when(sysRoleMapper.selectList(any())).thenReturn(List.of(adminRole()));

        AuthLoginResponse response = systemAuthService.updateCurrentProfile(
                AuthConstants.APP_ADMIN, "Bearer " + RAW_TOKEN, request);

        assertThat(account.getEmail()).isEqualTo("account@example.com");
        assertThat(account.getPendingEmail()).isEqualTo("pending@example.com");
        assertThat(user.getEmail()).isEqualTo("admin@example.com");
        assertThat(mfa.getLastSuccessTimeStep()).isEqualTo(timeStep);
        assertThat(response.getAccount().getPendingEmail()).isEqualTo("pending@example.com");
        verify(applicationEventPublisher).publishEvent(any(AccountEmailChangedEvent.class));
    }

    @Test
    void updateCurrentProfileShouldRejectAdminEmailChangeWithoutEnabledMfa() {
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(5));
        SysAccountDO account = adminAccount();
        AuthProfileUpdateRequest request = new AuthProfileUpdateRequest();
        request.setNickname("Scott Admin");
        request.setMobile("18777777777");
        request.setEmail("pending@example.com");
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);
        when(sysAccountMapper.selectByIdForUpdate(10L)).thenReturn(account);
        when(sysUserMapper.selectById(20L)).thenReturn(adminUser());

        assertThatThrownBy(() -> systemAuthService.updateCurrentProfile(
                AuthConstants.APP_ADMIN, "Bearer " + RAW_TOKEN, request))
                .isInstanceOf(ServiceException.class)
                .hasMessage("mfa is required for email change");

        verify(sysAccountMapper, never()).updateById(any(SysAccountDO.class));
    }

    /**
     * 修改密码必须先校验旧密码，旧密码错误时不得改写密码哈希。
     */
    @Test
    void changeCurrentPasswordShouldRejectWrongOldPassword() {
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(5));
        SysAccountDO account = adminAccountWithPassword("Old@123456");
        AuthPasswordChangeRequest request = passwordChangeRequest("Wrong@123456", "NewAdmin@123456");
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);
        when(sysAccountMapper.selectByIdForUpdate(eq(10L))).thenReturn(account);

        assertThatThrownBy(() -> systemAuthService.changeCurrentPassword(AuthConstants.APP_ADMIN, "Bearer " + RAW_TOKEN, request))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.UNAUTHORIZED.getCode());
    }

    /**
     * 修改密码成功后应重新生成密码盐和哈希，并保留 PBKDF2 算法标识。
     */
    @Test
    void changeCurrentPasswordShouldRefreshSaltAndHash() {
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(5));
        SysAccountDO account = adminAccountWithPassword("Old@123456");
        String oldSalt = account.getPasswordSalt();
        AuthPasswordChangeRequest request = passwordChangeRequest("Old@123456", "NewAdmin@123456");
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);
        when(sysAccountMapper.selectByIdForUpdate(eq(10L))).thenReturn(account);

        systemAuthService.changeCurrentPassword(AuthConstants.APP_ADMIN, "Bearer " + RAW_TOKEN, request);

        assertThat(account.getPasswordSalt()).isNotEqualTo(oldSalt);
        assertThat(PasswordHashUtils.matches("NewAdmin@123456", account.getPasswordSalt(), account.getPasswordHash())).isTrue();
        assertThat(account.getPasswordAlgo()).isEqualTo(PasswordHashUtils.ALGORITHM);
        assertThat(account.getPasswordExpired()).isEqualTo(AuthConstants.DISABLED);
        assertThat(account.getPasswordUpdatedAt()).isNotNull();
        verify(sysAccountMapper).updateById(account);
        verify(accountPasswordHistoryService).assertNotRecentlyUsed(account, "NewAdmin@123456");
        verify(accountPasswordHistoryService).recordCurrentPassword(eq(account), any(LocalDateTime.class));
        verify(sysAccountMfaTokenMapper).revokeLoginTickets(1L, 10L, account.getPasswordUpdatedAt());
    }

    /**
     * 登录前验证码应生成页面可见的图形验证码，不依赖账号、邮箱或短信通道。
     */
    @Test
    void sendLoginVerifyCodeShouldReturnCaptchaImageWithoutAccount() {
        when(sysAppMapper.selectOne(any())).thenReturn(adminApp());
        when(sysVerifyCodeMapper.selectCount(any())).thenReturn(0L);
        AuthVerifyCodeSendRequest request = new AuthVerifyCodeSendRequest();
        request.setScene("LOGIN");

        AuthVerifyCodeSendResponse response = systemAuthService.sendLoginVerifyCode(AuthConstants.APP_ADMIN, request, "127.0.0.1");

        assertThat(response.getReceiverType()).isEqualTo("CAPTCHA");
        assertThat(response.getMaskedReceiver()).isEqualTo("页面图形验证码");
        assertThat(response.getCaptchaImage()).startsWith("data:image/png;base64,");
        assertThat(response.getExpireSeconds()).isEqualTo(300);
        verify(sysVerifyCodeMapper).insert(argThat((SysVerifyCodeDO row) ->
                "LOGIN".equals(row.getScene())
                        && "CAPTCHA".equals(row.getReceiverType())
                        && "LOGIN_PAGE".equals(row.getReceiver())
                        && "PAGE_CAPTCHA".equals(row.getSendChannel())
                        && row.getCodeSalt() != null
                        && row.getCodeHash() != null
        ));
    }

    /**
     * 旧账号无配置、可选或豁免时，密码通过也不能建立会话或取得绑定材料。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyMfaPoliciesRequireEnrollmentApproval(boolean merchant) throws Exception {
        try (LoginDatabase database = loginDatabase(merchant)) {
            var mfa = mfaFixture(merchant);
            for (String policy : List.of("MISSING", AuthConstants.MFA_POLICY_OPTIONAL, AuthConstants.MFA_POLICY_EXEMPT)) {
                if (!"MISSING".equals(policy)) {
                    database.jdbc().update("DELETE FROM sys_account_mfa");
                    mfa.setMfaPolicy(policy);
                    mfa.setMfaStatus(AuthConstants.MFA_POLICY_EXEMPT.equals(policy)
                            ? AuthConstants.MFA_STATUS_EXEMPT : AuthConstants.MFA_STATUS_NOT_ENABLED);
                    mfa.setExemptUntil(LocalDateTime.now().plusDays(1));
                    sysAccountMfaMapper.insert(mfa);
                }
                assertThatThrownBy(() -> database.service().login(database.appCode(), loginRequest(merchant), "127.0.0.1", "fixture"))
                        .isInstanceOf(ServiceException.class).hasMessage("mfa enrollment approval is required")
                        .extracting("code").isEqualTo(ApiResultEnum.FORBIDDEN.getCode());
                assertThat(database.jdbc().queryForObject("SELECT used FROM sys_verify_code", Integer.class)).isEqualTo(1);
                database.jdbc().update("UPDATE sys_verify_code SET used = 0, used_at = NULL");
            }
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_account_mfa_token", Integer.class)).isZero();
            assertThat(database.jdbc().queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isZero();
        }
    }

    /**
     * 凭证版本切换后旧会话和 MFA 挑战均不能通过鉴权，完成验证的会话仍可使用和注销。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validatesSessionsOnlyAfterMfa(boolean merchant) throws Exception {
        try (LoginDatabase database = loginDatabase(merchant)) {
            var mfa = mfaFixture(merchant);
            sysAccountMfaMapper.insert(mfa);
            var legacy = activeSession(LocalDateTime.now());
            String legacyToken = LoginTokenUtils.generateToken();
            legacy.setAppId(mfa.getAppId());
            legacy.setAccountId(mfa.getAccountId());
            legacy.setUserId(mfa.getUserId());
            legacy.setMerchantId(mfa.getMerchantId());
            legacy.setTokenHash(LoginTokenUtils.hashToken(legacyToken));
            sysLoginSessionMapper.insert(legacy);

            var login = database.service().login(database.appCode(), loginRequest(merchant), "127.0.0.1", "fixture");
            assertThat(login.getMfaChallengeType()).isEqualTo(AuthConstants.MFA_CHALLENGE_VERIFY_REQUIRED);
            assertThat(login.getAccessToken()).isNull();
            for (String token : List.of(legacyToken, login.getLoginTicket())) {
                assertThatThrownBy(() -> database.service().currentUser(database.appCode(), "Bearer " + token))
                        .isInstanceOf(ServiceException.class).hasMessage("login token is invalid or expired");
                assertThatThrownBy(() -> database.service().check(database.appCode(), "Bearer " + token, "GET", "/protected", null))
                        .isInstanceOf(ServiceException.class).hasMessage("login token is invalid or expired");
            }

            var verify = new AuthMfaVerifyRequest();
            verify.setLoginTicket(login.getLoginTicket());
            verify.setTotpCode(fixtureTotp());
            var result = database.service().mfaVerify(database.appCode(), verify, "127.0.0.1", "fixture");
            String authorization = "Bearer " + result.getAccessToken();
            assertThat(result.getAccessToken()).startsWith("mfa.v1.");
            assertThat(database.service().currentUser(database.appCode(), authorization).getAccount().getAccountId())
                    .isEqualTo(mfa.getAccountId());
            assertThat(database.service().check(database.appCode(), authorization, "GET", "/protected", null).getAccountId())
                    .isEqualTo(mfa.getAccountId());
            database.service().logout(database.appCode(), authorization);
            assertThatThrownBy(() -> database.service().currentUser(database.appCode(), authorization))
                    .isInstanceOf(ServiceException.class).hasMessage("login token is invalid or expired");
        }
    }

    /**
     * 冻结商户必须在账号、验证码和密码校验前被拒绝登录。
     */
    @Test
    void frozenMerchantShouldBeRejectedBeforeLoginCredentialValidation() {
        MerchantRuntimeProfile merchant = activeMerchantInfo();
        merchant.setMerchantStatus(2);
        when(sysAppMapper.selectOne(any())).thenReturn(merchantApp());
        when(merchantRuntimeProfileCacheService.findRuntimeProfile("200045")).thenReturn(merchant);

        assertThatThrownBy(() -> systemAuthService.login(
                AuthConstants.APP_MERCHANT,
                merchantLoginRequest("Merchant@123456"),
                "127.0.0.1",
                "merchant-browser"))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.MERCHANT_FROZEN.getCode());

        verifyNoInteractions(sysAccountMapper, sysVerifyCodeMapper);
    }

    /**
     * 进件期商户完成首次绑定后仍按原权限进入门户。
     */
    @Test
    void onboardingMerchantShouldBindMfaAndRetainRestrictedPermissions() throws Exception {
        try (LoginDatabase database = loginDatabase(true)) {
            MerchantRuntimeProfile merchant = activeMerchantInfo();
            merchant.setMerchantStatus(2);
            merchant.setActivationStatus("NOT_READY");
            when(merchantRuntimeProfileCacheService.findRuntimeProfile("200045")).thenReturn(merchant);
            var pending = mfaFixture(true);
            pending.setMfaStatus(AuthConstants.MFA_STATUS_PENDING_BIND);
            pending.setPendingSecretCipher(pending.getSecretCipher());
            pending.setSecretCipher(null);
            sysAccountMfaMapper.insert(pending);

            var login = database.service().login(database.appCode(), loginRequest(true), "127.0.0.1", "fixture");
            assertThat(login.getMfaChallengeType()).isEqualTo(AuthConstants.MFA_CHALLENGE_BIND_REQUIRED);
            assertThat(login.getAccessToken()).isNull();
            var request = new AuthMfaBindConfirmRequest();
            request.setLoginTicket(login.getLoginTicket());
            request.setTotpCode(fixtureTotp());
            var response = database.service().mfaBindConfirm(database.appCode(), request, "127.0.0.1", "fixture");

            assertThat(response.getLoginStatus()).isEqualTo(AuthConstants.LOGIN_STATUS_SUCCESS);
            assertThat(response.getAccessToken()).startsWith("mfa.v1.");
            assertThat(response.getPermissions()).isEmpty();
        }
    }

    /**
     * 已批准的重绑在锁定到期后继续使用原待绑定密钥。
     */
    @Test
    void approvedResetRemainsAvailableAfterLockExpires() throws Exception {
        try (LoginDatabase database = loginDatabase(false)) {
            var resetting = mfaFixture(false);
            resetting.setBindTime(LocalDateTime.now().minusDays(1));
            resetting.setResetTime(LocalDateTime.now().minusHours(1));
            resetting.setMfaStatus(AuthConstants.MFA_STATUS_LOCKED);
            resetting.setLockedUntil(LocalDateTime.now().minusMinutes(1));
            resetting.setPendingSecretCipher(resetting.getSecretCipher());
            resetting.setSecretCipher(null);
            sysAccountMfaMapper.insert(resetting);
            var login = database.service().login(database.appCode(), loginRequest(false), "127.0.0.1", "fixture");
            assertThat(login.getMfaChallengeType()).isEqualTo(AuthConstants.MFA_CHALLENGE_RESET_BIND_REQUIRED);
            var request = new AuthMfaBindConfirmRequest();
            request.setLoginTicket(login.getLoginTicket());
            request.setTotpCode(fixtureTotp());
            assertThat(database.service().mfaBindConfirm(database.appCode(), request, "127.0.0.1", "fixture").getAccessToken())
                    .startsWith("mfa.v1.");
            assertThat(database.jdbc().queryForObject("SELECT pending_secret_cipher FROM sys_account_mfa", String.class)).isNull();
        }
    }

    /**
     * 冻结后即使旧会话尚未被清理，商户接口鉴权也必须立即拒绝访问。
     */
    @Test
    void frozenMerchantShouldBeRejectedWhenCheckingExistingSession() {
        SysLoginSessionDO session = activeSession(LocalDateTime.now().minusMinutes(5));
        session.setAppId(2L);
        session.setAccountId(60L);
        session.setUserId(70L);
        SysAccountDO account = merchantAccountWithPassword("Merchant@123456");
        MerchantRuntimeProfile merchant = activeMerchantInfo();
        merchant.setMerchantStatus(2);
        when(sysAppMapper.selectOne(any())).thenReturn(merchantApp());
        when(sysLoginSessionMapper.selectOne(any())).thenReturn(session);
        when(sysAccountMapper.selectById(eq(60L))).thenReturn(account);
        when(merchantRuntimeProfileCacheService.findRuntimeProfile("200045")).thenReturn(merchant);

        assertThatThrownBy(() -> systemAuthService.check(
                AuthConstants.APP_MERCHANT,
                "Bearer " + RAW_TOKEN,
                "GET",
                "/merchant/info",
                "merchant:info:view"))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.MERCHANT_FROZEN.getCode());

        verifyNoInteractions(sysUserMapper);
    }

    /** 同一个 MFA 会话依次经历历史授权、撤权回滚、全撤、仅恢复菜单和恢复接口。 */
    @ParameterizedTest
    @ValueSource(strings = {"MERCHANT_ADMIN_200045", "MERCHANT_OPERATOR"})
    void currentSessionHonorsEmptyPlatformGrantsAndRestoredAccess(String roleCode) throws Exception {
        String permission = "merchant:transaction:order:list";
        stubMerchantRoleDirectory(roleCode, permission);
        try (LoginDatabase database = loginDatabase(true)) {
            var service = database.service();
            String app = database.appCode();
            var jdbc = database.jdbc();
            sysAccountMfaMapper.insert(mfaFixture(true));
            var login = service.login(app, loginRequest(true), "127.0.0.1", "fixture");
            var verify = new AuthMfaVerifyRequest();
            verify.setLoginTicket(login.getLoginTicket());
            verify.setTotpCode(fixtureTotp());
            var response = service.mfaVerify(app, verify, "127.0.0.1", "fixture");
            String token = "Bearer " + response.getAccessToken();
            assertThat(response.getPermissions()).containsExactly(permission);
            assertThat(service.check(app, token, "GET", "/merchant/orders", permission)).isNotNull();

            // 旧系统授权仍在表中。状态切换只能在提交后生效，其他商户的人工授权不能补回权限。
            jdbc.update("""
                    INSERT INTO sys_merchant_menu_grant (app_id, merchant_id, menu_id, grant_source)
                    VALUES (2, '200045', 11, 'SYSTEM'), (2, '200046', 11, 'ADMIN')
                    """);
            jdbc.update("""
                    INSERT INTO sys_merchant_permission_grant (app_id, merchant_id, permission_id, grant_source)
                    VALUES (2, '200045', 21, 'SYSTEM'), (2, '200046', 21, 'ADMIN')
                    """);
            database.transaction().executeWithoutResult(status -> {
                merchantGrantStateMapper.markAdminManaged(2L, "200045");
                status.setRollbackOnly();
            });
            assertThat(service.check(app, token, "GET", "/merchant/orders", permission)).isNotNull();
            merchantGrantStateMapper.markAdminManaged(2L, "200045");
            assertThatThrownBy(() -> service.check(app, token, "GET", "/merchant/orders", permission))
                    .isInstanceOf(ServiceException.class).extracting("code").isEqualTo(ApiResultEnum.FORBIDDEN.getCode());
            AuthLoginResponse revoked = service.currentUser(app, token);
            assertThat(revoked.getMenus()).isEmpty();
            assertThat(revoked.getPermissions()).isEmpty();

            jdbc.update("UPDATE sys_merchant_menu_grant SET grant_source = 'ADMIN' WHERE merchant_id = '200045'");
            assertThat(service.currentUser(app, token).getMenus()).hasSize(1);
            assertThatThrownBy(() -> service.check(app, token, "GET", "/merchant/orders", permission))
                    .isInstanceOf(ServiceException.class).extracting("code").isEqualTo(ApiResultEnum.FORBIDDEN.getCode());

            jdbc.update("UPDATE sys_merchant_permission_grant SET grant_source = 'ADMIN' WHERE merchant_id = '200045'");
            assertThat(service.currentUser(app, token).getPermissions()).containsExactly(permission);
            assertThat(service.check(app, token, "GET", "/merchant/orders", permission)).isNotNull();

            // 与 Admin 覆盖保存空集合相同，软删除最后两条人工关系，并保留人工管理标记。
            database.transaction().executeWithoutResult(status -> {
                merchantGrantStateMapper.markAdminManaged(2L, "200045");
                jdbc.update("UPDATE sys_merchant_menu_grant SET status = 0, deleted = id WHERE merchant_id = '200045'");
                jdbc.update("UPDATE sys_merchant_permission_grant SET status = 0, deleted = id WHERE merchant_id = '200045'");
            });
            assertThat(service.currentUser(app, token).getMenus()).isEmpty();
            assertThatThrownBy(() -> service.check(app, token, "GET", "/merchant/orders", permission))
                    .isInstanceOf(ServiceException.class).extracting("code").isEqualTo(ApiResultEnum.FORBIDDEN.getCode());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_login_session", Integer.class)).isOne();
        }
    }

    /** 角色目录固定，登录、授权状态和授权关系使用实际 Mapper。 */
    private void stubMerchantRoleDirectory(String roleCode, String permissionCode) {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        assistant.setCurrentNamespace(getClass().getName());
        TableInfoHelper.initTableInfo(assistant, SysPermissionDO.class);
        SysMerchantUserRoleDO userRole = new SysMerchantUserRoleDO();
        userRole.setRoleId(5L);
        when(sysMerchantUserRoleMapper.selectList(any())).thenReturn(List.of(userRole));
        SysRoleDO role = new SysRoleDO();
        role.setId(5L);
        role.setRoleCode(roleCode);
        when(sysRoleMapper.selectList(any())).thenReturn(List.of(role));
        SysRoleMenuDO roleMenu = new SysRoleMenuDO();
        roleMenu.setMenuId(11L);
        when(sysRoleMenuMapper.selectList(any())).thenReturn(List.of(roleMenu));
        SysRolePermissionDO rolePermission = new SysRolePermissionDO();
        rolePermission.setPermissionId(21L);
        when(sysRolePermissionMapper.selectList(any())).thenReturn(List.of(rolePermission));

        SysMenuDO menu = new SysMenuDO();
        menu.setId(11L);
        menu.setParentId(0L);
        menu.setMenuType("MENU");
        menu.setMenuCode("orders");
        menu.setRoutePath("/orders");
        menu.setPermissionCode(permissionCode);
        when(sysMenuMapper.selectList(any())).thenReturn(List.of(menu));
        SysPermissionDO permission = new SysPermissionDO();
        permission.setId(21L);
        permission.setPermissionCode(permissionCode);
        when(sysPermissionMapper.selectList(any())).thenReturn(List.of(permission));
    }

    /**
     * 密码错误抛出业务异常前必须发布独立审计事件，认证事务不得直接写登录日志表。
     */
    @Test
    void failedLoginShouldPublishAuditEventInsteadOfWritingLoginLogInAuthenticationTransaction() {
        String correctPassword = "Merchant@123456";
        SysAccountDO account = merchantAccountWithPassword(correctPassword);
        when(sysAppMapper.selectOne(any())).thenReturn(merchantApp());
        when(merchantRuntimeProfileCacheService.findRuntimeProfile("200045")).thenReturn(activeMerchantInfo());
        when(sysMerchantUserMapper.selectOne(any())).thenReturn(merchantAccountUser());
        when(sysAccountMapper.selectById(eq(60L))).thenReturn(account);
        when(sysAccountMapper.selectByIdForUpdate(60L)).thenReturn(account);
        when(sysVerifyCodeMapper.selectByIdForUpdate(900L)).thenReturn(validLoginCaptcha());

        assertThatThrownBy(() -> systemAuthService.login(
                AuthConstants.APP_MERCHANT,
                merchantLoginRequest("Wrong@123456"),
                "127.0.0.1",
                "merchant-browser"))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.UNAUTHORIZED.getCode());

        verify(applicationEventPublisher).publishEvent(argThat((LoginAuditEvent event) ->
                event.eventId() != null
                        && event.appId().equals(2L)
                        && event.accountId().equals(60L)
                        && event.loginStatus() == 0
                        && "password mismatch".equals(event.failReason())));
        verifyNoInteractions(sysLoginLogMapper);
    }

    private SysAppDO adminApp() {
        SysAppDO app = new SysAppDO();
        app.setId(1L);
        app.setAppCode(AuthConstants.APP_ADMIN);
        app.setAppName("Admin");
        app.setStatus(AuthConstants.ENABLED);
        app.setDeleted(AuthConstants.NOT_DELETED);
        return app;
    }

    private SysAppDO merchantApp() {
        SysAppDO app = new SysAppDO();
        app.setId(2L);
        app.setAppCode(AuthConstants.APP_MERCHANT);
        app.setAppName("Merchant");
        app.setStatus(AuthConstants.ENABLED);
        app.setDeleted(AuthConstants.NOT_DELETED);
        return app;
    }

    private MerchantRuntimeProfile activeMerchantInfo() {
        MerchantRuntimeProfile merchant = new MerchantRuntimeProfile();
        merchant.setId(50L);
        merchant.setMerchantId("200045");
        merchant.setMerchantStatus(AuthConstants.ENABLED);
        merchant.setActivationStatus("ACTIVE");
        return merchant;
    }

    private SysAccountDO adminAccount() {
        SysAccountDO account = new SysAccountDO();
        account.setId(10L);
        account.setAppId(1L);
        account.setUserId(20L);
        account.setLoginAccount("admin");
        account.setMobile("13900139000");
        account.setEmail("account@example.com");
        account.setStatus(AuthConstants.ENABLED);
        account.setDeleted(AuthConstants.NOT_DELETED);
        return account;
    }

    private SysAccountDO adminAccountWithPassword(String password) {
        SysAccountDO account = adminAccount();
        String salt = PasswordHashUtils.generateSalt();
        account.setPasswordSalt(salt);
        account.setPasswordHash(PasswordHashUtils.hashPassword(password, salt));
        account.setPasswordAlgo(PasswordHashUtils.ALGORITHM);
        account.setPasswordExpired(AuthConstants.DISABLED);
        return account;
    }

    private SysUserDO adminUser() {
        SysUserDO user = new SysUserDO();
        user.setId(20L);
        user.setRealName("Admin");
        user.setMobile("13800138000");
        user.setEmail("admin@example.com");
        user.setCreatedAt(LocalDateTime.of(2026, 7, 11, 10, 20, 30));
        user.setStatus(AuthConstants.ENABLED);
        user.setDeleted(AuthConstants.NOT_DELETED);
        return user;
    }

    private SysAccountDO merchantAccountWithPassword(String password) {
        SysAccountDO account = new SysAccountDO();
        String salt = PasswordHashUtils.generateSalt();
        account.setId(60L);
        account.setAppId(2L);
        account.setUserId(70L);
        account.setMerchantId("200045");
        account.setLoginAccount("200045_operator");
        account.setPasswordSalt(salt);
        account.setPasswordHash(PasswordHashUtils.hashPassword(password, salt));
        account.setPasswordAlgo(PasswordHashUtils.ALGORITHM);
        account.setStatus(AuthConstants.ENABLED);
        account.setLocked(AuthConstants.DISABLED);
        account.setDeleted(AuthConstants.NOT_DELETED);
        return account;
    }

    private SysUserDO merchantUser() {
        SysUserDO user = new SysUserDO();
        user.setId(70L);
        user.setRealName("Merchant Operator");
        user.setStatus(AuthConstants.ENABLED);
        user.setDeleted(AuthConstants.NOT_DELETED);
        return user;
    }

    private SysMerchantUserDO merchantAccountUser() {
        SysMerchantUserDO merchantUser = new SysMerchantUserDO();
        merchantUser.setId(80L);
        merchantUser.setMerchantId("200045");
        merchantUser.setAccountId(60L);
        merchantUser.setLoginAccount("operator");
        merchantUser.setStatus(AuthConstants.ENABLED);
        merchantUser.setDeleted(AuthConstants.NOT_DELETED);
        return merchantUser;
    }

    private SysAccountMfaDO mfaFixture(boolean merchant) {
        var mfa = enabledAdminMfa(TEST_TOTP_SECRET);
        mfa.setAppId(merchant ? 2L : 1L);
        mfa.setAccountId(merchant ? 60L : 10L);
        mfa.setUserId(merchant ? 70L : 20L);
        mfa.setMerchantId(merchant ? "200045" : null);
        return mfa;
    }

    private String fixtureTotp() throws Exception {
        return generateTotp("12345678901234567890".getBytes(StandardCharsets.US_ASCII),
                Instant.now().getEpochSecond() / 30);
    }

    private SysAccountMfaDO enabledAdminMfa(String secret) {
        SysAccountMfaDO mfa = new SysAccountMfaDO();
        mfa.setId(300L);
        mfa.setAppId(1L);
        mfa.setAccountId(10L);
        mfa.setMfaPolicy(AuthConstants.MFA_POLICY_REQUIRED);
        mfa.setMfaStatus(AuthConstants.MFA_STATUS_ENABLED);
        mfa.setSecretCipher(MfaSecretCrypto.encrypt(secret));
        mfa.setFailedVerifyCount(0);
        mfa.setDeleted(AuthConstants.NOT_DELETED);
        return mfa;
    }

    private String generateTotp(byte[] secret, long step) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secret, "HmacSHA1"));
        byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
        int offset = hash[hash.length - 1] & 0x0F;
        int binary = ((hash[offset] & 0x7F) << 24)
                | ((hash[offset + 1] & 0xFF) << 16)
                | ((hash[offset + 2] & 0xFF) << 8)
                | (hash[offset + 3] & 0xFF);
        return String.format(Locale.ROOT, "%06d", binary % 1_000_000);
    }

    private SysVerifyCodeDO validLoginCaptcha() {
        SysVerifyCodeDO verifyCode = new SysVerifyCodeDO();
        String salt = PasswordHashUtils.generateSalt();
        verifyCode.setId(900L);
        verifyCode.setAppId(2L);
        verifyCode.setScene("LOGIN");
        verifyCode.setReceiverType("CAPTCHA");
        verifyCode.setReceiver("LOGIN_PAGE");
        verifyCode.setSendIp("127.0.0.1");
        verifyCode.setCodeSalt(salt);
        verifyCode.setCodeHash(PasswordHashUtils.hashPassword("abcde", salt));
        verifyCode.setVerifyCount(0);
        verifyCode.setUsed(AuthConstants.DISABLED);
        verifyCode.setExpireAt(LocalDateTime.now().plusMinutes(5));
        return verifyCode;
    }

    private AuthLoginRequest merchantLoginRequest(String password) {
        AuthLoginRequest request = new AuthLoginRequest();
        request.setMerchantId("200045");
        request.setLoginAccount("operator");
        request.setPassword(password);
        request.setVerifyCodeId("900");
        request.setVerifyCode("ABCDE");
        return request;
    }

    private SysAccountRoleDO adminAccountRole() {
        SysAccountRoleDO accountRole = new SysAccountRoleDO();
        accountRole.setAppId(1L);
        accountRole.setAccountId(10L);
        accountRole.setRoleId(30L);
        accountRole.setDeleted(AuthConstants.NOT_DELETED);
        return accountRole;
    }

    private SysRoleDO adminRole() {
        SysRoleDO role = new SysRoleDO();
        role.setId(30L);
        role.setAppId(1L);
        role.setRoleCode("SUPER_ADMIN");
        role.setRoleName("超级管理员");
        role.setStatus(AuthConstants.ENABLED);
        role.setDeleted(AuthConstants.NOT_DELETED);
        return role;
    }

    private SysLoginSessionDO activeSession(LocalDateTime lastActiveAt) {
        SysLoginSessionDO session = new SysLoginSessionDO();
        session.setId(100L);
        session.setAppId(1L);
        session.setAccountId(10L);
        session.setUserId(20L);
        session.setTokenHash(LoginTokenUtils.hashToken(RAW_TOKEN));
        session.setExpireAt(LocalDateTime.now().plusHours(1));
        session.setLogout(0);
        session.setCreatedAt(lastActiveAt);
        session.setUpdatedAt(lastActiveAt);
        return session;
    }

    private AuthPasswordChangeRequest passwordChangeRequest(String oldPassword, String newPassword) {
        AuthPasswordChangeRequest request = new AuthPasswordChangeRequest();
        request.setOldPassword(oldPassword);
        request.setNewPassword(newPassword);
        return request;
    }

    /** 使用与登录相同的真实 Mapper 和事务管理器，不沿用业务事务的回滚状态。 */
    private OperationMfaVerifier operationVerifier(LoginDatabase db) {
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(db.transaction().getTransactionManager());
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(new OperationMfaService(sysAccountMfaMapper, sysAccountMfaTokenMapper,
                sysAccountMfaLogMapper, 120));
        proxy.addAdvice(advice);
        return (OperationMfaVerifier) proxy.getProxy();
    }

    private InternalAuthAccount operator(boolean merchant) {
        var mfa = mfaFixture(merchant);
        sysAccountMfaMapper.insert(mfa);
        var actor = new InternalAuthAccount();
        actor.setAccountId(mfa.getAccountId());
        actor.setUserId(mfa.getUserId());
        actor.setAppId(mfa.getAppId());
        actor.setMerchantId(mfa.getMerchantId());
        return actor;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void operationIsBoundToActionSessionAndTimeStep(boolean merchant) throws Exception {
        try (var db = loginDatabase(merchant)) {
            var api = operationVerifier(db);
            var actor = operator(merchant);
            String ticket = api.issue(actor, "KEY_COPY", "session-and-request");
            String code = fixtureTotp();
            assertThat(api.consume(actor, "KEY_COPY", "other", ticket, code)).isEqualTo(Result.EXPIRED);
            assertThat(api.consume(actor, "KEY_VIEW", "session-and-request", ticket, code)).isEqualTo(Result.EXPIRED);
            assertThat(api.consume(actor, "KEY_COPY", "session-and-request", ticket, code)).isEqualTo(Result.VERIFIED);
            assertThat(api.consume(actor, "KEY_COPY", "session-and-request", ticket, code)).isEqualTo(Result.EXPIRED);
            String second = api.issue(actor, "KEY_VIEW", "other");
            assertThat(api.consume(actor, "KEY_VIEW", "other", second, code)).isEqualTo(Result.INVALID);
            String expired = api.issue(actor, "KEY_VIEW", "other");
            // datetime(3) 会四舍五入当前时间，固定使用过去的时刻，避免亚毫秒边界误判。
            db.jdbc().update("UPDATE sys_account_mfa_token SET expire_at = TIMESTAMP '2020-01-01 00:00:00'");
            assertThat(api.consume(actor, "KEY_VIEW", "other", expired, code)).isEqualTo(Result.EXPIRED);
            assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM sys_account_mfa_log", Integer.class)).isEqualTo(2);
        }
    }

    @Test
    void invalidOperationsCommitFailureAndLockEvenIfBusinessRollsBack() throws Exception {
        try (var db = loginDatabase(false)) {
            var api = operationVerifier(db);
            var actor = operator(false);
            db.transaction().executeWithoutResult(tx -> {
                for (int i = 1; i <= 5; i++) {
                    String ticket = api.issue(actor, "MFA_RESET", "target");
                    assertThat(api.consume(actor, "MFA_RESET", "target", ticket, "bad"))
                            .isEqualTo(i == 5 ? Result.LOCKED : Result.INVALID);
                }
                tx.setRollbackOnly();
            });
            assertThat(db.jdbc().queryForObject("SELECT failed_verify_count FROM sys_account_mfa", Integer.class)).isEqualTo(5);
            assertThat(db.jdbc().queryForObject("SELECT mfa_status FROM sys_account_mfa", String.class)).isEqualTo("LOCKED");
            assertThat(api.consume(actor, "MFA_RESET", "target", api.issue(actor, "MFA_RESET", "target"), fixtureTotp()))
                    .isEqualTo(Result.LOCKED);
        }
    }

    @Test
    void expiredLockRestoresOnlyAnActiveBinding() throws Exception {
        try (var db = loginDatabase(false)) {
            var api = operationVerifier(db);
            var actor = operator(false);
            db.jdbc().update("UPDATE sys_account_mfa SET mfa_status='LOCKED', failed_verify_count=5, "
                    + "locked_until=TIMESTAMP '2020-01-01 00:00:00'");
            String ticket = api.issue(actor, "KEY_COPY", "target");
            assertThat(api.consume(actor, "KEY_COPY", "target", ticket, fixtureTotp())).isEqualTo(Result.VERIFIED);
            assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM sys_account_mfa WHERE mfa_status='ENABLED' "
                    + "AND failed_verify_count=0 AND locked_until IS NULL", Integer.class)).isEqualTo(1);
            db.jdbc().update("UPDATE sys_account_mfa SET mfa_status='LOCKED', pending_secret_cipher='pending', "
                    + "locked_until=TIMESTAMP '2020-01-01 00:00:00', reset_time=CURRENT_TIMESTAMP, bind_time=NULL");
            String reset = api.issue(actor, "KEY_COPY", "target");
            assertThat(api.consume(actor, "KEY_COPY", "target", reset, fixtureTotp())).isEqualTo(Result.LOCKED);
        }
    }

    @Test
    void concurrentOperationTicketExecutesOnce() throws Exception {
        try (var db = loginDatabase(true)) {
            var api = operationVerifier(db);
            var actor = operator(true);
            String ticket = api.issue(actor, "KEY_DOWNLOAD", "one");
            String code = fixtureTotp();
            var pool = Executors.newFixedThreadPool(2);
            var signal = new CountDownLatch(1);
            try {
                java.util.concurrent.Callable<Result> attempt = () -> {
                    signal.await();
                    return api.consume(actor, "KEY_DOWNLOAD", "one", ticket, code);
                };
                var left = pool.submit(attempt);
                var right = pool.submit(attempt);
                signal.countDown();
                assertThat(List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(Result.VERIFIED, Result.EXPIRED);
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
