// Runs before anything is drawn, as a plain script from index.html (no inline script: the
// dashboard's Content-Security-Policy allows none). The theme, so the light one never flashes
// dark; the token of a /xcore dashboard link, taken out of the address bar at once so it does not
// sit in a history entry or a screenshot; and the first requests, started now rather than once the
// modules have loaded: on a server reached across the internet that saves a round trip or two.
(function () {
  var root = document.documentElement;
  // one theme, the dark one, as on celestis.dev
  root.setAttribute("data-theme", "dark");

  // Links carry the token in the fragment, which no server and no access log ever sees;
  // ?token= is still read, from links made by older versions.
  var token = "";
  var match = /[?&#]token=([^&#]+)/.exec(location.search + location.hash);
  // A link from /xcore dashboard carries a one-time code instead, traded below for a token.
  var code = /[?&#]code=([^&#]+)/.exec(location.search + location.hash);
  if (match) {
    try { token = decodeURIComponent(match[1]); } catch (e) { token = match[1]; }
    try { localStorage.setItem("xcore_token", token); } catch (e) {}
  }
  if (match || code) {
    // A route after the token (?token=…#/players) is kept; a token in the fragment is the fragment.
    history.replaceState(null, "", location.pathname + (location.hash.indexOf("#/") === 0 ? location.hash : ""));
  }
  if (!token) try { token = localStorage.getItem("xcore_token") || ""; } catch (e) {}

  var early = {};
  var state = { early: early, token: token };
  var take = function (path, auth) {
    var request = fetch(path, auth ? { headers: { Authorization: "Bearer " + state.token } } : undefined);
    request.catch(function () {});
    early[path] = request;
  };
  var first = function () {
    // With the session: the plugins' own words come only to a session.
    take("/api/lang", Boolean(state.token));
    if (state.token) {
      take("/api/auth", true);
      take("/api/modules", true);
      take("/api/metrics", true);
    }
  };
  if (code) {
    var value = code[1];
    try { value = decodeURIComponent(value); } catch (e) {}
    // main.js waits for this before it reads the token.
    state.ready = fetch("/api/auth/link", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: value })
    }).then(function (response) {
      return response.ok ? response.json() : null;
    }).then(function (body) {
      if (body && body.token) {
        state.token = body.token;
        try { localStorage.setItem("xcore_token", body.token); } catch (e) {}
      } else {
        state.linkSpent = true;
      }
    }, function () {
      state.linkSpent = true;
    }).then(first);
  } else {
    first();
  }
  window.__xcore = state;
})();
