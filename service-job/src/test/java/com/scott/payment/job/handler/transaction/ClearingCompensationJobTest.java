package com.scott.payment.job.handler.transaction;

import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.job.executor.JobExecuteContext;
import com.scott.payment.component.job.model.JobExecuteResult;
import com.scott.payment.job.client.clearing.ClearingInternalClient;
import com.scott.payment.job.client.clearing.dto.ClearingCompensationClientDTOs.Request;
import com.scott.payment.job.client.clearing.dto.ClearingCompensationClientDTOs.Response;
import com.scott.payment.job.dto.transaction.ClearingCompensationRequest;
import com.scott.payment.job.entity.SysJobTaskDO;
import com.scott.payment.job.mapper.SysJobRunLogMapper;
import com.scott.payment.job.mapper.SysJobTaskMapper;
import com.scott.payment.job.client.clearing.dto.ClearingCompensationClientDTOs.Record;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证清分补偿任务只负责编排远程游标分页、总量聚合和单次页数上限
 */
class ClearingCompensationJobTest {

    private final SysJobRunLogMapper runs = mock(SysJobRunLogMapper.class);
    private final SysJobTaskMapper tasks = mock(SysJobTaskMapper.class);
    private final SysJobTaskDO state = new SysJobTaskDO();

    private JobExecuteContext running() {
        JobExecuteContext context = new JobExecuteContext();
        context.setJobId(10L);
        context.setExecutorNode("node");
        context.setRunId("run");
        state.setCheckpointVersion(0L);
        state.setHandlerCode(ClearingCompensationJob.HANDLER_CODE);
        when(runs.findRunningLease("run", 10L, "node")).thenReturn(3L);
        when(tasks.findFencedTask(10L, "node", 3L)).thenReturn(state);
        when(tasks.advanceClearingCheckpoint(eq(10L), eq("node"), eq(3L), anyLong(), anyString(), eq("run")))
                .thenAnswer(call -> {
                    assertThat((Long) call.getArgument(3)).isEqualTo(state.getCheckpointVersion());
                    state.setCheckpointJson(call.getArgument(4));
                    state.setCheckpointVersion(state.getCheckpointVersion() + 1);
                    return 1;
                });
        return context;
    }

    @Test
    void springShouldSelectProductionConstructor() {
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ClearingInternalClient.class, () -> client);
            context.registerBean(SysJobTaskMapper.class, () -> tasks);
            context.registerBean(SysJobRunLogMapper.class, () -> runs);
            context.registerBean(ClearingCompensationJob.class);
            context.refresh();

            assertThat(context.getBean(ClearingCompensationJob.class)).isNotNull();
        }
    }

    @Test
    void executeShouldFollowCursorAndAggregateBoundedPages() {
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        Clock clock = Clock.fixed(Instant.parse("2026-08-26T06:00:00Z"), ZoneOffset.UTC);
        ClearingCompensationJob job = new ClearingCompensationJob(client, runs, tasks, clock);
        Response first = response(200, 10, 190, true, LocalDateTime.of(2026, 8, 26, 13, 50), 200L);
        Response second = response(25, 2, 23, false, null, null);
        when(client.scan(any())).thenReturn(first, second);

        ClearingCompensationRequest input = new ClearingCompensationRequest();
        input.setMode("SHADOW_WRITE");
        input.setBeginTime(LocalDateTime.of(2026, 8, 26, 13, 30));
        input.setEndTime(LocalDateTime.of(2026, 8, 26, 14, 0));
        input.setLimit(200);
        input.setMaxPages(2);
        JobExecuteContext context = running();
        context.setParamsJson(JsonUtils.toJsonString(input));

        JobExecuteResult result = job.execute(context);

        ArgumentCaptor<Request> captor = ArgumentCaptor.forClass(Request.class);
        verify(client, org.mockito.Mockito.times(2)).scan(captor.capture());
        List<Request> requests = captor.getAllValues();
        assertThat(requests.get(0).getCursorId()).isNull();
        assertThat(requests.get(1).getCursorId()).isEqualTo(200L);
        assertThat(requests.get(1).getCursorTransactionDateTime())
                .isEqualTo(LocalDateTime.of(2026, 8, 26, 13, 50));
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.getMode()).isEqualTo("SHADOW_WRITE");
            assertThat(request.getLimit()).isEqualTo(200);
        });
        assertThat(result.isSuccess()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result.getData();
        assertThat(data)
                .containsEntry("pages", 2)
                .containsEntry("scanned", 225)
                .containsEntry("writes", 12)
                .containsEntry("skipped", 213)
                .containsEntry("truncated", false);
    }

    @Test
    void executeShouldStopAtConfiguredPageLimitAndReturnContinuationCursor() {
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        ClearingCompensationJob job = new ClearingCompensationJob(
                client, runs, tasks, Clock.fixed(Instant.parse("2026-08-26T06:00:00Z"), ZoneOffset.UTC));
        LocalDateTime cursorTime = LocalDateTime.of(2026, 8, 26, 13, 55);
        when(client.scan(any())).thenReturn(response(1000, 0, 0, true, cursorTime, 1000L));
        ClearingCompensationRequest input = new ClearingCompensationRequest();
        input.setBeginTime(LocalDateTime.of(2026, 8, 26, 13, 30));
        input.setEndTime(LocalDateTime.of(2026, 8, 26, 14, 0));
        input.setMaxPages(1);
        input.setLimit(1000);
        JobExecuteContext context = running();
        context.setParamsJson(JsonUtils.toJsonString(input));

        JobExecuteResult result = job.execute(context);

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result.getData();
        assertThat(data)
                .containsEntry("truncated", true)
                .containsEntry("nextCursorTransactionDateTime", cursorTime)
                .containsEntry("nextCursorId", 1000L);
    }

    private Response response(int scanned, int writes, int skipped, boolean hasMore,
                              LocalDateTime cursorTime, Long cursorId) {
        Response response = new Response();
        response.setMode(writes == 0 ? "DRY_RUN" : "SHADOW_WRITE");
        response.setRecords(java.util.stream.IntStream.range(0, scanned).mapToObj(i -> {
            Record record = new Record();
            if (writes == 0) {
                record.setResult("DRY_RUN");
            } else {
                record.setResult(i < writes ? "RETRY_SCHEDULED" : "SKIPPED_STALE");
            }
            return record;
        }).toList());
        response.setScannedCount(scanned);
        response.setWriteCount(writes);
        response.setSkippedCount(skipped);
        response.setHasMore(hasMore);
        response.setNextCursorTransactionDateTime(cursorTime);
        response.setNextCursorId(cursorId);
        return response;
    }

    @Test
    void resumeAcrossRestartKeepsOriginalQuarterAndSameTimestampId() {
        JobExecuteContext context = running();
        context.setParamsJson("{\"limit\":1,\"maxPages\":1}");
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        LocalDateTime cursor = LocalDateTime.of(2026, 12, 31, 23, 58, 0, 123_000_000);
        when(client.scan(any())).thenReturn(response(1, 0, 0, true, cursor, 100L),
                response(1, 0, 0, true, cursor, 101L), response(0, 0, 0, false, null, null));
        assertThat(at(client, "2026-12-31T15:59:00Z").execute(context).getErrorCode())
                .isEqualTo("CLEARING_SCAN_TRUNCATED");
        assertThat(at(client, "2026-12-31T16:02:00Z").execute(context).isSuccess()).isFalse();
        assertThat(at(client, "2026-12-31T16:04:00Z").execute(context).isSuccess()).isTrue();
        ArgumentCaptor<Request> pages = ArgumentCaptor.forClass(Request.class);
        verify(client, org.mockito.Mockito.times(3)).scan(pages.capture());
        assertThat(pages.getAllValues()).extracting(Request::getCursorId).containsExactly(null, 100L, 101L);
        assertThat(pages.getAllValues().get(2).getCursorTransactionDateTime()).isEqualTo(cursor);
        assertThat(pages.getAllValues()).extracting(Request::getEndTime)
                .containsOnly(LocalDateTime.of(2026, 12, 31, 23, 59));
        assertThat(state.getCheckpointJson()).isEqualTo("{}");
    }

    @Test
    void failedSecondPageAndNonAdvancingReplyKeepLastConfirmedCursor() {
        JobExecuteContext context = running();
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        LocalDateTime time = LocalDateTime.of(2026, 8, 26, 13, 58);
        Response page = response(1, 0, 0, true, time, 5L);
        when(client.scan(any())).thenReturn(page).thenThrow(new IllegalStateException("timeout")).thenReturn(page);
        ClearingCompensationJob job = at(client, "2026-08-26T06:00:00Z");
        assertThatThrownBy(() -> job.execute(context)).hasMessage("timeout");
        String saved = state.getCheckpointJson();
        assertThatThrownBy(() -> job.execute(context)).hasMessageContaining("cursor");
        assertThat(state.getCheckpointJson()).isEqualTo(saved);
        assertThat(state.getCheckpointVersion()).isEqualTo(2L);
    }

    @Test
    void partialFailureCannotReportSuccessOrAdvanceAfterLeaseLoss() {
        JobExecuteContext context = running();
        context.setParamsJson("{\"mode\":\"SHADOW_WRITE\"}");
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        Response page = response(2, 1, 0, false, null, null);
        page.getRecords().get(1).setResult("RECOVERY_CONFLICT");
        when(client.scan(any())).thenReturn(page);
        ClearingCompensationJob job = at(client, "2026-08-26T06:00:00Z");
        assertThat(job.execute(context).getErrorCode()).isEqualTo("CLEARING_RECOVERY_CONFLICT");
        org.mockito.Mockito.doReturn(0).when(tasks)
                .advanceClearingCheckpoint(eq(10L), eq("node"), eq(3L), eq(3L), anyString(), eq("run"));
        assertThatThrownBy(() -> job.execute(context)).hasMessageContaining("ownership");
        assertThat(state.getCheckpointVersion()).isEqualTo(3L);
        assertThat(state.getCheckpointJson()).isNotEqualTo("{}");
    }

    private ClearingCompensationJob at(ClearingInternalClient client, String instant) {
        return new ClearingCompensationJob(client, runs, tasks, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    void manualCursorRequiresFixedQuarterAndCannotChangeScheduleProgress() {
        JobExecuteContext context = running();
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        var job = at(client, "2026-08-26T06:00:00Z");
        LocalDateTime cursor = LocalDateTime.of(2026, 8, 26, 13, 55);
        context.setParamsJson("{\"maxPages\":1}");
        when(client.scan(any())).thenReturn(response(1, 0, 0, true, cursor, 7L),
                response(0, 0, 0, false, null, null), response(0, 0, 0, false, null, null));
        assertThat(job.execute(context).isSuccess()).isFalse();
        var input = new ClearingCompensationRequest();
        input.setCursorId(15L);
        context.setParamsJson(JsonUtils.toJsonString(input));
        assertThatThrownBy(() -> job.execute(context)).hasMessageContaining("manual cursor");
        input.setBeginTime(cursor.minusHours(1));
        input.setEndTime(cursor.plusMinutes(1));
        input.setCursorTransactionDateTime(cursor);
        context.setParamsJson(JsonUtils.toJsonString(input));
        assertThat(job.execute(context).isSuccess()).isTrue();
        context.setParamsJson(null);
        assertThat(job.execute(context).isSuccess()).isTrue();
        ArgumentCaptor<Request> pages = ArgumentCaptor.forClass(Request.class);
        verify(client, org.mockito.Mockito.times(3)).scan(pages.capture());
        assertThat(pages.getAllValues()).extracting(Request::getCursorId).containsExactly(null, 15L, 7L);
        assertThat(pages.getValue().getBeginTime()).isEqualTo(cursor.minusMinutes(10));
    }

    @Test
    void unknownResultAndIncorrectCountsCannotDiscardWindow() {
        JobExecuteContext context = running();
        context.setParamsJson("{\"mode\":\"SHADOW_WRITE\"}");
        ClearingInternalClient client = mock(ClearingInternalClient.class);
        Response page = response(1, 1, 0, false, null, null);
        page.getRecords().get(0).setResult("UNKNOWN");
        when(client.scan(any())).thenReturn(page);
        var job = at(client, "2026-08-26T06:00:00Z");
        assertThatThrownBy(() -> job.execute(context)).hasMessageContaining("unknown clearing result");
        String previous = state.getCheckpointJson();
        page.getRecords().get(0).setResult("SKIPPED_STALE");
        assertThatThrownBy(() -> job.execute(context)).hasMessageContaining("invalid clearing counts");
        assertThat(state.getCheckpointJson()).isEqualTo(previous);
        assertThat(state.getCheckpointVersion()).isEqualTo(1L);
    }
}
