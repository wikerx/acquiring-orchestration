package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentGovernanceService.Scope;
import com.scott.payment.capability.governance.MerchantPaymentModels.AccessSummary;
import com.scott.payment.capability.governance.MerchantPaymentModels.ApplicationRow;
import com.scott.payment.capability.governance.MerchantPaymentModels.AuthorizationCoverage;
import com.scott.payment.capability.governance.MerchantPaymentModels.FeeAuthorizationProjection;
import com.scott.payment.capability.governance.MerchantPaymentModels.HistoryRow;
import com.scott.payment.capability.governance.MerchantPaymentModels.ItemRow;
import com.scott.payment.capability.governance.MerchantPaymentModels.MethodRow;
import com.scott.payment.capability.governance.MerchantPaymentModels.Search;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Batch;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Grant;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Item;
import com.scott.payment.capability.governance.MerchantPaymentRepository.ItemReview;
import com.scott.payment.capability.governance.MerchantPaymentRepository.LegacyMerchant;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.model.PageResult;
import org.springframework.context.i18n.LocaleContextHolder;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.scott.payment.capability.governance.MerchantPaymentDirectory.normalizeKey;
import static com.scott.payment.capability.governance.MerchantPaymentRules.ACTIVE;
import static com.scott.payment.capability.governance.MerchantPaymentRules.LEGACY_OBSERVED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.PENDING;
import static com.scott.payment.capability.governance.MerchantPaymentRules.RETURNED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.TERMINATED;
import static com.scott.payment.capability.governance.MerchantPaymentRules.effectiveStatus;
import static com.scott.payment.capability.governance.MerchantPaymentRules.now;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireApplicationRole;
import static com.scott.payment.capability.governance.MerchantPaymentRules.requireScope;

/** 在调用端选定的数据源和读事务中组装目录、申请历史及授权投影。 */
final class MerchantPaymentQueries {

    private final MerchantPaymentRepository repository;
    private final MerchantPaymentMethodReadiness readiness;

    MerchantPaymentQueries(MerchantPaymentRepository repository, MerchantPaymentMethodReadiness readiness) {
        this.repository = repository;
        this.readiness = readiness;
    }

    /**
     * 按目录顺序展示已启用项，再合并历史、授权和申请中缺少的键。先过滤再分页。
     */
    PageResult<MethodRow> methods(Scope scope, String merchant, Search query) {
        requireScope(scope, merchant);
        if (!repository.merchantExists(merchant)) {
            throw new ServiceException(ApiResultEnum.ORDER_NOT_FOUND);
        }
        Search input = query == null ? new Search() : query;
        var directory = currentDirectory();
        var items = repository.items(merchant).stream().collect(Collectors.toMap(Item::itemKey, Function.identity()));
        var grants = repository.grants(merchant).stream()
                .collect(Collectors.toMap(Grant::itemKey, Function.identity()));
        Set<String> frozen = repository.frozenMethods(merchant);
        var keys = new LinkedHashSet<>(directory.keySet());
        keys.addAll(frozen.stream().sorted().toList());
        keys.addAll(grants.keySet().stream().sorted().toList());
        keys.addAll(items.keySet().stream().sorted().toList());
        LocalDateTime now = now();
        var assessment = readiness.evaluateForMethods(merchant, now);
        var rows = keys.stream()
                .filter(key -> input.getItemKey() == null || input.getItemKey().equals(key))
                .map(key -> view(key, directory.get(key), items.get(key), grants.get(key), now,
                        assessment.forMethod(key), frozen.contains(key)))
                .filter(row -> input.getStatus() == null || input.getStatus().isBlank()
                        || input.getStatus().equals(row.authorizationStatus()))
                .toList();
        long page = input.safePageNo();
        long size = Math.min(input.safePageSize(), 100);
        return PageResult.of(rows.size(), page, size, rows.stream().skip((page - 1) * size).limit(size).toList());
    }

    /**
     * 读取指定商户和方式的完整授权及当前就绪状态。
     */
    MethodRow method(Scope scope, String merchant, String itemKey) {
        Search query = new Search();
        query.setItemKey(normalizeKey(itemKey));
        return methods(scope, merchant, query).getRecords().stream().findFirst().orElseThrow(
                () -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
    }

    /**
     * 历史范围尚未核实时保留正式授权和受限状态，未知模式直接返回不可用。
     */
    FeeAuthorizationProjection feeAuthorizations(Scope scope, String merchant) {
        requireScope(scope, merchant);
        LegacyMerchant mode = merchantMode(merchant);
        boolean pending = historyPending(mode);
        if (!pending && !knownMode(mode)) {
            return new FeeAuthorizationProjection("UNAVAILABLE", List.of());
        }
        var facts = authorizationFacts(merchant, now(), !pending);
        return new FeeAuthorizationProjection(pending ? "HISTORY_PENDING" : "EVALUATED", facts.coverage());
    }

    /**
     * 历史待核实及未知模式不返回虚假的零计数，正常模式用同一时点核对授权与就绪情况。
     */
    AccessSummary accessSummary(Scope scope, String merchant) {
        requireScope(scope, merchant);
        LegacyMerchant mode = merchantMode(merchant);
        if (historyPending(mode)) {
            return AccessSummary.unavailable("HISTORY_PENDING");
        }
        if (!knownMode(mode)) {
            return AccessSummary.unavailable("UNAVAILABLE");
        }
        LocalDateTime now = now();
        var facts = authorizationFacts(merchant, now, true);
        return readiness.evaluate(merchant, now).accessSummary(facts, "HOLD".equals(mode.mode()), now);
    }

    private LegacyMerchant merchantMode(String merchant) {
        return repository.legacyMerchant(merchant)
                .orElseThrow(() -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
    }

    private static boolean historyPending(LegacyMerchant merchant) {
        return merchant.mode() == null || "LEGACY_OBSERVE".equals(merchant.mode()) && merchant.batch() == null;
    }

    private static boolean knownMode(LegacyMerchant merchant) {
        return Set.of("ENFORCED", "LEGACY_OBSERVE", "HOLD").contains(merchant.mode());
    }

    /** 合并启用目录、正式授权及已核实的历史范围，授权被限制后不能由历史记录恢复。 */
    private MerchantPaymentMethodReadiness.AuthorityFacts authorizationFacts(String merchant, LocalDateTime now,
            boolean historyVerified) {
        Map<String, String> directory = currentDirectory();
        Map<String, Grant> grants = repository.grants(merchant).stream()
                .collect(Collectors.toMap(Grant::itemKey, Function.identity()));
        Set<String> frozen = historyVerified ? repository.frozenMethods(merchant) : Set.of();
        Set<String> keys = new TreeSet<>(directory.keySet());
        keys.addAll(grants.keySet());
        keys.addAll(frozen);
        var coverage = keys.stream().map(key -> {
            Grant grant = grants.get(key);
            String status = grant == null ? (frozen.contains(key) ? LEGACY_OBSERVED : "NOT_AUTHORIZED")
                    : effectiveStatus(grant.status(), grant.effective(), grant.expires(), now);
            if (grant != null && ACTIVE.equals(status) && "HISTORICAL_BASELINE".equals(grant.source())) {
                if (frozen.contains(key)) {
                    status = LEGACY_OBSERVED;
                } else if (!historyVerified) {
                    status = "NOT_AUTHORIZED";
                }
            }
            String name = directory.getOrDefault(key, key.substring(key.indexOf(':') + 1));
            return new AuthorizationCoverage(key, name, status);
        }).toList();
        return new MerchantPaymentMethodReadiness.AuthorityFacts(coverage, Set.copyOf(directory.keySet()));
    }

    /**
     * 依据操作者范围和筛选条件分页组装申请批次与申请明细。
     */
    PageResult<ApplicationRow> applications(Scope scope, Search search) {
        Search query = search == null ? new Search() : search;
        if (query.getMerchantId() != null && !query.getMerchantId().isBlank()) {
            requireScope(scope, query.getMerchantId());
        }
        PageResult<Batch> page = repository.batches(scope.merchants(), query);
        Map<String, List<Item>> grouped = repository.listBatches(page.getRecords()).stream()
                .collect(Collectors.groupingBy(Item::application));
        return PageResult.of(page.getTotal(), page.getPageNo(), page.getPageSize(), page.getRecords().stream()
                .map(batch -> applicationView(batch, grouped.getOrDefault(batch.application(), List.of()), Map.of()))
                .toList());
    }

    /**
     * 仅在授权商户内定位批次，审核原因按明细的当前轮次匹配。
     */
    ApplicationRow application(Scope scope, String application) {
        String merchant = repository.batchMerchant(scope.merchants(), application)
                .orElseThrow(() -> new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));
        Batch batch = new Batch(merchant, application);
        Map<Long, List<HistoryRow>> history = repository.itemReviews(merchant, application).stream()
                .collect(Collectors.groupingBy(ItemReview::itemId,
                        Collectors.mapping(ItemReview::history, Collectors.toList())));
        return applicationView(batch, repository.listBatches(List.of(batch)), history);
    }

    /**
     * 分页查询指定商户支付方式的授权和复核审计记录。
     */
    PageResult<HistoryRow> history(Scope scope, String merchant, String itemKey, Search query) {
        requireApplicationRole(scope, "ADMIN");
        requireScope(scope, merchant);
        return repository.history(merchant, normalizeKey(itemKey), query == null ? new Search() : query);
    }

    private static ApplicationRow applicationView(Batch batch, List<Item> items, Map<Long, List<HistoryRow>> history) {
        return new ApplicationRow(batch.application(), batch.merchant(), items.stream().map(item -> {
            List<HistoryRow> changes = history.getOrDefault(item.id(), List.of());
            String reviewReason = changes.stream()
                    .filter(entry -> Integer.valueOf(item.round()).equals(entry.roundNo())
                            && Set.of("APPROVE", "RETURN", "REJECT").contains(entry.action()))
                    .findFirst().map(HistoryRow::reason).orElse(null);
            return new ItemRow(Long.toString(item.id()), item.itemKey(), item.status(), item.round(),
                    Long.toString(item.version()), item.source(), item.operation(), item.reason(),
                    item.submittedAt(), reviewReason, changes);
        }).toList());
    }

    private static MethodRow view(String key, String name, Item item, Grant grant, LocalDateTime now,
            MerchantPaymentMethodReadiness.Projection readiness, boolean legacy) {
        boolean catalogEnabled = name != null;
        boolean activeApplication = item != null && Set.of(PENDING, RETURNED).contains(item.status());
        boolean requestable = catalogEnabled && !activeApplication
                && (grant == null || TERMINATED.equals(grant.status()));
        return new MethodRow(key, name == null ? key.substring(key.indexOf(':') + 1) : name,
                grant == null ? (legacy ? LEGACY_OBSERVED : "NOT_AUTHORIZED")
                        : effectiveStatus(grant.status(), grant.effective(), grant.expires(), now),
                grant == null ? (legacy ? "0" : null) : Long.toString(grant.version()),
                grant == null ? null : grant.effective(),
                grant == null ? null : grant.expires(), item == null ? null : item.status(),
                item == null ? null : Long.toString(item.id()), item == null ? null : Long.toString(item.version()),
                readiness.status(), readiness.reasons(), readiness.feeReference(), catalogEnabled, requestable);
    }

    /** 查询沿用当前事务快照，目录读取不额外加锁。 */
    private Map<String, String> currentDirectory() {
        return MerchantPaymentDirectory.enabled(repository.directory(false), LocaleContextHolder.getLocale());
    }
}
