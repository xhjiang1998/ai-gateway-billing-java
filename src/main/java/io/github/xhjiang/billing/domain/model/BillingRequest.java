package io.github.xhjiang.billing.domain.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 接口层完成身份和模型权限校验后传入。callId 由客户端为每一轮推理生成。 */
public record BillingRequest(
        long userId,
        String keyId,
        String callId,
        String modelId,
        String bodyHash,
        int bodyBytes,
        int maxOutput) {
    public BillingRequest {
        if (userId <= 0
                || bodyBytes <= 0
                || maxOutput <= 0
                || keyId.isBlank()
                || callId.isBlank()
                || modelId.isBlank()
                || !bodyHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("请求信息不完整");
        }
    }

    /** 只保留摘要和字节长度。相同调用 ID 配合不同原始请求体会被拒绝。 */
    public static BillingRequest fromBody(
            long userId, String keyId, String callId, String modelId, String body, int maxOutput) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            return new BillingRequest(
                    userId,
                    keyId,
                    callId,
                    modelId,
                    HexFormat.of().formatHex(hash),
                    bytes.length,
                    maxOutput);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
