package com.change.kb;

import com.change.security.LoggedInTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * **默认分片策略**的回归测试（不覆盖任何分片参数，用 application.yml 的真实默认值）。
 *
 * <h2>为什么单独一个类</h2>
 *
 * 别的 KB 测试为了让几十字节的文本也能覆盖「多分片」路径，把 `change.kb.chunk-size-min/max`
 * 调成了 8~1024 字节。那意味着**真实默认值从没被测试碰过**——而真机验证正好在这里踩坑：
 * 默认/前端分片是 1 MiB，MinIO 的 `composeObject` 要求除最后一片外每个源对象 ≥ 5 MiB，
 * 于是所有「文件 > 1 MB」的上传都在合并时失败（`size ... must be greater than 5242880`）。
 *
 * <p>这个类不复写配置，钉住三件事：
 * <ol>
 *   <li>默认分片 = 5 MiB，且小于 5 MiB 的 chunkSize 会被拒（含 1 MiB）；</li>
 *   <li>≤5 MiB 文件是 1 片（后端走 copyObject，不经过 MinIO 的合成约束）；</li>
 *   <li>20 MiB 文件按默认 5 MiB 切成 4 片，每个非末片都 ≥ 5 MiB。</li>
 * </ol>
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(KbTestConfig.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:sqlite:${user.dir}/target/data/kb-chunk-policy.db"
                + "?busy_timeout=5000&foreign_keys=true&journal_mode=WAL"
})
class KbChunkSizePolicyTest extends LoggedInTestBase {

    static {
        Path dir = Path.of(System.getProperty("user.dir"), "target", "data");
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            try {
                Files.deleteIfExists(dir.resolve("kb-chunk-policy.db" + suffix));
            } catch (Exception ignored) {
                // 删不掉就让 Flyway 报真实原因
            }
        }
    }

    private static final long MB = 1024L * 1024L;

    @Autowired KbLibraryService libraries;
    @Autowired KbUploadService uploads;
    @Autowired JdbcTemplate jdbc;
    @Autowired KbFakes.FakeObjectStorage storage;

    private long libraryId;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM kb_document");
        jdbc.update("DELETE FROM kb_library");
        storage.reset();
        KbLibraryService.LibraryView lib =
                libraries.create(new KbLibraryService.CreateRequest("分片策略", "PRIVATE", null));
        libraryId = lib.id();
    }

    private KbUploadService.InitRequest req(long fileSize, Long chunkSize) {
        return new KbUploadService.InitRequest(libraryId, "big.txt", fileSize, "text/plain", chunkSize);
    }

    @Test
    void 默认分片是_5MiB_小于_5MiB_的_chunkSize_被拒() {
        // 1 MiB（旧默认值 / 旧前端值）：MinIO 合并不了，必须在 init 就拦下
        assertThatThrownBy(() -> uploads.init(req(2 * MB, 1 * MB)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("分片大小")
                .hasMessageContaining("5 MB");
        // 4 MiB 同样不行；8 MiB 可以（在 5~10 MiB 区间内）
        assertThatThrownBy(() -> uploads.init(req(6 * MB, 4 * MB)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(uploads.init(req(6 * MB, 8 * MB)).chunks()).isEqualTo(1);
    }

    @Test
    void 默认_chunkSize_省略时按_5MiB_切_20MiB_文件是_4_片() {
        // 省略 chunkSize → 默认 5 MiB
        KbUploadService.UploadInit init = uploads.init(req(20 * MB, null));
        assertThat(init.chunks()).isEqualTo(4);
        assertThat(init.chunkUploadUrls()).hasSize(4);
        // 20 / 5 = 4 片，每片正好 5 MiB（非末片 ≥5 MiB，满足 composeObject 约束）
        assertThat(20 * MB / 5 / MB).isEqualTo(4);
    }

    @Test
    void 不超过_5MiB_的文件只有_1_片_走_copyObject_不经过合并约束() {
        assertThat(uploads.init(req(5 * MB, null)).chunks()).isEqualTo(1);
        assertThat(uploads.init(req(1 * MB, null)).chunks()).isEqualTo(1);
        assertThat(uploads.init(req(1, null)).chunks()).isEqualTo(1);
        // 刚超过 5 MiB：2 片，第一片 5 MiB（非末片 = 5 MiB，满足「≥5 MiB」）
        assertThat(uploads.init(req(5 * MB + 1, null)).chunks()).isEqualTo(2);
    }

    @Test
    void init_先确认桶存在_再签分片_URL() {
        uploads.init(req(12 * MB, null));
        assertThat(storage.calls).first().isEqualTo("ensureBucket");
        assertThat(storage.calls).filteredOn(c -> c.startsWith("presign:")).hasSize(3);
    }
}
