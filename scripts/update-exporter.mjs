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

const editorPath = bundle("EditorWindow"), exporterPath = bundle("modernVideoExporter"), editorCssPath = bundleCss("editor"), windowCssPath = bundleCss("EditorWindow"), popoverPath = bundle("popover"), finalizationPath = bundle("finalizationTimeout"), recorderPath = bundle("recorder");
function bundleCss(prefix) {
	const names = readdirSync(assets).filter(f => f.startsWith(prefix + "-") && f.endsWith(".css"));
	assert.equal(names.length, 1, "Recheck " + prefix + " css");
	return new URL(names[0], assets);
}
let editor = read(editorPath), exporter = read(exporterPath), editorCss = read(editorCssPath), windowCss = read(windowCssPath), popover = read(popoverPath), finalization = read(finalizationPath), recorder = read(recorderPath);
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
// Skip Pixi detectVideoAlphaMode() glReadPixels probe on Android preview video.
editor = replaceOnce(editor, "this.source??=new VC({resource:this.video,autoPlay:!1})",
	"this.source??=new VC({resource:this.video,autoPlay:!1,autoLoad:!1})");
// Theme and center Stop export? confirmation dialog without backdrop blur.
editor = replaceOnce(editor,
	'function iU({message:e,keepLabel:t,stopLabel:a,onKeep:r,onStop:i}){return n.jsx(kx,{open:!0,onOpenChange:e=>{e||r()},children:n.jsx(Px,{"aria-label":e,className:"max-w-sm",children:n.jsxs("div",{role:"alertdialog","aria-label":e,className:"space-y-4",children:[n.jsx("p",{className:"text-sm text-muted-foreground",children:e}),n.jsxs("div",{className:"flex flex-wrap justify-end gap-2",children:[n.jsx(Kt,{type:"button",variant:"outline","data-cut-close":!0,onClick:r,children:t}),n.jsx(Kt,{type:"button",variant:"destructive","data-export-cancel":!0,onClick:i,children:a})]})]})})})}',
	'function iU({message:e,keepLabel:t,stopLabel:a,onKeep:r,onStop:i}){return n.jsx(Nn,{isOpen:!0,onOpenChange:e=>{e||r()},children:n.jsx(Nn.Backdrop,{variant:"opaque",className:"cut-dialog-backdrop cut-export-cancel-backdrop","data-cut-overlay":!0,isDismissable:!0,children:n.jsx(Nn.Container,{placement:"center",size:"sm",className:"cut-dialog-container",children:n.jsx(Nn.Dialog,{"aria-label":e,className:"cut-room cut-export-card cut-confirm-dialog cut-export-cancel-dialog",children:n.jsxs("div",{role:"alertdialog","aria-label":e,className:"space-y-4",children:[n.jsx("p",{className:"cut-export-cancel-message",children:e}),n.jsxs("div",{className:"cut-export-cancel-actions",children:[n.jsx(Kt,{type:"button",variant:"outline",className:"cut-dialog-cancel","data-cut-close":!0,onClick:r,children:t}),n.jsx(Kt,{type:"button",variant:"destructive",className:"cut-dialog-danger","data-export-cancel":!0,onClick:i,children:a})]})]})})})})})}',
);
const cssMarker = "/* ts-export-polish-v1 */";
if (!editorCss.includes(cssMarker)) {
	editorCss += `\n${cssMarker}\n.modal__container[data-placement="center"],.cut-dialog-container{justify-content:center;padding:max(16px,var(--cut-safe-top,0px)) 16px max(16px,var(--cut-safe-bottom,0px))}\n.modal__backdrop.cut-export-cancel-backdrop{background:rgb(0 0 0/.72);backdrop-filter:none;z-index:1200}\n.cut-room.cut-export-cancel-dialog{width:min(21rem,calc(100vw - 32px));max-width:100%;padding:20px;border-radius:20px;background:var(--cut-sheet,#141414);color:var(--cut-ink,#f5f5f5);border:1px solid var(--cut-rule,#2a2a2a);box-shadow:0 24px 64px rgb(0 0 0/.65)}\n.cut-export-cancel-message{margin:0;font-size:14px;line-height:1.45;color:var(--cut-ink,#f5f5f5)}\n.cut-export-cancel-actions{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:10px;padding-top:4px}\n.cut-room.cut-export-cancel-dialog .cut-dialog-cancel{min-height:44px;padding-inline:16px;border-radius:999px;background:var(--cut-selection,#242424);border:1px solid var(--cut-rule,#2a2a2a);color:var(--cut-ink,#f5f5f5);font-size:13px;font-weight:500}\n.cut-room.cut-export-cancel-dialog .cut-dialog-danger{min-height:44px;padding-inline:16px;border-radius:999px;background:#dc2626;border:1px solid #ef4444;color:#fff;font-size:13px;font-weight:600}\n.toast-region{z-index:1300}\n.toast-region--bottom{bottom:max(18px,calc(var(--cut-safe-bottom,0px) + 14px))}\n.dark .toast-region .toast{background:#1c1c1c;color:#f5f5f5;border:1px solid #2f2f2f;border-radius:16px;padding:12px 16px;box-shadow:0 12px 32px rgb(0 0 0/.55);align-items:center}\n.dark .toast-region .toast__title{color:#f5f5f5;font-size:13px;font-weight:500}\n.dark .toast-region .toast__description{color:#a3a3a3;font-size:12px}\n.dark .toast-region .toast__indicator{color:#a3a3a3}\n:root:not(.dark) .toast-region .toast{background:#fff;color:#141414;border:1px solid #dcdcdc;border-radius:16px;padding:12px 16px;box-shadow:0 10px 28px rgb(0 0 0/.14);align-items:center}\n:root:not(.dark) .toast-region .toast__title{color:#141414;font-size:13px;font-weight:500}\n:root:not(.dark) .toast-region .toast__description{color:#5a5a5a;font-size:12px}\n`;
}
const cssMarkerV2 = "/* ts-export-polish-v2 */";
if (!editorCss.includes(cssMarkerV2)) {
	editorCss += `\n${cssMarkerV2}\n.dark .toast-region .toast,:root:not(.dark) .toast-region .toast{padding:12px 52px 12px 16px}\n.toast-region .toast__close-button{inset-inline-end:4px;top:50%;translate:0 -50%;width:44px;height:44px;border:0;border-radius:999px;background:transparent}\n.dark .toast-region .toast__close-button{color:#a3a3a3}\n:root:not(.dark) .toast-region .toast__close-button{color:#5a5a5a}\n.toast-region .toast__close-button [data-slot="close-button-icon"]{width:16px;height:16px}\n@media (hover:none){.toast-region .toast[data-frontmost="true"]:not([data-exiting="true"]) .toast__close-button,.toast-region .toast[data-expanded="true"]:not([data-exiting="true"]) .toast__close-button{opacity:1;pointer-events:auto}}\n[data-home-open] .skeleton,[data-home-open] .skeleton::before,[data-home-open] .skeleton::after,body:has([data-tapswoop-onboarding]) .cut-editor .skeleton,body:has([data-tapswoop-onboarding]) .cut-editor .skeleton::before,body:has([data-tapswoop-onboarding]) .cut-editor .skeleton::after{animation:none !important}\n`;
}
const cssMarkerV3 = "/* ts-export-polish-v3 */";
if (!editorCss.includes(cssMarkerV3)) {
	editorCss += `\n${cssMarkerV3}\n.cut-project-row{content-visibility:auto;contain-intrinsic-size:auto 74px}\n`;
}
// Scope the narrow-editor hide rules to EditorHeader; the Cut Room Home
// header also uses .app-frame-header and keeps its account menu beside Settings.
windowCss = replaceOnce(
	windowCss,
	'.app-frame-header [aria-label="TapSwoop account"],.app-frame-header .button--secondary,.app-frame-header [aria-label=Feedback]{display:none}',
	'.app-frame-header.editor-header [aria-label="TapSwoop account"],.app-frame-header.editor-header .button--secondary,.app-frame-header.editor-header [aria-label=Feedback]{display:none}',
);

// Wave A1: shared preview decode priority helper (idempotent bootstrap).
const decodePrioMarker = "globalThis.__tsDecodePrio=";
if (!editor.includes(decodePrioMarker)) {
	editor = `${decodePrioMarker}(()=>{let primed=!1,playing=!1;const subs=new Set,notify=()=>{for(const fn of [...subs])try{fn({primed,playing})}catch{}},idle=()=>new Promise(r=>{"function"==typeof requestIdleCallback?requestIdleCallback(()=>r(),{timeout:100}):setTimeout(r,0)});return{setPrimed(v){v=Boolean(v);primed!==v&&(primed=v,notify())},setPlaying(v){v=Boolean(v);playing!==v&&(playing=v,notify())},isPrimed:()=>primed,isPlaying:()=>playing,subscribe:fn=>(subs.add(fn),()=>subs.delete(fn)),wait(sig){if(sig?.aborted)return Promise.resolve();const ready=()=>primed&&!playing;if(ready())return idle();return new Promise(res=>{let done=!1;const fin=()=>{done||(done=!0,unsub(),sig?.removeEventListener("abort",fin),res())},unsub=this.subscribe(()=>{ready()&&idle().then(fin)});sig?.addEventListener("abort",fin,{once:!0})})}}})();\n` + editor;
}
// PresentedFrameTracker.reset(): clear stale snapshot without detaching rVFC.
assert(editor.includes("IX={mediaTimeSec:null,frameCount:null,receivedAtMs:null}") || editor.includes("reset(){this.snapshot={...IX}}"), "Recheck PresentedFrameTracker IX snapshot constant");
editor = replaceOnce(
	editor,
	"attach(e){if(this.detach(),this.attachedVideo=e,",
	"reset(){this.snapshot={...IX}}attach(e){if(this.detach(),this.attachedVideo=e,",
);
// Truthful clipPlayback.play() while seeking + seeked listener + pendingPlay queue.
editor = replaceOnce(
	editor,
	'let m=0;const p=()=>Ir(t(),0),f=()=>{d&&!e.seeking&&(o=e.ended?d.endMs:Math.min(d.endMs,Math.max(d.startMs,d.startMs+(1e3*e.currentTime-Er(d))/d.speed)))},g=()=>{m++,s=!1,null!==l&&cancelAnimationFrame(l),l=null,e.pause(),a(!1)},b=()=>{const t=++m;e.play().catch(e=>{s&&t===m&&(g(),r(e))})},x=(a=!1,l=!1)=>{const c=t();if(s&&!EX(o,c)){const e=Ar(c).find(e=>e.startMs>o);e&&(o=e.startMs)}const p=EX(o,c),f=h(p),x=f!==u,y=p?Er(p)+(o-p.startMs)*p.speed:null;if(p&&null!==y){Qi(e);try{e.playbackRate=p.speed}catch(v){return g(),void r(v)}if(a||x){const t=o>=p.endMs-1e-7?Math.max(Er(p),y-.001):y,n=Math.max(0,Math.min(Number.isFinite(e.duration)?Math.max(0,e.duration-1e-6):1/0,t/1e3));Math.abs(e.currentTime-n)>1e-8&&(i?.(s&&!a?"cut":"seek"),s&&(m++,e.pause()),e.currentTime=n)}s&&(l||a||x)&&!e.seeking&&b()}else m++,e.pause();d=p?{...p}:null,u=f,n(o/1e3,null===y?null:y/1e3)},y=t=>{l=null,s&&(d?f():o+=t-c,o=Math.min(p(),o),c=t,x(),s&&(o>=p()?g():(d&&!e.seeking&&e.paused&&b(),l=requestAnimationFrame(y))))};return{get isPlaying(){return s},play:async()=>{if(s||0===t().length)return;o<p()&&f();const e=o>=p();e&&(o=0),s=!0,a(!0),c=performance.now(),x(e,!0),s&&(l=requestAnimationFrame(y))},pause:g,seek:e=>{o=Math.max(0,Math.min(p(),1e3*e)),c=performance.now(),x(!0)},refresh:()=>{s&&f(),o=Math.min(o,p());const e=EX(o,t());if(h(e)===u)return d=e?{...e}:null,void(s&&x());x(!0)},dispose:g}}',
	'let m=0,pp=!1,pr=null,pw=[];const resW=()=>{const q=pw;pw=[],q.forEach(f=>f())},clrP=()=>{pp=!1,pr=null,resW()},p=()=>Ir(t(),0),f=()=>{d&&!e.seeking&&(o=e.ended?d.endMs:Math.min(d.endMs,Math.max(d.startMs,d.startMs+(1e3*e.currentTime-Er(d))/d.speed)))},g=()=>{clrP(),m++,s=!1,null!==l&&cancelAnimationFrame(l),l=null,e.pause(),a(!1)},b=()=>{const t=++m;e.play().catch(e=>{s&&t===m&&(g(),r(e))})},x=(a=!1,l=!1)=>{const c=t();if(s&&!EX(o,c)){const e=Ar(c).find(e=>e.startMs>o);e&&(o=e.startMs)}const p=EX(o,c),f=h(p),x=f!==u,y=p?Er(p)+(o-p.startMs)*p.speed:null;if(p&&null!==y){Qi(e);try{e.playbackRate=p.speed}catch(v){return g(),void r(v)}if(a||x){const t=o>=p.endMs-1e-7?Math.max(Er(p),y-.001):y,n=Math.max(0,Math.min(Number.isFinite(e.duration)?Math.max(0,e.duration-1e-6):1/0,t/1e3));Math.abs(e.currentTime-n)>1e-8&&(i?.(s&&!a?"cut":"seek"),s&&(m++,e.pause()),e.currentTime=n)}s&&(l||a||x)&&!e.seeking&&b()}else m++,e.pause();d=p?{...p}:null,u=f,n(o/1e3,null===y?null:y/1e3)},y=t=>{l=null,s&&(d?f():o+=t-c,o=Math.min(p(),o),c=t,x(),s&&(o>=p()?g():(d&&!e.seeking&&e.paused&&"function"!=typeof e.addEventListener&&b(),l=requestAnimationFrame(y))))},st=()=>{const canStart=!s&&t().length>0;if(!canStart)return void clrP();s=!0,a(!0),c=performance.now(),x(Boolean(pr),!0),s&&(l=requestAnimationFrame(y)),clrP()},onSk=()=>{e.seeking||(pp?st():s&&d&&e.paused&&b())};return"function"==typeof e.addEventListener&&e.addEventListener("seeked",onSk),{get isPlaying(){return s},get isPendingPlay(){return pp},play:()=>{if(s||0===t().length)return Promise.resolve();if(o<p()&&f(),e.seeking)return pp||(pp=!0,pr=o>=p(),pr&&(o=0)),new Promise(r=>pw.push(r));const r=o>=p();return r&&(o=0),s=!0,a(!0),c=performance.now(),x(r,!0),s&&(l=requestAnimationFrame(y)),Promise.resolve()},pause:g,seek:e=>{clrP(),o=Math.max(0,Math.min(p(),1e3*e)),c=performance.now(),x(!0)},refresh:()=>{s&&f(),o=Math.min(o,p());const e=EX(o,t());if(h(e)===u)return d=e?{...e}:null,void(s&&x());x(!0)},dispose:()=>{"function"==typeof e.removeEventListener&&e.removeEventListener("seeked",onSk),g()}}}',
);
// Replace 60ms ensureInitialFrame timer with primePreview() + tracker.reset() + previewDecodePriority.
editor = replaceOnce(
	editor,
	'onPlaying:e=>{!e&&P.current&&Y!==M.current&&K(M.current),P.current=e,V.current.onPlayStateChange(e)},onError:e=>j.current(e instanceof Error?e.message:String(e))});E.current=U,U.seek(M.current),X(),I&&U.play().catch(e=>j.current(String(e)));const J=()=>{e.seeking||(X(),Z.current=!1,O&&P.current||(o.current=!0),O=!1,n())},$=()=>{Z.current=!0,O||(o.current=!0)},Q=()=>{X(),n()};let q=0;const ee=(t=0)=>{e.paused&&(e.readyState<HTMLMediaElement.HAVE_CURRENT_DATA||(e.seeking?t<12&&(q=window.setTimeout(()=>ee(t+1),120)):0===e.currentTime&&(e.currentTime=.001)))},te=()=>{e.seeking||e.paused&&e.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA&&0===e.currentTime?ee():(X(),n())};return e.addEventListener("seeked",J),e.addEventListener("seeking",$),e.addEventListener("play",Q),e.addEventListener("pause",Q),e.addEventListener("loadeddata",te),e.addEventListener("canplay",te),q=window.setTimeout(()=>ee(),60),()=>{_(),L.current.detach(),window.clearTimeout(q),F.current===X&&(F.current=null),e.removeEventListener("seeked",J),e.removeEventListener("seeking",$),e.removeEventListener("play",Q),e.removeEventListener("pause",Q),e.removeEventListener("loadeddata",te),e.removeEventListener("canplay",te),U.dispose(),E.current=null',
	'onPlaying:e=>{globalThis.__tsDecodePrio?.setPlaying(e),!e&&P.current&&Y!==M.current&&K(M.current),P.current=e,V.current.onPlayStateChange(e)},onError:e=>j.current(e instanceof Error?e.message:String(e))});E.current=U,globalThis.__tsDecodePrio?.setPrimed(!1),U.seek(M.current),X();let pm=!1,pd=!1,pt=0,ps=null;const mp=()=>{pm=!0,globalThis.__tsDecodePrio?.setPrimed(!0)},wSk=()=>new Promise(r=>{if(!e.seeking)return r();let d=!1;const f=()=>{d||(d=!0,clearTimeout(tm),e.removeEventListener("seeked",f),r())},tm=window.setTimeout(f,600);e.addEventListener("seeked",f,{once:!0})}),pr=()=>ps||(ps=(async()=>{for(let a=0;a<2&&!pd;a++){if(!e.paused||e.readyState<HTMLMediaElement.HAVE_CURRENT_DATA){e.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA&&!e.seeking&&(X(),mp());return}if(e.seeking)await wSk();else if(0===e.currentTime){const t=Number.isFinite(e.duration)&&e.duration>0?Math.min(.001,Math.max(0,e.duration-1e-6)):.001;e.currentTime=t,await wSk()}if(!pd&&!e.seeking&&e.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA){X(),mp(),n();return}}!pd&&!e.seeking&&e.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA&&(X(),mp(),n())})().finally(()=>{ps=null}));pr(),I&&U.play().catch(e=>j.current(String(e)));const J=()=>{e.seeking||(L.current.reset(),X(),Z.current=!1,O&&P.current||(o.current=!0),O=!1,!pm&&e.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA&&mp(),n())},$=()=>{L.current.reset(),Z.current=!0,O||(o.current=!0)},Q=()=>{X(),n()},te=()=>{e.seeking||e.paused&&e.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA&&0===e.currentTime&&!pm?pr():(X(),!pm&&!e.seeking&&e.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA&&mp(),n())};return e.addEventListener("seeked",J),e.addEventListener("seeking",$),e.addEventListener("play",Q),e.addEventListener("pause",Q),e.addEventListener("loadeddata",te),e.addEventListener("canplay",te),pt=window.setTimeout(()=>{pm||pr()},60),()=>{pd=!0,globalThis.__tsDecodePrio?.setPrimed(!1),globalThis.__tsDecodePrio?.setPlaying(!1),_(),L.current.detach(),window.clearTimeout(pt),F.current===X&&(F.current=null),e.removeEventListener("seeked",J),e.removeEventListener("seeking",$),e.removeEventListener("play",Q),e.removeEventListener("pause",Q),e.removeEventListener("loadeddata",te),e.removeEventListener("canplay",te),U.dispose(),E.current=null',
);
// Defer filmstrip extraction behind preview prime & yield if playback starts.
editor = replaceOnce(
	editor,
	'function Mq(e,t,n){const a=wq.then(async()=>{if(n.aborted)return[];const a=t.map(t=>`${e}:${Math.round(t)}`);',
	'function Mq(e,t,n){const a=wq.then(async()=>{if(n.aborted)return[];await globalThis.__tsDecodePrio?.wait(n);if(n.aborted)return[];const a=t.map(t=>`${e}:${Math.round(t)}`);',
);
editor = replaceOnce(
	editor,
	'for(let r=0;r<t.length;r++){if(n.aborted)return[];const e=Sq.get(a[r]);',
	'for(let r=0;r<t.length;r++){if(n.aborted)return[];if(globalThis.__tsDecodePrio&&(globalThis.__tsDecodePrio.isPlaying()||!globalThis.__tsDecodePrio.isPrimed()))return[];const e=Sq.get(a[r]);',
);
editor = replaceOnce(
	editor,
	'const s=a=>{o.length&&!e.signal.aborted&&Mq(t,o,e.signal).then(t=>{e.signal.aborted||(u(t),m(!1))}).catch(()=>{e.signal.aborted||(0===a&&r?n=window.setTimeout(()=>s(1),800):m(!1))})};return s(0),()=>{e.abort(),window.clearTimeout(n)}',
	'let ds=!1,unsub=null;const s=a=>{!o.length||e.signal.aborted||ds||Mq(t,o,e.signal).then(t=>{e.signal.aborted||(0===t.length?unsub=unsub??globalThis.__tsDecodePrio?.subscribe(st=>{st.primed&&!st.playing&&!e.signal.aborted&&(unsub?.(),unsub=null,s(0))}):(u(t),m(!1)))}).catch(()=>{e.signal.aborted||(0===a&&r?n=window.setTimeout(()=>s(1),800):m(!1))})};return s(0),()=>{ds=!0,unsub?.(),e.abort(),window.clearTimeout(n)}',
);
// Defer audio waveform peak decodeAudioData behind preview prime.
editor = replaceOnce(
	editor,
	'return(async()=>{const n=async e=>{const t=pF(await UI(e),u);return t0.generate(t,d,u)};try{const a=await n(t);',
	'const ac=new AbortController;return(async()=>{const n=async e=>{await globalThis.__tsDecodePrio?.wait(ac.signal);if(ac.signal.aborted)throw new Error("cancelled");const t=pF(await UI(e),u);return t0.generate(t,d,u)};try{const a=await n(t);',
);
editor = replaceOnce(
	editor,
	'e||s.current!==t||o(!1)})(),()=>{e=!0}},[t,l,c,d,u]),{peaks:a,loading:i}}',
	'e||s.current!==t||o(!1)})(),()=>{e=!0,ac.abort()}},[t,l,c,d,u]),{peaks:a,loading:i}}',
);
// Dedupe webcam-only late recorder session echoes (only bump on audio-key changes).
editor = replaceOnce(
	editor,
	'a.setSourceAudioFallbackRefreshKey(e=>e+1)})},[s,n.setWebcam,a.setSourceAudioFallbackRefreshKey])',
	'const fp=JSON.stringify([t,Object.entries(e).filter(([k])=>/audio|mic|sound/i.test(k)).sort(([x],[y])=>x.localeCompare(y))]),mp=globalThis.__tsAudioSessionFp??(globalThis.__tsAudioSessionFp=new Map);mp.get(t)!==fp&&(mp.set(t,fp),a.setSourceAudioFallbackRefreshKey(e=>e+1))})},[s,n.setWebcam,a.setSourceAudioFallbackRefreshKey])',
);
// Sparse 30 s + visibilitychange Ticker.system & RenderableGC pump (keeps autoStart=false).
editor = replaceOnce(
	editor,
	'function pI(e){if(!dI.has(e))if(dI.add(e),"initialized"===sI.get(e))',
	'const tsGcPumps=new WeakMap;function tsStopGcPump(e){const s=tsGcPumps.get(e);s&&(tsGcPumps.delete(e),s())}function tsStartGcPump(e){if(tsGcPumps.has(e))return;let busy=!1;const run=gc=>{if(busy||dI.has(e)||lI.has(e)||"initialized"!==sI.get(e))return;busy=!0;try{NC.system.update(performance.now());if(gc){const r=e.renderer;r?.renderableGC?.run&&(e.stage?.renderGroup&&r.runners?.prerender?.emit?.(r),r.renderableGC.run())}}catch{}finally{busy=!1}},iv=window.setInterval(()=>run(!0),3e4),vis=()=>{document.hidden&&run(!0)};document.addEventListener("visibilitychange",vis),tsGcPumps.set(e,()=>{window.clearInterval(iv),document.removeEventListener("visibilitychange",vis)})}function pI(e){if(tsStopGcPump(e),!dI.has(e))if(dI.add(e),"initialized"===sI.get(e))',
);
editor = replaceOnce(
	editor,
	'return await gI(n,{width:Math.max(1,e.clientWidth),height:Math.max(1,e.clientHeight),backgroundAlpha:0,antialias:!t,failIfMajorPerformanceCaveat:!1,resolution:t?Math.min(window.devicePixelRatio||1,2):window.devicePixelRatio||1,autoDensity:!0,preference:r,autoStart:!1,sharedTicker:!1},8e3,r),n}',
	'return await gI(n,{width:Math.max(1,e.clientWidth),height:Math.max(1,e.clientHeight),backgroundAlpha:0,antialias:!t,failIfMajorPerformanceCaveat:!1,resolution:t?Math.min(window.devicePixelRatio||1,2):window.devicePixelRatio||1,autoDensity:!0,preference:r,autoStart:!1,sharedTicker:!1},8e3,r),t&&tsStartGcPump(n),n}',
);
// Gate offscreen ProjectThumbnail Skeleton on visible (`u`).
editor = replaceOnce(
	editor,
	'children:[(t&&s!==p&&!f||I&&!R&&j!==g&&(a||o))&&n.jsx(Ot,{className:"absolute inset-0 rounded-xl"}),',
	'children:[u&&(t&&s!==p&&!f||I&&!R&&j!==g&&(a||o))&&n.jsx(Ot,{className:"absolute inset-0 rounded-xl"}),',
);
// Gate offscreen RecordingThumbnail animate-pulse on inView.
editor = replaceOnce(
	editor,
	'[o,s]=e.useState(null),[l,c]=e.useState(null),d=o?.key===i?o.url:jz(i),u=l===i;return e.useEffect(()=>{if(d||u)return;let e=!0;const n=new IntersectionObserver(a=>{a.some(e=>e.isIntersecting)&&(n.disconnect(),',
	'[o,s]=e.useState(null),[l,c]=e.useState(null),[iv,siv]=e.useState(!1),d=o?.key===i?o.url:jz(i),u=l===i;return e.useEffect(()=>{if(siv(!1),d||u)return;let e=!0;const n=new IntersectionObserver(a=>{a.some(e=>e.isIntersecting)&&(siv(!0),n.disconnect(),',
);
editor = replaceOnce(
	editor,
	'n.jsx("span",{className:"size-full animate-pulse bg-default","aria-label":a("loadingPreviewImage","Loading preview image")})',
	'n.jsx("span",{className:iv?"size-full animate-pulse bg-default":"size-full bg-default","aria-label":a("loadingPreviewImage","Loading preview image")})',
);
// RecorderSetup polite aria-live announcements for expand/collapse & recording states.
recorder = replaceOnce(
	recorder,
	'e.jsx("div",{ref:Y,className:"recorder-stage","data-phase":c,"data-sileo-viewport":!0,"data-position":"top-center","data-theme":"light",onPointerDownCapture:Q,onKeyDownCapture:Q,children:"recording"===c?e.jsx(L,',
	'e.jsxs("div",{ref:Y,className:"recorder-stage","data-phase":c,"data-sileo-viewport":!0,"data-position":"top-center","data-theme":"light",onPointerDownCapture:Q,onKeyDownCapture:Q,children:[e.jsx("span",{"aria-live":"polite",style:{position:"absolute",width:1,height:1,padding:0,margin:-1,overflow:"hidden",clip:"rect(0,0,0,0)",whiteSpace:"nowrap",border:0},children:"recording"===c?m?"Recording paused.":"Recording active.":"starting"===c?"Starting recording.":"closing"===c?"Closing recorder.":r?"Recorder options expanded.":"Recorder options collapsed."}),"recording"===c?e.jsx(L,',
);
recorder = replaceOnce(
	recorder,
	'children:"Cancel"})]})]})})})}class F extends',
	'children:"Cancel"})]})]})})]})}' + 'class F extends',
);
// Round aspect-derived dimensions to nearest even (4:5 on 870x1920 -> 1080x1350 / 720x900)
// and cap Android HD/FHD short edges at 720/1080.
const oldPopover = 'const s={hd:1280,medium:1920,good:2560,high:3840}[o],a=s/Math.max(n,i);return{width:n>=i?s:pt(n*a),height:i>=n?s:pt(i*a)}';
const prevPopover = 'const s={hd:1280,medium:1920,good:2560,high:3840}[o],c={hd:720,medium:1080}[o];if(void 0!==c&&c/Math.min(n,i)<s/Math.max(n,i))return n>=i?{width:Math.min(s,pt(c*n/i)),height:c}:{width:c,height:Math.min(s,pt(c*i/n))};const a=s/Math.max(n,i);return{width:n>=i?s:pt(n*a),height:i>=n?s:pt(i*a)}';
const v3Popover = 'const s={hd:1280,medium:1920,good:2560,high:3840}[o],c={hd:720,medium:1080}[o];if(void 0!==c&&c/Math.min(n,i)<s/Math.max(n,i))return n>=i?{width:Math.min(s,tsRoundEven(c*n/i)),height:c}:{width:c,height:Math.min(s,tsRoundEven(c*i/n))};const a=s/Math.max(n,i);return{width:n>=i?s:tsRoundEven(n*a),height:i>=n?s:tsRoundEven(i*a)}';
popover = replaceOnce(
	popover,
	'function pt(e){return Math.max(2,2*Math.floor(e/2))}',
	'function pt(e){return Math.max(2,2*Math.floor(e/2))}function tsRoundEven(e){return Math.max(2,2*Math.round(e/2))}',
);
popover = replaceOnce(
	popover,
	'if(r/n>i){const e=n,t=pt(e*i);return{width:Math.min(t,r),height:e}}const s=r,a=pt(s/i);return{width:s,height:Math.min(a,n)}}',
	'if(r/n>i){const e=n,t=tsRoundEven(e*i);return{width:Math.min(t,r),height:e}}const s=r,a=tsRoundEven(s/i);return{width:s,height:Math.min(a,n)}}',
);
if (popover.includes(v3Popover)) {
	// Already synced.
} else if (popover.includes(prevPopover)) {
	popover = replaceOnce(popover, prevPopover, v3Popover);
} else {
	popover = replaceOnce(popover, oldPopover, v3Popover);
}
// Add/upgrade clip-timeline audio-only AAC MP4 helper for SurfacePlan v2/v3 exports.
const oldFinalizationHelper = 'return this.renderToWavBlobChunked(h)}async renderClipTimelineAudioToMuxer(e,t,r,n,o){const a=await this.prepareOfflineRender(e,[],[],[],[],void 0,n,t,o);if(this.cancelled)throw new Error("Export cancelled");await this.renderAndEncodeChunked(a,r)}}class AudioOnlyStreamMuxer{';
const v3FinalizationHelper = 'return this.renderToWavBlobChunked(h)}async renderClipTimelineAudioToMuxer(e,t,r,n,o,s){const fb=s?.sourceAudioFallbackPaths?s.sourceAudioFallbackPaths.filter(p=>"string"==typeof p&&p.trim().length>0):[],a=await this.prepareOfflineRender(e,s?.trimRegions??[],s?.speedRegions??[],s?.audioRegions??[],fb,s?.sourceAudioFallbackStartDelayMsByPath,n,t,o);if(this.cancelled)throw new Error("Export cancelled");await this.renderAndEncodeChunked(a,r)}}class AudioOnlyStreamMuxer{';
const baseFinalizationHelper = 'return this.renderToWavBlobChunked(h)}}const L=';
if (finalization.includes(v3FinalizationHelper)) {
	// Already synced.
} else if (finalization.includes(oldFinalizationHelper)) {
	finalization = replaceOnce(finalization, oldFinalizationHelper, v3FinalizationHelper);
} else {
	finalization = replaceOnce(
		finalization,
		baseFinalizationHelper,
		v3FinalizationHelper + 'output=null;audioSource=null;wroteAudio=!1;streamSink=null;async initialize(){const e=await window.electronAPI.openExportStream({extension:"mp4"});if(!e.success||!e.streamId||!e.tempPath)throw new Error(e.error||"Failed to open audio export stream");this.streamSink={streamId:e.streamId,tempPath:e.tempPath};const t=e.streamId,r=new WritableStream({async write(e){if("write"!==e.type)return;const r=await window.electronAPI.writeExportStreamChunk(t,e.position,e.data);if(!r.success)throw new Error(r.error||"Failed to write audio export chunk")}});this.output=new P({format:new x({fastStart:!1}),target:new E(r,{chunked:!0,chunkSize:2097152})}),this.audioSource=new T("aac"),this.output.addAudioTrack(this.audioSource),await this.output.start()}async addAudioChunk(e,t){if(!this.audioSource)throw new Error("Audio muxer not initialized");await this.audioSource.add(v.fromEncodedChunk(e),t),this.wroteAudio=!0}async finalize(){if(!this.output)throw new Error("Audio muxer not initialized");if(!this.wroteAudio)throw new Error("No audio was encoded for the trimmed timeline.");await this.output.finalize();const e=this.streamSink;if(!e)throw new Error("Audio stream closed before finalization");this.streamSink=null;return(await Y(e.streamId)).tempPath}async abortStream(){if(this.streamSink)try{await Y(this.streamSink.streamId,{abort:!0})}catch{}finally{this.streamSink=null}}destroy(){this.output=null,this.audioSource=null,this.streamSink&&this.abortStream()}}const L=',
	);
}
finalization = replaceOnce(
	finalization,
	'export{$ as A,L as E,K as I,_ as V,G as a,q as b,H as c,z as d,Z as e,V as n,F as r,ee as w};',
	'export{$ as A,AudioOnlyStreamMuxer as M,L as E,K as I,_ as V,G as a,q as b,H as c,z as d,Z as e,V as n,F as r,ee as w};',
);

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
exporter = replaceOnce(
	exporter,
	'import{A as Se,r as xe,E as ye,a as ke,c as Me,b as Fe,d as Ce,n as Ee,V as Re,I as Pe,w as Te,e as Be}from"./finalizationTimeout-CaSNp3C9.js";',
	'import{A as Se,M as tsAudioOnlyMuxer,r as xe,E as ye,a as ke,c as Me,b as Fe,d as Ce,n as Ee,V as Re,I as Pe,w as Te,e as Be}from"./finalizationTimeout-CaSNp3C9.js";',
);
const at = 'const t="none"!==g.audioMode;if(e.browser.muxer=new Re(';
const patchedAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(e.browser.muxer=new Re(';
const oldDeferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await t.initializeEncoder();if(e.browser.muxer=new Re(';
const deferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await surfaceExportHooks.initializeEncoder();if(e.browser.muxer=new Re(';
const v2DeferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci,async()=>{const am=new tsAudioOnlyMuxer,ap=new Se(h.embeddedAudioDelaySec);e.browser.audioProcessor=ap;let ok=!1;try{await am.initialize(),await ap.renderClipTimelineAudioToMuxer(e.config.videoUrl,e.config.clipRegions??[],am,e.config.sourceAudioTrackSettings,e.config.sourceAudioTrackSettingsByClip);const p=await am.finalize();return ok=!0,p}finally{e.browser.audioProcessor===ap&&(e.browser.audioProcessor=null),ok||await am.abortStream(),am.destroy()}});if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await surfaceExportHooks.initializeEncoder();if(e.browser.muxer=new Re(';
const v3DeferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci,async()=>{const am=new tsAudioOnlyMuxer,ap=new Se(h.embeddedAudioDelaySec);e.browser.audioProcessor=ap;let ok=!1;try{await am.initialize(),await ap.renderClipTimelineAudioToMuxer(e.config.videoUrl,e.config.clipRegions,am,e.config.sourceAudioTrackSettings,e.config.sourceAudioTrackSettingsByClip,{trimRegions:e.config.trimRegions,speedRegions:e.config.speedRegions,audioRegions:e.config.audioRegions,sourceAudioFallbackPaths:e.config.sourceAudioFallbackPaths,sourceAudioFallbackStartDelayMsByPath:e.config.sourceAudioFallbackStartDelayMsByPath});const p=await am.finalize();return ok=!0,p}finally{e.browser.audioProcessor===ap&&(e.browser.audioProcessor=null),ok||await am.abortStream(),am.destroy()}});if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await surfaceExportHooks.initializeEncoder();if(e.browser.muxer=new Re(';
if (exporter.includes(v3DeferredAt)) {
	// Already synced.
} else if (exporter.includes(v2DeferredAt)) {
	exporter = replaceOnce(exporter, v2DeferredAt, v3DeferredAt);
} else if (exporter.includes(deferredAt)) {
	exporter = replaceOnce(exporter, deferredAt, v3DeferredAt);
} else if (exporter.includes(oldDeferredAt)) {
	exporter = replaceOnce(exporter, oldDeferredAt, v3DeferredAt);
} else if (exporter.includes(at)) exporter = replaceOnce(exporter, at, v3DeferredAt);
else exporter = replaceOnce(exporter, patchedAt, v3DeferredAt);

// Android export compatibility: the native surface exporter ranks its own
// MediaCodec encoders (hardware -> profile/mode/bitrate -> software), so a
// WebCodecs probe must not veto requested settings when the host exists.
// On the WebCodecs-only Android path, try lower frame rates (60 -> 30 -> 24)
// and accept a capped size instead of failing; full requested size at a lower
// rate wins, otherwise the largest picture (ties toward higher fps).
editor = replaceOnce(
	editor,
	'const g=await async function(e){',
	'const tsProbe=async function(e){',
);
editor = replaceOnce(
	editor,
	'}({width:f.width,height:f.height,frameRate:e,codec:dN,encodingMode:d,getBitrate:(n,a)=>Dy({width:n,height:a,frameRate:e,quality:t,encodingMode:d})});if(!g.encoderPath)throw new Error(Jt("notifications.encodingUnsupported","Video encoding not supported on this system. Tried codec {{codec}} at {{fps}} FPS up to {{width}}x{{height}}.",{codec:dN,fps:e,width:f.width,height:f.height}));',
	'};const tsCall=tsRate=>tsProbe({width:f.width,height:f.height,frameRate:tsRate,codec:dN,encodingMode:d,getBitrate:(n,a)=>Dy({width:n,height:a,frameRate:tsRate,quality:t,encodingMode:d})});const tsUnsupported=()=>new Error(Jt("notifications.encodingUnsupported","Video encoding not supported on this system. Tried codec {{codec}} at {{fps}} FPS up to {{width}}x{{height}}.",{codec:dN,fps:e,width:f.width,height:f.height}));if(p){if("function"==typeof window.__tapswoopHost?.startSurfaceExport)return{...f,capped:!1,encoderPath:null,frameRate:e};const tsRates=e>30?[e,30,24]:e>24?[e,24]:[e],tsResults=[];for(const tsRate of tsRates){try{const tsP=await tsCall(tsRate);if(tsP.encoderPath){if(!tsP.capped)return{...tsP,frameRate:tsRate};tsResults.push({...tsP,frameRate:tsRate})}}catch{}}if(!tsResults.length)throw tsUnsupported();let tsBest=tsResults[0];for(const tsCand of tsResults){const tsA=tsCand.width*tsCand.height,tsB=tsBest.width*tsBest.height;(tsA>tsB||tsA===tsB&&tsCand.frameRate>tsBest.frameRate)&&(tsBest=tsCand)}return tsBest}const g=await tsCall(e);if(!g.encoderPath)throw tsUnsupported();',
);
// Use the effective (possibly downgraded) frame rate for bitrate, config,
// diagnostics and saved metadata; notify when Android adjusted the settings.
const tsRateConst = 'if(i())return{exit:!0};const{width:ee,height:te}=q,tsRate=q.frameRate??O,ne=$?fy({width:ee,height:te,frameRate:tsRate}):Dy({width:ee,height:te,frameRate:tsRate,quality:H,encodingMode:_});o.record("configured",{width:ee,height:te,frameRate:tsRate,';
const tsRateLet = 'if(i())return{exit:!0};let{width:ee,height:te}=q,tsRate=q.frameRate??O,ne=$?fy({width:ee,height:te,frameRate:tsRate}):Dy({width:ee,height:te,frameRate:tsRate,quality:H,encodingMode:_});o.record("configured",{width:ee,height:te,frameRate:tsRate,';
if (editor.includes(tsRateLet)) {
	// Already synced (mutable width/height/frameRate/bitrate for device fallback).
} else if (editor.includes(tsRateConst)) {
	editor = replaceOnce(editor, tsRateConst, tsRateLet);
} else {
	editor = replaceOnce(
		editor,
		'if(i())return{exit:!0};const{width:ee,height:te}=q,ne=$?fy({width:ee,height:te,frameRate:O}):Dy({width:ee,height:te,frameRate:O,quality:H,encodingMode:_});o.record("configured",{width:ee,height:te,frameRate:O,',
		tsRateLet,
	);
}
editor = replaceOnce(
	editor,
	'const ae=b.defaultSourceAudioTrackSettings,re=Boolean("TapSwoop");let ie=-1/0;const oe={videoUrl:f,width:ee,height:te,frameRate:O,',
	'const ae=b.defaultSourceAudioTrackSettings,re=Boolean("TapSwoop");re&&!$&&(q.capped||tsRate!==O)&&Ae.info(Jt("notifications.exportAdjusted","Exporting at {{width}}x{{height}}, {{fps}} fps (adjusted for this device).",{width:ee,height:te,fps:tsRate}));let ie=-1/0;const oe={videoUrl:f,width:ee,height:te,frameRate:tsRate,',
);
editor = replaceOnce(
	editor,
	'wr("export_started",{width:ee,height:te,frame_rate:O,encoding_mode:String(_||""),pipeline_model:String(Y||"")});',
	'wr("export_started",{width:ee,height:te,frame_rate:tsRate,encoding_mode:String(_||""),pipeline_model:String(Y||"")});',
);
editor = replaceOnce(
	editor,
	'pipeline_model:String(le||""),recovery:String(ce?.route||""),width:ee,height:te,frame_rate:O,encoding_mode:String(_||""),duration_sec:Number(se?.metrics?.effectiveDurationSec)||0,elapsed_ms:de||0});',
	'pipeline_model:String(le||""),recovery:String(ce?.route||""),width:ee,height:te,frame_rate:tsRate,encoding_mode:String(_||""),duration_sec:Number(se?.metrics?.effectiveDurationSec)||0,elapsed_ms:de||0});',
);
editor = replaceOnce(
	editor,
	'captionSidecar:s,exportMeta:{width:ee,height:te,frame_rate:O,encoding_mode:String(_||""),pipeline_model:String(le||""),elapsed_ms:de||0,',
	'captionSidecar:s,exportMeta:{width:ee,height:te,frame_rate:tsRate,encoding_mode:String(_||""),pipeline_model:String(le||""),elapsed_ms:de||0,',
);
// Log project_saved only for explicit user saves and project creation. Silent
// autosave ticks every 300 ms while dirty, so passing manual=false here keeps
// the GA4 event count from being inflated by automatic saves.
editor = replaceOnce(
	editor,
	"const g=m?await window.electronAPI.saveProjectFile(c,d,m,p):await window.electronAPI.createProjectFile(c,p);",
	"const g=m?await window.electronAPI.saveProjectFile(c,d,m,p,t?.manual===!0):await window.electronAPI.createProjectFile(c,p);",
);
editor = replaceOnce(
	editor,
	"Y=e.useCallback(()=>G(!1),[G])",
	"Y=e.useCallback(()=>G(!1,{manual:!0}),[G])",
);
// A forceSoftwareEncoding recovery disables the Android surface exporter and
// asks WebCodecs for a software H.264 encoder that most Android WebViews do
// not ship. Skip that dead end when the surface host exists; the device
// fallback retry below lowers frame rate/size/bitrate instead.
editor = replaceOnce(
	editor,
	'if("encoder"===e.failureStage&&"webcodecs"===e.metrics?.encodeBackend){const n=e.metrics.diagnostics?.encoder;if("webcodecs"===n?.api?"prefer-hardware"===n.hardwareAcceleration:e.metrics.encoderName?.includes("/prefer-hardware/"))return{route:"software",initialError:e.error??t}}return null}',
	'if("encoder"===e.failureStage&&"webcodecs"===e.metrics?.encodeBackend){const n=e.metrics.diagnostics?.encoder;if("webcodecs"===n?.api?"prefer-hardware"===n.hardwareAcceleration:e.metrics.encoderName?.includes("/prefer-hardware/"))return Boolean("TapSwoop")&&"function"==typeof globalThis.__tapswoopHost?.startSurfaceExport?null:{route:"software",initialError:e.error??t}}return null}',
);
// One Android-only downgraded retry (60 -> 30 fps, HD tier, Balanced) after an
// encoder/init failure, so budget phones export at reduced settings instead of
// failing. Effective dimensions/fps/bitrate feed later metadata and events.
editor = replaceOnce(
	editor,
	'const{result:se,pipelineModel:le,recovery:ce}=await($?UN:KN)({pipelineModel:Y,config:{...oe,backendPreference:J},isCancelled:i,setActiveExporter:e=>{G.current=e},onAttemptResult:(e,t)=>{o.record("pipeline-attempt",{route:e,success:t.success}),o.result(t)},onRecovery:e=>{o.record("recovery-started",{route:e.route,initialError:e.initialError}),V(e=>e&&{...e,phase:"preparing"})},discardTempFile:e=>h({fileName:"export.mp4",tempFilePath:e})});',
	'const tsNoRetry=/\\b(cancelled|canceled|AbortError|SecurityError|IndexSizeError|ENOENT|ENOSPC|EACCES)\\b|permission denied|not allowed|not found|failed to fetch|failed to load|invalid (?:input|dimension|crop|configuration)|tainted|redact|empty source frame|canvas is unavailable|failed to (?:get|create).*context|seek(?:ing)? (?:failed|timed out)|\\[VIDEO_/i,tsEncFail=/encoding not supported|video encoding|encoder|configure|not supported|stall|no progress|timed out/i,tsRetryable=r=>{if(r.success||!r.error||tsNoRetry.test(r.error)||"renderer"===r.failureStage)return!1;if("encoder"===r.failureStage)return!0;return(r.metrics?.frameCount??0)<=2&&tsEncFail.test(r.error)},tsDowngrade=(w,h,fps,mode)=>{const hd=Ki(w,h,"hd"),useHd=hd.width*hd.height<w*h,nw=useHd?hd.width:w,nh=useHd?hd.height:h,nf=fps>30?30:fps,nm="quality"===mode?"balanced":mode;return nw===w&&nh===h&&nf===fps&&nm===mode?null:{width:nw,height:nh,frameRate:nf,encodingMode:nm}},tsRun=cfg=>($?UN:KN)({pipelineModel:Y,config:{...cfg,backendPreference:J},isCancelled:i,setActiveExporter:e=>{G.current=e},onAttemptResult:(e,t)=>{o.record("pipeline-attempt",{route:e,success:t.success}),o.result(t)},onRecovery:e=>{o.record("recovery-started",{route:e.route,initialError:e.initialError}),V(e=>e&&{...e,phase:"preparing"})},discardTempFile:e=>h({fileName:"export.mp4",tempFilePath:e})});let{result:se,pipelineModel:le,recovery:ce}=await tsRun(oe);if(re&&!$&&!i()&&tsRetryable(se)){const tsD=tsDowngrade(ee,te,tsRate,_);if(tsD){const tsB=Dy({width:tsD.width,height:tsD.height,frameRate:tsD.frameRate,quality:H,encodingMode:tsD.encodingMode}),tsE=se.error??"Unknown export failure";o.record("android-downgrade",{width:tsD.width,height:tsD.height,frameRate:tsD.frameRate,encodingMode:tsD.encodingMode,bitrate:tsB,error:String(tsE).slice(0,300)}),Ae.info(Jt("notifications.exportAdjusted","Exporting at {{width}}x{{height}}, {{fps}} fps (adjusted for this device).",{width:tsD.width,height:tsD.height,fps:tsD.frameRate})),V(e=>e&&{...e,phase:"preparing"});const tsR=await tsRun({...oe,width:tsD.width,height:tsD.height,frameRate:tsD.frameRate,bitrate:tsB,encodingMode:tsD.encodingMode,preferredEncoderPath:null});se=tsR.result,le=tsR.pipelineModel,ce=tsR.recovery,ee=tsD.width,te=tsD.height,tsRate=tsD.frameRate,ne=tsB,se.success||(se={...se,error:`${tsE}\\n\\nRetry at ${tsD.width}x${tsD.height}, ${tsD.frameRate} fps failed:\\n${se.error??"Unknown export failure"}`})}}',
);

const compiled = buildSync({
	entryPoints: [fileURLToPath(new URL("src/lib/exporter/androidSurfaceExport.ts", upstream))],
	write: false, bundle: true, format: "esm", minify: true, target: "chrome130", metafile: true,
});
assert.equal(Object.keys(compiled.metafile.inputs).length, 1, "Unexpected runtime dependency");
for (const [path, code] of [[editorPath, editor], [editorCssPath, editorCss], [windowCssPath, windowCss], [popoverPath, popover], [finalizationPath, finalization], [exporterPath, exporter], [recorderPath, recorder],
	[new URL("androidSurfaceExport.js", assets), compiled.outputFiles[0].text]]) {
	if (check) assert(read(path) === code, "Stale exporter " + path);
	else writeFileSync(path, code);
}
