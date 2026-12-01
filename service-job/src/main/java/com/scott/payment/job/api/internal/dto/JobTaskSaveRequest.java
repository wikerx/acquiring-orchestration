package com.scott.payment.job.api.internal.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 创建任务定义及其初始状态的请求。
 */
public class JobTaskSaveRequest extends JobTaskEditRequest {

    @Override
    @NotBlank(message = "status must not be blank")
    public String getStatus() {
        return super.getStatus();
    }
}
