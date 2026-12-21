package com.change.config;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * P6：SQLite / MySQL 两边读同一列时的「形状归一」。
 *
 * <h2>为什么需要它</h2>
 *
 * 同样的日期列，两种 JDBC 驱动给 Java 的东西不一样：
 * <ul>
 *   <li>SQLite 把日期/时间戳存成 TEXT，{@code rs.getString} 得到 ISO 字符串
 *       （{@code 2026-12-21T13:28:15.9631912}）；{@code rs.getObject} 也是 String；</li>
 *   <li>MySQL 的 {@code DATE} 用 {@code rs.getObject} 得到 {@code java.sql.Date}，
 *       {@code DATETIME(6)} 得到 {@code LocalDateTime}（connector-j 9）；而
 *       {@code rs.getString} 对 DATETIME 得到的是带空格的
 *       {@code 2026-12-21 13:28:15.963191}——前端 {@code new Date(...)} 在 Safari 上
 *       解析不了空格分隔的形式，接口形状也和 SQLite 版不一致。</li>
 * </ul>
 *
 * <p>所以所有「走 JdbcTemplate 读时间列」的地方统一经过这里：日期读成 {@link LocalDate}，
 * 时间戳读成 ISO-8601 字符串（用 {@code T} 分隔），两边输出逐字一致。
 */
public final class SqlReads {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private SqlReads() {}

    /** 把 JDBC 读到的日期值（LocalDate / java.sql.Date / ISO 字符串）转成 LocalDate。 */
    public static LocalDate toLocalDate(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof LocalDate d) {
            return d;
        }
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        String s = String.valueOf(value).trim();
        if (s.length() >= 10) {
            return LocalDate.parse(s.substring(0, 10));
        }
        return LocalDate.parse(s);
    }

    /** 时间列（DATETIME/TEXT）读成 ISO-8601 字符串（{@code 2026-12-21T13:28:15.963191}）。 */
    public static String isoDateTime(ResultSet rs, String column) throws SQLException {
        Object v = rs.getObject(column);
        if (v == null) {
            return null;
        }
        if (v instanceof LocalDateTime t) {
            return t.format(ISO);
        }
        if (v instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().format(ISO);
        }
        String s = String.valueOf(v).trim();
        // MySQL 的 DATETIME 字符串是空格分隔；SQLite 存的是 T 分隔。统一成 T。
        return s.replace(' ', 'T');
    }
}
