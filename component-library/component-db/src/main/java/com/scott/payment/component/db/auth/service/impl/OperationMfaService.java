package com.scott.payment.component.db.auth.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.LoginTokenUtils;
import com.scott.payment.component.core.auth.OperationMfaVerifier;
import com.scott.payment.component.db.auth.constant.AuthConstants;
import com.scott.payment.component.db.auth.entity.SysAccountMfaDO;
import com.scott.payment.component.db.auth.entity.SysAccountMfaLogDO;
import com.scott.payment.component.db.auth.entity.SysAccountMfaTokenDO;
import com.scott.payment.component.db.auth.mapper.SysAccountMfaLogMapper;
import com.scott.payment.component.db.auth.mapper.SysAccountMfaMapper;
import com.scott.payment.component.db.auth.mapper.SysAccountMfaTokenMapper;
import com.scott.payment.component.db.auth.support.MfaBindingState;
import com.scott.payment.component.db.auth.support.MfaSecretCrypto;
import com.scott.payment.component.db.auth.support.TotpUtils;
import com.scott.payment.component.db.constant.DataSourceName;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;

/** 操作挑战与登录共用账户行锁和最后成功时间步，避免跨入口重复使用动态码。 */
@Service
public class OperationMfaService implements OperationMfaVerifier {

    private static final int MAX_FAILURES = 5;
    private static final int LOCK_MINUTES = 15;
    private final SysAccountMfaMapper accounts;
    private final SysAccountMfaTokenMapper tokens;
    private final SysAccountMfaLogMapper logs;
    private final int ttlSeconds;

    public OperationMfaService(SysAccountMfaMapper accounts, SysAccountMfaTokenMapper tokens,
                               SysAccountMfaLogMapper logs,
                               @Value("${payment.mfa.operation-ttl-seconds:120}") int ttlSeconds) {
        this.accounts = accounts;
        this.tokens = tokens;
        this.logs = logs;
        this.ttlSeconds = Math.max(30, Math.min(300, ttlSeconds));
    }

    /** 为操作者和指定动作签发短时票据，数据库只保存绑定上下文与票据共同生成的摘要。 */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public String issue(InternalAuthAccount actor, String action, String binding) {
        String ticket = LoginTokenUtils.generateToken();
        LocalDateTime now = LocalDateTime.now();
        SysAccountMfaTokenDO token = new SysAccountMfaTokenDO();
        token.setAppId(actor.getAppId());
        token.setAccountId(actor.getAccountId());
        token.setTokenType("OPERATION_MFA");
        token.setChallengeType(action);
        token.setTokenHash(LoginTokenUtils.hashToken(binding + "." + ticket));
        token.setExpireAt(now.plusSeconds(ttlSeconds));
        token.setUsed(0);
        token.setCreatedAt(now);
        token.setUpdatedAt(now);
        token.setDeleted(0L);
        requireOne(tokens.insert(token));
        return ticket;
    }

    /** 预期拒绝使用返回值，确保失败计数、锁定及审计不会跟随外层异常回滚。 */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public Result consume(InternalAuthAccount actor, String action, String binding, String ticket, String code) {
        if (!StringUtils.hasText(ticket) || ticket.length() > 128) {
            return Result.EXPIRED;
        }
        SysAccountMfaDO account = accounts.selectByAccountForUpdate(actor.getAppId(), actor.getAccountId());
        LocalDateTime now = LocalDateTime.now();
        String hash = LoginTokenUtils.hashToken(binding + "." + ticket);
        if (tokens.consumeOperation(actor.getAppId(), actor.getAccountId(), action, hash, now) != 1) {
            return Result.EXPIRED;
        }
        Result result = verify(account, code, now);
        SysAccountMfaLogDO log = new SysAccountMfaLogDO();
        log.setAppId(actor.getAppId());
        log.setAccountId(actor.getAccountId());
        log.setUserId(actor.getUserId());
        log.setMerchantId(actor.getMerchantId());
        log.setOperatorAccountId(actor.getAccountId());
        log.setOperatorLoginAccount(actor.getLoginAccount());
        log.setActionType("OPERATION_VERIFY");
        log.setResult(result == Result.VERIFIED ? "SUCCESS" : "FAILED");
        log.setReason(action + " " + result.name());
        log.setEventTime(now);
        log.setCreatedAt(now);
        requireOne(logs.insert(log));
        return result;
    }

    private Result verify(SysAccountMfaDO account, String code, LocalDateTime now) {
        if (account == null || AuthConstants.MFA_POLICY_EXEMPT.equals(account.getMfaPolicy())
                || !StringUtils.hasText(account.getSecretCipher())
                || !AuthConstants.MFA_TYPE_TOTP.equals(account.getMfaType())
                || (account.getLockedUntil() != null && account.getLockedUntil().isAfter(now))) {
            return Result.LOCKED;
        }
        if (AuthConstants.MFA_STATUS_LOCKED.equals(account.getMfaStatus())
                && account.getLockedUntil() != null) {
            account.setMfaStatus(MfaBindingState.statusAfterUnlock(account));
            account.setLockedUntil(null);
            account.setFailedVerifyCount(0);
        }
        if (!AuthConstants.MFA_STATUS_ENABLED.equals(account.getMfaStatus())) {
            return Result.LOCKED;
        }
        Long step = code != null && code.matches("[0-9]{6}")
                ? TotpUtils.verify(MfaSecretCrypto.decrypt(account.getSecretCipher()), code, Instant.now(), 30, 1)
                : null;
        account.setUpdatedAt(now);
        if (step == null || (account.getLastSuccessTimeStep() != null && step <= account.getLastSuccessTimeStep())) {
            int failures = Objects.requireNonNullElse(account.getFailedVerifyCount(), 0) + 1;
            account.setFailedVerifyCount(failures);
            if (failures >= MAX_FAILURES) {
                account.setMfaStatus(AuthConstants.MFA_STATUS_LOCKED);
                account.setLockedUntil(now.plusMinutes(LOCK_MINUTES));
            }
            saveVerification(account);
            return failures >= MAX_FAILURES ? Result.LOCKED : Result.INVALID;
        }
        account.setLastSuccessTimeStep(step);
        account.setLastVerifyTime(now);
        account.setFailedVerifyCount(0);
        saveVerification(account);
        return Result.VERIFIED;
    }

    /** 显式清除已过期的锁定时间，避免默认的非空字段更新策略留下旧值。 */
    private void saveVerification(SysAccountMfaDO account) {
        requireOne(accounts.update(account, Wrappers.<SysAccountMfaDO>lambdaUpdate()
                .eq(SysAccountMfaDO::getId, account.getId())
                .set(account.getLockedUntil() == null, SysAccountMfaDO::getLockedUntil, null)));
    }

    private static void requireOne(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("操作 MFA 状态写入失败");
        }
    }
}
