package com.newsfeed.common.idempotency;

import com.newsfeed.common.error.ApiException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 멱등하게 처리할 요청 하나.
 *
 * @param operation   어떤 API인가 — 같은 키를 다른 API에 재사용하는 것도 거절한다
 * @param requestHash 요청 본문의 지문 — 같은 키로 다른 내용을 보내면 거절한다
 */
public record IdempotentRequest(long userId, String key, String operation, String requestHash) {

    public static final int MAX_KEY_LENGTH = 100;

    /** parts는 요청을 구분하는 값들(본문, 대상 ID 등). 구분자를 넣어 이어 붙인 뒤 해시한다. */
    public static IdempotentRequest of(long userId, String key, String operation, Object... parts) {
        if (key.isBlank() || key.length() > MAX_KEY_LENGTH) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key는 1~" + MAX_KEY_LENGTH + "자여야 합니다");
        }
        StringBuilder canonical = new StringBuilder(operation);
        for (Object part : parts) {
            canonical.append('\u0000').append(part);
        }
        return new IdempotentRequest(userId, key, operation, sha256(canonical.toString()));
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
