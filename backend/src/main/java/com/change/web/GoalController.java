package com.change.web;

import com.change.service.GoalService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 每日营养目标的入口（P9）。
 *
 * <p>三个动作：读（GET）、整行保存（PUT）、清空（DELETE）。全部只作用于当前登录用户，
 * 不接收 userId 参数——不给越权留入口。没设过时 GET 返回四个 null 的视图，不是 404。
 */
@RestController
@RequestMapping("/api/goals")
public class GoalController {

    private final GoalService goals;

    public GoalController(GoalService goals) {
        this.goals = goals;
    }

    @GetMapping
    public GoalService.GoalView current() {
        return goals.current();
    }

    /** 请求体：{@code {"kcal":2100,"protein":140,"carb":240,"fat":65}}；某项 null/省略 = 不设。 */
    @PutMapping
    public GoalService.GoalView save(@RequestBody(required = false) GoalService.GoalInput input) {
        return goals.save(input);
    }

    @DeleteMapping
    public Map<String, Object> clear() {
        goals.clear();
        return Map.of("cleared", true);
    }
}
