const {test,expect}=require('@playwright/test');
const fs=require('node:fs'),vm=require('node:vm'),acorn=require('acorn');
const token='playwright-only-local-session-0123456789';
async function reset(page){await page.goto('/?token='+token);await page.request.post('/api/preferences',{data:{theme:'dark',language:'zh-CN',sidebar:'expanded'}});await page.reload();await expect(page.locator('#app')).toBeVisible();}
async function settings(page){await page.locator('[data-focus="nav-settings"]').click();}
async function choose(page,key,value){const n=page.locator('button[data-'+key+'="'+value+'"]');await n.click();await expect(n).toHaveAttribute('aria-pressed','true');}
test.beforeEach(async({page})=>reset(page));
test.afterEach(async({page})=>{await page.request.post('/api/preferences',{data:{theme:'dark',language:'zh-CN',sidebar:'expanded'}});});

test('separate language catalogs cover UI keys and safely fall back',()=>{
 const ctx={window:{}};vm.createContext(ctx);
 for(const code of ['zh-CN','zh-TW'])vm.runInContext(fs.readFileSync('ui/locales/'+code+'.js','utf8'),ctx);
 const locales=ctx.window.MyGoLocales;expect(Object.keys(locales['zh-TW']).sort()).toEqual(Object.keys(locales['zh-CN']).sort());
 const keys=new Set();function visit(n){if(!n||typeof n!=='object')return;if(n.type==='CallExpression'&&['tr','dialog'].includes(n.callee.name)&&n.arguments[0]?.type==='Literal')keys.add(n.arguments[0].value);for(const v of Object.values(n)){if(Array.isArray(v))v.forEach(visit);else if(v&&typeof v==='object')visit(v);}}
 for(const file of ['ui/app.js','ui/scan-input.js','ui/phone.js'])visit(acorn.parse(fs.readFileSync(file,'utf8'),{ecmaVersion:5}));
 for(const file of ['ui/index.html','ui/phone.html'])for(const match of fs.readFileSync(file,'utf8').matchAll(/data-i18n(?:-aria-label|-title|-placeholder)?="([^"]+)"/g))keys.add(match[1]);
 for(const code of ['zh-CN','zh-TW'])for(const key of keys)expect(locales[code][key],code+': '+key).toBeTruthy();
});

test('theme and language apply immediately, retain focus and survive browser refresh',async({page})=>{
 const native=[];await page.exposeFunction('recordAppearance',(theme,language)=>native.push({theme,language}));
 await page.evaluate(()=>{window.Android={applyAppearance:(theme,language)=>window.recordAppearance(theme,language)};});
 await settings(page);await choose(page,'theme','light');await expect(page.locator('html')).toHaveAttribute('data-theme','light');
 await expect(page.locator('button[data-theme="light"]')).toBeFocused();await expect(page.locator('#page-title')).toHaveText('设置');
 await page.keyboard.press('ArrowRight');await expect(page.locator('button[data-theme="dark"]')).toBeFocused();
 await choose(page,'language','zh-TW');await expect(page.locator('html')).toHaveAttribute('lang','zh-TW');
 await expect(page.locator('#page-title')).toHaveText('設定');await expect(page.locator('[data-language="zh-TW"]')).toBeFocused();
 await expect(page.locator('[data-focus="nav-market"]')).toHaveText('外掛市場');
 expect(native.at(-1)).toEqual({theme:'light',language:'zh-TW'});
 await page.reload();await expect(page.locator('#app')).toBeVisible();await expect(page.locator('html')).toHaveAttribute('data-theme','light');await expect(page.locator('html')).toHaveAttribute('lang','zh-TW');
 await settings(page);await expect(page.locator('button[data-theme="light"]')).toHaveAttribute('aria-pressed','true');
 await expect(page.locator('#queue-button')).toHaveAttribute('aria-label','播放佇列');
 await expect(page.locator('[data-language="zh-TW"]')).toHaveText('繁體中文');await expect(page.locator('[data-language="zh-CN"]')).toHaveText('简体中文');
 expect(await page.evaluate(()=>window.MyGoI18n.text('unknown resource'))).toBe('unknown resource');
 await page.evaluate(()=>{delete window.MyGoLocales['zh-TW']['设置'];});
 expect(await page.evaluate(()=>window.MyGoI18n.text('设置'))).toBe('设置');
});

for(const isMobile of [false,true])test((isMobile?'WebView':'desktop')+' settings keep theme and language arrows in adjacent rows and matching columns',async({browser})=>{
 test.setTimeout(60000);
 const context=await browser.newContext({viewport:{width:1280,height:720},isMobile,deviceScaleFactor:isMobile?2:1}),page=await context.newPage();
 async function step(key,id){await page.keyboard.press(key);const target=page.locator('[data-focus="'+id+'"]');await expect(target).toBeFocused();const visible=await target.evaluate(n=>{const r=n.getBoundingClientRect(),p=document.querySelector('#content').getBoundingClientRect();return r.left>=p.left&&r.right<=p.right&&r.top>=p.top&&r.bottom<=p.bottom;});expect(visible).toBe(true);}
 try{
  await page.goto('/?token='+token);
  for(const theme of ['light','dark'])for(const sidebar of ['expanded','icons']){
   await page.request.post('/api/preferences',{data:{theme,sidebar,language:theme==='light'?'zh-CN':'zh-TW'}});await page.reload();await settings(page);
   expect(await page.locator('.appearance-choices button').evaluateAll(nodes=>nodes.map(n=>n.getAttribute('data-theme')))).toEqual(['light','dark','graphite']);
   for(const [width,height] of [[960,540],[1280,720],[1920,1080]]){
    await page.setViewportSize({width,height});
    await page.locator('[data-settings-category="display"]').click();
    expect(await page.locator('.settings-rail').evaluate(n=>getComputedStyle(n).borderRightWidth)).toBe('0px');
    const offsets=await page.locator('.settings-category').evaluateAll(ns=>ns.map(n=>{const r=n.getBoundingClientRect(),l=n.querySelector('.button-label').getBoundingClientRect();return [Math.abs((r.left+r.right-l.left-l.right)/2),Math.abs((r.top+r.bottom-l.top-l.bottom)/2)];}));expect(offsets.every(([x,y])=>x<=1&&y<=1)).toBe(true);
    for(const ids of [['pref-expanded','theme-light','language-zh-CN'],['pref-icons','theme-dark','language-zh-TW']]){
     await page.locator('[data-focus="'+ids[0]+'"]').focus();
     for(const id of ids.slice(1))await step('ArrowDown',id);
     for(const id of ids.slice(0,-1).reverse())await step('ArrowUp',id);
    }
    await page.locator('[data-focus="theme-light"]').focus();await step('ArrowRight','theme-dark');await step('ArrowRight','theme-graphite');await step('ArrowRight','theme-graphite');await step('ArrowLeft','theme-dark');await step('ArrowLeft','theme-light');
    await step('ArrowLeft','settings-category-display');await page.keyboard.press('ArrowLeft');await expect(page.locator('[data-focus="nav-settings"]')).toBeFocused();await step('ArrowRight','settings-category-display');
    await step('ArrowDown','settings-category-playback');await step('ArrowRight','play-mode');
    await step('ArrowDown','quality-standard');await step('ArrowRight','quality-high');await step('ArrowRight','quality-lossless');
    await step('ArrowDown','quality-lossless');
    await page.locator('[data-settings-category="source"]').click();await page.locator('[data-focus="login"]').focus();await step('ArrowRight','manage-source');
    await page.locator('[data-settings-category="system"]').click();expect(await page.locator('.settings-rail button').last().getAttribute('data-settings-category')).toBe('system');
   }
  }
  await page.route('**/api/sources',async route=>{const response=await route.fetch(),sources=await response.json();Object.assign(sources[0].capabilities,{account:false,signIn:false});await route.fulfill({json:sources});});
  await page.reload();await settings(page);await page.locator('[data-settings-category="source"]').click();await page.locator('[data-focus="manage-source"]').focus();await step('ArrowDown','setting-0');await step('ArrowUp','manage-source');
  await page.locator('[data-focus="save-0"]').focus();await step('ArrowDown','save-0');
 }finally{await context.close();}
});

test('failed saves retain the active appearance and rapid choices persist in order without stealing focus',async({page})=>{
 await settings(page);
 await page.route('**/api/preferences',route=>route.request().method()==='POST'?route.fulfill({status:500,json:{error:'保存失败'}}):route.continue());
 await page.locator('button[data-theme="light"]').click();await expect(page.locator('#toast')).toHaveText('保存失败');
 await expect(page.locator('html')).toHaveAttribute('data-theme','dark');await expect(page.locator('button[data-theme="dark"]')).toHaveAttribute('aria-pressed','true');
 await page.unroute('**/api/preferences');let release;const gate=new Promise(resolve=>release=resolve);let count=0;
 await page.route('**/api/preferences',async route=>{if(route.request().method()==='POST'&&++count===1)await gate;await route.continue();});
 await page.locator('button[data-theme="light"]').click();await page.locator('button[data-theme="dark"]').click();await page.locator('[data-focus="nav-home"]').click();await page.locator('#open-player').focus();release();
 await expect.poll(()=>count).toBe(2);await expect.poll(async()=>(await(await page.request.get('/api/preferences')).json()).theme).toBe('dark');
 await expect(page.locator('#open-player')).toBeFocused();await expect(page.locator('[data-focus="nav-home"]')).toHaveClass('active');
});

for(const theme of ['dark','light'])for(const language of ['zh-CN','zh-TW'])test(theme+' / '+language+' keeps TV layout and source content intact',async({page},info)=>{
 const traditional=language==='zh-TW';await settings(page);await choose(page,'theme',theme);await choose(page,'language',language);
 await expect(page.locator('.brand-mark svg>g>circle')).toHaveCSS('fill',theme==='light'?'rgb(229, 50, 75)':'rgb(183, 245, 215)');
 for(const [width,height]of [[960,540],[1280,720],[1920,1080]]){
  await page.setViewportSize({width,height});await page.locator('button[data-theme="'+theme+'"]').focus();
  const result=await page.locator('button[data-theme="'+theme+'"]').evaluate(n=>{const r=n.getBoundingClientRect(),parent=n.closest('#content').getBoundingClientRect(),s=getComputedStyle(n);return{inside:r.left>=parent.left&&r.right<=parent.right&&r.top>=parent.top&&r.bottom<=parent.bottom,outline:s.outlineStyle,width:s.outlineWidth,shadow:s.boxShadow,clipped:n.scrollWidth>n.clientWidth};});
  expect(result.inside).toBe(true);expect(result.clipped).toBe(false);
  if(theme==='light'){expect(result.outline).toBe('none');expect(result.shadow).toBe('rgb(229, 50, 75) 0px 0px 0px 4px');}
  else{expect(result.outline).toBe('none');expect(result.shadow).toBe('rgb(183, 245, 215) 0px 0px 0px 4px');}
  await page.keyboard.press('ArrowDown');expect(await page.evaluate(()=>!!document.activeElement.getAttribute('data-focus'))).toBe(true);
 }
 await page.setViewportSize({width:1280,height:720});await page.locator('[data-language="'+language+'"]').focus();
 await page.screenshot({path:info.outputPath(theme+'-'+language+'-settings.png')});
 await page.route('**/api/catalog*',route=>route.fulfill({json:{entries:[{repository:'fixture/demo',name:'发现音乐',description:'测试音乐源介绍，不转换。'},{repository:'new/source',name:'新音乐源',description:'尚未安装'}]}}));
 await page.locator('[data-focus="nav-market"]').click();await expect(page.locator('[data-catalog="0"] .card-name')).toHaveText('演示');
 await expect(page.locator('[data-catalog="0"] .install-badge')).toHaveText(traditional?'已安裝':'已安装');
 await page.locator('[data-catalog="0"]').click();await expect(page.locator('.modal h2')).toHaveText('演示');
 await expect(page.locator('[data-action="check-update"]')).toHaveText(traditional?'檢查更新':'检查更新');
 await page.keyboard.press('Escape');await page.locator('[data-focus="nav-search"]').click();await expect(page.locator('#search-input')).toHaveAttribute('placeholder',traditional?'歌曲、歌手、專輯':'歌曲、歌手、专辑');
 await page.locator('#source-switch').click();await expect(page.locator('.modal h2')).toHaveText(traditional?'選擇音樂源':'选择音乐源');await expect(page.locator('[data-source="fixture"]')).toBeFocused();
 await page.screenshot({path:info.outputPath(theme+'-'+language+'-modal.png')});
});

test('Traditional lyrics, nested queue and comments retain original music text and playback',async({page})=>{
 await page.route('**/call/comments',r=>r.fulfill({json:{comments:[{id:'c1',author:'音乐听众',text:'发现音乐，歌词和评论不转换。',time:1767225600000}],more:false,total:1}}));
 await page.route('**/sources/*/lyrics?*',r=>r.fulfill({json:{timed:true,lines:[{start:0,end:6000,text:'音乐，歌词保持原样'}]}}));
 await page.locator('[data-focus="nav-home"]').click();await page.locator('[data-track="0"]').click();
 await expect.poll(async()=>(await(await page.request.get('/api/player')).json()).state).toBe('playing');
 const before=await(await page.request.get('/api/player')).json();await page.locator('#toggle').click();
 await settings(page);await choose(page,'theme','light');await choose(page,'language','zh-TW');
 const after=await(await page.request.get('/api/player')).json();expect(after.generation).toBe(before.generation);expect(after.media).toBe(before.media);
 await page.locator('[data-focus="nav-home"]').click();await page.locator('#open-player').click();await expect(page.locator('.lyric-line')).toHaveText('音乐，歌词保持原样');
 await expect(page.locator('[data-action="translation"]')).toHaveCount(0);
 await expect(page.locator('[data-focus="player-album"]')).toContainText('專輯 · ');
 await page.locator('#queue-button').click();await expect(page.locator('.modal h2')).toHaveText('播放佇列');await expect(page.locator('[data-queue-jump]').first()).toBeFocused();
 await page.locator('#modal-layer [data-action="play-mode"]').click();await expect(page.locator('.modal h2')).toHaveText('播放順序');
 await page.keyboard.press('Escape');await expect(page.locator('.modal h2')).toHaveText('播放佇列');await page.keyboard.press('Escape');
 await page.locator('[data-action="player-comments"]').click();await expect(page.locator('.modal h2')).toHaveText('歌曲評論');
 await expect(page.locator('[data-comment-index="0"]')).toBeFocused();await expect(page.locator('.comment-text')).toHaveText('发现音乐，歌词和评论不转换。');
 await expect(page.locator('.comment-author')).toHaveText('音乐听众');await page.keyboard.press('Escape');
 await page.locator('#lyrics-button').click();await expect(page.locator('#lyrics-button')).toHaveAttribute('aria-label','退出全螢幕歌詞');
 await page.keyboard.press('Escape');await expect(page.locator('#lyrics-button')).toHaveAttribute('aria-label','全螢幕歌詞');
});

test('light home showcases real artwork and keeps its play action in the remote focus graph',async({page})=>{
 await page.route('**/cover.svg',r=>r.fulfill({contentType:'image/svg+xml',body:'<svg xmlns="http://www.w3.org/2000/svg" width="400" height="400"><rect width="400" height="400" fill="#ce8693"/></svg>'}));
 await page.route('**/call/home',async r=>{const res=await r.fetch(),data=await res.json();const track=data.sections.flatMap(s=>s.tracks||[])[0];track.album={...track.album,imageUrl:'/cover.svg'};track.name='电视上的音乐时刻';await r.fulfill({json:data});});
 await settings(page);await choose(page,'theme','light');await page.locator('[data-focus="nav-home"]').click();
 await expect(page.locator('[data-action="feature-play"]')).toBeFocused();await expect(page.locator('.feature-copy h2')).toHaveText('电视上的音乐时刻');
 await expect(page.locator('.feature-art')).toHaveAttribute('src','/cover.svg');
 for(const [width,height]of [[960,540],[1280,720],[1920,1080]]){await page.setViewportSize({width,height});await expect.poll(async()=>Math.round((await page.locator('#stage').boundingBox()).width)).toBe(width);await page.locator('[data-action="feature-play"]').focus();const box=await page.locator('.music-feature').boundingBox();expect(box.x).toBeGreaterThan(0);expect(box.x+box.width).toBeLessThanOrEqual(width);await page.keyboard.press('ArrowDown');await expect(page.locator('[data-track="0"]')).toBeFocused();}
 await page.setViewportSize({width:1280,height:720});await page.locator('[data-action="feature-play"]').click();
 await expect.poll(async()=>(await(await page.request.get('/api/player')).json()).state).toBe('playing');
 const p=await(await page.request.get('/api/player')).json();expect(p.queue[p.index].name).toBe('电视上的音乐时刻');
});

test('graphite is a distinct persistent third theme with flush focus and bounded cover tint',async({page},info)=>{
 const token='playwright-only-local-session-0123456789';
 await settings(page);
 await choose(page,'theme','graphite');
 await expect(page.locator('html')).toHaveAttribute('data-theme','graphite');
 await expect.poll(async()=>(await(await page.request.get('/api/preferences')).json()).theme).toBe('graphite');
 await page.reload();await expect(page.locator('html')).toHaveAttribute('data-theme','graphite');await settings(page);
 await expect(page.locator('[data-theme="graphite"].appearance-choice')).toHaveAttribute('aria-pressed','true');
 await expect(page.locator('[data-theme="light"].appearance-choice')).toHaveAttribute('aria-pressed','false');
 for(const [width,height] of [[960,540],[1280,720],[1920,1080]]){
  await page.setViewportSize({width,height});
  const choice=page.locator('[data-focus="theme-graphite"]');await choice.focus();
  await expect(choice).toHaveCSS('box-shadow','rgb(246, 246, 246) 0px 0px 0px 4px');
  expect(await choice.evaluate(n=>n.scrollWidth<=n.clientWidth+1)).toBe(true);
  await page.screenshot({path:info.outputPath('graphite-'+width+'-settings.png')});
 }
 await page.route('**/fixture-graphite.svg',route=>route.fulfill({contentType:'image/svg+xml',body:'<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64"><rect width="64" height="64" fill="#a15f42"/></svg>'}));
 await page.route('**/api/player',route=>route.fulfill({json:{generation:999,revision:1,queueRevision:1,positionAt:0,state:'paused',wantPlay:false,media:'',index:0,position:15000,duration:120000,mode:'sequence',queue:[{source:'fixture',id:'fixture-graphite-track',name:'视觉演示',artists:[{id:'artist',name:'测试艺术家'}],album:{id:'album',name:'测试封面',imageUrl:'/fixture-graphite.svg'}}]}}));
 await page.locator('[data-focus="nav-home"]').click();await expect(page.locator('#now-title')).toHaveText('视觉演示');await page.locator('#open-player').click();
 await expect.poll(()=>page.locator('#app').evaluate(n=>n.style.backgroundImage)).toContain('radial-gradient');
 const tint=await page.locator('#app').evaluate(n=>n.style.backgroundImage);expect(tint).toContain('rgb(76, 58, 49)');
 await page.keyboard.press('Escape');await expect.poll(()=>page.locator('#app').evaluate(n=>n.style.backgroundImage)).toBe('');
 await settings(page);await choose(page,'theme','dark');await expect(page.locator('html')).toHaveAttribute('data-theme','dark');
 await page.locator('[data-focus="theme-dark"]').focus();await expect(page.locator('[data-focus="theme-dark"]')).toHaveCSS('box-shadow','rgb(183, 245, 215) 0px 0px 0px 4px');
});

test('graphite plugin market presents install status with a green dot and no idle card ring',async({page})=>{
 await settings(page);await choose(page,'theme','graphite');
 await page.route('**/api/catalog*',r=>r.fulfill({json:{entries:[{repository:'fixture/demo',name:'演示',description:'测试已安装状态'},{repository:'other/source',name:'测试插件',description:'测试未安装状态'}]}}));
 await page.locator('[data-focus="nav-market"]').click();
 const installed=page.locator('.install-badge.installed'),idle=page.locator('.install-badge.not-installed');await expect(installed).toHaveText('已安装');await expect(idle).toHaveText('未安装');
 const visual=await installed.evaluate(n=>{const a=getComputedStyle(n),p=getComputedStyle(n,'::before');return {text:a.color,fill:a.backgroundColor,border:a.borderTopColor,dot:p.backgroundColor,width:p.width,height:p.height,radius:p.borderRadius};});
 expect(visual).toEqual({text:'rgb(84, 223, 130)',fill:'rgba(0, 0, 0, 0)',border:'rgba(0, 0, 0, 0)',dot:'rgb(30, 215, 96)',width:'8px',height:'8px',radius:'50%'});
 await expect(installed.locator('.icon')).toBeHidden();await expect(idle).toHaveCSS('background-color','rgba(0, 0, 0, 0)');await expect(idle.locator('..').locator('..')).toHaveCSS('border-top-color','rgba(0, 0, 0, 0)');
 const card=page.locator('.plugin-card.is-installed');await card.focus();await expect(card).toHaveCSS('box-shadow','rgb(246, 246, 246) 0px 0px 0px 4px');
});

// Translation color follows the active theme without recoloring original text.
test('graphite translated lyrics use green and light lyrics keep the red active line',async({page})=>{
 await page.evaluate(()=>{const fixture=document.createElement('div');fixture.id='lyric-color-fixture';fixture.innerHTML='<p class="lyric-line current"><span class="original">Preview A</span><span class="translation">译文预览 A</span></p><p class="lyric-line"><span class="original">Preview B</span><span class="translation">译文预览 B</span></p>';document.querySelector('#app').appendChild(fixture);});
 for(const [theme,active,inactive,original] of [['light','rgb(199, 40, 62)','rgb(110, 110, 120)',null],['graphite','rgb(84, 223, 130)','rgb(132, 187, 150)','rgb(245, 245, 245)'],['dark','rgb(167, 203, 166)','rgb(167, 203, 166)','rgb(210, 245, 205)']]){
  await page.evaluate(t=>document.documentElement.setAttribute('data-theme',t),theme);
  await expect(page.locator('#lyric-color-fixture .current .translation')).toHaveCSS('color',active);
  await expect(page.locator('#lyric-color-fixture .lyric-line:not(.current) .translation')).toHaveCSS('color',inactive);
  if(original)await expect(page.locator('#lyric-color-fixture .current .original')).toHaveCSS('color',original);
 }
});

test('settings show exactly one check per saved choice, separate from focus',async({page})=>{
 await page.request.post('/api/preferences',{data:{theme:'graphite',language:'zh-CN',sidebar:'expanded',quality:'high'}});
 await page.reload();await settings(page);
 async function marks(key,value){const group=page.locator('button[data-'+key+']');await expect(group.locator('.setting-check:visible')).toHaveCount(1);await expect(group.filter({has:page.locator('.setting-check:visible')})).toHaveAttribute('data-'+key,value);await expect(group.locator('.setting-check:visible')).toHaveCSS('color','rgb(30, 215, 96)');}
 await marks('pref','expanded');await marks('language','zh-CN');
 await page.locator('[data-language="zh-TW"]').focus();await marks('language','zh-CN');
 await choose(page,'language','zh-TW');await marks('language','zh-TW');
 await page.locator('[data-pref="icons"]').click();await marks('pref','icons');
 await page.locator('[data-settings-category="playback"]').click();await marks('quality','high');await choose(page,'quality','lossless');await marks('quality','lossless');
 await page.reload();await settings(page);await marks('pref','icons');await marks('language','zh-TW');await page.locator('[data-settings-category="playback"]').click();await marks('quality','lossless');
});
