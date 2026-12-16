package com.change.kb;

/**
 * 知识库域「看得到，但不允许做这件事」。
 *
 * <p>与 {@link KbNotFoundException} 分开：这里返回 403 不会泄漏「某个别人的 id 存在」，
 * 因为触发条件都是**调用方自己的身份不够**——例如非管理员想建公共库、想往公共库上传。
 * 对别人的私有库一律抛 NotFound，不抛这个。
 */
public class KbForbiddenException extends RuntimeException {
    public KbForbiddenException(String message) {
        super(message);
    }
}
