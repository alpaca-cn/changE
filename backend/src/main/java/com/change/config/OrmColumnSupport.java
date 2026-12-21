package com.change.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * P6：给使用 {@link JdbcTemplate}（不走 Hibernate 映射）的代码提供两件数据库方言相关的小工具：
 * <b>自增主键回读</b>与<b>表结构（列/主键）查询</b>。
 *
 * <h2>1. 为什么不能直接写 {@code SELECT last_insert_rowid()}</h2>
 *
 * 那是 SQLite 的函数。MySQL 对应的语义是 {@code SELECT LAST_INSERT_ID()}，但**不能**只靠
 * 一个字符串替换：两条语句共用连接时，MySQL 的 {@code LAST_INSERT_ID()} 是「本连接上一次
 * INSERT 生成的值」，SQLite 的 {@code last_insert_rowid()} 同理——两者都要求
 * {@code INSERT} 与回读在同一个连接上。{@link JdbcTemplate} 在非事务下每次调用可能换连接，
 * 这里用 {@code KeyHolder} + JDBC 标准的 {@code RETURN_GENERATED_KEYS}：
 * 生成值挂在同一个 Statement 上，SQLite（xerial 驱动返回 last_insert_rowid）与 MySQL
 * （返回 generated_keys 第一列）都支持。
 *
 * <h2>2. 为什么运行时读 JDBC 元数据而不是 pragma_table_info</h2>
 *
 * {@link com.change.service.ChangeLogService} 回退前要用「目标表上可写的列（非主键）」
 * 做白名单校验。原实现查 SQLite 的 {@code pragma_table_info}，MySQL 没有这个表函数。
 * 最稳妥的办法是**直接问 JDBC 元数据**（{@link DatabaseMetaData#getColumns} /
 * {@link DatabaseMetaData#getPrimaryKeys}）：它由驱动翻译成各库自己的系统表查询，
 * 不需要按数据库品牌分支，也不会被列名大小写（MySQL 的 lower_case_table_names）坑到。
 *
 * <p>结果按表缓存：schema 由 Flyway 冻结，进程内不会变（与原来的缓存语义一致）。
 */
@Component
public class OrmColumnSupport {

    private final JdbcTemplate jdbc;
    private final boolean mysql;

    private final Map<String, Set<String>> writableCache = new ConcurrentHashMap<>();

    public OrmColumnSupport(JdbcTemplate jdbc,
                            @Value("${spring.datasource.driver-class-name:}") String driverClassName) {
        this.jdbc = jdbc;
        this.mysql = driverClassName != null && driverClassName.toLowerCase().contains("mysql");
    }

    /** 是否是 MySQL 运行时（供备份等只有 SQLite 实现的功能分支）。 */
    public boolean isMysql() {
        return mysql;
    }

    /**
     * 插入一行并返回自增主键（JDBC 标准 {@code RETURN_GENERATED_KEYS}，SQLite / MySQL 通用）。
     *
     * @param sql  INSERT 语句（占位符 ?）
     * @param args 绑定参数
     * @return 生成的主键；驱动拿不到时抛 {@link IllegalStateException}
     *         （而不是返回 0 让下游写错数据）
     */
    public long insertAndReturnId(String sql, Object... args) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            var map = keys.getKeys();
            if (map != null && map.size() == 1) {
                Object only = map.values().iterator().next();
                if (only instanceof Number n) {
                    key = n;
                }
            }
        }
        if (key == null) {
            throw new IllegalStateException(
                    "插入成功但驱动没有返回自增主键（" + sql.substring(0, Math.min(40, sql.length())) + "…）");
        }
        return key.longValue();
    }

    /**
     * 某张表上「可被回退写入」的列：真实存在、且不是主键（返回小写列名集合）。
     *
     * <p>走 JDBC 元数据而不是 {@code SHOW COLUMNS}/{@code pragma_table_info}：一张表一个分支
     * 等于每加一个数据库就漏一处。元数据 API 由驱动翻译，列名大小写按数据库的习惯返回
     * （MySQL 返回实际定义的大小写，SQLite 返回定义时的大小写），统一转小写后与 Java 侧
     * 的白名单键（全小写下划线）比对——两边 SQL 里列名本来就全是小写。
     */
    public Set<String> writableColumns(String table) {
        return writableCache.computeIfAbsent(table, this::loadWritableColumns);
    }

    private Set<String> loadWritableColumns(String table) {
        Set<String> pk = new LinkedHashSet<>();
        Set<String> all = new LinkedHashSet<>();
        jdbc.execute((Connection con) -> {
            DatabaseMetaData meta = con.getMetaData();
            String actual = resolveTableName(meta, con, table);
            try (var rs = meta.getColumns(con.getCatalog(), null, actual, "%")) {
                while (rs.next()) {
                    all.add(rs.getString("COLUMN_NAME"));
                }
            }
            try (var rs = meta.getPrimaryKeys(con.getCatalog(), null, actual)) {
                while (rs.next()) {
                    pk.add(rs.getString("COLUMN_NAME"));
                }
            }
            return null;
        });
        if (all.isEmpty()) {
            throw new IllegalStateException("表「" + table + "」不存在或读不到列信息");
        }
        Set<String> writable = new LinkedHashSet<>();
        for (String c : all) {
            boolean isPk = pk.stream().anyMatch(p -> p.equalsIgnoreCase(c));
            if (!isPk) {
                writable.add(c.toLowerCase());
            }
        }
        return Set.copyOf(writable);
    }

    /** 在元数据里按大小写无关找表的实际名字（MySQL lower_case_table_names 可能是 0 或 1）。 */
    private static String resolveTableName(DatabaseMetaData meta, Connection con, String table) {
        try (var rs = meta.getTables(con.getCatalog(), null, null, new String[]{"TABLE"})) {
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                if (name != null && name.equalsIgnoreCase(table)) {
                    return name;
                }
            }
        } catch (java.sql.SQLException ignored) {
            // 取不到就当原样；后续 getColumns 会给出明确结果
        }
        return table;
    }
}
