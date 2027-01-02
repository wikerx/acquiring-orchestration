package com.scott.payment.job.handler.transaction;

import com.alibaba.fastjson2.TypeReference;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.job.enums.JobTriggerTypeEnum;
import com.scott.payment.component.job.executor.JobExecuteContext;
import com.scott.payment.job.dto.transaction.ClearingCompensationRequest;
import com.scott.payment.job.entity.SysJobTaskDO;
import com.scott.payment.job.mapper.SysJobRunLogMapper;
import com.scott.payment.job.mapper.SysJobTaskMapper;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/** 每次执行单独持有进度。复用调度任务的持久检查点与租约，禁止过期执行者覆盖后续进度。 */
final class ClearingScanProgress {

    private static final int MAX_WINDOWS = 32;
    private final SysJobRunLogMapper runs;
    private final SysJobTaskMapper tasks;
    private final JobExecuteContext context;
    private final long epoch;
    private final String scope;
    private final Map<String, Position> positions;
    private long version;

    /** 窗口在续扫期间固定，跨季度启动也不能用新的当前时间替换原分片范围。 */
    record Position(LocalDateTime begin, LocalDateTime end, LocalDateTime time, Long id) {
    }

    ClearingScanProgress(SysJobRunLogMapper runs, SysJobTaskMapper tasks, JobExecuteContext context,
                         ClearingCompensationRequest input, String mode) {
        this.runs = runs;
        this.tasks = tasks;
        this.context = context;
        Long lease = runningLease();
        SysJobTaskDO task = lease == null || lease <= 0 ? null
                : tasks.findFencedTask(context.getJobId(), context.getExecutorNode(), lease);
        if (task == null || task.getCheckpointVersion() == null
                || !ClearingCompensationJob.HANDLER_CODE.equals(task.getHandlerCode())) {
            throw new IllegalStateException("clearing compensation lease lost");
        }
        epoch = lease;
        version = task.getCheckpointVersion();
        boolean manual = context.getTriggerType() == JobTriggerTypeEnum.MANUAL || context.getOperatorId() != null;
        scope = "clearing|" + (manual ? "manual" : "schedule") + "|" + mode + "|" + context.getShardIndex()
                + "|" + context.getShardTotal() + "|" + input.getBeginTime() + "|" + input.getEndTime()
                + "|" + input.getCursorTransactionDateTime() + "|" + input.getCursorId();
        positions = read(task.getCheckpointJson());
    }

    /** 未完成的窗口不能被其他模式或不同时间范围的人工扫描替换。 */
    Position resume() {
        return positions.get(scope);
    }

    /** 仅确认已完成的整页，返回丢失或写检查点失败时允许按原位置幂等重放。 */
    void save(Position next) {
        if (next == null) {
            positions.remove(scope);
        } else {
            positions.put(scope, next);
        }
        if (positions.size() > MAX_WINDOWS) {
            throw new IllegalStateException("too many unfinished clearing windows");
        }
        if (tasks.advanceClearingCheckpoint(context.getJobId(), context.getExecutorNode(), epoch, version,
                JsonUtils.toJsonString(positions), context.getRunId()) != 1) {
            throw new IllegalStateException("clearing compensation checkpoint ownership changed");
        }
        version++;
    }

    private Long runningLease() {
        return runs.findRunningLease(context.getRunId(), context.getJobId(), context.getExecutorNode());
    }

    /** 遇到错误格式立即停止，不能把其他处理器的进度当作清分首页。 */
    private static Map<String, Position> read(String json) {
        if (!StringUtils.hasText(json)) {
            return new LinkedHashMap<>();
        }
        Map<String, Position> data = JsonUtils.parseObject(json, new TypeReference<>() { });
        if (data == null || data.entrySet().stream().anyMatch(entry -> !entry.getKey().startsWith("clearing|")
                || entry.getValue() == null || entry.getValue().begin() == null || entry.getValue().end() == null)) {
            throw new IllegalStateException("invalid clearing compensation checkpoint");
        }
        return new LinkedHashMap<>(data);
    }
}
