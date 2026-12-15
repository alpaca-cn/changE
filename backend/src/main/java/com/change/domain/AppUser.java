package com.change.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * 一个账号。
 *
 * <p><b>不是多租户。</b>这里只有「一个人一个账号」，没有组织、没有团队、
 * 没有角色继承。所以权限判断只有一条：这一行数据的 {@code user_id} 是不是我。
 *
 * <p>email 在库里有 {@code COLLATE NOCASE} 的唯一索引：用户把 {@code A@b.com}
 * 和 {@code a@b.com} 当同一个，建索引时若区分大小写就会出现两个账号，
 * 而「找回密码」按邮箱查只会命中其中之一，表现为「我的密码被改了」。
 * 服务层也必须用 {@code equalsIgnoreCase} 比对，否则库里唯一、代码里认成两个。
 */
@Entity
@Table(name = "app_user")
public class AppUser {

    /** 角色。用字符串而不是枚举序号：日志与 SQL 里能直接看懂。 */
    public static final String ROLE_USER = "USER";
    public static final String ROLE_ADMIN = "ADMIN";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    /** 登录名。**入库前必须 toLowerCase**，与 NOCASE 索引配合。 */
    @Column(nullable = false, length = 190)
    public String email;

    /**
     * BCrypt 哈希。**永远不要有第二个字段存明文**。
     *
     * <p>长度给 100 而不是 60：BCrypt 的 `$2a$10$` + 53 字符正好 60，
     * 但将来换 Argon2 时它的输出更长。留余量比迁移表结构便宜。
     */
    @Column(name = "password_hash", nullable = false, length = 100)
    public String passwordHash;

    @Column(length = 50)
    public String nickname;

    @Column(nullable = false, length = 20)
    public String role = ROLE_USER;

    /**
     * 是否可登录。
     *
     * <p>不做「删除用户」：训练与饮食记录挂在 `user_id` 上，物理删用户会让
     * 那些数据变成孤儿。禁用即可，数据还在。
     */
    @Column(nullable = false)
    public boolean enabled = true;

    /**
     * 注册时间。
     *
     * <p><b>`@JdbcTypeCode(TIMESTAMP)` 不是装饰。</b>默认映射走 JDBC 的
     * {@code setTimestamp()}，而 xerial 驱动在 {@code date_class=integer}（默认）
     * 下会把它存成**纪元毫秒整数**；读回来时 Hibernate 拿整数去解析
     * {@code yyyy-MM-dd HH:mm:ss.SSS}，抛
     * {@code Unparseable date: "1797335718569"}。
     *
     * <p>这个坑在 {@code WorkoutSession.sessionDate} 上已经踩过一次
     * （见那里的注释），这里是同一个原因的第二次。
     */
    @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "created_at", nullable = false)
    public LocalDateTime createdAt;

    /** 这个账号是不是管理员。 */
    public boolean isAdmin() {
        return ROLE_ADMIN.equals(role);
    }
}
