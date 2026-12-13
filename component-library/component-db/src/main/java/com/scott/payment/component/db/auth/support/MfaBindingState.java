package com.scott.payment.component.db.auth.support;

import com.scott.payment.component.db.auth.constant.AuthConstants;
import com.scott.payment.component.db.auth.entity.SysAccountMfaDO;
import org.springframework.util.StringUtils;

/**
 * 根据数据库保存的绑定和重置记录恢复 MFA 锁定前的状态。
 */
public final class MfaBindingState {

    private MfaBindingState() {
    }

    /**
     * 区分待重绑、已绑定和首次待绑定，解锁不能重新授权绑定。
     *
     * @param mfa 当前 MFA 配置
     * @return 解锁后可恢复的状态
     */
    public static String statusAfterUnlock(SysAccountMfaDO mfa) {
        boolean hasPendingSecret = StringUtils.hasText(mfa.getPendingSecretCipher());
        if (hasPendingSecret && mfa.getResetTime() != null
                && (mfa.getBindTime() == null || mfa.getResetTime().isAfter(mfa.getBindTime()))) {
            return AuthConstants.MFA_STATUS_RESET_REQUIRED;
        }
        if (StringUtils.hasText(mfa.getSecretCipher())) {
            return AuthConstants.MFA_STATUS_ENABLED;
        }
        return hasPendingSecret && mfa.getBindTime() == null
                ? AuthConstants.MFA_STATUS_PENDING_BIND : AuthConstants.MFA_STATUS_NOT_ENABLED;
    }
}
