package com.scott.payment.component.security.openapi;

import com.scott.payment.component.core.auth.OperationMaterial;
import lombok.Data;

/**
 * openAPI密钥export请求模型，位于 公共组件库，定义调用方必须提供或可选提供的字段，不直接执行业务逻辑。
 */
@Data
public class OpenApiKeyExportRequest implements OperationMaterial {

    /**
     * 需要导出的密钥材料类型。
     */
    private OpenApiKeyType keyType;

    /**
     * 导出格式，复制时通常使用 TEXT，下载时使用 TXT、PEM、PROPERTIES 或 ZIP。
     */
    private OpenApiKeyExportFormat exportFormat;

    /** 从导出请求中提取所选密钥类型，避免把完整请求作为审计材料。 */
    @Override
    public OpenApiKeyType auditMaterialType() {
        return keyType;
    }
}
