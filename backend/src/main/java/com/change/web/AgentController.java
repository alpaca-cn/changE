package com.change.web;

import com.change.agent.AgentChatService;
import com.change.agent.AgentService;
import com.change.agent.AgentSettingsStore;
import com.change.agent.OpenAiCompatibleClient;
import com.change.security.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能体的 HTTP 入口：模型配置（管理员）、非流式降级对话、会话/历史、撤销。
 *
 * <h2>模型配置：普通用户只看「配没配、什么模型」</h2>
 *
 * Web 版所有人共用管理员的 key 与 baseUrl（接口文档 5.6）：
 * <ul>
 *   <li>{@code GET /config}：普通用户只回 {@code configured/model}，**不回 baseUrl**；
 *       管理员多回一个 baseUrl。key 任何人都不回（{@link AgentSettingsStore.Settings#redacted()}）。</li>
 *   <li>{@code POST /config}、{@code GET /models}：仅 ADMIN；普通用户 403。</li>
 * </ul>
 *
 * <p>为什么普通用户连 baseUrl 都不给：它属于部署方的基础设施地址，不是用户需要的信息；
 * 前端也没它照样能显示「已配置 / 当前模型 xxx」。
 *
 * <h2>流式对话走 WebSocket</h2>
 *
 * 主路径是 {@code /ws/agent}（{@code ChatWebSocketHandler}）。{@code POST /chat} 保留作
 * 非流式降级（WebSocket 建连失败时前端回退），也兼容旧客户端与既有测试。
 *
 * <h2>会话接口（P5）</h2>
 *
 * {@code GET /sessions}、{@code POST /sessions}、{@code POST /sessions/{id}/delete}、
 * {@code GET /sessions/{id}/messages}。全部只操作当前用户自己的会话；不是本人的会话
 * 返回 404（不返回 403，避免枚举别人的会话 id）。
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final AgentService agent;
    private final AgentSettingsStore settings;
    private final OpenAiCompatibleClient client;
    private final AgentChatService chat;

    public AgentController(AgentService agent, AgentSettingsStore settings,
                           OpenAiCompatibleClient client, AgentChatService chat) {
        this.agent = agent;
        this.settings = settings;
        this.client = client;
        this.chat = chat;
    }

    // ── 模型配置 ────────────────────────────────────────────────

    /** 配置状态。**不含 key**；普通用户也不含 baseUrl。 */
    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> out = new LinkedHashMap<>(settings.read().redacted());
        if (!CurrentUser.isAdmin()) {
            out.remove("baseUrl");
        }
        return out;
    }

    /**
     * 服务商当前可用的模型列表（仅管理员）。
     *
     * <p>为什么要它：型号会下线，而手打型号只能靠撞。让界面从服务商那里把真实存在的 id
     * 拉回来给人选，就不会再出现「Model not exist」。
     */
    @GetMapping("/models")
    public Map<String, Object> models() {
        requireAdmin();
        return Map.of("models", client.listModels(settings.read()));
    }

    /**
     * 写配置（仅管理员）。三个字段都可省略：省略 = 这项不动。
     *
     * <p>{@code apiKey} 传空串表示清除，传 null 表示不动；两种意图在界面上是不同操作。
     */
    @PostMapping("/config")
    public Map<String, Object> updateConfig(@RequestBody ConfigInput input) {
        requireAdmin();
        if (input == null) {
            return settings.read().redacted();
        }
        return settings.update(input.baseUrl(), input.model(), input.apiKey()).redacted();
    }

    /** 请求体。三个字段都可空。 */
    public record ConfigInput(String baseUrl, String model, String apiKey) {}

    // ── 对话（非流式降级）───────────────────────────────────────

    /**
     * 非流式对话。WebSocket 连不上时前端回退到它；消息落进指定会话（不传则最近活跃会话）。
     */
    @PostMapping("/chat")
    public AgentService.ChatResult chat(@RequestBody(required = false) ChatInput input) {
        return input == null
                ? agent.chat(null)
                : agent.chat(input.message(), input.imageDataUrl(), input.sessionId());
    }

    /**
     * 请求体。`imageDataUrl` 是可选的 `data:image/...;base64,...`；
     * `sessionId` 可省略（降级时前端带当前会话 id，避免消息落错会话）。
     */
    public record ChatInput(String message, String imageDataUrl, Long sessionId) {}

    // ── 会话 / 历史 ─────────────────────────────────────────────

    /** 当前用户的会话列表（最近活动在前）。 */
    @GetMapping("/sessions")
    public List<AgentChatService.SessionView> sessions() {
        return chat.listSessions(CurrentUser.requireId());
    }

    /** 新建空会话（前端「新对话」目前是懒创建：首条消息才建；这个接口供外部/测试用）。 */
    @PostMapping("/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public AgentChatService.SessionView createSession(
            @RequestBody(required = false) SessionInput input) {
        return chat.createSession(CurrentUser.requireId(), input == null ? null : input.title());
    }

    /** 删除会话及其消息（仅本人；非本人 404）。 */
    @PostMapping("/sessions/{id}/delete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteSession(@PathVariable("id") long sessionId) {
        chat.deleteSession(CurrentUser.requireId(), sessionId);
    }

    /** 会话历史消息（分页，按 id 升序；仅本人）。 */
    @GetMapping("/sessions/{id}/messages")
    public AgentChatService.MessagePage messages(
            @PathVariable("id") long sessionId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "50") int size) {
        return chat.messages(CurrentUser.requireId(), sessionId, page, size);
    }

    /** 请求体。 */
    public record SessionInput(String title) {}

    /**
     * 最近一个会话的消息（旧接口，保留给既有客户端/测试；新页面用 sessions/{id}/messages）。
     */
    @GetMapping("/history")
    public List<Map<String, Object>> history() {
        return agent.history();
    }

    // ── 撤销 ────────────────────────────────────────────────────

    /**
     * 回退智能体最近一次改动。没有可退的改动时 400（不是 500）。
     *
     * <p>服务层抛的是 {@link IllegalStateException}——它是一种「当前状态下做不了」，
     * 对调用方是 400 而不是服务器故障。这里转成带状态码的异常，而不是让服务层
     * 去认识 Web 的异常类型（那样服务就绑定了协议）。
     */
    @PostMapping("/undo")
    public Map<String, Object> undo() {
        try {
            return Map.of("message", agent.undoLast());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    // ── 辅助 ────────────────────────────────────────────────────

    private static void requireAdmin() {
        if (!CurrentUser.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只有管理员可以修改模型配置");
        }
    }
}
