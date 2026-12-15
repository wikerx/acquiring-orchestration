package com.scott.payment.component.core.auth;

/** 仅提供受控的材料类型枚举供操作审计，避免序列化请求或返回内容。 */
public interface OperationMaterial {

    /** 返回本次操作涉及的材料类型。 */
    Enum<?> auditMaterialType();
}
