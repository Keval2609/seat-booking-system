package com.dev.seatbooking.service;

import com.dev.seatbooking.dto.BookingResponse;
import com.dev.seatbooking.error.ApiException;
import com.dev.seatbooking.error.ValidationFailedException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Supplier;

@Service
public class IdempotencyService {

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;

    public IdempotencyService(JdbcClient jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public BookingResponse execute(Long userId,
                                   String idemKey,
                                   String canonicalPayload,
                                   Supplier<BookingResponse> action) {
        if (idemKey == null || idemKey.isBlank() || idemKey.length() > 100) {
            throw new ValidationFailedException("Idempotency-Key header must be 1 to 100 characters");
        }

        String hash = sha256Hex(canonicalPayload);

        int inserted = jdbc.sql("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash)
                VALUES (:userId, :idemKey, :hash)
                ON CONFLICT (user_id, idem_key) DO NOTHING
                """)
                .param("userId", userId)
                .param("idemKey", idemKey)
                .param("hash", hash)
                .update();

        if (inserted == 1) {
            BookingResponse response = action.get();
            String json = objectMapper.writeValueAsString(response);
            jdbc.sql("""
                    UPDATE idempotency_keys
                    SET response_status = :status,
                        response_body = CAST(:body AS jsonb)
                    WHERE user_id = :userId AND idem_key = :idemKey
                    """)
                    .param("status", HttpStatus.CREATED.value())
                    .param("body", json)
                    .param("userId", userId)
                    .param("idemKey", idemKey)
                    .update();
            return response;
        }

        record StoredKey(String requestHash, Integer responseStatus, String responseBody) {}
        StoredKey existing = jdbc.sql("""
                SELECT request_hash, response_status, response_body::text AS response_body
                FROM idempotency_keys
                WHERE user_id = :userId AND idem_key = :idemKey
                """)
                .param("userId", userId)
                .param("idemKey", idemKey)
                .query((rs, n) -> new StoredKey(
                        rs.getString("request_hash"),
                        rs.getObject("response_status", Integer.class),
                        rs.getString("response_body")))
                .single();

        if (!existing.requestHash().equals(hash)) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency key reused with mismatched payload");
        }

        if (existing.responseStatus() == null || existing.responseBody() == null) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "REQUEST_IN_PROGRESS",
                    "Concurrent request with the same idempotency key is in progress");
        }

        return objectMapper.readValue(existing.responseBody(), BookingResponse.class);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
