package com.scott.payment.job.handler.transaction;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.constant.DataSourceName;
import com.scott.payment.component.db.sharding.TransactionShardingProperties;
import com.scott.payment.component.job.executor.JobExecuteContext;
import com.scott.payment.component.job.executor.JobHandler;
import com.scott.payment.component.job.executor.JobHandlerDescriptor;
import com.scott.payment.component.job.model.JobExecuteResult;
import com.scott.payment.job.client.clearing.ClearingInternalClient;
import com.scott.payment.job.client.clearing.dto.ClearingCompensationClientDTOs.Request;
import com.scott.payment.job.client.clearing.dto.ClearingCompensationClientDTOs.Response;
import com.scott.payment.job.dto.transaction.ClearingCompensationRequest;
import com.scott.payment.job.handler.transaction.ClearingScanProgress.Position;
import com.scott.payment.job.mapper.SysJobRunLogMapper;
import com.scott.payment.job.mapper.SysJobTaskMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 按单季度复合游标分页触发清分补偿；Job 在任务主库保存分页进度，交易状态由清分服务维护。
 */
@Component
public class ClearingCompensationJob implements JobHandler {

    /**
     * 清分补偿任务编码，用于任务配置和运行记录关联。
     */
    public static final String JOB_CODE = "CLEARING_COMPENSATION";

    /**
     * 清分补偿处理器编码，用于调度中心定位本处理器。
     */
    public static final String HANDLER_CODE = "clearingCompensation";

    private static final int DEFAULT_LIMIT = 200;

    private static final int MAX_LIMIT = 1000;

    private static final int DEFAULT_MAX_PAGES = 20;

    private static final int MAX_PAGES = 100;
    private static final Set<String> MODES = Set.of("DRY_RUN", "SHADOW_WRITE");

    private final ClearingInternalClient client;
    private final Clock clock;

    private final SysJobRunLogMapper runs;
    private final SysJobTaskMapper tasks;

    /** 默认窗口以交易分片时区解释当前时刻，检查点写入 Job 主库。 */
    @Autowired
    public ClearingCompensationJob(ClearingInternalClient client, SysJobRunLogMapper runs, SysJobTaskMapper tasks) {
        this(client, runs, tasks, Clock.systemUTC());
    }

    ClearingCompensationJob(ClearingInternalClient client, SysJobRunLogMapper runs, SysJobTaskMapper tasks, Clock clock) {
        this.client = client;
        this.runs = runs;
        this.tasks = tasks;
        this.clock = clock;
    }

    /**
     * 声明同步清分补偿处理器，分布式调度锁、超时和执行记录由统一 Job 框架负责。
     *
     * @return 清分补偿处理器元数据
     */
    @Override
    public JobHandlerDescriptor descriptor() {
        return JobHandlerDescriptor.sync(HANDLER_CODE, "清分补偿", "transaction",
                "按单季度游标发现漏清分、超时租约和到期失败并由清分服务幂等恢复");
    }

    /**
     * 在单季度半开区间内按复合游标循环扫描，并以最大页数限制单次任务占用时间。
     *
     * @param context Job 参数和执行上下文
     * @return 扫描、写入、跳过、截断状态及续跑游标
     * @throws ServiceException 参数越界或清分服务返回不完整游标时抛出
     */
    @Override
    @DS(DataSourceName.MASTER)
    public JobExecuteResult execute(JobExecuteContext context) {
        ClearingCompensationRequest input = context.parseParams(ClearingCompensationRequest.class);
        if (input == null) {
            input = new ClearingCompensationRequest();
        }
        String mode = normalizeMode(input.getMode());
        ClearingScanProgress progress = new ClearingScanProgress(runs, tasks, context, input, mode);
        int limit = normalize(input.getLimit(), DEFAULT_LIMIT, MAX_LIMIT, "limit");
        int maxPages = normalize(input.getMaxPages(), DEFAULT_MAX_PAGES, MAX_PAGES, "maxPages");

        Position start = startPosition(input, progress);
        return scan(progress, start, mode, limit, maxPages);
    }

    /** 先保存完整窗口，首个请求超时后也可按原范围重试。 */
    private Position startPosition(ClearingCompensationRequest input, ClearingScanProgress progress) {
        Position previous = progress.resume();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(),
                ZoneId.of(TransactionShardingProperties.REQUIRED_ZONE_ID)).truncatedTo(ChronoUnit.MILLIS);
        LocalDateTime quarterStart = quarterStart(now);
        LocalDateTime begin = input.getBeginTime() == null
                ? later(quarterStart, now.minusMinutes(15)) : input.getBeginTime();
        LocalDateTime end = input.getEndTime() == null ? now : input.getEndTime();
        if (previous != null) {
            begin = previous.begin();
            end = previous.end();
        }
        validateRange(begin, end);
        LocalDateTime cursorTime = previous == null ? input.getCursorTransactionDateTime() : previous.time();
        Long cursorId = previous == null ? input.getCursorId() : previous.id();
        if ((input.getCursorId() != null || input.getCursorTransactionDateTime() != null)
                && (input.getBeginTime() == null || input.getEndTime() == null || input.getCursorId() == null
                || input.getCursorTransactionDateTime() == null)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    "manual cursor requires a fixed range and both keys");
        }
        if ((cursorTime == null) != (cursorId == null)
                || cursorTime != null && !inside(begin, end, cursorTime, cursorId)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "invalid clearing cursor");
        }
        if (previous == null) {
            progress.save(new Position(begin, end, cursorTime, cursorId));
        }
        return new Position(begin, end, cursorTime, cursorId);
    }

    /** 一页的所有结果必须核对完成，才能保存下一页起点。 */
    private JobExecuteResult scan(ClearingScanProgress progress, Position start, String mode, int limit, int maxPages) {
        LocalDateTime begin = start.begin();
        LocalDateTime end = start.end();
        LocalDateTime cursorTime = start.time();
        Long cursorId = start.id();
        int conflicts = 0;
        int pages = 0;
        int scanned = 0;
        int writes = 0;
        int skipped = 0;
        boolean hasMore;
        do {
            Request request = new Request();
            request.setMode(mode);
            request.setBeginTime(begin);
            request.setEndTime(end);
            request.setCursorTransactionDateTime(cursorTime);
            request.setCursorId(cursorId);
            request.setLimit(limit);
            Response response = client.scan(request);
            conflicts += validatePage(response, mode, limit);
            pages++;
            scanned += response.getScannedCount();
            writes += response.getWriteCount();
            skipped += response.getSkippedCount();
            hasMore = response.isHasMore();
            LocalDateTime nextTime = response.getNextCursorTransactionDateTime();
            Long nextId = response.getNextCursorId();
            if (hasMore && (response.getScannedCount() == 0 || !inside(begin, end, nextTime, nextId)
                    || cursorTime != null && (nextTime.isBefore(cursorTime)
                    || nextTime.equals(cursorTime) && nextId <= cursorId))) {
                throw new ServiceException(ApiResultEnum.BAD_GATEWAY.getCode(),
                        "invalid or non-advancing clearing cursor");
            }
            cursorTime = nextTime;
            cursorId = nextId;
            progress.save(hasMore ? new Position(begin, end, cursorTime, cursorId) : null);
        } while (hasMore && pages < maxPages);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", mode);
        result.put("pages", pages);
        result.put("scanned", scanned);
        result.put("writes", writes);
        result.put("skipped", skipped);
        result.put("truncated", hasMore);
        result.put("nextCursorTransactionDateTime", hasMore ? cursorTime : null);
        result.put("nextCursorId", hasMore ? cursorId : null);
        result.put("conflicts", conflicts);
        String summary = "clearing compensation scanned=" + scanned + ", writes=" + writes
                + ", conflicts=" + conflicts + ", truncated=" + hasMore;
        if (conflicts > 0 || hasMore) {
            JobExecuteResult incomplete = JobExecuteResult.failed(
                    conflicts > 0 ? "CLEARING_RECOVERY_CONFLICT" : "CLEARING_SCAN_TRUNCATED", summary);
            incomplete.setData(result);
            return incomplete;
        }
        return JobExecuteResult.success(summary, result);
    }

    /** 已独立登记的冲突不计入写入或跳过。拒绝不完整响应，避免把调用异常标记为扫描完成。 */
    private int validatePage(Response response, String mode, int limit) {
        if (response == null || !mode.equals(response.getMode()) || response.getScannedCount() < 0
                || response.getScannedCount() > limit || response.getRecords() == null
                || response.getRecords().size() != response.getScannedCount()) {
            throw new ServiceException(ApiResultEnum.BAD_GATEWAY.getCode(), "invalid clearing page");
        }
        int failed = 0;
        int skipped = 0;
        int written = 0;
        for (var row : response.getRecords()) {
            String result = row == null ? null : row.getResult();
            if ("DRY_RUN".equals(mode) && "DRY_RUN".equals(result)) {
                continue;
            }
            if (!"SHADOW_WRITE".equals(mode) || result == null) {
                throw new ServiceException(ApiResultEnum.BAD_GATEWAY.getCode(), "invalid clearing result");
            }
            switch (result) {
                case "RECOVERY_CONFLICT" -> failed++;
                case "SKIPPED_STALE", "ALREADY_SCHEDULED" -> skipped++;
                case "RETRY_SCHEDULED", "MANUAL_REVIEW", "ALREADY_COMPLETED", "PROJECTION_REPAIRED" -> written++;
                default -> throw new ServiceException(ApiResultEnum.BAD_GATEWAY.getCode(), "unknown clearing result");
            }
        }
        if (response.getWriteCount() != written || response.getSkippedCount() != skipped) {
            throw new ServiceException(ApiResultEnum.BAD_GATEWAY.getCode(), "invalid clearing counts");
        }
        return failed;
    }

    private boolean inside(LocalDateTime begin, LocalDateTime end, LocalDateTime time, Long id) {
        return time != null && id != null && id > 0 && !time.isBefore(begin) && time.isBefore(end);
    }

    /**
     * 将空模式收敛为 DRY_RUN，并拒绝任何未显式支持的写入模式。
     */
    private String normalizeMode(String value) {
        String normalized = StringUtils.hasText(value)
                ? value.trim().toUpperCase(Locale.ROOT) : "DRY_RUN";
        if (!MODES.contains(normalized)) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    "clearing compensation mode must be DRY_RUN or SHADOW_WRITE");
        }
        return normalized;
    }

    /**
     * 规范化分页参数，并拒绝超出单次任务处理上限的取值。
     *
     * @param value        请求值
     * @param defaultValue 未提供时使用的默认值
     * @param max          允许的最大值
     * @param field        参数名称
     * @return 经过边界校验的正整数
     */
    private int normalize(Integer value, int defaultValue, int max, String field) {
        int normalized = value == null ? defaultValue : value;
        if (normalized < 1 || normalized > max) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    field + " must be between 1 and " + max);
        }
        return normalized;
    }

    /**
     * 校验左闭右开时间范围有效且不跨物理季度，避免跨分表扫描。
     */
    private void validateRange(LocalDateTime begin, LocalDateTime end) {
        if (begin == null || end == null || !begin.isBefore(end)
                || !quarterStart(begin).equals(quarterStart(end.minusNanos(1)))) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(),
                    "clearing compensation range must be a valid half-open range in one quarter");
        }
    }

    /**
     * 计算给定时刻所在自然季度的起始时刻。
     *
     * @param value 待定位的时刻
     * @return 所在季度第一天零点
     */
    private LocalDateTime quarterStart(LocalDateTime value) {
        int month = ((value.getMonthValue() - 1) / 3) * 3 + 1;
        return LocalDateTime.of(value.getYear(), Month.of(month), 1, 0, 0);
    }

    /**
     * 返回两个时刻中较晚的一个，避免默认扫描窗口越过当前季度边界。
     *
     * @param left  第一个时刻
     * @param right 第二个时刻
     * @return 较晚时刻
     */
    private LocalDateTime later(LocalDateTime left, LocalDateTime right) {
        return left.isAfter(right) ? left : right;
    }
}
