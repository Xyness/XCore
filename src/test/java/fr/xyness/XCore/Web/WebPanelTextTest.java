package fr.xyness.XCore.Web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The small text helpers of the panel. */
class WebPanelTextTest {

    @Test
    void likeWildcardsAreTakenLiterally() {
        assertEquals("Steve", WebPanel.escapeLike("Steve"));
        assertEquals("Mr!_Bean", WebPanel.escapeLike("Mr_Bean"));
        assertEquals("100!%", WebPanel.escapeLike("100%"));
        assertEquals("a!!b", WebPanel.escapeLike("a!b"));
    }

    @Test
    void dashboardPolicyAllowsNoInlineScript() {
        String csp = WebPanel.DASHBOARD_CSP;
        assertTrue(csp.contains("script-src 'self';"));
        assertTrue(!csp.contains("unsafe-inline"));
        assertTrue(csp.contains("frame-ancestors 'none'"));
    }
}
