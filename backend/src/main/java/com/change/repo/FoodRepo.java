package com.change.repo;

import com.change.domain.Food;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * 食物库的读入口。
 *
 * <p>这张表**没有 archived 列**（与 {@code exercise} 不同）：食物库按设计就是「直接改数据」
 * 的，不做管理界面，所以不需要「隐藏但可解析」那一层。
 */
public interface FoodRepo extends JpaRepository<Food, Long> {

    /**
     * 中文名或英文名包含关键词（英文不分大小写）。
     *
     * <p>刻意**不写** {@code OrArchivedFalse…} 那一套（{@code exercise} 上需要，
     * 这里没有 archived 概念）。空关键词的「列全部」由调用方走 {@code findAll()}。
     */
    List<Food> findByNameZhContainingOrNameEnContainingIgnoreCase(String nameZh, String nameEn);

    /**
     * 这个人能看到的食物：**公共的**（{@code user_id IS NULL}）**加上自己的**。
     *
     * <p>为什么不是「查全部」：别人的自建食物不该出现在我的搜索里 ——
     * 既会重名，也是一种数据泄漏（能看出别人在吃什么）。
     *
     * <p>为什么不是「只查自己的」：公共库是种子数据（白米饭、鸡胸肉这些常见食物），
     * 只查自己的话连米饭都搜不到。
     */
    @Query("SELECT f FROM Food f WHERE f.userId IS NULL OR f.userId = :userId ORDER BY f.id")
    List<Food> findVisibleTo(@Param("userId") Long userId);

    /** 同上，但按关键字过滤。 */
    @Query("""
            SELECT f FROM Food f
            WHERE (f.userId IS NULL OR f.userId = :userId)
              AND (LOWER(f.nameZh) LIKE LOWER(CONCAT('%', :q, '%'))
                   OR LOWER(f.nameEn) LIKE LOWER(CONCAT('%', :q, '%')))
            ORDER BY f.id
            """)
    List<Food> searchVisibleTo(@Param("userId") Long userId, @Param("q") String q);
}
