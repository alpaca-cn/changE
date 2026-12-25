package com.change.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * 一个用户的每日营养目标（P9）。
 *
 * <p>四个值都可空：{@code null} = 没设这个目标，界面不画它的进度条，
 * 而不是拿 0 冒充目标。校验（范围）在 {@code GoalService} 和 DDL 的 CHECK 各有一道：
 * 前者给用户一句能读懂的中文，后者防绕过服务层的写入。
 */
@Entity
@Table(name = "user_goal")
public class UserGoal {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    /** 每个用户唯一（库里有 ux_user_goal_user 唯一索引）。 */
    @Column(name = "user_id", nullable = false, unique = true)
    public Long userId;

    /** 每日热量目标（千卡）。 */
    @Column(name = "kcal")
    public Double kcal;

    /** 每日蛋白质目标（克）。 */
    @Column(name = "protein")
    public Double protein;

    /** 每日碳水目标（克）。 */
    @Column(name = "carb")
    public Double carb;

    /** 每日脂肪目标（克）。 */
    @Column(name = "fat")
    public Double fat;

    /** SQLite 用 LOCAL_DATE_TIME 读文本列（不加这个注解，Hibernate 在 SQLite 上读 TIMESTAMP 会报 Error parsing time stamp）。 */
    @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "updated_at", nullable = false)
    public LocalDateTime updatedAt;
}
