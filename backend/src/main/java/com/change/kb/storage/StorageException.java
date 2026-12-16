package com.change.kb.storage;

/**
 * 对象存储操作失败。message 是给人看的中文一句话（会进 FAILED 文档的 error 字段或
 * 接口的 `{error}`），所以**不要**把 access key/secret key 或完整 URL 拼进去。
 */
public class StorageException extends RuntimeException {
    public StorageException(String message) {
        super(message);
    }

    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
