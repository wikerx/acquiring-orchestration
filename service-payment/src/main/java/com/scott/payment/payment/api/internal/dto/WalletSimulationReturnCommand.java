package com.scott.payment.payment.api.internal.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** 钱包回跳携带尝试令牌及渠道交易号，服务端必须核实二者属于同一次尝试。 */
public record WalletSimulationReturnCommand(
        @NotBlank @Pattern(regexp = "[0-9]{16,32}\\.[a-f0-9]{64}") String returnToken,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{8,40}") String transactionId) {
    /** 隐去回跳凭据和交易标识，防止诊断输出泄露可用于恢复会话的信息。 */
    @Override
    public String toString() {
        return "WalletSimulationReturnCommand";
    }
}
