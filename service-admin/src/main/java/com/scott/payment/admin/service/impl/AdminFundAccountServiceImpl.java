package com.scott.payment.admin.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.CurrencyBalanceResponse;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundAccountQuery;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundAccountResponse;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundDetailQuery;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundDeductionCreateRequest;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundDeductionQuery;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundDeductionResponse;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundLedgerResponse;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundRechargeCreateRequest;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundRechargeQuery;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundRechargeResponse;
import com.scott.payment.admin.entity.fund.FundAccountEntities.MerchantFundAccountDO;
import com.scott.payment.admin.entity.fund.FundAccountEntities.MerchantFundDeductionDO;
import com.scott.payment.admin.entity.fund.FundAccountEntities.MerchantFundLedgerDO;
import com.scott.payment.admin.entity.fund.FundAccountEntities.MerchantFundRechargeDO;
import com.scott.payment.admin.entity.fund.FundAccountEntities.PendingBalanceAggregate;
import com.scott.payment.admin.entity.fund.FundAccountEntities.ReserveBalanceAggregate;
import com.scott.payment.admin.mapper.MerchantFundAccountMapper;
import com.scott.payment.admin.mapper.MerchantFundDeductionMapper;
import com.scott.payment.admin.mapper.MerchantFundLedgerMapper;
import com.scott.payment.admin.mapper.MerchantFundRechargeMapper;
import com.scott.payment.admin.service.AdminFundAccountService;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminTransactionFundQueryService;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.db.auth.entity.BaseMerchantInfoDO;
import com.scott.payment.component.db.auth.mapper.BaseMerchantInfoMapper;
import com.scott.payment.component.db.constant.DataSourceName;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 资金账户、充值和扣减审批实现；实时聚合在途资金，并以账户锁串行化余额变动。
 */
@Service
public class AdminFundAccountServiceImpl implements AdminFundAccountService {

    private static final String BUILTIN_ADMIN_ACCOUNT = "admin";
    private static final String PENDING_AUDIT = "PENDING_AUDIT";
    private static final String PENDING_RECHECK = "PENDING_RECHECK";
    private static final String POSTED = "POSTED";
    private static final String REJECTED = "REJECTED";
    private static final String NORMAL = "NORMAL";
    private static final String FROZEN = "FROZEN";
    private static final String CLOSED = "CLOSED";

    private final MerchantFundAccountMapper accountMapper;
    private final MerchantFundLedgerMapper ledgerMapper;
    private final MerchantFundRechargeMapper rechargeMapper;
    private final MerchantFundDeductionMapper deductionMapper;
    private final AdminTransactionFundQueryService transactionFundQueryService;
    private final BaseMerchantInfoMapper merchantInfoMapper;

    /**
     * 构造资金账户领域服务，统一编排账户、不可变流水、充值审批和派生余额查询。
     *
     * @param accountMapper 资金账户查询、开户和行锁数据访问
     * @param ledgerMapper 不可变余额流水数据访问
     * @param rechargeMapper 充值申请及审批行锁数据访问
     * @param deductionMapper 扣减申请及审批行锁数据访问
     * @param transactionFundQueryService 交易副本在途资金实时汇总服务
     * @param merchantInfoMapper 商户名称和账户归属查询数据访问
     */
    public AdminFundAccountServiceImpl(MerchantFundAccountMapper accountMapper,
                                       MerchantFundLedgerMapper ledgerMapper,
                                       MerchantFundRechargeMapper rechargeMapper,
                                       MerchantFundDeductionMapper deductionMapper,
                                       AdminTransactionFundQueryService transactionFundQueryService,
                                       BaseMerchantInfoMapper merchantInfoMapper) {
        this.accountMapper = accountMapper;
        this.ledgerMapper = ledgerMapper;
        this.rechargeMapper = rechargeMapper;
        this.deductionMapper = deductionMapper;
        this.transactionFundQueryService = transactionFundQueryService;
        this.merchantInfoMapper = merchantInfoMapper;
    }

    /**
     * 分页查询商户资金账户，并按账户类型、币种和状态筛选。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundAccountResponse> pageAccounts(FundAccountQuery request, AdminMerchantDataScope scope) {
        return pageAccountsForExport(request, scope);
    }

    /**
     * 按创建任务时冻结的商户范围分页读取资金账户，有限空范围不会退化为全量。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundAccountResponse> pageAccountsForExport(
            FundAccountQuery request, AdminMerchantDataScope scope) {
        FundAccountQuery query = request == null ? new FundAccountQuery() : request;
        AdminMerchantDataScope safeScope = requireScope(scope);
        if (safeScope.empty()) {
            return emptyPage(query.safePageNo(), query.safePageSize());
        }
        LambdaQueryWrapper<MerchantFundAccountDO> wrapper = Wrappers.<MerchantFundAccountDO>lambdaQuery()
                .eq(MerchantFundAccountDO::getDeleted, 0L)
                .eq(StringUtils.hasText(query.getAccountStatus()), MerchantFundAccountDO::getAccountStatus,
                        upper(query.getAccountStatus()))
                .eq(StringUtils.hasText(query.getSettlementCurrency()), MerchantFundAccountDO::getSettlementCurrency,
                        upper(query.getSettlementCurrency()))
                .orderByDesc(MerchantFundAccountDO::getUpdateTime);
        if (!safeScope.allMerchants()) {
            wrapper.in(MerchantFundAccountDO::getMerchantId, safeScope.merchantIds());
        }
        if (StringUtils.hasText(query.getKeyword())) {
            String keyword = query.getKeyword().trim();
            Set<String> merchantIds = merchantInfoMapper.selectList(Wrappers.<BaseMerchantInfoDO>lambdaQuery()
                            .select(BaseMerchantInfoDO::getMerchantId)
                            .eq(BaseMerchantInfoDO::getDeleted, 0)
                            .like(BaseMerchantInfoDO::getMerchantName, keyword)).stream()
                    .map(BaseMerchantInfoDO::getMerchantId).collect(Collectors.toSet());
            wrapper.and(value -> {
                value.like(MerchantFundAccountDO::getAccountNo, keyword)
                        .or().like(MerchantFundAccountDO::getMerchantId, keyword);
                if (!merchantIds.isEmpty()) {
                    value.or().in(MerchantFundAccountDO::getMerchantId, merchantIds);
                }
            });
        }
        Page<MerchantFundAccountDO> page = accountMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()), wrapper);
        Map<String, String> names = merchantNames(page.getRecords().stream()
                .map(MerchantFundAccountDO::getMerchantId).collect(Collectors.toSet()));
        List<FundAccountResponse> records = page.getRecords().stream()
                .map(account -> toAccount(account, names.get(account.getMerchantId()), List.of(), List.of())).toList();
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), records);
    }

    /**
     * 查询资金账户余额、冻结金额和乐观锁版本详情。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public FundAccountResponse getAccount(Long id, AdminMerchantDataScope scope) {
        MerchantFundAccountDO account = requireAccount(findAccount(id), scope);
        return toAccount(account, merchantNames(Set.of(account.getMerchantId())).get(account.getMerchantId()),
                transactionFundQueryService.sumPendingBalances(account.getMerchantId()).stream()
                        .map(this::toCurrencyBalance).toList(),
                transactionFundQueryService.sumUnsettledReserveBalances(account.getMerchantId()).stream()
                        .map(this::toCurrencyBalance).toList());
    }

    /**
     * 分页查询指定资金账户的不可变资金流水。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundLedgerResponse> pageLedgers(Long accountId, FundDetailQuery request, AdminMerchantDataScope scope) {
        return pageLedgersForExport(accountId, request, scope);
    }

    /**
     * 校验账户归属后读取指定账户流水，越权账户返回空页以避免暴露账户是否存在。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundLedgerResponse> pageLedgersForExport(
            Long accountId, FundDetailQuery request, AdminMerchantDataScope scope) {
        FundDetailQuery query = request == null ? new FundDetailQuery() : request;
        AdminMerchantDataScope safeScope = requireScope(scope);
        if (safeScope.empty()) {
            return emptyPage(query.safePageNo(), query.safePageSize());
        }
        MerchantFundAccountDO account = findAccount(accountId);
        if (account == null && safeScope.allMerchants()) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "资金账户不存在");
        }
        if (account == null || !allowsMerchant(safeScope, account.getMerchantId())) {
            return emptyPage(query.safePageNo(), query.safePageSize());
        }
        if (requestsUnsupportedBalanceType(query.getBalanceType())) {
            return PageResult.of(0L, query.safePageNo(), query.safePageSize(), List.of());
        }
        LambdaQueryWrapper<MerchantFundLedgerDO> wrapper = Wrappers.<MerchantFundLedgerDO>lambdaQuery()
                .eq(MerchantFundLedgerDO::getAccountId, account.getId())
                .eq(MerchantFundLedgerDO::getMerchantId, account.getMerchantId())
                .eq(StringUtils.hasText(query.getBusinessType()), MerchantFundLedgerDO::getBusinessType,
                        upper(query.getBusinessType()))
                .eq(StringUtils.hasText(query.getDirection()), MerchantFundLedgerDO::getDirection,
                        upper(query.getDirection()))
                .ge(query.getPostedStartTime() != null, MerchantFundLedgerDO::getPostedTime,
                        query.getPostedStartTime())
                .le(query.getPostedEndTime() != null, MerchantFundLedgerDO::getPostedTime,
                        query.getPostedEndTime())
                .orderByDesc(MerchantFundLedgerDO::getPostedTime)
                .orderByDesc(MerchantFundLedgerDO::getId);
        validatePostedRange(query);
        if (StringUtils.hasText(query.getKeyword())) {
            String keyword = query.getKeyword().trim();
            wrapper.and(value -> value.like(MerchantFundLedgerDO::getLedgerNo, keyword)
                    .or().like(MerchantFundLedgerDO::getBusinessNo, keyword)
                    .or().like(MerchantFundLedgerDO::getTransactionId, keyword)
                    .or().like(MerchantFundLedgerDO::getSummary, keyword));
        }
        Page<MerchantFundLedgerDO> page = ledgerMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()), wrapper);
        Map<String, MerchantFundRechargeDO> recharges = rechargeMap(page.getRecords());
        Map<String, MerchantFundDeductionDO> deductions = deductionMap(page.getRecords());
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(),
                page.getRecords().stream().map(row -> toLedger(row, account, null,
                        recharges.get(row.getBusinessNo()), deductions.get(row.getBusinessNo()))).toList());
    }

    /**
     * 按商户、账户和业务单号分页查询全局资金流水。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundLedgerResponse> pageAllLedgers(FundDetailQuery request, AdminMerchantDataScope scope) {
        return pageAllLedgersForExport(request, scope);
    }

    /**
     * 按冻结商户范围读取全局余额流水，范围约束与页面筛选条件共同生效。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundLedgerResponse> pageAllLedgersForExport(
            FundDetailQuery request, AdminMerchantDataScope scope) {
        FundDetailQuery query = request == null ? new FundDetailQuery() : request;
        AdminMerchantDataScope safeScope = requireScope(scope);
        if (safeScope.empty() || StringUtils.hasText(query.getMerchantId())
                && !allowsMerchant(safeScope, query.getMerchantId().trim())) {
            return emptyPage(query.safePageNo(), query.safePageSize());
        }
        validatePostedRange(query);
        if (requestsUnsupportedBalanceType(query.getBalanceType())) {
            return PageResult.of(0L, query.safePageNo(), query.safePageSize(), List.of());
        }
        LambdaQueryWrapper<MerchantFundLedgerDO> wrapper = Wrappers.<MerchantFundLedgerDO>lambdaQuery()
                .eq(StringUtils.hasText(query.getMerchantId()), MerchantFundLedgerDO::getMerchantId,
                        trim(query.getMerchantId()))
                .eq(StringUtils.hasText(query.getCurrency()), MerchantFundLedgerDO::getCurrency,
                        upper(query.getCurrency()))
                .eq(StringUtils.hasText(query.getBusinessType()), MerchantFundLedgerDO::getBusinessType,
                        upper(query.getBusinessType()))
                .eq(StringUtils.hasText(query.getDirection()), MerchantFundLedgerDO::getDirection,
                        upper(query.getDirection()))
                .ge(query.getPostedStartTime() != null, MerchantFundLedgerDO::getPostedTime,
                        query.getPostedStartTime())
                .le(query.getPostedEndTime() != null, MerchantFundLedgerDO::getPostedTime,
                        query.getPostedEndTime())
                .orderByDesc(MerchantFundLedgerDO::getPostedTime)
                .orderByDesc(MerchantFundLedgerDO::getId);
        if (!safeScope.allMerchants()) {
            wrapper.in(MerchantFundLedgerDO::getMerchantId, safeScope.merchantIds());
        }
        if (StringUtils.hasText(query.getAccountNo())) {
            List<Long> accountIds = accountMapper.selectList(Wrappers.<MerchantFundAccountDO>lambdaQuery()
                            .select(MerchantFundAccountDO::getId)
                            .eq(MerchantFundAccountDO::getAccountNo, query.getAccountNo().trim())
                            .eq(MerchantFundAccountDO::getDeleted, 0L))
                    .stream().map(MerchantFundAccountDO::getId).toList();
            if (accountIds.isEmpty()) {
                return PageResult.of(0L, query.safePageNo(), query.safePageSize(), List.of());
            }
            wrapper.in(MerchantFundLedgerDO::getAccountId, accountIds);
        }
        if (StringUtils.hasText(query.getKeyword())) {
            String keyword = query.getKeyword().trim();
            wrapper.and(value -> value.like(MerchantFundLedgerDO::getLedgerNo, keyword)
                    .or().like(MerchantFundLedgerDO::getBusinessNo, keyword)
                    .or().like(MerchantFundLedgerDO::getTransactionId, keyword)
                    .or().like(MerchantFundLedgerDO::getSummary, keyword));
        }
        Page<MerchantFundLedgerDO> page = ledgerMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()), wrapper);
        Map<Long, MerchantFundAccountDO> accounts = accountMap(page.getRecords().stream()
                .map(MerchantFundLedgerDO::getAccountId).collect(Collectors.toSet()));
        Map<String, String> names = merchantNames(page.getRecords().stream()
                .map(MerchantFundLedgerDO::getMerchantId).collect(Collectors.toSet()));
        Map<String, MerchantFundRechargeDO> recharges = rechargeMap(page.getRecords());
        Map<String, MerchantFundDeductionDO> deductions = deductionMap(page.getRecords());
        List<FundLedgerResponse> records = page.getRecords().stream().map(row -> {
            MerchantFundAccountDO account = accounts.get(row.getAccountId());
            return toLedger(row, account, names.get(row.getMerchantId()),
                    recharges.get(row.getBusinessNo()), deductions.get(row.getBusinessNo()));
        }).toList();
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), records);
    }

    /**
     * 分页查询人工充值申请及其审核状态。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundRechargeResponse> pageRecharges(FundRechargeQuery request, AdminMerchantDataScope scope) {
        return pageRechargesForExport(request, scope);
    }

    /**
     * 按冻结商户范围读取充值申请，页面提交的商户号不能扩大可信范围。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundRechargeResponse> pageRechargesForExport(
            FundRechargeQuery request, AdminMerchantDataScope scope) {
        FundRechargeQuery query = request == null ? new FundRechargeQuery() : request;
        AdminMerchantDataScope safeScope = requireScope(scope);
        if (safeScope.empty() || StringUtils.hasText(query.getMerchantId())
                && !allowsMerchant(safeScope, query.getMerchantId().trim())) {
            return emptyPage(query.safePageNo(), query.safePageSize());
        }
        LambdaQueryWrapper<MerchantFundRechargeDO> wrapper = Wrappers.<MerchantFundRechargeDO>lambdaQuery()
                .eq(MerchantFundRechargeDO::getDeleted, 0L)
                .eq(StringUtils.hasText(query.getMerchantId()), MerchantFundRechargeDO::getMerchantId,
                        query.getMerchantId() == null ? null : query.getMerchantId().trim())
                .eq(StringUtils.hasText(query.getRechargeStatus()), MerchantFundRechargeDO::getRechargeStatus,
                        upper(query.getRechargeStatus()))
                .orderByDesc(MerchantFundRechargeDO::getCreateTime)
                .orderByDesc(MerchantFundRechargeDO::getId);
        if (!safeScope.allMerchants()) {
            wrapper.in(MerchantFundRechargeDO::getMerchantId, safeScope.merchantIds());
        }
        if (StringUtils.hasText(query.getKeyword())) {
            String keyword = query.getKeyword().trim();
            wrapper.and(value -> value.like(MerchantFundRechargeDO::getRechargeNo, keyword)
                    .or().like(MerchantFundRechargeDO::getRequestId, keyword)
                    .or().like(MerchantFundRechargeDO::getMerchantId, keyword));
        }
        Page<MerchantFundRechargeDO> page = rechargeMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()), wrapper);
        Map<Long, MerchantFundAccountDO> accounts = accountMap(page.getRecords().stream()
                .map(MerchantFundRechargeDO::getAccountId).collect(Collectors.toSet()));
        Map<String, String> names = merchantNames(page.getRecords().stream()
                .map(MerchantFundRechargeDO::getMerchantId).collect(Collectors.toSet()));
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), page.getRecords().stream()
                .map(row -> toRecharge(row, accounts.get(row.getAccountId()), names.get(row.getMerchantId())))
                .toList());
    }

    /**
     * 创建人工充值申请，仅记录待审核指令，不直接增加账户余额。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundRechargeResponse createRecharge(FundRechargeCreateRequest request,
                                               Long operatorId,
                                               String operatorName,
                                               String loginAccount,
                                               AdminMerchantDataScope scope) {
        MerchantFundAccountDO account = requireAccount(accountMapper.selectByIdForUpdate(request.getAccountId()), scope);
        BigDecimal amount = rechargeAmount(account.getSettlementCurrency(), request.getAmount());
        String requestId = request.getRequestId().trim();
        MerchantFundRechargeDO existing = findRechargeByRequestId(requestId);
        if (existing != null) {
            return resolveIdempotentRecharge(existing, account, amount);
        }
        LocalDateTime now = LocalDateTime.now();
        MerchantFundRechargeDO recharge = new MerchantFundRechargeDO();
        recharge.setRechargeNo(generateCode("RC"));
        recharge.setAccountId(account.getId());
        recharge.setMerchantId(account.getMerchantId());
        recharge.setCurrency(account.getSettlementCurrency());
        recharge.setAmount(amount);
        recharge.setRechargeStatus(PENDING_AUDIT);
        recharge.setRemark(request.getRemark().trim());
        recharge.setSubmitById(operatorId);
        recharge.setSubmitByName(operatorName);
        recharge.setSubmitLoginAccount(loginAccount);
        recharge.setSubmitTime(now);
        recharge.setRequestId(requestId);
        recharge.setCreateTime(now);
        recharge.setUpdateTime(now);
        recharge.setDeleted(0L);
        try {
            rechargeMapper.insert(recharge);
        } catch (DuplicateKeyException exception) {
            MerchantFundRechargeDO concurrentRecharge = rechargeMapper.selectByRequestIdForUpdate(requestId);
            if (concurrentRecharge == null) {
                throw exception;
            }
            return resolveIdempotentRecharge(concurrentRecharge, account, amount);
        }
        return toRecharge(recharge, account, merchantName(account.getMerchantId()));
    }

    /**
     * 解析相同请求号的充值申请；只有账户和金额完全一致时才视为幂等重试。
     *
     * @param existing 数据库中已占用请求号的充值申请
     * @param account 本次请求指定的资金账户
     * @param amount 本次请求金额，单位为账户结算币种
     * @return 可安全复用的已有充值申请
     * @throws ServiceException 请求号对应的账户或金额与本次请求不一致时抛出
     */
    private FundRechargeResponse resolveIdempotentRecharge(MerchantFundRechargeDO existing,
                                                            MerchantFundAccountDO account,
                                                            BigDecimal amount) {
        if (!Objects.equals(existing.getMerchantId(), account.getMerchantId())
                || !existing.getAccountId().equals(account.getId())
                || !Objects.equals(existing.getCurrency(), account.getSettlementCurrency())
                || existing.getAmount().compareTo(amount) != 0) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "请求号已被其他充值申请使用");
        }
        return rechargeResponse(existing);
    }

    /**
     * 按客户端请求号读取未删除的充值申请，数据库唯一键提供最终并发幂等保障。
     *
     * @param requestId 客户端生成的充值唯一请求号
     * @return 已存在的充值申请；首次请求时返回 null
     */
    private MerchantFundRechargeDO findRechargeByRequestId(String requestId) {
        return rechargeMapper.selectOne(Wrappers.<MerchantFundRechargeDO>lambdaQuery()
                .eq(MerchantFundRechargeDO::getRequestId, requestId)
                .eq(MerchantFundRechargeDO::getDeleted, 0L)
                .last("LIMIT 1"));
    }

    /**
     * 完成人工充值初审，并保持申请人与审核人分离。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundRechargeResponse auditRecharge(Long id,
                                              String comment,
                                              Long operatorId,
                                              String operatorName,
                                              String loginAccount,
                                               AdminMerchantDataScope scope) {
        MerchantFundRechargeDO recharge = requireLockedRecharge(id, scope);
        requireStatus(recharge, PENDING_AUDIT);
        if (!isBuiltinAdmin(loginAccount) && sameOperator(recharge.getSubmitById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "提交人不能审核自己提交的充值申请");
        }
        LocalDateTime now = LocalDateTime.now();
        recharge.setAuditById(operatorId);
        recharge.setAuditByName(operatorName);
        recharge.setAuditComment(trimToNull(comment));
        recharge.setAuditTime(now);
        recharge.setRechargeStatus(PENDING_RECHECK);
        recharge.setUpdateTime(now);
        rechargeMapper.updateById(recharge);
        return rechargeResponse(recharge);
    }

    /**
     * 完成人工充值复核，成功后以幂等业务键记账。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundRechargeResponse recheckRecharge(Long id,
                                                String comment,
                                                Long operatorId,
                                                String operatorName,
                                                String loginAccount,
                                               AdminMerchantDataScope scope) {
        // 预读仅用于校验权限及定位账户。所有资金写入统一先锁账户，再锁申请。
        MerchantFundRechargeDO initial = rechargeMapper.selectById(id);
        checkRechargeReview(initial, scope, operatorId, loginAccount);
        MerchantFundAccountDO account = requireAccount(accountMapper.selectByIdForUpdate(initial.getAccountId()), scope);
        MerchantFundRechargeDO recharge = requireLockedRecharge(id, scope);
        checkRechargeReview(recharge, scope, operatorId, loginAccount);
        requireMatchingAccount(account, recharge.getAccountId(), recharge.getMerchantId(), recharge.getCurrency());
        recharge.setAmount(rechargeAmount(account.getSettlementCurrency(), recharge.getAmount()));
        LocalDateTime now = LocalDateTime.now();
        BigDecimal before = account.getAvailableBalance();
        BigDecimal after = before.add(recharge.getAmount());
        account.setAvailableBalance(after);
        account.setAccountVersion(account.getAccountVersion() + 1);
        account.setAccountStatus(normalizeManualStatus(account.getAccountStatus()));
        account.setUpdateBy(operatorName);
        account.setUpdateTime(now);
        accountMapper.updateById(account);

        MerchantFundLedgerDO ledger = buildRechargeLedger(recharge, account, before, after,
                comment, operatorId, operatorName, now);
        ledgerMapper.insert(ledger);
        recharge.setRecheckById(operatorId);
        recharge.setRecheckByName(operatorName);
        recharge.setRecheckComment(trimToNull(comment));
        recharge.setRecheckTime(now);
        recharge.setRechargeStatus(POSTED);
        recharge.setLedgerNo(ledger.getLedgerNo());
        recharge.setPostedTime(now);
        recharge.setUpdateTime(now);
        rechargeMapper.updateById(recharge);
        return toRecharge(recharge, account, merchantName(account.getMerchantId()));
    }

    /**
     * 拒绝尚未完成的人工充值申请，不产生资金流水。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundRechargeResponse rejectRecharge(Long id,
                                               String comment,
                                               Long operatorId,
                                               String operatorName,
                                               String loginAccount,
                                               AdminMerchantDataScope scope) {
        MerchantFundRechargeDO recharge = requireLockedRecharge(id, scope);
        if (!Set.of(PENDING_AUDIT, PENDING_RECHECK).contains(recharge.getRechargeStatus())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "当前充值状态不允许驳回");
        }
        if (sameOperator(recharge.getSubmitById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "提交人不能驳回自己提交的充值申请");
        }
        LocalDateTime now = LocalDateTime.now();
        recharge.setRechargeStatus(REJECTED);
        recharge.setRejectById(operatorId);
        recharge.setRejectByName(operatorName);
        recharge.setRejectComment(comment.trim());
        recharge.setRejectTime(now);
        recharge.setUpdateTime(now);
        rechargeMapper.updateById(recharge);
        return rechargeResponse(recharge);
    }

    /**
     * 分页查询人工扣款申请及其审核状态。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundDeductionResponse> pageDeductions(FundDeductionQuery request, AdminMerchantDataScope scope) {
        return pageDeductionsForExport(request, scope);
    }

    /**
     * 按冻结商户范围读取扣减申请，页面提交的商户号不能扩大可信范围。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<FundDeductionResponse> pageDeductionsForExport(
            FundDeductionQuery request, AdminMerchantDataScope scope) {
        FundDeductionQuery query = request == null ? new FundDeductionQuery() : request;
        AdminMerchantDataScope safeScope = requireScope(scope);
        if (safeScope.empty() || StringUtils.hasText(query.getMerchantId())
                && !allowsMerchant(safeScope, query.getMerchantId().trim())) {
            return emptyPage(query.safePageNo(), query.safePageSize());
        }
        LambdaQueryWrapper<MerchantFundDeductionDO> wrapper = Wrappers.<MerchantFundDeductionDO>lambdaQuery()
                .eq(MerchantFundDeductionDO::getDeleted, 0L)
                .eq(StringUtils.hasText(query.getMerchantId()), MerchantFundDeductionDO::getMerchantId,
                        trim(query.getMerchantId()))
                .eq(StringUtils.hasText(query.getDeductionCategory()),
                        MerchantFundDeductionDO::getDeductionCategory, upper(query.getDeductionCategory()))
                .eq(StringUtils.hasText(query.getDeductionStatus()), MerchantFundDeductionDO::getDeductionStatus,
                        upper(query.getDeductionStatus()))
                .orderByDesc(MerchantFundDeductionDO::getCreateTime)
                .orderByDesc(MerchantFundDeductionDO::getId);
        if (!safeScope.allMerchants()) {
            wrapper.in(MerchantFundDeductionDO::getMerchantId, safeScope.merchantIds());
        }
        if (StringUtils.hasText(query.getKeyword())) {
            String keyword = query.getKeyword().trim();
            wrapper.and(value -> value.like(MerchantFundDeductionDO::getDeductionNo, keyword)
                    .or().like(MerchantFundDeductionDO::getRequestId, keyword)
                    .or().like(MerchantFundDeductionDO::getMerchantId, keyword));
        }
        Page<MerchantFundDeductionDO> page = deductionMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()), wrapper);
        Map<Long, MerchantFundAccountDO> accounts = accountMap(page.getRecords().stream()
                .map(MerchantFundDeductionDO::getAccountId).collect(Collectors.toSet()));
        Map<String, String> names = merchantNames(page.getRecords().stream()
                .map(MerchantFundDeductionDO::getMerchantId).collect(Collectors.toSet()));
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), page.getRecords().stream()
                .map(row -> toDeduction(row, accounts.get(row.getAccountId()), names.get(row.getMerchantId())))
                .toList());
    }

    /**
     * 查询指定人工扣款申请的金额、原因和审核轨迹。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public FundDeductionResponse getDeduction(Long id, AdminMerchantDataScope scope) {
        MerchantFundDeductionDO deduction = deductionMapper.selectOne(
                Wrappers.<MerchantFundDeductionDO>lambdaQuery()
                        .eq(MerchantFundDeductionDO::getId, id)
                        .eq(MerchantFundDeductionDO::getDeleted, 0L)
                        .last("LIMIT 1"));
        if (deduction == null || !allowsMerchant(requireScope(scope), deduction.getMerchantId())) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "扣减申请不存在");
        }
        return deductionResponse(deduction);
    }

    /**
     * 创建人工扣款申请，仅记录待审核指令，不直接扣减账户余额。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundDeductionResponse createDeduction(FundDeductionCreateRequest request,
                                                 Long operatorId,
                                                 String operatorName,
                                                 String loginAccount,
                                               AdminMerchantDataScope scope) {
        MerchantFundAccountDO account = requireAccount(accountMapper.selectByIdForUpdate(request.getAccountId()), scope);
        requireDebitAllowed(account);
        String category = validateDeductionCategory(request.getDeductionCategory());
        BigDecimal amount = deductionAmount(account.getSettlementCurrency(), request.getAmount());
        String requestId = request.getRequestId().trim();
        MerchantFundDeductionDO existing = findDeductionByRequestId(requestId);
        if (existing != null) {
            return resolveIdempotentDeduction(existing, account, amount, category);
        }
        LocalDateTime now = LocalDateTime.now();
        MerchantFundDeductionDO deduction = new MerchantFundDeductionDO();
        deduction.setDeductionNo(generateCode("FD"));
        deduction.setAccountId(account.getId());
        deduction.setMerchantId(account.getMerchantId());
        deduction.setCurrency(account.getSettlementCurrency());
        deduction.setAmount(amount);
        deduction.setDeductionCategory(category);
        deduction.setDeductionStatus(PENDING_AUDIT);
        deduction.setReason(request.getReason().trim());
        deduction.setSubmitById(operatorId);
        deduction.setSubmitByName(operatorName);
        deduction.setSubmitLoginAccount(loginAccount);
        deduction.setSubmitTime(now);
        deduction.setRequestId(requestId);
        deduction.setCreateTime(now);
        deduction.setUpdateTime(now);
        deduction.setDeleted(0L);
        try {
            deductionMapper.insert(deduction);
        } catch (DuplicateKeyException exception) {
            MerchantFundDeductionDO concurrent = deductionMapper.selectByRequestIdForUpdate(requestId);
            if (concurrent == null) {
                throw exception;
            }
            return resolveIdempotentDeduction(concurrent, account, amount, category);
        }
        return toDeduction(deduction, account, merchantName(account.getMerchantId()));
    }

    /**
     * 完成人工扣款初审，并保持申请人与审核人分离。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundDeductionResponse auditDeduction(Long id,
                                                String comment,
                                                Long operatorId,
                                                String operatorName,
                                                String loginAccount,
                                               AdminMerchantDataScope scope) {
        MerchantFundDeductionDO deduction = requireLockedDeduction(id, scope);
        requireDeductionStatus(deduction, PENDING_AUDIT);
        if (!isBuiltinAdmin(loginAccount) && sameOperator(deduction.getSubmitById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "提交人不能审核自己提交的扣减申请");
        }
        LocalDateTime now = LocalDateTime.now();
        deduction.setAuditById(operatorId);
        deduction.setAuditByName(operatorName);
        deduction.setAuditComment(trimToNull(comment));
        deduction.setAuditTime(now);
        deduction.setDeductionStatus(PENDING_RECHECK);
        deduction.setUpdateTime(now);
        deductionMapper.updateById(deduction);
        return deductionResponse(deduction);
    }

    /**
     * 完成人工扣款复核，校验余额后以幂等业务键记账。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundDeductionResponse recheckDeduction(Long id,
                                                  String comment,
                                                  Long operatorId,
                                                  String operatorName,
                                                  String loginAccount,
                                               AdminMerchantDataScope scope) {
        // 预读仅用于校验权限及定位账户。所有资金写入统一先锁账户，再锁申请。
        MerchantFundDeductionDO initial = deductionMapper.selectById(id);
        checkDeductionReview(initial, scope, operatorId, loginAccount);
        MerchantFundAccountDO account = requireAccount(accountMapper.selectByIdForUpdate(initial.getAccountId()), scope);
        MerchantFundDeductionDO deduction = requireLockedDeduction(id, scope);
        checkDeductionReview(deduction, scope, operatorId, loginAccount);
        requireMatchingAccount(account, deduction.getAccountId(), deduction.getMerchantId(), deduction.getCurrency());
        requireDebitAllowed(account);
        deduction.setAmount(deductionAmount(account.getSettlementCurrency(), deduction.getAmount()));
        LocalDateTime now = LocalDateTime.now();
        BigDecimal before = account.getAvailableBalance();
        BigDecimal after = before.subtract(deduction.getAmount());
        account.setAvailableBalance(after);
        account.setAccountVersion(account.getAccountVersion() + 1);
        account.setAccountStatus(normalizeManualStatus(account.getAccountStatus()));
        account.setUpdateBy(operatorName);
        account.setUpdateTime(now);
        accountMapper.updateById(account);

        MerchantFundLedgerDO ledger = buildDeductionLedger(deduction, account, before, after,
                comment, operatorId, operatorName, now);
        ledgerMapper.insert(ledger);
        deduction.setRecheckById(operatorId);
        deduction.setRecheckByName(operatorName);
        deduction.setRecheckComment(trimToNull(comment));
        deduction.setRecheckTime(now);
        deduction.setDeductionStatus(POSTED);
        deduction.setLedgerNo(ledger.getLedgerNo());
        deduction.setPostedTime(now);
        deduction.setUpdateTime(now);
        deductionMapper.updateById(deduction);
        return toDeduction(deduction, account, merchantName(account.getMerchantId()));
    }

    /**
     * 拒绝尚未完成的人工扣款申请，不产生资金流水。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundDeductionResponse rejectDeduction(Long id,
                                                 String comment,
                                                 Long operatorId,
                                                 String operatorName,
                                                 String loginAccount,
                                               AdminMerchantDataScope scope) {
        MerchantFundDeductionDO deduction = requireLockedDeduction(id, scope);
        if (!Set.of(PENDING_AUDIT, PENDING_RECHECK).contains(deduction.getDeductionStatus())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "当前扣减状态不允许驳回");
        }
        if (sameOperator(deduction.getSubmitById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "提交人不能驳回自己提交的扣减申请");
        }
        LocalDateTime now = LocalDateTime.now();
        deduction.setDeductionStatus(REJECTED);
        deduction.setRejectById(operatorId);
        deduction.setRejectByName(operatorName);
        deduction.setRejectComment(comment.trim());
        deduction.setRejectTime(now);
        deduction.setUpdateTime(now);
        deductionMapper.updateById(deduction);
        return deductionResponse(deduction);
    }

    /**
     * 使用乐观锁变更资金账户状态，并记录操作原因和审计信息。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public FundAccountResponse changeAccountStatus(Long id,
                                                   Long expectedVersion,
                                                   String targetStatus,
                                                   String reason,
                                                   Long operatorId,
                                                   String operatorName,
                                               AdminMerchantDataScope scope) {
        MerchantFundAccountDO account = requireAccount(accountMapper.selectByIdForUpdate(id), scope);
        if (!account.getAccountVersion().equals(expectedVersion)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "账户状态已发生变化，请刷新后重试");
        }
        String currentStatus = normalizeManualStatus(account.getAccountStatus());
        String normalizedTarget = upper(targetStatus);
        validateStatusTransition(currentStatus, normalizedTarget);
        account.setAccountStatus(normalizedTarget);
        account.setAccountVersion(account.getAccountVersion() + 1);
        account.setUpdateBy(operatorName + "：" + reason.trim());
        account.setUpdateTime(LocalDateTime.now());
        accountMapper.updateById(account);
        return toAccount(account, merchantName(account.getMerchantId()), List.of(), List.of());
    }

    /**
     * 转换为账户。
     */
    private FundAccountResponse toAccount(MerchantFundAccountDO account,
                                          String merchantName,
                                          List<CurrencyBalanceResponse> pendingBalances,
                                          List<CurrencyBalanceResponse> reserveBalances) {
        FundAccountResponse response = new FundAccountResponse();
        response.setId(account.getId());
        response.setAccountNo(account.getAccountNo());
        response.setMerchantId(account.getMerchantId());
        response.setMerchantName(merchantName);
        response.setSettlementCurrency(account.getSettlementCurrency());
        response.setAvailableBalance(account.getAvailableBalance());
        response.setAccountStatus(normalizeManualStatus(account.getAccountStatus()));
        response.setReverseRestricted(account.getAvailableBalance().signum() < 0 ? 1 : 0);
        applyAccountCapabilities(response);
        response.setAccountVersion(account.getAccountVersion());
        response.setCreateTime(account.getCreateTime());
        response.setUpdateTime(account.getUpdateTime());
        response.setPendingBalances(pendingBalances);
        response.setReserveBalances(reserveBalances);
        return response;
    }

    /**
     * 将标签币种在途聚合投影转换为账户详情响应。
     */
    private CurrencyBalanceResponse toCurrencyBalance(PendingBalanceAggregate aggregate) {
        CurrencyBalanceResponse response = new CurrencyBalanceResponse();
        response.setCurrency(aggregate.getCurrency());
        response.setAmount(aggregate.getAmount());
        return response;
    }

    /**
     * 将未结算保证金聚合投影转换为原币种余额响应。
     */
    private CurrencyBalanceResponse toCurrencyBalance(ReserveBalanceAggregate aggregate) {
        CurrencyBalanceResponse response = new CurrencyBalanceResponse();
        response.setCurrency(aggregate.getCurrency());
        response.setAmount(aggregate.getAmount());
        return response;
    }

    /**
     * 批量读取当前页充值流水对应的审批快照，避免详情展示产生逐行查询。
     *
     * @param ledgers 当前页不可变余额流水
     * @return 以充值单号为键的有效充值申请；没有充值流水时返回空映射
     */
    private Map<String, MerchantFundRechargeDO> rechargeMap(List<MerchantFundLedgerDO> ledgers) {
        Set<String> rechargeNos = ledgers.stream()
                .filter(row -> "RECHARGE".equals(row.getBusinessType()))
                .map(MerchantFundLedgerDO::getBusinessNo)
                .filter(StringUtils::hasText)
                .collect(Collectors.toSet());
        if (rechargeNos.isEmpty()) {
            return Map.of();
        }
        List<MerchantFundRechargeDO> recharges = rechargeMapper.selectList(
                Wrappers.<MerchantFundRechargeDO>lambdaQuery()
                        .in(MerchantFundRechargeDO::getRechargeNo, rechargeNos)
                        .eq(MerchantFundRechargeDO::getDeleted, 0L));
        if (recharges == null || recharges.isEmpty()) {
            return Map.of();
        }
        return recharges.stream().collect(Collectors.toMap(MerchantFundRechargeDO::getRechargeNo,
                Function.identity(), (left, right) -> left));
    }

    /**
     * 批量读取当前页扣减流水对应的审批快照，避免详情展示产生逐行查询。
     *
     * @param ledgers 当前页不可变余额流水
     * @return 以扣减单号为键的有效扣减申请；没有扣减流水时返回空映射
     */
    private Map<String, MerchantFundDeductionDO> deductionMap(List<MerchantFundLedgerDO> ledgers) {
        Set<String> deductionNos = ledgers.stream()
                .filter(row -> "BALANCE_DEDUCTION".equals(row.getBusinessType()))
                .map(MerchantFundLedgerDO::getBusinessNo)
                .filter(StringUtils::hasText)
                .collect(Collectors.toSet());
        if (deductionNos.isEmpty()) {
            return Map.of();
        }
        List<MerchantFundDeductionDO> deductions = deductionMapper.selectList(
                Wrappers.<MerchantFundDeductionDO>lambdaQuery()
                        .in(MerchantFundDeductionDO::getDeductionNo, deductionNos)
                        .eq(MerchantFundDeductionDO::getDeleted, 0L));
        if (deductions == null || deductions.isEmpty()) {
            return Map.of();
        }
        return deductions.stream().collect(Collectors.toMap(MerchantFundDeductionDO::getDeductionNo,
                Function.identity(), (left, right) -> left));
    }

    /**
     * 将不可变余额流水及其可选充值审批快照转换为管理端响应。
     *
     * @param row 不可变余额流水
     * @param account 流水所属资金账户，数据异常时允许为空
     * @param merchantName 商户名称快照，账户内查询时允许为空
     * @param recharge 充值审批快照，非充值流水时为空
     * @param deduction 扣减审批快照，非扣减流水时为空
     * @return 管理端余额流水响应
     */
    private FundLedgerResponse toLedger(MerchantFundLedgerDO row,
                                        MerchantFundAccountDO account,
                                        String merchantName,
                                        MerchantFundRechargeDO recharge,
                                        MerchantFundDeductionDO deduction) {
        FundLedgerResponse response = new FundLedgerResponse();
        response.setId(row.getId());
        response.setLedgerNo(row.getLedgerNo());
        response.setLedgerGroupNo(row.getLedgerGroupNo());
        response.setAccountNo(account == null ? null : account.getAccountNo());
        response.setMerchantId(row.getMerchantId());
        response.setMerchantName(merchantName);
        response.setBalanceType("AVAILABLE");
        response.setBusinessType(row.getBusinessType());
        response.setSummary(row.getSummary());
        response.setBusinessNo(row.getBusinessNo());
        response.setTransactionId(row.getTransactionId());
        response.setSettlementBatchNo(row.getSettlementBatchNo());
        response.setFeeDetailNo(row.getFeeDetailNo());
        response.setCurrency(row.getCurrency());
        response.setDirection(row.getDirection());
        response.setAmount(row.getAmount());
        response.setBalanceBefore(row.getBalanceBefore());
        response.setBalanceAfter(row.getBalanceAfter());
        response.setAccountSequence(row.getAccountSequence());
        response.setFeeVersionId(row.getFeeVersionId());
        response.setRateSnapshotId(row.getRateSnapshotId());
        response.setOperationMode(row.getOperationMode());
        response.setOperatorId(row.getOperatorId());
        response.setOperatorName(row.getOperatorName());
        response.setReviewerId(row.getReviewerId());
        response.setReviewerName(row.getReviewerName());
        response.setOperationReason(row.getOperationReason());
        response.setReviewComment(row.getReviewComment());
        response.setBusinessTime(row.getBusinessTime());
        response.setSubmitTime(row.getSubmitTime());
        response.setReviewTime(row.getReviewTime());
        response.setPostedTime(row.getPostedTime());
        response.setRequestId(row.getRequestId());
        response.setIdempotencyKey(row.getIdempotencyKey());
        response.setTraceId(row.getTraceId());
        response.setReversalOfLedgerId(row.getReversalOfLedgerId());
        if (recharge != null) {
            response.setRechargeDetail(toRecharge(recharge, account, merchantName));
        }
        if (deduction != null) {
            response.setDeductionDetail(toDeduction(deduction, account, merchantName));
        }
        return response;
    }

    /**
     * 在账户行锁保护下构造充值入账流水；账户序号和幂等键均由数据库唯一约束兜底。
     *
     * @param recharge 已完成审核、当前正在复核的充值申请
     * @param account 已持有排他锁的资金账户
     * @param before 充值前可用余额，单位为账户结算币种
     * @param after 充值后可用余额，单位为账户结算币种
     * @param recheckComment 复核意见，允许为空
     * @param recheckById 复核人账号主键
     * @param recheckByName 复核人名称快照
     * @param now 本次原子入账使用的统一系统时间
     * @return 待插入的不可变充值余额流水
     */
    private MerchantFundLedgerDO buildRechargeLedger(MerchantFundRechargeDO recharge,
                                                      MerchantFundAccountDO account,
                                                      BigDecimal before,
                                                      BigDecimal after,
                                                      String recheckComment,
                                                      Long recheckById,
                                                      String recheckByName,
                                                      LocalDateTime now) {
        MerchantFundLedgerDO ledger = new MerchantFundLedgerDO();
        ledger.setLedgerNo(generateCode("FL"));
        ledger.setLedgerGroupNo(recharge.getRechargeNo());
        ledger.setAccountId(account.getId());
        ledger.setMerchantId(account.getMerchantId());
        ledger.setBusinessType("RECHARGE");
        ledger.setSummary("管理端充值入账");
        ledger.setBusinessNo(recharge.getRechargeNo());
        ledger.setCurrency(account.getSettlementCurrency());
        ledger.setDirection("CREDIT");
        ledger.setAmount(recharge.getAmount());
        ledger.setBalanceBefore(before);
        ledger.setBalanceAfter(after);
        ledger.setAccountSequence(ledgerMapper.selectMaxAccountSequence(account.getId()) + 1);
        ledger.setOperationMode("MANUAL");
        ledger.setOperatorId(recharge.getSubmitById());
        ledger.setOperatorName(recharge.getSubmitByName());
        ledger.setReviewerId(recheckById);
        ledger.setReviewerName(recheckByName);
        ledger.setOperationReason(recharge.getRemark());
        ledger.setReviewComment(joinReviewComments(recharge.getAuditComment(), recheckComment));
        ledger.setBusinessTime(recharge.getSubmitTime());
        ledger.setSubmitTime(recharge.getSubmitTime());
        ledger.setReviewTime(now);
        ledger.setPostedTime(now);
        ledger.setRequestId(recharge.getRequestId());
        ledger.setIdempotencyKey("FUND_RECHARGE:" + recharge.getRechargeNo());
        ledger.setCreateTime(now);
        return ledger;
    }

    /**
     * 在账户行锁保护下构造扣减入账流水；金额保持正数，以借方方向表达余额减少。
     *
     * @param deduction 已完成审核、当前正在复核的扣减申请
     * @param account 已持有排他锁的资金账户
     * @param before 扣减前可用余额，单位为账户结算币种
     * @param after 扣减后可用余额，允许为负
     * @param recheckComment 复核意见，允许为空
     * @param recheckById 复核人账号主键
     * @param recheckByName 复核人名称快照
     * @param now 本次原子入账使用的统一系统时间
     * @return 待插入的不可变扣减余额流水
     */
    private MerchantFundLedgerDO buildDeductionLedger(MerchantFundDeductionDO deduction,
                                                       MerchantFundAccountDO account,
                                                       BigDecimal before,
                                                       BigDecimal after,
                                                       String recheckComment,
                                                       Long recheckById,
                                                       String recheckByName,
                                                       LocalDateTime now) {
        MerchantFundLedgerDO ledger = new MerchantFundLedgerDO();
        ledger.setLedgerNo(generateCode("FL"));
        ledger.setLedgerGroupNo(deduction.getDeductionNo());
        ledger.setAccountId(account.getId());
        ledger.setMerchantId(account.getMerchantId());
        ledger.setBusinessType("BALANCE_DEDUCTION");
        ledger.setSummary("账户扣减（" + deductionCategoryName(deduction.getDeductionCategory()) + "）");
        ledger.setBusinessNo(deduction.getDeductionNo());
        ledger.setCurrency(account.getSettlementCurrency());
        ledger.setDirection("DEBIT");
        ledger.setAmount(deduction.getAmount());
        ledger.setBalanceBefore(before);
        ledger.setBalanceAfter(after);
        ledger.setAccountSequence(ledgerMapper.selectMaxAccountSequence(account.getId()) + 1);
        ledger.setOperationMode("MANUAL");
        ledger.setOperatorId(deduction.getSubmitById());
        ledger.setOperatorName(deduction.getSubmitByName());
        ledger.setReviewerId(recheckById);
        ledger.setReviewerName(recheckByName);
        ledger.setOperationReason(deduction.getReason());
        ledger.setReviewComment(joinReviewComments(deduction.getAuditComment(), recheckComment));
        ledger.setBusinessTime(deduction.getSubmitTime());
        ledger.setSubmitTime(deduction.getSubmitTime());
        ledger.setReviewTime(now);
        ledger.setPostedTime(now);
        ledger.setRequestId(deduction.getRequestId());
        ledger.setIdempotencyKey("FUND_DEDUCTION:" + deduction.getDeductionNo());
        ledger.setCreateTime(now);
        return ledger;
    }

    /**
     * 将人工充值记录转换为管理端响应。
     */
    private FundRechargeResponse rechargeResponse(MerchantFundRechargeDO recharge) {
        MerchantFundAccountDO account = requireAccount(findAccount(recharge.getAccountId()),
                AdminMerchantDataScope.limited(Set.of(recharge.getMerchantId())));
        return toRecharge(recharge, account, merchantName(recharge.getMerchantId()));
    }

    /**
     * 转换为充值。
     */
    private FundRechargeResponse toRecharge(MerchantFundRechargeDO row,
                                            MerchantFundAccountDO account,
                                            String merchantName) {
        FundRechargeResponse response = new FundRechargeResponse();
        response.setId(row.getId());
        response.setRechargeNo(row.getRechargeNo());
        response.setAccountId(row.getAccountId());
        response.setAccountNo(account == null ? null : account.getAccountNo());
        response.setMerchantId(row.getMerchantId());
        response.setMerchantName(merchantName);
        response.setCurrency(row.getCurrency());
        response.setAmount(row.getAmount());
        response.setRechargeStatus(row.getRechargeStatus());
        response.setRemark(row.getRemark());
        response.setSubmitById(row.getSubmitById());
        response.setSubmitByName(row.getSubmitByName());
        response.setSubmitTime(row.getSubmitTime());
        response.setAuditById(row.getAuditById());
        response.setAuditByName(row.getAuditByName());
        response.setAuditComment(row.getAuditComment());
        response.setAuditTime(row.getAuditTime());
        response.setRecheckById(row.getRecheckById());
        response.setRecheckByName(row.getRecheckByName());
        response.setRecheckComment(row.getRecheckComment());
        response.setRecheckTime(row.getRecheckTime());
        response.setRejectById(row.getRejectById());
        response.setRejectByName(row.getRejectByName());
        response.setRejectComment(row.getRejectComment());
        response.setRejectTime(row.getRejectTime());
        response.setRequestId(row.getRequestId());
        response.setLedgerNo(row.getLedgerNo());
        response.setPostedTime(row.getPostedTime());
        response.setCreateTime(row.getCreateTime());
        response.setUpdateTime(row.getUpdateTime());
        return response;
    }

    /**
     * 按申请关联账户和商户名称构造扣减响应。
     */
    private FundDeductionResponse deductionResponse(MerchantFundDeductionDO deduction) {
        MerchantFundAccountDO account = requireAccount(findAccount(deduction.getAccountId()),
                AdminMerchantDataScope.limited(Set.of(deduction.getMerchantId())));
        return toDeduction(deduction, account, merchantName(deduction.getMerchantId()));
    }

    /**
     * 将扣减审批持久化快照转换为管理端响应。
     */
    private FundDeductionResponse toDeduction(MerchantFundDeductionDO row,
                                              MerchantFundAccountDO account,
                                              String merchantName) {
        FundDeductionResponse response = new FundDeductionResponse();
        response.setId(row.getId());
        response.setDeductionNo(row.getDeductionNo());
        response.setAccountId(row.getAccountId());
        response.setAccountNo(account == null ? null : account.getAccountNo());
        response.setMerchantId(row.getMerchantId());
        response.setMerchantName(merchantName);
        response.setCurrency(row.getCurrency());
        response.setAmount(row.getAmount());
        response.setDeductionCategory(row.getDeductionCategory());
        response.setDeductionStatus(row.getDeductionStatus());
        response.setReason(row.getReason());
        response.setSubmitById(row.getSubmitById());
        response.setSubmitByName(row.getSubmitByName());
        response.setSubmitTime(row.getSubmitTime());
        response.setAuditById(row.getAuditById());
        response.setAuditByName(row.getAuditByName());
        response.setAuditComment(row.getAuditComment());
        response.setAuditTime(row.getAuditTime());
        response.setRecheckById(row.getRecheckById());
        response.setRecheckByName(row.getRecheckByName());
        response.setRecheckComment(row.getRecheckComment());
        response.setRecheckTime(row.getRecheckTime());
        response.setRejectById(row.getRejectById());
        response.setRejectByName(row.getRejectByName());
        response.setRejectComment(row.getRejectComment());
        response.setRejectTime(row.getRejectTime());
        response.setRequestId(row.getRequestId());
        response.setLedgerNo(row.getLedgerNo());
        response.setPostedTime(row.getPostedTime());
        response.setCreateTime(row.getCreateTime());
        response.setUpdateTime(row.getUpdateTime());
        return response;
    }

    /**
     * 解析相同请求号的扣减申请；账户、类型和金额完全一致才视为幂等重试。
     */
    private FundDeductionResponse resolveIdempotentDeduction(MerchantFundDeductionDO existing,
                                                              MerchantFundAccountDO account,
                                                              BigDecimal amount,
                                                              String category) {
        if (!Objects.equals(existing.getMerchantId(), account.getMerchantId())
                || !existing.getAccountId().equals(account.getId())
                || !Objects.equals(existing.getCurrency(), account.getSettlementCurrency())
                || existing.getAmount().compareTo(amount) != 0
                || !existing.getDeductionCategory().equals(category)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "请求号已被其他扣减申请使用");
        }
        return deductionResponse(existing);
    }

    /**
     * 按客户端请求号读取未删除扣减申请，唯一键提供最终并发幂等保障。
     */
    private MerchantFundDeductionDO findDeductionByRequestId(String requestId) {
        return deductionMapper.selectOne(Wrappers.<MerchantFundDeductionDO>lambdaQuery()
                .eq(MerchantFundDeductionDO::getRequestId, requestId)
                .eq(MerchantFundDeductionDO::getDeleted, 0L)
                .last("LIMIT 1"));
    }

    /**
     * 通过主库排他锁读取扣减申请，串行化审批状态变更和最终入账。
     */
    private MerchantFundDeductionDO requireLockedDeduction(Long id, AdminMerchantDataScope scope) {
        MerchantFundDeductionDO deduction = deductionMapper.selectByIdForUpdate(id);
        if (deduction == null || !allowsMerchant(requireScope(scope), deduction.getMerchantId())) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "扣减申请不存在");
        }
        return deduction;
    }

    /**
     * 校验扣减申请仍处于预期状态，拒绝重复审批或并发覆盖。
     */
    private void requireDeductionStatus(MerchantFundDeductionDO deduction, String expectedStatus) {
        if (!expectedStatus.equals(deduction.getDeductionStatus())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "扣减申请状态已变化，请刷新后重试");
        }
    }

    /** 在锁账户前校验操作资格，等待账户锁后再次校验最新的充值审批事实。 */
    private void checkRechargeReview(MerchantFundRechargeDO recharge, AdminMerchantDataScope scope,
                                     Long operatorId, String loginAccount) {
        if (recharge == null || !allowsMerchant(requireScope(scope), recharge.getMerchantId())) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "充值申请不存在");
        }
        requireStatus(recharge, PENDING_RECHECK);
        if (!isBuiltinAdmin(loginAccount) && sameOperator(recharge.getSubmitById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "提交人不能复核自己提交的充值申请");
        }
        if (!isBuiltinAdmin(loginAccount) && sameOperator(recharge.getAuditById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "普通账号的提交、审核和复核必须由三个人完成");
        }
    }

    /** 在锁账户前校验操作资格，等待账户锁后再次校验最新的扣减审批事实。 */
    private void checkDeductionReview(MerchantFundDeductionDO deduction, AdminMerchantDataScope scope,
                                     Long operatorId, String loginAccount) {
        if (deduction == null || !allowsMerchant(requireScope(scope), deduction.getMerchantId())) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "扣减申请不存在");
        }
        requireDeductionStatus(deduction, PENDING_RECHECK);
        if (!isBuiltinAdmin(loginAccount) && sameOperator(deduction.getSubmitById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "提交人不能复核自己提交的扣减申请");
        }
        if (!isBuiltinAdmin(loginAccount) && sameOperator(deduction.getAuditById(), operatorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "普通账号的提交、审核和复核必须由三个人完成");
        }
    }

    /** 复核不得将原申请金额转记到不同商户、账户或结算币种。 */
    private void requireMatchingAccount(MerchantFundAccountDO account, Long accountId,
                                        String merchantId, String currency) {
        if (!Objects.equals(account.getId(), accountId) || !Objects.equals(account.getMerchantId(), merchantId)
                || currency == null || !currency.equals(account.getSettlementCurrency())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "资金账户或币种已变化，请驳回后重新申请");
        }
    }

    /** 与账户查询的主动扣减权限一致，负余额本身不构成人工冻结。 */
    private void requireDebitAllowed(MerchantFundAccountDO account) {
        String status = normalizeManualStatus(account.getAccountStatus());
        if (!NORMAL.equals(status)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), CLOSED.equals(status)
                    ? "已关闭的资金账户不允许扣减余额" : "资金账户已冻结或状态异常，不允许扣减余额");
        }
    }

    /** 建单及复核沿用人工充值限额，拒绝历史超精度申请。 */
    private BigDecimal rechargeAmount(String currency, BigDecimal amount) {
        if (amount == null || amount.compareTo(new BigDecimal("100")) < 0
                || amount.compareTo(new BigDecimal("100000000")) > 0) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "充值金额必须在 100 至 100,000,000 之间");
        }
        return exactAmount(currency, amount);
    }

    /** 人工扣减保留正金额借方语义，允许扣后余额为负数。 */
    private BigDecimal deductionAmount(String currency, BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.compareTo(new BigDecimal("100000000")) > 0) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "扣减金额必须大于 0 且不超过 100,000,000");
        }
        return exactAmount(currency, amount);
    }

    /** 只允许去除末尾多余的零，不能按数据库八位小数上限替代真实币种精度。 */
    private BigDecimal exactAmount(String currency, BigDecimal amount) {
        Integer digits = accountMapper.selectFractionDigits(currency);
        if (digits == null || digits < 0 || digits > 8) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "账户币种精度配置无效，请核对币种资料");
        }
        try {
            return amount.setScale(digits, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException invalidScale) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    currency + " 金额最多允许 " + digits + " 位小数，请核对金额");
        }
    }

    /**
     * 校验并规范化扣减类型。
     */
    private String validateDeductionCategory(String value) {
        String category = upper(value);
        if (!Set.of("ACCOUNT_CORRECTION", "EXTRA_FEE", "PENALTY", "OTHER").contains(category)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "扣减类型不合法");
        }
        return category;
    }

    /**
     * 返回用于不可变流水摘要的稳定中文扣减类型名称。
     */
    private String deductionCategoryName(String category) {
        return switch (category) {
            case "ACCOUNT_CORRECTION" -> "账务更正";
            case "EXTRA_FEE" -> "额外费用";
            case "PENALTY" -> "罚金";
            default -> "其他";
        };
    }

    /**
     * 通过主库排他锁读取充值申请，串行化审核、复核、驳回和最终入账。
     *
     * @param id 充值申请主键
     * @return 已持有数据库行锁的充值申请
     * @throws ServiceException 充值申请不存在或已逻辑删除时抛出
     */
    private MerchantFundRechargeDO requireLockedRecharge(Long id, AdminMerchantDataScope scope) {
        MerchantFundRechargeDO recharge = rechargeMapper.selectByIdForUpdate(id);
        if (recharge == null || !allowsMerchant(requireScope(scope), recharge.getMerchantId())) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "充值申请不存在");
        }
        return recharge;
    }

    /**
     * 校验并获取状态。
     */
    private void requireStatus(MerchantFundRechargeDO recharge, String expectedStatus) {
        if (!expectedStatus.equals(recharge.getRechargeStatus())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "充值申请状态已变化，请刷新后重试");
        }
    }

    /**
     * 比较 Maker 与 Checker 的可信账号主键；任一身份缺失均不得视为同一操作人。
     *
     * @param left Maker 或前序操作人账号主键
     * @param right Checker 或当前操作人账号主键
     * @return 两个非空可信账号主键相同时返回 true
     */
    private boolean sameOperator(Long left, Long right) {
        return left != null && left.equals(right);
    }

    /**
     * 判断资金账户是否属于平台内置管理账户。
     */
    private boolean isBuiltinAdmin(String loginAccount) {
        return BUILTIN_ADMIN_ACCOUNT.equals(loginAccount);
    }

    /**
     * 合并复核意见并限制字段长度。
     */
    private String joinReviewComments(String auditComment, String recheckComment) {
        String audit = trimToNull(auditComment);
        String recheck = trimToNull(recheckComment);
        if (audit == null) return recheck;
        if (recheck == null) return audit;
        return "审核：" + audit + "；复核：" + recheck;
    }

    /**
     * 去除文本首尾空白并把空串转换为 null。
     */
    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    /**
     * 生成全局唯一的业务编码。
     */
    private String generateCode(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 24).toUpperCase(Locale.ROOT);
    }

    /**
     * 构建账户主键与账户信息索引。
     */
    private Map<Long, MerchantFundAccountDO> accountMap(Set<Long> accountIds) {
        if (accountIds.isEmpty()) {
            return Map.of();
        }
        return accountMapper.selectByIds(accountIds).stream()
                .collect(Collectors.toMap(MerchantFundAccountDO::getId, Function.identity(), (left, right) -> left));
    }

    /**
     * 查询商户名称用于管理端展示。
     */
    private String merchantName(String merchantId) {
        return merchantNames(Set.of(merchantId)).get(merchantId);
    }

    /** 读取仍有效的资金账户，授权使用账户实际归属。 */
    private MerchantFundAccountDO findAccount(Long id) {
        return accountMapper.selectOne(Wrappers.<MerchantFundAccountDO>lambdaQuery()
                .eq(MerchantFundAccountDO::getId, id)
                .eq(MerchantFundAccountDO::getDeleted, 0L)
                .last("LIMIT 1"));
    }

    /** 缺失和范围外账户统一按不可见处理。 */
    private MerchantFundAccountDO requireAccount(MerchantFundAccountDO account, AdminMerchantDataScope scope) {
        if (account == null || !allowsMerchant(requireScope(scope), account.getMerchantId())) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "资金账户不存在");
        }
        return account;
    }

    /**
     * 资金操作和导出读取都需要显式商户范围。
     */
    private AdminMerchantDataScope requireScope(AdminMerchantDataScope scope) {
        if (scope == null) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID);
        }
        return scope;
    }

    /**
     * 判断商户是否位于冻结范围内；有限空集合始终拒绝访问。
     */
    private boolean allowsMerchant(AdminMerchantDataScope scope, String merchantId) {
        return scope.allMerchants() || (StringUtils.hasText(merchantId) && scope.merchantIds().contains(merchantId));
    }

    /**
     * 构造保留请求分页信息的空页，避免越权条件退化为默认全量查询。
     */
    private <T> PageResult<T> emptyPage(long pageNo, long pageSize) {
        return PageResult.of(0L, pageNo, pageSize, List.of());
    }

    /**
     * 批量查询商户号对应的名称。
     */
    private Map<String, String> merchantNames(Set<String> merchantIds) {
        if (merchantIds.isEmpty()) {
            return Map.of();
        }
        return merchantInfoMapper.selectList(Wrappers.<BaseMerchantInfoDO>lambdaQuery()
                        .in(BaseMerchantInfoDO::getMerchantId, merchantIds)
                        .eq(BaseMerchantInfoDO::getDeleted, 0)).stream()
                .collect(Collectors.toMap(BaseMerchantInfoDO::getMerchantId,
                        BaseMerchantInfoDO::getMerchantName, (left, right) -> left));
    }

    /**
     * 将历史负余额状态归一为正常人工状态，负余额限制由可用余额实时派生。
     */
    private String normalizeManualStatus(String status) {
        return "NEGATIVE_BALANCE".equals(status) ? NORMAL : status;
    }

    /**
     * 校验人工状态机，关闭账户仅允许通过恢复操作回到正常状态。
     */
    private void validateStatusTransition(String currentStatus, String targetStatus) {
        if (!Set.of(NORMAL, FROZEN, CLOSED).contains(currentStatus)
                || !Set.of(NORMAL, FROZEN, CLOSED).contains(targetStatus)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "资金账户状态不合法");
        }
        if (currentStatus.equals(targetStatus)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "资金账户已经处于目标状态");
        }
        boolean allowed = NORMAL.equals(currentStatus) && Set.of(FROZEN, CLOSED).contains(targetStatus)
                || FROZEN.equals(currentStatus) && Set.of(NORMAL, CLOSED).contains(targetStatus)
                || CLOSED.equals(currentStatus) && NORMAL.equals(targetStatus);
        if (!allowed) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "当前资金账户状态不允许该操作");
        }
    }

    /**
     * 按人工状态和负余额限制生成统一账户能力，供管理端和后续资金链路复用。
     *
     * <p>关闭或冻结账户仍允许被动入账，但禁止结算、提现、转出和主动逆向交易。</p>
     *
     * @param response 已包含账户状态和负余额限制标识的响应对象
     */
    private void applyAccountCapabilities(FundAccountResponse response) {
        boolean normal = NORMAL.equals(response.getAccountStatus());
        response.setCreditAllowed(true);
        response.setDebitAllowed(normal);
        response.setWithdrawalAllowed(normal);
        response.setSettlementAllowed(normal);
        response.setReverseTransactionAllowed(normal && response.getReverseRestricted() != null
                && response.getReverseRestricted() == 0);
    }

    /**
     * 拒绝结束时间早于开始时间的入账范围，避免产生不透明的空结果。
     *
     * @param query 余额流水筛选条件
     * @throws ServiceException 入账结束时间早于开始时间时抛出
     */
    private void validatePostedRange(FundDetailQuery query) {
        if (query.getPostedStartTime() != null && query.getPostedEndTime() != null
                && query.getPostedEndTime().isBefore(query.getPostedStartTime())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "入账结束时间不能早于开始时间");
        }
    }

    /**
     * 兼容历史余额类型查询参数；当前不可变流水只记录可用余额变动。
     *
     * @param balanceType 历史接口传入的余额类型
     * @return 指定了 AVAILABLE 以外类型时返回 true
     */
    private boolean requestsUnsupportedBalanceType(String balanceType) {
        return StringUtils.hasText(balanceType) && !"AVAILABLE".equals(upper(balanceType));
    }

    /**
     * 去除查询条件首尾空白，空值保持为空。
     */
    private String trim(String value) {
        return value == null ? null : value.trim();
    }

    /**
     * 将业务编码规范化为大写文本。
     */
    private String upper(String value) {
        return value == null ? null : value.trim().toUpperCase(Locale.ROOT);
    }
}
