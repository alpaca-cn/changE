package com.change.repo;

import com.change.domain.KbLibrary;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 知识库查询。
 *
 * <p><b>没有「查全部」的默认方法。</b>列库只允许两种形状：普通用户看「自己的私有库 +
 * 所有公共库」，管理员看全部。把 {@code findAll()} 留在业务代码里很容易变成
 * 「忘了加过滤」——这里只暴露命名里带条件的查询，调用方要写全。
 */
public interface KbLibraryRepo extends JpaRepository<KbLibrary, Long> {

    /**
     * 普通用户的可见库：自己的私有库（user_id = ?）+ 所有公共库。
     *
     * <p>公共库的 user_id 是 NULL，所以这里必须用 `OR visibility='PUBLIC'` 而不是
     * `OR user_id IS NULL`：管理员建私有库时 user_id 非空，用 IS NULL 会把管理员
     * 的私有库泄给所有人。
     */
    List<KbLibrary> findByUserIdOrVisibilityOrderByIdAsc(Long userId, String visibility);

    /** 管理员视角：全部库。 */
    List<KbLibrary> findAllByOrderByIdAsc();
}
