package com.change.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 把「调用方弄错了」翻译成**同一种形状** `{error: "给人看的一句话"}`。
 *
 * <p>不加第一层的话，服务里抛的 {@link IllegalArgumentException}（日期为空、动作没有组……）
 * 会被 Spring 默认映射成 **500**——对调用方来说是「服务器坏了」，而实际是「你传的东西不对」。
 * 前端拿到 400 才知道该提示用户改输入。
 *
 * <p>{@link ResponseStatusException} 那一条是后来补的，起因是**真机发现**：
 * `TrainingController` 找不到某次训练时抛的是它，而 Spring 默认的错误体是
 * `{"timestamp":…,"status":404,"error":"Not Found","path":…}`——**我们在 reason 里写的那句
 * 中文根本没有出现**（默认 `server.error.include-message=never`），前端只能显示英文的
 * `Not Found`。这里把它收进同一套形状，前端读 `error` 的代码一行都不用改。
 *
 * <p>（没有选 `server.error.include-message=always`：那会让 404 的正文长成 Spring 的字段
 * 布局、和 400 的 `{error}` 不一致，前端还得同时认两种形状。）
 *
 * <p>其余异常仍然按 500 暴露（它们的栈是我们需要看到的）。
 */
@RestControllerAdvice
public class ApiErrors {

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> badRequest(IllegalArgumentException e) {
        String message = e.getMessage() == null ? "请求不合法" : e.getMessage();
        return Map.of("error", message);
    }

    /** 参数类型/格式错（如日期写成 `2026/10/14`）——它不是 IllegalArgumentException 的子类。 */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> badParameter(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException e) {
        return Map.of("error", "参数 " + e.getName() + " 格式不对");
    }

    /**
     * 带状态码的显式异常（目前只有「找不到某次训练」这一处）。
     *
     * <p>**状态码用原异常带的那个**（404 就得是 404，不能被 advice 统一成 400 或 200）；
     * 只有正文换成我们的 `{error}` 形状。`reason` 为 null 时退到状态码本身，
     * 免得正文里出现一个 `null`。
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> statusException(ResponseStatusException e) {
        String reason = e.getReason();
        Map<String, Object> body = Map.of(
                "error", reason == null ? e.getStatusCode().toString() : reason);
        return ResponseEntity.status(e.getStatusCode()).body(body);
    }

    /**
     * 模型侧失败：没配、key 不对、baseUrl 写错、网络不通、被限流。
     *
     * <p>统一给 **400**。不细分成 502/503 的理由：这几类对用户而言都是
     * 「你去改配置，或者稍后重试」，而前端对它们的反应完全一样——显示那句话。
     * 多一个状态码只是多一个前端分支，没有任何行为差异。
     *
     * <p>例外是真正的 bug（比如工具结果序列化失败）——那些抛的是
     * IllegalStateException，仍然按 500 暴露，因为它们该被我们看到。
     */
    @ExceptionHandler(com.change.agent.LlmClient.LlmException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> llmFailure(com.change.agent.LlmClient.LlmException e) {
        String message = e.getMessage() == null ? "调用模型失败" : e.getMessage();
        return Map.of("error", message);
    }

    /** 联网搜索失败（没配 key、被限流、网络不通）——同属「稍后重试或改配置」。 */
    @ExceptionHandler(com.change.agent.WebSearchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> webSearchFailure(com.change.agent.WebSearchException e) {
        String message = e.getMessage() == null ? "联网搜索失败，请稍后重试" : e.getMessage();
        return Map.of("error", message);
    }

    // ── 知识库（P3 / P4）────────────────────────────────────────────

    /**
     * 知识库「不存在或不可见」。**越权与不存在都是 404**：403 会泄漏「这个 id 存在」，
     * 可以被拿来枚举别人的库/文档。
     */
    @ExceptionHandler(com.change.kb.KbNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, Object> kbNotFound(com.change.kb.KbNotFoundException e) {
        return Map.of("error", e.getMessage() == null ? "知识库资源不存在" : e.getMessage());
    }

    /** 智能体会话不存在 / 不是当前用户的。 */
    @ExceptionHandler(com.change.agent.AgentNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, Object> agentNotFound(com.change.agent.AgentNotFoundException e) {
        return Map.of("error", e.getMessage() == null ? "会话不存在" : e.getMessage());
    }

    /** 身份不够（非管理员建公共库 / 往公共库上传）。 */
    @ExceptionHandler(com.change.kb.KbForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, Object> kbForbidden(com.change.kb.KbForbiddenException e) {
        return Map.of("error", e.getMessage() == null ? "没有权限执行这个操作" : e.getMessage());
    }

    /**
     * 外部依赖不可用（对象存储 / Elasticsearch / 向量服务）。
     *
     * <p>统一 503 而不是 500：这是「稍后重试可能就好了」，不是代码 bug。前端看到 503
     * 应当提示稍后再试，而不是让用户以为操作永远失败。原因原样带上（已经压成短句，
     * 不含签名 URL 与密钥）。
     */
    @ExceptionHandler({
            com.change.kb.storage.StorageException.class,
            com.change.rag.SearchException.class,
            com.change.rag.EmbeddingException.class,
    })
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, Object> dependencyUnavailable(RuntimeException e) {
        String message = e.getMessage() == null ? "依赖服务暂时不可用" : e.getMessage();
        return Map.of("error", message);
    }

    /** 缺查询参数（如 `/api/kb/search` 没带 q）：给同一种 `{error}` 形状，而不是默认的英文错误页。 */
    @ExceptionHandler(org.springframework.web.bind.MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> missingParameter(
            org.springframework.web.bind.MissingServletRequestParameterException e) {
        return Map.of("error", "缺少参数 " + e.getParameterName());
    }

    /** 请求体不是合法 JSON / 读不出来。 */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> unreadableBody(
            org.springframework.http.converter.HttpMessageNotReadableException e) {
        return Map.of("error", "请求体不是合法的 JSON");
    }

    /**
     * Redis 连不上（验证码、refresh token、登录失败计数都存在 Redis）。
     *
     * <p>真机验证时只看到登录接口回 401（错误页被鉴权拦住），完全看不出是 Redis 挂了。
     * 这里明确给 503 + 一句人话：这是「稍后重试」而不是「你密码错了」。
     */
    @ExceptionHandler(org.springframework.data.redis.RedisConnectionFailureException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, Object> redisUnavailable(
            org.springframework.data.redis.RedisConnectionFailureException e) {
        return Map.of("error", "登录/验证码服务暂时不可用（Redis 连接失败），请稍后重试");
    }
}
