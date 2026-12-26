package com.example.businessapplication.idempotency;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * JSON codec for {@link IdempotencyPlaceholder} (design.md D4, tasks 4.1).
 *
 * <p>Wire format — IN_PROGRESS:
 * {@code {"status":"IN_PROGRESS","ownerToken":"<16-byte hex>","fingerprint":"...","createdAt":"<ISO-8601>"}};
 * DONE:
 * {@code {"status":"DONE","applicationNo":"...","fingerprint":"...","createdAt":"<ISO-8601>"}}.
 * {@code ownerToken}/{@code applicationNo} are omitted per state ({@code NON_NULL}), and
 * the DONE state deliberately carries <b>no</b> ownerToken — that absence is what
 * {@code backfill.lua}/{@code release.lua} detect to return NOOP.
 *
 * <p>The Lua scripts read the owner token with a plain pattern match on the serialized
 * JSON, so this codec is the single source of truth for the on-wire shape.
 */
public class IdempotencyPlaceholderCodec {

    private final ObjectMapper objectMapper;

    public IdempotencyPlaceholderCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Serializes a placeholder to its Redis JSON value. */
    public String serialize(IdempotencyPlaceholder placeholder) {
        try {
            return objectMapper.writeValueAsString(Wire.of(placeholder));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize idempotency placeholder", e);
        }
    }

    /**
     * Parses a placeholder JSON value.
     *
     * @throws IllegalArgumentException when the JSON is malformed or carries neither a
     *         known status nor an ownerToken/applicationNo payload (corrupted value)
     */
    public IdempotencyPlaceholder deserialize(String json) {
        try {
            Wire wire = objectMapper.readValue(json, Wire.class);
            if (wire.status == null) {
                throw new IllegalArgumentException("Placeholder JSON has no status: " + json);
            }
            return switch (wire.status) {
                case "IN_PROGRESS" -> IdempotencyPlaceholder.inProgress(
                        wire.ownerToken, wire.fingerprint, wire.createdAt);
                case "DONE" -> IdempotencyPlaceholder.done(
                        wire.applicationNo, wire.fingerprint, wire.createdAt);
                default -> throw new IllegalArgumentException(
                        "Unknown placeholder status '" + wire.status + "': " + json);
            };
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Malformed idempotency placeholder JSON: " + json, e);
        }
    }

    /**
     * Wire shape. Field order follows the design.md D4 examples; {@code NON_NULL} drops
     * the state-inapplicable fields so DONE has no {@code ownerToken} on the wire.
     */
    @JsonPropertyOrder({"status", "ownerToken", "applicationNo", "fingerprint", "createdAt"})
    @JsonInclude(JsonInclude.Include.NON_NULL)
    static final class Wire {

        @JsonProperty("status")
        String status;

        @JsonProperty("ownerToken")
        String ownerToken;

        @JsonProperty("applicationNo")
        String applicationNo;

        @JsonProperty("fingerprint")
        String fingerprint;

        @JsonProperty("createdAt")
        Instant createdAt;

        static Wire of(IdempotencyPlaceholder placeholder) {
            Wire wire = new Wire();
            wire.status = placeholder.state().name();
            wire.ownerToken = placeholder.ownerToken().orElse(null);
            wire.applicationNo = placeholder.applicationNo().orElse(null);
            wire.fingerprint = placeholder.fingerprint();
            wire.createdAt = placeholder.createdAt();
            return wire;
        }
    }
}
