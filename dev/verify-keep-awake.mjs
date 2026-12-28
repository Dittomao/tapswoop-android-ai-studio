/** Screen-awake verification for a recording take on a physical device. */
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { appProcessId, execOut, forward, shell } from "./adb.mjs";

const packageName = "app.tapswoop.android.debug";
const serial = process.env.TAPSWOOP_DEVICE || "emulator-5554";
const { chromium } = createRequire(import.meta.url)("../tapswoop-upstream/node_modules/playwright");
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function cmd(...args) {
	const reply = await shell(args);
	assert.equal(reply.code, 0, reply.stderr || reply.stdout);
	return reply.stdout;
}

async function nodes() {
	await cmd("rm", "-f", "/sdcard/tapswoop-awake.xml");
	const dump = await shell(["uiautomator", "dump", "/sdcard/tapswoop-awake.xml"]);
	if (dump.code !== 0) return [];
	const xml = (await execOut(["cat", "/sdcard/tapswoop-awake.xml"])).toString();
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

async function logs() {
	return (await shell(["logcat", "-d", "-v", "time", "-s", "CaptureSession", "ScreenCapture"])).stdout;
}

async function waitForLog(pattern, timeout = 30_000) {
	const deadline = Date.now() + timeout;
	while (Date.now() < deadline) {
		if (pattern.test(await logs())) return;
		await delay(400);
	}
	throw new Error(`Timed out waiting for ${pattern}\n${await logs()}`);
}

function snapshotDump(text) {
	const lines = text.split(/\r?\n/);
	const out = [];
	for (const line of lines) {
		if (/mWakefulness=|mHoldingDisplaySuspendBlocker|mScreenOn|mDreamingLockscreen|mCurrentFocus=|mHoldScreenWindow=|recording|KEEP_SCREEN_ON|Media Projection|mState=ACTIVE/.test(line)) {
			out.push(line.trim());
		}
	}
	return out;
}

const originalTimeout = (await cmd("settings", "get", "system", "screen_off_timeout")).trim();
let browser;
let started = false;
let stopped = false;
try {
	await cmd("settings", "put", "system", "screen_off_timeout", "15000");
	await cmd("logcat", "-c");
	await cmd("am", "force-stop", packageName);
	await cmd("monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1");
	await delay(2500);
	const pid = await appProcessId(packageName);
	await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
	browser = await chromium.connectOverCDP("http://127.0.0.1:9222", { timeout: 30_000 });
	await delay(800);
	let page = browser.contexts().flatMap((c) => c.pages()).find((p) => p.url().startsWith("http://127.0.0.1:"));
	assert.ok(page, "editor page missing");
	if (!page.url().includes("windowType=hud-overlay")) {
		for (let i = 0; i < 3; i++) {
			await page.evaluate(() => setTimeout(() => window.electronAPI.showRecordingHud(), 100)).catch(() => {});
			await delay(1500);
			const pages = browser.contexts().flatMap((c) => c.pages());
			if (pages.find((p) => p.url().includes("recorder.html"))) break;
			await cmd("am", "start", "-W", "-n", `${packageName}/app.tapswoop.android.MainActivity`);
			await delay(800);
		}
	}
	let pages = browser.contexts().flatMap((c) => c.pages());
	const recorder = pages.find((p) => p.url().includes("recorder.html"));
	if (recorder) {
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
	} else {
		page = browser.contexts().flatMap((c) => c.pages()).find((p) => p.url().startsWith("http://127.0.0.1:"));
		await page.getByRole("button", { name: "Record", exact: true }).click({ timeout: 30_000 });
	}
	// Handle microphone permission and MediaProjection consent.
	const consentDeadline = Date.now() + 45_000;
	let sourceSheet = false;
	while (Date.now() < consentDeadline && !/capture started/.test(await logs())) {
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
		await delay(350);
	}
	await waitForLog(/capture started/, 15_000);
	started = true;
	await delay(1200);

	const windows0 = (await shell(["dumpsys", "window", "windows"])).stdout;
	const power0 = (await shell(["dumpsys", "power"])).stdout;
	const windowBlock = windows0.split(/Window #\d+ /).filter((b) => b.includes("tapswoop"));
	console.log("=== recording window blocks ===");
	for (const block of windowBlock) console.log(block.split("\n").slice(0, 6).join("\n"));
	const hold0 = windows0.match(/mHoldScreenWindow=.*/)?.[0];
	console.log("hold:", hold0);
	console.log("=== power during recording ===");
	console.log(snapshotDump(power0).join("\n"));
	const lockDuring = /SCREEN_BRIGHT_WAKE_LOCK.*recording/.test(power0);
	const overlayBlock = windowBlock.find((block) => /ty=APPLICATION_OVERLAY/.test(block));
	const hudFlag = Boolean(overlayBlock && /KEEP_SCREEN_ON/.test(overlayBlock));
	console.log(JSON.stringify({ hudFlag, lockDuring }));
	// Safety before a 22 s wait with a 15 s timeout: never let a failed guard
	// sleep the device into the secure keyguard.
	assert.ok(lockDuring || hudFlag, "No screen keep-awake guard is held during recording");

	// Wait past the 15 s screen timeout with no interaction.
	await delay(22_000);
	const power1 = (await shell(["dumpsys", "power"])).stdout;
	const windows1 = (await shell(["dumpsys", "window", "windows"])).stdout;
	const awake = /mWakefulness=Awake/.test(power1);
	const locked = /mDreamingLockscreen=true/.test(windows1);
	const stillRecording = /capture stopped|recording written/.test(await logs()) === false;
	console.log("=== after timeout ===");
	console.log(snapshotDump(power1).slice(0, 8).join("\n"));
	console.log(JSON.stringify({ awake, locked, stillRecording, hold: windows1.match(/mHoldScreenWindow=.*/)?.[0] }));
	assert.equal(locked, false, "Device locked during recording");
	assert.equal(awake, true, "Device slept during recording");
	assert.equal(stillRecording, true, "Capture ended during the wait");

	// Stop from the HUD/native bridge and verify the take finishes.
	pages = browser.contexts().flatMap((c) => c.pages());
	const editorPage = pages.find((p) => p.url().startsWith("http://127.0.0.1:"));
	await cmd("cmd", "statusbar", "collapse");
	await editorPage.evaluate(() => window.electronAPI.stopNativeScreenRecording()).catch(() => {});
	await waitForLog(/recording written:/, 45_000);
	stopped = true;
	await delay(1500);
	const power2 = (await shell(["dumpsys", "power"])).stdout;
	const windows2 = (await shell(["dumpsys", "window", "windows"])).stdout;
	const lockAfter = /SCREEN_BRIGHT_WAKE_LOCK.*:recording/.test(power2);
	const overlayAfter = windows2.split(/Window #\d+ /).some(
		(b) => b.includes("tapswoop") && /ty=APPLICATION_OVERLAY/.test(b) && /KEEP_SCREEN_ON/.test(b),
	);
	console.log("=== after stop ===");
	console.log(JSON.stringify({ lockAfter, overlayAfter, hold: windows2.match(/mHoldScreenWindow=.*/)?.[0] }));
	assert.equal(lockAfter, false, "Recording wake lock survived stop");
	assert.equal(overlayAfter, false, "HUD KEEP_SCREEN_ON survived stop");
	console.log("KEEP-AWAKE OK");
} finally {
	if (started && !stopped) {
		try {
			const pages = browser?.contexts().flatMap((c) => c.pages()) ?? [];
			const editorPage = pages.find((p) => p.url().startsWith("http://127.0.0.1:"));
			if (editorPage) await editorPage.evaluate(() => window.electronAPI.stopNativeScreenRecording()).catch(() => {});
			await delay(1500);
			await shell(["cmd", "statusbar", "collapse"]);
		} catch (error) {
			console.error("stop failed", error);
		}
	}
	if (browser) await browser.close().catch(() => {});
	try {
		await cmd("settings", "put", "system", "screen_off_timeout", originalTimeout);
	} catch (error) {
		console.error("restore failed", error);
	}
	// Bring TapSwoop back to the foreground after the consent/HUD interaction.
	await shell(["am", "start", "-W", "-n", `${packageName}/app.tapswoop.android.MainActivity`]).catch(() => {});
}
