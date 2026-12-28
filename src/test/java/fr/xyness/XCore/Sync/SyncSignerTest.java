package fr.xyness.XCore.Sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

class SyncSignerTest {

    private static JsonObject message() {
        JsonObject json = new JsonObject();
        json.addProperty("s", "lobby");
        json.addProperty("i", "abcd1234");
        json.addProperty("c", "xcore");
        json.addProperty("v", 1);
        json.addProperty("a", "PLAYER_UPDATE");
        json.addProperty("k", "6f1c0a10-0000-4000-8000-000000000001");
        json.addProperty("p", "");
        return json;
    }

    @Test
    void withoutSecretEverythingIsAccepted() {
        SyncSigner signer = new SyncSigner("");
        JsonObject json = message();
        signer.sign(json);
        assertFalse(json.has("h"), "nothing signed without a key");
        assertTrue(signer.verify(json));
    }

    @Test
    void signedMessagePassesAndTamperingFails() {
        SyncSigner signer = new SyncSigner("a long shared secret");
        JsonObject json = message();
        signer.sign(json);
        assertTrue(signer.verify(json));

        JsonObject changed = json.deepCopy();
        changed.addProperty("a", "CACHE_CLEAR");
        assertFalse(signer.verify(changed), "another action");

        JsonObject targeted = json.deepCopy();
        targeted.addProperty("t", "survival");
        assertFalse(signer.verify(targeted), "a target added");
    }

    @Test
    void unsignedOrOtherKeyIsRejected() {
        SyncSigner signer = new SyncSigner("key one");
        assertFalse(signer.verify(message()), "unsigned");
        JsonObject json = message();
        new SyncSigner("key two").sign(json);
        assertFalse(signer.verify(json), "signed with another key");
    }

    @Test
    void fieldsCannotBeShiftedIntoEachOther() {
        SyncSigner signer = new SyncSigner("k");
        JsonObject a = message();
        a.addProperty("k", "ab");
        a.addProperty("p", "c");
        signer.sign(a);
        JsonObject b = message();
        b.addProperty("k", "a");
        b.addProperty("p", "bc");
        b.add("h", a.get("h"));
        assertFalse(signer.verify(b));
    }
}
