-- =============================================================================
-- 缺失索引回填（2026-11-07）
--
-- 来源：docs/reports 现状分析「性能维度」实测复核 + data/sqls/flyway/INDEX_ANALYSIS.md
-- 范围：
--   1) 24 张含 tenant_id 列但无任何 tenant_id 索引的表 —— 多租户隔离拦截器注入
--      tenant_id 条件后仍需顺序扫描，随数据量线性退化；统一补 (tenant_id, is_deleted) 复合索引。
--   2) 3 条声明式外键列无索引 —— 级联删除/更新时子表需全表扫描定位引用行。
--   3) 14 条高频查询列无索引 —— 依据现存 Mapper XML / RepositoryImpl 的 WHERE 条件逐条标注。
-- 执行方式：人工按版本号升序执行。
-- 注意：PostgreSQL 的 CONCURRENTLY 不支持在事务块内执行；若迁移工具开启事务需去掉该关键字。
--       低峰期执行以避免长锁与 WAL 峰值。
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. tenant_id + is_deleted 复合索引（24 张表）
--    对应：TenantIsolationInterceptor 自动注入的 WHERE tenant_id = ? AND is_deleted = 0
-- -----------------------------------------------------------------------------
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_agt_dag_workflow_tenant_is_deleted
    ON ydsz_agt_dag_workflow (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_agt_user_profile_tenant_is_deleted
    ON ydsz_agt_user_profile (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_comm_outbox_archive_tenant_is_deleted
    ON ydsz_comm_outbox_archive (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_comm_search_dead_letter_tenant_is_deleted
    ON ydsz_comm_search_dead_letter (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_column_meta_tenant_is_deleted
    ON ydsz_gen_column_meta (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_history_tenant_is_deleted
    ON ydsz_gen_history (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_history_file_tenant_is_deleted
    ON ydsz_gen_history_file (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_table_meta_tenant_is_deleted
    ON ydsz_gen_table_meta (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_template_tenant_is_deleted
    ON ydsz_gen_template (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_template_group_tenant_is_deleted
    ON ydsz_gen_template_group (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_idm_account_login_history_tenant_is_deleted
    ON ydsz_idm_account_login_history (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_idm_account_password_history_tenant_is_deleted
    ON ydsz_idm_account_password_history (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_alert_dispatch_tenant_is_deleted
    ON ydsz_job_alert_dispatch (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_dag_context_tenant_is_deleted
    ON ydsz_job_dag_context (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_daily_stats_tenant_is_deleted
    ON ydsz_job_daily_stats (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_event_store_tenant_is_deleted
    ON ydsz_job_event_store (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_history_tenant_is_deleted
    ON ydsz_job_history (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_log_tenant_is_deleted
    ON ydsz_job_log (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_log_content_tenant_is_deleted
    ON ydsz_job_log_content (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_outbox_tenant_is_deleted
    ON ydsz_job_outbox (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_webhook_retry_tenant_is_deleted
    ON ydsz_job_webhook_retry (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_msg_trace_tenant_is_deleted
    ON ydsz_msg_trace (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_rule_execution_trace_tenant_is_deleted
    ON ydsz_rule_execution_trace (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_rule_version_history_tenant_is_deleted
    ON ydsz_rule_version_history (tenant_id, is_deleted);

-- -----------------------------------------------------------------------------
-- 2. 声明式外键列索引（3 条）
--    对应：FOREIGN KEY 级联删除/更新时按子表外键列反查引用行的路径
-- -----------------------------------------------------------------------------
-- fk_ydsz_gen_history_datasource
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_history_datasource_id
    ON ydsz_gen_history (datasource_id);
-- fk_ydsz_gen_history_template_group
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_gen_history_template_group_id
    ON ydsz_gen_history (template_group_id);
-- fk_flow_his_instance_definition_id
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_his_instance_definition_id
    ON ydsz_flow_his_instance (definition_id);

-- -----------------------------------------------------------------------------
-- 3. 高频查询列索引（14 条，逐条附依据）
-- -----------------------------------------------------------------------------
-- 3.1 FlowHisTaskMapper：selectCompletedAssigneeIds / selectApproverEfficiency / selectApprovalTrend
--     均含 task_status 过滤与 finish_at 排序
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_his_task_task_status
    ON ydsz_flow_his_task (tenant_id, task_status, finish_at);
-- 3.2 FlowHisTaskMapper：selectDoneByAssignee / selectDonePage 等 14 处 WHERE 含 status
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_his_task_tenant_status
    ON ydsz_flow_his_task (tenant_id, status, is_deleted);
-- 3.3 FlowCcMapper：countCcUnreadByUser / countUnread / markAllRead
--     残余过滤 read_status（cc_user_id 之后）
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_cc_user_read
    ON ydsz_flow_cc (tenant_id, cc_user_id, is_deleted, read_status);
-- 3.4 TrashItemMapper：findActiveTrash / countActiveTrash / findExpiredItems（清理任务）
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_file_trash_item_created_by
    ON ydsz_file_trash_item (created_by, is_deleted, status);
-- 3.5 SearchIndexMapper：searchPage / searchAdvanced 固定 is_deleted = 0 AND created_by = ?
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_file_search_index_created_by
    ON ydsz_file_search_index (created_by, is_deleted, created_at);
-- 3.6 FlowNodeMapper：selectByDefinitionId / selectStartNode / selectEndNodes
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_node_def_status
    ON ydsz_flow_node (definition_id, node_type, status);
-- 3.7 FlowDefinitionMapper：selectPublished / deactivateByFlowCode
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_definition_pub
    ON ydsz_flow_definition (flow_code, is_publish, is_deleted);
-- 3.8 FlowUserMapper：selectUnprocessedByInstanceAndNode / selectTaskIdsByUser
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_user_proc
    ON ydsz_flow_user (tenant_id, instance_id, node_code, processed);
-- 3.9 FlowTemplateMapper：selectByTemplateCode / selectByCategory
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_template_latest
    ON ydsz_flow_template (tenant_id, is_deleted, is_latest, category);
-- 3.10 MsgLogRepositoryImpl.buildWrapper:232 可选过滤 message_group
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_msg_log_message_group
    ON ydsz_msg_log (message_group, created_at);
-- 3.11 JobMapper.selectDueJobsInWindow：调度热路径残余 schedule_type
--      （现仅由 status/is_deleted/next_fire_time 近似覆盖）
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_job_main_schedule
    ON ydsz_job_main (schedule_type, next_fire_time);
-- 3.12 FlowSkipMapper：selectByDefinitionId / selectByNextNode
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ydsz_flow_skip_def_status
    ON ydsz_flow_skip (definition_id, status, is_deleted);

-- -----------------------------------------------------------------------------
-- 未纳入本批次（分区表限制）：
--   ydsz_flow_audit_log 为按月分区表，CONCURRENTLY 不能用于分区父表；
--   如需为 task_id / target_id 建索引，请在子分区上单独非并发创建。
-- -----------------------------------------------------------------------------
