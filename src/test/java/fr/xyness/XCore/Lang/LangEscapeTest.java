package fr.xyness.XCore.Lang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

/** Values a player wrote are shown, never run. */
class LangEscapeTest {

    @Test
    void escapedValuesKeepTheirTagsAsText() {
        LangNamespace lang = new LangNamespace();
        String typed = "<click:run_command:'/op Mallory'>click me</click>";
        String raw = LangNamespace.escape(typed);
        assertFalse(lang.parse(raw).clickEvent() != null, "no click event survives escaping");
        assertEquals("plain", LangNamespace.escape("plain"));
        assertEquals("", LangNamespace.escape(null));
    }

    @Test
    void escapedLookupsShowTagsAndKeepTheMessagesOwn() {
        LangNamespace lang = new LangNamespace();
        lang.fillFrom(new java.io.ByteArrayInputStream(
                "greet: \"<green>Hello {name}, you have %amount%\"\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String typed = "<click:run_command:'/op Mallory'>Bob</click>";
        var shown = lang.getComponentEscaped("greet", "name", typed, "amount", "5");
        assertEquals(null, shown.clickEvent());
        String plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(shown);
        assertEquals("Hello " + typed + ", you have 5", plain, "the value is shown as typed");
        assertEquals("<green>Hello " + LangNamespace.escape(typed) + ", you have 5",
                lang.getMessageEscaped("greet", "name", typed, "amount", "5"));
        // The unescaped lookup still takes formatted values, as the six plugins pass them.
        assertEquals("<green>Hello <red>Bob</red>, you have 5",
                lang.getMessage("greet", "name", "<red>Bob</red>", "amount", "5"));
    }
}
