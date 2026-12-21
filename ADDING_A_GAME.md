# Adding a game to GameBox

A game is **one folder with one `index.html`**. There is no registry, no
database, no list to edit: the shell lists `app/src/main/assets/games/` and reads
a manifest block out of each file. If the block is not in a shape the parser
understands, the folder is *silently* skipped — the game simply is not there,
with one `SKIPPED` line in logcat as the only clue.

This is the checklist. Every step is load-bearing; skipping one is how "the
model added the game and it never appeared" happens.

---

## 0. The whole job at a glance

1. Copy the game to `app/src/main/assets/games/<id>/index.html`.
2. Put a `STUDIO_GAME_MANIFEST` block in the **first 30 lines**, `key: value` format.
3. Copy the tile art to `app/src/main/res/drawable-nodpi/tile_<id_with_underscores>.png`.
4. Remove every network dependency (CDN scripts, Google Fonts).
5. Wire ads through `window.NativeBridge` (interstitial and/or rewarded).
6. Make sure there is a visible **back button to the game list** — wire the one
   the game has, or add one (section 6).
7. Add `window.Game = { pause, resume, destroy }`.
8. Run the syntax gate, build, install, and read the three logcat lines that
   prove each part (parse, tile, launch, ad).

---

## 1. Put the file in place

```
app/src/main/assets/games/<id>/index.html
```

`<id>` is lowercase, hyphenated (`tic-tac-toe`, `chonk-voyage`) and is the same
string as the manifest `id:`. The folder name and the `id:` must match — the
folder is what the shell loads, the `id:` is what the rest of the app
(sections, tile art, saved progress, analytics) keys off. A mismatch produces a
game that launches but loses its identity everywhere else.

The **original** stays in `sources/Playable Games/`. That file is the reference
for art and gameplay; the shipped copy is where the manifest, ads and lifecycle
get added. Never edit the original to "fix" the shipped build.

---

## 2. The manifest block — the step that fails silently

The parser (`util/ManifestParser.kt`) accepts **exactly two** formats.

### Format A — multi-line `key: value` (use this)

```html
<!--
STUDIO_GAME_MANIFEST
id: chonk-voyage
title: Chonk Voyage
orientation: landscape
minPlayers: 1
maxPlayers: 1
aiSupport: none
online: false
tileColor: #6C4FA8
version: 1
released: 2026-12-15
-->
<!DOCTYPE html>
```

Rules that actually bite:

- The marker line `STUDIO_GAME_MANIFEST` must be inside the **first 30 lines**
  of the file. The parser never reads past line 30.
- At most **20 lines** after the marker are read.
- Each line is split on the **first colon**. So `tileColor: #6C4FA8` is fine,
  but a value containing a colon before the intended separator (`released:
  2026-12-15T10:00`) puts the rest into the value intact — harmless here, but do
  not rely on it.
- Lines without a colon are ignored. A JSON opening brace (`{`) is not a
  `key: value` line, which is why **multi-line JSON does not work** (see below).
- Comments and extra keys are ignored; only the keys in the table are read.

### Format B — legacy single-line JSON (do not use for new games)

```html
<!-- STUDIO_GAME_MANIFEST:{"id":"x","title":"X",...} -->
```

This still parses for old games, but it is one enormous line and one typo away
from a silent `JSON parse error`. New games use Format A.

### **The trap:** multi-line JSON

```html
<!--
STUDIO_GAME_MANIFEST
{
  "id": "new-game",
  "title": "New Game"
}
-->
```

This is what most games arrive with, and the parser reads it as: no `id:` line,
no `title:` line → **`scan: new-game SKIPPED: missing id or title`**. The game
is not in the app, and nothing crashes or warns in the UI. Convert it to
`key: value` and it appears.

### The keys

| key | required | meaning |
|---|---|---|
| `id` | **yes** | folder name, lowercase-hyphenated. Also the tile-art name and the saved-progress key. |
| `title` | **yes** | shown on the tile **only when it has no art**. |
| `orientation` | no | `portrait` (default) or `landscape`. Drives the activity rotation. |
| `minPlayers` | no (1) | smallest seat count, used for ordering. |
| `maxPlayers` | no (1) | **largest** seat count — this is what decides the N PLAYER sections. |
| `aiSupport` | no | `none`, or the game's own bot support string. |
| `online` | no (false) | `true` only for a real online game. |
| `tileColor` | no | hex fallback colour behind/around the tile art. |
| `viewportBg` | no | background behind the WebView, if the game needs one. |
| `version` | no | free-form; informational. |
| `banner` / `bannerBg` | no | banner ad edge/background hints. |
| `released` | **yes for a new game** | `YYYY-MM-DD`. See below. |

### `released:` is not decoration

`released` is what puts the game at the **top** of every player page and gives
it the **NEW** badge for 10 calendar days (`util/NewGameWindow.kt`,
`ReleaseDate.parse`). A missing or malformed date does not error — the game is
treated as `UNKNOWN`, so it sorts as an old game and never gets the badge. Use
the date you are actually shipping it.

### Which section a game lands in

The sections are **derived from `maxPlayers`**, never declared:

- **1 PLAYER** lists games with `maxPlayers >= 1` — i.e. every game.
- **2 PLAYERS** lists `maxPlayers >= 2`, **3 PLAYERS** `>= 3`, and so on.
- Party games (the ids hard-coded in `ModeActivity.PARTY_GAME_IDS`) are excluded
  from every N PLAYER page and appear only under Party Games + All Games.
- **ALL GAMES** always lists everything.

So a brand-new 1-player game must set `minPlayers: 1` / `maxPlayers: 1`; it
will then show in **1 PLAYER** and **ALL GAMES**, and in no other section.

---

## 3. Tile art

```
app/src/main/res/drawable-nodpi/tile_<id with '-' replaced by '_'>.png
```

The shell looks the drawable up by name (`ui/GameAdapter.kt`):

```kotlin
"tile_${gameId.lowercase().replace('-', '_')}"
```

- `chonk-voyage` → `tile_chonk_voyage.png`
- `tic-tac-toe` → `tile_tic_tac_toe.png`

`drawable-nodpi` means "use these pixels as-is" — do not put tiles in
`drawable`/`drawable-xxhdpi`, where the density scaling will blur them. Tiles are
large squares (1250×1250 is typical); 1–3 MB each is normal.

**When art exists, the tile's title text is hidden** — the art has to carry the
name. If you add art and the name disappears, that is the feature working, not a
bug. If you *want* the text, do not add the drawable.

A misnamed file is invisible: no art, and the game still works with its title
text. That is the second most common "it half-worked" report.

---

## 4. No network at runtime

The APK is offline-first and the contract forbids runtime network calls. Before
shipping, remove:

- portal SDKs (`sdk.crazygames.com`, Poki, etc.),
- Google Fonts / CDN stylesheets,
- any `fetch`/`XMLHttpRequest` to a remote host.

Fonts fall back to the system stack; portal SDK calls get replaced with the
shell's ad bridge (next section). Grep the file for `http` before you build.

The shell injects its four page scripts itself (`dpr.js`, `fullscreen.js`,
`canvaswatch.js`, `audiotracker.js`) at page start, commit and load, so a new
game does **not** need the `<script src="../../shell/...">` tags older games
carry. Adding them is harmless if you copy an old game's header.

---

## 5. Ads

Everything goes through `window.NativeBridge`. Two rules that matter more than
the API itself:

1. **The arity must match exactly.** `@JavascriptInterface` methods are
   overload-sensitive: calling `showInterstitial(name)` when the method takes
   `(String, String?)` throws. Always pass every argument.
2. **The callback name must exist on `window` before the call**, and should be
   unique per request. The shell calls it *by name*; a missing or shared name is
   a dead button or two requests overwriting each other.

The shell decides *whether* an ad may run (`ads/AdPolicy.kt`): app-wide
interstitial gap, rewarded cooldowns, one revive per run, offline checks. The
game only asks.

### Interstitial

```js
const Studio = {
  interstitial(onDone, placement) {
    const b = window.NativeBridge;
    if (!b || !b.showInterstitial) { onDone && onDone(); return; }
    const n = '__gameInterCb' + (++seq);
    window[n] = function () { try { delete window[n]; } catch (e) {} onDone && onDone(); };
    try { b.showInterstitial(n, placement || 'break'); }
    catch (e) { try { delete window[n]; } catch (_) {} onDone && onDone(); }
  }
};
```

Place it between rounds, **not** mid-action, and always continue in the
callback — a suppressed ad calls back with `"skipped"`, so the game must not
wait for an ad that will never appear.

### Rewarded

```js
b.showRewardedAd(name, placement, kind);   // kind: 'revive' | 'unlock' | 'NORMAL'
```

The callback receives a token, and only one of them pays out:

| token | meaning |
|---|---|
| `granted` | the reward was earned — do the thing |
| `closed` | ad watched, dismissed unearned |
| `unavailable` | no fill / not loaded |
| `offline` | no connection |
| `cooldown` or `cooldown:Ns` | too soon, `N` seconds left |
| `limit_reached` | the per-run cap is spent |
| `first_session` / `forbidden` | policy refusal |

Two details that were learned the hard way:

- **`granted` arrives after the ad has closed**, not while it is on screen. Do
  not resume gameplay on a timer.
- `kind: 'revive'` is required for a continue-after-death offer, so the shell
  can cap it at one per run. Omitting `kind` makes the shell infer it from the
  placement name, which fails for names that do not contain
  `revive`/`continue`/`life`.
- Hide or disable the button after a refusal that is not time-based, and re-arm
  it from `cooldown:Ns` rather than letting the player tap a dead control.

An ad bridge that is absent (opening the file in a browser) must fall through to
"run the action anyway" — never leave the player stuck because the shell is not
there.

---

## 6. The back button — check it, do not assume it

**Every game must have a visible control that leaves it.** The shell deliberately
swallows the system Back press while a game is open: the first two presses only
show a hint, and getting out that way takes three presses within 2.5 s
(`GameActivity.onSystemBackPressed`, `installBackBlock`). So an in-page exit is the
only reasonable way home, and it is the one piece of integration that is easy to
forget, because the game *looks* finished without it.

What to do, in this order:

1. **Look for an existing exit control.** Anything labelled BACK, HOME, EXIT or a
   chevron on the title/menu screen. Common traps:
   - a `HOME` button that only returns to the game's **own** title screen (it
     does not leave the game);
   - a `BACK` button that only goes up one level *inside* the game;
   - a control that was wired to a portal SDK (`CrazyGames.SDK.game.*`), which no
     longer exists in the APK — it looks present but does nothing.
2. **If it exists, make it work**: point it at the shell exit.
3. **If it does not exist, add one** — the game screen's top-left corner, in the
   game's own art style, never a bare white default.

The exit itself is one call:

```js
Studio.exit();          // wrapper: NativeBridge.exitGame(), browser: history.back()
```

```js
// the bridge method behind it (GameActivity → NativeBridge):
@JavascriptInterface fun exitGame()   // arity 0 - call it with no arguments
```

Implementation pattern (Chonk Voyage, 2026-12-15):

```html
<button type="button" id="btnExit" aria-label="Back to the game list">
  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3.2"
       stroke-linecap="round" stroke-linejoin="round"><path d="M15 4l-8 8 8 8"/></svg>
</button>
```

```css
#btnExit{position:absolute;top:14px;left:14px;width:48px;height:48px;
  border-radius:16px;background:var(--cream);border:3.5px solid var(--ink);
  box-shadow:0 4px 0 var(--ink2);display:flex;align-items:center;
  justify-content:center;color:var(--ink);z-index:6}
```

```js
$('btnExit').onclick = () => { sfx.click(); Studio.exit(); };
```

Notes that save a second round trip:

- Put the button inside the game's **title/menu screen** so it disappears during
  play (a stray exit over the canvas is a mis-tap). The pause menu already
  reaches the title screen.
- The shell's bars/overlays sit above the page, so keep the control out of the
  very top-left corner if the game is landscape and the shell draws anything
  there — `top:14px` is clear on both orientations today.
- Never call `window.NativeBridge.exitGame()` directly: the wrapper keeps the
  exact-arity contract and still works when the file is opened in a browser.
- This is *not* the system Back handler. Do not try to intercept Back in JS to
  fake an exit; the shell owns that key on purpose.

---

## 7. Lifecycle

`GameActivity` pauses and resumes the game through the page's `window.Game`:

```js
window.Game = {
  pause()   { /* stop the loop, save the run */ },
  resume()  { /* restart the loop */ },
  destroy() { /* tear down audio/timers */ }
};
```

Without it, the WebView keeps simulating (and draining battery) while the player
is in the shell, and a run can be corrupted on return.

---

## 8. Build, install, verify

```powershell
# syntax gate - catches a broken inline <script> in a second
node Tools/_check_js_syntax.js app/src/main/assets/games/<id>/index.html

# build (debug is what goes to the test phone)
.\gradlew.bat :app:assembleDebug

# install over the existing debug build
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Then read the four lines that prove it worked:

```powershell
adb logcat -d -s ManifestParser        # scan: <id> → parsed <id>
adb logcat -d -s ModeActivity          # Game tile clicked: <id>, ...
adb logcat -d -s GameActivity          # Launching game <id>: mode=..., players=...
adb logcat -d -s NativeBridge          # Interstitial/Rewarded requested: ...
```

- `scan: <id> SKIPPED: ...` → the manifest block (section 2).
- `parsed <id>` but no art on the tile → the drawable name (section 3).
- Art but the game is missing from a section → `maxPlayers` (section 2).
- The game runs but no ad ever fires → the bridge call, arity, or callback name
  (section 5).

---

## 9. Why this keeps going wrong

The failure mode is always the same: **the game is skipped and nothing says so.**
There is no build error, no crash, no warning in the UI. A model that edits the
HTML and stops there has no way to know the manifest was unreadable, the tile
was misnamed, the ad callback name did not exist, or the exit button was never
wired. The four checks below are the whole discipline:

1. Is the manifest `key: value`, and inside the first 30 lines?
2. Is the drawable `tile_<id_with_underscores>` in `drawable-nodpi`?
3. Does logcat say `parsed <id>`, and does the ad request log appear when the
   button is tapped?
4. Is there a visible exit that actually returns to the game list — present,
   styled, and wired to `Studio.exit()`?

If all four are yes and it is still wrong, the problem is inside the game, not
in the integration.
