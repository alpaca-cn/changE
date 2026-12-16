package com.change.kb.storage;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MinIO 适配层的**离线**测试。
 *
 * <h2>能离线测什么、不能测什么</h2>
 *
 * <ul>
 *   <li><b>能测：预签名 URL 的形状</b>。签名是纯本地计算（只要客户端显式设了 region，
 *       就不会去问 {@code ?location}），所以不连 MinIO 也能断言：host 用的是公网地址、
 *       路径是 path-style 的 {@code /{bucket}/{key}}、过期时间进了 {@code X-Amz-Expires}、
 *       签名参数在。这几项一旦错，浏览器拿到的就是 403 或连不上的地址。</li>
 *   <li><b>不能测：真实签名是否被 MinIO 接受、compose/copy 的线上行为</b>。那需要真的
 *       MinIO 或 MinIO 协议桩。本项目当前不允许起容器，所以这里如实留白——
 *       {@code compose}/{@code read}/{@code remove} 的逻辑由 FakeObjectStorage 在
 *       Service 层测试覆盖，真机验证记在交接待办里。</li>
 * </ul>
 *
 * <p>测试里 endpoint 用不可解析的 {@code minio.invalid}：只要实现偷偷联网（比如没设
 * region 导致去查 bucket location），这里会立刻超时/失败，而不是「碰巧连上了」。
 */
class MinioObjectStorageTest {

    private static final String BUCKET = "change-kb";
    private static final String KEY = "kb/3/2026/u_abc123.pdf.part.1";

    private static MinioObjectStorage storage(String endpoint, String publicEndpoint) {
        return new MinioObjectStorage(endpoint, "changeadmin", "changeadmin123",
                BUCKET, publicEndpoint, "us-east-1");
    }

    @Test
    void 预签名用公网地址_且不产生网络请求() {
        MinioObjectStorage s = storage("http://minio.invalid:9000", "https://change.example.com");

        String url = s.presignedPutUrl(KEY, Duration.ofMinutes(15));

        assertThat(url).startsWith("https://change.example.com/" + BUCKET + "/" + KEY + "?");
        assertThat(url).contains("X-Amz-Expires=900");
        assertThat(url).contains("X-Amz-Signature=");
        assertThat(url).contains("X-Amz-Algorithm=AWS4-HMAC-SHA256");
        // 公网地址是浏览器访问的；内网 endpoint 绝不能出现在给浏览器的 URL 里
        assertThat(url).doesNotContain("minio.invalid");
    }

    @Test
    void 未配公网地址时退回_endpoint_本地开发直连端口() {
        MinioObjectStorage s = storage("http://127.0.0.1:9100", "");

        String url = s.presignedPutUrl(KEY, Duration.ofMinutes(15));

        assertThat(url).startsWith("http://127.0.0.1:9100/" + BUCKET + "/" + KEY + "?");
        assertThat(url).contains("X-Amz-Expires=900");
        assertThat(url).contains("X-Amz-Signature=");
    }

    @Test
    void 预签名的过期时间跟着参数走() {
        MinioObjectStorage s = storage("http://127.0.0.1:9100", "");

        assertThat(s.presignedPutUrl(KEY, Duration.ofMinutes(5))).contains("X-Amz-Expires=300");
        assertThat(s.presignedPutUrl(KEY, Duration.ofMinutes(30))).contains("X-Amz-Expires=1800");
    }

    @Test
    void 不同分片得到不同签名() {
        MinioObjectStorage s = storage("http://127.0.0.1:9100", "");

        String a = s.presignedPutUrl(KEY, Duration.ofMinutes(15));
        String b = s.presignedPutUrl(KEY.replace("part.1", "part.2"), Duration.ofMinutes(15));

        assertThat(a).isNotEqualTo(b);
        // 签名只与对象路径、过期时间等有关；同一路径同一有效期应稳定（便于排查/缓存）
        assertThat(s.presignedPutUrl(KEY, Duration.ofMinutes(15))).isEqualTo(a);
    }

    @Test
    void 合并空分片或空目标在本地就拒绝_不碰网络() {
        MinioObjectStorage s = storage("http://minio.invalid:9000", "");

        assertThatThrownBy(() -> s.compose(List.of(), "kb/3/x.pdf"))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("分片");
        assertThatThrownBy(() -> s.compose(List.of("a"), "  "))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("目标");
    }

    @Test
    void 清理空前缀是无害的空操作() {
        MinioObjectStorage s = storage("http://minio.invalid:9000", "");

        // 没有任何网络请求：空前缀直接返回，避免误删整个桶
        s.removePrefix("");
        s.removePrefix("   ");
    }
}
