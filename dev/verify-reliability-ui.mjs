/** Exercise the injected OEM reliability guide and Play-safe settings shortcuts on device. */
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { appProcessId, forward, shell } from "./adb.mjs";

const pkg = "app.tapswoop.android.debug";
const { chromium } = createRequire(import.meta.url)("../tapswoop-upstream/node_modules/playwright");
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const pid = await appProcessId(pkg);
assert.ok(pid, "Start TapSwoop debug first");
await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
const browser = await chromium.connectOverCDP("http://127.0.0.1:9222");
let page;
try {
	page = browser.contexts().flatMap((c) => c.pages()).find((p) => p.url().startsWith("http://127.0.0.1:"));
	assert.ok(page, "editor page missing");
	await page.waitForFunction(() => Boolean(window.__tapswoopReliability), null, { timeout: 15_000 });
	await delay(800);
	// Close any sheet left from an earlier run, then land on Home.
	await page.evaluate(() => {
		for (let i = 0; i < 5 && typeof window.__tapswoopDismissCutRoomOverlay === "function"; i += 1) {
			if (!window.__tapswoopDismissCutRoomOverlay()) break;
		}
	});
	await delay(500);
	if (!(await page.locator(".cut-tap-focus-alert [data-ts-rel-home]").isVisible().catch(() => false))) {
		const home = page.locator('[aria-label="Home"]').first();
		if (await home.count()) await home.click({ timeout: 5000 }).catch(() => {});
		await delay(900);
	}

	const focus = async () => (await shell(["dumpsys", "window"])).stdout.match(/mCurrentFocus=.*/)?.[0] ?? "";
	const sheetHidden = () => page.evaluate(() => {
		const sheet = document.querySelector("[data-ts-reliability-sheet]");
		return !sheet || sheet.hidden;
	});

	// Home alert entry point (Tap focus is off on the debug package).
	await page.waitForSelector(".cut-tap-focus-alert [data-ts-rel-home]", { timeout: 10_000 });
	await page.locator(".cut-tap-focus-alert [data-ts-rel-home]").click();
	await delay(400);
	const firstOpen = await page.evaluate(() => {
		const sheet = document.querySelector("[data-ts-reliability-sheet]");
		const steps = [...sheet.querySelectorAll(".ts-rel-steps li")];
		const list = sheet.querySelector(".ts-rel-steps");
		return {
			hidden: sheet.hidden,
			title: sheet.querySelector(".ts-rel-title")?.textContent,
			stepCount: steps.length,
			listStyle: list ? getComputedStyle(list).listStyleType : null,
			buttons: [...sheet.querySelectorAll("button")].map((b) => b.innerText || b.getAttribute("aria-label")),
			focused: document.activeElement?.getAttribute("aria-label"),
			zIndex: getComputedStyle(sheet).zIndex,
			api: null,
		};
	});
	console.log("HOME SHEET:", JSON.stringify(firstOpen));
	assert.equal(firstOpen.hidden, false);
	assert.equal(firstOpen.title, "Keep recording reliable");
	assert.equal(firstOpen.listStyle, "decimal");
	assert.ok(firstOpen.stepCount >= 4);
	assert.equal(firstOpen.focused, "Close");
	await page.screenshot({ path: "dev/verification/reliability-sheet-home-light.png" });

	// Dark palette check (temporary html class only).
	await page.evaluate(() => document.documentElement.classList.add("dark"));
	await delay(250);
	await page.screenshot({ path: "dev/verification/reliability-sheet-home-dark.png" });
	await page.evaluate(() => document.documentElement.classList.remove("dark"));

	// Back closes only the sheet, not Home.
	const backClosed = await page.evaluate(() => {
		const before = document.querySelector("[data-ts-reliability-sheet]").hidden;
		const handled = window.__tapswoopDismissCutRoomOverlay();
		return { before, handled, after: document.querySelector("[data-ts-reliability-sheet]").hidden };
	});
	console.log("BACK:", JSON.stringify(backClosed));
	assert.equal(backClosed.before, false);
	assert.equal(backClosed.handled, true);
	assert.equal(backClosed.after, true);

	// Backdrop click closes.
	await page.locator(".cut-tap-focus-alert [data-ts-rel-home]").click();
	await delay(300);
	await page.locator("[data-ts-reliability-sheet]").click({ position: { x: 8, y: 8 } });
	await delay(250);
	assert.equal(await sheetHidden(), true, "Backdrop click did not close");

	// Escape closes.
	await page.locator(".cut-tap-focus-alert [data-ts-rel-home]").click();
	await delay(300);
	await page.keyboard.press("Escape");
	await delay(250);
	assert.equal(await sheetHidden(), true, "Escape did not close");

	// Settings -> Recording card.
	await page.locator('[aria-label="Settings"]').last().click({ timeout: 8000 });
	await delay(500);
	await page.getByRole("tab", { name: "Recording", exact: true }).click({ timeout: 8000 });
	await page.waitForSelector("[data-ts-rel-card]", { timeout: 8000 });
	await delay(400);
	const card = await page.evaluate(() => {
		const el = document.querySelector("[data-ts-rel-card]");
		return {
			prev: el.previousElementSibling?.tagName + "." + (el.previousElementSibling?.className || ""),
			text: el.innerText,
			buttons: [...el.querySelectorAll("button")].map((b) => b.innerText),
			errorHidden: el.querySelector("[data-ts-rel-error]")?.hidden,
		};
	});
	console.log("CARD:", JSON.stringify({ ...card, text: card.text.slice(0, 200) }));
	assert.match(card.prev, /^P\..*text-muted/);
	assert.ok(card.buttons.includes("View steps"));
	assert.ok(card.buttons.includes("Open app settings"));
	assert.ok(card.buttons.includes("Battery settings"));
	await page.screenshot({ path: "dev/verification/reliability-card.png" });

	// "How to show them" opens the sheet scrolled to the status-bar section.
	await page.locator("[data-ts-rel-card] [data-ts-rel-open='statusbar']").click();
	await delay(400);
	const scrolled = await page.evaluate(() => {
		const sheet = document.querySelector("[data-ts-reliability-sheet]");
		const section = sheet.querySelector('[data-ts-section="statusbar"]');
		const body = sheet.querySelector("[data-ts-sheet-body]");
		const rect = section.getBoundingClientRect();
		return { hidden: sheet.hidden, scrollTop: body.scrollTop, sectionTop: rect.top };
	});
	console.log("STATUSBAR SECTION:", JSON.stringify(scrolled));
	assert.equal(scrolled.hidden, false);
	assert.ok(scrolled.sectionTop >= 0 && scrolled.sectionTop < 500, "status-bar section not in view");
	await page.screenshot({ path: "dev/verification/reliability-sheet-statusbar.png" });
	await page.locator("[data-ts-reliability-sheet] [data-cut-close]").click();
	await delay(300);
	assert.equal(await sheetHidden(), true, "Close button did not close");

	// Status payload fields from native.
	const status = await page.evaluate(() => window.electronAPI.getAccessibilityPermissionStatus());
	console.log("STATUS:", JSON.stringify(status));
	assert.equal(status.success, true);
	assert.equal(status.reliabilityFamily, "oplus");
	assert.equal(status.guidanceProfile, "oneplus");
	assert.equal(typeof status.overlayAllowed, "boolean");
	assert.equal(typeof status.batteryIgnored, "boolean");
	assert.equal(typeof status.screenSharingProtected, "boolean");
	assert.equal(typeof status.powerSaverOn, "boolean");

	// Open app settings really launches Android App info, then Back returns.
	const appSettings = await page.evaluate(() => window.electronAPI.openReliabilitySettings("app"));
	await delay(1200);
	const settingsFocus = await focus();
	console.log("OPEN APP SETTINGS:", JSON.stringify({ appSettings, settingsFocus }));
	assert.equal(appSettings.success, true);
	assert.equal(appSettings.opened, "appDetails");
	assert.match(settingsFocus, /com\.android\.settings|com\.oneplus/);
	await shell(["input", "keyevent", "KEYCODE_BACK"]);
	await delay(1200);
	await page.waitForSelector("[data-ts-rel-card]", { timeout: 8000 });

	// Failed open shows the exact fallback copy, then restores the button.
	const fallback = await page.evaluate(async () => {
		const api = window.electronAPI;
		const original = api.openReliabilitySettings;
		api.openReliabilitySettings = async () => ({ success: false, opened: "failed" });
		const cardEl = document.querySelector("[data-ts-rel-card]");
		const button = cardEl.querySelector("[data-ts-rel-target='battery']");
		button.click();
		await new Promise((resolve) => setTimeout(resolve, 80));
		const error = cardEl.querySelector("[data-ts-rel-error]");
		const result = { text: error.textContent, hidden: error.hidden, label: button.textContent, disabled: button.disabled };
		api.openReliabilitySettings = original;
		return result;
	});
	console.log("FALLBACK:", JSON.stringify(fallback));
	assert.equal(fallback.hidden, false);
	assert.match(fallback.text, /Open Settings .* Apps .* TapSwoop .*auto launch/);
	assert.equal(fallback.disabled, false);
	assert.equal(fallback.label, "Battery settings");
	await page.screenshot({ path: "dev/verification/reliability-card-error.png" });

	const invalid = await page.evaluate(() => window.electronAPI.openReliabilitySettings("bogus"));
	console.log("INVALID TARGET:", JSON.stringify(invalid));
	assert.equal(invalid.success, false);
	assert.equal(invalid.opened, "failed");

	console.log("RELIABILITY UI OK");
} finally {
	await browser.close().catch(() => {});
	await shell(["am", "start", "-W", "-n", `${pkg}/app.tapswoop.android.MainActivity`]).catch(() => {});
}
