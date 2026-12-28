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
}
