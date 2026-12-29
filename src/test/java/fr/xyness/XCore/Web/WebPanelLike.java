package fr.xyness.XCore.Web;

/** The players search's escaping, for the tests of other packages. */
public final class WebPanelLike {

    private WebPanelLike() {}

    public static String escape(String text) {
        return WebPanel.escapeLike(text);
    }
}
