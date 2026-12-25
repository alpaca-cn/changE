package com.change.p6;

import com.change.agent.AgentChatService;
import com.change.config.OrmColumnSupport;
import com.change.domain.AppUser;
import com.change.domain.Meal;
import com.change.domain.WorkoutSession;
import com.change.repo.AppUserRepo;
import com.change.service.ChangeLogService;
import com.change.security.CurrentUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P6：MySQL 运行时的真机集成测试（**需要本地 MySQL 8**，默认不跑）。
 *
 * <p>为什么必须单独一条、而不是只在 SQLite 上跑：SQLite 与 MySQL 的差异全在方言层
 * （BIGINT/ AUTO_INCREMENT、DATETIME(6)、BIT(1)、TEXT、DATE、唯一索引大小写、派生表别名、
 * {@code last_insert_rowid} / {@code LAST_INSERT_ID}、JDBC 读回 java.sql.Date）。这些在
 * SQLite 测试里全部测不到——本轮真机就抓出了 6 处。
 *
 * <p>启用方式（见 README / P6 报告）：
 * <pre>
 *   CHANGE_MYSQL_TEST=1 mvn -o test -Dtest=MySqlProfileIT
 *   （连接参数读 MySQL_URL / MySQL_USER / MySQL_PASSWORD，默认 dev 栈 127.0.0.1:3308/change）
 * </pre>
 * 不设 {@code CHANGE_MYSQL_TEST} 时整类跳过，`mvn test` 仍然是纯 SQLite。
 *
 * <p>它假定目标库已由 Flyway 迁移过（应用启动时跑过），只做只读 + 可回滚的写入验证；
 * 用独立用户避免污染。
 */
@SpringBootTest
// 不能叠 "test" profile：测试目录的 application.properties 把数据目录指到 target/data、
// 并在 application-test.yml 里开了 open-all；这里只激活 mysql，数据目录用独立临时目录。
@ActiveProfiles("mysql")
@EnabledIfEnvironmentVariable(named = "CHANGE_MYSQL_TEST", matches = "1")
@TestPropertySource(properties = {
        "spring.datasource.url=${MySQL_URL:jdbc:mysql://127.0.0.1:3308/change?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false}",
        "spring.datasource.username=${MySQL_USER:change}",
        "spring.datasource.password=${MySQL_PASSWORD:change}",
        "change.exercise.import-on-startup=false",
        "change.redis.enabled=false",
})
class MySqlProfileIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired OrmColumnSupport orm;
    @Autowired ChangeLogService changeLog;
    @Autowired AgentChatService agentChat;
    @Autowired AppUserRepo users;

    @Test
    void 迁移在_MySQL_上完整跑到_V18(){ 
        List<String> versions = jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank",
                String.class);
        assertThat(versions).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9",
                "10", "11", "12", "13", "14", "15", "16", "17", "18");
    }

    @Test
    void 种子数据完整_17_块肌群_876_动作_35_食物(){
        // 17 个顶级肌群 + V11 加的 10 个子部位 = 27 行（SQLite 与 MySQL 同一份种子）
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM muscle_group", Integer.class)).isEqualTo(27);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM muscle_group WHERE parent_en IS NULL", Integer.class)).isEqualTo(17);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM exercise WHERE source_id LIKE 'free-exercise-db:%'", Integer.class))
                .isEqualTo(876);
        // 长文本列（instructions / instructions_zh）真的写进去了：@JdbcTypeCode(LONGVARCHAR) → text
        assertThat(jdbc.queryForObject(
                "SELECT MAX(CHAR_LENGTH(instructions)) FROM exercise", Integer.class))
                .isGreaterThan(3000);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM exercise WHERE instructions_zh IS NOT NULL", Integer.class))
                .isEqualTo(871);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM food WHERE user_id IS NULL", Integer.class))
                .isGreaterThanOrEqualTo(35);
    }

    @Test
    void 自增主键回读与时间戳形状_SQLite_版一致(){
        assertThat(orm.isMysql()).isTrue();
        String email = "p6-it-" + System.nanoTime() + "@test.local";
        AppUser u = new AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = LocalDateTime.of(2026, 12, 21, 13, 0, 0);
        u = users.save(u);
        assertThat(u.id).isPositive();

        // OrmColumnSupport 插入（chat_session 的落库路径）返回自增 id，而不是 0
        long userId = u.id;
        var s = agentChat.createSession(userId, "MySQL IT 会话");
        assertThat(s.id()).isPositive();
        var s2 = agentChat.createSession(userId, "第二条");
        assertThat(s2.id()).isGreaterThan(s.id());

        // 会话列表/消息 createdAt 必须是 ISO（T 分隔），不是 MySQL 默认的空格形式
        var list = agentChat.listSessions(userId);
        assertThat(list).isNotEmpty();
        assertThat(list.get(0).createdAt()).contains("T");
        assertThat(list.get(0).updatedAt()).contains("T");
        var msgs = agentChat.messages(userId, s.id(), 1, 50);
        assertThat(msgs.items()).isEmpty();
    }

    @Test
    void 变更日志_回退_在_MySQL_上真的能写回_且列白名单来自元数据(){
        long userId = insertUser();
        asUser(userId);
        try {
            // body_metric 是 ChangeLogService.ALLOWED_TABLES 里的表：insert → undo（物理删除）
            jdbc.update("INSERT INTO body_metric(measured_on, metric_type, value, unit, note, user_id) "
                    + "VALUES (?,?,?,?,?,?)", LocalDate.of(2026, 12, 21), "weight", 70.0, "kg", "it", userId);
            long id = jdbc.queryForObject("SELECT MAX(id) FROM body_metric WHERE user_id = ?", Long.class, userId);
            changeLog.recordInsert("body_metric", id,
                    Map.of("measured_on", "2026-12-21", "metric_type", "weight", "value", 70.0, "unit", "kg"),
                    ChangeLogService.ALLOWED_ORIGINS.get(0), null);
            long logId = jdbc.queryForObject(
                    "SELECT MAX(id) FROM change_log WHERE target_table = 'body_metric' AND target_id = ?",
                    Long.class, id);
            // 能取到可写列（真实存在且非主键）：metadata 路径在 MySQL 上工作
            assertThat(orm.writableColumns("body_metric")).contains("measured_on", "metric_type", "value", "unit", "note");
            changeLog.undo(logId);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM body_metric WHERE id = ?", Integer.class, id))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT undone FROM change_log WHERE id = ?", Integer.class, logId))
                    .isEqualTo(1);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void update_回退按列写回_在_MySQL_上生效(){
        long userId = insertUser();
        asUser(userId);
        try {
            jdbc.update("INSERT INTO workout_session(session_date, title, note, user_id) VALUES (?,?,?,?)",
                    LocalDate.of(2026, 12, 21), "原训练", "原备注", userId);
            long id = jdbc.queryForObject("SELECT MAX(id) FROM workout_session WHERE user_id = ?", Long.class, userId);
            Map<String, Object> before = new java.util.LinkedHashMap<>();
            before.put("session_date", "2026-12-21");
            before.put("title", "原训练");
            before.put("note", "原备注");
            jdbc.update("UPDATE workout_session SET title = ?, note = ? WHERE id = ?", "改过的标题", "改过的备注", id);
            changeLog.recordUpdate("workout_session", id, before,
                    Map.of("session_date", "2026-12-21", "title", "改过的标题", "note", "改过的备注"),
                    "user", null);
            long logId = jdbc.queryForObject(
                    "SELECT MAX(id) FROM change_log WHERE target_table = 'workout_session' AND target_id = ?",
                    Long.class, id);
            changeLog.undo(logId);
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT title, note FROM workout_session WHERE id = ?", id);
            assertThat(row.get("title")).isEqualTo("原训练");
            assertThat(row.get("note")).isEqualTo("原备注");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private long insertUser() {
        AppUser u = new AppUser();
        u.email = "p6-it-" + System.nanoTime() + "@test.local";
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = LocalDateTime.now();
        return users.save(u).id;
    }

    private static void asUser(long userId) {
        AppUser u = new AppUser();
        u.id = userId;
        u.role = AppUser.ROLE_USER;
        u.enabled = true;
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(u, null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }
}
