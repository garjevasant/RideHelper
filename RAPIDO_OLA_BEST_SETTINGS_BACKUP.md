# Rapido & Ola Best Working Settings Backup (`v1.0.11`)

- **Captured Date:** 2026-12-17
- **Git Commit:** `eb4dbd8` (`v1.0.11: Rapido v1.0.3 speed, multi-area Go-To, Max Pickup/Drop km, Admin Drivers health & exact expiry`)
- **Purpose:** Safe reference snapshot of Rapido's fast trip-accept pipeline and Ola's current working configuration so Rapido (or Ola) can be restored cleanly to this exact state if any future change breaks speed or reliability.

---

## 1. RemoteSpeedConfig & TapPolicy Defaults

### `DeviceTuning.kt` (`RemoteSpeedConfig.Companion`, lines 280–293)
- **Rapido:**
  - `DEFAULT_RAPIDO_GAP_MS = 15L` (clamp: `10L..500L`)
  - `DEFAULT_RAPIDO_HOLD_MS = 12` (clamp: `8..120`)
  - `DEFAULT_RAPIDO_MAX_TAPS = 24` (clamp: `1..30`)
- **Ola:**
  - `DEFAULT_OLA_GAP_MS = 40L` (clamp: `15L..600L`)
  - `DEFAULT_OLA_HOLD_MS = 16` (clamp: `8..120`)
  - `DEFAULT_OLA_MAX_TAPS = 10` (clamp: `1..20`)

### `TurboEngineSupport.kt` (`TapPolicy`, lines 879–931)
- `GIVE_UP_MS = 12_000L`
- `RAPIDO_SPOTS = arrayOf([0, 0], [-25, 0], [25, 0], [-12, -15], [12, 15], [-35, 10], [35, -10], [-6, 20], [6, -20])`
- `RAPIDO_HOLDS = intArrayOf(12, 18, 12, 30, 15, 12, 40, 18, 12)`
- `touchApp(app)`: `app != "Rapido"` (`false` for Rapido, `true` for Ola)

---

## 2. Exact Tap Execution Path (`TripAccessibilityService.kt`)

### Rapido Best Fast-Path & Tap Behavior
1. **Entry (`scanWindowAndAct`, lines 686–690):** Calls `tryFastRapido(pkg, root, acceptWords, startedNs)` first.
2. **`tryFastRapido` (lines 2834–2863):**
   - Tries cached `loadLearnedViewId(pkg)` via `root.findAccessibilityNodeInfosByViewId(vid)`.
   - Falls back to `findFastAcceptByWords(pkg, root, acceptWords, arrayOf("Accept", "Accept Ride", "स्वीकार", "स्वीकारा"))`.
   - Calls `tryFastCandidates("Rapido", ...)`.
   - Only switches queued sidebar tabs right there if `fastResult == false` (`trySwitchEligibleQueuedTab("Rapido", pkg, root, requireMultipleTabs = false)`).
3. **`scopedCardScan` (lines 2738–2759):**
   - Passes `skipRapidoLeftTabs = isRapidoPkg` into `scanRoot(container, maxNodes = 250, skipRapidoLeftTabs = true)`.
   - Stops before climbing into multi-order outer wrapper (`mixedMultiOrder && best != null`).
   - **Immediate early return for Rapido (line 2759):**
     ```kotlin
     if (isRapidoPkg) return best
     ```
     Fires as soon as the first valid offer card (`fare >= 0.0` + distances or address) is parsed.
4. **First Tap (`executeAcceptNow`, lines 1338–1340):**
   - `useZeroHold = app != "Rapido" && HelperTap.available()` → `false` for Rapido.
   - `performClickOrTouch(node, "Rapido", tapIdx = 0, zeroHold = false, skipRefresh = alreadyVerified)`.
5. **Click / Touch Order (`performClickOrTouch`, lines 1427–1479):**
   - Since `!TapPolicy.touchApp("Rapido")` is `true`:
     1. Calls `findSaneClickable(node, rect)` → `clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)` **first** (~1–3 ms).
     2. Only falls back to `HelperTap.tapStyled(x, y, holdMs, zeroHold = false)` if `ACTION_CLICK` fails.
     3. Last fallback: `dispatchGesture` (`minStroke = 22`).
   - On retries (`tapIdx > 0`), applies `RAPIDO_SPOTS` micro-offsets (`±25/35/12/6 px`) and `RAPIDO_HOLDS` (`12, 18, 12, 30, 15, ... ms`) every `15 ms` (`gapFor("Rapido")`).

---

### Ola Current Working Path (Baseline `v1.0.11`)
1. **Entry (`scanWindowAndAct`, lines 678–681):** Calls `tryFastPathOla(pkg, root, acceptWords, startedNs)`.
2. **`tryFastPathOla` (lines 3078–3111):**
   - Searches `$pkg:id/dl_button_positive` (skipping `"ok"` and decline labels), falls back to `findFastAcceptByWords` (`"Accept", "Accept Ride", "Confirm", "स्वीकार", "स्वीकारा", "स्वीकार करा", "स्वीकार करें"`).
   - Guards against `"Developer Option Enabled"` dialog.
3. **`OlaCountdown` (`TurboEngineSupport.kt`, lines 137–219):**
   - `BURST_BEFORE_NS = 20_000_000L`, `BURST_AFTER_NS = 40_000_000L`
   - `ONE_AFTER_NAP_NS = 5_000_000L`, `ONE_CALM_NS = 8_000_000L`
   - `ONE_CLOSE_AFTER_FIRST_NS = 700_000_000L`, `ONE_CLOSE_BEFORE_NS = 150_000_000L`, `ONE_CLOSE_NS = 500_000L`
   - `ONE_WATCH_AFTER_NS = 15_000_000_000L`, `LAST_NUMBER_NS = 1_000_000_000L`
   - `ONE_BACKUP_GAP_NS = longArrayOf(40_000_000L, 100_000_000L, 250_000_000L)`
   - When `OlaCountdown.counting(label)` is `true`, `evaluateAndActOnOffer` (lines 936–940) arms `olaArm(...)` → `olaWatchLoop` + pre-tap/1 ms `olaBurst` (`HelperTap.tapStyled(x, y, 25, true)`).
4. **Live Tap (`executeAcceptNow`, lines 1339–1347 & `performClickOrTouch`, lines 1444–1479):**
   - `useZeroHold = true` when `HelperTap.available()` (`sendLine("H $x $y")`).
   - `TapPolicy.touchApp("Ola")` is `true` → uses `HelperTap.tapStyled(x, y, holdMs, zeroHold)` first, then `dispatchGesture` (`minStroke = 40`), then `ACTION_CLICK`.
   - Fires `olaRapid(pkg, tripKey, node)` after initial tap.

---

## 3. Restore Instructions
If future edits slow down or break Rapido (or Ola):
1. Compare against git commit `eb4dbd8` using `git diff eb4dbd8 -- app/src/main/java/com/tripfilter/turbo/`.
2. Ensure Rapido retains:
   - `TapPolicy.touchApp("Rapido") == false` (`ACTION_CLICK` first, `minStroke = 22`).
   - `DEFAULT_RAPIDO_GAP_MS = 15L`, `DEFAULT_RAPIDO_HOLD_MS = 12`, `DEFAULT_RAPIDO_MAX_TAPS = 24`, plus `RAPIDO_SPOTS` & `RAPIDO_HOLDS`.
   - `if (isRapidoPkg) return best` inside `scopedCardScan`.
   - `tryFastRapido` calling `trySwitchEligibleQueuedTab` only when `fastResult == false`.
