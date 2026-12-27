/**
 * The committed Cut Room has custom UI absent from the upstream checkout.
 * Update the Android exporter without replacing that UI or renaming shared
 * Rollup symbols. Fail on drift. A full Android build wires the same imports
 * directly in modernExportPrepare.ts and vite.android.config.mjs.
 */
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { readFileSync, readdirSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { patchDemuxWorker } from "../tapswoop-upstream/androidDemuxRead.mjs";

const check = process.argv.includes("--check");
const upstream = new URL("../tapswoop-upstream/", import.meta.url);
const assets = new URL("../app/src/main/assets/renderer/assets/", import.meta.url);
const require = createRequire(upstream);
const { buildSync } = require("esbuild");
const read = path => readFileSync(path, "utf8");
function bundle(prefix) {
	const names = readdirSync(assets).filter(f => f.startsWith(prefix + "-") && f.endsWith(".js"));
	assert.equal(names.length, 1, "Recheck " + prefix + " chunk");
	return new URL(names[0], assets);
}
function replaceOnce(source, before, after) {
	if (source.includes(after)) return source;
	assert.equal(source.split(before).length, 2, "Recheck export hook " + before);
	return source.replace(before, () => after);
}

const editorPath = bundle("EditorWindow"), exporterPath = bundle("modernVideoExporter"), editorCssPath = bundleCss("editor");
function bundleCss(prefix) {
	const names = readdirSync(assets).filter(f => f.startsWith(prefix + "-") && f.endsWith(".css"));
	assert.equal(names.length, 1, "Recheck " + prefix + " css");
	return new URL(names[0], assets);
}
let editor = read(editorPath), exporter = read(exporterPath), editorCss = read(editorCssPath);
const pattern = /"KGZ1bmN0aW9u[A-Za-z0-9+/=]+"/g;
const original = read(new URL("node_modules/web-demuxer/dist/web-demuxer.js", upstream));
const worker = patchDemuxWorker(original).match(pattern)[0];
assert.equal(editor.match(pattern)?.length, 1);
const existing = editor.match(pattern)[0];
assert(existing === original.match(pattern)[0] || existing === worker, "Unexpected packaged demuxer");
editor = editor.replace(existing, worker);
editor = replaceOnce(editor, "update(e,t,n,a,r=!1,i,o){if(0===e.length||n.width<=0",
	"update(e,t,n,a,r=!1,i,o,echoTarget){if(0===e.length||n.width<=0");
editor = replaceOnce(editor, "FE(r,n.x+e.cx*n.width,n.y+e.cy*n.height,i*this.config.clickEffectScale",
	"FE(echoTarget??r,n.x+e.cx*n.width,n.y+e.cy*n.height,i*this.config.clickEffectScale");
// Keep the 1x1 opacity-0 preview <video> visibility:hidden so Android WebView
// stops compositing the whole screen at display refresh rate while paused/exporting.
editor = replaceOnce(editor, 'className:"pointer-events-none absolute left-0 top-0 h-px w-px opacity-0",style:{visibility:h?"hidden":"visible"}',
	'className:"pointer-events-none absolute left-0 top-0 h-px w-px opacity-0",style:{visibility:"hidden"}');
// Stop Pixi's protected system ticker from spinning a 90 Hz idle rAF loop.
editor = replaceOnce(editor, "static get system(){if(!e._system){const t=e._system=new e;t.autoStart=!0,t._protected=!0}return e._system}",
	"static get system(){if(!e._system){const t=e._system=new e;t.autoStart=!1,t._protected=!0}return e._system}");
// Skip the 30 fps 4-stage SVG feTurbulence+feDisplacementMap+blur(20) filter
// on Export Studio while keeping smooth poster reveal and percentage progress.
editor = replaceOnce(editor, "const still=e.useMemo(()=>tsGenStillness(),[]);",
	"const still=!0;");
// Theme and center Stop export? confirmation dialog without backdrop blur.
editor = replaceOnce(editor,
	'function iU({message:e,keepLabel:t,stopLabel:a,onKeep:r,onStop:i}){return n.jsx(kx,{open:!0,onOpenChange:e=>{e||r()},children:n.jsx(Px,{"aria-label":e,className:"max-w-sm",children:n.jsxs("div",{role:"alertdialog","aria-label":e,className:"space-y-4",children:[n.jsx("p",{className:"text-sm text-muted-foreground",children:e}),n.jsxs("div",{className:"flex flex-wrap justify-end gap-2",children:[n.jsx(Kt,{type:"button",variant:"outline","data-cut-close":!0,onClick:r,children:t}),n.jsx(Kt,{type:"button",variant:"destructive","data-export-cancel":!0,onClick:i,children:a})]})]})})})}',
	'function iU({message:e,keepLabel:t,stopLabel:a,onKeep:r,onStop:i}){return n.jsx(Nn,{isOpen:!0,onOpenChange:e=>{e||r()},children:n.jsx(Nn.Backdrop,{variant:"opaque",className:"cut-dialog-backdrop cut-export-cancel-backdrop","data-cut-overlay":!0,isDismissable:!0,children:n.jsx(Nn.Container,{placement:"center",size:"sm",className:"cut-dialog-container",children:n.jsx(Nn.Dialog,{"aria-label":e,className:"cut-room cut-export-card cut-confirm-dialog cut-export-cancel-dialog",children:n.jsxs("div",{role:"alertdialog","aria-label":e,className:"space-y-4",children:[n.jsx("p",{className:"cut-export-cancel-message",children:e}),n.jsxs("div",{className:"cut-export-cancel-actions",children:[n.jsx(Kt,{type:"button",variant:"outline",className:"cut-dialog-cancel","data-cut-close":!0,onClick:r,children:t}),n.jsx(Kt,{type:"button",variant:"destructive",className:"cut-dialog-danger","data-export-cancel":!0,onClick:i,children:a})]})]})})})})})}',
);
const cssMarker = "/* ts-export-polish-v1 */";
if (!editorCss.includes(cssMarker)) {
	editorCss += `\n${cssMarker}\n.modal__container[data-placement="center"],.cut-dialog-container{justify-content:center;padding:max(16px,var(--cut-safe-top,0px)) 16px max(16px,var(--cut-safe-bottom,0px))}\n.modal__backdrop.cut-export-cancel-backdrop{background:rgb(0 0 0/.72);backdrop-filter:none;z-index:1200}\n.cut-room.cut-export-cancel-dialog{width:min(21rem,calc(100vw - 32px));max-width:100%;padding:20px;border-radius:20px;background:var(--cut-sheet,#141414);color:var(--cut-ink,#f5f5f5);border:1px solid var(--cut-rule,#2a2a2a);box-shadow:0 24px 64px rgb(0 0 0/.65)}\n.cut-export-cancel-message{margin:0;font-size:14px;line-height:1.45;color:var(--cut-ink,#f5f5f5)}\n.cut-export-cancel-actions{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:10px;padding-top:4px}\n.cut-room.cut-export-cancel-dialog .cut-dialog-cancel{min-height:44px;padding-inline:16px;border-radius:999px;background:var(--cut-selection,#242424);border:1px solid var(--cut-rule,#2a2a2a);color:var(--cut-ink,#f5f5f5);font-size:13px;font-weight:500}\n.cut-room.cut-export-cancel-dialog .cut-dialog-danger{min-height:44px;padding-inline:16px;border-radius:999px;background:#dc2626;border:1px solid #ef4444;color:#fff;font-size:13px;font-weight:600}\n.toast-region{z-index:1300}\n.toast-region--bottom{bottom:max(18px,calc(var(--cut-safe-bottom,0px) + 14px))}\n.dark .toast-region .toast{background:#1c1c1c;color:#f5f5f5;border:1px solid #2f2f2f;border-radius:16px;padding:12px 16px;box-shadow:0 12px 32px rgb(0 0 0/.55);align-items:center}\n.dark .toast-region .toast__title{color:#f5f5f5;font-size:13px;font-weight:500}\n.dark .toast-region .toast__description{color:#a3a3a3;font-size:12px}\n.dark .toast-region .toast__indicator{color:#a3a3a3}\n:root:not(.dark) .toast-region .toast{background:#fff;color:#141414;border:1px solid #dcdcdc;border-radius:16px;padding:12px 16px;box-shadow:0 10px 28px rgb(0 0 0/.14);align-items:center}\n:root:not(.dark) .toast-region .toast__title{color:#141414;font-size:13px;font-weight:500}\n:root:not(.dark) .toast-region .toast__description{color:#5a5a5a;font-size:12px}\n`;
}

for (const marker of ["this.scene.videoSprite=new C(", "const u=t(d.croppedDisplayWidth,d.croppedDisplayHeight",
	"e.browser.renderer=new ci(", "h=await e.browser.streamingDecoder.loadMetadata(", "const b=Math.ceil(w*e.config.frameRate)"]) {
	assert(exporter.includes(marker), "Recheck Rollup binding " + marker);
}
const oldEntry = 'import{trySurfaceExport}from"./androidSurfaceExport.js";const surfaceRadius=t;';
const entry = 'import{trySurfaceExport}from"./androidSurfaceExport.js";const surfaceRadius=t,surfaceKeyInterval=n;';
if (exporter.startsWith(oldEntry)) exporter = entry + exporter.slice(oldEntry.length);
else if (!exporter.startsWith(entry)) exporter = entry + exporter;
const declarationBefore = 'const a=i.nativeFailure||e.config.forceSoftwareEncoding?"webcodecs":e.config.backendPreference??"auto",o=t.getRuntimePlatform();let n=!1,r=!1;';
const oldDeclaration = 'const a=i.nativeFailure||e.config.forceSoftwareEncoding?"webcodecs":e.config.backendPreference??"auto",o=t.getRuntimePlatform(),deferAndroidEncoder=!i.nativeFailure&&!e.config.forceSoftwareEncoding&&!!globalThis.__tapswoopHost?.startSurfaceExport;let n=!1,r=!1;';
// The minified fallback block shadows the hooks parameter `t` with a local
// hasAudio boolean, so keep a separate alias for deferred encoder init.
const declaration = 'const a=i.nativeFailure||e.config.forceSoftwareEncoding?"webcodecs":e.config.backendPreference??"auto",o=t.getRuntimePlatform(),deferAndroidEncoder=!i.nativeFailure&&!e.config.forceSoftwareEncoding&&!!globalThis.__tapswoopHost?.startSurfaceExport;const surfaceExportHooks=t;let n=!1,r=!1;';
if (exporter.includes(declaration)) {
	// Already synced.
} else if (exporter.includes(oldDeclaration)) {
	exporter = replaceOnce(exporter, oldDeclaration, declaration);
} else exporter = replaceOnce(exporter, declarationBefore, declaration);
exporter = replaceOnce(
	exporter,
	'else try{const i=await t.initializeEncoder();',
	'else if(deferAndroidEncoder)e.flow.keyFrameInterval=surfaceKeyInterval(e.config.frameRate,e.config.encodingMode);else try{const i=await t.initializeEncoder();',
);
const at = 'const t="none"!==g.audioMode;if(e.browser.muxer=new Re(';
const patchedAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(e.browser.muxer=new Re(';
const oldDeferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await t.initializeEncoder();if(e.browser.muxer=new Re(';
const deferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await surfaceExportHooks.initializeEncoder();if(e.browser.muxer=new Re(';
if (exporter.includes(deferredAt)) {
	// Already synced.
} else if (exporter.includes(oldDeferredAt)) {
	exporter = replaceOnce(exporter, oldDeferredAt, deferredAt);
} else if (exporter.includes(at)) exporter = replaceOnce(exporter, at, deferredAt);
else exporter = replaceOnce(exporter, patchedAt, deferredAt);

const compiled = buildSync({
	entryPoints: [fileURLToPath(new URL("src/lib/exporter/androidSurfaceExport.ts", upstream))],
	write: false, bundle: true, format: "esm", minify: true, target: "chrome130", metafile: true,
});
assert.equal(Object.keys(compiled.metafile.inputs).length, 1, "Unexpected runtime dependency");
for (const [path, code] of [[editorPath, editor], [editorCssPath, editorCss], [exporterPath, exporter],
	[new URL("androidSurfaceExport.js", assets), compiled.outputFiles[0].text]]) {
	if (check) assert(read(path) === code, "Stale exporter " + path);
	else writeFileSync(path, code);
}
