package com.scott.payment.data.service.export;

import com.alibaba.fastjson2.JSONException;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.data.api.internal.dto.ExportTaskInternalDTOs.DownloadRequest;
import com.scott.payment.data.api.internal.dto.ExportTaskInternalDTOs.PaymentLinkQuery;
import com.scott.payment.data.entity.export.DataExportTaskDO;
import org.springframework.util.StringUtils;

import java.util.Set;

import static com.scott.payment.data.service.export.DataExportTaskService.ADMIN_PAYMENT_LINK;
import static com.scott.payment.data.service.export.DataExportTaskService.APP_ADMIN;
import static com.scott.payment.data.service.export.DataExportTaskService.APP_MERCHANT;
import static com.scott.payment.data.service.export.DataExportTaskService.MERCHANT_PAYMENT_LINK;

/**
 * 支付链接历史文件下载策略，以同一任务的冻结查询和商户范围复核当前授权。
 */
final class PaymentLinkExportDownloadPolicy {

    /**
     * 纯授权规则由导出任务服务在读取私有对象前调用。
     */
    private PaymentLinkExportDownloadPolicy() {
    }

    /**
     * 原业务导出权限覆盖支付链接文件的固定列；历史文件还必须处于当前商户范围内。
     *
     * @param task 已校验归属的导出任务
     * @param request 由签名来源服务根据当前会话生成的下载命令
     */
    static void requireAccess(DataExportTaskDO task, DownloadRequest request) {
        boolean adminLink = ADMIN_PAYMENT_LINK.equals(task.getTaskType());
        if (!adminLink && !MERCHANT_PAYMENT_LINK.equals(task.getTaskType())) {
            return;
        }
        if (!request.isPaymentLinkExportAllowed()) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
        try {
            boolean allowed = adminLink ? coversAdminTask(task, request) : coversMerchantTask(task, request);
            if (!allowed) {
                throw new ServiceException(ApiResultEnum.FORBIDDEN);
            }
        } catch (JSONException invalidSnapshot) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
    }

    /**
     * 以实际作用的单商户筛选或冻结全集比较，允许权限收缩后仍完全覆盖的旧文件。
     */
    private static boolean coversAdminTask(DataExportTaskDO task, DownloadRequest request) {
        if (!APP_ADMIN.equals(task.getCreatorAppCode())) {
            return false;
        }
        AdminExportScopeSnapshot frozen = JsonUtils.parseObject(task.getDataScopeSnapshot(), AdminExportScopeSnapshot.class);
        PaymentLinkQuery query = JsonUtils.parseObject(task.getQuerySnapshot(), PaymentLinkQuery.class);
        if (frozen == null || query == null) {
            return false;
        }
        Set<String> current = request.getPaymentLinkMerchantIds();
        Set<String> recorded = frozen.getMerchantIds();
        if (StringUtils.hasText(query.getMerchantId())) {
            String merchantId = query.getMerchantId().trim();
            return (frozen.isAllMerchants() || recorded.contains(merchantId))
                    && (request.isPaymentLinkAllMerchants() || (current != null && current.contains(merchantId)));
        }
        if (frozen.isAllMerchants()) {
            return request.isPaymentLinkAllMerchants();
        }
        return !recorded.isEmpty() && (request.isPaymentLinkAllMerchants()
                || (current != null && current.containsAll(recorded)));
    }

    /**
     * 商户文件的数据库归属与冻结商户必须同当前认证商户一致。
     */
    private static boolean coversMerchantTask(DataExportTaskDO task, DownloadRequest request) {
        if (!APP_MERCHANT.equals(task.getCreatorAppCode()) || !StringUtils.hasText(request.getMerchantId())) {
            return false;
        }
        MerchantExportScopeSnapshot frozen = JsonUtils.parseObject(task.getDataScopeSnapshot(), MerchantExportScopeSnapshot.class);
        String merchantId = request.getMerchantId().trim();
        return frozen != null && merchantId.equals(task.getMerchantId()) && merchantId.equals(frozen.getMerchantId());
    }
}
