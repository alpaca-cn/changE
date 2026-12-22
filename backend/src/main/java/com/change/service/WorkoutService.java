package com.change.service;

import com.change.cache.CacheService;
import com.change.domain.Exercise;
import com.change.domain.SessionExercise;
import com.change.domain.WorkoutSession;
import com.change.domain.WorkoutSet;
import com.change.repo.ExerciseRepo;
import com.change.repo.SessionExerciseRepo;
import com.change.repo.WorkoutSessionRepo;
import com.change.repo.WorkoutSetRepo;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 写一次训练。
 *
 * <p><b>三层一个事务。</b>训练 → 动作 → 组任何一步失败就整批回滚：半写入的一次训练比没记更糟
 * （用户以为记好了，其实少了几个动作或几组，而且他不会知道少了哪个）。
 *
 * <p><b>每一行都进审计（{@code origin="user"}）。</b>与动作库导入（计划 2）同一套思路：
 * 「这次改动动了什么」要答得出来，也才回退得动。父行与子行**都**记——只记父行的话，
 * 回退父行会级联删掉子行，而日志里没有东西让它们回来（见 {@link ChangeLogService} 的类注释）。
 *
 * <p><b>快照里的日期/时间戳一律 {@code toString()} 成字符串。</b>{@link ChangeLogService} 用的是
 * 裸 {@code new ObjectMapper()}（没注册 JavaTimeModule），把 {@code LocalDate} 放进去会在
 * 序列化时抛异常——那会把一次正常的训练记录整个弄失败。布尔值同理用 0/1 整数
 * （与计划 2 的 {@code is_compound} 一致，回退时的类型绑定也更确定）。
 */
@Service
public class WorkoutService {

    private static final String USER_ORIGIN = "user";

    /** 一组要写的数据。除组类型外都允许为 null（「还没记」是一个真实状态）。 */
    public record SetInput(String setType, Double weight, Integer repetitions, Integer durationSeconds,
                           boolean perSide, Double rir, Integer restSeconds, boolean completed,
                           Double targetWeight, Integer targetReps) {}

    /** 训练里的一个动作。{@code sets} 至少一条。 */
    public record ExerciseInput(Long exerciseId, String note, String supersetGroup, List<SetInput> sets) {}

    /** 一次训练。{@code exercises} 至少一个。 */
    public record SessionInput(LocalDate sessionDate, String title, String perceivedState, String note,
                               LocalDateTime startedAt, LocalDateTime endedAt,
                               List<ExerciseInput> exercises) {}

    /** 写入结果。 */
    public record Result(long sessionId, int exercises, int sets) {}

    /** 训练列表里的一行。 */
    public     /**
     * 首页卡片用的一行。
     *
     * <p>`exercises` / `sets` / `topExerciseName` / `topWeight` 是 2026-10-21 加的：
     * 首页从「最近训练」的文字列表改成卡片网格之后，每一格需要「几个动作、几组、
     * 最重的一组是什么」。这些数不新增、就只能在前端为每个会话再打一次详情接口——
     * 5 个会话 5 次请求，为了显示一行字。
     *
     * <p>`topWeight` 可以为 null：自重动作没有重量。**不要用 0 代替 null**——
     * 0 kg 是一个假事实，null 才是「这次没有重量」。
     */
    record SessionSummary(long id, LocalDate sessionDate, String title, String perceivedState,
                          int exercises, int sets, String topExerciseName, Double topWeight) {}

    /** 一组（读回用，带 id）。 */
    public record SetDetail(long id, int setIndex, String setType, Double weight, Integer repetitions,
                            Integer durationSeconds, boolean perSide, Double rir, Integer restSeconds,
                            boolean completed, Double targetWeight, Integer targetReps) {}

    /** 训练里的一个动作（读回用，带上动作名）。 */
    public record ExerciseDetail(long sessionExerciseId, long exerciseId, String nameZh, String nameEn,
                                 int orderIndex, String note, String supersetGroup, List<SetDetail> sets) {}

    /** 一次训练的完整内容。 */
    public record SessionDetail(long id, LocalDate sessionDate, String title, String perceivedState,
                                String note, LocalDateTime startedAt, LocalDateTime endedAt,
                                List<ExerciseDetail> exercises) {}

    private final WorkoutSessionRepo sessions;
    private final SessionExerciseRepo sessionExercises;
    private final WorkoutSetRepo sets;
    private final ExerciseRepo exercises;
    private final ChangeLogService changeLog;
    private final CacheService cache;

    public WorkoutService(WorkoutSessionRepo sessions, SessionExerciseRepo sessionExercises,
                          WorkoutSetRepo sets, ExerciseRepo exercises, ChangeLogService changeLog,
                          CacheService cache) {
        this.sessions = sessions;
        this.sessionExercises = sessionExercises;
        this.sets = sets;
        this.exercises = exercises;
        this.changeLog = changeLog;
        this.cache = cache;
    }

    /** 记一次完整训练。 */
    @Transactional
        /**
     * 用户来源的写入（老签名，保持不动）。
     *
     * <p>转调带 origin 的版本。留这个重载是为了不让现有调用方与测试为了一个
     * 参数全面改动；语义与以前完全一致。
     */
    public Result recordSession(SessionInput input) {
        return recordSession(input, USER_ORIGIN);
    }

    /** 带来源的版本：智能体写数据时传 "agent"。 */
    public Result recordSession(SessionInput input, String origin) {
        requireValid(input);

        // **写入时必须定归属**：为 null 的话这条训练谁都查不到（也谁都可能查到），
        // 而且是静默的 —— 记录看起来成功了，刷新后列表是空的。
        long userId = com.change.security.CurrentUser.requireId();

        WorkoutSession session = new WorkoutSession();
        session.userId = userId;
        session.sessionDate = input.sessionDate();
        session.startedAt = input.startedAt();
        session.endedAt = input.endedAt();
        session.title = input.title();
        session.perceivedState = input.perceivedState();
        session.note = input.note();
        sessions.save(session);
        changeLog.recordInsert("workout_session", session.id, sessionSnapshot(session), origin, null);

        int exerciseCount = 0;
        int setCount = 0;
        for (int i = 0; i < input.exercises().size(); i++) {
            ExerciseInput ei = input.exercises().get(i);
            SessionExercise se = new SessionExercise();
            se.sessionId = session.id;
            se.exerciseId = ei.exerciseId();
            se.orderIndex = i;
            se.note = ei.note();
            se.supersetGroup = ei.supersetGroup();
            sessionExercises.saveAndFlush(se);
            changeLog.recordInsert("session_exercise", se.id, sessionExerciseSnapshot(se), origin, null);
            exerciseCount++;

            for (int j = 0; j < ei.sets().size(); j++) {
                WorkoutSet ws = toSet(se.id, j, ei.sets().get(j));
                sets.saveAndFlush(ws);
                changeLog.recordInsert("workout_set", ws.id, setSnapshot(ws), origin, null);
                setCount++;
            }
        }

        // 缓存失效：写训练会让进步曲线变旧，按前缀清掉（计划 6a Task 4）。
        //
        // 落点是**本方法内最后一步、return 之前**。@Transactional 的提交发生在方法返回时，
        // 所以「提交 → 失效」的先后成立。顺序的理由：事务回滚了却失效了缓存，只是白清一次
        // （无害）；反过来（先失效、后回滚）会让缓存里留着该失效的值（有害）。
        //
        // 前缀引用 ProgressService 的同一个常量，而不是再写一遍 "progress:"：
        // 两处字符串一旦漂移，失效会静默地什么都没清掉，而测试也可能因为各测各的而看不出来。
        //
        // CacheService 约定任何方法都不向上抛异常，所以这里不需要 try/catch。
        cache.invalidatePrefix(ProgressService.CACHE_PREFIX);

        return new Result(session.id, exerciseCount, setCount);
    }

    // ── P7：修改已有训练（智能体工具用；每个方法只写一条变更日志，撤销可整步回退）──

    /**
     * 改一次训练的基本信息：标题、备注、日期、主观状态。
     *
     * <p>{@code null} = 不动该字段；空串 = 清空（标题/备注/主观状态可空）。日期改到另一天会
     * 让周容量与进步曲线变化，所以写完要清 progress 缓存（与 recordSession 同一落点逻辑）。
     * 什么都没变时不写日志——撤销历史里不该出现「改了但没变」的空记录。
     *
     * @throws IllegalArgumentException 训练不存在、不是自己的、日期为空
     */
    @Transactional
    public void updateSession(long sessionId, String title, String note, String perceivedState,
                              LocalDate sessionDate, String origin) {
        WorkoutSession s = ownedSession(sessionId);
        Map<String, Object> before = sessionSnapshot(s);
        if (title != null) {
            s.title = blankToNull(title);
        }
        if (note != null) {
            s.note = blankToNull(note);
        }
        if (perceivedState != null) {
            s.perceivedState = blankToNull(perceivedState);
        }
        if (sessionDate != null) {
            s.sessionDate = sessionDate;
        }
        Map<String, Object> after = sessionSnapshot(s);
        if (before.equals(after)) {
            return;
        }
        sessions.saveAndFlush(s);
        changeLog.recordUpdate("workout_session", sessionId, before, after, origin, null);
        cache.invalidatePrefix(ProgressService.CACHE_PREFIX);
    }

    /**
     * 改某一组：重量 / 次数 / 是否完成 / 持续秒数。{@code null} = 不动该字段。
     *
     * <p>数值范围在 Java 侧先拦（与库里 CHECK 同一口径），报错是中文可读的而不是
     * SQL 约束名。改完清 progress 缓存。
     *
     * @throws IllegalArgumentException 组不存在、不属于当前用户、数值非法
     */
    @Transactional
    public void updateSet(long setId, Double weight, Integer repetitions, Boolean completed,
                          Integer durationSeconds, String origin) {
        WorkoutSet ws = sets.findById(setId)
                .orElseThrow(() -> new IllegalArgumentException("找不到这一组：" + setId));
        SessionExercise se = sessionExercises.findById(ws.sessionExerciseId)
                .orElseThrow(() -> new IllegalArgumentException("这一组挂在一个不存在的动作上：" + setId));
        ownedSession(se.sessionId);

        if (weight != null && (!Double.isFinite(weight) || weight < 0)) {
            throw new IllegalArgumentException("重量必须是不小于 0 的有限数值：" + weight);
        }
        if (repetitions != null && repetitions < 0) {
            throw new IllegalArgumentException("次数不能为负：" + repetitions);
        }
        if (durationSeconds != null && durationSeconds <= 0) {
            throw new IllegalArgumentException("持续秒数必须大于 0：" + durationSeconds);
        }

        Map<String, Object> before = setSnapshot(ws);
        if (weight != null) {
            ws.weight = weight;
        }
        if (repetitions != null) {
            ws.repetitions = repetitions;
        }
        if (completed != null) {
            ws.completed = completed;
        }
        if (durationSeconds != null) {
            ws.durationSeconds = durationSeconds;
        }
        Map<String, Object> after = setSnapshot(ws);
        if (before.equals(after)) {
            return;
        }
        sets.saveAndFlush(ws);
        changeLog.recordUpdate("workout_set", setId, before, after, origin, null);
        cache.invalidatePrefix(ProgressService.CACHE_PREFIX);
    }

    /**
     * 给已有的一次训练追加一个动作（带若干组）。
     *
     * <p>排位次取「当前最后一个动作的 orderIndex + 1」——(session_id, order_index)
     * 上有唯一索引，重排或复用旧位次会撞唯一键。
     *
     * @return 追加的组数
     */
    @Transactional
    public int addExercise(long sessionId, long exerciseId, String note, List<SetInput> inputSets,
                           String origin) {
        ownedSession(sessionId);
        if (inputSets == null || inputSets.isEmpty()) {
            throw new IllegalArgumentException("这个动作至少要有一组（sets）");
        }
        if (exerciseId <= 0 || !exercises.existsById(exerciseId)) {
            throw new IllegalArgumentException("找不到动作：" + exerciseId + "（先用 search_exercises 查）");
        }
        List<SessionExercise> existing = sessionExercises.findBySessionIdOrderByOrderIndexAsc(sessionId);
        int nextOrder = existing.isEmpty() ? 0 : existing.get(existing.size() - 1).orderIndex + 1;

        SessionExercise se = new SessionExercise();
        se.sessionId = sessionId;
        se.exerciseId = exerciseId;
        se.orderIndex = nextOrder;
        se.note = blankToNull(note);
        sessionExercises.saveAndFlush(se);
        changeLog.recordInsert("session_exercise", se.id, sessionExerciseSnapshot(se), origin, null);

        int index = 0;
        for (SetInput in : inputSets) {
            WorkoutSet ws = toSet(se.id, index++, in);
            sets.saveAndFlush(ws);
            changeLog.recordInsert("workout_set", ws.id, setSnapshot(ws), origin, null);
        }
        cache.invalidatePrefix(ProgressService.CACHE_PREFIX);
        return inputSets.size();
    }

    /** 取一次训练并核对归属；别人的训练一律当作不存在（与 sessionDetail 的 404 口径一致）。 */
    private WorkoutSession ownedSession(long sessionId) {
        WorkoutSession s = sessions.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("找不到这次训练：" + sessionId));
        long userId = com.change.security.CurrentUser.requireId();
        if (s.userId != null && s.userId != userId) {
            throw new IllegalArgumentException("找不到这次训练：" + sessionId);
        }
        return s;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /**
     * 最近 5 次训练，新的在前（首页用）。
     *
     * <p>每次都顺带算出「几个动作、几组、最重的一组」——见 {@link SessionSummary}。
     * 5 个会话最多几十次小查询，都走本地 SQLite，比让前端循环打详情接口划算，
     * 也比加一张汇总表简单（那张表还得跟着写增删改三层）。
     */
    public List<SessionSummary> recentSessions() {
        // 只查自己的。原来那句不带条件，会返回**所有人**最近 5 次训练 ——
        // 而且列表看起来完全正常（只是混了别人的），不报错，很难发现。
        List<WorkoutSession> recent =
                sessions.findByUserIdOrderByIdDesc(com.change.security.CurrentUser.requireId()).stream()
                        .limit(5)
                        .toList();

        // 一次把所有涉及的动作名取出来，避免在循环里逐个查
        List<Long> exerciseIds = recent.stream()
                .flatMap(s -> sessionExercises.findBySessionIdOrderByOrderIndexAsc(s.id).stream())
                .map(se -> se.exerciseId)
                .distinct()
                .toList();
        Map<Long, Exercise> byId = exerciseIds.isEmpty()
                ? Map.of()
                : exercises.findAllById(exerciseIds).stream()
                        .collect(Collectors.toMap(e -> e.id, e -> e));

        return recent.stream().map(s -> {
            List<SessionExercise> ses = sessionExercises.findBySessionIdOrderByOrderIndexAsc(s.id);
            int setCount = 0;
            String topName = null;
            Double topWeight = null;

            for (SessionExercise se : ses) {
                List<WorkoutSet> list = sets.findBySessionExerciseIdOrderBySetIndexAsc(se.id);
                setCount += list.size();
                Exercise e = byId.get(se.exerciseId);
                for (WorkoutSet ws : list) {
                    if (ws.weight == null) {
                        continue;
                    }
                    if (topWeight == null || ws.weight > topWeight) {
                        topWeight = ws.weight;
                        topName = e == null ? null : (e.nameZh != null ? e.nameZh : e.nameEn);
                    }
                }
            }
            return new SessionSummary(s.id, s.sessionDate, s.title, s.perceivedState,
                    ses.size(), setCount, topName, topWeight);
        }).toList();
    }

    /** 一次训练的完整内容；找不到返回 {@link Optional#empty()}（调用方翻译成 404）。 */
    /**
     * 一次训练的详情。**只能看自己的。**
     *
     * <p>这是最容易越权的地方：接口按 id 直接取，用户改个数字就能看到别人的训练。
     * 所以这里不靠「SQL 里加了条件」，而是在取到之后核对归属 ——
     * 返回 empty 让上层变成 404（而不是 403：不告诉对方「这条存在但不是你的」）。
     */
    public Optional<SessionDetail> sessionDetail(long sessionId) {
        Optional<WorkoutSession> found = sessions.findById(sessionId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        WorkoutSession s = found.get();

        // **越权核对。** 比「SQL 里带条件」更直白：取到之后比一次归属。
        // 不匹配时返回 empty 而不是抛 403 —— 不告诉对方「这条存在但不是你的」。
        if (s.userId != null && s.userId != com.change.security.CurrentUser.requireId()) {
            return Optional.empty();
        }
        List<SessionExercise> ses = sessionExercises.findBySessionIdOrderByOrderIndexAsc(sessionId);

        Map<Long, Exercise> exerciseById = exercises
                .findAllById(ses.stream().map(se -> se.exerciseId).toList()).stream()
                .collect(Collectors.toMap(e -> e.id, e -> e));

        List<ExerciseDetail> details = new ArrayList<>();
        for (SessionExercise se : ses) {
            Exercise e = exerciseById.get(se.exerciseId);
            List<SetDetail> setDetails = sets.findBySessionExerciseIdOrderBySetIndexAsc(se.id)
                    .stream().map(WorkoutService::toSetDetail).toList();
            details.add(new ExerciseDetail(se.id, se.exerciseId,
                    e == null ? null : e.nameZh, e == null ? null : e.nameEn,
                    se.orderIndex, se.note, se.supersetGroup, setDetails));
        }
        return Optional.of(new SessionDetail(s.id, s.sessionDate, s.title, s.perceivedState,
                s.note, s.startedAt, s.endedAt, details));
    }

    private static SetDetail toSetDetail(WorkoutSet ws) {
        return new SetDetail(ws.id, ws.setIndex, ws.setType, ws.weight, ws.repetitions,
                ws.durationSeconds, ws.perSide, ws.rir, ws.restSeconds, ws.completed,
                ws.targetWeight, ws.targetReps);
    }

    private static WorkoutSet toSet(long sessionExerciseId, int setIndex, SetInput in) {
        WorkoutSet ws = new WorkoutSet();
        ws.sessionExerciseId = sessionExerciseId;
        ws.setIndex = setIndex;
        ws.setType = in.setType() == null ? "normal" : in.setType();
        ws.weight = in.weight();
        ws.repetitions = in.repetitions();
        ws.durationSeconds = in.durationSeconds();
        ws.perSide = in.perSide();
        ws.rir = in.rir();
        ws.restSeconds = in.restSeconds();
        ws.completed = in.completed();
        ws.targetWeight = in.targetWeight();
        ws.targetReps = in.targetReps();
        return ws;
    }

    private static void requireValid(SessionInput input) {
        if (input == null) {
            throw new IllegalArgumentException("训练内容不能为空");
        }
        if (input.sessionDate() == null) {
            throw new IllegalArgumentException("训练日期不能为空");
        }
        if (input.exercises() == null || input.exercises().isEmpty()) {
            throw new IllegalArgumentException("一次训练至少要有 1 个动作");
        }
        for (ExerciseInput ei : input.exercises()) {
            if (ei == null || ei.exerciseId() == null) {
                throw new IllegalArgumentException("每个动作都必须带 exerciseId");
            }
            if (ei.sets() == null || ei.sets().isEmpty()) {
                throw new IllegalArgumentException("动作 " + ei.exerciseId() + " 至少要有一组");
            }
        }
    }

    private static Map<String, Object> sessionSnapshot(WorkoutSession s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session_date", s.sessionDate.toString());
        m.put("started_at", s.startedAt == null ? null : s.startedAt.toString());
        m.put("ended_at", s.endedAt == null ? null : s.endedAt.toString());
        m.put("title", s.title);
        m.put("perceived_state", s.perceivedState);
        m.put("note", s.note);
        return m;
    }

    private static Map<String, Object> sessionExerciseSnapshot(SessionExercise se) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session_id", se.sessionId);
        m.put("exercise_id", se.exerciseId);
        m.put("order_index", se.orderIndex);
        m.put("note", se.note);
        m.put("superset_group", se.supersetGroup);
        return m;
    }

    private static Map<String, Object> setSnapshot(WorkoutSet ws) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session_exercise_id", ws.sessionExerciseId);
        m.put("set_index", ws.setIndex);
        m.put("set_type", ws.setType);
        m.put("weight", ws.weight);
        m.put("repetitions", ws.repetitions);
        m.put("duration_seconds", ws.durationSeconds);
        m.put("per_side", ws.perSide ? 1 : 0);
        m.put("rir", ws.rir);
        m.put("rest_seconds", ws.restSeconds);
        m.put("completed", ws.completed ? 1 : 0);
        m.put("target_weight", ws.targetWeight);
        m.put("target_reps", ws.targetReps);
        return m;
    }
}
