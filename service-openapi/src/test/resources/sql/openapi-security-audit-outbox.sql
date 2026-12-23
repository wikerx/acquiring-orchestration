-- 与主库 Outbox 结构一致，只在隔离 MySQL 验证安全拦截审计落库。
CREATE TABLE IF NOT EXISTS `sys_mq_outbox` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `event_id` varchar(64) NOT NULL COMMENT '消息唯一编号',
  `topic` varchar(128) NOT NULL COMMENT '消息队列主题',
  `tag` varchar(128) DEFAULT NULL COMMENT '消息队列标签',
  `producer_service` varchar(64) NOT NULL COMMENT '生产服务编码',
  `trace_id` varchar(64) DEFAULT NULL COMMENT '链路追踪号',
  `payload_json` mediumtext NOT NULL COMMENT '已脱敏消息JSON快照',
  `event_status` varchar(16) NOT NULL DEFAULT 'INIT' COMMENT '消息发件箱状态：初始、处理中、等待重试、已发送或已关闭',
  `retry_count` int NOT NULL DEFAULT '0' COMMENT '已失败重试次数',
  `max_retry_count` int NOT NULL DEFAULT '8' COMMENT '最大失败重试次数',
  `next_retry_time` datetime(3) DEFAULT NULL COMMENT '下次允许重试时间',
  `processing_started_time` datetime(3) DEFAULT NULL COMMENT '本次投递抢占时间',
  `sent_time` datetime(3) DEFAULT NULL COMMENT '投递成功时间',
  `failure_reason` varchar(512) DEFAULT NULL COMMENT '最近失败原因摘要',
  `version` int NOT NULL DEFAULT '0' COMMENT 'CAS版本号',
  `create_time` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  `update_time` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sys_mq_outbox_event` (`event_id`),
  KEY `idx_sys_mq_outbox_due` (`producer_service`,`event_status`,`next_retry_time`,`create_time`,`id`),
  KEY `idx_sys_mq_outbox_processing` (`producer_service`,`event_status`,`processing_started_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='非交易可靠MQ本地消息表';
