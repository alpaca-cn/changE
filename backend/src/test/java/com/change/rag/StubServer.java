package com.change.rag;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 本地 HTTP 桩：把「外部服务」缩成一个随机端口的进程内 server（{@code 127.0.0.1:0}）。
 *
 * <p><b>为什么不用 MockWebServer / WireMock</b>：它们是额外依赖，而 JDK 自带的
 * {@code com.sun.net.httpserver.HttpServer} 足够。RAG 这层要验证的本来就是「发出去的
 * HTTP 请求长什么样、回来的响应怎么解析、非 2xx 怎么翻成人话」——这些只有让真实的
 * JDK HttpClient 走一遍本地 socket 才测得出来。mock 掉 HttpClient 等于把要测的东西测没了。
 *
 * <p><b>为什么端口用 0</b>：多个 agent / 多次运行可能并行，固定端口会撞；0 让系统分配，
 * 测试结束在 {@code @AfterEach} 里 {@code close()} 关掉，不留下监听端口。
 *
 * <p>一个测试一个桩：{@link #respond(Responder)} 换应答逻辑，{@link #requests()} 看实际
 * 收到的请求（方法、路径、查询串、Authorization、Content-Type、body 原文）。需要
 * 「第一次 400 第二次 200」这类分支时，在 responder 里自己看请求 body 或计数即可。
 */
final class StubServer implements AutoCloseable {

    /** 收到的一次请求。body 按 UTF-8 读出；HEAD 请求的 body 是空串。 */
    record Request(String method, String path, String query, String authorization,
                   String contentType, String body) {

        boolean is(String method, String path) {
            return this.method.equals(method) && this.path.equals(path);
        }
    }

    /** 桩的应答。{@code body} 为 null 或空串时不写响应体（HEAD / 204 用得上）。 */
    record Response(int status, String body) {
    }

    /** 应答逻辑。允许抛异常：桩会把它翻成 500，测试里就能看到「responder 炸了」而不是超时。 */
    @FunctionalInterface
    interface Responder {
        Response handle(Request request) throws Exception;
    }

    private final HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile Responder responder =
            req -> new Response(404, "{\"error\":\"stub: 还没有设置 responder\"}");

    StubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 根 context 兜住所有路径：/v1/embeddings、/v1/chat/completions、/knowledge_chunks/... 都走这里
        server.createContext("/", exchange -> {
            Request req = new Request(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(),
                    exchange.getRequestURI().getRawQuery(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            requests.add(req);

            Response resp;
            try {
                resp = responder.handle(req);
            } catch (Exception e) {
                resp = new Response(500, "{\"error\":\"stub responder 抛异常："
                        + e.getClass().getSimpleName() + "\"}");
            }

            boolean head = "HEAD".equals(req.method());
            byte[] out = resp.body() == null || resp.body().isEmpty()
                    ? new byte[0] : resp.body().getBytes(StandardCharsets.UTF_8);
            if (!head && out.length > 0) {
                exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            }
            if (head || out.length == 0) {
                // -1 = 没有响应体；HEAD 必须这样回，否则 HttpClient 会当成畸形响应
                exchange.sendResponseHeaders(resp.status(), -1);
            } else {
                exchange.sendResponseHeaders(resp.status(), out.length);
                exchange.getResponseBody().write(out);
            }
            exchange.close();
        });
        server.start();
    }

    void respond(Responder responder) {
        this.responder = responder;
    }

    /** 例如 {@code http://127.0.0.1:53211}（不带结尾斜杠）。 */
    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 按收到顺序返回的请求快照。 */
    List<Request> requests() {
        return new ArrayList<>(requests);
    }

    /** 只取某个「方法 + 路径」的请求（不含查询串），用来数某类调用发生了几次。 */
    List<Request> requests(String method, String path) {
        return requests().stream().filter(r -> r.is(method, path)).toList();
    }

    Request lastRequest() {
        List<Request> all = requests();
        if (all.isEmpty()) {
            throw new AssertionError("桩没有收到任何请求");
        }
        return all.get(all.size() - 1);
    }

    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

    @Override
    public void close() {
        // 幂等：连不上用例会先主动 close 再在 @AfterEach 再关一次
        if (closed.compareAndSet(false, true)) {
            // delay=0：不等待仍在处理的 exchange（超时用例里 responder 可能还在 sleep）
            server.stop(0);
        }
    }
}
