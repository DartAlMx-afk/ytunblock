import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const dir = path.dirname(fileURLToPath(import.meta.url));

const ICONS = {
  back: '<path d="M19 12H5M12 19l-7-7 7-7"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="M21 21l-4.3-4.3"/>',
  cast: '<path d="M2 16.1A5 5 0 0 1 5.9 20M2 12.05A9 9 0 0 1 9.95 20M2 8V6a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-6"/><circle cx="2" cy="20" r="1" fill="currentColor" stroke="none"/>',
  home: '<path d="M3 10.5 12 3l9 7.5V21H3z"/><path d="M9 21v-7h6v7"/>',
  shorts: '<rect x="3" y="5" width="18" height="14" rx="4"/><path d="m10 9 5 3-5 3z" fill="currentColor" stroke="none"/>',
  subs: '<rect x="3" y="6" width="18" height="13" rx="3"/><path d="m10 9.5 4.5 3-4.5 3z" fill="currentColor" stroke="none"/><path d="M7 3.5h10"/>',
  headphones: '<path d="M4 14v-2a8 8 0 0 1 16 0v2"/><rect x="3" y="14" width="4" height="6" rx="1.5"/><rect x="17" y="14" width="4" height="6" rx="1.5"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  download: '<path d="M12 3v12m0 0 4.5-4.5M12 15l-4.5-4.5M4 20h16"/>',
  gear: '<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.7 1.7 0 0 0 .34 1.87l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.7 1.7 0 0 0-1.87-.34 1.7 1.7 0 0 0-1.03 1.56V21a2 2 0 1 1-4 0v-.09a1.7 1.7 0 0 0-1.1-1.56 1.7 1.7 0 0 0-1.87.34l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06A1.7 1.7 0 0 0 4.6 15a1.7 1.7 0 0 0-1.56-1.03H3a2 2 0 1 1 0-4h.09A1.7 1.7 0 0 0 4.65 8.9a1.7 1.7 0 0 0-.34-1.87l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06A1.7 1.7 0 0 0 9 4.6a1.7 1.7 0 0 0 1.03-1.56V3a2 2 0 1 1 4 0v.09A1.7 1.7 0 0 0 15.1 4.65a1.7 1.7 0 0 0 1.87-.34l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06A1.7 1.7 0 0 0 19.4 9c.14.36.4.66.73.85.26.15.56.23.87.23H21a2 2 0 1 1 0 4h-.09a1.7 1.7 0 0 0-1.51 1z"/>',
  trash: '<path d="M3 6h18M8 6V4h8v2M6 6l1 14h10l1-14M10 11v5M14 11v5"/>',
  play: '<path d="M7 4.5v15l12-7.5z" fill="currentColor" stroke="none"/>',
  pause: '<rect x="6" y="4.5" width="4" height="15" rx="1" fill="currentColor" stroke="none"/><rect x="14" y="4.5" width="4" height="15" rx="1" fill="currentColor" stroke="none"/>',
  x: '<path d="M6 6l12 12M18 6 6 18"/>',
  retry: '<path d="M3 12a9 9 0 1 0 3-6.7L3 8"/><path d="M3 3v5h5"/>',
  like: '<path d="M7 10v11H4V10zM7 10l4-7a2 2 0 0 1 3 1.8V9h4.2a2 2 0 0 1 2 2.4l-1.3 7A2 2 0 0 1 17 20H7"/>',
  share: '<path d="M4 12v7a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-7"/><path d="M12 16V3m0 0L7.5 7.5M12 3l4.5 4.5"/>',
  comment: '<path d="M21 12a8 8 0 0 1-8 8H5l-2 2V12a8 8 0 0 1 8-8h2a8 8 0 0 1 8 8z"/>',
  signal: '<path d="M4 20v-4M9 20v-8M14 20V8M19 20V4"/>',
  wifi: '<path d="M2.5 9a14 14 0 0 1 19 0M6 12.5a9 9 0 0 1 12 0M9.5 16a4 4 0 0 1 5 0"/><circle cx="12" cy="19.5" r="1" fill="currentColor" stroke="none"/>',
  battery: '<rect x="2" y="7" width="17" height="10" rx="2.5"/><path d="M22 10.5v3"/><rect x="4" y="9" width="12" height="6" rx="1" fill="currentColor" stroke="none"/>',
  bookmark: '<path d="M6 3h12v18l-6-4-6 4z"/>',
  bookmarkPlus: '<path d="M6 3h12v18l-6-4-6 4z"/><path d="M12 8v6M9 11h6"/>',
  clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3.5 2"/>',
  check: '<path d="m4.5 12.5 5 5 10-11"/>',
  volume: '<path d="M4 9v6h4l5 4V5L8 9z"/><path d="M16.5 8.5a5 5 0 0 1 0 7M19 6a8.5 8.5 0 0 1 0 12"/>',
};

function ic(name, size = 20, cls = '') {
  return `<svg class="ic ${cls}" width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">${ICONS[name] || ''}</svg>`;
}

const baseCss = `
*{box-sizing:border-box;-webkit-font-smoothing:antialiased}
html,body{margin:0;padding:0}
body{font-family:"Roboto","Segoe UI",Arial,sans-serif;background:#000;color:#F1F1F1}
.screen{width:390px;height:844px;position:relative;overflow:hidden;background:#0F0F0F;color:#F1F1F1;display:flex;flex-direction:column;user-select:none}
.ic{display:block;flex:none}
.status{height:36px;display:flex;align-items:center;justify-content:space-between;padding:0 22px 0 24px;font-size:13px;font-weight:600;letter-spacing:.2px;flex:none}
.status .right{display:flex;align-items:center;gap:7px}
.status .right svg{display:block}
.topbar{height:48px;display:flex;align-items:center;gap:6px;padding:0 10px;flex:none}
.iconbtn{width:40px;height:40px;display:flex;align-items:center;justify-content:center;border-radius:50%;color:#F1F1F1;flex:none}
.ytlogo{display:flex;align-items:center;gap:5px;font-size:19px;font-weight:700;letter-spacing:-.6px;margin-left:2px}
.ytlogo .mark{width:29px;height:20px;border-radius:6px;background:#FF0033;display:flex;align-items:center;justify-content:center}
.ytlogo .mark svg{color:#fff}
.topbar .spacer{flex:1}
.avatar{width:28px;height:28px;border-radius:50%;background:linear-gradient(135deg,#FF7A59,#FF0033);display:flex;align-items:center;justify-content:center;font-size:12px;font-weight:700;color:#fff;flex:none}

/* video art */
.video{width:390px;height:219px;position:relative;overflow:hidden;flex:none;background:#000}
.art{position:absolute;inset:0;overflow:hidden}
.art.a1{background:radial-gradient(120% 130% at 18% 15%,#FFB347 0%,transparent 45%),radial-gradient(110% 120% at 88% 20%,#FF4E7A 0%,transparent 50%),linear-gradient(140deg,#1D3B7A 0%,#0E1B3D 55%,#071021 100%)}
.art.a1 .sun{position:absolute;width:86px;height:86px;border-radius:50%;background:#FFE08A;left:238px;top:28px;box-shadow:0 0 60px rgba(255,224,138,.55)}
.art.a1 .hill1{position:absolute;width:460px;height:230px;border-radius:50%;background:linear-gradient(160deg,#2B6B6F,#143B4A);left:-70px;top:105px;transform:rotate(-7deg)}
.art.a1 .hill2{position:absolute;width:400px;height:220px;border-radius:50%;background:linear-gradient(160deg,#1B4D5C,#0A2433);left:150px;top:130px;transform:rotate(9deg)}
.art.a1 .bunny{position:absolute;left:74px;top:82px;width:74px;height:74px;border-radius:50%;background:#F7F2E8;box-shadow:inset -10px -8px 0 rgba(0,0,0,.08)}
.art.a1 .ear{position:absolute;width:16px;height:42px;border-radius:12px;background:#F7F2E8;top:-28px}
.art.a1 .ear.l{left:12px;transform:rotate(-12deg)}.art.a1 .ear.r{right:12px;transform:rotate(12deg)}
.art.a1 .eye{position:absolute;width:6px;height:8px;border-radius:50%;background:#1B1B1B;top:30px}.art.a1 .eye.l{left:22px}.art.a1 .eye.r{right:22px}
.art.a2{background:radial-gradient(120% 120% at 25% 20%,#FFD36E 0%,transparent 48%),radial-gradient(100% 100% at 85% 25%,#7CE0A3 0%,transparent 55%),linear-gradient(150deg,#2E6B4A 0%,#123B2C 60%,#071A14 100%)}
.art.a2 .trunk{position:absolute;left:186px;top:44px;width:54px;height:150px;border-radius:34px 34px 18px 18px;background:linear-gradient(120deg,#B7C4C9,#7E9199)}
.art.a2 .head{position:absolute;left:176px;top:34px;width:78px;height:78px;border-radius:50%;background:linear-gradient(120deg,#C9D5D9,#8FA3AB)}
.art.a2 .ear2{position:absolute;left:154px;top:42px;width:44px;height:56px;border-radius:50%;background:#7E9199}
.art.a2 .eye2{position:absolute;left:204px;top:60px;width:6px;height:7px;border-radius:50%;background:#10231C}
.art.a2 .ground{position:absolute;left:0;right:0;bottom:0;height:64px;background:linear-gradient(180deg,rgba(10,40,28,0),#0A2A1E)}
.art.a2 .leaf{position:absolute;width:110px;height:56px;border-radius:70% 10% 70% 10%;background:linear-gradient(140deg,#7CE0A3,#2E8B62);right:-16px;top:22px;transform:rotate(-14deg)}
.art.a3{background:radial-gradient(100% 100% at 20% 20%,#8B7CFF 0%,transparent 52%),radial-gradient(110% 110% at 86% 30%,#3ED6FF 0%,transparent 52%),linear-gradient(145deg,#221B4D 0%,#0F1B3D 58%,#071021 100%)}
.art.a3 .grid{position:absolute;inset:0;background-image:linear-gradient(rgba(255,255,255,.09) 1px,transparent 1px),linear-gradient(90deg,rgba(255,255,255,.09) 1px,transparent 1px);background-size:34px 34px;mask-image:linear-gradient(180deg,rgba(0,0,0,.85),rgba(0,0,0,.15))}
.art.a3 .node{position:absolute;border-radius:50%;background:#fff;box-shadow:0 0 0 6px rgba(255,255,255,.12),0 0 22px rgba(62,214,255,.75)}
.art.a3 .line{position:absolute;height:2px;background:linear-gradient(90deg,rgba(255,255,255,.7),rgba(255,255,255,.15));transform-origin:left center}
.art .centerplay{position:absolute;inset:0;display:flex;align-items:center;justify-content:center}
.art .centerplay .ring{width:56px;height:56px;border-radius:50%;background:rgba(0,0,0,.45);border:1px solid rgba(255,255,255,.35);display:flex;align-items:center;justify-content:center;backdrop-filter:blur(4px)}
.video .vbottom{position:absolute;left:0;right:0;bottom:0;padding:26px 12px 9px;background:linear-gradient(180deg,transparent,rgba(0,0,0,.78))}
.video .vbottom .bar{height:3px;border-radius:2px;background:rgba(255,255,255,.28);position:relative;margin-bottom:7px}
.video .vbottom .bar i{position:absolute;left:0;top:0;bottom:0;width:36%;border-radius:2px;background:#FF0033}
.video .vbottom .bar b{position:absolute;left:36%;top:-3px;width:9px;height:9px;margin-left:-4px;border-radius:50%;background:#FF0033}
.video .vbottom .vrow{display:flex;align-items:center;gap:10px;font-size:11.5px;font-weight:600;color:#fff}
.video .vbottom .vrow .sp{flex:1}
.video .vbottom .vrow .pbtn{display:inline-flex;align-items:center;gap:4px;height:24px;padding:0 8px;border-radius:12px;background:rgba(255,255,255,.16);border:1px solid rgba(255,255,255,.18);font-size:10.5px;font-weight:600;color:#fff;backdrop-filter:blur(4px)}

/* YT under video */
.vinfo{padding:12px 14px 0}
.vtitle{font-size:16px;line-height:1.3;font-weight:600;letter-spacing:-.1px}
.vmeta{font-size:12px;color:#AAAAAA;margin-top:5px}
.chips{display:flex;gap:8px;margin-top:12px;overflow:hidden}
.chip{height:32px;border-radius:16px;background:#272727;display:inline-flex;align-items:center;gap:6px;padding:0 11px;font-size:12px;font-weight:600;color:#F1F1F1;flex:none}
.chip .divider{width:1px;height:14px;background:rgba(255,255,255,.2);margin:0 2px}
.channel{display:flex;align-items:center;gap:10px;margin-top:14px;padding:0 14px}
.channel .cava{width:36px;height:36px;border-radius:50%;background:linear-gradient(135deg,#FFB347,#FF4E7A);flex:none}
.channel .cname{font-size:13.5px;font-weight:600}
.channel .csub{font-size:11px;color:#AAAAAA;margin-top:2px}
.channel .sub{margin-left:auto;height:32px;border-radius:16px;background:#F1F1F1;color:#0F0F0F;font-size:12px;font-weight:700;display:flex;align-items:center;padding:0 13px}
.dividerline{height:1px;background:rgba(255,255,255,.1);margin:14px 14px 0}
.comments{padding:12px 14px 0}
.comments .ct{font-size:13px;font-weight:600;display:flex;align-items:center;gap:6px}
.comments .ct span{color:#AAAAAA;font-weight:500;font-size:11px}
.comment{display:flex;gap:9px;margin-top:10px}
.comment .cav{width:24px;height:24px;border-radius:50%;background:#3E6BFF;flex:none}
.comment .txt{font-size:11.5px;color:#D6D6D6;line-height:1.35}
.comment .txt b{color:#8A8A8A;font-weight:500;font-size:10.5px;display:block;margin-bottom:1px}
.bottomnav{position:absolute;left:0;right:0;bottom:0;height:56px;background:#0F0F0F;border-top:1px solid rgba(255,255,255,.1);display:flex;align-items:center;justify-content:space-around;padding:0 6px 4px}
.navitem{display:flex;flex-direction:column;align-items:center;gap:3px;font-size:9.5px;color:#AAAAAA;width:66px;white-space:nowrap}
.navitem.active{color:#F1F1F1}
.navitem .plusnav{width:28px;height:28px;border-radius:50%;background:#F1F1F1;color:#0F0F0F;display:flex;align-items:center;justify-content:center}
.navitem .navava{width:24px;height:24px;border-radius:50%;background:linear-gradient(135deg,#FF7A59,#FF0033);display:flex;align-items:center;justify-content:center;font-size:10px;font-weight:700;color:#fff}

/* capsule */
.capsulerow{display:flex;justify-content:flex-end;margin-top:12px}
.capsule{height:44px;border-radius:22px;background:#1C1C1C;border:1px solid rgba(255,255,255,.12);box-shadow:0 4px 14px rgba(0,0,0,.35);display:inline-flex;align-items:center;overflow:hidden}
.capsule .cbtn{width:44px;height:44px;display:flex;align-items:center;justify-content:center;color:#F1F1F1;position:relative}
.capsule .cbtn + .cbtn::before{content:"";position:absolute;left:0;top:13px;bottom:13px;width:1px;background:rgba(255,255,255,.1)}
.capsule .cbtn.active{color:#fff}
.capsule .cbtn.active::after{content:"";position:absolute;bottom:5px;width:4px;height:4px;border-radius:50%;background:#FF0033}
.capsule.idle{width:44px;height:44px;border-radius:50%;justify-content:center}
.capsule.idle .mark{width:24px;height:24px;border-radius:8px;background:#FF0033;display:flex;align-items:center;justify-content:center;color:#fff}

/* sheet */
.scrim{position:absolute;inset:0;background:rgba(0,0,0,.62);z-index:6}
.sheet{position:absolute;left:0;right:0;bottom:0;background:#1F1F1F;border-radius:22px 22px 0 0;padding:9px 16px 18px;z-index:7;box-shadow:0 -16px 40px rgba(0,0,0,.5)}
.handle{width:38px;height:4px;border-radius:2px;background:#5A5A5A;margin:0 auto 12px}
.sheet .shead{display:flex;align-items:center;gap:8px;margin-bottom:12px}
.sheet .shead .brand{width:28px;height:28px;border-radius:9px;background:#FF0033;display:flex;align-items:center;justify-content:center;color:#fff}
.sheet .shead .stitle{font-size:16px;font-weight:700;letter-spacing:-.1px}
.sheet .shead .pill{margin-left:6px;height:24px;border-radius:12px;background:rgba(76,201,125,.14);color:#7EE2A8;font-size:10.5px;font-weight:600;display:flex;align-items:center;gap:5px;padding:0 8px}
.sheet .shead .pill i{width:6px;height:6px;border-radius:50%;background:#4CC97D;display:block}
.sheet .shead .xbtn{margin-left:auto;width:32px;height:32px;border-radius:50%;display:flex;align-items:center;justify-content:center;color:#AAAAAA}
.sgrid{display:grid;grid-template-columns:1fr 1fr;gap:8px}
.stile{background:#272727;border-radius:12px;padding:10px 12px;min-height:58px}
.stile .slabel{font-size:10.5px;color:#AAAAAA;margin-bottom:4px}
.stile .svalue{font-size:13px;font-weight:600;display:flex;align-items:center;gap:6px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.stile .svalue i{width:6px;height:6px;border-radius:50%;background:#4CC97D;display:block;flex:none}
.stile .svalue.dim{color:#C9C9C9;font-weight:500}
.sactions{display:flex;gap:10px;margin-top:12px}
.saction{flex:1;height:52px;border-radius:14px;background:#272727;border:1px solid rgba(255,255,255,.06);display:flex;align-items:center;gap:9px;padding:0 12px;font-size:13px;font-weight:600;color:#F1F1F1;position:relative}
.saction .badge{margin-left:auto;height:22px;min-width:22px;padding:0 6px;border-radius:11px;background:#3A3A3A;color:#F1F1F1;font-size:11px;font-weight:700;display:flex;align-items:center;justify-content:center}
.saction .badge.red{background:rgba(255,0,51,.18);color:#FF6B84}
.sheet .sclose{margin-top:12px;height:44px;border-radius:12px;display:flex;align-items:center;justify-content:center;font-size:13.5px;font-weight:600;color:#AAAAAA;background:transparent}

/* library */
.libtop{height:56px;display:flex;align-items:center;gap:4px;padding:0 8px 0 6px;flex:none}
.libtop .ltitle{font-size:19px;font-weight:700;letter-spacing:-.3px;margin-left:2px}
.libtop .count{font-size:12px;color:#AAAAAA;margin-left:4px;margin-top:3px;font-weight:500}
.libtop .right{margin-left:auto;display:flex;align-items:center;gap:2px}
.txtbtn{height:36px;border-radius:18px;display:flex;align-items:center;gap:5px;padding:0 10px;font-size:12px;font-weight:600;color:#AAAAAA}
.tabs{display:flex;gap:8px;padding:2px 16px 12px;flex:none}
.tab{height:36px;border-radius:18px;padding:0 14px;display:flex;align-items:center;gap:7px;font-size:13px;font-weight:600;background:#272727;color:#F1F1F1}
.tab .n{font-size:11px;font-weight:700;color:#AAAAAA}
.tab.active{background:#F1F1F1;color:#0F0F0F}
.tab.active .n{color:#606060}
.liblist{padding:0 16px;display:flex;flex-direction:column;gap:10px;overflow:hidden}
.card{background:#181818;border:1px solid rgba(255,255,255,.065);border-radius:14px;padding:10px;display:flex;gap:11px;flex:none}
.thumb{width:136px;height:78px;border-radius:10px;position:relative;overflow:hidden;flex:none;background:#222}
.thumb .dur{position:absolute;right:5px;bottom:5px;background:rgba(0,0,0,.82);color:#fff;font-size:10px;font-weight:600;padding:2px 5px;border-radius:4px;letter-spacing:.2px}
.thumb .art{position:absolute;inset:0;transform-origin:center}
.thumb .art .sun{transform:scale(.62);transform-origin:238px 28px}
.thumb .art .hill1{transform:translate(-50px,-60px) scale(.72) rotate(-7deg)}
.thumb .art .hill2{transform:translate(20px,-70px) scale(.7) rotate(9deg)}
.thumb .art .bunny{transform:translate(-20px,-24px) scale(.7)}
.thumb .art .trunk{transform:translate(-48px,-10px) scale(.7)}
.thumb .art .head{transform:translate(-48px,-8px) scale(.7)}
.thumb .art .ear2{transform:translate(-48px,-8px) scale(.7)}
.thumb .art .eye2{transform:translate(-48px,-8px) scale(.7)}
.thumb .art .leaf{transform:translate(-8px,-4px) scale(.65)}
.thumb .art .grid{background-size:24px 24px}
.cbody{flex:1;min-width:0;display:flex;flex-direction:column}
.ctitle{font-size:13.5px;font-weight:600;line-height:1.28;letter-spacing:-.05px;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.cmeta{font-size:11px;color:#AAAAAA;margin-top:4px;display:flex;align-items:center;gap:5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.cmeta .dot{width:3px;height:3px;border-radius:50%;background:#777;flex:none}
.cmeta.ok{color:#7EE2A8}
.cmeta.err{color:#FF7A8E}
.cmeta .statusdot{width:6px;height:6px;border-radius:50%;background:currentColor;flex:none}
.crow{display:flex;align-items:center;gap:6px;margin-top:auto;padding-top:7px}
.pillbtn{height:28px;border-radius:9px;padding:0 9px;display:inline-flex;align-items:center;gap:5px;font-size:11px;font-weight:600;background:#272727;color:#F1F1F1;flex:none}
.pillbtn.light{background:#F1F1F1;color:#0F0F0F}
.pillbtn.ghost{background:transparent;color:#AAAAAA;padding:0 7px}
.cicon{width:28px;height:28px;border-radius:9px;display:flex;align-items:center;justify-content:center;background:#272727;color:#C9C9C9;flex:none}
.cicon.danger{background:transparent;color:#8F8F8F}
.cicon.right{margin-left:auto}
.progress{height:3px;border-radius:2px;background:#3A3A3A;margin-top:7px;overflow:hidden}
.progress i{display:block;height:100%;border-radius:2px;background:#FF0033}
.progress.done i{background:#4CC97D}
.cpct{font-size:11px;color:#C9C9C9;font-weight:600;margin-left:auto}
.empty{margin:24px 16px 0;border:1px dashed rgba(255,255,255,.16);border-radius:16px;padding:22px 18px;display:flex;align-items:center;gap:12px;background:rgba(255,255,255,.02)}
.empty .eic{width:40px;height:40px;border-radius:12px;background:#272727;display:flex;align-items:center;justify-content:center;color:#AAAAAA;flex:none}
.empty .et{font-size:13px;font-weight:600}
.empty .es{font-size:11px;color:#AAAAAA;margin-top:3px}

/* player */
.player-top{height:56px;display:flex;align-items:center;gap:4px;padding:0 10px 0 6px;flex:none}
.player-top .ptitle{font-size:15px;font-weight:600;margin-left:2px;flex:1;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.player-top .close{font-size:12.5px;font-weight:600;color:#AAAAAA;padding:0 8px;height:36px;display:flex;align-items:center}
.pvideo{width:390px;height:219px;position:relative;overflow:hidden;background:#000;flex:none}
.pvideo .poverlay{position:absolute;inset:0;display:flex;align-items:center;justify-content:center}
.pvideo .poverlay .ring{width:64px;height:64px;border-radius:50%;background:rgba(0,0,0,.45);border:1px solid rgba(255,255,255,.4);display:flex;align-items:center;justify-content:center;backdrop-filter:blur(4px)}
.pinfo{padding:16px 18px 0}
.pinfo .pt{font-size:19px;font-weight:700;letter-spacing:-.2px;line-height:1.25}
.pinfo .pm{font-size:12px;color:#AAAAAA;margin-top:6px;display:flex;align-items:center;gap:7px}
.pinfo .tag{height:22px;border-radius:11px;background:rgba(76,201,125,.14);color:#7EE2A8;font-size:10.5px;font-weight:600;display:inline-flex;align-items:center;gap:5px;padding:0 8px}
.pinfo .tag i{width:5px;height:5px;border-radius:50%;background:#4CC97D;display:block}
.pcontrols{margin:18px 16px 0;background:#181818;border:1px solid rgba(255,255,255,.065);border-radius:18px;padding:16px 16px 14px}
.pcontrols .prow{display:flex;align-items:center;gap:13px}
.playbig{width:52px;height:52px;border-radius:50%;background:#F1F1F1;color:#0F0F0F;display:flex;align-items:center;justify-content:center;flex:none}
.pseek{flex:1;min-width:0}
.ptrack{height:4px;border-radius:2px;background:#3A3A3A;position:relative}
.ptrack i{position:absolute;left:0;top:0;bottom:0;width:47%;border-radius:2px;background:#FF0033}
.ptrack b{position:absolute;left:47%;top:50%;width:14px;height:14px;border-radius:50%;background:#FF0033;transform:translate(-50%,-50%);box-shadow:0 0 0 3px rgba(255,0,51,.2)}
.ptimes{display:flex;justify-content:space-between;font-size:11px;color:#AAAAAA;margin-top:8px;font-weight:500}
.pcontrols .prow2{display:flex;align-items:center;justify-content:space-between;margin-top:12px;padding-top:12px;border-top:1px solid rgba(255,255,255,.07);font-size:11.5px;color:#AAAAAA}
.pcontrols .prow2 .vol{display:flex;align-items:center;gap:7px}
.pcontrols .prow2 .pillbtn{height:28px;border-radius:9px;padding:0 10px;font-size:11px;background:#272727;color:#F1F1F1;display:inline-flex;align-items:center;gap:5px}
.pback{margin:18px auto 0;height:38px;border-radius:19px;padding:0 16px;display:flex;align-items:center;gap:7px;font-size:12px;font-weight:600;color:#AAAAAA;border:1px solid rgba(255,255,255,.12);background:transparent}
.pnote{margin:12px 18px 0;font-size:10.5px;color:#777;text-align:center}
`;

function statusBar() {
  return `<div class="status"><span>9:41</span><div class="right">
    ${ic('signal', 15)}${ic('wifi', 15)}<svg width="24" height="14" viewBox="0 0 26 14" fill="none"><rect x="0.7" y="1.2" width="21" height="11.6" rx="3" stroke="#F1F1F1" stroke-width="1.2"/><rect x="2.7" y="3.2" width="15.5" height="7.6" rx="1.4" fill="#F1F1F1"/><rect x="23.2" y="4.7" width="2.1" height="4.6" rx="1" fill="#F1F1F1"/></svg>
  </div></div>`;
}

function ytTopBar() {
  return `<div class="topbar">${ic('back', 24)}<div class="ytlogo"><span class="mark">${ic('play', 13)}</span>YouTube</div><div class="iconbtn" style="margin-left:2px">${ic('gear', 20)}</div><div class="spacer"></div>${ic('search', 22)}${ic('cast', 21)}<div class="avatar">A</div></div>`;
}

function art(kind, cls = '') {
  if (kind === 'a1') return `<div class="art a1 ${cls}"><div class="sun"></div><div class="hill2"></div><div class="hill1"></div><div class="bunny"><div class="ear l"></div><div class="ear r"></div><div class="eye l"></div><div class="eye r"></div></div></div>`;
  if (kind === 'a2') return `<div class="art a2 ${cls}"><div class="leaf"></div><div class="ground"></div><div class="ear2"></div><div class="trunk"></div><div class="head"><div class="eye2"></div></div></div>`;
  return `<div class="art a3 ${cls}"><div class="grid"></div><div class="line" style="left:58px;top:72px;width:118px;transform:rotate(17deg)"></div><div class="line" style="left:160px;top:110px;width:100px;transform:rotate(-24deg)"></div><div class="line" style="left:240px;top:58px;width:86px;transform:rotate(38deg)"></div><div class="node" style="left:50px;top:63px;width:14px;height:14px;background:#8B7CFF"></div><div class="node" style="left:168px;top:102px;width:12px;height:12px"></div><div class="node" style="left:254px;top:43px;width:10px;height:10px;background:#3ED6FF"></div></div>`;
}

function youtubeBg() {
  return `${statusBar()}${ytTopBar()}
  <div class="video">${art('a1')}
    <div class="vbottom"><div class="bar"><i></i><b></b></div><div class="vrow">${ic('pause', 17)}<span>1:23 / 9:56</span><div class="sp"></div><div class="pbtn">${ic('headphones', 14)}<span>Фон</span></div>${ic('cast', 17)}</div></div>
  </div>
  <div class="vinfo"><div class="vtitle">Big Buck Bunny — 4K 60fps</div><div class="vmeta">Blender · 1,2 млн просмотров · 6 лет назад</div>
    <div class="chips"><div class="chip">${ic('like', 16)}<span>12 тыс.</span><span class="divider"></span>${ic('like', 16, 'flip')}</div><div class="chip">${ic('share', 15)}<span>Поделиться</span></div><div class="chip">${ic('bookmark', 15)}<span>Сохранить</span></div></div>
  </div>
  <div class="channel"><div class="cava"></div><div><div class="cname">Blender</div><div class="csub">1,2 млн подписчиков</div></div><div class="sub">Подписаться</div></div>
  <div class="dividerline"></div>
  <div class="comments"><div class="ct">Комментарии <span>2,4 тыс.</span></div><div class="comment"><div class="cav"></div><div class="txt"><b>@viewer</b>Отличная картинка, звук не прерывается.</div></div></div>`;
}

function youtubeNav() {
  return `<div class="bottomnav"><div class="navitem active">${ic('home', 22)}<span>Главная</span></div><div class="navitem">${ic('bookmark', 22)}<span>Отложенные</span></div><div class="navitem">${ic('download', 22)}<span>Загрузки</span></div><div class="navitem">${ic('subs', 22)}<span>Подписки</span></div><div class="navitem"><div class="navava">A</div><span>Вы</span></div></div>`;
}

function capsule() {
  return `<div class="capsule">
    <div class="cbtn active">${ic('headphones', 20)}</div>
    <div class="cbtn">${ic('bookmarkPlus', 20)}</div>
    <div class="cbtn">${ic('download', 20)}</div>
    <div class="cbtn">${ic('gear', 20)}</div>
  </div>`;
}

function screenYouTube() {
  return `<div class="screen s1">${youtubeBg()}${youtubeNav()}</div>`;
}

function screenSheet() {
  return `<div class="screen s2">${youtubeBg()}${youtubeNav()}
    <div class="scrim"></div>
    <div class="sheet">
      <div class="handle"></div>
      <div class="shead"><div class="brand">${ic('play', 14)}</div><div class="stitle">YtUnblock</div><div class="pill"><i></i>Обход активен</div><div class="xbtn">${ic('x', 20)}</div></div>
      <div class="sgrid">
        <div class="stile"><div class="slabel">Обход</div><div class="svalue"><i></i>IOS Producer</div></div>
        <div class="stile"><div class="slabel">Порт</div><div class="svalue">1082</div></div>
        <div class="stile"><div class="slabel">Аккаунт</div><div class="svalue dim">Гость</div></div>
        <div class="stile"><div class="slabel">Фон</div><div class="svalue dim">Выключен</div></div>
      </div>
      <div class="sactions">
        <div class="saction">${ic('bookmark', 19)}<span>Отложенные</span><span class="badge">3</span></div>
        <div class="saction">${ic('download', 19)}<span>Загрузки</span><span class="badge red">1/2</span></div>
      </div>
      <div class="sclose">Закрыть</div>
    </div>
  </div>`;
}

function thumb(kind, dur) {
  return `<div class="thumb">${art(kind)}<div class="dur">${dur}</div></div>`;
}

function libHeader(title, count, action) {
  return `<div class="libtop">${ic('back', 24)}<div class="ltitle">${title}</div>${count ? `<div class="count">${count}</div>` : ''}<div class="right">${action || ''}</div></div>`;
}

function libTabs(active, defCount, dlCount) {
  return `<div class="tabs"><div class="tab ${active === 'def' ? 'active' : ''}">${ic('bookmark', 16)}<span>Отложенные</span><span class="n">${defCount}</span></div><div class="tab ${active === 'dl' ? 'active' : ''}">${ic('download', 16)}<span>Загрузки</span><span class="n">${dlCount}</span></div></div>`;
}

function screenDeferred() {
  return `<div class="screen s3">${statusBar()}
    ${libHeader('Отложенные', '3', `<div class="txtbtn">${ic('trash', 16)}<span>Очистить</span></div>`)}
    ${libTabs('def', 3, 1)}
    <div class="liblist">
      <div class="card">${thumb('a1', '9:56')}
        <div class="cbody"><div class="ctitle">Big Buck Bunny — 4K 60fps</div><div class="cmeta"><span>Blender</span><span class="dot"></span><span>9:56</span></div>
          <div class="crow"><div class="pillbtn light">${ic('play', 12)}<span>Смотреть</span></div><div class="cicon">${ic('download', 15)}</div><div class="cicon danger">${ic('trash', 15)}</div></div>
        </div>
      </div>
      <div class="card">${thumb('a2', '0:19')}
        <div class="cbody"><div class="ctitle">Me at the zoo</div><div class="cmeta"><span>jawed</span><span class="dot"></span><span>0:19</span></div>
          <div class="crow"><div class="pillbtn light">${ic('play', 12)}<span>Смотреть</span></div><div class="cicon">${ic('download', 15)}</div><div class="cicon danger">${ic('trash', 15)}</div></div>
        </div>
      </div>
      <div class="card">${thumb('a3', '7:12')}
        <div class="cbody"><div class="ctitle">Как работает обход DPI — простое объяснение</div><div class="cmeta"><span>YtUnblock</span><span class="dot"></span><span>7:12</span></div>
          <div class="crow"><div class="pillbtn light">${ic('play', 12)}<span>Смотреть</span></div><div class="cicon">${ic('download', 15)}</div><div class="cicon danger">${ic('trash', 15)}</div></div>
        </div>
      </div>
    </div>
  </div>`;
}

function screenDownloads() {
  return `<div class="screen s4">${statusBar()}
    ${libHeader('Загрузки', '2', `<div class="txtbtn">${ic('trash', 16)}<span>Очистить</span></div>`)}
    ${libTabs('dl', 3, 2)}
    <div class="liblist">
      <div class="card">${thumb('a2', '0:19')}
        <div class="cbody"><div class="ctitle">Me at the zoo</div><div class="cmeta ok"><span class="statusdot"></span><span>Готово</span><span class="dot"></span><span>727 КБ</span><span class="dot"></span><span>0:19</span></div>
          <div class="progress done"><i style="width:100%"></i></div>
          <div class="crow"><div class="pillbtn light">${ic('play', 12)}<span>Смотреть</span></div><div class="cicon right">${ic('trash', 15)}</div></div>
        </div>
      </div>
      <div class="card">${thumb('a1', '9:56')}
        <div class="cbody"><div class="ctitle">Big Buck Bunny — 4K 60fps</div><div class="cmeta"><span class="statusdot" style="background:#FF0033"></span><span>Скачивание</span><span class="dot"></span><span>48,2 из 78 МБ</span><span class="cpct">62%</span></div>
          <div class="progress"><i style="width:62%"></i></div>
          <div class="crow"><div class="pillbtn">${ic('x', 13)}<span>Отмена</span></div><div class="cicon right danger">${ic('trash', 15)}</div></div>
        </div>
      </div>
      <div class="card">${thumb('a3', '7:12')}
        <div class="cbody"><div class="ctitle">Как работает обход DPI — простое объяснение</div><div class="cmeta err"><span class="statusdot"></span><span>Ошибка загрузки</span><span class="dot"></span><span>7:12</span></div>
          <div class="crow"><div class="pillbtn light">${ic('retry', 13)}<span>Повторить</span></div><div class="cicon right danger">${ic('trash', 15)}</div></div>
        </div>
      </div>
    </div>
    <div class="pnote" style="margin-top:16px;color:#6E6E6E">Файлы хранятся в приложении и доступны без интернета</div>
  </div>`;
}

function screenPlayer() {
  return `<div class="screen s5">${statusBar()}
    <div class="player-top">${ic('back', 24)}<div class="ptitle">Me at the zoo</div><div class="close">Закрыть</div></div>
    <div class="pvideo">${art('a2')}<div class="poverlay"><div class="ring">${ic('pause', 28)}</div></div></div>
    <div class="pinfo"><div class="pt">Me at the zoo</div><div class="pm"><span>jawed</span><span>·</span><span>0:19</span><span class="tag"><i></i>Скачано</span></div></div>
    <div class="pcontrols">
      <div class="prow"><div class="playbig">${ic('pause', 26)}</div><div class="pseek"><div class="ptrack"><i></i><b></b></div><div class="ptimes"><span>00:09</span><span>00:19</span></div></div></div>
      <div class="prow2"><div class="vol">${ic('volume', 16)}<span>Громкость</span></div><div class="pillbtn">${ic('back', 13)}<span>К загрузкам</span></div></div>
    </div>
    <div class="pnote">Воспроизведение из загрузок · без интернета</div>
  </div>`;
}

const screens = [
  { id: '01-youtube-capsule', file: '01-youtube-capsule.png', label: '1. YouTube — кнопки в интерфейсе', sub: 'Фон в плеере · разделы внизу · настройки вверху', html: screenYouTube() },
  { id: '02-youtube-sheet', file: '02-youtube-sheet.png', label: '2. Шторка YtUnblock', sub: 'Статус обхода + вход в разделы', html: screenSheet() },
  { id: '03-deferred', file: '03-deferred.png', label: '3. Отложенные', sub: 'Список · скачать · удалить', html: screenDeferred() },
  { id: '04-downloads', file: '04-downloads.png', label: '4. Загрузки', sub: 'Готово · скачивание · ошибка', html: screenDownloads() },
  { id: '05-player', file: '05-player.png', label: '5. Плеер', sub: 'Локальное видео · пауза · перемотка', html: screenPlayer() },
];

function page(body, extraCss = '') {
  return `<!doctype html><html lang="ru"><head><meta charset="utf-8"><style>${baseCss}${extraCss}</style></head><body>${body}</body></html>`;
}

for (const s of screens) {
  fs.writeFileSync(path.join(dir, `${s.id}.html`), page(s.html));
}

const boardCss = `
body{background:#151515;width:2240px;height:1320px;overflow:hidden}
.board{width:2240px;height:1320px;padding:42px 40px 34px;display:flex;flex-direction:column;background:radial-gradient(900px 500px at 12% 0%,rgba(255,0,51,.10),transparent 70%),radial-gradient(900px 600px at 92% 100%,rgba(62,120,255,.08),transparent 70%),#151515}
.bhead{display:flex;align-items:center;gap:14px;height:58px;flex:none}
.bhead .logo{width:44px;height:44px;border-radius:13px;background:#FF0033;display:flex;align-items:center;justify-content:center;color:#fff;box-shadow:0 6px 20px rgba(255,0,51,.3)}
.bhead h1{font-size:27px;margin:0;font-weight:700;letter-spacing:-.6px;color:#F5F5F5}
.bhead .sub{font-size:13px;color:#8E8E8E;margin-top:3px}
.bhead .tags{margin-left:auto;display:flex;gap:8px}
.bhead .tag{height:30px;border-radius:15px;border:1px solid rgba(255,255,255,.14);background:rgba(255,255,255,.04);padding:0 12px;display:flex;align-items:center;font-size:12px;color:#C9C9C9;font-weight:500}
.bhead .tag.red{color:#FF8095;border-color:rgba(255,0,51,.35);background:rgba(255,0,51,.08)}
.screens{display:flex;gap:36px;margin-top:26px;flex:none}
.col{width:390px;flex:none}
.collabel{height:48px;display:flex;flex-direction:column;justify-content:flex-end;margin-bottom:10px}
.collabel .l{font-size:16px;font-weight:700;color:#F1F1F1;letter-spacing:-.1px}
.collabel .s{font-size:11.5px;color:#858585;margin-top:4px}
.device{width:406px;height:860px;padding:8px;border-radius:42px;background:linear-gradient(160deg,#2A2A2A,#1B1B1B);border:1px solid rgba(255,255,255,.13);box-shadow:0 24px 60px rgba(0,0,0,.55),inset 0 1px 0 rgba(255,255,255,.08);position:relative}
.device .screen{border-radius:34px;width:390px;height:844px}
.device::after{content:"";position:absolute;left:50%;top:14px;transform:translateX(-50%);width:86px;height:20px;border-radius:10px;background:#0A0A0A;z-index:20;box-shadow:inset 0 0 0 1px rgba(255,255,255,.06)}
.components{margin-top:26px;display:flex;align-items:stretch;gap:22px;flex:none;height:174px}
.compcard{background:rgba(255,255,255,.035);border:1px solid rgba(255,255,255,.08);border-radius:16px;padding:14px 18px;display:flex;flex-direction:column;justify-content:center}
.components .title{font-size:11px;font-weight:700;letter-spacing:1.2px;text-transform:uppercase;color:#7E7E7E;margin-bottom:6px}
.compitem{display:flex;align-items:center;gap:12px}
.compitem .txt .t{font-size:12.5px;font-weight:600;color:#E6E6E6}
.compitem .txt .d{font-size:11px;color:#8B8B8B;margin-top:3px;line-height:1.35;max-width:260px}
.compstack{display:flex;flex-direction:column;gap:8px}
.compstack .d{font-size:11px;color:#8B8B8B;line-height:1.35}
.minirow{display:flex;align-items:center;gap:8px;height:40px;padding:0 10px;border-radius:12px;background:#0F0F0F;border:1px solid rgba(255,255,255,.08);font-size:10px;font-weight:600;color:#F1F1F1;white-space:nowrap}
.minirow .sp{flex:1}
.minipill{display:inline-flex;align-items:center;gap:4px;height:24px;padding:0 8px;border-radius:12px;background:rgba(255,255,255,.16);border:1px solid rgba(255,255,255,.18);font-size:10px;font-weight:600;color:#fff}
.mininav{display:flex;align-items:center;justify-content:space-around;height:44px;border-radius:12px;background:#0F0F0F;border:1px solid rgba(255,255,255,.08);font-size:8.5px;color:#AAAAAA;padding:0 6px}
.mininav .mi{display:flex;flex-direction:column;align-items:center;gap:2px;white-space:nowrap}
.mininav .mi.active{color:#F1F1F1}
.minitop{display:flex;align-items:center;gap:6px;height:44px;padding:0 10px;border-radius:12px;background:#0F0F0F;border:1px solid rgba(255,255,255,.08);font-size:12px;font-weight:700;color:#F1F1F1}
.minitop .mark{width:22px;height:15px;border-radius:4px;background:#FF0033;display:flex;align-items:center;justify-content:center;color:#fff}
.minitop .gear{display:flex;align-items:center;justify-content:center;width:28px;height:28px;border-radius:50%;background:#272727;color:#F1F1F1;margin-left:2px}
.minitop .sp{flex:1}
.tokens{display:flex;gap:10px;align-items:center;margin-top:4px;flex-wrap:wrap}
.swatch{display:flex;align-items:center;gap:7px;font-size:11px;color:#C9C9C9;background:rgba(255,255,255,.04);border-radius:9px;padding:5px 8px 5px 5px}
.swatch i{width:22px;height:22px;border-radius:7px;display:block;border:1px solid rgba(255,255,255,.12)}
.boardfoot{margin-top:auto;display:flex;justify-content:space-between;align-items:center;font-size:11px;color:#6F6F6F}
`;

const compPlayer = `<div class="minirow">${ic('pause', 13)}<span>1:23 / 9:56</span><div class="sp"></div><div class="minipill">${ic('headphones', 12)}<span>Фон</span></div>${ic('cast', 13)}</div>`;
const compNav = `<div class="mininav"><div class="mi active">${ic('home', 15)}<span>Главная</span></div><div class="mi">${ic('bookmark', 15)}<span>Отложенные</span></div><div class="mi">${ic('download', 15)}<span>Загрузки</span></div><div class="mi">${ic('subs', 15)}<span>Подписки</span></div><div class="mi"><div style="width:16px;height:16px;border-radius:50%;background:linear-gradient(135deg,#FF7A59,#FF0033);display:flex;align-items:center;justify-content:center;font-size:8px;font-weight:700;color:#fff">A</div><span>Вы</span></div></div>`;
const compTop = `<div class="minitop"><div class="mark">${ic('play', 9)}</div><span>YouTube</span><div class="gear">${ic('gear', 15)}</div><div class="sp"></div>${ic('search', 16)}${ic('cast', 15)}</div>`;
const compEmpty = `<div class="empty" style="margin:0;padding:14px 16px;min-width:330px"><div class="eic">${ic('bookmark', 19)}</div><div><div class="et">Здесь пока пусто</div><div class="es">Добавляйте видео кнопкой «＋» на странице YouTube</div></div></div>`;

const board = `<div class="board">
  <div class="bhead">
    <div class="logo">${ic('play', 22)}</div>
    <div><h1>YtUnblock для Android</h1><div class="sub">Дизайн интерфейса · версия 1.1.2 · тёмная тема в стиле YouTube</div></div>
    <div class="tags"><div class="tag red">Мокап для Paint</div><div class="tag">Телефон</div><div class="tag">Android TV</div></div>
  </div>
  <div class="screens">
    ${screens.map(s => `<div class="col"><div class="collabel"><div class="l">${s.label}</div><div class="s">${s.sub}</div></div><div class="device">${s.html}</div></div>`).join('')}
  </div>
  <div class="components">
    <div class="compcard" style="width:390px"><div class="title">Панель плеера</div><div class="compstack">${compPlayer}<div class="d">Кнопка «Фон» встроена в нижнюю панель видео — без отдельной плашки и лишних уровней.</div></div></div>
    <div class="compcard" style="width:420px"><div class="title">Нижняя панель YouTube</div><div class="compstack">${compNav}<div class="d">«Отложенные» и «Загрузки» — на месте Shorts и «+».</div></div></div>
    <div class="compcard" style="width:330px"><div class="title">Верхняя панель</div><div class="compstack">${compTop}<div class="d">«Настройки» — рядом с названием YouTube.</div></div></div>
    <div class="compcard" style="flex:1"><div class="title">Пустое состояние</div>${compEmpty}</div>
    <div class="compcard" style="width:350px"><div class="title">Токены</div>
      <div class="tokens"><div class="swatch"><i style="background:#0F0F0F"></i>Фон #0F0F0F</div><div class="swatch"><i style="background:#1F1F1F"></i>Поверхность</div><div class="swatch"><i style="background:#FF0033"></i>Акцент</div><div class="swatch"><i style="background:#F1F1F1"></i>Текст</div><div class="swatch"><i style="background:#AAAAAA"></i>Вторичный</div></div>
      <div style="font-size:11px;color:#858585;margin-top:10px">Радиусы 12–20 px · отступы 16 px · кнопки не меньше 40–44 px</div>
    </div>
  </div>
  <div class="boardfoot"><span>Открой PNG в Paint и подрисуй свои правки поверх</span><span>YtUnblock · Android 1.1.2</span></div>
</div>`;

fs.writeFileSync(path.join(dir, 'board.html'), page(board, boardCss));
console.log('HTML generated');
