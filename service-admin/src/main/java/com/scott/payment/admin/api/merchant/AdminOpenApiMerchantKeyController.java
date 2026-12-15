package com.scott.payment.admin.api.merchant;

import com.scott.payment.admin.application.merchant.AdminMerchantInfoApplicationService;
import com.scott.payment.admin.application.system.AdminOperLogApplicationService;
import com.scott.payment.admin.dto.SysOperLogDTO;
import com.scott.payment.admin.dto.SysOperLogQueryRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantSecurityMaterialDTO;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.model.CommonResult;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.security.openapi.OpenApiKeyAuditService;
import com.scott.payment.component.security.openapi.OpenApiKeyCopyResponse;
import com.scott.payment.component.security.openapi.OpenApiKeyDownloadFile;
import com.scott.payment.component.security.openapi.OpenApiKeyExportFormat;
import com.scott.payment.component.security.openapi.OpenApiKeyExportRequest;
import com.scott.payment.component.security.openapi.OpenApiKeyType;
import com.scott.payment.component.security.openapi.OpenApiMerchantKeyMaterialService;
import com.scott.payment.component.security.openapi.OpenApiMerchantKeyMaterialVO;
import com.scott.payment.component.web.auth.annotation.ApplicationPermissionCheck;
import com.scott.payment.component.web.auth.annotation.OperationMfa;
import com.scott.payment.component.web.auth.annotation.RequiresPermission;
import com.scott.payment.component.web.operation.annotation.OperationLog;
import com.scott.payment.component.web.operation.constant.OperationTypeConstants;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.scott.payment.component.core.model.CommonResult.success;

/**
 * 管理端商户 OpenAPI 密钥 HTTP 控制器，用于运营后台，只承接参数、鉴权注解和统一响应，业务编排委托应用服务。
 */
@RestController
@RequestMapping("/admin/openapi/merchant-keys")
public class AdminOpenApiMerchantKeyController {

    private static final String OPENAPI_KEY_MODULE_NAME = "OpenAPI对接材料";

    /**
     * 商户管理敏感或密钥相关字段，日志和接口展示必须脱敏，必要时仅保存密文。
     */
    private final OpenApiMerchantKeyMaterialService keyMaterialService;
    /**
     * 商户管理敏感或密钥相关字段，日志和接口展示必须脱敏，必要时仅保存密文。
     */
    private final OpenApiKeyAuditService keyAuditService;
    private final AdminMerchantInfoApplicationService merchantInfoApplicationService;
    private final AdminOperLogApplicationService adminOperLogApplicationService;

    /**
     * 创建管理后台 OpenAPI 商户密钥材料接口。
     *
     * @param keyMaterialService            密钥材料统一服务
     * @param keyAuditService               密钥审计辅助服务
     * @param merchantInfoApplicationService 商户资料应用服务
     * @param adminOperLogApplicationService 操作日志应用服务
     */
    public AdminOpenApiMerchantKeyController(OpenApiMerchantKeyMaterialService keyMaterialService,
                                             OpenApiKeyAuditService keyAuditService,
                                             AdminMerchantInfoApplicationService merchantInfoApplicationService,
                                             AdminOperLogApplicationService adminOperLogApplicationService) {
        this.keyMaterialService = keyMaterialService;
        this.keyAuditService = keyAuditService;
        this.merchantInfoApplicationService = merchantInfoApplicationService;
        this.adminOperLogApplicationService = adminOperLogApplicationService;
    }

    /**
     * 查询商户 OpenAPI 对接材料概要。
     *
     * @param merchantId 商户号
     * @return 对接材料概要
     */
    @GetMapping("/{merchantId}")
    @RequiresPermission("merchant:material:view")
    public CommonResult<OpenApiMerchantKeyMaterialVO> getMaterial(@PathVariable("merchantId") String merchantId) {
        merchantInfoApplicationService.requireMaterialScope(merchantId);
        return success(keyMaterialService.queryMaterial(merchantId));
    }

    /**
     * 复制商户 OpenAPI 接入材料。响应内容可能包含敏感密钥，切勿写入日志。
     *
     * @param merchantId 商户号
     * @param request    复制请求
     * @return 可复制文本
     */
    @OperationMfa("KEY_COPY")
    @PostMapping("/{merchantId}/copy")
    @RequiresPermission("merchant:material:copy")
    @OperationLog(moduleName = "OpenAPI对接材料", businessType = OperationTypeConstants.EXPORT, operation = "复制商户OpenAPI对接材料",
            recordRequest = false, recordResponse = false)
    public CommonResult<OpenApiKeyCopyResponse> copy(@PathVariable("merchantId") String merchantId,
                                                     @RequestBody OpenApiKeyExportRequest request) {
        merchantInfoApplicationService.requireMaterialScope(merchantId);
        requirePrivateMaterialPermission(request == null ? null : request.getKeyType());
        return success(keyMaterialService.copy(merchantId, request));
    }

    /**
     * 查看商户 OpenAPI 接入材料原文。敏感材料只返回给具备对应权限的后台账号。
     *
     * @param merchantId 商户号
     * @param request    查看请求
     * @return 可查看文本
     */
    @OperationMfa("KEY_VIEW")
    @PostMapping("/{merchantId}/view")
    @RequiresPermission("merchant:material:copy")
    @OperationLog(moduleName = "OpenAPI对接材料", businessType = OperationTypeConstants.QUERY, operation = "查看商户OpenAPI对接材料",
            recordRequest = false, recordResponse = false)
    public CommonResult<OpenApiKeyCopyResponse> view(@PathVariable("merchantId") String merchantId,
                                                     @RequestBody OpenApiKeyExportRequest request) {
        merchantInfoApplicationService.requireMaterialScope(merchantId);
        requirePrivateMaterialPermission(request == null ? null : request.getKeyType());
        return success(keyMaterialService.copy(merchantId, request));
    }

    /**
     * 下载商户 OpenAPI 接入材料文件。
     *
     * @param merchantId 商户号
     * @param keyType    材料类型
     * @param format     下载格式
     * @return 附件文件
     */
    @OperationMfa("KEY_DOWNLOAD")
    @GetMapping("/{merchantId}/download")
    @RequiresPermission("merchant:material:download")
    @OperationLog(moduleName = "OpenAPI对接材料", businessType = OperationTypeConstants.EXPORT, operation = "下载商户OpenAPI对接材料",
            recordRequest = false, recordResponse = false)
    public ResponseEntity<byte[]> download(@PathVariable("merchantId") String merchantId,
                                           @RequestParam("keyType") OpenApiKeyType keyType,
                                           @RequestParam(value = "format", required = false) OpenApiKeyExportFormat format) {
        merchantInfoApplicationService.requireMaterialScope(merchantId);
        requirePrivateMaterialPermission(keyType);
        return toDownloadResponse(keyMaterialService.download(merchantId, keyType, format));
    }

    /**
     * 轮换商户 OpenAPI 密钥。沿用既有商户密钥领域服务，避免轮换规则分叉。
     *
     * @param merchantId 商户号
     * @param request    轮换请求
     * @return 轮换后的非敏感概要
     */
    @OperationMfa("KEY_ROTATE")
    @PostMapping("/{merchantId}/rotate")
    @ApplicationPermissionCheck
    @OperationLog(moduleName = "OpenAPI对接材料", businessType = OperationTypeConstants.UPDATE, operation = "轮换商户OpenAPI密钥",
            recordRequest = false, recordResponse = false)
    public CommonResult<AdminMerchantSecurityMaterialDTO> rotate(@PathVariable("merchantId") String merchantId,
                                                                 @RequestBody OpenApiKeyExportRequest request) {
        OpenApiKeyType keyType = request == null ? null : request.getKeyType();
        if (keyType == OpenApiKeyType.JWT_KEY) {
            return success(merchantInfoApplicationService.rotateJwtKey(merchantId));
        }
        if (keyType == OpenApiKeyType.PLATFORM_PUBLIC_KEY || keyType == OpenApiKeyType.PLATFORM_PAYLOAD_KEY) {
            return success(merchantInfoApplicationService.rotatePlatformPayloadKey(merchantId));
        }
        if (keyType == OpenApiKeyType.MERCHANT_RESPONSE_PRIVATE_KEY || keyType == OpenApiKeyType.MERCHANT_RESPONSE_KEY) {
            return success(merchantInfoApplicationService.rotateMerchantResponseKey(merchantId));
        }
        throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "keyType must be JWT_KEY, PLATFORM_PAYLOAD_KEY or MERCHANT_RESPONSE_KEY");
    }

    /**
     * 启用或停用商户当前 OpenAPI 密钥材料。
     *
     * @param merchantId 商户号
     * @param keyType 密钥类型
     * @param enabled true 启用，false 停用
     * @return 空成功结果
     */
    @OperationMfa("KEY_STATUS")
    @PostMapping("/{merchantId}/status")
    @ApplicationPermissionCheck
    @OperationLog(moduleName = "OpenAPI对接材料", businessType = OperationTypeConstants.UPDATE, operation = "启停商户OpenAPI密钥",
            recordRequest = false, recordResponse = false)
    public CommonResult<Void> updateStatus(@PathVariable("merchantId") String merchantId,
                                           @RequestParam("keyType") OpenApiKeyType keyType,
                                           @RequestParam("enabled") boolean enabled) {
        merchantInfoApplicationService.setOpenApiKeyEnabled(merchantId, keyType, enabled);
        return success();
    }

    /**
     * 查询管理端商户 OpenAPI 密钥操作记录。仅返回脱敏审计字段，不返回请求或响应正文。
     *
     * @param merchantId 商户号
     * @param request    查询条件
     * @return 商户 OpenAPI 密钥操作记录
     */
    @PostMapping("/{merchantId}/logs")
    @RequiresPermission("merchant:material:logs")
    public CommonResult<PageResult<SysOperLogDTO>> logs(@PathVariable("merchantId") String merchantId,
                                                        @RequestBody(required = false) SysOperLogQueryRequest request) {
        merchantInfoApplicationService.requireMaterialScope(merchantId);
        SysOperLogQueryRequest query = request == null ? new SysOperLogQueryRequest() : request;
        query.setMerchantId(merchantId);
        query.setModuleName(OPENAPI_KEY_MODULE_NAME);
        return success(adminOperLogApplicationService.pageOperLogs(query));
    }

    /**
     * 对私钥类 OpenAPI 材料执行额外权限校验，普通查看或导出权限不能替代该授权。
     *
     * @param keyType 待导出的密钥材料类型
     * @throws ServiceException 当前账号缺少私钥材料导出权限时抛出
     */
    private void requirePrivateMaterialPermission(OpenApiKeyType keyType) {
        if (keyType == OpenApiKeyType.PLATFORM_PRIVATE_KEY) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
        if (!keyAuditService.isSensitiveMaterial(keyType)) {
            return;
        }
        InternalAuthAccount account = InternalAuthContextHolder.get();
        List<String> permissions = account == null || account.getPermissions() == null
                ? List.of() : account.getPermissions();
        if (!permissions.contains("*:*:*") && !permissions.contains("merchant:material:private")) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN.getCode(), "缺少私钥材料导出权限");
        }
    }

    /**
     * 构造禁止浏览器和中间代理缓存的敏感材料下载响应。
     *
     * @param file 已完成权限校验并生成的下载文件
     * @return 包含 UTF-8 文件名、内容类型和 no-store 头的二进制响应
     */
    private ResponseEntity<byte[]> toDownloadResponse(OpenApiKeyDownloadFile file) {
        String encodedFileName = URLEncoder.encode(file.getFileName(), StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header(HttpHeaders.EXPIRES, "0")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment;filename*=utf-8''" + encodedFileName)
                .contentType(MediaType.parseMediaType(file.getContentType()))
                .body(file.getContent());
    }
}
