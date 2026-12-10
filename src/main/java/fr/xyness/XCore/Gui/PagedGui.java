package fr.xyness.XCore.Gui;

import java.util.List;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import fr.xyness.XCore.Lang.LangNamespace;
import fr.xyness.XCore.Utils.SchedulerAdapter;

/**
 * Base class for a paginated screen: pages, the bar (previous, back, next), the blink task and its
 * cancellation, and the sound, permission and action keys of the YAML definition. A subclass
 * supplies the list and how to draw one entry.
 *
 * <p>The bar follows the file: its buttons are found by the names the file gives them, wherever it
 * puts them (see {@link #roleOfKey}). A button the file gives a command or a close does that and
 * nothing else.</p>
 *
 * <pre>{@code
 * public class WarpGui extends PagedGui<Warp> {
 *
 *     protected List<Warp> items(Player viewer) { return manager.warps(); }
 *
 *     protected ItemStack render(Warp warp, Player viewer, boolean blinkOn) {
 *         return guiUtils().createItemFromDef(itemDef, title(warp), lore(warp), viewer);
 *     }
 *
 *     protected void onItemClick(Warp warp, Player viewer, ClickType click) {
 *         manager.teleport(viewer, warp);
 *     }
 * }
 * }</pre>
 *
 * <p>XCore listens for these screens itself, so clicks arrive without registering anything.</p>
 *
 * @param <T> What one page slot shows.
 */
public abstract class PagedGui<T> implements InventoryHolder {

    /** How often the bar buttons alternate, in ticks. */
    protected static final long BLINK_PERIOD = 10L;

    /**
     * Where the shipped files put the bar: previous, back, next. Since 2.1.1 only a file that names
     * no button of a kind falls back on its slot (a file written before, a screen that draws its
     * back button itself); a named button is found wherever the file puts it.
     */
    protected static final int SLOT_PREVIOUS = 48;
    protected static final int SLOT_BACK = 49;
    protected static final int SLOT_NEXT = 50;

    /**
     * What a button of the bar does.
     *
     * @since 2.1.1
     */
    protected enum BarRole { PREVIOUS, BACK, NEXT }

    /** Which slot holds which button of the bar, read from the file once (see {@link #bar()}). */
    private java.util.Map<Integer, BarRole> bar;

    private final SchedulerAdapter scheduler;
    private final GuiUtils guiUtils;
    private final LangNamespace lang;
    private final GuiDefinition definition;

    private Inventory inventory;
    private Player viewer;
    private int page = 1;
    private int maxPage = 1;
    private List<T> pageItems = List.of();
    private final BlinkCache blink = new BlinkCache();
    private final boolean[] blinkState = {true};
    private Object blinkTask;
    private Object refreshTask;
    private long ticksSinceRefresh;

    /**
     * @param scheduler  The scheduler, for the blink task.
     * @param guiUtils   The addon's shared GUI utilities.
     * @param lang       The addon's language namespace.
     * @param definition The YAML definition of this screen.
     */
    protected PagedGui(SchedulerAdapter scheduler, GuiUtils guiUtils, LangNamespace lang, GuiDefinition definition) {
        this.scheduler = scheduler;
        this.guiUtils = guiUtils;
        this.lang = lang;
        this.definition = definition;
    }

    // -------------------------------------------------------------------------
    // What a subclass provides
    // -------------------------------------------------------------------------

    /**
     * Everything to page through.
     *
     * <p>Called off the server thread, once per open and per page change, so reading the database
     * here is the expected thing to do.</p>
     *
     * @param viewer Who is looking.
     * @return The full list; paging is handled for you.
     */
    protected abstract List<T> items(Player viewer);

    /**
     * How many entries there are in total, when the list is paged by the database.
     *
     * <p>Left at -1 the whole list comes from {@link #items(Player)} and is paged in memory, which
     * is what almost every screen wants. Override this together with
     * {@link #loadPage(Player, int, int)} when the list is large enough that holding it per viewer
     * is out of the question — the player table of a server that has seen fifty thousand people,
     * for one.</p>
     *
     * <p>Called off the server thread, before the page is loaded.</p>
     *
     * @param viewer Who is looking.
     * @return The total count, or -1 to page in memory.
     */
    protected int totalItems(Player viewer) {
        return -1;
    }

    /**
     * One page of entries, when {@link #totalItems(Player)} says the database does the paging.
     *
     * <p>Called off the server thread, once per open and per page change.</p>
     *
     * @param viewer  Who is looking.
     * @param page    The page, 1-based and already clamped.
     * @param perPage How many entries fit on a page.
     * @return That page's entries.
     */
    protected List<T> loadPage(Player viewer, int page, int perPage) {
        return List.of();
    }

    /**
     * How many pages there are, for a screen whose entries say which page they are on — a shop
     * laid out by hand, where page two can hold three items and page one forty.
     *
     * <p>Left at -1 the count follows from {@link #items(Player)} or {@link #totalItems(Player)}.
     * Return a count here together with {@link #loadPage(Player, int, int)}, which then answers the
     * entries of the page asked for, and {@link #slotOf(Object, int)}, which says where each one sits.</p>
     *
     * <p>Called off the server thread, before the page is loaded.</p>
     *
     * @param viewer Who is looking.
     * @return The number of pages, at least one; -1 to work it out from the entries.
     * @since 2.1
     */
    protected int pageCount(Player viewer) {
        return -1;
    }

    /**
     * Where an entry of the page is drawn.
     *
     * <p>By default the entries fill the page's slots in order, which is what a list wants. A
     * screen whose entries each have a place of their own answers it here; two entries answering
     * the same slot leave the later one out.</p>
     *
     * @param item  The entry.
     * @param index Its position among the entries of the page.
     * @return The slot, or -1 to leave the entry out.
     * @since 2.1
     */
    protected int slotOf(T item, int index) {
        List<Integer> slots = definition.pageSlots();
        return index >= 0 && index < slots.size() ? slots.get(index) : -1;
    }

    /**
     * Draws one entry.
     *
     * @param item     The entry.
     * @param viewer   Who is looking.
     * @param blinkOn  The current blink state.
     * @return The item to place, or {@code null} to leave the slot empty.
     */
    protected abstract ItemStack render(T item, Player viewer, boolean blinkOn);

    /**
     * Called when an entry is clicked.
     *
     * @param item   The entry.
     * @param viewer Who clicked.
     * @param click  How they clicked.
     */
    protected void onItemClick(T item, Player viewer, ClickType click) {
        // Nothing by default: a list can be read-only.
    }

    /**
     * Called when the bar's back button is clicked: the one the file names {@code back} or
     * {@code BackTo…}, or slot 49 in a file that names none. Not called when the file gives the
     * button a command or a close for that click: the file's action is the whole of it.
     *
     * @param viewer Who clicked.
     */
    protected void onBack(Player viewer) {
        viewer.closeInventory();
    }

    /**
     * Called when the bar's back button is clicked, with the button the file puts there: a screen
     * that knows the names of its buttons acts on the name, not on the slot. Calls
     * {@link #onBack(Player)} unless overridden, so a screen written before 2.1.1 works as it did.
     *
     * @param viewer Who clicked.
     * @param button The file's button in the slot clicked, {@code null} when the file puts none
     *               there (slot 49 of a file that names no back button).
     * @since 2.1.1
     */
    protected void onBack(Player viewer, GuiItem button) {
        onBack(viewer);
    }

    /**
     * What a button of the file does in the bar, by its name: {@code BackPage} (or
     * {@code PreviousPage}) turns back a page, {@code NextPage} turns forward, {@code back} and every
     * {@code BackTo…} leave the screen. Any other name is a button of the file's own.
     *
     * @param key The button's name in the file.
     * @return Its role, or {@code null} for a button that is not part of the bar.
     * @since 2.1.1
     */
    protected static BarRole roleOfKey(String key) {
        if (key == null) return null;
        String name = key.toLowerCase(java.util.Locale.ROOT);
        if (name.equals("backpage") || name.equals("previouspage") || name.equals("previous")) return BarRole.PREVIOUS;
        if (name.equals("nextpage") || name.equals("next")) return BarRole.NEXT;
        if (name.equals("back") || name.startsWith("backto")) return BarRole.BACK;
        return null;
    }

    /**
     * Which slot holds which button of the bar: every button named for a role, wherever the file
     * puts it. A role the file names no button for keeps the slot it always had (48, 49, 50), so a
     * file written before 2.1.1, or a screen that draws its back button itself, works as it did.
     */
    private java.util.Map<Integer, BarRole> bar() {
        java.util.Map<Integer, BarRole> known = bar;
        if (known != null) return known;
        known = barRoles(definition.items());
        bar = known;
        return known;
    }

    /** {@link #bar()} for a list of items: what each slot holds, kept apart for the tests. */
    static java.util.Map<Integer, BarRole> barRoles(java.util.Collection<GuiItem> items) {
        java.util.Map<Integer, BarRole> map = new java.util.HashMap<>();
        java.util.EnumSet<BarRole> named = java.util.EnumSet.noneOf(BarRole.class);
        for (GuiItem item : items) {
            BarRole role = roleOfKey(item.getKey());
            if (role == null || item.getSlot() < 0) continue;
            map.putIfAbsent(item.getSlot(), role);
            named.add(role);
        }
        if (!named.contains(BarRole.PREVIOUS)) map.putIfAbsent(SLOT_PREVIOUS, BarRole.PREVIOUS);
        if (!named.contains(BarRole.BACK)) map.putIfAbsent(SLOT_BACK, BarRole.BACK);
        if (!named.contains(BarRole.NEXT)) map.putIfAbsent(SLOT_NEXT, BarRole.NEXT);
        return map;
    }

    /**
     * Whether a slot holds a button of the bar that the bar draws itself: a screen drawing the
     * rest of its file skips these, as it used to skip 48, 49 and 50.
     *
     * @param slot A slot of the screen.
     * @return {@code true} for a slot the file puts a bar button in.
     * @since 2.1.1
     */
    protected final boolean isBarSlot(int slot) {
        return bar().containsKey(slot) && definition.itemAt(slot) != null;
    }

    /**
     * Whether the file gives a button, for this click, an action that replaces what the button
     * does: a command or a close. A message only adds to it.
     */
    static boolean takesOver(GuiItem button, ClickType click) {
        if (button == null) return false;
        for (GuiAction action : button.getActions(ClickKind.fromBukkit(click))) {
            if (action instanceof fr.xyness.XCore.Gui.Actions.CommandAction
                    || action instanceof fr.xyness.XCore.Gui.Actions.CloseInventoryAction) return true;
        }
        return false;
    }

    /**
     * Called for a click on any slot that is neither an entry nor a navigation button.
     *
     * @param slot   The slot clicked.
     * @param viewer Who clicked.
     * @param click  How they clicked.
     */
    protected void onOtherClick(int slot, Player viewer, ClickType click) {
        // Nothing by default.
    }

    /**
     * Draws the fixed part of the screen: borders, filters, information items.
     *
     * @param inventory The inventory being filled.
     * @param viewer    Who is looking.
     * @param blinkOn   The current blink state.
     */
    protected void decorate(Inventory inventory, Player viewer, boolean blinkOn) {
        // Nothing by default.
    }

    /**
     * Extra placeholders for the title, on top of {@code page} and {@code max}.
     *
     * @return Alternating names and values, empty by default.
     */
    protected String[] titlePlaceholders() {
        return new String[0];
    }

    /**
     * The language key of the title. The definition's own key unless a screen serves several lists
     * from one YAML file and each wants its own heading.
     *
     * @return The key to look up.
     */
    protected String titleKey() {
        return definition.getTitleKey();
    }

    /**
     * Whether {@link #render} has to run again on every blink tick.
     *
     * <p>Off by default, and that is the answer for nearly every list: the entries are drawn once
     * per page and only the bar alternates. Turning it on means rebuilding a full page of items
     * twice a second — worth it only when an entry really does have two faces.</p>
     *
     * @return {@code true} to redraw the entries along with the bar.
     */
    protected boolean itemsBlink() {
        return false;
    }

    /**
     * How long a rendered entry is kept before being built again, in ticks.
     *
     * <p>Only consulted when {@link #itemsBlink()} is on. The two faces of an entry are cached, so
     * the blink task places an item instead of parsing a lore; every so often the cache is dropped
     * so anything live in there — a remaining time, a current bid — catches up. Five seconds is a
     * fair trade for a countdown shown in minutes.</p>
     *
     * <p>Return 0 for a value that must be exact on every tick, and accept the cost.</p>
     *
     * @return The lifetime in ticks, 0 to disable the cache.
     */
    protected long itemCacheTicks() {
        return 100L;
    }

    /**
     * How often the list is read again while the screen stays open, in ticks.
     *
     * <p>0 — the default — never: a list of warps or of sanctions does not change under the reader
     * often enough to be worth a query. A screen showing something other people are changing while
     * it is open, an auction house being the obvious one, returns an interval here.</p>
     *
     * @return The interval in ticks, 0 to never re-read.
     */
    protected long refreshTicks() {
        return 0L;
    }

    // -------------------------------------------------------------------------
    // Opening and drawing
    // -------------------------------------------------------------------------

    /**
     * Opens the screen at a given page.
     *
     * <p>{@link #items(Player)} is called off the server thread, because a list screen almost
     * always reads the database to build it. Everything after that — creating the inventory,
     * drawing it, opening it — happens on the viewer's own thread.</p>
     *
     * @param player The viewer.
     * @param page   The page, 1-based; clamped to what exists.
     */
    public void open(Player player, int page) {
        this.viewer = player;
        int requested = Math.max(1, page);

        scheduler.runAsyncTask(() -> {
            Loaded<T> loaded = read(player, requested);
            scheduler.runEntityTask(player, () -> {
                if (!player.isOnline()) return;
                build(loaded.items(), loaded.page(), loaded.pages());
                player.openInventory(inventory);
                startBlinking();
            });
        });
    }

    /**
     * One page's worth of entries and where it sits.
     *
     * @param items The entries.
     * @param page  The page they belong to.
     * @param pages How many pages there are.
     * @param <E>   What one slot shows.
     */
    private record Loaded<E>(List<E> items, int page, int pages) {}

    /**
     * Reads one page. Off the server thread.
     *
     * @param player    The viewer.
     * @param requested The page asked for.
     * @return What to draw.
     */
    private Loaded<T> read(Player player, int requested) {
        int perPage = Math.max(1, definition.pageSlots().size());
        try {
            int fixed = pageCount(player);
            if (fixed > 0) {
                // The entries say which page they are on: the page asked for, read as it is.
                int shown = Math.min(Math.max(1, requested), fixed);
                List<T> loaded = loadPage(player, shown, perPage);
                return new Loaded<>(loaded == null ? List.of() : loaded, shown, fixed);
            }
            int total = totalItems(player);
            if (total >= 0) {
                // The database pages: only the entries actually shown are read.
                int pages = Math.max(1, (int) Math.ceil(total / (double) perPage));
                int shown = Math.min(Math.max(1, requested), pages);
                List<T> loaded = loadPage(player, shown, perPage);
                return new Loaded<>(loaded == null ? List.of() : loaded, shown, pages);
            }
            List<T> all = items(player);
            Pagination<T> pagination = new Pagination<>(all == null ? List.of() : all, perPage);
            int pages = pagination.getMaxPage();
            int shown = Math.min(Math.max(1, requested), pages);
            return new Loaded<>(pagination.getPage(shown), shown, pages);
        } catch (Throwable t) {
            // An empty page, but said once per kind of menu: an error here used to look like an empty list.
            if (READ_FAILURES.add(getClass().getName())) {
                org.bukkit.Bukkit.getLogger().warning("[XCore] " + getClass().getSimpleName()
                        + " could not read its list, shown empty (reported once): " + t);
            }
            return new Loaded<>(List.of(), 1, 1);
        }
    }

    /** The menus whose read failure has already been reported. */
    private static final java.util.Set<String> READ_FAILURES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Reads the list again into the screen already open, without reopening it.
     *
     * <p>What a live list needs: the auction house showed a new listing appearing while the player
     * watched, and losing that was not the point of moving it onto this class. Unlike
     * {@link #refresh()} nothing is closed and nothing is opened, so it can run on a timer without
     * fighting the player.</p>
     *
     * <p>The page number in the title is fixed when the screen opens, so a list that grows past a
     * page boundary shows the new count only after a page change. The screens this replaced had
     * the same limitation.</p>
     */
    public void reload() {
        if (viewer == null || inventory == null) return;
        if (!inventory.equals(viewer.getOpenInventory().getTopInventory())) return;
        final Player player = viewer;
        final int requested = page;
        scheduler.runAsyncTask(() -> {
            Loaded<T> loaded = read(player, requested);
            scheduler.runEntityTask(player, () -> {
                if (!player.isOnline() || inventory == null) return;
                if (!inventory.equals(player.getOpenInventory().getTopInventory())) return;
                this.maxPage = loaded.pages();
                this.page = loaded.page();
                this.pageItems = loaded.items();
                blink.clear();
                ticksSinceRefresh = 0;
                draw();
            });
        });
    }

    /**
     * Fills the fields for one page and creates the inventory. On the viewer's thread.
     *
     * @param items   The entries of the page.
     * @param shown   The page being shown.
     * @param pages   How many pages there are.
     */
    private void build(List<T> items, int shown, int pages) {
        this.maxPage = pages;
        this.page = shown;
        this.pageItems = items;

        String[] extra = titlePlaceholders();
        String[] placeholders = new String[extra.length + 4];
        placeholders[0] = "page";
        placeholders[1] = String.valueOf(this.page);
        placeholders[2] = "max";
        placeholders[3] = String.valueOf(maxPage);
        System.arraycopy(extra, 0, placeholders, 4, extra.length);

        this.inventory = Bukkit.createInventory(this, definition.getRows() * 9,
                lang.getComponent(titleKey(), placeholders));

        blink.clear();
        ticksSinceRefresh = 0;
        draw();
    }

    /**
     * Moves to another page, keeping the screen open.
     *
     * <p>The title carries the page number, so a new inventory is opened rather than the current
     * one being refilled.</p>
     *
     * @param page The page to show.
     */
    public void goTo(int page) {
        if (viewer == null) return;
        stopBlinking();
        open(viewer, page);
    }

    /**
     * Reads the list again and redraws the page being shown. What to call after an action that
     * changed the list — a sanction lifted, an item bought.
     *
     * <p>A refresh usually runs a few ticks after the action, to let the command finish writing.
     * If the viewer has closed the screen in the meantime, nothing happens: reopening a menu
     * somebody just walked away from is not a refresh, it is a menu that will not go away.</p>
     */
    public void refresh() {
        if (viewer == null || inventory == null) return;
        if (!inventory.equals(viewer.getOpenInventory().getTopInventory())) return;
        goTo(page);
    }

    /** Which entry of the page each slot shows, as {@link #draw()} last placed them. */
    private java.util.Map<Integer, Integer> placed = java.util.Map.of();

    /** Fills the inventory with the current page. */
    protected void draw() {
        boolean on = blinkState[0];
        java.util.Map<Integer, Integer> now = new java.util.HashMap<>();
        for (int i = 0; i < pageItems.size(); i++) {
            int slot = slotOf(pageItems.get(i), i);
            if (slot < 0 || slot >= inventory.getSize() || now.containsKey(slot)) continue;
            // A slot the file puts an item of its own in (the bar, a border) is not an entry's: the
            // bar would draw over it, and a click there would still have reached the hidden entry.
            if (!definition.pageSlots().contains(slot) && definition.itemAt(slot) != null) continue;
            now.put(slot, i);
        }

        // The page's own slots and those an entry sat in before, emptied when nothing sits there now.
        java.util.Set<Integer> clear = new java.util.HashSet<>(definition.pageSlots());
        clear.addAll(placed.keySet());
        for (int slot : clear) {
            if (!now.containsKey(slot) && slot >= 0 && slot < inventory.getSize()) inventory.setItem(slot, null);
        }
        for (var entry : now.entrySet()) {
            int slot = entry.getKey();
            T item = pageItems.get(entry.getValue());
            if (itemsBlink() && itemCacheTicks() > 0) {
                inventory.setItem(slot, blink.get(slot, on, () -> render(item, viewer, on)));
            } else {
                inventory.setItem(slot, render(item, viewer, on));
            }
        }
        placed = now;

        decorate(inventory, viewer, on);
        drawBar(on);
    }

    /**
     * The entry drawn in a slot.
     *
     * @param slot A slot of the screen.
     * @return The entry, or {@code null} when the slot shows none.
     * @since 2.1
     */
    protected T entryAt(int slot) {
        Integer index = placed.get(slot);
        return index == null || index >= pageItems.size() ? null : pageItems.get(index);
    }

    /**
     * What the blink task redraws. The entries stay as they are unless {@link #itemsBlink()} says
     * otherwise, so a page of heads is built once and not forty-five times a second.
     */
    private void blinkTick() {
        if (itemsBlink()) {
            long lifetime = itemCacheTicks();
            ticksSinceRefresh += BLINK_PERIOD;
            if (lifetime > 0 && ticksSinceRefresh >= lifetime) {
                ticksSinceRefresh = 0;
                blink.clear();
            }
            draw();
            return;
        }
        decorate(inventory, viewer, blinkState[0]);
        drawBar(blinkState[0]);
    }

    /**
     * Draws the buttons of the bar where the file puts them: previous only when there is a page
     * before, next only when there is one after, back always.
     */
    protected void drawBar(boolean on) {
        for (var entry : bar().entrySet()) {
            int slot = entry.getKey();
            GuiItem button = definition.itemAt(slot);
            // A role kept at its old slot with nothing there: the screen may draw its own (XBans'
            // "back to the profile" in a file older than the button).
            if (button == null || slot >= inventory.getSize()) continue;
            switch (entry.getValue()) {
                case PREVIOUS -> inventory.setItem(slot, page > 1
                        ? guiUtils.blinkBarItem(blink, lang, button, on, viewer,
                                "page", String.valueOf(page - 1), "max", String.valueOf(maxPage))
                        : null);
                case NEXT -> inventory.setItem(slot, page < maxPage
                        ? guiUtils.blinkBarItem(blink, lang, button, on, viewer,
                                "page", String.valueOf(page + 1), "max", String.valueOf(maxPage))
                        : null);
                case BACK -> inventory.setItem(slot, guiUtils.blinkBarItem(blink, lang, button, on, viewer,
                        "page", String.valueOf(page), "max", String.valueOf(maxPage)));
            }
        }
    }

    private void startBlinking() {
        stopBlinking();
        long every = refreshTicks();
        if (every > 0) {
            refreshTask = scheduler.runEntityTaskTimer(viewer, this::reload, every, every);
        }
        blinkTask = scheduler.runEntityTaskTimer(viewer, () -> {
            if (viewer == null || !viewer.isOnline()) {
                stopBlinking();
                return;
            }
            blinkState[0] = !blinkState[0];
            blinkTick();
        }, BLINK_PERIOD, BLINK_PERIOD);
    }

    /** Stops the blink task. Called on close, and when the viewer disconnects. */
    public void stopBlinking() {
        if (blinkTask != null) {
            scheduler.cancelTask(blinkTask);
            blinkTask = null;
        }
        if (refreshTask != null) {
            scheduler.cancelTask(refreshTask);
            refreshTask = null;
        }
    }

    // -------------------------------------------------------------------------
    // Clicks
    // -------------------------------------------------------------------------

    /**
     * Routes a click. Called by XCore's listener; a subclass rarely needs to touch it.
     *
     * @param event The click.
     */
    public void handleClick(InventoryClickEvent event) {
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getClickedInventory() == null || !event.getClickedInventory().equals(inventory)) return;

        int slot = event.getSlot();
        if (!GuiUtils.handleCommonFeatures(player, slot, event.getClick(), definition)) return;

        // A command or a close the file gives the clicked button ran just above: it is the whole of
        // the click, the screen adds nothing of its own (unless an entry of the page sits there).
        if (takesOver(definition.itemAt(slot), event.getClick()) && entryAt(slot) == null) return;

        BarRole role = bar().get(slot);
        if (role != null) {
            if (role == BarRole.PREVIOUS && page > 1) {
                goTo(page - 1);
                return;
            }
            if (role == BarRole.NEXT && page < maxPage) {
                goTo(page + 1);
                return;
            }
            if (role == BarRole.BACK) {
                onBack(player, definition.itemAt(slot));
                return;
            }
        }

        T entry = entryAt(slot);
        if (entry != null) {
            onItemClick(entry, player, event.getClick());
            return;
        }
        onOtherClick(slot, player, event.getClick());
    }

    // -------------------------------------------------------------------------
    // Accessors for subclasses
    // -------------------------------------------------------------------------

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    /** @return The player this screen was opened for. */
    protected Player viewer() {
        return viewer;
    }

    /** @return The page being shown, 1-based. */
    protected int page() {
        return page;
    }

    /** @return How many pages the current list fills. */
    protected int maxPage() {
        return maxPage;
    }

    /** @return The entries on the current page. */
    protected List<T> pageItems() {
        return pageItems;
    }

    /** @return The YAML definition behind this screen. */
    protected GuiDefinition definition() {
        return definition;
    }

    /** @return The addon's GUI utilities. */
    protected GuiUtils guiUtils() {
        return guiUtils;
    }

    /** @return The addon's language namespace. */
    protected LangNamespace lang() {
        return lang;
    }

    /** @return The cache holding both faces of every blinking slot. */
    protected BlinkCache blink() {
        return blink;
    }

    /** @return The scheduler. */
    protected SchedulerAdapter scheduler() {
        return scheduler;
    }
}
