// Talking to the panel.
//
// Every route is XCore's or a module's, unchanged: the token goes in an Authorization header, an
// answer is JSON — or a file, for the exports a page offers. Three things are handled here once
// rather than on every page. A route nobody
// registered is answered with a JSON 404 marked unknownRoute (index.html by older panels: an
// answer that is not JSON counts as missing too). A 401 on any call means the session ran out while the page was open: the
// dashboard goes back to the login screen and says so. And a 403 that names a permission is the
// panel holding the reader to their in-game permissions: the error says which one, in the
// reader's language, and the dashboard learns again what it may show.

import { t } from "./i18n.js";

const TOKEN_KEY = "xcore_token";

export const token = {
  get() {
    try {
      return localStorage.getItem(TOKEN_KEY) || "";
    } catch {
      return "";
    }
  },
  set(value) {
    try {
      localStorage.setItem(TOKEN_KEY, value);
    } catch {
      // Storage refused (a private window): the session lasts as long as the page.
    }
    memory = value;
    dropEarly();
  },
  clear() {
    try {
      localStorage.removeItem(TOKEN_KEY);
    } catch {
      // Nothing stored to remove.
    }
    memory = "";
    dropEarly();
  },
};

/**
 * Forgets the requests index.html started, once the token they carried is gone: an answer made
 * for that session — its module list above all, which follows its owner's permissions — must not
 * be handed to the next one.
 */
function dropEarly() {
  if (window.__xcore) window.__xcore.early = {};
}

// The token index.html read, for a browser that refuses storage: the session then lasts as long
// as the page. Read when needed: index.html may still be trading a link's code for it.
let memory = null;
const current = () => token.get() || (memory !== null ? memory : (window.__xcore && window.__xcore.token) || "");

export class ApiError extends Error {
  /**
   * @param {number} status HTTP status, or 0 when the server could not be reached.
   * @param {string} message What the server said ({"error": "..."}), or the status.
   * @param {string[]|null} permissions On a refusal for want of a permission, the nodes that
   *   would have let the reader through — any one of them.
   * @param {object|null} body The answer as the server sent it, for a page that reads more of it.
   */
  constructor(status, message, permissions = null, body = null) {
    super(message || `HTTP ${status}`);
    this.status = status;
    this.permissions = permissions;
    this.body = body;
  }
}

let onUnauthorized = () => {};
let onForbidden = () => {};

/** What to do when a call comes back 401: set once by the boot code. */
export function whenUnauthorized(handler) {
  onUnauthorized = handler;
}

/** What to do when the panel refuses a call for want of a permission: set once by the boot code. */
export function whenForbidden(handler) {
  onForbidden = handler;
}

/** The permissions a 403 names: any one of them would have done. Null for a refusal of another kind. */
function permissionsOf(body) {
  if (!body || typeof body !== "object") return null;
  const anyOf = Array.isArray(body.anyOf) ? body.anyOf.filter((node) => typeof node === "string" && node) : [];
  if (anyOf.length) return anyOf;
  return typeof body.permission === "string" && body.permission ? [body.permission] : null;
}

/** A list of permission nodes as a sentence reads them: "a", "a or b". */
export const nodeList = (nodes) => nodes.join(t("permission-or"));

/**
 * Requests started by index.html before any module had loaded, so the first page does not wait
 * for the scripts and then for the server in turn. Each one is used once, by the first call for
 * the same path; anything later asks again.
 */
function prefetched(path) {
  const early = window.__xcore && window.__xcore.early;
  if (!early || !early[path]) return null;
  const response = early[path];
  delete early[path];
  return response;
}

function headers(json) {
  const out = {};
  const value = current();
  if (value) out.Authorization = `Bearer ${value}`;
  if (json) out["Content-Type"] = "application/json";
  return out;
}

async function read(response, path) {
  const type = response.headers.get("Content-Type") || "";
  const isJson = type.includes("json");
  let body = null;
  if (isJson) {
    try {
      body = await response.json();
    } catch {
      body = null;
    }
  }
  if (response.status === 401 && path !== "/api/auth") onUnauthorized();
  if (response.status === 403) {
    // "Missing permission: xbans.unban" is the panel answering a script. A module's own refusal
    // ("this player cannot be sanctioned") names no permission and is shown as it is.
    const nodes = permissionsOf(body);
    if (nodes) {
      onForbidden(nodes, path);
      throw new ApiError(403, t("no-permission-action", { permission: nodeList(nodes) }), nodes, body);
    }
    // What no permission opens: saving the configuration of a plugin that names none for it.
    if (body && body.operator === true) {
      onForbidden([], path);
      throw new ApiError(403, t("no-permission-operator"), [], body);
    }
  }
  // A route nobody registered: missing, as when the panel answered it with index.html.
  if (response.status === 404 && body && body.unknownRoute === true) throw new ApiError(404, "");
  if (!response.ok) {
    // Some refusals explain themselves in a second field: "Password refused" says little
    // without the policy sentence that follows it.
    const said = body && typeof body === "object" ? [body.error, body.message].filter((part) => typeof part === "string" && part) : [];
    throw new ApiError(response.status, [...new Set(said)].join(" — "), null, body && typeof body === "object" ? body : null);
  }
  if (!isJson) throw new ApiError(404, "");
  return body;
}

/** GET a JSON route. Throws ApiError on any failure. */
export async function get(path, { signal } = {}) {
  let response;
  try {
    response = (await prefetched(path)) || (await fetch(path, { headers: headers(false), signal }));
  } catch (error) {
    if (error && error.name === "AbortError") throw error;
    throw new ApiError(0, "");
  }
  return read(response, path);
}

/** POST a JSON body. Throws ApiError carrying the server's own message when it gives one. */
export async function post(path, body) {
  let response;
  try {
    response = await fetch(path, { method: "POST", headers: headers(true), body: JSON.stringify(body || {}) });
  } catch {
    throw new ApiError(0, "");
  }
  return read(response, path);
}

/**
 * The name a download asks to be saved under (Content-Disposition), or the last word of its path
 * when the server names none. The encoded form — filename*=UTF-8''... — wins over the plain one,
 * which cannot carry an accent.
 */
function fileName(disposition, path) {
  let name = "";
  const encoded = /filename\*\s*=\s*[\w-]*'[^']*'([^;]+)/i.exec(disposition);
  if (encoded) {
    try {
      name = decodeURIComponent(encoded[1].trim());
    } catch {
      name = "";
    }
  }
  if (!name) {
    const plain = /filename\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;]+))/i.exec(disposition);
    if (plain) name = plain[1] !== undefined ? plain[1].replace(/\\(.)/g, "$1") : plain[2].trim();
  }
  // Only ever a name: a folder in it is dropped, and so is what no file system takes.
  name = name.split(/[\\/]/).pop().replace(/[\u0000-\u001f<>:"|?*]/g, "").trim();
  return name || path.split("?")[0].split("/").filter(Boolean).pop() || "download";
}

/**
 * GET a file rather than JSON: an export a page offers. Asked with the session's token, which a
 * plain link could not carry, and refused like any other call. Resolves to the file and the name
 * to save it under.
 */
export async function download(path) {
  let response;
  try {
    response = await fetch(path, { headers: headers(false) });
  } catch {
    throw new ApiError(0, "");
  }
  // A refusal is JSON like everywhere else: read() says why, and always throws on one.
  if (!response.ok) await read(response, path);
  const disposition = response.headers.get("Content-Disposition") || "";
  // The catch-all's index.html, for a route nobody registered, is not a file to save.
  if (!disposition && (response.headers.get("Content-Type") || "").includes("text/html")) throw new ApiError(404, "");
  return { blob: await response.blob(), name: fileName(disposition, path) };
}

/** A path with a query string built from the defined, non-empty values of `params`. */
export function withQuery(path, params) {
  const parts = [];
  for (const key in params) {
    const value = params[key];
    if (value === null || value === undefined || value === "") continue;
    parts.push(`${encodeURIComponent(key)}=${encodeURIComponent(value)}`);
  }
  if (parts.length === 0) return path;
  return path + (path.includes("?") ? "&" : "?") + parts.join("&");
}

/** The base of a module's routes, as the panel registers them: /api/<name in lower case>. */
export const moduleBase = (name) => `/api/${String(name).toLowerCase()}`;
