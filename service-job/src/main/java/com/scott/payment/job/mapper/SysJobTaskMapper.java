package com.scott.payment.job.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.job.entity.SysJobTaskDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 系统调度任务数据访问接口。
 */
public interface SysJobTaskMapper extends BaseMapper<SysJobTaskDO> {

    /**
     * 查询到期待执行任务。
     *
     * @param triggerTime 当前时间
     * @param limit       最多返回条数
     * @return 待执行任务列表
     */
    @Select("""
            SELECT *
            FROM sys_job_task
            WHERE deleted = 0
              AND status = 'ENABLED'
              AND cron_expression IS NOT NULL
              AND cron_expression <> ''
              AND next_trigger_time IS NOT NULL
              AND next_trigger_time <= #{triggerTime}
              AND (lock_until IS NULL OR lock_until < #{triggerTime})
            ORDER BY next_trigger_time ASC, id ASC
            LIMIT #{limit}
            """)
    List<SysJobTaskDO> selectDueTasks(@Param("triggerTime") LocalDateTime triggerTime,
                                      @Param("limit") int limit);

    /**
     * 抢占任务锁。
     *
     * @param taskId     任务主键
     * @param nodeId     节点标识
     * @param lockUntil  锁过期时间
     * @param version    当前版本号
     * @return 影响行数，1 表示抢占成功
     */
    @Update("""
            UPDATE sys_job_task
            SET lock_owner = #{nodeId},
                lock_until = #{lockUntil},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{taskId}
              AND deleted = 0
              AND status = 'ENABLED'
              AND (lock_until IS NULL OR lock_until < NOW())
              AND version = #{version}
            """)
    int acquireLock(@Param("taskId") Long taskId,
                    @Param("nodeId") String nodeId,
                    @Param("lockUntil") LocalDateTime lockUntil,
                    @Param("version") Integer version);

    /**
     * 按调度条件取得任务租约，并推进栅栏版本拒绝旧执行者写入。
     */
    @Update("""
            UPDATE sys_job_task
            SET lock_owner = #{nodeId}, lock_until = #{lockUntil},
                lease_epoch = lease_epoch + 1, version = version + 1, update_time = NOW()
            WHERE id = #{taskId} AND deleted = 0 AND status = 'ENABLED'
              AND (lock_until IS NULL OR lock_until < NOW())
              AND version = #{version}
            """)
    int acquireFencedLock(@Param("taskId") Long taskId,
                          @Param("nodeId") String nodeId,
                          @Param("lockUntil") LocalDateTime lockUntil,
                          @Param("version") Integer version);

    /**
     * 仅在当前运行编号和栅栏版本匹配时延长任务租约。
     */
    @Update("""
            UPDATE sys_job_task
            SET lock_until = GREATEST(lock_until, #{lockUntil}), version = version + 1, update_time = NOW()
            WHERE id = #{taskId} AND deleted = 0 AND status = 'ENABLED'
              AND lock_owner = #{nodeId} AND lease_epoch = #{epoch} AND lock_until > NOW()
            """)
    int renewFencedLock(@Param("taskId") Long taskId,
                        @Param("nodeId") String nodeId,
                        @Param("epoch") Long epoch,
                        @Param("lockUntil") LocalDateTime lockUntil);

    /**
     * 只写调度元数据。任务已重新配置时保留新的计划时间。
     */
    @Update("""
            UPDATE sys_job_task
            SET last_trigger_time = #{lastTriggerTime},
                next_trigger_time = CASE WHEN next_trigger_time = #{scheduledAt}
                                         THEN #{nextTriggerTime} ELSE next_trigger_time END,
                update_time = NOW()
            WHERE id = #{taskId} AND deleted = 0 AND status = 'ENABLED'
            """)
    int markScheduled(@Param("taskId") Long taskId,
                      @Param("scheduledAt") LocalDateTime scheduledAt,
                      @Param("lastTriggerTime") LocalDateTime lastTriggerTime,
                      @Param("nextTriggerTime") LocalDateTime nextTriggerTime);

    /**
     * 使用租约栅栏条件更新计划触发时间。任务已重新配置时保留新的计划时间。
     */
    @Update("""
            UPDATE sys_job_task
            SET last_trigger_time = #{lastTriggerTime},
                next_trigger_time = CASE WHEN next_trigger_time = #{scheduledAt}
                                         THEN #{nextTriggerTime} ELSE next_trigger_time END,
                version = version + 1, update_time = NOW()
            WHERE id = #{taskId} AND deleted = 0 AND status = 'ENABLED'
              AND lock_owner = #{nodeId} AND lease_epoch = #{epoch} AND lock_until > NOW()
            """)
    int markFencedScheduled(@Param("taskId") Long taskId,
                            @Param("nodeId") String nodeId,
                            @Param("epoch") Long epoch,
                            @Param("scheduledAt") LocalDateTime scheduledAt,
                            @Param("lastTriggerTime") LocalDateTime lastTriggerTime,
                            @Param("nextTriggerTime") LocalDateTime nextTriggerTime);

    /**
     * 仅让持有当前栅栏的执行者写入新的扫描检查点。
     */
    @Update("""
            UPDATE sys_job_task
            SET checkpoint_json = #{checkpointJson}, checkpoint_version = checkpoint_version + 1, update_time = NOW()
            WHERE id = #{taskId} AND deleted = 0 AND status = 'ENABLED'
              AND lock_owner = #{nodeId} AND lease_epoch = #{epoch} AND lock_until > NOW()
              AND checkpoint_version = #{expectedVersion}
            """)
    int advanceFencedCheckpoint(@Param("taskId") Long taskId,
                                @Param("nodeId") String nodeId,
                                @Param("epoch") Long epoch,
                                @Param("expectedVersion") Long expectedVersion,
                                @Param("checkpointJson") String checkpointJson);

    /**
     * 以当前执行归属和栅栏版本读取任务状态。
     */
    @Select("""
            SELECT * FROM sys_job_task
            WHERE id = #{taskId} AND deleted = 0 AND status = 'ENABLED'
              AND lock_owner = #{nodeId} AND lease_epoch = #{epoch} AND lock_until > NOW()
            """)
    SysJobTaskDO findFencedTask(@Param("taskId") Long taskId,
                               @Param("nodeId") String nodeId,
                               @Param("epoch") Long epoch);

    /**
     * 按当前栅栏条件写回执行结果并解除任务占用。
     */
    @Update("""
            UPDATE sys_job_task
            SET last_run_status = #{lastRunStatus}, lock_owner = NULL, lock_until = NULL,
                version = version + 1, update_time = NOW()
            WHERE id = #{taskId} AND deleted = 0
              AND lock_owner = #{nodeId} AND lease_epoch = #{epoch} AND lock_until > NOW()
            """)
    int finishFencedRun(@Param("taskId") Long taskId,
                        @Param("nodeId") String nodeId,
                        @Param("epoch") Long epoch,
                        @Param("lastRunStatus") String lastRunStatus);

    /**
     * 更新锁续期时间。
     *
     * @param taskId    任务主键
     * @param nodeId    当前节点
     * @param lockUntil 新锁过期时间
     * @return 影响行数
     */
    @Update("""
            UPDATE sys_job_task
            SET lock_until = #{lockUntil},
                update_time = NOW()
            WHERE id = #{taskId}
              AND lock_owner = #{nodeId}
            """)
    int extendLock(@Param("taskId") Long taskId,
                   @Param("nodeId") String nodeId,
                   @Param("lockUntil") LocalDateTime lockUntil);

    /**
     * 按版本更新可编辑定义和计算出的触发时间，保留状态、运行历史与租约。
     */
    @Update("""
            UPDATE sys_job_task
            SET job_code = #{task.jobCode},
                job_name = #{task.jobName},
                job_group = #{task.jobGroup},
                handler_code = #{task.handlerCode},
                cron_expression = #{task.cronExpression},
                scheduler_mode = #{task.schedulerMode},
                trigger_mode = #{task.triggerMode},
                execute_mode = #{task.executeMode},
                route_strategy = #{task.routeStrategy},
                misfire_strategy = #{task.misfireStrategy},
                timeout_seconds = #{task.timeoutSeconds},
                retry_count = #{task.retryCount},
                retry_interval_seconds = #{task.retryIntervalSeconds},
                allow_concurrent = #{task.allowConcurrent},
                params = #{task.params},
                description = #{task.description},
                next_trigger_time = #{task.nextTriggerTime},
                update_by = #{task.updateBy},
                update_time = #{task.updateTime},
                version = version + 1
            WHERE id = #{task.id} AND deleted = 0 AND version = #{task.version}
            """)
    int updateDefinition(@Param("task") SysJobTaskDO task);

    /**
     * 按版本更新任务启停状态和下一触发时间。禁用时显式将 next_trigger_time 写为 NULL。
     *
     * @param taskId 任务主键
     * @param version 读取当前任务配置时的版本
     * @param status 目标状态
     * @param nextTriggerTime 下一触发时间，禁用时为空
     * @param operator 操作人
     * @param now 更新时间
     * @return 影响行数
     */
    @Update("""
            UPDATE sys_job_task
            SET status = #{status},
                next_trigger_time = #{nextTriggerTime},
                update_by = #{operator},
                update_time = #{now},
                version = version + 1
            WHERE id = #{taskId}
              AND deleted = 0
              AND version = #{version}
            """)
    int updateStatus(@Param("taskId") Long taskId,
                     @Param("version") Integer version,
                     @Param("status") String status,
                     @Param("nextTriggerTime") LocalDateTime nextTriggerTime,
                     @Param("operator") String operator,
                     @Param("now") LocalDateTime now);

    /**
     * 仅由当前锁持有节点写入运行终态并显式释放租约。
     *
     * @param taskId 任务主键
     * @param nodeId 当前锁持有节点
     * @param lastRunStatus 最终运行状态
     * @param now 完成时间
     * @return 1 表示终态和锁已更新，0 表示锁已转移或任务不存在
     */
    @Update("""
            UPDATE sys_job_task
            SET last_run_status = #{lastRunStatus},
                lock_owner = NULL,
                lock_until = NULL,
                version = version + 1,
                update_time = #{now}
            WHERE id = #{taskId}
              AND deleted = 0
              AND lock_owner = #{nodeId}
            """)
    int finishTaskRun(@Param("taskId") Long taskId,
                      @Param("nodeId") String nodeId,
                      @Param("lastRunStatus") String lastRunStatus,
                      @Param("now") LocalDateTime now);

    /** 同一 SQL 同时校验运行日志、租约和版本，防止超时与保存分页位置之间的竞态。 */
    @Update("""
            UPDATE sys_job_task
            SET checkpoint_json = #{checkpointJson}, checkpoint_version = checkpoint_version + 1, update_time = NOW()
            WHERE id = #{taskId} AND deleted = 0 AND status = 'ENABLED'
              AND lock_owner = #{nodeId} AND lease_epoch = #{epoch} AND lock_until > NOW()
              AND handler_code = 'clearingCompensation' AND checkpoint_version = #{expectedVersion}
              AND EXISTS (SELECT 1 FROM sys_job_run_log
                          WHERE job_id = #{taskId} AND run_id = #{runId} AND executor_node = #{nodeId}
                            AND lease_epoch = #{epoch} AND run_status = 'RUNNING')
            """)
    int advanceClearingCheckpoint(@Param("taskId") Long taskId,
                                  @Param("nodeId") String nodeId,
                                  @Param("epoch") long epoch,
                                  @Param("expectedVersion") long expectedVersion,
                                  @Param("checkpointJson") String checkpointJson,
                                  @Param("runId") String runId);
}
