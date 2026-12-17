package com.change.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * OpenAI 兼容协议的客户端（DeepSeek / OpenAI / Moonshot / Qwen / Ollama 都是这个形状）。
 *
 * 用 JDK 的 HttpClient 手写这一层，而不是接 LangChain4j：见 {@link LlmClient} 的说明
 * ——工具白名单必须由我们执行，而那要求我们真的看见模型的 tool_calls。
 *
 * 协议细节（都按 OpenAI 的 chat completions）：
 *   - 请求：{@code POST {baseUrl}/chat/completions}，body 带 model / messages / tools
 *   - 回复：{@code choices[0].message.content} 与 {@code choices[0].message.tool_calls[]}
 *   - 工具结果：一条 role=tool 的消息，用 {@code tool_call_id} 关联到那次调用
 *   - 流式：同一请求额外带 {@code "stream": true}，回复是 SSE；每行 {@code data: {...}}，
 *     {@code data: [DONE]} 结束；正文在 {@code choices[0].delta.content}，
 *     工具调用在 {@code choices[0].delta.tool_calls[]}（按 index 分片累积）
 */
@Component
public class OpenAiCompatibleClient implements LlmClient {

    /**
     * 读超时给得比较长：模型先想再调工具，一轮里可能有好几秒。
     * 但**必须有**——没有超时的话网络半死会让界面永远转圈。
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);

    private final ObjectMapper json;
    private final HttpClient http;

    public OpenAiCompatibleClient(ObjectMapper json) {
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    @Override
    public Reply complete(AgentSettingsStore.Settings settings, List<Turn> turns, List<ToolSpec> tools) {
        if (!settings.configured()) {
            throw new LlmException("还没有配置模型，先去「设置」里填 API key。");
        }

        HttpResponse<String> res;
        try {
            res = http.send(buildRequest(settings, turns, tools),
                    HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("调用模型时被中断。", e);
        } catch (IOException e) {
            // 最常见的是 baseUrl 写错或没网。把底层原因带上，否则用户只能看到「失败」。
            throw new LlmException("连不上模型服务：" + e.getMessage(), e);
        }

        if (res.statusCode() / 100 != 2) {
            throw new LlmException(explainStatus(res.statusCode(), res.body()));
        }
        return parseReply(res.body());
    }

    /**
     * 流式发一轮：POST 同一地址、body 与非流式一致但多一个 {@code "stream": true}，
     * 然后用 SSE 逐行读取增量。
     *
     * <p>协议细节：
     * <ul>
     *   <li>每行 {@code data: <json>} 是一个 chunk；{@code data: [DONE]} 表示正常结束；
     *       空行、以 {@code :} 开头的注释、{@code event:} / {@code id:} / {@code retry:} 行忽略。</li>
     *   <li>正文在 {@code choices[0].delta.content}，非空时立刻回调 {@link StreamSink#delta}；
     *       返回的 {@link Reply#content()} 是全部增量拼起来的完整正文。</li>
     *   <li>工具调用在 {@code choices[0].delta.tool_calls[]}：{@code index} 标识是哪一个调用
     *       （多个调用可以交错），{@code id} / {@code function.name} /
     *       {@code function.arguments} 都可能分片到达，按 index 各自拼接，最后按 index 顺序返回。</li>
     *   <li>兼容兜底：提供方若忽略 {@code stream} 直接回普通 JSON（{@code choices[0].message}），
     *       读到 EOF 后按非流式解析，并把整段正文回调给 sink。</li>
     * </ul>
     *
     * <p><b>取消</b>：读每一行之前、回调每一个 delta 之前都检查 {@link StreamSink#cancelled()}；
     * 一旦为 true 就立刻停止读取并关闭流，返回**已累积**的部分（工具调用可能不完整，由调用方
     * 丢弃工具轮）。取消不抛异常——用户点「停止」不是错误。
     *
     * <p><b>为什么回调完还要立刻查一次取消</b>：只在一行开头查的话，sink 在某个 delta 里取消后，
     * 代码会先阻塞在下一行 {@code readLine()} 上等服务商继续吐字，用户就会觉得「点了停止还在等」。
     */
    @Override
    public Reply stream(AgentSettingsStore.Settings settings, List<Turn> turns,
                        List<ToolSpec> tools, StreamSink sink) {
        if (!settings.configured()) {
            throw new LlmException("还没有配置模型，先去「设置」里填 API key。");
        }
        if (sink.cancelled()) {
            // 调用前就已经按了「停止」：连请求都不用发
            return new Reply(null, List.of());
        }

        HttpResponse<InputStream> res;
        try {
            res = http.send(buildRequest(settings, turns, tools, true),
                    HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("调用模型时被中断。", e);
        } catch (IOException e) {
            throw new LlmException("连不上模型服务：" + e.getMessage(), e);
        }

        InputStream body = res.body();
        if (body == null) {
            body = InputStream.nullInputStream();
        }
        try {
            if (res.statusCode() / 100 != 2) {
                String raw = "";
                try {
                    raw = new String(body.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                    // 错误原文读不到也不影响把状态码翻成人话
                }
                throw new LlmException(explainStatus(res.statusCode(), raw));
            }
            return readStream(body, sink);
        } finally {
            // 正常读完、[DONE]、取消、抛错，所有路径都要把底层连接还回去；
            // 提前关闭正是「取消后不再等服务商继续发」的关键。关闭失败不影响已有回复。
            try {
                body.close();
            } catch (IOException ignored) {
                // HttpClient 最终会回收连接
            }
        }
    }

    /**
     * 拉服务商的可用模型列表（OpenAI 兼容的 {@code GET {baseUrl}/models}）。
     *
     * <p><b>为什么要有这个</b>：型号名会下线。2026-10-25 用户先后填了
     * {@code qwen-vl-max}（已下线）和 {@code Qwen3.8-Flash}（不存在），两次都只拿到
     * 一句 {@code model_not_found} —— 而「现在到底有哪些能用的」只有问服务商才知道。
     * 让人手打型号就是在赌。
     *
     * <p>返回的 id **按字母序**排好：服务商的顺序不稳定，每次刷新都换位置很难扫。
     */
    public List<String> listModels(AgentSettingsStore.Settings settings) {
        if (!settings.configured()) {
            throw new LlmException("还没有配置模型，先去「设置」里填 API key。");
        }

        String url = trimTrailingSlash(settings.baseUrl()) + "/models";
        HttpRequest req = HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + settings.apiKey())
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> res;
        try {
            res = http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("拉模型列表时被中断。", e);
        } catch (IOException e) {
            throw new LlmException("连不上模型服务：" + e.getMessage(), e);
        }

        if (res.statusCode() / 100 != 2) {
            throw new LlmException("拉模型列表失败：" + explainStatus(res.statusCode(), res.body()));
        }

        JsonNode root = readTreeOrEmptyObject(res.body());
        JsonNode data = root.get("data");
        if (data == null || !data.isArray()) {
            // 有的服务商不实现 /models。这是「服务商不支持」，不是我们的错，
            // 但要说得让人能判断：那就手动填型号。
            throw new LlmException(
                    "这个服务商没有返回模型列表（它可能不支持 GET /models）。请手动填写型号名。");
        }

        List<String> ids = new java.util.ArrayList<>();
        for (JsonNode n : data) {
            JsonNode id = n.get("id");
            if (id != null && !id.asText().isBlank()) {
                ids.add(id.asText());
            }
        }
        java.util.Collections.sort(ids);
        return ids;
    }

    private static String trimTrailingSlash(String s) {
        String out = s == null ? "" : s.trim();
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private HttpRequest buildRequest(AgentSettingsStore.Settings s, List<Turn> turns, List<ToolSpec> tools) {
        return buildRequest(s, turns, tools, false);
    }

    /**
     * 拼 chat completions 请求。
     *
     * <p>{@code stream=false} 时序列化结果与历史版本**完全一致**（不写 {@code "stream": false}，
     * 免得给不认识的提供方塞多余字段）；{@code stream=true} 时只在 model 后多一个
     * {@code "stream": true}，其余 messages / tools / tool_choice 逐字段相同——
     * 流式与非流式必须是同一份请求，否则「换流式后行为变了」很难排查。
     */
    private HttpRequest buildRequest(AgentSettingsStore.Settings s, List<Turn> turns,
                                     List<ToolSpec> tools, boolean stream) {
        ObjectNode body = json.createObjectNode();
        body.put("model", s.model());
        if (stream) {
            body.put("stream", true);
        }

        ArrayNode msgs = body.putArray("messages");
        for (Turn t : turns) {
            ObjectNode m = msgs.addObject();
            m.put("role", t.role());
            if (t.hasImages()) {
                // 多模态：content 是一个 parts 数组。文字在前、图片在后——
                // 有些提供方对顺序敏感，文字在前更稳。
                ArrayNode parts = m.putArray("content");
                if (t.content() != null && !t.content().isBlank()) {
                    ObjectNode tp = parts.addObject();
                    tp.put("type", "text");
                    tp.put("text", t.content());
                }
                for (String url : t.images()) {
                    ObjectNode ip = parts.addObject();
                    ip.put("type", "image_url");
                    ip.putObject("image_url").put("url", url);
                }
            } else if (t.content() != null) {
                m.put("content", t.content());
            } else if (!"assistant".equals(t.role())) {
                m.put("content", "");
            }
            if (t.toolCalls() != null && !t.toolCalls().isEmpty()) {
                ArrayNode calls = m.putArray("tool_calls");
                for (ToolCall c : t.toolCalls()) {
                    ObjectNode oc = calls.addObject();
                    oc.put("id", c.id());
                    oc.put("type", "function");
                    ObjectNode fn = oc.putObject("function");
                    fn.put("name", c.name());
                    fn.put("arguments", c.argumentsJson() == null ? "{}" : c.argumentsJson());
                }
            }
            if (t.toolCallId() != null) {
                m.put("tool_call_id", t.toolCallId());
            }
        }

        if (tools != null && !tools.isEmpty()) {
            ArrayNode arr = body.putArray("tools");
            for (ToolSpec spec : tools) {
                ObjectNode t = arr.addObject();
                t.put("type", "function");
                ObjectNode fn = t.putObject("function");
                fn.put("name", spec.name());
                fn.put("description", spec.description());
                fn.set("parameters", readTreeOrEmptyObject(spec.parametersJson()));
            }
            body.put("tool_choice", "auto");
        }

        String url = s.baseUrl().replaceAll("/+$", "") + "/chat/completions";
        // ObjectNode 序列化不会真的失败（里面全是 JSON 节点）；但 writeValueAsString
        // 声明了受检异常，这里如实转成运行时错误并带上原文，而不是硬吞。
        String payload;
        try {
            payload = json.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("请求体序列化失败", e);
        }
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + s.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(payload, java.nio.charset.StandardCharsets.UTF_8))
                .build();
    }

    /**
     * 逐行读流：SSE 与「提供方忽略 stream 的普通 JSON」都在这里分流。
     *
     * <p>读流过程中的 IO 异常、解析异常与业务异常统一在这里收口：已经取消就返回已累积的部分，
     * 否则翻成中文 {@link LlmException}。
     */
    private Reply readStream(InputStream body, StreamSink sink) {
        StringBuilder content = new StringBuilder();
        Map<Integer, ToolCallDraft> drafts = new TreeMap<>();
        StringBuilder plainBody = new StringBuilder();
        boolean sawSse = false;

        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(body, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (sink.cancelled()) {
                    break;
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.startsWith("data:")) {
                    sawSse = true;
                    String payload = trimmed.substring("data:".length()).trim();
                    if (payload.isEmpty()) {
                        continue;
                    }
                    if ("[DONE]".equals(payload)) {
                        break;
                    }
                    JsonNode chunk;
                    try {
                        chunk = json.readTree(payload);
                    } catch (IOException e) {
                        if (sink.cancelled()) {
                            return assemble(content, drafts);
                        }
                        throw new LlmException(
                                "模型流式返回的数据块不是合法 JSON：" + abbreviate(payload), e);
                    }
                    if (chunk == null || !chunk.isObject()) {
                        if (sink.cancelled()) {
                            return assemble(content, drafts);
                        }
                        throw new LlmException(
                                "模型流式返回的数据块不是 JSON 对象：" + abbreviate(payload));
                    }
                    handleChunk(chunk, content, drafts, sink);
                    if (sink.cancelled()) {
                        // 回调里用户点了「停止」：立刻停，不再读下一行（更不能阻塞在 readLine 上）
                        break;
                    }
                } else if (trimmed.startsWith(":")
                        || trimmed.startsWith("event:")
                        || trimmed.startsWith("id:")
                        || trimmed.startsWith("retry:")) {
                    // SSE 的注释与其他字段行：不是正文
                } else {
                    // 没有 data: 前缀：提供方多半忽略了 stream，直接回了一个普通 JSON。
                    // 攒到 EOF 再整体解析（JSON 可能是跨行缩进的）。
                    if (plainBody.length() > 0) {
                        plainBody.append('\n');
                    }
                    plainBody.append(line);
                }
            }

            if (!sawSse && plainBody.length() > 0) {
                Reply reply = parseReply(plainBody.toString());
                if (reply.content() != null && !reply.content().isEmpty() && !sink.cancelled()) {
                    sink.delta(reply.content());
                }
                return reply;
            }
            if (!sawSse) {
                // 200 但既不是 SSE 也没有任何 JSON：多半是服务商/网关异常，别静默当成空回答
                throw new LlmException("模型没有返回任何内容。");
            }
            return assemble(content, drafts);
        } catch (IOException e) {
            if (sink.cancelled()) {
                return assemble(content, drafts);
            }
            throw new LlmException("读取模型流式响应失败：" + e.getMessage(), e);
        } catch (LlmException e) {
            if (sink.cancelled()) {
                return assemble(content, drafts);
            }
            throw e;
        }
    }

    /**
     * 处理一个 SSE 数据块：只做「解析并累积」，不负责读流；异常由 {@link #readStream} 统一收口。
     */
    private void handleChunk(JsonNode chunk, StringBuilder content,
                             Map<Integer, ToolCallDraft> drafts, StreamSink sink) {
        JsonNode error = chunk.get("error");
        if (error != null && !error.isNull() && !(error.isObject() && error.isEmpty())) {
            JsonNode message = error.path("message");
            throw new LlmException(message.isTextual()
                    ? "模型服务报错：" + message.asText()
                    : "模型服务报错：" + error);
        }
        JsonNode choices = chunk.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            // 只带 usage 的收尾块（choices=[]）很常见，没有正文也没有工具调用
            return;
        }
        JsonNode delta = choices.get(0).get("delta");
        if (delta == null || !delta.isObject()) {
            // 不带 delta 的块（比如只有 finish_reason），忽略
            return;
        }
        accumulateToolCalls(delta.get("tool_calls"), drafts);
        JsonNode contentNode = delta.get("content");
        if (contentNode == null || !contentNode.isTextual()) {
            return;
        }
        String piece = contentNode.asText();
        if (piece.isEmpty()) {
            return;
        }
        // 每回调一个 delta 之前再查一次：取消可能来自另一个线程（用户点停止 / 连接断开）
        if (sink.cancelled()) {
            return;
        }
        content.append(piece);
        sink.delta(piece);
    }

    /**
     * 把 {@code delta.tool_calls[]} 拼进按 index 归类的草稿里。
     *
     * <p>流式协议里一个工具调用会被拆成多块：{@code index} 标识是哪一个调用（多个调用可以交错），
     * {@code id} / {@code function.name} / {@code function.arguments} 都可能分片到达，
     * 必须按 index 各自做字符串拼接。arguments 拼完才是完整的 JSON 对象字符串。
     */
    private void accumulateToolCalls(JsonNode toolCalls, Map<Integer, ToolCallDraft> drafts) {
        if (toolCalls == null || !toolCalls.isArray()) {
            return;
        }
        for (int i = 0; i < toolCalls.size(); i++) {
            JsonNode tc = toolCalls.get(i);
            if (tc == null || !tc.isObject()) {
                continue;
            }
            JsonNode indexNode = tc.get("index");
            // 标准提供方一定带 index；个别实现漏了就退化成数组下标（单工具场景仍然正确）
            int index = indexNode != null && indexNode.canConvertToInt() ? indexNode.asInt() : i;
            ToolCallDraft draft = drafts.computeIfAbsent(index, k -> new ToolCallDraft());
            appendIfText(tc.get("id"), draft.id);
            JsonNode fn = tc.get("function");
            if (fn != null && fn.isObject()) {
                appendIfText(fn.get("name"), draft.name);
                appendIfText(fn.get("arguments"), draft.arguments);
            }
        }
    }

    private static void appendIfText(JsonNode node, StringBuilder out) {
        if (node != null && node.isTextual()) {
            out.append(node.asText());
        }
    }

    /**
     * 把累积的正文与工具调用草稿收成 {@link Reply}。
     *
     * <p>没收到任何正文时 content 给 null（与 {@link #parseReply} 对 {@code "content": null}
     * 的处理保持一致，调用方按 {@link Reply} 的约定判空即可）；
     * 没收到任何 id 时按 index 兜底成 {@code call_<index>}（与 {@link #parseReply} 的兜底一致）；
     * arguments 一片都没来时给 {@code "{}"}（无参工具）。
     */
    private Reply assemble(StringBuilder content, Map<Integer, ToolCallDraft> drafts) {
        List<ToolCall> calls = new ArrayList<>();
        for (Map.Entry<Integer, ToolCallDraft> e : drafts.entrySet()) {
            ToolCallDraft d = e.getValue();
            calls.add(new ToolCall(
                    d.id.length() == 0 ? "call_" + e.getKey() : d.id.toString(),
                    d.name.toString(),
                    d.arguments.length() == 0 ? "{}" : d.arguments.toString()));
        }
        return new Reply(content.length() == 0 ? null : content.toString(), calls);
    }

    /** 错误信息里引用坏数据时截短，避免把整段响应糊到界面上。 */
    private static String abbreviate(String raw) {
        String s = raw == null ? "" : raw.strip();
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    /** 流式 tool_calls 按 index 累积时的一格草稿。 */
    private static final class ToolCallDraft {
        final StringBuilder id = new StringBuilder();
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }

    private JsonNode readTreeOrEmptyObject(String raw) {
        try {
            JsonNode n = json.readTree(raw == null || raw.isBlank() ? "{}" : raw);
            return n != null && n.isObject() ? n : json.createObjectNode();
        } catch (IOException e) {
            // 工具定义的 schema 是我们自己写的常量，坏了属于编码错误。
            // 这里不静默吞：写成非法 schema 会让模型看不到参数说明，行为莫名其妙。
            throw new IllegalStateException("工具的 parameters 不是合法 JSON: " + raw, e);
        }
    }

    private Reply parseReply(String body) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (IOException e) {
            throw new LlmException("模型返回的不是 JSON。", e);
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            // 有些提供方把错误放在 200 的 body 里（比如 {error:{message}}）。
            JsonNode err = root.path("error").path("message");
            throw new LlmException(err.isTextual()
                    ? "模型服务报错：" + err.asText()
                    : "模型没有返回 choices。");
        }
        JsonNode message = choices.get(0).path("message");
        String content = message.hasNonNull("content") ? message.get("content").asText() : null;

        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode c : message.path("tool_calls")) {
            JsonNode fn = c.path("function");
            calls.add(new ToolCall(
                    c.path("id").asText("call_" + calls.size()),
                    fn.path("name").asText(""),
                    fn.path("arguments").asText("{}")));
        }
        return new Reply(content, calls);
    }

    /**
     * 把 HTTP 错误翻成一句人能读懂的话。
     *
     * 三个最常见的：401 key 错、404 baseUrl 错、429 限流。除此之外原样带上 body 的前一段
     * ——不同提供方的错误体形状各异，猜不如给原文。
     */
    private String explainStatus(int status, String body) {
        String hint = switch (status) {
            case 401, 403 -> "API key 不对或没有权限。";
            // 404 有两种常见原因，**必须都说出来**：地址错，或者型号不存在。
            // 2026-10-25 实测：用户把 qwen-vl-max 填进百炼，返回的是
            // {"error":{"message":"Model not exist."}} —— 地址完全正确。
            // 只说「baseUrl 可能写错了」会把人往错误的方向带。
            case 404 -> "接口返回 404：多半是**型号名不存在**（服务商会下线旧型号），其次是 baseUrl 写错（它应当以 /v1 这类版本号结尾，且不带 /chat/completions）。下面原文里的 message 会说明是哪一种。";
            case 429 -> "被限流了，等一会儿再试。";
            default -> null;
        };
        String snippet = body == null ? "" : body.strip();
        if (snippet.length() > 300) {
            snippet = snippet.substring(0, 300) + "…";
        }
        return hint == null
                ? "模型服务返回 " + status + "：" + snippet
                : "模型服务返回 " + status + "：" + hint + " 原文：" + snippet;
    }
}
