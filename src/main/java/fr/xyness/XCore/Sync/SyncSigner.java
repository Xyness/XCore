package fr.xyness.XCore.Sync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.google.gson.JsonObject;

/**
 * Signs and checks sync messages with a key shared by the servers of a network
 * ({@code cross-server.secret}).
 *
 * <p>Without it, anybody able to write to Redis or to the {@code xcore_sync} table could make every
 * server act on a message of their own: clear the caches, announce fake servers or players, or
 * trigger any plugin's channel. With a key set, a message carries an HMAC-SHA256 of its fields in
 * {@code "h"}, and a message whose signature is missing or wrong is dropped.</p>
 */
final class SyncSigner {

    /** The fields covered, in this order. A field that is absent counts as empty. */
    private static final String[] FIELDS = {"s", "i", "c", "v", "a", "k", "p", "t"};

    private final byte[] key;

    /** @param secret The shared key; blank means "do not sign, accept everything" (the default). */
    SyncSigner(String secret) {
        this.key = secret == null || secret.isBlank() ? null : secret.getBytes(StandardCharsets.UTF_8);
    }

    /** @return Whether a key is set. */
    boolean enabled() {
        return key != null;
    }

    /** Adds the signature to a message about to leave, when a key is set. */
    void sign(JsonObject json) {
        if (key == null) return;
        json.addProperty("h", mac(json));
    }

    /**
     * @return {@code true} when no key is set, or the message carries the right signature.
     */
    boolean verify(JsonObject json) {
        if (key == null) return true;
        if (!json.has("h") || !json.get("h").isJsonPrimitive()) return false;
        byte[] given = json.get("h").getAsString().getBytes(StandardCharsets.US_ASCII);
        byte[] expected = mac(json).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(given, expected);
    }

    private String mac(JsonObject json) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (String field : FIELDS) {
                String value = json.has(field) && json.get(field).isJsonPrimitive() ? json.get(field).getAsString() : "";
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                // Length-prefixed, so no value can be shifted into the next field.
                mac.update((field + ':' + bytes.length + ':').getBytes(StandardCharsets.UTF_8));
                mac.update(bytes);
            }
            return Base64.getEncoder().encodeToString(mac.doFinal());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
