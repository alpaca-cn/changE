package com.change.web;

import com.change.agent.AgentSettingsStore;
import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import com.change.security.JwtService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 智能体 HTTP 入口的契约测试。
 *
 * <h2>P5 起的关键变化：模型配置是管理员的</h2>
 *
 * Web 版所有人共用管理员的 key。所以：
 * <ul>
 *   <li>{@code GET /api/agent/config}：普通用户只看到 {@code configured/model}，
 *       **看不到 baseUrl**；管理员多一个 baseUrl；key 谁都不回；</li>
 *   <li>{@code POST /api/agent/config}、{@code GET /api/agent/models}：普通用户 403；</li>
 *   <li>{@code /api/admin/llm}：仅管理员（非管理员 403），与 agent/config 共用同一份存储。</li>
 * </ul>
 *
 * <p>其余是原有契约（非流式降级对话、undo 400、history 空数组）+ P5 新增的会话 CRUD 与越权。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
@AutoConfigureMockMvc
class AgentControllerTest extends com.change.security.LoggedInTestBase {

    @Autowired MockMvc mvc;
    @Autowired AgentSettingsStore settings;
    @Autowired AppUserRepo users;
    @Autowired JwtService jwt;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;

    private AppUser admin;
    private String adminToken;

    @BeforeEach
    void setUp() {
        admin = newUser("agent-admin-" + System.nanoTime() + "@test.local", AppUser.ROLE_ADMIN);
        adminToken = "Bearer " + jwt.issueAccess(admin.id, admin.role);
    }

    @AfterEach
    void cleanup() {
        // 配置存在数据目录里、不在事务里，所以必须手动清，否则会影响后面的用例
        settings.clear();
    }

    private AppUser newUser(String email, String role) {
        AppUser u = new AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = role;
        u.enabled = true;
        u.createdAt = LocalDateTime.now();
        return users.save(u);
    }

    private String userToken(AppUser u) {
        return "Bearer " + jwt.issueAccess(u.id, u.role);
    }

    // ── 配置：key 只写不读 + 角色分权 ────────────────────────────

    @Test
    void 没配置时_configured_是_false() throws Exception {
        perform(mvc, get("/api/agent/config").header("Authorization", bearerToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false));
    }

    @Test
    void 管理员写配置后_回传里没有_key_普通用户看不到_baseUrl() throws Exception {
        mvc.perform(post("/api/agent/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseUrl":"https://api.example.com/v1","model":"m-1","apiKey":"sk-secret-xyz"}
                                """).header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.model").value("m-1"))
                .andExpect(jsonPath("$.baseUrl").value("https://api.example.com/v1"))
                // 整个响应体里都不能出现 key 的任何片段
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("sk-secret-xyz"))))
                .andExpect(jsonPath("$.apiKey").doesNotExist());

        // 管理员：有 baseUrl、没有 key
        mvc.perform(get("/api/agent/config").header("Authorization", adminToken))
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.baseUrl").value("https://api.example.com/v1"))
                .andExpect(jsonPath("$.apiKey").doesNotExist());

        // 普通用户：只有 configured + model；baseUrl 与 key 都不回
        perform(mvc, get("/api/agent/config").header("Authorization", bearerToken()))
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.model").value("m-1"))
                .andExpect(jsonPath("$.baseUrl").doesNotExist())
                .andExpect(jsonPath("$.apiKey").doesNotExist())
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("sk-secret-xyz"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("api.example.com"))));
    }

    @Test
    void 普通用户不能改配置_也不能拉模型列表() throws Exception {
        perform(mvc, post("/api/agent/config").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseUrl\":\"https://a/v1\",\"model\":\"m\",\"apiKey\":\"k\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(
                        org.hamcrest.Matchers.containsString("管理员")));
        perform(mvc, get("/api/agent/models"))
                .andExpect(status().isForbidden());
        // 配置没被普通用户改掉
        mvc.perform(get("/api/agent/config").header("Authorization", adminToken))
                .andExpect(jsonPath("$.configured").value(false));
    }

    @Test
    void 部分更新不会把没传的字段清空() throws Exception {
        mvc.perform(post("/api/agent/config").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"baseUrl":"https://a/v1","model":"m-1","apiKey":"k-1"}
                        """).header("Authorization", adminToken));

        // 只改 model：baseUrl 与 key 必须留着，否则用户会看到「配置了但用不了」
        mvc.perform(post("/api/agent/config").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"m-2\"}").header("Authorization", adminToken))
                .andExpect(jsonPath("$.model").value("m-2"))
                .andExpect(jsonPath("$.baseUrl").value("https://a/v1"))
                .andExpect(jsonPath("$.configured").value(true));
    }

    @Test
    void 管理端_llm_接口仅管理员可用_与_agent_config_共用存储() throws Exception {
        perform(mvc, get("/api/admin/llm")).andExpect(status().isForbidden());
        perform(mvc, post("/api/admin/llm").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"x\"}")).andExpect(status().isForbidden());

        mvc.perform(post("/api/admin/llm").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseUrl\":\"https://b/v1\",\"model\":\"m-9\",\"apiKey\":\"k-9\"}")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("m-9"))
                .andExpect(jsonPath("$.apiKey").doesNotExist());
        // agent/config 读到同一份
        mvc.perform(get("/api/agent/config").header("Authorization", adminToken))
                .andExpect(jsonPath("$.model").value("m-9"))
                .andExpect(jsonPath("$.baseUrl").value("https://b/v1"));
        mvc.perform(get("/api/admin/llm").header("Authorization", adminToken))
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.baseUrl").value("https://b/v1"));
    }

    // ── 非流式降级对话 / undo / 旧 history ──────────────────────

    @Test
    void 没配置时对话返回_400_并提示去设置() throws Exception {
        // 不能是 500：对用户来说「没配 key」是他能改的事，不是服务器坏了
        perform(mvc, post("/api/agent/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"今天练什么\"}").header("Authorization", bearerToken()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(
                        org.hamcrest.Matchers.containsString("设置")));
    }

    @Test
    void 空消息是_400() throws Exception {
        mvc.perform(post("/api/agent/config").contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseUrl\":\"https://a/v1\",\"model\":\"m\",\"apiKey\":\"k\"}")
                .header("Authorization", adminToken));

        perform(mvc, post("/api/agent/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"   \"}").header("Authorization", bearerToken()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 没有可回退的改动时_undo_是_400_而不是_500() throws Exception {
        // 「当前状态下做不了」对调用方是 400。500 会让用户以为服务器坏了。
        perform(mvc, post("/api/agent/undo"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(
                        org.hamcrest.Matchers.containsString("没有可回退")));
    }

    @Test
    void history_在没有对话时是空数组_不是_404() throws Exception {
        perform(mvc, get("/api/agent/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
    }

    // ── 会话 CRUD / 越权 ────────────────────────────────────────

    @Test
    void 会话_新建_列表_删除_以及越权访问() throws Exception {
        // 新建（201）
        var created = perform(mvc, post("/api/agent/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"训练计划讨论\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("训练计划讨论"))
                .andExpect(jsonPath("$.messageCount").value(0))
                .andReturn();
        long sid = json.readTree(created.getResponse().getContentAsString(
                java.nio.charset.StandardCharsets.UTF_8)).get("id").asLong();

        // 列表里能看到
        perform(mvc, get("/api/agent/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == " + sid + ")].title").value(
                        org.hamcrest.Matchers.hasItem("训练计划讨论")));

        // 空历史
        perform(mvc, get("/api/agent/sessions/" + sid + "/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items.length()").value(0))
                .andExpect(jsonPath("$.total").value(0));

        // 另一个用户：看不到、删不掉、读不到（一律 404，不泄漏 id 存在）
        AppUser bob = newUser("agent-bob-" + System.nanoTime() + "@test.local", AppUser.ROLE_USER);
        String bobToken = userToken(bob);
        mvc.perform(get("/api/agent/sessions").header("Authorization", bobToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/agent/sessions/" + sid + "/messages").header("Authorization", bobToken))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/agent/sessions/" + sid + "/delete").header("Authorization", bobToken))
                .andExpect(status().isNotFound());

        // 本人删除 → 204；再读 404
        perform(mvc, post("/api/agent/sessions/" + sid + "/delete"))
                .andExpect(status().isNoContent());
        perform(mvc, get("/api/agent/sessions/" + sid + "/messages"))
                .andExpect(status().isNotFound());
    }

    @Test
    void 指定别人的会话_id_走非流式对话会被拒() throws Exception {
        mvc.perform(post("/api/agent/config").contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseUrl\":\"https://a/v1\",\"model\":\"m\",\"apiKey\":\"k\"}")
                .header("Authorization", adminToken));

        AppUser bob = newUser("agent-bob2-" + System.nanoTime() + "@test.local", AppUser.ROLE_USER);
        String bobToken = userToken(bob);
        var created = mvc.perform(post("/api/agent/sessions")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"bob 的会话\"}")
                        .header("Authorization", bobToken))
                .andExpect(status().isCreated()).andReturn();
        long bobSid = json.readTree(created.getResponse().getContentAsString(
                java.nio.charset.StandardCharsets.UTF_8)).get("id").asLong();

        // 普通用户（testUser）拿 bob 的 sessionId 发聊天：400，且不会落到 bob 的会话里
        perform(mvc, post("/api/agent/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"你好\",\"sessionId\":" + bobSid + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(
                        org.hamcrest.Matchers.containsString("会话不存在")));
        mvc.perform(get("/api/agent/sessions/" + bobSid + "/messages").header("Authorization", bobToken))
                .andExpect(jsonPath("$.total").value(0));
    }
}
