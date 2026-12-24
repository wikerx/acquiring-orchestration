package com.scott.payment.admin.api.risk;

import com.scott.payment.admin.application.disputealert.DisputeAlertApplicationService;
import com.scott.payment.admin.dto.risk.DisputeAlertDtos.*;
import com.scott.payment.component.core.model.CommonResult;
import com.scott.payment.component.core.model.PageRequest;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.web.auth.annotation.RequiresPermission;
import com.scott.payment.component.web.operation.annotation.OperationLog;
import com.scott.payment.component.web.operation.constant.OperationTypeConstants;
import com.scott.payment.component.web.upload.ImageResponses;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

import static com.scott.payment.component.core.model.CommonResult.success;

/** 运营管理端的拒付预警配置接口，依次校验页面及各项操作权限。 */
@RestController
@RequestMapping("/admin/risk/dispute-alert")
@Validated
public class AdminDisputeAlertConfigurationController {

    private static final String MODULE = "收单风控-拒付预警管理";
    private final DisputeAlertApplicationService application;

    public AdminDisputeAlertConfigurationController(DisputeAlertApplicationService application) {
        this.application = application;
    }

    /** 按平台类型和产品筛选预警平台，分页单位为平台。 */
    @GetMapping("/platforms")
    @RequiresPermission("channel:alert-platform:list")
    public CommonResult<PageResult<PlatformView>> platforms(PageRequest page,
                                                             @RequestParam(name = "keyword", required = false) @Size(max = 128) String keyword,
                                                             @RequestParam(name = "type", required = false) PlatformType type,
                                                             @RequestParam(name = "product", required = false) Product product) {
        return success(application.platforms(page, keyword, type, product));
    }

    /** 提供预警平台表单使用的启用卡品牌，无需数据字典后台权限。 */
    @GetMapping("/platforms/card-brand-options")
    @RequiresPermission("channel:alert-platform:list")
    public CommonResult<List<CardBrandOption>> cardBrandOptions(
            @RequestParam(name = "locale", defaultValue = "zh-CN") @Size(max = 16) String locale) {
        return success(application.cardBrandOptions(locale));
    }

    /** 按平台主键返回平台配置及支持的预警产品。 */
    @GetMapping("/platforms/{id}")
    @RequiresPermission("channel:alert-platform:list")
    public CommonResult<PlatformView> platform(@PathVariable("id") @Positive long id) {
        return success(application.platform(id));
    }

    /** 从 JSON 请求新增预警平台及产品，带图标的请求使用独立上传入口。 */
    @PostMapping("/platforms")
    @RequiresPermission("channel:alert-platform:add")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.CREATE, operation = "新增预警平台",
            recordRequest = false, recordResponse = false)
    public CommonResult<PlatformView> createPlatform(@RequestBody @Valid PlatformInput input) {
        return success(application.createPlatform(input, null));
    }

    /** 更新平台及产品配置，保留已有图标。 */
    @PutMapping("/platforms/{id}")
    @RequiresPermission("channel:alert-platform:edit")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "维护预警平台及产品",
            recordRequest = false, recordResponse = false)
    public CommonResult<PlatformView> updatePlatform(@PathVariable("id") @Positive long id, @RequestBody @Valid PlatformInput input) {
        return success(application.updatePlatform(id, input, null, false));
    }

    /** 接收平台资料以及可选 Logo 的新增请求。 */
    @PostMapping(value = "/platforms/with-logo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequiresPermission("channel:alert-platform:add")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.CREATE, operation = "新增预警平台及 Logo",
            recordRequest = false, recordResponse = false)
    public CommonResult<PlatformView> createPlatformWithLogo(@RequestPart("metadata") @Valid PlatformInput input,
                                                            @RequestPart(value = "file", required = false) MultipartFile file) {
        return success(application.createPlatform(input, file));
    }

    /** 与平台资料一并替换或移除 Logo。 */
    @PutMapping(value = "/platforms/{id}/with-logo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequiresPermission("channel:alert-platform:edit")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "修改预警平台及 Logo",
            recordRequest = false, recordResponse = false)
    public CommonResult<PlatformView> updatePlatformWithLogo(@PathVariable("id") @Positive long id,
                                                            @RequestPart("metadata") @Valid PlatformInput input,
                                                            @RequestPart(value = "file", required = false) MultipartFile file,
                                                            @RequestParam(value = "removeLogo", defaultValue = "false") boolean removeLogo) {
        return success(application.updatePlatform(id, input, file, removeLogo));
    }

    /** 返回授权范围内的安全 PNG 响应。 */
    @GetMapping("/platforms/{id}/logo")
    @RequiresPermission("channel:alert-platform:list")
    public ResponseEntity<byte[]> platformLogo(@PathVariable("id") @Positive long id) {
        return ImageResponses.png(application.platformLogo(id));
    }

    /** 按平台、产品及关键词分页查询接入账号，不返回凭据原文。 */
    @GetMapping("/accounts")
    @RequiresPermission("channel:alert-platform:list")
    public CommonResult<PageResult<AccountView>> accounts(PageRequest page,
                                                           @RequestParam(name = "platformId", required = false) @Positive Long platformId,
                                                           @RequestParam(name = "product", required = false) Product product,
                                                           @RequestParam(name = "keyword", required = false) @Size(max = 128) String keyword) {
        return success(application.accounts(page, platformId, product, keyword));
    }

    /** 返回接入账号的产品配置和凭据登记摘要。 */
    @GetMapping("/accounts/{id}")
    @RequiresPermission("channel:alert-platform:list")
    public CommonResult<AccountView> account(@PathVariable("id") @Positive long id) {
        return success(application.account(id));
    }

    /** 为通用预警平台登记接入账号，运行环境由服务端确定。 */
    @PostMapping("/accounts")
    @RequiresPermission("channel:alert-platform:account")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.CREATE, operation = "新增预警接入账号",
            recordRequest = false, recordResponse = false)
    public CommonResult<AccountView> createAccount(@RequestBody @Valid AccountCreate input) {
        return success(application.createAccount(input));
    }

    /** 修改指定账号的基础属性，产品和凭据分别通过独立入口维护。 */
    @PutMapping("/accounts/{id}")
    @RequiresPermission("channel:alert-platform:account")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "维护预警接入账号",
            recordRequest = false, recordResponse = false)
    public CommonResult<AccountView> updateAccount(@PathVariable("id") @Positive long id, @RequestBody @Valid AccountUpdate input) {
        return success(application.updateAccount(id, input));
    }

    /** 按路径中的产品代码调整当前账号的启用状态及投递配置。 */
    @PutMapping("/accounts/{id}/products/{product}")
    @RequiresPermission("channel:alert-platform:account")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "维护预警账号产品及启停",
            recordRequest = false, recordResponse = false)
    public CommonResult<AccountView> updateAccountProduct(@PathVariable("id") @Positive long id, @PathVariable("product") Product product,
                                                           @Valid @RequestBody AccountProductUpdate input) {
        return success(application.updateAccountProduct(id, product, input));
    }

    /** 按提供方专用模板开户，操作审计排除可能包含凭据的请求和响应正文。 */
    @PostMapping("/accounts/provider")
    @RequiresPermission("channel:alert-platform:account")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.CREATE, operation = "新增平台接入配置",
            recordRequest = false, recordResponse = false)
    public CommonResult<AccountView> createProviderAccount(@RequestBody @Valid ProviderAccountWrite input) {
        return success(application.createProviderAccount(input));
    }

    /** 提交提供方配置变更，审计中仅记录操作信息，不记录配置正文。 */
    @PutMapping("/accounts/{id}/provider")
    @RequiresPermission("channel:alert-platform:account")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "维护平台接入配置",
            recordRequest = false, recordResponse = false)
    public CommonResult<AccountView> updateProviderAccount(@PathVariable("id") @Positive long id,
                                                          @RequestBody @Valid ProviderAccountWrite input) {
        return success(application.updateProviderAccount(id, input));
    }

    /** 提交凭据轮换，成功时仅返回登记摘要。 */
    @PutMapping("/accounts/{id}/credentials")
    @RequiresPermission("channel:alert-platform:credential")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "登记预警账号共用凭据",
            recordRequest = false, recordResponse = false)
    public CommonResult<CredentialSummary> replaceCredentials(@PathVariable("id") @Positive long id,
                                                               @RequestBody @Valid CredentialUpdate input) {
        return success(application.replaceCredentials(id, input).credentials());
    }

    /** 按渠道及关键词查找可用于预警配置的收单 MID。 */
    @GetMapping("/mids")
    @RequiresPermission("channel:dispute-alert:list")
    public CommonResult<List<MidOption>> mids(@RequestParam(name = "channelCode", required = false) @Size(max = 64) String channelCode,
                                              @RequestParam(name = "keyword", required = false) @Size(max = 128) String keyword) {
        return success(application.mids(channelCode, keyword));
    }

    /** 返回可供预警绑定筛选的收单渠道代码。 */
    @GetMapping("/mids/channels")
    @RequiresPermission("channel:dispute-alert:list")
    public CommonResult<List<String>> midChannels() {
        return success(application.midChannels());
    }

    /** 按 MID 和预警产品返回候选接入来源，最终绑定时仍需复核。 */
    @GetMapping("/source-options")
    @RequiresPermission("channel:dispute-alert:list")
    public CommonResult<List<SourceOption>> sources(@RequestParam("midConfigId") @Positive long midConfigId,
                                                    @RequestParam("product") Product product,
                                                    @RequestParam(name = "keyword", required = false) @Size(max = 128) String keyword) {
        return success(application.sources(midConfigId, product, keyword));
    }

    /** 按 MID、产品和状态分页查询上游开通记录。 */
    @GetMapping("/mid-bindings")
    @RequiresPermission("channel:dispute-alert:list")
    public CommonResult<PageResult<BindingSummary>> bindings(PageRequest page,
                                                              @RequestParam(name = "midConfigId", required = false) @Positive Long midConfigId,
                                                              @RequestParam(name = "product", required = false) Product product,
                                                              @RequestParam(name = "status", required = false) Status status,
                                                              @RequestParam(name = "keyword", required = false) @Size(max = 128) String keyword) {
        return success(application.bindings(page, midConfigId, product, status, keyword));
    }

    /** 返回单项绑定及其收单标识、账单描述符和重叠 MID。 */
    @GetMapping("/mid-bindings/{id}")
    @RequiresPermission("channel:dispute-alert:list")
    public CommonResult<BindingDetail> binding(@PathVariable("id") @Positive long id) {
        return success(application.binding(id));
    }

    /** 登记指定 MID 的上游开通信息，首次登记不直接启用。 */
    @PostMapping("/mid-bindings")
    @RequiresPermission("channel:dispute-alert:add")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.CREATE, operation = "登记渠道 MID 预警开通及绑定",
            recordRequest = false, recordResponse = false)
    public CommonResult<BindingDetail> createBinding(@RequestBody @Valid BindingInput input) {
        return success(application.createBinding(input));
    }

    /** 修改开通证据及识别映射，绑定对象由原登记记录确定。 */
    @PutMapping("/mid-bindings/{id}")
    @RequiresPermission("channel:dispute-alert:edit")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "维护渠道 MID 预警绑定",
            recordRequest = false, recordResponse = false)
    public CommonResult<BindingDetail> updateBinding(@PathVariable("id") @Positive long id, @RequestBody @Valid BindingInput input) {
        return success(application.updateBinding(id, input));
    }

    /** 单独处理绑定启停，避免普通编辑隐式改变投用状态。 */
    @PutMapping("/mid-bindings/{id}/status")
    @RequiresPermission("channel:dispute-alert:status")
    @OperationLog(moduleName = MODULE, businessType = OperationTypeConstants.UPDATE, operation = "启停渠道 MID 预警配置",
            recordRequest = false, recordResponse = false)
    public CommonResult<BindingDetail> setBindingStatus(@PathVariable("id") @Positive long id,
                                                         @RequestBody @Valid BindingStatusUpdate input) {
        return success(application.setBindingStatus(id, input));
    }
}
