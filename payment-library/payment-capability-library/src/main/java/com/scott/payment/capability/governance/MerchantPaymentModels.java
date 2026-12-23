package com.scott.payment.capability.governance;

import com.scott.payment.component.core.model.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;
import java.util.List;

/** 商户支付方式控制台协议。申请、授权与配置就绪各自表达。 */
public final class MerchantPaymentModels {

    private MerchantPaymentModels() {
    }

    /**
     * 支付方式及申请列表共用的分页和筛选条件。
     */
    @Data
    @EqualsAndHashCode(callSuper = true)
    public static class Search extends PageRequest {

        @Size(max = 32)
        private String merchantId;
        @Size(max = 64)
        private String itemKey;
        @Size(max = 32)
        private String status;
    }

    public record MerchantOption(String merchantId, String merchantName) {
    }

    /** 按商户及请求号幂等提交一批支付方式键，受理后仍需逐项审批。 */
    public record Apply(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,64}") String requestId,
            @NotEmpty @Size(max = 100) List<@NotBlank @Size(max = 64) String> items,
            @Size(max = 1000) String reason) {
    }

    /** 针对申请明细的预期版本审批，退回后可重新提交，拒绝与退回分开记录。 */
    public record Decision(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,64}") String requestId,
            @NotBlank @Pattern(regexp = "[1-9][0-9]{0,18}") String expectedVersion,
            @NotBlank @Pattern(regexp = "APPROVE|RETURN|REJECT") String decision,
            @Size(max = 1000) String reason) {
    }

    /** 申请变更或正式授权变更命令。预期版本对应被操作的记录，有效期仅用于允许调整时间的动作。 */
    public record Change(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,64}") String requestId,
            @NotBlank @Pattern(regexp = "0|[1-9][0-9]{0,18}") String expectedVersion,
            @Size(max = 1000) String reason,
            LocalDateTime effectiveTime,
            LocalDateTime expireTime) {
    }

    /** 按申请明细提交多条独立审批命令，每条保留自己的请求号和版本。 */
    public record BatchDecision(@NotEmpty @Size(max = 100) List<@NotNull @Valid DecisionItem> items) {
    }

    public record DecisionItem(
            @NotBlank @Pattern(regexp = "[1-9][0-9]{0,18}") String itemId,
            @NotNull @Valid Decision command) {
    }

    /** 单条审批结果。根据 outcome 区分已完成、失败、结果未知和未处理，再读取回执或错误信息。 */
    public record DecisionOutcome(String itemId, String outcome, ItemReceipt receipt, String code, String message) {
    }

    /** 分别汇总已成功、已失败、结果未知及未处理的明细，避免将未确认结果视为审批成功。 */
    public record BatchDecisionReceipt(List<DecisionOutcome> results, int succeeded, int failed,
            int unknown, int unprocessed) {
    }

    /** 以截止时刻界定历史证据范围，提交候选批次供另一操作人复核。 */
    public record BaselineSubmit(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,64}") String requestId,
            @NotNull LocalDateTime cutoffTime,
            @NotEmpty @Size(max = 100) List<@NotNull @Valid Evidence> items,
            @NotBlank @Size(max = 1000) String reason) {
    }

    /** 记录支付成功或历史配置的来源引用和发生时间，供复核时追溯。 */
    public record Evidence(
            @NotBlank @Size(max = 64) String itemKey,
            @NotBlank @Pattern(regexp = "SUCCESSFUL_PAYMENT|HISTORICAL_CONFIG") String evidenceType,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_.:#/-]{1,160}") String evidenceRef,
            @NotNull LocalDateTime evidenceTime) {
    }

    /** 明确列出本批复核通过的方式键，未确认的候选不自动纳入历史范围。 */
    public record BaselineApprove(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,64}") String requestId,
            @NotEmpty @Size(max = 100) List<@NotBlank @Size(max = 64) String> approvedItemKeys,
            @NotBlank @Size(max = 1000) String reason) {
    }

    /** 按批次返回候选总数与仍待核实的条目数。 */
    public record BaselineReceipt(String batchRef, int itemCount, int unresolvedCount, String status) {
    }

    /** 同一批次的候选证据与已确认方式分别展示，便于核对两者差异。 */
    public record BaselineDetail(String batchRef, LocalDateTime cutoffTime, List<Evidence> items,
            List<String> approvedItemKeys, String status) {
    }

    /** 展示单个方式的授权状态，交易时仍须验证费率、通道及有效期。 */
    public record AuthorizationCoverage(String itemKey, String name, String authorizationStatus) {
    }

    /** 供费率配置页核对授权范围。读取方式列表前需先检查评估状态。 */
    public record FeeAuthorizationProjection(String assessmentStatus, List<AuthorizationCoverage> methods) {
    }

    /** 对外只展示支付类型、支付方式和币种，隐藏渠道与 MID 配置。 */
    public record KnownCapability(String paymentType, String paymentMethod, String currency) {
    }

    /** 接入概览分别统计授权、配置和执行就绪情况。评估不可用时计数为空，不能按零解读。 */
    public record AccessSummary(String assessmentStatus, LocalDateTime assessedAt, Long activeBindingCount,
            Integer authorizedCount, Integer legacyCoverageCount, Integer configurationReadyCount,
            Integer pendingConfigurationCount, Integer restrictedCount, Integer executionReadyCount,
            List<KnownCapability> capabilities) {

        /** 保留不可用原因并将未核实的计数置空，避免展示为没有任何支付能力。 */
        public static AccessSummary unavailable(String status) {
            return new AccessSummary(status, null, null, null, null, null, null, null, null, List.of());
        }
    }

    /** 目录、申请进度及正式授权独立展示。申请版本用于审批，授权版本用于变更授权。 */
    public record MethodRow(String itemKey, String name, String authorizationStatus, String authorizationVersion,
            LocalDateTime effectiveTime, LocalDateTime expireTime, String applicationStatus,
            String applicationItemId, String applicationVersion, String businessReadiness,
            List<String> reasonCodes, FeeReference feeReference, boolean catalogEnabled,
            boolean requestable) {
    }

    /** 指向本次就绪评估使用的已发布费率版本。 */
    public record FeeReference(String versionId, String versionNo, LocalDateTime effectiveTime) {
    }

    /** 按轮次保留申请明细及审核轨迹，当前审核原因只取本轮记录。 */
    public record ItemRow(String id, String itemKey, String status, int roundNo, String version, String source,
            String operation, String reason, LocalDateTime submittedAt, String reviewReason,
            List<HistoryRow> history) {
    }

    public record ApplicationRow(String applicationNo, String merchantId, List<ItemRow> items) {
    }

    public record BatchReceipt(String applicationNo, int itemCount) {
    }

    /** 按动作返回申请或授权的变更结果，保留对应版本和审计记录编号供重试核对。 */
    public record ItemReceipt(String applicationNo, String itemId, String itemKey, String status, String version,
            String authorizationVersion, String reviewRecordId) {
    }

    /** 记录一次状态迁移，申请类记录同时保留轮次供追溯。 */
    public record HistoryRow(String id, String action, String fromStatus, String toStatus, String reason,
            Integer roundNo, LocalDateTime occurredAt) {
    }
}
