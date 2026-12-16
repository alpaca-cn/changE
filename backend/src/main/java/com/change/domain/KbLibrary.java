package com.change.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * 一个知识库。用户看到的「文件夹」，但**不是多租户的租户**——本项目的模型只有
 * 「个人」与「公共」两种，没有组织、团队、空间。
 *
 * <h2>两组容易混的字段</h2>
 *
 * <ul>
 *   <li>{@code userId}：谁拥有这个库。{@code NULL} 表示公共库（管理员维护），
 *       非空表示某个用户的私有库。列库时「自己的私有库 + 所有公共库」就是
 *       {@code user_id = 我 OR visibility = 'PUBLIC'}。</li>
 *   <li>{@code visibility}：这个库能不能被别人检索。{@code PUBLIC} 只有管理员能建；
 *       引用它的文档在 ES 里也带 `visibility=PUBLIC`，检索的权限过滤靠它。</li>
 * </ul>
 *
 * <p>两个字段不是冗余：公共库的 {@code userId} 是 NULL，而管理员**也可以**建
 * {@code PRIVATE} 库（{@code userId} = 管理员自己）。所以判断「谁能看」统一用
 * {@code visibility}，判断「谁能改」用 {@code userId}（公共库只归管理员）。
 */
@Entity
@Table(name = "kb_library")
public class KbLibrary {

    public static final String VISIBILITY_PUBLIC = "PUBLIC";
    public static final String VISIBILITY_PRIVATE = "PRIVATE";

    /**
     * 合法可见性白名单。**必须与 V15 的 CHECK (visibility IN (...)) 逐项一致（含顺序）**，
     * 由 SchemaTest 的枚举防漂移测试机械比对——两处手写拷贝，只改一边不会报错。
     */
    public static final java.util.List<String> VISIBILITIES =
            java.util.List.of(VISIBILITY_PUBLIC, VISIBILITY_PRIVATE);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    /** NULL = 公共库；非空 = 私有库的所有者。 */
    @Column(name = "user_id")
    public Long userId;

    @Column(nullable = false, length = 100)
    public String name;

    @Column(nullable = false, length = 20)
    public String visibility = VISIBILITY_PRIVATE;

    @Column(length = 500)
    public String description;

    /**
     * 创建时间。`@JdbcTypeCode(LOCAL_DATE_TIME)` 的理由与 {@link AppUser#createdAt}
     * 相同：SQLite 驱动默认把 LocalDateTime 存成纪元毫秒整数，读回来直接解析失败。
     */
    @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "created_at", nullable = false)
    public LocalDateTime createdAt;

    public boolean isPublic() {
        return VISIBILITY_PUBLIC.equals(visibility);
    }
}
