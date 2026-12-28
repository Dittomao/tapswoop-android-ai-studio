/**
 * Android host adapter — loaded by TapSwoopServer immediately before bridge.js.
 *
 * `__tapswoopHost` is the object injected with WebView.addJavascriptInterface.
 * Its calls are synchronous across the bridge (JNI call from the JS thread), so
 * we expose it as the three primitives bridge.js expects and nothing more.
 *
 * This file is deliberately tiny: bridge.js stays platform-neutral and testable
 * in Chrome, and this stays trivially auditable.
 */
(function () {
	"use strict";

	var host = window.__tapswoopHost;
	if (!host) {
		return;
	}

	// Tier 1.1 — durable `localStorage` across cold starts. The loopback
	// port is ephemeral, so every launch is a new origin and Chromium scopes
	// the previous run's storage away. The native host mirrors each mutation
	// into app-private preferences; here we seed the fresh origin from that
	// snapshot (React has not mounted yet — this file loads before it) and
	// then mirror every later mutation back. Only `window.localStorage`
	// mirrors: the wrappers sit on the shared `Storage.prototype`, so the
	// identity check inside is what keeps `sessionStorage` untouched.
	//
	// Every native (synchronous JNI) call below can throw — a dead host
	// binding, a failed preferences write. Mirroring must never throw
	// into the app's own localStorage call, but it must not fail silently
	// either: log the first failure per context so it reaches logcat.
	var loggedStorageFailures = {};
	function logStorageMirrorFailure(context, error) {
		if (loggedStorageFailures[context]) return;
		loggedStorageFailures[context] = true;
		try {
			if (typeof console !== "undefined" && console && (console.warn || console.error)) {
				var log = console.warn || console.error;
				log.call(
					console,
					"[bridge] web storage mirror failed (" + context + "):",
					error && error.message ? error.message : error,
				);
			}
		} catch (_) {}
	}

	try {
		if (typeof host.readWebStorageSnapshot === "function" &&
			typeof Storage !== "undefined" && window.localStorage) {
			var localStorageRef = window.localStorage;
			var originalSetItem = Storage.prototype.setItem;
			var originalRemoveItem = Storage.prototype.removeItem;
			var originalClear = Storage.prototype.clear;
			function migrateStorageKey(key) {
				if (key === "recordly_custom_fonts") return "tapswoop_custom_fonts";
				if (key.indexOf("recordly.tapswoop.onboarding.") === 0) {
					return "tapswoop.onboarding." + key.slice("recordly.tapswoop.onboarding.".length);
				}
				if (key.indexOf("recordly.tapswoop.") === 0) {
					return "tapswoop." + key.slice("recordly.tapswoop.".length);
				}
				if (key.indexOf("recordly.") === 0) return "tapswoop." + key.slice("recordly.".length);
				if (key.indexOf("recordly_") === 0) return "tapswoop_" + key.slice("recordly_".length);
				return key;
			}
			function migrateStorageValue(value) {
				return String(value)
					.split(".recordly.json").join(".tapswoop.json")
					.split(".recordly-session.json").join(".tapswoop-session.json");
			}
			try {
				var snapshot = JSON.parse(String(host.readWebStorageSnapshot() || "{}"));
				if (snapshot && typeof snapshot === "object") {
					Object.keys(snapshot).forEach(function (key) {
						try {
							var targetKey = migrateStorageKey(key);
							var value = migrateStorageValue(snapshot[key]);
							if (localStorageRef.getItem(targetKey) === null) {
								originalSetItem.call(localStorageRef, targetKey, value);
							}
							if (targetKey !== key) {
								if (typeof host.setWebStorageItem === "function") {
									host.setWebStorageItem(targetKey, value);
								}
								if (typeof host.removeWebStorageItem === "function") {
									host.removeWebStorageItem(key);
								}
							}
						} catch (error) {
							logStorageMirrorFailure("seed", error);
						}
					});
				}
			} catch (error) {
				// A malformed snapshot must not block the mirror below.
				logStorageMirrorFailure("snapshot", error);
			}
			function mirrorWrapper(original, mirror, apply, context) {
				if (!mirror || !original || original.__tapswoopWebStorageMirror) return;
				try {
					var wrapped = function () {
						var result = original.apply(this, arguments);
						if (this === localStorageRef) {
							try { apply(mirror, arguments); } catch (error) {
								logStorageMirrorFailure(context || "mirror", error);
							}
						}
						return result;
					};
					wrapped.__tapswoopWebStorageMirror = true;
					return wrapped;
				} catch (error) {
					logStorageMirrorFailure((context || "mirror") + " install", error);
					return null;
				}
			}
			if (typeof host.setWebStorageItem === "function") {
				var setWrapper = mirrorWrapper(originalSetItem, host.setWebStorageItem, function (mirror, args) {
					mirror.call(host, String(args[0]), String(args[1]));
				}, "setItem");
				if (setWrapper) {
					try { Storage.prototype.setItem = setWrapper; } catch (error) {
						logStorageMirrorFailure("setItem install", error);
					}
				}
			}
			if (typeof host.removeWebStorageItem === "function") {
				var removeWrapper = mirrorWrapper(originalRemoveItem, host.removeWebStorageItem, function (mirror, args) {
					mirror.call(host, String(args[0]));
				}, "removeItem");
				if (removeWrapper) {
					try { Storage.prototype.removeItem = removeWrapper; } catch (error) {
						logStorageMirrorFailure("removeItem install", error);
					}
				}
			}
			if (typeof host.clearWebStorage === "function") {
				var clearWrapper = mirrorWrapper(originalClear, host.clearWebStorage, function (mirror) {
					mirror.call(host);
				}, "clear");
				if (clearWrapper) {
					try { Storage.prototype.clear = clearWrapper; } catch (error) {
						logStorageMirrorFailure("clear install", error);
					}
				}
			}
		}
	} catch (error) {
		// Storage unavailable on this origin: keep the native behavior.
		logStorageMirrorFailure("unavailable", error);
	}

	// Android Back is a navigation stack, not an app exit:
	//   1. Onboarding is mandatory; Back steps to the previous page.
	//   2. An open account menu or dropdown/listbox closes.
	//   3. The top Cut Room overlay closes (Settings sheet, drawer, inline
	//      crop/tools, aspect picker, export menu, rename field, search,
	//      selection toolbar).
	//   4. A visible modal/dialog above the editor closes.
	//   5. On the editor, Back opens Home (the same as the Home button).
	//   6. On Home with nothing open, Back falls through so Android exits.
	// An active export intercepts Back earlier in the stack (see backTarget):
	// it can dismiss the cancel confirmation, or request it, but never abort
	// an export unconfirmed.
	// Escape is the renderer's own dismissal path; the close/back buttons are
	// fallbacks for surfaces that do not listen for it (e.g. HeroUI backdrop
	// siblings).
	var backTextInputSelector =
		"input:not([type]), input[type='text'], input[type='search'], " +
		"input[type='email'], input[type='number'], input[type='tel'], " +
		"input[type='url'], input[type='password'], textarea";

	function backIsVisible(element) {
		// HeroUI also assigns alertdialog to transient status toasts. A toast
		// must never swallow the first Back press or impersonate a confirmation.
		if (!element || element.closest(".toast") || !element.getClientRects().length ||
			element.closest("[data-back-destination], [data-exiting], [data-cut-exiting]")) return false;
		// Opening overlays fade in from opacity 0, so opacity alone is not
		// "hidden"; mounted-but-exiting overlays are identified by their state
		// attribute (and pointer-events) instead.
		if (element.hasAttribute("data-exiting") || element.hasAttribute("data-cut-exiting")) return false;
		var style = window.getComputedStyle(element);
		return style.display !== "none" && style.visibility !== "hidden" &&
			style.pointerEvents !== "none";
	}

	function backLastVisible(selector, root) {
		var scope = root || document;
		var elements = scope.querySelectorAll(selector);
		for (var index = elements.length - 1; index >= 0; index -= 1) {
			if (backIsVisible(elements[index])) return elements[index];
		}
		return null;
	}

	function backFirstVisible(root, selector) {
		if (!root) return null;
		var elements = root.querySelectorAll(selector);
		for (var index = 0; index < elements.length; index += 1) {
			if (backIsVisible(elements[index])) return elements[index];
		}
		return null;
	}

	function backClick(element) {
		if (!element) return false;
		element.click();
		return true;
	}

	function backEscape(element) {
		if (!element) return false;
		var event = new KeyboardEvent("keydown", {
			key: "Escape",
			code: "Escape",
			keyCode: 27,
			which: 27,
			bubbles: true,
			cancelable: true,
		});
		element.dispatchEvent(event);
		return event.defaultPrevented;
	}

	// Back targets are matched only on locale-independent hooks
	// (data-slot / data-cut-* / data-export-cancel / ARIA roles): visible
	// button text and aria-labels are localized, so matching English
	// labels ('Close', 'Cancel') would silently stop working in other
	// languages. Surfaces without a structural close hook still dismiss
	// through the role="dialog" Escape path below.
	function backModalTarget(homeVisible) {
		var triggers = document.querySelectorAll(
			"[data-slot='modal-close-trigger'], [data-slot='modal-close'], " +
				"[data-cut-close], [data-cut-back]",
		);
		for (var index = triggers.length - 1; index >= 0; index -= 1) {
			var trigger = triggers[index];
			if (!backIsVisible(trigger)) continue;
			if (trigger.closest(".dashboard-surface.cut-dashboard")) continue;
			// Surfaces behind an open Home belong to the surface it replaced.
			if (homeVisible && trigger.closest(".cut-editor")) continue;
			return trigger;
		}
		var dialogs = document.querySelectorAll("[role='dialog'], [role='alertdialog']");
		for (var dialogIndex = dialogs.length - 1; dialogIndex >= 0; dialogIndex -= 1) {
			var dialog = dialogs[dialogIndex];
			if (!backIsVisible(dialog)) continue;
			if (dialog.classList.contains("dashboard-surface")) continue;
			if (homeVisible && dialog.closest(".cut-editor")) continue;
			return dialog;
		}
		return null;
	}

	function backCloseModal(target) {
		if (target.matches("[role='dialog'], [role='alertdialog']")) {
			backEscape(backFirstVisible(target, backTextInputSelector) || target);
			return true;
		}
		return backClick(target);
	}

	function backCloseOverlay(overlay, homeVisible) {
		var direct = backFirstVisible(overlay, "[data-cut-close], [data-cut-back]");
		if (backClick(direct)) return true;
		// Dialogs rendered inside the overlay (webcam crop, crop ratio) carry
		// the standard modal close trigger.
		var ownClose = backFirstVisible(
			overlay,
			"[data-slot='modal-close-trigger'], [data-slot='modal-close']",
		);
		if (backClick(ownClose)) return true;
		// The inline rename field closes on Escape in its own input handler.
		var input = backFirstVisible(overlay, backTextInputSelector);
		if (input) {
			backEscape(input);
			return true;
		}
		// Popovers (Export, Aspect) own a dialog/body inside the overlay.
		var dialog = backFirstVisible(
			overlay,
			"[role='dialog'], [data-slot='dialog'], .aspect-ratio-picker__body",
		);
		if (dialog) {
			// Dispatch on a descendant so `.contents`'s `onKeyDownCapture`
			// handler (popover.tsx) and React Aria's wrapper handler fire;
			// Escape on the outer dialog element itself can miss both.
			var escapeTarget = document.activeElement &&
				dialog.contains(document.activeElement) &&
				document.activeElement !== dialog
				? document.activeElement
				: backFirstVisible(dialog, "button, [href], input, select, textarea, [tabindex]:not([tabindex='-1'])") || dialog;
			backEscape(escapeTarget);
			return true;
		}
		// Settings and the library drawer attach `data-cut-overlay` to the
		// backdrop; their close trigger is a sibling, so use the top modal's.
		var modal = backModalTarget(homeVisible);
		if (modal) return backCloseModal(modal);
		backEscape(overlay);
		return true;
	}

	// Resolve the same target for a gesture and a button press. Only commit
	// dispatches clicks/Escape: a cancelled peek must not save, seek or blur.
	function backTarget() {
		// Onboarding is mandatory, but its steps still navigate: the first
		// page swallows Back; later pages step back the same as its Back button.
		var onboarding = backLastVisible("[data-tapswoop-onboarding]");
		if (onboarding) {
			var onboardingBack = backFirstVisible(onboarding, "[data-cut-back]");
			return { node: onboarding, kind: onboardingBack ? "tour" : "blocked",
				dismiss: function () { backClick(onboardingBack); } };
		}

		var accountTrigger = backLastVisible(".cut-account-trigger[aria-expanded='true']");
		if (accountTrigger) return {
			node: accountTrigger.closest(".cut-account-menu").querySelector(".cut-account-card") || accountTrigger,
			dismiss: function () { backClick(accountTrigger); },
		};

		// Dropdowns and listboxes (sort, folder options, language) dismiss
		// before the sheet underneath them.
		var menu = backLastVisible("[role='menu'], [role='listbox']");
		if (menu) {
			var menuFocus = document.activeElement && menu.contains(document.activeElement)
				? document.activeElement
				: menu;
			return { node: menu.closest(".cut-menu-popover") || menu,
				dismiss: function () { if (!backEscape(menuFocus)) backEscape(menu); } };
		}

		// Tier 1.4: an active export is never aborted by a bare Back. With
		// the cancel-confirmation alertdialog open, Back dismisses only
		// that confirmation and the export continues. Without it, Back
		// asks for the confirmation via the export card's Cancel control
		// (which opens it), or — if no such control is mounted — swallows
		// the press. Either way one Back cannot kill an export unconfirmed.
		var exportNode = backLastVisible("[data-export-active='true']");
		if (exportNode) {
			var exportConfirm = backLastVisible("[role='alertdialog']");
			if (exportConfirm) {
				// The confirmation is a stacked modal above the export popover:
				// preview/dismiss its outer backdrop wrapper, and prefer the
				// explicit "Keep exporting" action over a bare Escape.
				var confirmOuter =
					exportConfirm.closest("[data-slot='modal-backdrop'], .modal__backdrop") ||
					exportConfirm.closest("[role='dialog']") || exportConfirm;
				var keepExporting = backFirstVisible(exportConfirm, "[data-cut-close]") ||
					backFirstVisible(confirmOuter, "[data-cut-close]");
				return { node: confirmOuter,
					dismiss: function () {
						if (!backClick(keepExporting)) backCloseModal(exportConfirm);
					} };
			}
			var exportCancel = null;
			try {
				if (exportNode.matches && exportNode.matches("[data-export-cancel]")) {
					exportCancel = exportNode;
				}
			} catch (_) {}
			if (!exportCancel) {
				exportCancel = backFirstVisible(exportNode, "[data-export-cancel]");
			}
			// Blocked for the gesture: no slide-away preview while an export
			// runs. The commit still clicks Cancel, which only opens the
			// confirmation — one Back can never abort an export unconfirmed.
			if (exportCancel) return { node: exportNode, kind: "blocked",
				dismiss: function () { backClick(exportCancel); } };
			return { node: exportNode, kind: "blocked", dismiss: function () {} };
		}

		var home = backLastVisible(".dashboard-surface.cut-dashboard");
		// Do not dismiss the editor through a still-closing page.
		if (document.querySelector(".dashboard-page-overlay[data-exiting], .cut-export-page[data-closing]")) {
			return { kind: "blocked", dismiss: function () {} };
		}
		var overlays = [];
		var candidates = document.querySelectorAll("[data-cut-overlay]");
		for (var index = 0; index < candidates.length; index += 1) {
			var candidate = candidates[index];
			if (!backIsVisible(candidate)) continue;
			if (candidate.closest("[data-tapswoop-onboarding]")) continue;
			// Editor panels behind Home belong to the surface Home replaced.
			if (home && candidate.closest(".cut-editor")) continue;
			overlays.push(candidate);
		}
		var top = overlays[overlays.length - 1];
		if (top) return { node: top, dismiss: function () { backCloseOverlay(top, Boolean(home)); } };

		// Dialogs opened over Home (account settings, feedback, pricing,
		// announcements, version picker) dismiss even without a Cut Room
		// overlay marker; the Home shell itself has no close trigger.
		var modal = backModalTarget(Boolean(home));
		if (modal) return { node: modal.closest(".modal__backdrop, [role='dialog'], [role='alertdialog']") || modal,
			dismiss: function () { backCloseModal(modal); } };

		if (!home) {
			var header = document.querySelector(".editor-header");
			var editorHome = header
				? backFirstVisible(header.querySelector(".editor-header-start") || header, "button")
				: null;
			if (editorHome) return { node: editorHome.closest(".cut-editor"), kind: "home",
				dismiss: function () { backClick(editorHome); } };
		}
		return null;
	}

	var preview = null;
	function mountDestination(kind) {
		window.dispatchEvent(new CustomEvent("tapswoop-back-preview", { detail: kind }));
	}

	function clearPreview(state) {
		if (preview !== state) return;
		preview = null;
		state.animations.forEach(function (animation) { animation.cancel(); });
		state.node.removeAttribute("data-back-source");
		if (state.kind) mountDestination(null);
	}

	function previewProgress(state) {
		var animation = state.animations[0];
		var time = animation && animation.currentTime;
		if (typeof time === "number" && isFinite(time)) {
			return Math.min(1, Math.max(0, time / 1000));
		}
		return state.progress;
	}

	function settlePreview(commit) {
		var state = preview;
		if (state.committing) return;
		state.committing = commit;
		state.settling = true;
		var settleId = (state.settleId = (state.settleId || 0) + 1);
		// A cancel animation can still be moving when the gesture commits, so
		// read the animation's actual position instead of the last drag sample.
		var progress = previewProgress(state);
		state.progress = progress;
		var remaining = commit ? 1 - progress : progress;
		var duration = state.reduce ? 60 : 60 + remaining * 90;
		state.animations.forEach(function (animation) {
			animation.playbackRate = (commit ? 1 : -1) * 1000 * remaining / duration;
			if (remaining) animation.play();
		});
		function finish() {
			if (preview !== state || state.settleId !== settleId) return;
			if (commit) {
				// Never dismiss the next screen if the original target disappeared.
				var current = backTarget();
				if (current && current.node === state.node && current.kind === state.kind) {
					state.node.setAttribute("data-back-committed", "");
					current.dismiss();
					// React Aria may keep an exiting sheet mounted for its usual
					// reverse animation. Keep it hidden instead of replaying it.
					window.setTimeout(function () { state.node.removeAttribute("data-back-committed"); }, 350);
				}
			}
			clearPreview(state);
		}
		if (!remaining) finish();
		// A cancelled/interrupted animation rejects its `finished` promise
		// (AbortError). Settling must still complete — finish() re-checks
		// the live Back target before dismissing and always clears the
		// preview — so a rejection settles exactly like a fulfilment
		// instead of stranding the preview (and eating the Back press).
		else Promise.all(state.animations.map(function (a) { return a.finished; })).then(finish, finish);
	}

	window.__tapswoopBackPreview = {
		start: function (direction) {
			if (preview && preview.committing) return;
			if (preview) clearPreview(preview);
			var target = backTarget();
			if (!target || !target.node || target.kind === "blocked") return;
			var node = target.node;
			var reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
			var state = preview = { node: node, kind: target.kind, progress: 0, animations: [], reduce: reduce };
			var sign = direction === -1 ? -1 : 1;
			function track(element, from, to) {
				if (!element) return;
				var animation = element.animate(Array.isArray(from) ? from : [from, to], { duration: 1000, fill: "both" });
				animation.pause();
				animation.currentTime = 0;
				state.animations.push(animation);
			}
			node.setAttribute("data-back-source", "");
			if (target.kind) {
				mountDestination(target.kind);
				var destination = document.querySelector("[data-back-destination]");
				var source = target.kind === "tour" ? node.querySelector(".cut-onboarding-page:not([inert])") : node;
				if (reduce) {
					track(destination, { opacity: 0 }, { opacity: 1 });
					track(source, { opacity: 1 }, { opacity: 0 });
				} else if (target.kind === "home") {
					// Keep the gesture reversible, even past the visual handoff.
					// Short travel and a quick fade-through avoid dragging an entire
					// translucent video across a second screen of text.
					track(source, [
						{ translate: "0% 0", scale: 1, opacity: 1 },
						{ offset: .48, translate: sign * 4 + "% 0", scale: .95, opacity: 1 },
						{ translate: sign * 8 + "% 0", scale: .90, opacity: 0 },
					]);
					track(destination, [
						{ translate: -sign * 3 + "% 0", opacity: .65 },
						{ translate: "0% 0", opacity: 1 },
					]);
				} else {
					track(destination, { translate: -sign * 9 + "% 0", opacity: .72 }, { translate: "0% 0", opacity: 1 });
					track(source, { translate: "0% 0", scale: 1 }, { translate: sign * 100 + "% 0", scale: .96 });
				}
			} else {
				var panel = node.querySelector(".cut-motion-panel") || node;
				var drawer = panel.classList.contains("cut-drawer-container");
				var vertical = panel.matches(".cut-inline-inspector, .cut-motion-panel") && !drawer;
				var distance = panel.matches(".cut-export-page") ? 24 : 8;
				track(node, { opacity: 1 }, { opacity: 0 });
				if (!reduce) track(panel, { translate: "0 0" }, {
					translate: vertical ? "0 22px" : (drawer ? -28 : sign * distance) + "px 0",
				});
			}
		},
		progress: function (progress) {
			if (!preview || preview.settling) return;
			// Finish the fade-through near mid-swipe. Normalize the animation
			// clock too, so release never waits on frames that are already still.
			var end = preview.kind === "home" && !preview.reduce ? .46 : 1;
			preview.progress = Math.min(1, Math.max(0, progress / end));
			preview.animations.forEach(function (a) { a.currentTime = preview.progress * 1000; });
		},
		cancel: function () {
			if (preview && !preview.settling) settlePreview(false);
		},
	};

	window.__tapswoopDismissCutRoomOverlay = function () {
		// A commit during a cancel animation reverses from wherever that
		// animation currently is; an already-committing preview stays put.
		if (preview) {
			if (!preview.committing) settlePreview(true);
			return true;
		}
		var target = backTarget();
		if (!target) return false;
		target.dismiss();
		return true;
	};

	// Android can only show the launcher during a swipe if our callback is
	// already disabled at gesture start. Watch navigation changes, not video
	// frames, slider styles or the editor playhead.
	if (typeof host.setHomeAtRoot === "function") {
		var lastRoot = false;
		var rootCheckPending = false;
		var navigationNodes = ".cut-dashboard, [data-cut-overlay], [role='dialog'], [role='alertdialog'], [role='menu'], [role='listbox']";
		function checkRoot() {
			rootCheckPending = false;
			if (!lastRoot && document.querySelector("[data-tapswoop-onboarding]")) return;
			var root = Boolean(backLastVisible(".cut-dashboard") && !backTarget());
			if (root === lastRoot) return;
			lastRoot = root;
			host.setHomeAtRoot(root);
		}
		function navigationChange(node) {
			return node.nodeType === 1 && (node.matches(navigationNodes) || node.querySelector(navigationNodes));
		}
		function watchNavigation() {
			new MutationObserver(function (records) {
				if (rootCheckPending) return;
				for (var record of records) {
					if (record.type !== "attributes" &&
						!Array.prototype.some.call(record.addedNodes, navigationChange) &&
						!Array.prototype.some.call(record.removedNodes, navigationChange)) continue;
					rootCheckPending = true;
					requestAnimationFrame(checkRoot);
					break;
				}
			}).observe(document.body, { childList: true, subtree: true,
				attributeFilter: ["data-cut-overlay", "aria-expanded", "data-exiting"] });
			checkRoot();
		}
		if (document.body) watchNavigation();
		else document.addEventListener("DOMContentLoaded", watchNavigation, { once: true });
	}

	// The recorder uses Android's default microphone through AudioRecord.
	// WebView device labels otherwise trigger a getUserMedia request, whose
	// denial leaves the upstream microphone picker empty. Preserve browser
	// cameras while presenting the input that the native recorder actually uses.
	var mediaDevices = window.navigator && window.navigator.mediaDevices;
	if (mediaDevices && typeof mediaDevices.enumerateDevices === "function") {
		try {
			var inputs = JSON.parse(host.getSync("getAndroidMediaDevices", "[]"));
			if (Array.isArray(inputs) && inputs.length > 0) {
				var enumerate = mediaDevices.enumerateDevices.bind(mediaDevices);
				mediaDevices.enumerateDevices = async function () {
					var browserDevices = await enumerate().catch(function () { return []; });
					return browserDevices.filter(function (device) { return device.kind !== "audioinput"; })
						.concat(inputs.map(function (input) {
							return Object.assign({}, input, { toJSON: function () { return Object.assign({}, input); } });
						}));
				};
			}
		} catch (_) {
			// Older hosts keep the browser's device enumeration.
		}
	}

	// The HUD bar is a desktop row: a 120px source selector plus record, mic,
	// countdown, home and hide controls. At phone widths it is wider than the
	// viewport and is right-aligned, so the record button starts off-screen
	// (measured: 449px bar at x=-38 on a 411px viewport). Android records the
	// display and exposes one synthetic source, so the selector is not a choice
	// here. Cap the bar and let it scroll horizontally; the record control is
	// first, so it stays on screen. Injected from the host adapter to keep
	// upstream `src/` untouched. Scope to the HUD document so this wins over
	// the desktop CSS module even when that stylesheet is inserted later.
	var HUD_STYLE_ID = "tapswoop-android-hud";
	if (typeof document !== "undefined" && !document.getElementById(HUD_STYLE_ID)) {
		var hudStyle = document.createElement("style");
		hudStyle.id = HUD_STYLE_ID;
		hudStyle.textContent = [
			"@media (max-width: 520px) {",
			"  html.hud-overlay-window [data-hud-surface] {",
			"    max-width: calc(100vw - 16px);",
			"    gap: 6px;",
			"    padding: 6px 8px;",
			"    overflow-x: auto;",
			"    overflow-y: hidden;",
			"    scrollbar-width: none;",
			"    touch-action: pan-x;",
			"  }",
			"  html.hud-overlay-window [data-hud-surface]::-webkit-scrollbar { display: none; }",
			"}",
		].join("\n");
		(document.head || document.documentElement).appendChild(hudStyle);
	}

	window.__tapswoopNative = {
		invoke: function (id, method, argsJson) {
			// Serialize the session's lifecycle transitions on the JS bridge thread.
			// The general worker pool can finish a quick stop before its start.
			if (method === "setExportInProgress" && typeof host.setExportActive === "function") {
				// A native failure here must reach the caller as a failure:
				// bridge.js turns the reject into `{success:false}` for this
				// mutating method. Reporting success would leave the export
				// session believing foreground protection is on when the
				// service was never started (or never stopped).
				function rejectExportActive(error) {
					var message = error && error.message ? String(error.message) : String(error || "setExportActive failed");
					try {
						if (typeof console !== "undefined" && console && console.warn) {
							console.warn("[bridge] setExportActive failed:", message);
						}
					} catch (_) {}
					if (typeof window.__tapswoopNativeReject === "function") {
						window.__tapswoopNativeReject(String(id), message);
					} else if (typeof window.__tapswoopNativeResolve === "function") {
						window.__tapswoopNativeResolve(
							String(id),
							JSON.stringify({ __error: message }),
						);
					}
				}
				var active = false;
				try {
					var parsed = JSON.parse(argsJson);
					active = Array.isArray(parsed) && parsed[0] === true;
				} catch (error) {
					rejectExportActive(error);
					return;
				}
				try {
					host.setExportActive(active);
				} catch (error) {
					rejectExportActive(error);
					return;
				}
				if (typeof window.__tapswoopNativeResolve === "function") {
					window.__tapswoopNativeResolve(String(id), '{"success":true}');
				}
				return;
			}
			host.invoke(String(id), String(method), String(argsJson));
		},
		getSync: function (method, argsJson) {
			var raw = host.getSync(String(method), String(argsJson));
			return raw === undefined || raw === null ? null : String(raw);
		},
		subscribe: function (channel) {
			host.subscribe(String(channel));
		},
	};

	// ------------------------------------------------------------------ //
	// OEM recording-reliability guidance (host-adapter DOM, Cut Room theme)
	//
	// Aggressive OEM battery managers suspend TapSwoop's recording service,
	// Tap focus connection and floating recorder while the user records other
	// apps. Settings -> Recording carries the primary "Keep recording reliable"
	// card; Home's Tap-focus alert (or active line) links to the same sheet,
	// which lists brand-specific steps and opens Play-safe system screens via
	// electronAPI.openReliabilitySettings. The UI is injected here so the
	// packaged Cut Room React bundle stays untouched.
	// ------------------------------------------------------------------ //
	var reliabilityGuide = (function () {
		if (typeof document === "undefined" || typeof location === "undefined") return null;
		if (String(location.search || "").indexOf("windowType=hud-overlay") !== -1) return null;

		var STYLE_ID = "tapswoop-reliability-style";
		var SVG_CLOSE = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18"/></svg>';

		function step(text) { return text; }
		var XIAOMI_STEPS = [
			step("Turn on <strong>Background autostart</strong> for TapSwoop: Settings &rarr; Apps &rarr; Permissions &rarr; Background autostart. (MIUI 14: Settings &rarr; Apps &rarr; TapSwoop &rarr; App permissions &rarr; Background autostart.)"),
			step("Set TapSwoop's <strong>Battery saver</strong> to <strong>No restrictions</strong>: Settings &rarr; Apps &rarr; TapSwoop &rarr; Battery saver."),
			step("Turn <strong>off</strong> \"Pause app activity if unused\" on TapSwoop's app page."),
			step("Under <strong>Other permissions</strong>, allow <strong>Display pop-up windows while running in the background</strong> (and \"Show on Lock screen\" if shown)."),
			step("Lock TapSwoop in Recents: pull its card down and tap the padlock."),
			step("If a name differs, search Settings for \"autostart\"."),
		];
		var OPPO_STEPS = [
			step("Open Settings &rarr; Apps &rarr; App management &rarr; TapSwoop &rarr; <strong>Battery usage</strong>."),
			step("Turn on <strong>Allow background activity</strong> and <strong>Allow auto launch</strong>. Leave <strong>Allow foreground activity</strong> on if shown."),
			step("Set battery optimization to <strong>Don't optimize</strong>, and turn <strong>off</strong> \"Pause app activity if unused\" on the app page."),
			step("Turn off <strong>Sleep standby optimization</strong> (Settings &rarr; Battery &rarr; More settings)."),
			step("Under Settings &rarr; Apps &rarr; Special app access, allow <strong>Display over other apps</strong> / <strong>Background pop-ups</strong> for TapSwoop."),
			step("Lock TapSwoop in Recents."),
		];
		var REALME_STEPS = [
			step("Open Settings &rarr; Battery &rarr; <strong>App battery management</strong> (on some versions: Power saving settings &rarr; App battery management) &rarr; TapSwoop."),
			step("Turn on <strong>Allow auto-launch</strong>, <strong>Allow foreground activity</strong>, and <strong>Allow background activity</strong>. Turn <strong>off</strong> Optimize battery use."),
			step("Make sure TapSwoop is not in <strong>App quick freeze</strong>, and turn off <strong>Sleep standby optimization</strong>."),
			step("Turn <strong>off</strong> \"Pause app activity if unused\" on the app page."),
			step("Lock TapSwoop in Recents (tap the lock on its card)."),
			step("If you don't see auto-launch, search Settings for \"auto launch\"."),
		];
		var ONEPLUS_STEPS = [
			step("Open Settings &rarr; Apps &rarr; TapSwoop &rarr; <strong>Battery usage</strong> and turn on <strong>Allow background activity</strong>."),
			step("Search Settings for \"auto launch\" and turn it on for TapSwoop if your version shows it. (Newer OxygenOS versions only show the background-activity switch above — that's expected.)"),
			step("Turn <strong>off</strong> \"Pause app activity if unused\" on the app page, if shown."),
			step("Lock TapSwoop in Recents — don't swipe it away while recording is set up."),
		];
		var SAMSUNG_STEPS = [
			step("Open Settings &rarr; Apps &rarr; TapSwoop &rarr; <strong>Battery</strong> and select <strong>Unrestricted</strong> (if offered)."),
			step("Open Settings &rarr; Battery (newer: Battery and device care) &rarr; <strong>Background usage limits</strong>."),
			step("Add TapSwoop to <strong>Never sleeping apps</strong> (labelled <strong>Never auto sleeping apps</strong> on some versions). Remove it from Sleeping apps / Deep sleeping apps if it's listed there."),
			step("Turn <strong>off</strong> \"Remove permissions if app is unused\" on TapSwoop's app page, if shown."),
			step("For the floating recorder: Settings &rarr; Apps &rarr; Special access &rarr; <strong>Appear on top</strong> &rarr; TapSwoop."),
		];
		var VIVO_STEPS = [
			step("Open Settings &rarr; Battery &rarr; <strong>Background power consumption management</strong> (also called <strong>High background power consumption</strong>) and allow TapSwoop."),
			step("Turn on <strong>Autostart</strong> for TapSwoop: search Settings for \"Autostart\" (usually under Apps / Apps &amp; permissions; older phones: i Manager &rarr; App manager &rarr; Autostart manager)."),
			step("On TapSwoop's app page, set Battery to <strong>Unrestricted</strong> / Not optimised if shown, and turn <strong>off</strong> \"Pause app activity if unused\"."),
			step("Lock TapSwoop in Recents (swipe its card down)."),
		];
		var HUAWEI_STEPS = [
			step("Search Settings for <strong>\"App launch\"</strong> (EMUI: Settings &rarr; Battery &rarr; App launch; MagicOS: Settings &rarr; Apps &rarr; App launch, or Optimizer &rarr; App launch)."),
			step("Find TapSwoop, turn <strong>off</strong> \"Manage automatically\", and in the dialog turn on <strong>Auto-launch</strong>, <strong>Secondary launch</strong>, and <strong>Run in background</strong>."),
			step("Set TapSwoop's battery optimization to <strong>Don't allow</strong> / Unrestricted if shown."),
			step("Lock TapSwoop in Recents (swipe its card down)."),
		];
		var TRANSSION_STEPS = [
			step("Open the <strong>Phone Master</strong> app &rarr; <strong>Auto-start management</strong> (older HiOS/XOS: Toolbox &rarr; Auto-start management; some builds: Permission manager &rarr; Auto-start)."),
			step("Find TapSwoop and turn on <strong>Auto-launch</strong> / <strong>Allow auto-start</strong>."),
			step("On TapSwoop's app page (Settings &rarr; Apps &rarr; TapSwoop), allow <strong>Background activity</strong> and turn <strong>off</strong> \"Pause app activity if unused\" / \"Remove permissions if app is unused\"."),
			step("Turn <strong>off</strong> Power Marathon / Power saving while recording, and disable any \"stop apps when locked\" option if shown."),
			step("Lock TapSwoop in Recents (pull its card down)."),
		];
		var OTHER_STEPS = [
			step("Open Settings &rarr; Apps &rarr; TapSwoop &rarr; <strong>Battery usage</strong> and select <strong>Unrestricted</strong> (wording varies: Allow background activity)."),
			step("Search Settings for \"autostart\", \"background\", or \"sleeping apps\" and allow TapSwoop there if your phone shows such a list."),
			step("Turn <strong>off</strong> \"Pause app activity if unused\" / \"Remove permissions if app is unused\" on the app page, if shown."),
			step("Allow <strong>Display over other apps</strong> for the floating recorder (Settings &rarr; Apps &rarr; Special app access)."),
			step("Lock TapSwoop in Recents."),
		];

		var PROFILES = {
			xiaomi: {
				heading: "Steps for Xiaomi / Redmi / POCO",
				steps: XIAOMI_STEPS,
				actions: [{ target: "autostart", label: "Open autostart settings" }, { target: "app", label: "Open app settings" }],
				term: "autostart",
			},
			oppo: {
				heading: "Steps for OPPO (ColorOS)",
				steps: OPPO_STEPS,
				actions: [{ target: "app", label: "Open app settings" }, { target: "autostart", label: "Open autostart settings" }],
				term: "auto launch",
			},
			realme: {
				heading: "Steps for realme (realme UI)",
				steps: REALME_STEPS,
				actions: [{ target: "app", label: "Open app settings" }, { target: "autostart", label: "Open autostart settings" }],
				term: "auto launch",
			},
			oneplus: {
				heading: "Steps for OnePlus (OxygenOS)",
				steps: ONEPLUS_STEPS,
				actions: [{ target: "app", label: "Open app settings" }, { target: "autostart", label: "Open autostart settings" }],
				term: "auto launch",
			},
			samsung: {
				heading: "Steps for Samsung (One UI)",
				steps: SAMSUNG_STEPS,
				actions: [{ target: "sleeping", label: "Open never-sleeping apps" }, { target: "app", label: "Open app settings" }],
				term: "never sleeping apps",
			},
			vivo: {
				heading: "Steps for vivo / iQOO",
				steps: VIVO_STEPS,
				actions: [{ target: "autostart", label: "Open autostart settings" }, { target: "app", label: "Open app settings" }, { target: "battery", label: "Open battery settings" }],
				term: "autostart",
			},
			huawei: {
				heading: "Steps for Huawei (EMUI)",
				steps: HUAWEI_STEPS,
				actions: [{ target: "autostart", label: "Open app launch settings" }, { target: "app", label: "Open app settings" }],
				term: "app launch",
			},
			honor: {
				heading: "Steps for Honor (MagicOS)",
				steps: HUAWEI_STEPS,
				actions: [{ target: "autostart", label: "Open app launch settings" }, { target: "app", label: "Open app settings" }],
				term: "app launch",
			},
			transsion: {
				heading: "Steps for TECNO / Infinix / itel (HiOS / XOS)",
				steps: TRANSSION_STEPS,
				actions: [{ target: "autostart", label: "Open auto-start settings" }, { target: "app", label: "Open app settings" }, { target: "battery", label: "Open battery settings" }],
				term: "auto-start",
			},
			other: {
				heading: "Steps for your phone",
				steps: OTHER_STEPS,
				actions: [{ target: "app", label: "Open app settings" }, { target: "battery", label: "Open battery settings" }],
				term: "battery",
			},
		};

		var CSS = [
			".ts-rel-card{margin-top:4px;padding:14px;border:1px solid var(--cut-rule,#d6d6d6);border-radius:16px;background:var(--cut-sheet,#fff);color:var(--cut-ink,#141414)}",
			".ts-rel-card-title{margin:0;font-size:14px;font-weight:650;line-height:1.3;letter-spacing:-.01em;color:var(--cut-ink,#141414)}",
			".ts-rel-card-copy{margin:6px 0 0;font-size:12px;line-height:1.5;color:var(--cut-muted,#5a5a5a)}",
			".ts-rel-actions{display:flex;flex-wrap:wrap;gap:8px;margin-top:12px}",
			".ts-rel-btn{display:inline-flex;align-items:center;justify-content:center;min-height:44px;padding:0 16px;border-radius:999px;border:1px solid transparent;font:inherit;font-size:13px;font-weight:600;line-height:1.2;cursor:pointer;text-align:center;transition:transform .12s ease,opacity .12s ease; -webkit-tap-highlight-color:transparent}",
			".ts-rel-btn:active{transform:scale(.97)}",
			".ts-rel-btn:disabled{opacity:.55;cursor:default}",
			".ts-rel-btn-primary{background:var(--cut-primary,#163940);color:var(--cut-primary-ink,#f2fbfa)}",
			".ts-rel-btn-secondary{background:var(--cut-inset,#eaeaea);color:var(--cut-ink,#141414);border-color:var(--cut-rule,#d6d6d6)}",
			".ts-rel-btn:focus-visible,.ts-rel-close:focus-visible,.ts-rel-home-link:focus-visible,.ts-rel-inline-link:focus-visible{outline:2px solid var(--cut-accent,#165d6b);outline-offset:2px}",
			".ts-rel-statusbar{display:flex;flex-direction:column;gap:4px;margin-top:10px;padding:10px 12px;border:1px solid var(--cut-rule,#d6d6d6);border-radius:12px;background:var(--cut-inset,#eaeaea);font-size:12px;line-height:1.5;color:var(--cut-ink,#141414)}",
			".ts-rel-statusbar strong{font-weight:650}",
			".ts-rel-inline-link{align-self:flex-start;padding:10px 0 2px;border:0;background:none;color:var(--cut-accent,#165d6b);font:inherit;font-size:12px;font-weight:650;text-decoration:underline;text-underline-offset:3px;cursor:pointer}",
			".ts-rel-note{margin:8px 0 0;font-size:12px;line-height:1.5;color:var(--cut-muted,#5a5a5a)}",
			".ts-rel-note.is-warn{color:var(--cut-danger,#b42318)}",
			".ts-rel-error{margin:8px 0 0;padding:10px 12px;border-radius:12px;background:var(--cut-danger-bg,#fee4e2);color:var(--cut-danger,#b42318);font-size:12px;line-height:1.45}",
			".ts-rel-error[hidden]{display:none}",
			".ts-rel-overlay{position:fixed;inset:0;z-index:100050;display:flex;align-items:flex-end;justify-content:center;background:rgba(10,21,25,.52);padding:0;font-family:inherit;color:var(--cut-ink,#141414);-webkit-tap-highlight-color:transparent}",
			".ts-rel-overlay[hidden]{display:none}",
			".ts-rel-sheet{display:flex;flex-direction:column;width:100%;max-width:560px;max-height:min(90dvh,780px);background:var(--cut-sheet,#fff);border:1px solid var(--cut-rule,#d6d6d6);border-bottom:0;border-radius:22px 22px 0 0;box-shadow:0 -18px 48px rgba(0,0,0,.28);overflow:hidden;animation:ts-rel-sheet-in .24s cubic-bezier(.2,0,0,1)}",
			"@keyframes ts-rel-sheet-in{from{transform:translateY(24px);opacity:0}to{transform:none;opacity:1}}",
			"@media (min-width:640px){.ts-rel-overlay{align-items:center;padding:24px}.ts-rel-sheet{border-bottom:1px solid var(--cut-rule,#d6d6d6);border-radius:22px;box-shadow:0 24px 64px rgba(0,0,0,.35);animation-name:ts-rel-dialog-in}}",
			"@keyframes ts-rel-dialog-in{from{transform:translateY(10px) scale(.985);opacity:0}to{transform:none;opacity:1}}",
			"@media (prefers-reduced-motion:reduce){.ts-rel-sheet{animation:none}.ts-rel-btn{transition:none}}",
			".ts-rel-sheet-head{display:flex;align-items:flex-start;justify-content:space-between;gap:12px;padding:18px 16px 8px 20px;flex-shrink:0}",
			".ts-rel-title{margin:0;font-size:19px;font-weight:700;line-height:1.25;letter-spacing:-.015em;color:var(--cut-ink,#141414)}",
			".ts-rel-sub{margin:2px 0 0;font-size:12px;line-height:1.4;color:var(--cut-muted,#5a5a5a)}",
			".ts-rel-close{display:inline-flex;align-items:center;justify-content:center;flex:0 0 auto;width:44px;height:44px;margin:-6px -6px 0 0;padding:0;border:0;border-radius:999px;background:transparent;color:var(--cut-muted,#5a5a5a);cursor:pointer}",
			".ts-rel-close svg{display:block;width:20px;height:20px}",
			".ts-rel-sheet-body{display:flex;flex-direction:column;gap:12px;overflow-y:auto;overscroll-behavior:contain;-webkit-overflow-scrolling:touch;padding:0 20px calc(20px + max(8px, env(safe-area-inset-bottom, 0px)));font-size:13px;line-height:1.5;color:var(--cut-ink,#141414)}",
			".ts-rel-intro{margin:0;color:var(--cut-ink,#141414)}",
			".ts-rel-section-title{margin:2px 0 0;font-size:14px;font-weight:650;line-height:1.35;color:var(--cut-ink,#141414)}",
			".ts-rel-steps{margin:0;padding-left:22px;display:flex;flex-direction:column;gap:8px;list-style:decimal outside;font-size:13px;line-height:1.5}",
			".ts-rel-steps li{padding-left:2px}",
			".ts-rel-steps li::marker{color:var(--cut-accent,#165d6b);font-weight:700}",
			".ts-rel-steps strong{font-weight:650}",
			".ts-rel-callout{margin:0;padding:10px 12px;border:1px solid var(--cut-rule,#d6d6d6);border-radius:12px;background:var(--cut-inset,#eaeaea);font-size:12.5px;line-height:1.5}",
			".ts-rel-callout.is-warn{border-color:#e1c28a;background:#fff5e2;color:#5a3c0d}",
			".dark .ts-rel-callout.is-warn{border-color:#6d5527;background:#332a17;color:#f3d9a4}",
			".ts-rel-statusbar-section{display:flex;flex-direction:column;gap:8px;padding-top:12px;border-top:1px solid var(--cut-rule,#d6d6d6)}",
			".ts-rel-statusbar-section p{margin:0}",
			".ts-rel-footer{display:flex;flex-direction:column;gap:6px;padding-top:12px;border-top:1px solid var(--cut-rule,#d6d6d6);font-size:12px;line-height:1.5;color:var(--cut-muted,#5a5a5a)}",
			".ts-rel-footer a{color:var(--cut-accent,#165d6b);text-decoration:underline;text-underline-offset:3px}",
			".ts-rel-card .ts-rel-error{margin-top:10px}",
			".ts-rel-home-link{font:inherit;cursor:pointer;-webkit-tap-highlight-color:transparent}",
			".ts-rel-alert-link{flex:1 1 100%;min-height:40px;margin-top:2px;padding:8px 12px;border:1px solid #d8b46c;border-radius:10px;background:rgba(255,255,255,.55);color:#5a3c0d;font-size:12px;font-weight:650;line-height:1.3;text-align:center}",
			".dark .ts-rel-alert-link{border-color:#6d5527;background:rgba(255,255,255,.06);color:#f3d9a4}",
			".ts-rel-active-link{margin-left:auto;padding:4px 2px;border:0;background:none;color:var(--cut-accent,#165d6b);font-size:12px;font-weight:650;line-height:1.3;text-decoration:underline;text-underline-offset:3px}",
		].join("\n");

		var state = { status: null, loaded: false };
		var sheet = null;
		var openerFocus = null;
		var statusRequest = 0;
		var syncScheduled = false;
		var started = false;

		function api() {
			return window.electronAPI && typeof window.electronAPI.getAccessibilityPermissionStatus === "function"
				? window.electronAPI
				: null;
		}

		function normalizeStatus(raw) {
			if (!raw || typeof raw !== "object" || raw.success === false) return null;
			var profile = typeof raw.guidanceProfile === "string" && PROFILES[raw.guidanceProfile]
				? raw.guidanceProfile
				: "other";
			return {
				profile: profile,
				family: typeof raw.reliabilityFamily === "string" ? raw.reliabilityFamily : "other",
				brand: typeof raw.brand === "string" ? raw.brand : "",
				batteryIgnored: typeof raw.batteryIgnored === "boolean" ? raw.batteryIgnored : null,
				overlayAllowed: typeof raw.overlayAllowed === "boolean" ? raw.overlayAllowed : null,
				powerSaverOn: typeof raw.powerSaverOn === "boolean" ? raw.powerSaverOn : null,
				screenSharingProtected:
					typeof raw.screenSharingProtected === "boolean" ? raw.screenSharingProtected : null,
			};
		}

		function statusSignature() {
			return state.status ? JSON.stringify(state.status) : "none";
		}

		function refreshStatus() {
			var bridge = api();
			if (!bridge) return Promise.resolve(null);
			var request = ++statusRequest;
			return bridge.getAccessibilityPermissionStatus().then(function (raw) {
				if (request !== statusRequest) return state.status;
				var next = normalizeStatus(raw);
				if (next) {
					state.status = next;
					state.loaded = true;
				}
				updateUi();
				return state.status;
			}).catch(function () {
				if (request === statusRequest && !state.loaded) {
					state.loaded = true;
					updateUi();
				}
				return state.status;
			});
		}

		function injectStyles() {
			if (document.getElementById(STYLE_ID)) return;
			var style = document.createElement("style");
			style.id = STYLE_ID;
			style.textContent = CSS;
			(document.head || document.documentElement).appendChild(style);
		}

		function profileFor() {
			var status = state.status;
			return status && PROFILES[status.profile] ? PROFILES[status.profile] : PROFILES.other;
		}

		function errorMessageFor(target) {
			var term = target === "overlay" ? "display over other apps" : profileFor().term;
			return "Couldn't open that screen directly. Open Settings \u2192 Apps \u2192 TapSwoop and search for \"" + term + "\".";
		}

		function showError(element, target) {
			if (!element) return;
			element.textContent = errorMessageFor(target);
			element.hidden = false;
		}

		function hideError(element) {
			if (element) element.hidden = true;
		}

		function openTarget(button, errorElement) {
			var bridge = api();
			var target = button.getAttribute("data-ts-rel-target") || "app";
			if (!bridge || typeof bridge.openReliabilitySettings !== "function") {
				showError(errorElement, target);
				return;
			}
			if (button.getAttribute("data-ts-busy") === "true") return;
			button.setAttribute("data-ts-busy", "true");
			button.disabled = true;
			var label = button.textContent;
			button.textContent = "Opening\u2026";
			hideError(errorElement);
			Promise.resolve(bridge.openReliabilitySettings(target)).then(function (result) {
				if (!result || result.success === false || result.opened === "failed") {
					showError(errorElement, target);
				} else {
					// Refreshing on focus also runs when the user returns; the delay
					// covers hosts that do not deliver a focus event on resume.
					window.setTimeout(function () { refreshStatus(); }, 1200);
				}
			}).catch(function () {
				showError(errorElement, target);
			}).then(function () {
				button.disabled = false;
				button.setAttribute("data-ts-busy", "false");
				button.textContent = label;
			});
		}

		function renderCard(card) {
			var status = state.status;
			var profile = status && PROFILES[status.profile] ? status.profile : "other";
			var def = PROFILES[profile];
			var html = "";
			html += '<h3 class="ts-rel-card-title">Keep recording reliable</h3>';
			html += '<p class="ts-rel-card-copy">Some phones close background apps to save battery. Allow TapSwoop to keep running so recordings, Tap focus and the floating recorder keep working.</p>';
			if (status && status.powerSaverOn === true) {
				html += '<p class="ts-rel-note is-warn" role="status">Power saving is on right now \u2014 turn it off while recording, it can stop background apps.</p>';
			}
			if (profile === "other" && status && status.batteryIgnored === false) {
				html += '<p class="ts-rel-note">Battery optimization: On \u2014 set TapSwoop to Unrestricted in app settings.</p>';
			}
			html += '<div class="ts-rel-actions">';
			html += '<button type="button" class="ts-rel-btn ts-rel-btn-primary" data-ts-rel-open="steps">View steps</button>';
			html += '<button type="button" class="ts-rel-btn ts-rel-btn-secondary" data-ts-rel-target="app">Open app settings</button>';
			var batteryTarget = profile === "samsung" ? "sleeping" : "battery";
			var batteryLabel = profile === "samsung" ? "Never-sleeping apps" : "Battery settings";
			html += '<button type="button" class="ts-rel-btn ts-rel-btn-secondary" data-ts-rel-target="' + batteryTarget + '">' + batteryLabel + '</button>';
			if (status && status.overlayAllowed === false) {
				html += '<button type="button" class="ts-rel-btn ts-rel-btn-secondary" data-ts-rel-target="overlay">Allow display over other apps</button>';
			}
			html += '</div>';
			html += '<p class="ts-rel-error" role="alert" data-ts-rel-error hidden></p>';
			if (status && status.family === "oplus") {
				if (status.screenSharingProtected === false) {
					html += '<p class="ts-rel-note">Screen sharing protection is off \u2014 the status bar and notifications can appear in recordings.</p>';
				} else {
					html += '<div class="ts-rel-statusbar"><strong>Status bar or notifications missing from recordings?</strong><span>OnePlus, OPPO and realme hide the status bar and notification panel from third-party recorders while Screen sharing protection is on. TapSwoop can\'t bypass it.</span><button type="button" class="ts-rel-inline-link" data-ts-rel-open="statusbar">How to show them</button></div>';
				}
			}
			card.innerHTML = html;
			card.setAttribute("data-ts-rel-signature", statusSignature());
		}

		function onCardClick(event) {
			var card = event.currentTarget;
			var target = event.target && event.target.closest ? event.target : null;
			if (!target) return;
			var openButton = target.closest("[data-ts-rel-open]");
			if (openButton) {
				openSheet(openButton.getAttribute("data-ts-rel-open"));
				return;
			}
			var targetButton = target.closest("[data-ts-rel-target]");
			if (targetButton) openTarget(targetButton, card.querySelector("[data-ts-rel-error]"));
		}

		function syncSettings() {
			var stack = document.querySelector(".cut-settings-sheet .app-settings-stack");
			if (!stack) return;
			var card = stack.querySelector("[data-ts-rel-card]");
			var note = null;
			for (var i = 0; i < stack.children.length; i += 1) {
				if (stack.children[i].tagName === "P") { note = stack.children[i]; break; }
			}
			if (!card) {
				card = document.createElement("section");
				card.className = "ts-rel-card";
				card.setAttribute("data-ts-rel-card", "");
				card.setAttribute("aria-label", "Keep recording reliable");
				card.addEventListener("click", onCardClick);
				renderCard(card);
			} else if (card.getAttribute("data-ts-rel-signature") !== statusSignature()) {
				renderCard(card);
			}
			// Keep the card immediately after the Tap-focus note even when
			// React inserts siblings around our host-managed node.
			var anchor = note || stack.querySelector(":scope > header");
			if (anchor) {
				if (card.previousElementSibling !== anchor) anchor.insertAdjacentElement("afterend", card);
			} else if (!card.isConnected) {
				var group = stack.querySelector(":scope > .settings-group");
				if (group) group.parentNode.insertBefore(card, group);
				else stack.appendChild(card);
			}
		}

		function syncHome() {
			var intro = document.querySelector(".cut-library-intro");
			if (!intro) return;
			var alertBox = intro.querySelector(".cut-tap-focus-alert");
			if (alertBox) {
				alertBox.style.flexWrap = "wrap";
				if (!alertBox.querySelector("[data-ts-rel-home]")) {
					var alertButton = document.createElement("button");
					alertButton.type = "button";
					alertButton.className = "ts-rel-home-link ts-rel-alert-link";
					alertButton.setAttribute("data-ts-rel-home", "");
					alertButton.textContent = "Keep recording reliable";
					alertButton.addEventListener("click", function () { openSheet(""); });
					alertBox.appendChild(alertButton);
				}
				return;
			}
			var active = intro.querySelector(".cut-tap-focus.is-active");
			if (active && !active.querySelector("[data-ts-rel-home]")) {
				var link = document.createElement("button");
				link.type = "button";
				link.className = "ts-rel-home-link ts-rel-active-link";
				link.setAttribute("data-ts-rel-home", "");
				link.textContent = "Reliability";
				link.setAttribute("aria-label", "Keep recording reliable");
				link.addEventListener("click", function () { openSheet(""); });
				active.appendChild(link);
			}
		}

		function buildSheet() {
			var root = document.createElement("div");
			root.className = "ts-rel-root cut-room cut-dashboard ts-rel-overlay";
			root.setAttribute("data-cut-overlay", "");
			root.setAttribute("data-ts-reliability-sheet", "");
			// React Aria's ariaHideOutside keeps top-layer nodes interactive;
			// without this the open Settings/Home modal marks our body child inert.
			root.setAttribute("data-react-aria-top-layer", "");
			root.hidden = true;
			root.innerHTML = '<div class="ts-rel-sheet" role="dialog" aria-modal="true" aria-labelledby="ts-rel-title">'
				+ '<div class="ts-rel-sheet-head"><div><h2 id="ts-rel-title" class="ts-rel-title">Keep recording reliable</h2>'
				+ '<p class="ts-rel-sub">Battery, autostart and status bar settings</p></div>'
				+ '<button type="button" class="ts-rel-close" data-cut-close aria-label="Close">' + SVG_CLOSE + '</button></div>'
				+ '<div class="ts-rel-sheet-body" data-ts-sheet-body></div></div>';
			var body = root.querySelector("[data-ts-sheet-body]");
			var instance = { root: root, body: body, error: null, signature: "" };
			root.addEventListener("click", function (event) {
				var target = event.target && event.target.closest ? event.target : null;
				if (event.target === root || (target && target.closest("[data-cut-close]"))) {
					closeSheet();
					return;
				}
				var button = target && target.closest("[data-ts-rel-target]");
				if (button) openTarget(button, instance.error);
			});
			return instance;
		}

		function renderSheet() {
			if (!sheet) return;
			var status = state.status;
			var def = profileFor();
			var html = "";
			html += '<p class="ts-rel-intro">Some phones close background apps to save battery. If recordings stop, Tap focus disconnects, or the floating recorder disappears while you\'re in other apps, allow TapSwoop to keep running. You only need to do this once.</p>';
			if (status && status.powerSaverOn === true) {
				html += '<p class="ts-rel-callout is-warn" role="status"><strong>Power saving is on right now</strong> \u2014 turn it off while recording, it can stop background apps.</p>';
			}
			html += '<h3 class="ts-rel-section-title">' + def.heading + '</h3>';
			html += '<ol class="ts-rel-steps">' + def.steps.map(function (item) { return '<li>' + item + '</li>'; }).join("") + '</ol>';
			if (status && status.overlayAllowed === false) {
				html += '<p class="ts-rel-callout">The floating recorder needs <strong>Display over other apps</strong>.</p>';
			}
			html += '<div class="ts-rel-actions">';
			for (var i = 0; i < def.actions.length; i += 1) {
				var action = def.actions[i];
				html += '<button type="button" class="ts-rel-btn ' + (i === 0 ? "ts-rel-btn-primary" : "ts-rel-btn-secondary")
					+ '" data-ts-rel-target="' + action.target + '">' + action.label + '</button>';
			}
			if (status && status.overlayAllowed === false) {
				html += '<button type="button" class="ts-rel-btn ts-rel-btn-secondary" data-ts-rel-target="overlay">Allow display over other apps</button>';
			}
			html += '</div>';
			if (status && status.family === "oplus") {
				var protectionNote = "";
				if (status.screenSharingProtected === false) {
					protectionNote = '<p class="ts-rel-callout">Screen sharing protection is <strong>off</strong> \u2014 the status bar and notifications can appear in recordings.</p>';
				} else if (status.screenSharingProtected === true) {
					protectionNote = '<p class="ts-rel-callout">Screen sharing protection is <strong>on</strong> \u2014 the status bar won\'t appear in recordings.</p>';
				}
				html += '<section class="ts-rel-statusbar-section" data-ts-section="statusbar">'
					+ '<h3 class="ts-rel-section-title">Status bar and notification panel may be hidden on OnePlus/OPPO/realme</h3>'
					+ '<p>OxygenOS, ColorOS and realme UI have a <strong>Screen sharing protection</strong> setting that hides the status bar, notification panel and some apps from third-party screen recorders. TapSwoop cannot bypass it. To include them, turn off <strong>Settings \u2192 Security &amp; privacy \u2192 Screen sharing protection</strong> (some ColorOS builds: <strong>Settings \u2192 Privacy \u2192 Screen sharing protection</strong>), then start a new recording.</p>'
					+ protectionNote
					+ '<p class="ts-rel-callout">Turning it off also lets other screen-sharing and recording apps capture notifications and the apps you marked as sensitive, so you may want to turn it back on afterwards. Alternatively, record with the phone\'s built-in Screen recorder and import the clip here \u2014 automatic tap zooms are not available for imported clips.</p>'
					+ '</section>';
			}
			html += '<p class="ts-rel-error" role="alert" data-ts-rel-error hidden></p>';
			html += '<div class="ts-rel-footer"><span>Also turn off Power saving while recording. Locking in Recents survives "Close all", but a force-stop always turns Tap focus off \u2014 if that happens, use <strong>Fix</strong> and turn it on again; recording itself still works without it.</span>'
				+ '<span>TapSwoop only notices where you tap, for automatic zooms. It never reads screen text. <a href="https://tapswoop-android.web.app/privacy" target="_blank" rel="noopener noreferrer">Privacy Policy</a></span></div>';
			sheet.body.innerHTML = html;
			sheet.error = sheet.body.querySelector("[data-ts-rel-error]");
			sheet.signature = statusSignature();
		}

		function openSheet(section) {
			if (!document.body) return;
			if (!sheet) sheet = buildSheet();
			if (!sheet.root.isConnected) document.body.appendChild(sheet.root);
			sheet.root.hidden = false;
			// A modal that was open before this node existed may have marked it
			// inert; restore interactivity before focusing the dialog.
			sheet.root.inert = false;
			sheet.root.removeAttribute("inert");
			sheet.root.removeAttribute("aria-hidden");
			renderSheet();
			sheet.body.scrollTop = 0;
			if (section) {
				var target = sheet.root.querySelector('[data-ts-section="' + section + '"]');
				if (target) target.scrollIntoView({ block: "start" });
			}
			openerFocus = document.activeElement;
			var closeButton = sheet.root.querySelector("[data-cut-close]");
			if (closeButton && typeof closeButton.focus === "function") closeButton.focus();
			refreshStatus();
		}

		function closeSheet() {
			if (!sheet || sheet.root.hidden) return;
			sheet.root.hidden = true;
			if (openerFocus && openerFocus.isConnected && typeof openerFocus.focus === "function") {
				openerFocus.focus();
			}
			openerFocus = null;
		}

		function updateUi() {
			if (!document.body) return;
			syncSettings();
			syncHome();
			if (sheet && !sheet.root.hidden && sheet.signature !== statusSignature()) {
				var scroll = sheet.body.scrollTop;
				renderSheet();
				sheet.body.scrollTop = scroll;
			}
		}

		function scheduleSync() {
			if (syncScheduled) return;
			syncScheduled = true;
			var run = function () { syncScheduled = false; updateUi(); };
			if (typeof window.requestAnimationFrame === "function") window.requestAnimationFrame(run);
			else window.setTimeout(run, 16);
		}

		function start() {
			if (started || !document.body) return;
			started = true;
			injectStyles();
			if (typeof MutationObserver === "function") {
				new MutationObserver(scheduleSync).observe(document.body, { childList: true, subtree: true });
			}
			window.addEventListener("focus", function () { refreshStatus(); scheduleSync(); });
			document.addEventListener("visibilitychange", function () {
				if (document.visibilityState === "visible") {
					refreshStatus();
					scheduleSync();
				}
			});
			document.addEventListener("keydown", function (event) {
				if (event.key === "Escape" && sheet && !sheet.root.hidden) {
					event.preventDefault();
					event.stopPropagation();
					closeSheet();
				}
			}, true);
			updateUi();
			refreshStatus();
		}

		if (document.readyState === "loading") {
			document.addEventListener("DOMContentLoaded", start, { once: true });
		} else {
			start();
		}
		return { open: openSheet, close: closeSheet };
	})();
	window.__tapswoopReliability = reliabilityGuide;
})();
