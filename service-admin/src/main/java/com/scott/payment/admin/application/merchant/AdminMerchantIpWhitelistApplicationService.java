package com.scott.payment.admin.application.merchant;

import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistApprovalRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistCreateRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistItem;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistQuery;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistResponse;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistUpdateRequest;
import com.scott.payment.admin.dto.export.MerchantIpWhitelistExportRow;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.admin.service.AdminMerchantIpWhitelistService;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.excel.model.ExcelExportRequest;
import com.scott.payment.component.excel.service.ExcelExportService;
import com.scott.payment.component.excel.support.ExcelI18nMessageResolver;
import com.scott.payment.component.excel.support.ExcelLocaleResolver;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * 管理端商户 IP 白名单应用服务，用于运营后台，编排可信登录上下文、权限、领域服务调用和响应模型组装。
 */
@Service
public class AdminMerchantIpWhitelistApplicationService {

    private static final DateTimeFormatter EXPORT_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final AdminMerchantIpWhitelistService whitelistService;
    private final AdminMerchantDataScopeResolver merchantDataScopeResolver;
    private final ExcelExportService excelExportService;
    private final ExcelI18nMessageResolver excelI18nMessageResolver;
    private final ExcelLocaleResolver excelLocaleResolver;

    /**
     * 创建商户 IP 白名单应用服务。
     *
     * @param whitelistService          白名单领域服务
     * @param merchantDataScopeResolver  当前操作员商户范围解析器
     * @param excelExportService        Excel 导出服务
     * @param excelI18nMessageResolver  Excel 文案解析器
     * @param excelLocaleResolver       Excel 语言解析器
     */
    public AdminMerchantIpWhitelistApplicationService(AdminMerchantIpWhitelistService whitelistService,
                                                      AdminMerchantDataScopeResolver merchantDataScopeResolver,
                                                      ExcelExportService excelExportService,
                                                      ExcelI18nMessageResolver excelI18nMessageResolver,
                                                      ExcelLocaleResolver excelLocaleResolver) {
        this.whitelistService = whitelistService;
        this.merchantDataScopeResolver = merchantDataScopeResolver;
        this.excelExportService = excelExportService;
        this.excelI18nMessageResolver = excelI18nMessageResolver;
        this.excelLocaleResolver = excelLocaleResolver;
    }

    /**
     * 分页查询商户 IP 白名单记录。
     *
     * @param query 查询条件
     * @return 分页结果
     */
    public PageResult<MerchantIpWhitelistResponse> pageWhitelists(MerchantIpWhitelistQuery query) {
        return whitelistService.pageWhitelists(query, currentMerchantScope());
    }

    /**
     * 按异步导出任务中已冻结的商户权限读取一页，与页面查询共用聚合逻辑。
     * @param query 任务冻结的筛选和分页条件
     * @param scope 由受信内部取数请求还原的任务商户范围
     * @return 商户维度的白名单分页结果
     */
    public PageResult<MerchantIpWhitelistResponse> pageWhitelistsForExport(MerchantIpWhitelistQuery query,
                                                                          AdminMerchantDataScope scope) {
        return whitelistService.pageWhitelists(query, scope);
    }

    /**
     * 按当前查询条件导出商户 IP 白名单。
     *
     * @param query 查询条件
     * @param operator 导出操作人
     * @param response HTTP 响应
     */
    public void exportWhitelists(MerchantIpWhitelistQuery query, String operator, HttpServletResponse response) {
        Locale locale = excelLocaleResolver.resolveCurrentLocale();
        List<MerchantIpWhitelistExportRow> rows = whitelistService.listWhitelists(query, currentMerchantScope()).stream()
                .map(row -> toExportRow(row, locale))
                .toList();
        LocalDateTime now = LocalDateTime.now();
        String titleKey = "excel.merchantIpWhitelist.title";
        String title = excelI18nMessageResolver.resolve(titleKey, locale);
        excelExportService.export(
                ExcelExportRequest.<MerchantIpWhitelistExportRow>builder()
                        .fileName(title + "_" + EXPORT_TIME_FORMATTER.format(now))
                        .sheetName(title)
                        .titleKey(titleKey)
                        .operator(operator)
                        .exportTime(now)
                        .locale(locale)
                        .querySummary(buildQuerySummary(query, locale))
                        .rowClass(MerchantIpWhitelistExportRow.class)
                        .dataList(rows)
                        .build(),
                response
        );
    }

    /**
     * 查询单条白名单记录详情。
     *
     * @param id 白名单记录 ID
     * @return 白名单详情
     */
    public MerchantIpWhitelistResponse getWhitelist(Long id) {
        return whitelistService.getWhitelist(id, currentMerchantScope());
    }

    /**
     * 批量新增商户 IP 白名单。
     *
     * @param request 新增请求
     * @return 新增后的记录集合
     */
    public List<MerchantIpWhitelistResponse> createWhitelists(MerchantIpWhitelistCreateRequest request) {
        return whitelistService.createWhitelists(request, currentMerchantScope());
    }

    /**
     * 更新单条 IP 白名单。
     *
     * @param id      白名单记录 ID
     * @param request 更新请求
     * @return 更新后的记录
     */
    public MerchantIpWhitelistResponse updateWhitelist(Long id, MerchantIpWhitelistUpdateRequest request) {
        return whitelistService.updateWhitelist(id, request, currentMerchantScope());
    }

    /**
     * 更新 IP 白名单记录状态。
     *
     * @param id     白名单记录 ID
     * @param status 状态，1 启用，0 停用
     * @return 更新后的记录
     */
    public MerchantIpWhitelistResponse updateWhitelistStatus(Long id, Integer status) {
        return whitelistService.updateWhitelistStatus(id, status, currentMerchantScope());
    }

    /**
     * 审批商户提交的 IP 白名单记录。
     *
     * @param id      白名单记录 ID
     * @param request 审批请求
     * @return 审批后的记录
     */
    public MerchantIpWhitelistResponse approveWhitelist(Long id, MerchantIpWhitelistApprovalRequest request) {
        return whitelistService.approveWhitelist(id, request, currentMerchantScope());
    }

    /**
     * 删除单条 IP 白名单记录。
     *
     * @param id 白名单记录 ID
     */
    public void deleteWhitelist(Long id) {
        whitelistService.deleteWhitelist(id, currentMerchantScope());
    }

    private AdminMerchantDataScope currentMerchantScope() {
        return merchantDataScopeResolver.resolve(InternalAuthContextHolder.get());
    }

    /**
     * 转换为导出行数据。
     */
    private MerchantIpWhitelistExportRow toExportRow(MerchantIpWhitelistResponse source, Locale locale) {
        MerchantIpWhitelistExportRow row = new MerchantIpWhitelistExportRow();
        row.setMerchantId(source.getMerchantId());
        row.setMerchantName(blankToPlaceholder(source.getMerchantName()));
        row.setMerchantShortName(blankToPlaceholder(source.getMerchantShortName()));
        row.setIpWhitelists(formatIpWhitelists(source.getIpWhitelists(), locale));
        row.setUpdateBy(blankToPlaceholder(source.getUpdateBy()));
        row.setUpdateTime(source.getGmtModified());
        return row;
    }

    /**
     * 格式化 IPWhitelists。
     */
    private String formatIpWhitelists(List<MerchantIpWhitelistItem> items, Locale locale) {
        if (items == null || items.isEmpty()) {
            return excelI18nMessageResolver.resolve("excel.common.noData", locale);
        }
        return items.stream()
                .map(item -> item.getIpType() + " " + item.getIpValue() + " (" + resolveStatusText(item.getStatus(), locale) + ")")
                .collect(Collectors.joining("; "));
    }

    /**
     * 构建查询摘要。
     */
    private String buildQuerySummary(MerchantIpWhitelistQuery query, Locale locale) {
        MerchantIpWhitelistQuery condition = query == null ? new MerchantIpWhitelistQuery() : query;
        StringBuilder builder = new StringBuilder();
        addCondition(builder, "excel.merchantIpWhitelist.merchantId", condition.getMerchantId(), locale);
        addCondition(builder, "excel.merchantIpWhitelist.ipType", condition.getIpType(), locale);
        addCondition(builder, "excel.merchantIpWhitelist.ipValue", condition.getIpValue(), locale);
        addCondition(builder, "excel.merchantIpWhitelist.status", resolveNullableStatusText(condition.getStatus(), locale), locale);
        return builder.isEmpty() ? excelI18nMessageResolver.resolve("excel.common.noCondition", locale) : builder.toString();
    }

    /**
     * 将非空查询条件追加到导出审计摘要。
     */
    private void addCondition(StringBuilder builder, String labelKey, String value, Locale locale) {
        if (!StringUtils.hasText(value)) {
            return;
        }
        if (!builder.isEmpty()) {
            builder.append(locale.getLanguage().equals(Locale.CHINESE.getLanguage()) ? "，" : ", ");
        }
        builder.append(excelI18nMessageResolver.resolve(labelKey, locale)).append("=").append(value.trim());
    }

    /**
     * 将可空白名单状态解析为展示文本。
     */
    private String resolveNullableStatusText(Integer status, Locale locale) {
        return status == null ? null : resolveStatusText(status, locale);
    }

    /**
     * 将白名单状态解析为展示文本。
     */
    private String resolveStatusText(Integer status, Locale locale) {
        return excelI18nMessageResolver.resolve(status != null && status == 1 ? "excel.common.enabled" : "excel.common.disabled", locale);
    }

    /**
     * 将空白展示值转换为统一占位文本。
     */
    private String blankToPlaceholder(String value) {
        return StringUtils.hasText(value) ? value : "-";
    }
}
