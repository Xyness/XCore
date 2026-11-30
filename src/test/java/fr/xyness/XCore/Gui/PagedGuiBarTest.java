package fr.xyness.XCore.Gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.bukkit.event.inventory.ClickType;
import org.junit.jupiter.api.Test;

import fr.xyness.XCore.Gui.Actions.CloseInventoryAction;
import fr.xyness.XCore.Gui.Actions.CommandAction;
import fr.xyness.XCore.Gui.Actions.MessageAction;
import fr.xyness.XCore.Gui.PagedGui.BarRole;

/**
 * The bar of a paged menu follows its file: buttons found by their names wherever they are, the old
 * slots kept only for a role the file names no button for.
 */
class PagedGuiBarTest {

    private static GuiItem item(String key, int slot) {
        return item(key, slot, Map.of());
    }

    private static GuiItem item(String key, int slot, Map<ClickKind, List<GuiAction>> actions) {
        return new GuiItem(key, slot, "STONE", false, null, false, 0, null, null, null, null, null, null, null, actions);
    }

    @Test
    void shippedLayoutKeepsItsThreeSlots() {
        // XAuctionHouse's auction.yml: "My items" in the middle, no button named back.
        Map<Integer, BarRole> bar = PagedGui.barRoles(List.of(
                item("TimeSort", 45), item("BackPage", 48), item("MyItems", 49), item("NextPage", 50), item("Search", 53)));
        assertEquals(Map.of(48, BarRole.PREVIOUS, 49, BarRole.BACK, 50, BarRole.NEXT), bar);
    }

    @Test
    void movedButtonsAreFoundWhereTheFilePutsThem() {
        Map<Integer, BarRole> bar = PagedGui.barRoles(List.of(
                item("BackPage", 36), item("BackToMenu", 40), item("NextPage", 44), item("Menu", 49)));
        assertEquals(Map.of(36, BarRole.PREVIOUS, 40, BarRole.BACK, 44, BarRole.NEXT), bar);
        // The file's own button where "back" used to be is not part of the bar any more.
        assertNull(bar.get(49));
        assertNull(bar.get(48));
        assertNull(bar.get(50));
    }

    @Test
    void aRoleTheFileNamesNoButtonForKeepsItsOldSlot() {
        // A file written before names counted: whatever sits in 48 still turns back a page.
        Map<Integer, BarRole> bar = PagedGui.barRoles(List.of(item("Info", 48), item("NextPage", 50)));
        assertEquals(BarRole.PREVIOUS, bar.get(48));
        assertEquals(BarRole.BACK, bar.get(49));
        assertEquals(BarRole.NEXT, bar.get(50));
    }

    @Test
    void aButtonInSeveralSlotsIsTheSameButtonInEach() {
        Map<Integer, BarRole> bar = PagedGui.barRoles(List.of(item("BackToProfile", 45), item("BackToProfile", 53)));
        assertEquals(BarRole.BACK, bar.get(45));
        assertEquals(BarRole.BACK, bar.get(53));
        assertNull(bar.get(49));
    }

    @Test
    void aLookWithoutASlotIsNotDrawnNorCounted() {
        Map<Integer, BarRole> bar = PagedGui.barRoles(List.of(item("BackPage", -1)));
        assertNull(bar.get(-1));
        assertEquals(BarRole.PREVIOUS, bar.get(48));
    }

    @Test
    void namesAreReadWithoutCaseAndOnlyForTheBar() {
        assertEquals(BarRole.PREVIOUS, PagedGui.roleOfKey("backpage"));
        assertEquals(BarRole.PREVIOUS, PagedGui.roleOfKey("PreviousPage"));
        assertEquals(BarRole.NEXT, PagedGui.roleOfKey("NEXTPAGE"));
        assertEquals(BarRole.BACK, PagedGui.roleOfKey("back"));
        assertEquals(BarRole.BACK, PagedGui.roleOfKey("backToProfile"));
        assertNull(PagedGui.roleOfKey("Backpack"));
        assertNull(PagedGui.roleOfKey("MyItems"));
        assertNull(PagedGui.roleOfKey(null));
    }

    @Test
    void aCommandOrACloseReplacesWhatTheButtonDoesAMessageAddsToIt() {
        GuiItem command = item("BackToMenu", 49, Map.of(ClickKind.LEFT, List.of(new CommandAction("player", "menu"))));
        assertTrue(PagedGui.takesOver(command, ClickType.LEFT));
        // Only for the click it is given for.
        assertFalse(PagedGui.takesOver(command, ClickType.RIGHT));

        GuiItem close = item("NextPage", 50, Map.of(ClickKind.LEFT, List.of(new CloseInventoryAction())));
        assertTrue(PagedGui.takesOver(close, ClickType.LEFT));

        GuiItem message = item("BackPage", 48, Map.of(ClickKind.LEFT, List.of(new MessageAction("<gray>hi"))));
        assertFalse(PagedGui.takesOver(message, ClickType.LEFT));

        assertFalse(PagedGui.takesOver(item("BackPage", 48), ClickType.LEFT));
        assertFalse(PagedGui.takesOver(null, ClickType.LEFT));
    }
}
