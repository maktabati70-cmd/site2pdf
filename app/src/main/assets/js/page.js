window.__s2p = (function(){
const AD_SEL = "ins.adsbygoogle, [id^='google_ads'], [id^='div-gpt-ad'], iframe[src*='doubleclick'], iframe[src*='googlesyndication'], iframe[id*='google_ads'], .adsbygoogle, .advertisement, .advertising, .ad-container, .ad-wrapper, .ad-slot, .ad-banner, .ad-box, .ads-box, .ad_unit, .adunit, .ads, #ads, .ad, [class*='ad-placement'], [id*='ad-slot'], [class^='ad-'], [class*=' ad-'], [id^='ad-'], [id^='ad_'], [class^='ads-'], [class*='sponsor'], [id*='sponsor'], [class*='taboola'], [id*='taboola'], [class*='outbrain'], [id*='outbrain'], [data-ad], [data-ad-slot], [aria-label='advertisement'], [class*='banner-ad'], [class*='adsense']";
const CHROME_SEL = "body > header, body > footer, body > nav, #header, #masthead, .site-header, .main-header, .top-bar, .topbar, #footer, .site-footer, .main-footer, nav, aside, [role='banner'], [role='navigation'], [role='contentinfo'], [role='complementary'], .sidebar, #sidebar, .side-bar, .widget-area, .widget, .breadcrumb, .breadcrumbs, .menu, #menu, .navbar, .comments, #comments, .comment-respond, .share, .sharing, .social, .social-share, .related, .related-posts, .newsletter, .subscribe, .pagination, .post-navigation, .tags, .skip-link";
const POPUP_SEL = "[id*='cookie'], [class*='cookie'], [id*='consent'], [class*='consent'], [class*='gdpr'], [class*='popup'], [id*='popup'], [class*='modal'], [class*='overlay'], [class*='newsletter-popup']";
const clean = (o) => {
  const rm = sel => { if(!sel) return; try { document.querySelectorAll(sel).forEach(e => e.remove()); } catch(e) {} };
  // تحميل الصور الكسولة
  document.querySelectorAll('img').forEach(i => {
    const ds = i.getAttribute('data-src') || i.getAttribute('data-lazy-src') || i.getAttribute('data-original');
    if (ds && (!i.src || i.src.startsWith('data:'))) i.src = ds;
    i.loading = 'eager';
  });
  // وضع القراءة: استخراج المحتوى الرئيسي فقط
  if (o.reader) {
    const score = e => { let t = 0; e.querySelectorAll('p, li, h2, h3, td').forEach(p => t += (p.innerText||'').length); return t; };
    const sels = 'article, main, [role=main], .post-content, .entry-content, .article-content, .article-body, .post-body, .single-content, .content-body, #content, .content, .post, .entry, .story-body';
    let cands = [...document.querySelectorAll(sels)].map(e => [e, score(e)]).filter(x => x[1] > 200);
    cands.sort((a,b) => b[1]-a[1]);
    let best = cands.length ? cands[0] : null;
    if (best) {
      let changed = true;
      while (changed) { changed = false;
        for (const c of cands) if (c[0] !== best[0] && best[0].contains(c[0]) && c[1] >= best[1]*0.8) { best = c; changed = true; break; }
      }
    } else {
      const m = new Map();
      document.querySelectorAll('p').forEach(p => { const par = p.parentElement; m.set(par, (m.get(par)||0) + (p.innerText||'').length); });
      let mx = 0; m.forEach((v,k) => { if (v > mx) { mx = v; best = [k, v]; } });
    }
    if (best) {
      const el = best[0];
      const h1 = document.querySelector('h1');
      const wrap = document.createElement('div'); wrap.className = 's2p-reader';
      if (h1 && !el.contains(h1)) wrap.appendChild(h1.cloneNode(true));
      wrap.appendChild(el.cloneNode(true));
      document.body.innerHTML = ''; document.body.appendChild(wrap);
      const st = document.createElement('style');
      st.textContent = `body{background:#fff!important;margin:0}
        .s2p-reader{max-width:820px;margin:0 auto;padding:8px 14px;font-size:16px;line-height:1.85;color:#111}
        .s2p-reader img{max-width:100%!important;height:auto!important}
        .s2p-reader *{float:none!important;position:static!important}`;
      document.head.appendChild(st);
    }
  }
  if (o.ads) { rm(o.adSel); document.querySelectorAll('iframe').forEach(f => { const s = (f.src||'')+(f.id||''); if (/ads|doubleclick|syndication|banner/i.test(s)) f.remove(); }); }
  if (o.chrome) rm(o.chromeSel);
  if (o.popups) {
    rm(o.popupSel);
    document.querySelectorAll('body *').forEach(e => {
      const p = getComputedStyle(e).position;
      if (p === 'fixed' || p === 'sticky') e.remove();
    });
    document.documentElement.style.overflow = 'visible'; document.body.style.overflow = 'visible';
  }
  if (o.noimg) rm('img, picture, video, figure, iframe, canvas');
  if (o.custom) rm(o.custom);
  const st = document.createElement('style');
  st.textContent = '@page{size:auto} *{-webkit-print-color-adjust:exact;print-color-adjust:exact} img,table,pre,figure{page-break-inside:avoid;max-width:100%}';
  document.head.appendChild(st);
  return true;
};
const article = () => {
  const root = document.querySelector('.s2p-reader') || document.querySelector('article') || document.querySelector('main') || document.body;
  const c = root.cloneNode(true);
  c.querySelectorAll('script,style,noscript,iframe,form,button,input,svg').forEach(e => e.remove());
  c.querySelectorAll('img').forEach(i => { const s = i.currentSrc || i.src; if (s) i.setAttribute('src', s); i.removeAttribute('srcset'); i.removeAttribute('loading'); });
  c.querySelectorAll('a[href]').forEach(a => a.setAttribute('href', a.href));
  c.querySelectorAll('*').forEach(e => { [...e.attributes].forEach(at => { if (/^on|^style$|^class$|^id$|^data-/.test(at.name)) e.removeAttribute(at.name); }); });
  return c.innerHTML;
};
function screenMode(){
  try {
    document.querySelectorAll('link[rel=stylesheet][media]').forEach(l => {
      const m = (l.media||'').toLowerCase();
      if (m.includes('print') && !m.includes('screen')) l.disabled = true;
      else if (m.includes('screen')) l.media = 'all';
    });
    for (const sh of document.styleSheets) {
      let rules; try { rules = sh.cssRules; } catch(e) { continue; }
      for (let i = rules.length - 1; i >= 0; i--) {
        const r = rules[i];
        if (r.type !== 4) continue;
        const m = r.media.mediaText.toLowerCase();
        if (m.includes('print') && !m.includes('screen')) sh.deleteRule(i);
        else if (m.includes('screen')) { try { r.media.appendMedium('print'); } catch(e) {} }
      }
    }
  } catch(e) {}
  return true;
}
function setDir(d){
  if (d !== 'rtl' && d !== 'ltr') return true;
  try {
    document.documentElement.setAttribute('dir', d); if (document.body) document.body.setAttribute('dir', d);
    let n = 0;
    document.querySelectorAll('body *').forEach(e => {
      if (++n > 40000) return;
      const a = getComputedStyle(e).textAlign;
      if (a === 'left' || a === 'right') e.style.setProperty('text-align', 'start', 'important');
    });
    const st = document.createElement('style');
    st.textContent = `html,body,body *{direction:${d}!important} pre,pre *,code,kbd,samp{direction:ltr!important;text-align:left!important}`;
    document.head.appendChild(st);
  } catch(e) {}
  return true;
}
function desktop(w){
  let m = document.querySelector('meta[name=viewport]');
  if (!m) { m = document.createElement('meta'); m.name = 'viewport'; (document.head || document.documentElement).appendChild(m); }
  m.setAttribute('content', 'width=' + w);
  return true;
}
function layout(){
  const de = document.documentElement, b = document.body;
  const h = Math.max(de.scrollHeight, b ? b.scrollHeight : 0);
  const w = Math.max(de.scrollWidth, b ? b.scrollWidth : 0, window.innerWidth);
  const out = []; let n = 0;
  document.querySelectorAll('p,li,h1,h2,h3,h4,h5,h6,img,picture,figure,tr,blockquote,pre,table,hr,dl,section,article,header,footer,div').forEach(e => {
    if (++n > 40000) return;
    const r = e.getBoundingClientRect(); if (r.height <= 0) return;
    out.push(Math.round(r.bottom + window.scrollY));
  });
  out.sort((a, c) => a - c);
  return { w: w, h: h, vw: window.innerWidth, b: [...new Set(out)] };
}
function scroll(){
  window.__s2pScrolled = 0; let y = 0;
  const t = setInterval(() => { window.scrollBy(0, 800); y += 800;
    if (y > document.body.scrollHeight || y > 30000) { clearInterval(t); window.scrollTo(0, 0); window.__s2pScrolled = 1; } }, 90);
  return true;
}
function links(){ return [...document.querySelectorAll('a[href]')].map(a => a.href); }
function isChallenge(){
  const txt = document.body ? document.body.innerText : '';
  const t = (document.title || '') + ' ' + txt.slice(0, 3000);
  return /(checking your browser|just a moment|confirm you are human|verify you are human|i am human|are you a robot|not a robot|attention required|ddos protection|cf-browser-verification|security check|enable javascript and cookies|تحقق من أنك إنسان|لست روبوت|التحقق من المتصفح)/i.test(t) && txt.length < 3000;
}
return { clean: o => clean(Object.assign({adSel: AD_SEL, chromeSel: CHROME_SEL, popupSel: POPUP_SEL}, o)), article, screenMode, scroll, links, isChallenge, setDir, desktop, layout };
})();
true;
