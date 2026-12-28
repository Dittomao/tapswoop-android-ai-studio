/** Verify the Oplus Settings.Secure screen_sharing_protection workaround on a Nord 5. */
import assert from "node:assert/strict";
import { writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { appProcessId, execOut, forward, shell } from "./adb.mjs";

const packageName = "app.tapswoop.android.debug";
const { chromium } = createRequire(import.meta.url)("../tapswoop-upstream/node_modules/playwright");
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function cmd(...args) {
	const reply = await shell(args);
	assert.equal(reply.code, 0, reply.stderr || reply.stdout);
	return reply.stdout;
}

async function nodes() {
	await cmd("rm", "-f", "/sdcard/tapswoop-oplus.xml");
	const dump = await shell(["uiautomator", "dump", "/sdcard/tapswoop-oplus.xml"]);
	if (dump.code !== 0) return [];
	const xml = (await execOut(["cat", "/sdcard/tapswoop-oplus.xml"])).toString();
	return [...xml.matchAll(/<node\b([^>]*)>/g)].map((m) =>
		Object.fromEntries(
			[...m[1].matchAll(/([\w:-]+)="([^"]*)"/g)].map((a) => [
				a[1],
				a[2].replaceAll("&quot;", '"').replaceAll("&amp;", "&").replaceAll("&lt;", "<").replaceAll("&gt;", ">"),
			]),
		),
	);
}

async function tapText(text) {
	const list = await nodes();
	const node = list.find((n) => n.text === text || n["content-desc"] === text);
	if (!node) return false;
	const b = node.bounds.match(/\d+/g).map(Number);
	await cmd("input", "tap", String(Math.round((b[0] + b[2]) / 2)), String(Math.round((b[1] + b[3]) / 2)));
	return true;
}

async function logs(...tags) {
	return (await shell(["logcat", "-d", "-v", "time", ...tags.flatMap((t) => ["-s", t])])).stdout;
}

async function waitForLog(pattern, timeout = 30_000) {
	const deadline = Date.now() + timeout;
	while (Date.now() < deadline) {
		if (pattern.test(await logs("CaptureSession", "ScreenCapture"))) return;
		await delay(400);
	}
	throw new Error(`Timed out waiting for ${pattern}\n${await logs("CaptureSession", "ScreenCapture")}`);
}

async function startTake(browser) {
	let page = browser.contexts().flatMap((c) => c.pages()).find((p) => p.url().startsWith("http://127.0.0.1:"));
	assert.ok(page, "editor page missing");
	for (let attempt = 0; attempt < 3; attempt++) {
		const pages0 = browser.contexts().flatMap((c) => c.pages());
		if (pages0.find((p) => p.url().includes("recorder.html"))) break;
		await page.evaluate(() => setTimeout(() => window.electronAPI.showRecordingHud(), 100)).catch(() => {});
		await delay(1500);
	}
	let pages = browser.contexts().flatMap((c) => c.pages());
	const recorder = pages.find((p) => p.url().includes("recorder.html"));
	assert.ok(recorder, "recorder overlay did not open");
	await recorder.waitForFunction(
		() => document.querySelector(".recorder-stage")?.getAttribute("data-phase") === "setup",
		null,
		{ timeout: 20_000 },
	);
	await recorder.evaluate(() => window.dispatchEvent(new Event("tapswoop-recorder-open")));
	await delay(500);
	const expanded = await recorder
		.waitForFunction(
			() =>
				document.querySelector("[data-sileo-toast]")?.getAttribute("data-expanded") === "true" &&
				document.querySelector("[data-sileo-content]")?.getAttribute("data-visible") === "true",
			null,
			{ timeout: 6_000 },
		)
		.then(() => true)
		.catch(() => false);
	if (!expanded) await recorder.locator("[data-sileo-header]").click({ timeout: 10_000 });
	await delay(300);
	await recorder.getByRole("button", { name: "New recording" }).click({ timeout: 20_000 });
	const deadline = Date.now() + 45_000;
	let sourceSheet = false;
	while (Date.now() < deadline && !/capture started/.test(await logs("CaptureSession", "ScreenCapture"))) {
		const list = await nodes();
		const find = (t) => list.find((n) => n.text === t);
		if (find("While using the app") || find("Allow")) {
			await tapText("While using the app");
			await tapText("Allow");
		} else if (find("Share one app") && find("Share entire screen")) {
			await tapText("Share entire screen");
			sourceSheet = false;
		} else if (find("Share one app") && !sourceSheet) {
			await tapText("Share one app");
			sourceSheet = true;
		} else if (find("Next")) {
			await tapText("Next");
			sourceSheet = false;
		} else if (find("Cast") || find("Start now") || find("Share screen") || find("Share")) {
			await tapText(find("Cast") ? "Cast" : find("Start now") ? "Start now" : find("Share screen") ? "Share screen" : "Share");
		}
		await delay(400);
	}
	await waitForLog(/capture started/);
	await delay(2500);
	return page;
}

async function stopTake(browser) {
	const pages = browser.contexts().flatMap((c) => c.pages());
	const page = pages.find((p) => p.url().startsWith("http://127.0.0.1:"));
	await page.evaluate(() => window.electronAPI.stopNativeScreenRecording());
	const deadline = Date.now() + 45_000;
	while (Date.now() < deadline) {
		const log = await logs("CaptureSession", "ScreenCapture");
		const match = log.match(/recording written: (.+\.mp4) \(/);
		if (match) return match[1].split("\n").pop();
		await delay(400);
	}
	throw new Error("recording did not finish");
}

async function focus() {
	return (await shell(["dumpsys", "window"])).stdout
		.split(/\r?\n/)
		.filter((line) => line.includes("mCurrentFocus=") && !line.includes("mCurrentFocus=null"))
		.join(" | ")
		.trim();
}

async function waitForFocus(pattern, timeout = 15_000) {
	const deadline = Date.now() + timeout;
	while (Date.now() < deadline) {
		if (pattern.test(await focus())) return;
		await delay(300);
	}
	throw new Error(`Focus never matched ${pattern}: ${await focus()}`);
}

async function goHome() {
	const deadline = Date.now() + 15_000;
	while (Date.now() < deadline) {
		await cmd("input", "keyevent", "KEYCODE_HOME");
		await delay(1000);
		if (/Launcher/i.test(await focus())) return;
	}
	throw new Error(`Could not reach Launcher: ${await focus()}`);
}

async function interactiveTake(browser, withShade) {
	await cmd("logcat", "-c");
	await startTake(browser);
	recordingActive = true;
	await goHome();
	await delay(1500);
	if (withShade) {
		await cmd("cmd", "statusbar", "expand-notifications");
		await waitForFocus(/NotificationShade/, 8_000);
		await delay(2500);
		await cmd("cmd", "statusbar", "collapse");
		await waitForFocus(/Launcher/i, 8_000);
		await delay(1200);
	}
	const path = await stopTake(browser);
	recordingActive = false;
	await delay(600);
	const protectionLog = await logs("ScreenProtectionController", "ContentRecorder", "OplusMirageWindowPrivacyProtectionManager");
	return { path, protectionLog };
}

const original = (await cmd("settings", "get", "secure", "screen_sharing_protection")).trim();
console.log("original screen_sharing_protection:", original);
let browser;
let recordingActive = false;
try {
	await cmd("settings", "put", "secure", "screen_sharing_protection", "0");
	console.log("set to:", (await cmd("settings", "get", "secure", "screen_sharing_protection")).trim());
	await goHome();
	await cmd("am", "force-stop", packageName);
	await cmd("monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1");
	await delay(2500);
	const pid = await appProcessId(packageName);
	await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
	browser = await chromium.connectOverCDP("http://127.0.0.1:9222", { timeout: 30_000 });
	await delay(800);
	const offTake = await interactiveTake(browser, true);
	await writeFile(
		new URL("./verification/oplus-1302-workaround.mp4", import.meta.url),
		await execOut(["run-as", packageName, "cat", offTake.path]),
	);
	console.log("=== OFF take log ===");
	console.log(offTake.protectionLog.trim());
	console.log("OFF markers:", JSON.stringify({
		switchOff: /screen share protection switch is off/i.test(offTake.protectionLog),
		secureMirrorRoot: /Setting secure flags on mirrorRoot surface/i.test(offTake.protectionLog),
		shouldProtect: /should protected|should protect/i.test(offTake.protectionLog),
	}));

	// Restore the original setting and take a fresh baseline capture to confirm
	// the firmware still blackouts SystemUI when the toggle is at its default.
	if (!original || original === "null") await cmd("settings", "delete", "secure", "screen_sharing_protection");
	else await cmd("settings", "put", "secure", "screen_sharing_protection", original);
	await goHome();
	if (browser) await browser.close().catch(() => {});
	browser = undefined;
	await cmd("am", "force-stop", packageName);
	await cmd("monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1");
	await delay(2500);
	const pid2 = await appProcessId(packageName);
	await forward(9222, `localabstract:webview_devtools_remote_${pid2}`);
	browser = await chromium.connectOverCDP("http://127.0.0.1:9222", { timeout: 30_000 });
	await delay(800);
	const onTake = await interactiveTake(browser, false);
	console.log("=== ON baseline log ===");
	console.log(onTake.protectionLog.trim());
	console.log("ON markers:", JSON.stringify({
		switchOff: /screen share protection switch is off/i.test(onTake.protectionLog),
		secureMirrorRoot: /Setting secure flags on mirrorRoot surface/i.test(onTake.protectionLog),
		shouldProtect: /should protected|should protect/i.test(onTake.protectionLog),
	}));
} finally {
	if (recordingActive) {
		try {
			await stopTake(browser);
		} catch (error) {
			console.error("stop failed", error);
		}
	}
	// Restore the original key state (delete when it was unset/null).
	if (!original || original === "null") await shell(["settings", "delete", "secure", "screen_sharing_protection"]);
	else await shell(["settings", "put", "secure", "screen_sharing_protection", original]);
	console.log("restored to:", (await cmd("settings", "get", "secure", "screen_sharing_protection")).trim());
	if (browser) await browser.close().catch(() => {});
}
