package com.change.web;

import com.change.agent.AgentSettingsStore;
import com.change.agent.OpenAiCompatibleClient;
import com.change.security.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 管理端模型配置（接口文档 5.6）：{@code /api/admin/llm}。
 *
 * <p>与 {@code /api/agent/config} 共用同一份存储（{@code AgentSettingsStore}）与同一条
 * 「key 只写不读」规则；这里单独开一组路径是为了让「管理员接口」在 URL 上就可见
 * （与 /api/admin/users 等后续管理接口一致），普通用户访问一律 403。
 *
 * <p>为什么不再做「每个用户自己配 key」：Web 版是大家共用一个部署，每人填自己的 key
 * 既不现实（都要去申请），也会把 key 散落在多个位置。统一由管理员配置一份，
 * 普通用户只看「已配置 / 当前模型」。
 */
@RestController
@RequestMapping("/api/admin/llm")
public class AdminLlmController {

    private final AgentSettingsStore settings;
    private final OpenAiCompatibleClient client;

    public AdminLlmController(AgentSettingsStore settings, OpenAiCompatibleClient client) {
        this.settings = settings;
        this.client = client;
    }

    /** 当前配置（**不含 key**）。 */
    @GetMapping
    public Map<String, Object> get() {
        requireAdmin();
        return settings.read().redacted();
    }

    /** 写配置：省略的字段不动；apiKey 传空串 = 清除。 */
    @PostMapping
    public Map<String, Object> update(@RequestBody(required = false) Input input) {
        requireAdmin();
        if (input == null) {
            return settings.read().redacted();
        }
        return settings.update(input.baseUrl(), input.model(), input.apiKey()).redacted();
    }

    /** 服务商可用模型列表（拉不到时回 400 + 中文原因，由 ApiErrors 处理）。 */
    @GetMapping("/models")
    public Map<String, Object> models() {
        requireAdmin();
        return Map.of("models", client.listModels(settings.read()));
    }

    public record Input(String baseUrl, String model, String apiKey) {}

    private static void requireAdmin() {
        if (!CurrentUser.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只有管理员可以访问模型配置");
        }
    }
}
