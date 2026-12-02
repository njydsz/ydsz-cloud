-- =============================================================================
-- V26.12.02 剩余高频查询索引补齐
-- =============================================================================
-- 背景：INDEX_ANALYSIS 遗留清单复核后，其余条目已被以下脚本覆盖或证伪：
--   * ydsz_job_main.dag_id / ydsz_job_task.dag_id → 列不存在，见 V26.11.06__index-optimization.sql 第 3 节；
--   * ydsz_sys_dict_item(tenant_id) → 已有 idx_dict_item_tenant (tenant_id, is_deleted) 前缀覆盖；
--   * ydsz_flow_join_token(created_at) → 已有 idx_join_token_created_at；
--   * ydsz_agt_document_chunk(document_id) → 已有单列索引，本脚本补 (document_id, chunk_index)
--     以支撑「按文档取有序分块」的查询计划。
-- 本脚本新增两条：
--   1) ydsz_agt_document_chunk(document_id, chunk_index) —— 文档分块按序读取；
--   2) ydsz_file_file_node(updated_at) —— 增量同步/最近变更扫描（秒传去重依赖 updated_at 游标）。
-- 全部 CREATE INDEX CONCURRENTLY IF NOT EXISTS，可重复执行、不锁表。
-- =============================================================================

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_agt_document_chunk_doc_chunk"
    ON "public"."ydsz_agt_document_chunk" USING btree ("document_id", "chunk_index");

CREATE INDEX CONCURRENTLY IF NOT EXISTS "ix_ydsz_file_file_node_updated_at"
    ON "public"."ydsz_file_file_node" USING btree ("updated_at");
