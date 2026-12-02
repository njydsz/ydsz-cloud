-- =============================================================================
-- V26.12.01 索引补齐（P0-4 数据库加固）
-- =============================================================================
-- 背景：索引覆盖分析（bootstrap + 全部 flyway 增量）发现：
--   * 28 张含 tenant_id 的表没有任何包含 tenant_id 的索引；
--   * 37 张含 is_deleted 的表没有任何包含 is_deleted 的索引；
--   * 133 张含 created_at 的表没有 created_at 索引（本脚本只补高频时序表）。
-- 策略：
--   1) tenant_id 与 is_deleted 同时缺失 -> 建 (tenant_id, is_deleted) 复合索引；
--   2) 仅缺其一 -> 建单列索引；
--   3) HOT_CREATED 高频时序表缺 created_at -> 建 (tenant_id, created_at) 或 (created_at)。
-- 全部使用 CREATE INDEX CONCURRENTLY IF NOT EXISTS：
--   * 不锁表，可在生产低峰直接执行；IF NOT EXISTS 保证可重复执行。
--   * CONCURRENTLY 不能在显式事务块中运行：请逐条执行或使用 psql 自动提交模式。
-- 门禁：data/scripts/check-sql-migrations.py 扫描通过（无 DROP/TRUNCATE/危险 DELETE）。
-- =============================================================================

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_async_task_is_deleted" ON "public"."ydsz_agt_async_task" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_dag_workflow_tenant_deleted" ON "public"."ydsz_agt_dag_workflow" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_document_chunk_is_deleted" ON "public"."ydsz_agt_document_chunk" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_prompt_version_is_deleted" ON "public"."ydsz_agt_prompt_version" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_trace_tenant_created" ON "public"."ydsz_agt_trace" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_trace_step_is_deleted" ON "public"."ydsz_agt_trace_step" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_user_profile_tenant_deleted" ON "public"."ydsz_agt_user_profile" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_comm_audit_log_is_deleted" ON "public"."ydsz_comm_audit_log" USING btree (is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_comm_audit_log_tenant_created" ON "public"."ydsz_comm_audit_log" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_comm_outbox_is_deleted" ON "public"."ydsz_comm_outbox" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_comm_search_dead_letter_tenant_deleted" ON "public"."ydsz_comm_search_dead_letter" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_comm_search_index_partitioned_tenant_deleted" ON "public"."ydsz_comm_search_index_partitioned" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_file_file_node_tenant_created" ON "public"."ydsz_file_file_node" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_flow_archive_cursor_is_deleted" ON "public"."ydsz_flow_archive_cursor" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_flow_audit_log_tenant_created" ON "public"."ydsz_flow_audit_log" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_flow_his_instance_tenant_created" ON "public"."ydsz_flow_his_instance" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_flow_his_task_tenant_created" ON "public"."ydsz_flow_his_task" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_flow_idempotent_is_deleted" ON "public"."ydsz_flow_idempotent" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_gen_column_meta_tenant_deleted" ON "public"."ydsz_gen_column_meta" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_gen_datasource_is_deleted" ON "public"."ydsz_gen_datasource" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_gen_history_tenant_deleted" ON "public"."ydsz_gen_history" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_gen_history_file_tenant_deleted" ON "public"."ydsz_gen_history_file" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_gen_table_meta_tenant_deleted" ON "public"."ydsz_gen_table_meta" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_gen_template_tenant_deleted" ON "public"."ydsz_gen_template" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_gen_template_group_tenant_deleted" ON "public"."ydsz_gen_template_group" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_idm_account_login_history_tenant_deleted" ON "public"."ydsz_idm_account_login_history" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_idm_account_password_history_tenant_deleted" ON "public"."ydsz_idm_account_password_history" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_idm_auth_policy_is_deleted" ON "public"."ydsz_idm_auth_policy" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_alert_dispatch_tenant_deleted" ON "public"."ydsz_job_alert_dispatch" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_dag_context_tenant_deleted" ON "public"."ydsz_job_dag_context" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_daily_stats_tenant_deleted" ON "public"."ydsz_job_daily_stats" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_event_store_tenant_deleted" ON "public"."ydsz_job_event_store" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_history_tenant_deleted" ON "public"."ydsz_job_history" USING btree (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_history_tenant_created" ON "public"."ydsz_job_history" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_log_tenant_deleted" ON "public"."ydsz_job_log" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_log_content_tenant_deleted" ON "public"."ydsz_job_log_content" USING btree (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_log_content_tenant_created" ON "public"."ydsz_job_log_content" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_outbox_tenant_deleted" ON "public"."ydsz_job_outbox" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_tenant_quota_is_deleted" ON "public"."ydsz_job_tenant_quota" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_job_webhook_retry_tenant_deleted" ON "public"."ydsz_job_webhook_retry" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_msg_notification_tenant_created" ON "public"."ydsz_msg_notification" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_msg_outbox_is_deleted" ON "public"."ydsz_msg_outbox" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_msg_tenant_config_is_deleted" ON "public"."ydsz_msg_tenant_config" USING btree (is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_msg_trace_tenant_deleted" ON "public"."ydsz_msg_trace" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_rule_execution_trace_tenant_deleted" ON "public"."ydsz_rule_execution_trace" USING btree (tenant_id, is_deleted);
CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_rule_execution_trace_tenant_created" ON "public"."ydsz_rule_execution_trace" USING btree (tenant_id, created_at);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_rule_version_history_tenant_deleted" ON "public"."ydsz_rule_version_history" USING btree (tenant_id, is_deleted);

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_sys_entity_version_tenant_created" ON "public"."ydsz_sys_entity_version" USING btree (tenant_id, created_at);
