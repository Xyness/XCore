// One page of XCore's dashboard inside Prism's. Since 2.3 Prism draws the tables and the figures itself;
// the configuration and XShop's grid are still XCore's own pages, in a frame of Prism's dashboard: Prism
// draws this file there and gives it window.prism, and XCore's scripts draw the page as in XCore's dashboard.
//
// The frame runs in an origin of its own: it cannot reach XCore's dashboard nor hold its session. Every
// request of XCore's scripts (fetch to /api/...) therefore goes through one of the plugin's actions, which
// sends it to XCore's dashboard from the server, with a session for whoever reads Prism's dashboard:
// "xcore" for what only reads, kept out of Prism's console, "xcore-edit" for what changes something,
// written there. Pictures asked by <img src="/api/..."> (item icons, heads) are fetched the same way.
//
// Prism sizes the frame to its page: the frame never scrolls, the dashboard around it does. What XCore
// floats over a page would sit in the middle or at the foot of a frame taller than the screen, so toasts
// go to Prism's own and dialogs open in the part of the frame the reader sees.

const nativeFetch = window.fetch.bind(window);

function bytesOf(base64) {
  const text = atob(base64);
  const bytes = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i++) bytes[i] = text.charCodeAt(i);
  return bytes;
}

async function viaPrism(path, init) {
  const method = (init && init.method) || "GET";
  const body = init && typeof init.body === "string" ? init.body : "";
  const answer = await window.prism.call(method.toUpperCase() === "GET" ? "xcore" : "xcore-edit", { method, path, body });
  const data = (answer && answer.data) || {};
  if (!answer || !answer.ok) {
    return new Response(JSON.stringify({ error: (answer && answer.message) || "XCore did not answer" }), {
      status: 502,
      headers: { "Content-Type": "application/json" },
    });
  }
  const headers = { "Content-Type": data.type || "application/json" };
  if (data.disposition) headers["Content-Disposition"] = data.disposition;
  const content = data.base64 !== undefined ? bytesOf(data.base64) : data.body ?? "";
  return new Response(data.status === 204 ? null : content, { status: data.status || 500, headers });
}

window.fetch = (input, init) => {
  const url = typeof input === "string" ? input : input && input.url;
  if (typeof url === "string" && url.startsWith("/api/")) return viaPrism(url, init);
  return nativeFetch(input, init);
};

// --- Pictures: an <img> asking /api/... is given the same picture through the action, as a blob ----

const pictures = new Map();
async function picture(path) {
  if (!pictures.has(path)) {
    pictures.set(path, viaPrism(path).then(async (response) => {
      if (!response.ok) {
        pictures.delete(path);
        return null;
      }
      return URL.createObjectURL(await response.blob());
    }));
  }
  return pictures.get(path);
}

function bridgeImage(img) {
  const src = img.getAttribute("src");
  if (!src || !src.startsWith("/api/")) return;
  img.removeAttribute("src");
  picture(src).then((url) => {
    if (url) img.setAttribute("src", url);
    else setTimeout(() => img.isConnected && img.setAttribute("src", src), 2000); // drawn by the server meanwhile
  });
}

// --- Toasts go to Prism's, at the foot of the screen rather than of the frame ----------------------

const TONES = { success: "good", danger: "bad", warning: "warn" };

function forwardToast(node) {
  if (node.dataset.forwarded) return;
  node.dataset.forwarded = "1";
  const text = (node.querySelector("p") || node).textContent.trim();
  if (text) window.prism.toast(text, TONES[node.dataset.tone]);
}

// --- What part of the frame the reader sees ---------------------------------------------------------
//
// The frame cannot read how far the dashboard around it is scrolled. Markers every 40 px down the frame
// tell it instead, as they come into view and leave it; dialogs then open in that part, already there
// when the browser focuses their first field (focusing anywhere else would scroll the dashboard to it).
// From the first marker seen to the last: never more than what is on screen.

const STEP = 40;
const seen = { top: 0, height: Math.min(window.innerHeight, 900) };
const inView = new Set();
let marks = null;

const watcher = new IntersectionObserver((entries) => {
  for (const entry of entries) {
    const index = Number(entry.target.dataset.i);
    if (entry.isIntersecting) inView.add(index);
    else inView.delete(index);
  }
  if (!inView.size) return;
  let low = Infinity;
  let high = -Infinity;
  for (const index of inView) {
    low = Math.min(low, index);
    high = Math.max(high, index);
  }
  seen.top = low * STEP;
  seen.height = (high - low) * STEP + 1;
  document.documentElement.style.setProperty("--seen-top", seen.top + "px");
  document.documentElement.style.setProperty("--seen-height", seen.height + "px");
});

function layMarks() {
  const count = Math.ceil(document.body.offsetHeight / STEP);
  if (marks && marks.childElementCount === count) return;
  if (!marks) {
    marks = document.createElement("div");
    marks.className = "prism-marks";
    marks.setAttribute("aria-hidden", "true");
    document.body.append(marks);
  }
  watcher.disconnect();
  inView.clear();
  marks.replaceChildren();
  for (let i = 0; i < count; i++) {
    const mark = document.createElement("i");
    mark.dataset.i = String(i);
    mark.style.top = i * STEP + "px";
    marks.append(mark);
    watcher.observe(mark);
  }
}

new ResizeObserver(layMarks).observe(document.body);

/** Centres an open dialog in the part of the frame on screen (CSS has put it at the top of that part). */
function placeDialog(dialog) {
  const top = seen.top;
  const height = seen.height;
  const fit = () => {
    if (!dialog.open) return;
    const own = dialog.offsetHeight;
    const at = Math.round(top + Math.max(16, (height - own) / 2));
    dialog.style.top = at + "px";
    // The frame is as tall as the page: a dialog lower than the page's foot would be cut off.
    document.body.style.minHeight = Math.ceil(at + own + 16) + "px";
  };
  fit();
  const resize = new ResizeObserver(fit);
  resize.observe(dialog);
  dialog.addEventListener(
    "close",
    () => {
      resize.disconnect();
      if (!document.querySelector("dialog[open]")) document.body.style.minHeight = "";
    },
    { once: true }
  );
}

new MutationObserver((changes) => {
  for (const change of changes) {
    if (change.type === "attributes") bridgeImage(change.target);
    for (const node of change.addedNodes || []) {
      if (node.nodeType !== 1) continue;
      if (node.tagName === "IMG") bridgeImage(node);
      else if (node.tagName === "DIALOG") placeDialog(node);
      else if (node.classList.contains("toast")) forwardToast(node);
      node.querySelectorAll && node.querySelectorAll("img[src^='/api/']").forEach(bridgeImage);
    }
  }
}).observe(document.documentElement, { subtree: true, childList: true, attributes: true, attributeFilter: ["src"] });

// --- Which page the frame shows ----------------------------------------------------------------------
//
// The page Prism opened, at first. XCore's links between pages (#/m/<module>/<page>) open the matching
// page of Prism's dashboard when it belongs to this extension; a page of another module, a player's
// profile or the list of players is drawn here, in the frame, and the browser's back button returns.

const view = document.getElementById("view");
let pageIds = {};
let home = null;
let shown = null;
let tools = null;

function routeOf(hash) {
  const parts = (hash || "")
    .replace(/^#\/?/, "")
    .split("?")[0]
    .split("/")
    .filter(Boolean)
    .map((part) => {
      try {
        return decodeURIComponent(part);
      } catch {
        return part;
      }
    });
  if (parts[0] === "player" && parts[1]) return { player: parts[1] };
  if (parts[0] === "players") return { players: true };
  if (parts[0] === "m" && parts[1]) return { module: parts[1], page: parts[2] || null };
  return { home: true };
}

function show(drawn, isHome) {
  if (shown && shown.destroy) shown.destroy();
  shown = drawn;
  view.toggleAttribute("data-home", Boolean(isHome));
  view.replaceChildren(drawn.el);
  if (drawn.mounted) drawn.mounted();
}

const PLAYERS_PERMISSION = "xcore.dashboard.players";
const CONFIG_PERMISSION = "xcore.dashboard.config";

/** A page this reader may not open, with the permission that would open it, or one that is not there. */
async function lockedOrMissing(moduleName, path) {
  const pages = await import("./pages/module.js");
  const mod = tools.findModule(moduleName);
  if (!mod) {
    const locked = tools.lockedModule(moduleName);
    return locked ? pages.noAccessPage({ mod: { name: locked }, needs: [tools.modulePermission(locked)] }) : pages.missingPage();
  }
  if (!path || !tools.isLockedPage(mod.name, path)) return pages.missingPage(mod);
  const needs = tools.lockedPageNeeds(mod.name, path);
  return pages.noAccessPage({ mod, needs: needs.length ? needs : [CONFIG_PERMISSION] });
}

async function pageView(mod, page) {
  return page.spec
    ? (await import("./pages/module.js")).specPage(mod, page)
    : (await import("./pages/legacy.js")).legacyPage(mod, page);
}

async function draw(route) {
  if (route.home) {
    show(await pageView(home.mod, home.page), true);
    return;
  }
  if (route.player || route.players) {
    if (!tools.canSeePlayers()) {
      show((await import("./pages/module.js")).noAccessPage({ needs: [PLAYERS_PERMISSION] }), false);
      return;
    }
    const players = await import("./pages/players.js");
    show(route.player ? players.profilePage(route.player) : players.playersPage(), false);
    return;
  }
  const mod = tools.findModule(route.module);
  const page = mod && (route.page ? tools.findPage(mod, route.page) : (mod.pages || [])[0]);
  if (!mod || !page) {
    show(await lockedOrMissing(route.module, route.page), false);
    return;
  }
  const id = pageIds[mod.name.toLowerCase() + "/" + page.path];
  if (mod.name === home.mod.name && id) {
    // A page of this extension: Prism's own address, tabs and title follow.
    window.prism.navigate(id);
    return;
  }
  show(await pageView(mod, page), mod.name === home.mod.name && page.path === home.page.path);
}

window.addEventListener("hashchange", () => {
  if (!home) return;
  draw(routeOf(location.hash)).catch(fail);
});

function fail(error) {
  // What XCore or the bridge said (a permission missing, say) is shown as it is; anything else is a fault.
  const said = error && typeof error.status === "number" && error.message;
  const note = document.createElement("p");
  note.className = "prism-note";
  note.textContent = said || "XCore's page could not be drawn: " + (error && error.message ? error.message : error);
  view.replaceChildren(note);
}

async function start() {
  await window.prism.ready;
  const { get } = await import("./lib/api.js");
  const i18n = await import("./lib/i18n.js");
  const modules = await import("./lib/modules.js");
  const access = await import("./lib/access.js");
  tools = {
    findModule: modules.findModule,
    findPage: modules.findPage,
    canSeePlayers: access.canSeePlayers,
    lockedModule: access.lockedModule,
    isLockedPage: access.isLockedPage,
    lockedPageNeeds: access.lockedPageNeeds,
    modulePermission: access.modulePermission,
  };
  try {
    i18n.setStrings(await get("/api/lang"));
  } catch {
    i18n.setStrings({});
  }
  access.setAccess(await get("/api/auth"));
  await modules.loadModules();
  // A 503 means the server is still fetching them: asked again a few times.
  const minecraftNames = (tries) =>
    get("/api/mclang")
      .then(async (names) => {
        i18n.setMinecraft(names);
        (await import("./ui/table.js")).refreshItemNames();
      })
      .catch((error) => {
        if (error && error.status === 503 && tries > 0) setTimeout(() => minecraftNames(tries - 1), 5000);
      });
  minecraftNames(6);

  const where = ((await window.prism.call("xcore", { method: "GET", path: "/xcore/page" })) || {}).data || {};
  pageIds = where.ids || {};
  const mod = modules.findModule(where.module || "");
  const page = mod && modules.findPage(mod, where.page || "");
  if (!mod || !page) {
    // The page Prism opened is closed to this reader: said with the permission that opens it. There is no
    // other page of XCore's to go back to from here.
    const drawn = await lockedOrMissing(where.module || "", where.page || "");
    drawn.el.querySelectorAll(".state-actions").forEach((node) => node.remove());
    show(drawn, true);
    return;
  }
  home = { mod, page };
  await draw({ home: true });
}

start().catch(fail);
