package com.change.repo;

import com.change.domain.UserGoal;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** 每日营养目标（每个用户最多一行）。 */
public interface UserGoalRepo extends JpaRepository<UserGoal, Long> {

    Optional<UserGoal> findByUserId(long userId);

    void deleteByUserId(long userId);
}
