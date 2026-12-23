package com.scott.payment.capability.governance;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scott.payment.capability.governance.MerchantPaymentModels.AccessSummary;
import com.scott.payment.capability.governance.MerchantPaymentModels.ApplicationRow;
import com.scott.payment.capability.governance.MerchantPaymentModels.Apply;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineApprove;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineDetail;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineReceipt;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineSubmit;
import com.scott.payment.capability.governance.MerchantPaymentModels.BatchReceipt;
import com.scott.payment.capability.governance.MerchantPaymentModels.Change;
import com.scott.payment.capability.governance.MerchantPaymentModels.Decision;
import com.scott.payment.capability.governance.MerchantPaymentModels.FeeAuthorizationProjection;
import com.scott.payment.capability.governance.MerchantPaymentModels.HistoryRow;
import com.scott.payment.capability.governance.MerchantPaymentModels.ItemReceipt;
import com.scott.payment.capability.governance.MerchantPaymentModels.MerchantOption;
import com.scott.payment.capability.governance.MerchantPaymentModels.MethodRow;
import com.scott.payment.capability.governance.MerchantPaymentModels.Search;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Actor;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.id.GlobalIdGenerator;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.db.constant.DataSourceName;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static com.scott.payment.capability.governance.MerchantPaymentRules.requireApplicationRole;

/**
 * 管理端和商户端共用的支付方式申请、审核与授权入口。
 * 查询按宿主提供的商户范围组装视图。写操作在主库事务中核对操作人、版本及请求指纹，
 * 将状态变更与复核记录一起提交。交易执行时由准入组件重新核对实际授权。
 */
public class MerchantPaymentGovernanceService {

    private final MerchantPaymentRepository repository;
    private final MerchantPaymentQueries queries;
    private final MerchantPaymentApplications applicationCommands;
    private final MerchantPaymentGrants grants;
    private final MerchantPaymentBaselines baselines;

    public MerchantPaymentGovernanceService(MerchantPaymentRepository repository,
            GlobalIdGenerator ids, ObjectMapper json, ApplicationEventPublisher events,
            MerchantPaymentMethodReadiness readiness) {
        this.repository = repository;
        // 只装配一次内部用例。数据源和事务代理始终作用在本类原有的公开入口。
        var commands = new MerchantPaymentCommandLog(repository, json, events);
        this.queries = new MerchantPaymentQueries(repository, readiness);
        this.applicationCommands = new MerchantPaymentApplications(repository, ids, commands);
        this.grants = new MerchantPaymentGrants(repository, commands);
        this.baselines = new MerchantPaymentBaselines(repository, ids, commands);
    }

    /**
     * 核验商户账号与用户归属后建立单商户治理范围。
     */
    public Scope merchantScope(String merchant, Long account, Long user) {
        if (account == null || user == null || merchant == null || merchant.isBlank()
                || !repository.verifiedMerchantAccount(merchant, account, user)) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
        return new Scope(MerchantPaymentScope.limited(Set.of(merchant)), new Actor("MERCHANT", account, user, null));
    }

    /**
     * 按已确认的治理范围和关键词列出可选商户。
     */
    public List<MerchantOption> merchantOptions(Scope scope, String keyword) {
        requireApplicationRole(scope, "ADMIN");
        return repository.merchantOptions(scope.merchants(), keyword);
    }

    /**
     * 分页组合支付方式目录、商户授权和支付配置就绪结果。
     */
    public PageResult<MethodRow> methods(Scope scope, String merchant, Search query) {
        return queries.methods(scope, merchant, query);
    }

    /**
     * 读取指定商户和方式的完整授权及当前就绪状态。
     */
    public MethodRow method(Scope scope, String merchant, String itemKey) {
        return queries.method(scope, merchant, itemKey);
    }

    /**
     * 为费率页读取支付方式的授权范围及评估状态。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FeeAuthorizationProjection feeAuthorizations(Scope scope, String merchant) {
        return queries.feeAuthorizations(scope, merchant);
    }

    /**
     * 汇总商户接入概览所需的开通状态及就绪信息。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AccessSummary accessSummary(Scope scope, String merchant) {
        return queries.accessSummary(scope, merchant);
    }

    /**
     * 依据操作者范围和筛选条件分页组装申请批次与申请明细。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResult<ApplicationRow> applications(Scope scope, Search search) {
        return queries.applications(scope, search);
    }

    /**
     * 用申请编号定位所属商户并回读该申请的审核历史。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApplicationRow application(Scope scope, String application) {
        return queries.application(scope, application);
    }

    /**
     * 校验方式申请并登记独立明细，按客户端请求编号保护重复提交。
     */
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BatchReceipt apply(Scope scope, String merchant, Apply input) {
        return applicationCommands.apply(scope, merchant, input);
    }

    /**
     * 按申请项当前审核状态处理审批并持久化可重放回执。
     */
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public ItemReceipt decide(Scope scope, long id, Decision input) {
        return applicationCommands.decide(scope, id, input);
    }

    /**
     * 以当前审核轮次为条件补充申请材料或撤回申请。
     */
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public ItemReceipt changeApplication(Scope scope, long id, Change input, boolean resubmit) {
        return applicationCommands.changeApplication(scope, id, input, resubmit);
    }

    /**
     * 按当前授权版本处理暂停、恢复、终止或有效期变更。
     */
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public ItemReceipt changeGrant(Scope scope, String merchant, String rawKey, String action, Change input) {
        return grants.changeGrant(scope, merchant, rawKey, action, input);
    }

    /**
     * 冻结历史授权候选事实，供另一操作员复核。
     */
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BaselineReceipt submitBaseline(Scope scope, String merchant, BaselineSubmit request) {
        return baselines.submitBaseline(scope, merchant, request);
    }

    /**
     * 回读基线批次及提交时冻结的候选证据。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public BaselineDetail baseline(Scope scope, String merchant, String batch) {
        return baselines.baseline(scope, merchant, batch);
    }

    /**
     * 复核冻结的历史基线并登记确认后的授权依据。
     */
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BaselineReceipt approveBaseline(Scope scope, String merchant, String batch, BaselineApprove request) {
        return baselines.approveBaseline(scope, merchant, batch, request);
    }

    /**
     * 分页查询指定商户支付方式的授权和复核审计记录。
     */
    public PageResult<HistoryRow> history(Scope scope, String merchant, String itemKey, Search query) {
        return queries.history(scope, merchant, itemKey, query);
    }

    /**
     * 结合授权状态与有效窗口计算当前可见状态。
     */
    public static String effectiveStatus(String status, LocalDateTime effective, LocalDateTime expires,
            LocalDateTime now) {
        return MerchantPaymentRules.effectiveStatus(status, effective, expires, now);
    }

    /**
     * 按治理动作及原状态判断授权允许进入的状态。
     */
    public static String nextGrantStatus(String status, String action) {
        return MerchantPaymentRules.nextGrantStatus(status, action);
    }

    /**
     * 将渠道品牌或支付方式申请转换为受支持的标准目录键。
     */
    public static String normalizeKey(String value) {
        return MerchantPaymentDirectory.normalizeKey(value);
    }

    /** 仅由宿主根据可信登录信息构造，服务端以该范围校验每次操作的实际商户。 */
    public record Scope(MerchantPaymentScope merchants, Actor actor) {
    }
}
