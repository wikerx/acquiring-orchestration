package com.scott.payment.admin.application.merchant;

import com.scott.payment.admin.dto.merchant.MerchantOnboardingDTOs;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.admin.service.impl.MerchantDocumentService;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

/**
 * 管理端商户合规资料应用服务，隔离 Web 层与对象存储领域服务并保持控制器轻量
 */
@Service
public class AdminMerchantDocumentApplicationService {

    /**
     * 商户资料领域服务；负责归属校验、文件安全校验和存储一致性，不允许为空。
     */
    private final MerchantDocumentService merchantDocumentService;
    private final AdminMerchantDataScopeResolver merchantDataScopeResolver;

    /**
     * 创建商户资料应用服务。
     *
     * @param merchantDocumentService 商户资料领域服务，不允许为空
     * @param merchantDataScopeResolver 当前操作员商户范围解析器
     */
    public AdminMerchantDocumentApplicationService(MerchantDocumentService merchantDocumentService,
                                                   AdminMerchantDataScopeResolver merchantDataScopeResolver) {
        this.merchantDocumentService = merchantDocumentService;
        this.merchantDataScopeResolver = merchantDataScopeResolver;
    }

    /**
     * 上传商户合规资料。
     *
     * @param merchantId 平台商户号
     * @param documentType 资料类型编码
     * @param file PDF、JPEG 或 PNG 文件
     * @return 已保存的资料元数据
     */
    public MerchantOnboardingDTOs.Document upload(String merchantId, String documentType, MultipartFile file) {
        return merchantDocumentService.upload(requireAuthorizedMerchantId(merchantId), documentType, file);
    }

    /**
     * 下载商户合规资料并返回受控文件内容。
     *
     * @param merchantId 平台商户号
     * @param documentId 资料主键
     * @return 文件名、内容类型和二进制正文
     */
    public MerchantDocumentService.DocumentDownload download(String merchantId, Long documentId) {
        return merchantDocumentService.download(requireAuthorizedMerchantId(merchantId), documentId);
    }

    /**
     * 删除商户合规资料，数据库提交后清理对象正文。
     *
     * @param merchantId 平台商户号
     * @param documentId 资料主键
     */
    public void delete(String merchantId, Long documentId) {
        merchantDocumentService.delete(requireAuthorizedMerchantId(merchantId), documentId);
    }

    /** 在查询资料或访问对象存储前，校验当前会话对路径商户的权限。 */
    private String requireAuthorizedMerchantId(String merchantId) {
        if (!StringUtils.hasText(merchantId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "商户号不能为空");
        }
        String normalizedMerchantId = merchantId.trim();
        AdminMerchantDataScope scope = merchantDataScopeResolver.resolve(InternalAuthContextHolder.get());
        if (!scope.allMerchants() && !scope.merchantIds().contains(normalizedMerchantId)) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
        return normalizedMerchantId;
    }
}
