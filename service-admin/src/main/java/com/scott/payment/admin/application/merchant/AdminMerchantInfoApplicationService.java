package com.scott.payment.admin.application.merchant;

import com.scott.payment.admin.dto.merchant.AdminMerchantFormOptionsDTO;
import com.scott.payment.admin.dto.merchant.AdminMerchantInfoDTO;
import com.scott.payment.admin.dto.merchant.AdminMerchantKeyBundleDTO;
import com.scott.payment.admin.dto.merchant.AdminMerchantQueryRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantResponseKeyRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantSaveRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantSecurityMaterialDTO;
import com.scott.payment.admin.dto.merchant.MerchantOnboardingDTOs;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.admin.service.AdminMerchantInfoService;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.security.openapi.OpenApiKeyType;
import org.springframework.stereotype.Service;

/**
 * 商户接入资料应用服务
 *
 * <p>负责承接管理后台商户管理入口，把商户资料维护与 OpenAPI 密钥材料编排统一收敛到应用层，
 * 避免控制器直接触达领域服务细节。</p>
 */
@Service
public class AdminMerchantInfoApplicationService {

    /**
     * 商户接入资料领域服务。
     */
    private final AdminMerchantInfoService adminMerchantInfoService;
    private final AdminMerchantDataScopeResolver scopes;

    /**
     * 创建商户接入资料应用服务。
     *
     * @param scopes 当前操作人的商户范围解析器
     * @param adminMerchantInfoService 商户接入资料领域服务
     */
    public AdminMerchantInfoApplicationService(AdminMerchantInfoService adminMerchantInfoService,
                                               AdminMerchantDataScopeResolver scopes) {
        this.scopes = scopes;
        this.adminMerchantInfoService = adminMerchantInfoService;
    }

    /**
     * 查询商户新增和编辑表单选项。
     *
     * @return 表单选项
     */
    public AdminMerchantFormOptionsDTO getFormOptions() {
        return adminMerchantInfoService.getFormOptions();
    }

    /**
     * 分页查询商户。
     *
     * @param request 查询条件
     * @return 分页结果
     */
    public PageResult<AdminMerchantInfoDTO> pageMerchants(AdminMerchantQueryRequest request) {
        return adminMerchantInfoService.pageMerchants(request);
    }

    /**
     * 查询单个商户详情。
     *
     * @param id 商户主键
     * @return 商户详情
     */
    public AdminMerchantInfoDTO getMerchant(Long id) {
        return adminMerchantInfoService.getMerchant(id);
    }

    /**
     * 新增商户。
     *
     * @param request 商户保存请求
     * @return 商户详情
     */
    public AdminMerchantInfoDTO createMerchant(AdminMerchantSaveRequest request) {
        return adminMerchantInfoService.createMerchant(request);
    }

    /**
     * 更新商户。
     *
     * @param id      商户主键
     * @param request 商户保存请求
     * @return 商户详情
     */
    public AdminMerchantInfoDTO updateMerchant(Long id, AdminMerchantSaveRequest request) {
        return adminMerchantInfoService.updateMerchant(id, request);
    }

    /**
     * 提交商户开户资料进入人工审核。
     *
     * @param id 商户主键，不允许为空
     * @return 更新后的商户详情
     */
    public AdminMerchantInfoDTO submitReview(Long id) {
        return adminMerchantInfoService.submitReview(id);
    }

    /**
     * 执行商户开户资料审核。
     *
     * @param id 商户主键，不允许为空
     * @param request 审核决定与意见，不允许为空
     * @return 更新后的商户详情
     */
    public AdminMerchantInfoDTO review(Long id, MerchantOnboardingDTOs.ReviewRequest request) {
        return adminMerchantInfoService.review(id, request);
    }

    /**
     * 激活审核通过且业务配置已就绪的商户。
     *
     * @param id 商户主键，不允许为空
     * @return 更新后的商户详情
     */
    public AdminMerchantInfoDTO activate(Long id) {
        return adminMerchantInfoService.activate(id);
    }

    /**
     * 更新商户状态。
     *
     * @param id             商户主键
     * @param merchantStatus 商户状态
     * @return 商户详情
     */
    public AdminMerchantInfoDTO updateStatus(Long id, Integer merchantStatus) {
        return adminMerchantInfoService.updateStatus(id, merchantStatus);
    }

    /**
     * 删除商户资料及其 OpenAPI 密钥记录。
     *
     * @param id 商户主键
     */
    public void deleteMerchant(Long id) {
        adminMerchantInfoService.deleteMerchant(id);
    }

    /**
     * 初始化商户安全材料。
     *
     * @param merchantId 商户号
     * @return 安全材料
     */
    public AdminMerchantSecurityMaterialDTO provisionSecurityMaterial(String merchantId) {
        requireWrite(merchantId, OpenApiKeyType.JWT_KEY, OpenApiKeyType.PLATFORM_PAYLOAD_KEY,
                OpenApiKeyType.MERCHANT_RESPONSE_KEY);
        return adminMerchantInfoService.provisionSecurityMaterial(merchantId);
    }

    /**
     * 查询商户密钥材料。
     *
     * @param merchantId 商户号
     * @return 密钥材料集合
     */
    public AdminMerchantKeyBundleDTO getMerchantKeys(String merchantId) {
        requireMaterialScope(merchantId);
        return adminMerchantInfoService.getMerchantKeys(merchantId);
    }

    /**
     * 轮换商户 JWT 密钥。
     *
     * @param merchantId 商户号
     * @return 最新安全材料
     */
    public AdminMerchantSecurityMaterialDTO rotateJwtKey(String merchantId) {
        requireWrite(merchantId, OpenApiKeyType.JWT_KEY);
        return adminMerchantInfoService.rotateJwtKey(merchantId);
    }

    /**
     * 轮换平台请求体 RSA 密钥。
     *
     * @param merchantId 商户号
     * @return 最新安全材料
     */
    public AdminMerchantSecurityMaterialDTO rotatePlatformPayloadKey(String merchantId) {
        requireWrite(merchantId, OpenApiKeyType.PLATFORM_PAYLOAD_KEY);
        return adminMerchantInfoService.rotatePlatformPayloadKey(merchantId);
    }

    /**
     * 轮换商户响应 RSA 密钥。
     *
     * @param merchantId 商户号
     * @return 最新安全材料
     */
    public AdminMerchantSecurityMaterialDTO rotateMerchantResponseKey(String merchantId) {
        requireWrite(merchantId, OpenApiKeyType.MERCHANT_RESPONSE_KEY);
        return adminMerchantInfoService.rotateMerchantResponseKey(merchantId);
    }

    /**
     * 编排管理端商户密钥启停用例。
     *
     * @param merchantId 商户号
     * @param keyType 密钥类型
     * @param enabled true 启用，false 停用
     */
    public void setOpenApiKeyEnabled(String merchantId, OpenApiKeyType keyType, boolean enabled) {
        requireWrite(merchantId, keyType);
        adminMerchantInfoService.setOpenApiKeyEnabled(merchantId, keyType, enabled);
    }

    /**
     * 更新商户响应公钥。
     *
     * @param merchantId 商户号
     * @param request    响应公钥更新请求
     * @return 商户详情
     */
    public AdminMerchantInfoDTO updateMerchantResponseKey(String merchantId, AdminMerchantResponseKeyRequest request) {
        requireWrite(merchantId, OpenApiKeyType.MERCHANT_RESPONSE_KEY);
        return adminMerchantInfoService.updateMerchantResponseKey(merchantId, request);
    }

    /** 概览、明文、历史日志和写操作都必须按精确商户号授权。 */
    public void requireMaterialScope(String merchantId) {
        AdminMerchantDataScope scope = scopes.resolve(InternalAuthContextHolder.get());
        if (merchantId == null || merchantId.isBlank() || !merchantId.equals(merchantId.trim())
                || (!scope.allMerchants() && !scope.merchantIds().contains(merchantId))) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
    }

    /** 兼容入口和专项入口使用同一授权矩阵，初始化必须同时具备三种密钥的写权限。 */
    private void requireWrite(String merchantId, OpenApiKeyType... types) {
        requireMaterialScope(merchantId);
        InternalAuthAccount actor = InternalAuthContextHolder.get();
        for (OpenApiKeyType type : types) {
            if (type == null) {
                throw new ServiceException(ApiResultEnum.PARAM_INVALID);
            }
            String permission = switch (type) {
                case JWT_KEY -> "merchant:key:rotate";
                case PLATFORM_PUBLIC_KEY, PLATFORM_PAYLOAD_KEY -> "merchant:platform-payload-key:rotate";
                case MERCHANT_RESPONSE_PRIVATE_KEY, MERCHANT_RESPONSE_PUBLIC_KEY, MERCHANT_RESPONSE_KEY ->
                        "merchant:response-key:update";
                default -> throw new ServiceException(ApiResultEnum.FORBIDDEN);
            };
            if (actor == null || actor.getPermissions() == null
                    || !(actor.getPermissions().contains("*:*:*") || actor.getPermissions().contains(permission))) {
                throw new ServiceException(ApiResultEnum.FORBIDDEN);
            }
        }
    }
}
