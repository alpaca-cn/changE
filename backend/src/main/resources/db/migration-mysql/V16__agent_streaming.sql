-- V16: 智能体流式对话（P5）—— 给会话/消息补三个字段。
--
-- ## 为什么是 ALTER 而不是新表
--
-- 流式对话与旧的单轮对话共用 chat_session / chat_message 两张表：同一份历史，
-- 旧的 /api/agent/chat（非流式降级）与新 WebSocket 对话都能读写。新表会让「切回旧接口
-- 就看不到新会话」这种分裂出现。
--
-- ## 三个新列
--
--   chat_message.references_json  —— 本轮回答实际引用到的知识库片段（JSON 数组：
--       [{documentId, fileName, content, score}]）。放在消息行上而不是临时回传：
--       刷新/换设备后历史里仍能看到「参考来源」。没调 search_knowledge 时为 NULL。
--   chat_message.elapsed_ms       —— 本轮从发消息到回答完成的耗时（毫秒）。流式对话
--       的「用时 x 秒」来自这里；旧的非流式记录不写（NULL）。
--   chat_session.updated_at       —— 会话最近一次活动时间。会话列表按它倒序：之前只能
--       按 id 排，老会话聊了新内容仍沉在下面，找不到「刚才那个」。
--
-- 三列都可空（旧数据与旧接口写入的行保持 NULL；排序用 COALESCE(updated_at, created_at)）。

ALTER TABLE chat_message ADD COLUMN references_json TEXT;
ALTER TABLE chat_message ADD COLUMN elapsed_ms INTEGER;
ALTER TABLE chat_session ADD COLUMN updated_at TEXT;
