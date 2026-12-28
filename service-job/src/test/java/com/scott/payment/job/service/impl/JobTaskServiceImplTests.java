package com.scott.payment.job.service.impl;

import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.job.enums.JobExecuteModeEnum;
import com.scott.payment.component.job.enums.JobRunStatusEnum;
import com.scott.payment.component.job.executor.JobHandlerDescriptor;
import com.scott.payment.job.api.internal.dto.JobTaskEditRequest;
import com.scott.payment.job.api.internal.dto.JobTaskSaveRequest;
import com.scott.payment.job.entity.SysJobTaskDO;
import com.scott.payment.job.executor.JobHandlerRegistry;
import com.scott.payment.job.mapper.SysJobTaskMapper;
import com.scott.payment.job.service.JobTaskTimingService;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务终态写入和持锁节点隔离测试。
 */
class JobTaskServiceImplTests {

    @Test
    void deleteTaskShouldRejectExchangeRateVolatilitySystemTask() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(21L);
        task.setJobCode("EXCHANGE_RATE_VOLATILITY_MONITOR");
        when(mapper.selectById(21L)).thenReturn(task);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));

        assertThatThrownBy(() -> service.deleteTask(21L, "operator"))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("system job task cannot be deleted");
    }

    @Test
    void updateTaskShouldRejectSystemHandlerReplacement() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(22L);
        task.setJobCode("EXCHANGE_RATE_VOLATILITY_MONITOR");
        task.setHandlerCode("exchangeRateVolatilityMonitorJob");
        when(mapper.selectById(22L)).thenReturn(task);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));
        JobTaskSaveRequest request = systemTaskRequest();
        request.setHandlerCode("anotherHandler");

        assertThatThrownBy(() -> service.updateTask(22L, request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("system job handler cannot be changed");
    }

    @Test
    void deleteTaskShouldRejectOperationalWorkItemSyncSystemTask() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(23L);
        task.setJobCode("OPERATIONAL_WORK_ITEM_SYNC");
        when(mapper.selectById(23L)).thenReturn(task);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));

        assertThatThrownBy(() -> service.deleteTask(23L, "operator"))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("system job task cannot be deleted");
    }

    @Test
    void updateTaskShouldRejectOperationalWorkItemHandlerReplacement() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(24L);
        task.setJobCode("OPERATIONAL_WORK_ITEM_SYNC");
        task.setHandlerCode("operationalWorkItemSync");
        when(mapper.selectById(24L)).thenReturn(task);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));
        JobTaskSaveRequest request = operationalWorkItemSystemTaskRequest();
        request.setHandlerCode("anotherHandler");

        assertThatThrownBy(() -> service.updateTask(24L, request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("system job handler cannot be changed");
    }

    @Test
    void deleteTaskShouldRejectDataExportDispatchSystemTask() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(25L);
        task.setJobCode("DATA_EXPORT_TASK_DISPATCH");
        when(mapper.selectById(25L)).thenReturn(task);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));

        assertThatThrownBy(() -> service.deleteTask(25L, "operator"))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("system job task cannot be deleted");
    }

    @Test
    void updateTaskShouldRejectDataExportDispatchHandlerReplacement() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(26L);
        task.setJobCode("DATA_EXPORT_TASK_DISPATCH");
        task.setHandlerCode("dataExportTaskDispatch");
        when(mapper.selectById(26L)).thenReturn(task);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));
        JobTaskSaveRequest request = dataExportDispatchSystemTaskRequest();
        request.setHandlerCode("anotherHandler");

        assertThatThrownBy(() -> service.updateTask(26L, request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("system job handler cannot be changed");
    }

    @Test
    void editShouldUsePersistedStatusAndAllowLegacyMatchingStatus() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(14L);
        task.setStatus("DISABLED");
        when(mapper.selectById(14L)).thenReturn(task);
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.updateDefinition(task)).thenReturn(1);

        JobTaskEditRequest request = systemTaskRequest();
        request.setStatus("DISABLED");
        request.setJobName("updated");
        request.setCronExpression("0 0 * * * *");
        SysJobTaskDO result = serviceWithHandler(mapper).updateTask(14L, request);

        assertThat(result.getStatus()).isEqualTo("DISABLED");
        assertThat(result.getNextTriggerTime()).isNull();
        assertThat(result.getJobName()).isEqualTo("updated");
        verify(mapper).updateDefinition(task);
        verify(mapper, never()).updateById(any(SysJobTaskDO.class));
    }

    @Test
    void editShouldRejectAConflictingLegacyStatusWithoutWriting() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(14L);
        task.setStatus("DISABLED");
        when(mapper.selectById(14L)).thenReturn(task);

        assertThatThrownBy(() -> serviceWithHandler(mapper).updateTask(14L, systemTaskRequest()))
                .isInstanceOfSatisfying(ServiceException.class,
                        exception -> assertThat(exception.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
        verify(mapper, never()).updateDefinition(any());
    }

    @Test
    void staleDefinitionMustFailAndAnOmittedStatusMustKeepCurrentState() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(14L);
        task.setCronExpression("0 0 * * * *");
        when(mapper.selectById(14L)).thenReturn(task);
        when(mapper.selectCount(any())).thenReturn(0L);
        JobTaskEditRequest request = systemTaskRequest();
        request.setStatus(null);

        assertThatThrownBy(() -> serviceWithHandler(mapper).updateTask(14L, request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("job task changed");
        assertThat(task.getStatus()).isEqualTo("ENABLED");
        assertThat(task.getCronExpression()).isEqualTo("0 0 * * * *");
        assertThat(task.getNextTriggerTime()).isNotNull();
        verify(mapper).updateDefinition(task);
    }

    @Test
    void explicitlyClearingCronShouldClearNextTriggerAndPreserveStatus() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(14L);
        task.setCronExpression("0 0 * * * *");
        task.setParams("{\"previous\":true}");
        task.setDescription("old description");
        when(mapper.selectById(14L)).thenReturn(task);
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.updateDefinition(task)).thenReturn(1);
        JobTaskEditRequest request = systemTaskRequest();
        request.setStatus(null);
        request.setTriggerMode("MANUAL");
        request.setCronExpression("");
        request.setDescription("");

        SysJobTaskDO result = serviceWithHandler(mapper).updateTask(14L, request);

        assertThat(result.getStatus()).isEqualTo("ENABLED");
        assertThat(result.getCronExpression()).isNull();
        assertThat(result.getNextTriggerTime()).isNull();
        assertThat(result.getParams()).isEqualTo("{\"previous\":true}");
        assertThat(result.getDescription()).isNull();
    }

    private JobTaskServiceImpl serviceWithHandler(SysJobTaskMapper mapper) {
        JobHandlerRegistry registry = mock(JobHandlerRegistry.class);
        JobHandlerDescriptor handler = new JobHandlerDescriptor();
        handler.setExecuteMode(JobExecuteModeEnum.SYNC);
        when(registry.getRequiredDescriptor("exchangeRateVolatilityMonitorJob")).thenReturn(handler);
        return new JobTaskServiceImpl(mapper, new JobTaskTimingServiceImpl(), registry);
    }

    @Test
    void disableTaskShouldPersistNullNextTriggerTimeWithoutTouchingLease() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        JobTaskTimingService timingService = mock(JobTaskTimingService.class);
        SysJobTaskDO task = task(14L);
        when(mapper.selectById(14L)).thenReturn(task);
        when(mapper.updateStatus(eq(14L), eq(7), eq("DISABLED"), eq(null), eq("operator"), any(LocalDateTime.class)))
                .thenReturn(1);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, timingService, mock(JobHandlerRegistry.class));

        SysJobTaskDO result = service.changeStatus(14L, "DISABLED", "operator");

        assertThat(result.getStatus()).isEqualTo("DISABLED");
        assertThat(result.getNextTriggerTime()).isNull();
        verify(mapper).updateStatus(
                eq(14L), eq(7), eq("DISABLED"), eq(null), eq("operator"), any(LocalDateTime.class));
    }

    @Test
    void changeStatusShouldRejectMissingDatabaseRow() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        SysJobTaskDO task = task(14L);
        when(mapper.selectById(14L)).thenReturn(task);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));

        assertThatThrownBy(() -> service.changeStatus(14L, "DISABLED", "operator"))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("status update failed");
    }

    @Test
    void finishTaskRunShouldReleaseOnlyCurrentOwnerLock() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        when(mapper.finishTaskRun(
                org.mockito.ArgumentMatchers.eq(14L),
                org.mockito.ArgumentMatchers.eq("job-node"),
                org.mockito.ArgumentMatchers.eq("SUCCESS"),
                any(LocalDateTime.class)))
                .thenReturn(1);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper,
                mock(JobTaskTimingService.class),
                mock(JobHandlerRegistry.class));

        assertThat(service.finishTaskRun(14L, JobRunStatusEnum.SUCCESS, "job-node"))
                .isTrue();
        verify(mapper).finishTaskRun(
                org.mockito.ArgumentMatchers.eq(14L),
                org.mockito.ArgumentMatchers.eq("job-node"),
                org.mockito.ArgumentMatchers.eq("SUCCESS"),
                any(LocalDateTime.class));
    }

    @Test
    void finishTaskRunShouldReportLockOwnerMismatch() {
        SysJobTaskMapper mapper = mock(SysJobTaskMapper.class);
        JobTaskServiceImpl service = new JobTaskServiceImpl(
                mapper,
                mock(JobTaskTimingService.class),
                mock(JobHandlerRegistry.class));

        assertThat(service.finishTaskRun(14L, JobRunStatusEnum.FAILED, "stale-node"))
                .isFalse();
    }

    @Test
    void finishTaskRunSqlShouldClearLeaseWithOwnerCondition() throws NoSuchMethodException {
        Update update = SysJobTaskMapper.class
                .getMethod("finishTaskRun", Long.class, String.class, String.class, LocalDateTime.class)
                .getAnnotation(Update.class);
        String sql = String.join(" ", update.value());

        assertThat(sql).contains("lock_owner = NULL");
        assertThat(sql).contains("lock_until = NULL");
        assertThat(sql).contains("AND lock_owner = #{nodeId}");
    }

    @Test
    void updateStatusSqlShouldClearNextTriggerWithoutUpdatingLeaseColumns() throws NoSuchMethodException {
        Update update = SysJobTaskMapper.class
                .getMethod("updateStatus", Long.class, Integer.class, String.class, LocalDateTime.class,
                        String.class, LocalDateTime.class)
                .getAnnotation(Update.class);
        String sql = String.join(" ", update.value());

        assertThat(sql).contains("next_trigger_time = #{nextTriggerTime}");
        assertThat(sql).doesNotContain("lock_owner");
        assertThat(sql).doesNotContain("lock_until");
        assertThat(sql).contains("version = version + 1", "AND version = #{version}");
    }

    private SysJobTaskDO task(Long id) {
        SysJobTaskDO task = new SysJobTaskDO();
        task.setId(id);
        task.setDeleted(0);
        task.setStatus("ENABLED");
        task.setNextTriggerTime(LocalDateTime.of(2026, 8, 3, 5, 0));
        task.setVersion(7);
        task.setLockOwner("job-node");
        task.setLockUntil(LocalDateTime.of(2026, 8, 3, 5, 5));
        return task;
    }

    private JobTaskSaveRequest systemTaskRequest() {
        JobTaskSaveRequest request = new JobTaskSaveRequest();
        request.setJobCode("EXCHANGE_RATE_VOLATILITY_MONITOR");
        request.setJobName("汇率波动监控");
        request.setJobGroup("exchange");
        request.setHandlerCode("exchangeRateVolatilityMonitorJob");
        request.setSchedulerMode("DISTRIBUTED");
        request.setTriggerMode("CRON");
        request.setMisfireStrategy("FIRE_ONCE_NOW");
        request.setTimeoutSeconds(300);
        request.setRetryCount(2);
        request.setRetryIntervalSeconds(60);
        request.setAllowConcurrent(0);
        request.setStatus("ENABLED");
        request.setOperator("operator");
        return request;
    }

    private JobTaskSaveRequest operationalWorkItemSystemTaskRequest() {
        JobTaskSaveRequest request = systemTaskRequest();
        request.setJobCode("OPERATIONAL_WORK_ITEM_SYNC");
        request.setJobName("统一运营待办同步");
        request.setJobGroup("operations");
        request.setHandlerCode("operationalWorkItemSync");
        return request;
    }

    private JobTaskSaveRequest dataExportDispatchSystemTaskRequest() {
        JobTaskSaveRequest request = systemTaskRequest();
        request.setJobCode("DATA_EXPORT_TASK_DISPATCH");
        request.setJobName("异步导出任务调度");
        request.setJobGroup("data");
        request.setHandlerCode("dataExportTaskDispatch");
        return request;
    }

    /**
     * 普通任务与支付能力任务一样按抢占代次续租，同节点的新执行不能被过期代次释放。
     */
    @Test
    void ordinaryJobMustAdvanceLeaseEpoch() {
        var mapper = mock(SysJobTaskMapper.class);
        var service = new JobTaskServiceImpl(mapper, mock(JobTaskTimingService.class), mock(JobHandlerRegistry.class));
        SysJobTaskDO job = task(14L);
        job.setHandlerCode("merchantNotificationRetry");
        job.setLeaseEpoch(6L);
        job.setTimeoutSeconds(30);
        job.setVersion(7);
        when(mapper.acquireFencedLock(eq(14L), eq("node"), any(), eq(7))).thenReturn(1, 0);
        assertThat(service.tryAcquireLock(job, "node", LocalDateTime.now())).isTrue();
        assertThat(job.getLeaseEpoch()).isEqualTo(7L);
        assertThat(service.tryAcquireLock(job, "node", LocalDateTime.now())).isFalse();
        assertThat(job.getLeaseEpoch()).isEqualTo(7L);
        assertThat(service.finishFencedRun(14L, "node", 6L, JobRunStatusEnum.FAILED)).isFalse();
        verify(mapper).finishFencedRun(14L, "node", 6L, "FAILED");
    }
}
