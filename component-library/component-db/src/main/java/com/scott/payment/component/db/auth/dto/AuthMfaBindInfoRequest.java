package com.scott.payment.component.db.auth.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 首次绑定 MFA 时通过请求正文传递短期登录票据，避免进入 URL。
 *
 * @param loginTicket 账号密码验证通过后签发的短期票据
 */
public record AuthMfaBindInfoRequest(@NotBlank(message = "loginTicket is required") String loginTicket) {
}
