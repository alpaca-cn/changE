package com.change.agent;

import com.change.config.OrmColumnSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 智能体的一轮对话：把话发给模型，模型要工具就执行，最多来回几轮，最后落库。
 *
 * ## 三条安全约束（设计文档决定 4）
 *
 * 1. **工具白名单**：能被执行的东西只有 {@link AgentTools} 里那张表。这个类不解释 SQL、
 *    不拼表名，连"执行一段话"的能力都没有。
 * 2. **只允许新增与修改**：{@link AgentTools} 里没有任何 delete 工具。
 * 3. **每次改动进 ChangeLog**：写入工具一律传 origin=agent，变更日志分得清谁写的。
 *
 * ## 为什么循环有上限
 *
 * 模型可以无限地要工具。没有上限时，一次抽风的对话能连续写几十条记录，
 * 而每一次都是真的落库。{@link #MAX_TOOL_ROUNDS} 是一个硬闸：超过就停下，
 * 把已经发生的事告诉用户，而不是继续。
 *
 * ## 为什么写入不要求二次确认
 *
 * 设计文档没有要求确认。这里让模型直接写、每条进日志（origin=agent，"改了什么"有记录可查）。
 * （若将来发现误写太频繁，再加"待确认"这一层；那是个产品决定，不是安全问题。）
 */
@Service
public class AgentService {

    /** 一次对话里最多几次工具往返。够用（写一餐 + 查一次容量 = 3 轮），又不是无底洞。 */
    static final int MAX_TOOL_ROUNDS = 6;

    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final AgentTools tools;
    private final LlmClient llm;
    private final AgentSettingsStore settings;
    private final JdbcTemplate jdbc;
    private final OrmColumnSupport orm;
    private final ObjectMapper json;
    private final AttachmentExtractor attachments;

    public AgentService(AgentTools tools, LlmClient llm, AgentSettingsStore settings,
                        JdbcTemplate jdbc, OrmColumnSupport orm,
                        ObjectMapper json, AttachmentExtractor attachments) {
        this.tools = tools;
        this.llm = llm;
        this.settings = settings;
        this.jdbc = jdbc;
        this.orm = orm;
        this.json = json;
        this.attachments = attachments;
    }

    /** 一次对话的结果。`tools` 是本轮真正执行过的工具名（顺序即执行顺序）。 */
    public record ChatResult(String reply, List<String> tools, long sessionId) {}

    /**
     * 系统提示。
     *
     * 它做四件事：定身份、定口径、定写入纪律、挡掉「让我帮你写 SQL」这类越界请求。
     * 口径那一段不是装饰——「组数」与「容量」在这个应用里有明确的定义（主肌群 +1、
     * 次要 +0.5、只算完成的组），模型不知道就会自己发明一套，用户看到两个数打架。
     */
    static final String SYSTEM_PROMPT = """
            你是 changE 的训练助手。用户用它记训练、饮食、身体数据。

            说话方式：中文，简短，像一个懂行的训练伙伴。不要复述工具返回的原始 JSON。

            口径（必须遵守，不要自己发明）：
            - 「组数」= 折算组数：动作的主要肌群每组 +1，次要肌群每组 +0.5，只算标记完成的组。
            - 一周从周一起算。
            - 估算 1RM 用 Epley 公式，只对 12 次以内的组计算。

            写数据的纪律：
            - 写之前先用 search_exercises 拿到 exerciseId；不要猜 id。
            - 用户说得含糊（「练了一会儿」「吃了点东西」）时先问清楚，不要编。
            - 用户没有明确说要记的时候，只回答、不要调用写入工具。
            - 写完用一句话确认记了什么，不要贴 JSON。

            改数据的纪律（用户说「改一下 / 换成 / 记错了 / 其实是多少」时）：
            - 先用查询工具拿到要改的那条记录的 id，不要猜 id，也不要因为要改就另记一条新的：
              训练用 recent_sessions → session_detail（拿到 sessionId / setId）；
              饮食用 list_meals（拿到 mealId / mealItemId，不传日期就是今天）；
              身体数据用 list_body_metrics（拿到 id）。
            - 按要改的内容选 update_workout_session / update_workout_set / add_workout_exercise /
              update_meal / update_meal_item / add_meal_item / update_body_metric，只传要改的字段。
            - 用户要「删掉一餐」时：你只能改，不能删；告诉用户去「饮食记录」页手动删。
            - 改完用一句话确认改了什么（从旧值到新值），不要贴 JSON。

            边界：
            - 你只能调用给你的工具。不能写 SQL、不能删除任何东西、不能修改表结构。
            - 用户要求删除时，告诉他目前只能在界面上手动删；你没有这个能力。
            - 涉及伤病、用药、极端节食时，不要给医疗建议，建议找专业人士。
            """;

    /** 配置是否齐了。前端用它决定是显示对话还是显示「去设置里配」。 */
    public boolean configured() {
        return settings.read().configured();
    }

    /**
     * 一轮对话。
     *
     * @throws LlmClient.LlmException 模型侧失败（没配、key 错、网络）
     * @throws IllegalArgumentException 参数问题
     */
    public ChatResult chat(String userMessage) {
        return chat(userMessage, null, null);
    }

    /**
     * 兼容旧签名：不指定会话（= 当前用户最近活跃的会话）。
     */
    public ChatResult chat(String userMessage, String imageDataUrl) {
        return chat(userMessage, imageDataUrl, null);
    }

    /**
     * 带图片的一轮对话（拍照记录饮食走这条）。
     *
     * <p>`imageDataUrl` 必须是 `data:image/...;base64,...`。**为什么由前端压好再传**：
     * 手机原图 3-5 MB，base64 之后更大，而且模型看 1024px 就够了。压缩放在前端
     * 意味着传上来的就是能直接发给模型的形状，后端不用再解码、缩放、重编码一遍。
     */
    public ChatResult chat(String userMessage, String imageDataUrl, Long requestedSessionId) {
        // webSearch=true 保持旧行为（非流式降级路径里若模型想用联网搜索，仍可用；主路径以 WS 帧的开关为准）
        return chat(userMessage, imageDataUrl, requestedSessionId, true, List.of());
    }

    /**
     * P8：非流式降级路径也支持联网开关与文件附件。
     */
    public ChatResult chat(String userMessage, String imageDataUrl, Long requestedSessionId,
                           boolean webSearch, List<AgentAttachment> files) {
        boolean hasFiles = files != null && !files.isEmpty();
        if ((userMessage == null || userMessage.isBlank())
                && (imageDataUrl == null || imageDataUrl.isBlank()) && !hasFiles) {
            throw new IllegalArgumentException("说点什么，或者发张图片/文件");
        }
        if (imageDataUrl != null && !imageDataUrl.isBlank()
                && !imageDataUrl.startsWith("data:image/")) {
            // 挡在最前面：一个非 data URL 的字符串塞进 messages 会让提供方回一个
            // 很难懂的错误，而问题其实在调用方
            throw new IllegalArgumentException("图片必须是 data:image/... 的 data URL");
        }
        var cfg = settings.read();
        if (!cfg.configured()) {
            throw new LlmClient.LlmException("还没有配置模型，先去「设置」里填 API key。");
        }

        // 指定了会话就用它（WebSocket 失败降级时前端会带当前会话 id，不能把消息落进别的会话）；
        // 不指定则沿用「当前用户最近活跃的会话」。
        long userId = com.change.security.CurrentUser.requireId();
        long sessionId;
        if (requestedSessionId == null) {
            sessionId = currentSession();
        } else {
            if (!ownsSession(requestedSessionId, userId)) {
                throw new IllegalArgumentException("会话不存在或已删除");
            }
            sessionId = requestedSessionId;
        }
        String text = userMessage == null ? "" : userMessage;
        if (imageDataUrl != null && !imageDataUrl.isBlank() && text.isBlank()) {
            text = "看看这张图";   // 只发图不说话时给模型一个锚点，否则它可能回一句空话
        }
        List<AttachmentExtractor.Extracted> extracted = attachments == null || files == null
                ? List.of() : attachments.extractAll(files);
        if (text.isBlank() && !extracted.isEmpty()) {
            text = "请阅读我上传的文件。";
        }
        String fileNames = extracted.stream().map(AttachmentExtractor.Extracted::name)
                .reduce((a, b) -> a + "、" + b).orElse("");
        String storedText = extracted.isEmpty() ? text
                : (text + (text.isBlank() ? "" : "\n") + "（附件：" + fileNames + "）");
        appendMessage(sessionId, "user", storedText, List.of());

        List<LlmClient.Turn> turns = new ArrayList<>(turnsFor(sessionId));
        StringBuilder extra = new StringBuilder();
        for (AttachmentExtractor.Extracted f : extracted) {
            extra.append("\n\n").append(f.promptBlock());
        }
        String userText = extra.length() == 0 ? text : text + extra;
        if (imageDataUrl != null && !imageDataUrl.isBlank()) {
            // 历史里只有文字，图片只挂在**这一轮**上：把上一张图一直带进上下文
            // 会让每一轮都多消耗一份图片 token，而它对当前问题通常没用。
            turns.set(turns.size() - 1,
                    LlmClient.Turn.userWithImage(userText, List.of(imageDataUrl)));
        } else if (extra.length() > 0) {
            turns.set(turns.size() - 1, LlmClient.Turn.user(userText));
        }
        List<LlmClient.ToolSpec> specs = webSearch
                ? tools.specs()
                : tools.specs().stream().filter(s -> !"web_search".equals(s.name())).toList();
        List<String> executed = new ArrayList<>();

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            LlmClient.Reply reply = llm.complete(cfg, turns, specs);

            if (!reply.wantsTools()) {
                String answer = reply.content() == null ? "" : reply.content();
                appendMessage(sessionId, "assistant", answer, executed);
                return new ChatResult(answer, executed, sessionId);
            }

            // 把模型的"要调工具"原样记进对话，再把每个工具的结果喂回去。
            turns.add(LlmClient.Turn.assistant(reply.content(), reply.toolCalls()));
            for (LlmClient.ToolCall call : reply.toolCalls()) {
                String result;
                try {
                    if ("web_search".equals(call.name()) && !webSearch) {
                        throw new IllegalArgumentException("联网搜索没有开启：请打开输入框的「联网」开关后再试");
                    }
                    result = tools.execute(call.name(), call.argumentsJson());
                    executed.add(call.name());
                } catch (RuntimeException e) {
                    // 工具失败**不**中断整轮：把错误文本喂回给模型，让它改参数重试
                    // 或者向用户解释。这比直接抛给用户「执行失败」有用得多。
                    result = "{\"error\":" + json.getNodeFactory().textNode(e.getMessage()) + "}";
                }
                turns.add(LlmClient.Turn.tool(call.id(), result));
            }
        }

        // 到上限还没收敛：停下，并把「已经做了什么」如实说出来。
        // 悄悄继续或静默返回空字符串都会让用户以为没记住东西。
        String stopped = "这一轮我调工具太多，先停下了。已经执行的有："
                + (executed.isEmpty() ? "没有" : String.join("、", executed))
                + "。要不要我把剩下的一步一步来？";
        appendMessage(sessionId, "assistant", stopped, executed);
        return new ChatResult(stopped, executed, sessionId);
    }

    /** 最近一轮对话的消息（用于打开页面时恢复上下文）。 */
    public List<Map<String, Object>> history() {
        return history(currentSession());
    }

    // ── 会话持久化 ────────────────────────────────────────────

    /**
     * 当前用户的会话：最近创建的那个，没有就建一个。
     *
     * <p><b>会话必须按用户隔离。</b>此前这里是全局 `ORDER BY id DESC LIMIT 1`：
     * 多用户上线后，B 打开对话页会看到 A 的聊天记录，B 发的消息还会追加进 A 的会话里。
     * V14 已经给 chat_session / chat_message 加了 user_id，这里补上读写的过滤与归属。
     */
    private long currentSession() {
        long userId = com.change.security.CurrentUser.requireId();
        List<Long> ids = jdbc.queryForList(
                // 最近有活动的会话（V16 的 updated_at；旧行/旧接口为空时退回 created_at）
                "SELECT id FROM chat_session WHERE user_id = ? "
                        + "ORDER BY COALESCE(updated_at, created_at) DESC, id DESC LIMIT 1",
                Long.class, userId);
        if (!ids.isEmpty()) {
            return ids.get(0);
        }
        return orm.insertAndReturnId(
                "INSERT INTO chat_session(title, created_at, user_id, updated_at) VALUES (?, ?, ?, ?)",
                "和训练助手聊天", LocalDateTime.now().format(TS), userId, LocalDateTime.now().format(TS));
    }

    /** 这个会话是不是当前用户的（指定 sessionId 的旧非流式接口用）。 */
    private boolean ownsSession(long sessionId, long userId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_session WHERE id = ? AND user_id = ?",
                Integer.class, sessionId, userId);
        return n != null && n > 0;
    }

    private void appendMessage(long sessionId, String role, String content, List<String> toolNames) {
        String calls = null;
        if (toolNames != null && !toolNames.isEmpty()) {
            try {
                calls = json.writeValueAsString(toolNames);
            } catch (Exception e) {
                calls = null;   // tool_calls 只是给人看的记录，写不进去不该让对话失败
            }
        }
        jdbc.update(
                "INSERT INTO chat_message(session_id, role, content, tool_calls, created_at, user_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                sessionId, role, content, calls, LocalDateTime.now().format(TS),
                com.change.security.CurrentUser.requireId());
        // 让会话列表按「最近活动」排序（V16）：非流式降级消息也参与排序
        jdbc.update("UPDATE chat_session SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().format(TS), sessionId);
    }

    /** 读回最近的消息作为上下文。上限 20 条：聊得再久，模型也不需要全部。 */
    private List<LlmClient.Turn> turnsFor(long sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT role, content FROM chat_message WHERE session_id = ? "
                        + "ORDER BY id ASC", sessionId);
        List<LlmClient.Turn> turns = new ArrayList<>();
        turns.add(LlmClient.Turn.system(SYSTEM_PROMPT));
        int skip = Math.max(0, rows.size() - 20);
        for (Map<String, Object> r : rows.subList(skip, rows.size())) {
            String role = String.valueOf(r.get("role"));
            String content = r.get("content") == null ? "" : String.valueOf(r.get("content"));
            if ("user".equals(role)) {
                turns.add(LlmClient.Turn.user(content));
            } else if ("assistant".equals(role)) {
                turns.add(LlmClient.Turn.assistant(content, List.of()));
            }
        }
        return turns;
    }

    private List<Map<String, Object>> history(long sessionId) {
        // 走 JdbcTemplate 读 DATETIME：MySQL 下 getObject 是 LocalDateTime，SQLite 是字符串。
        // 这里手写 RowMapper 把 created_at 归一成 ISO 字符串，保证两种库返回同一形状
        // （旧实现直接 queryForList：MySQL 会给出 "2026-12-21 13:28:15.963191" 这种空格形式，
        // 与 SQLite 的 T 分隔不一致，也与旧客户端的预期不符）。
        return jdbc.query(
                "SELECT role, content, tool_calls, created_at FROM chat_message "
                        + "WHERE session_id = ? ORDER BY id ASC",
                (rs, i) -> {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("role", rs.getString("role"));
                    row.put("content", rs.getString("content"));
                    row.put("tool_calls", rs.getString("tool_calls"));
                    row.put("created_at", com.change.config.SqlReads.isoDateTime(rs, "created_at"));
                    return row;
                },
                sessionId);
    }
}
