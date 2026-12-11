package com.change.repo;

import com.change.domain.AppUser;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * 账号的读入口。
 *
 * <p>所有按邮箱查的方法都用 {@code IgnoreCase}：库里那条唯一索引是
 * `COLLATE NOCASE`，如果这里区分大小写，就会出现「库里唯一、代码里认成两个」——
 * 登录时大小写不一样就登不进，注册时又报「已存在」，两边都说不通。
 */
public interface AppUserRepo extends JpaRepository<AppUser, Long> {

    Optional<AppUser> findByEmailIgnoreCase(String email);

    boolean existsByEmailIgnoreCase(String email);

    long countByRole(String role);
}
