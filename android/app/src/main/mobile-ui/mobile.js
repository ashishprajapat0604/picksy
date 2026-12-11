/* Mobile additions are isolated from the original editor state and controls. */
(() => {
  'use strict';
  const make = (tag, cls, text) => {
    const node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined) node.textContent = text;
    return node;
  };
  const beta = () => make('span', 'mobile-beta', 'BETA');
  let toastTimer;
  function toast(text) {
    let node = document.querySelector('.mobile-toast');
    if (!node) {
      node = make('div', 'mobile-toast'); node.setAttribute('role', 'status');
      document.body.append(node);
    }
    node.hidden = false; node.textContent = text;
    clearTimeout(toastTimer); toastTimer = setTimeout(() => { node.hidden = true; }, 5000);
  }
  function button(label, run) {
    const node = make('button', 'btn btn-ghost', label); node.type = 'button';
    node.append(beta()); node.addEventListener('click', run); return node;
  }
  function dialog(title) {
    const node = make('dialog');
    const head = make('div', 'dlg-h'); const heading = make('h2', '', title);
    heading.id = 'mobile-dialog-' + Math.random().toString(36).slice(2);
    node.setAttribute('aria-labelledby',heading.id);
    const close = make('button', 'btn btn-icon', '×'); close.type = 'button';
    close.setAttribute('aria-label', 'Close'); close.style.marginLeft = 'auto';
    close.addEventListener('click', () => node.close());
    head.append(heading, beta(), close); const body = make('div', 'dlg-b');
    node.append(head, body); document.body.append(node);
    node.addEventListener('close', () => node.remove());
    node.showModal(); return {node, body};
  }
  const DRAFT_KEY = 'piksy-mobile-draft-v1';
  // Explicitly exclude files, API keys, job state and catalogues. A draft is a
  // configuration, never a second copy of the current video or provider setup.
  const draftKeys = ['preset','src','quality','mode','lenMin','lenMax','count','autoCount',
    'partLen','partLabel','podStyle','hostColor','guestColor','burn','layout','lang','pos',
    'style','accent','capColor','words','capSize','titleSize','posHi','posEn','hindiFont','latinFont',
    'showTitle','council','kit','aspect','fit','model','titleStyle','titleFont','titleColor',
    'logoScale','logoOpacity','piksyMark'];
  let initialDraft, draftReady = false, draftDirty = false, saveTimer, recovery, draftNotice;
  function storedDraft() {
    // The Android loopback port changes after a process restart, which changes
    // the WebView origin. Private native preferences keep drafts across ports.
    if (window.AndroidStudio && typeof AndroidStudio.readDraft === 'function') return AndroidStudio.readDraft();
    return localStorage.getItem(DRAFT_KEY);
  }
  function storeDraft(raw) {
    if (window.AndroidStudio && typeof AndroidStudio.saveDraft === 'function') AndroidStudio.saveDraft(raw);
    else localStorage.setItem(DRAFT_KEY,raw);
  }
  function forgetDraft() {
    if (window.AndroidStudio && typeof AndroidStudio.clearDraft === 'function') AndroidStudio.clearDraft();
    try { localStorage.removeItem(DRAFT_KEY); } catch { /* Native storage is independent of browser storage. */ }
  }
  function readDraft() {
    try {
      const raw = storedDraft();
      if (!raw || raw.length > 100000) return null;
      const value = JSON.parse(raw);
      return value && value.version === 1 && value.state && typeof value.state === 'object' ? value : null;
    } catch { return null; }
  }
  function snapshot() {
    const state = {};
    for (const key of draftKeys) state[key] = S[key];
    state.xy = JSON.parse(JSON.stringify(S.xy));
    return {version:1, savedAt:Date.now(), state, url:document.getElementById('url').value,
      brief:document.getElementById('brief').value, seriesTitle:document.getElementById('seriesTitle').value};
  }
  function saveDraft() {
    if (!draftReady) return;
    try {
      storeDraft(JSON.stringify(snapshot()));
      draftDirty = false;
      if (draftNotice) draftNotice.textContent = 'Changes saved on this phone.';
    } catch { if (draftNotice) draftNotice.textContent = 'Draft storage is unavailable.'; }
  }
  function scheduleDraft(event) {
    if (!draftReady || event.target.closest('dialog, header, .mobile-draft-recovery')) return;
    if (!event.target.closest('.shell')) return;
    draftDirty = true;
    if (recovery) { recovery.remove(); recovery = null; }
    clearTimeout(saveTimer); saveTimer = setTimeout(saveDraft, 350);
  }
  function restoreDraft(draft) {
    if (S.busy) { toast('Wait for the current task before restoring a draft.'); return; }
    // Only copy known fields of the original type. Corrupt or stale storage must
    // not overwrite the live editor's object references and run state.
    for (const key of draftKeys) {
      const value = draft.state[key];
      if (typeof value === typeof S[key] && (typeof value !== 'number' || Number.isFinite(value))) S[key] = value;
    }
    const allowed = {src:['online','local'], mode:['multi','best','hook','podcast','sequential'],
      layout:['single','dual'], lang:['hindi','english','hinglish'], pos:['top','middle','bottom','below'],
      posHi:['','top','middle','bottom','below'], posEn:['','top','middle','bottom','below'],
      aspect:['9:16','4:5','1:1','16:9'], fit:['fit','fill'], podStyle:['both','qa','guest']};
    for (const [key, values] of Object.entries(allowed)) if (!values.includes(S[key])) S[key] = initialDraft.state[key];
    for (const [key, values] of [['partLen',PART_LENS], ['lenMin',CLIP_LENS], ['lenMax',CLIP_LENS], ['capSize',CAP_SIZES]])
      if (!values.includes(S[key])) S[key] = initialDraft.state[key];
    if (S.lenMin >= S.lenMax) { S.lenMin = 20; S.lenMax = 40; }
    S.count = Math.min(80, Math.max(1, Math.round(S.count)));
    if (![0,1,2,3,4,5,6,8].includes(S.words)) S.words = 0;
    const qualities = [...document.getElementById('quality').options].map(option => option.value);
    if (!qualities.includes(S.quality)) S.quality = initialDraft.state.quality;
    for (const key of ['hostColor','guestColor','accent','capColor','titleColor'])
      if (S[key] && !/^#[0-9a-f]{6}$/i.test(S[key])) S[key] = initialDraft.state[key];
    if (S.styles.length && !S.styles.some(style => style.key === S.style)) S.style = 'outline';
    S.logoScale = Math.min(.6, Math.max(.03, S.logoScale));
    S.titleSize = Math.min(1.8, Math.max(.6, S.titleSize));
    S.logoOpacity = Math.min(1, Math.max(.05, S.logoOpacity));
    if (!Object.hasOwn(PRESETS, S.preset)) S.preset = 'custom';
    for (const key of ['cap','capEn','title','part','logo']) {
      const xy = draft.state.xy && draft.state.xy[key];
      S.xy[key] = xy && typeof xy === 'object' && Number.isFinite(xy.x) && Number.isFinite(xy.y)
        ? {x:Math.min(.98,Math.max(.02,xy.x)),y:Math.min(.98,Math.max(.02,xy.y))} : null;
    }
    for (const [id, key] of [['url','url'],['brief','brief'],['seriesTitle','seriesTitle']])
      document.getElementById(id).value = typeof draft[key] === 'string' ? draft[key].slice(0,20000) : '';
    S.seriesTitle = document.getElementById('seriesTitle').value;
    document.getElementById('quality').value = S.quality;
    for (const [id,key] of [['autoCnt','autoCount'],['partLabel','partLabel'],['burn','burn'],
      ['showTitle','showTitle'],['council','council'],['kit','kit'],['piksyMark','piksyMark']])
      document.getElementById(id).checked = S[key];
    for (const [id,key] of [['srcMode','src'],['clipModes','mode'],['layout','layout'],['lang','lang'],
      ['pos','pos'],['words','words'],['posHi','posHi'],['posEn','posEn'],['aspect','aspect'],['fit','fit'],['podStyle','podStyle']])
      press(id, String(S[key]));
    document.getElementById('srcOnline').hidden = S.src !== 'online';
    document.getElementById('srcLocal').hidden = S.src !== 'local';
    document.getElementById('qualityField').hidden = S.src !== 'online';
    document.getElementById('capOnly').hidden = !S.burn;
    document.getElementById('langField').hidden = S.layout === 'dual';
    document.getElementById('presetNote').textContent = PRESETS[S.preset].note;
    buildModels(); applyMode(); captionFields(); titleFields(); fitHelp(); paintPresets();
    buildFonts('hindiFonts', S.fonts.hindi, 'hindiFont');
    buildFonts('latinFonts', S.fonts.english, 'latinFont');
    buildFonts('titleFonts', S.fonts.english, 'titleFont');
    for (const [id,palette,key,label] of [['capSwatches',CAP_COLORS,'capColor','Caption colour'],
      ['swatches',ACCENTS,'accent','Highlight colour'],['titleSwatches',CAP_COLORS,'titleColor','Headline colour'],
      ['hostSwatches',CAP_COLORS,'hostColor','Host caption colour'],['guestSwatches',CAP_COLORS,'guestColor','Guest caption colour']])
      buildSwatches(id,palette,key,label);
    buildTitleStyles(); refreshStyles(); sync();
    if (S.step === STEPS.length - 1) renderSummary();
    if (recovery) { recovery.remove(); recovery = null; }
    saveDraft(); toast('Editor settings restored. Reselect a local video or logo if needed.');
  }
  function draftTools() {
    const {node, body} = dialog('Editor draft');
    body.classList.add('mobile-tools');
    body.append(make('p','help','Settings, source links and your brief are saved automatically on this phone. Video files, logos and AI keys are not stored in drafts.'));
    draftNotice = make('p','help',readDraft() ? 'A draft is saved on this phone.' : 'Your next edit will save a draft.');
    body.append(draftNotice);
    body.append(button('Restore saved settings', () => {
      const draft = readDraft(); if (!draft) return toast('There is no saved draft yet.');
      if (S.busy) return toast('Wait for the current task before restoring a draft.');
      node.close(); restoreDraft(draft);
    }));
    body.append(button('Save settings now', () => { saveDraft(); toast('Editor settings saved.'); }));
    body.append(button('Forget saved draft', () => {
      clearTimeout(saveTimer);
      draftDirty = false;
      try { forgetDraft(); if (recovery) { recovery.remove(); recovery = null; }
        draftNotice.textContent = 'Saved draft removed. Your next edit will start a new draft.';
      } catch { toast('Draft storage is unavailable.'); }
    }));
  }
  function beginDrafts() {
    initialDraft = snapshot();
    const draft = readDraft();
    if (draft) {
      recovery = make('div', 'mobile-draft-recovery'); recovery.setAttribute('role','status');
      const copy = make('div'); const title = make('b','','Continue your edit'); title.append(beta());
      copy.append(title, make('p','help','A saved draft is available. Files and logos must be chosen again.'));
      const actions = make('div','mobile-inline-actions');
      const restore = button('Restore', () => restoreDraft(draft));
      const dismiss = make('button','btn btn-ghost','Dismiss'); dismiss.type = 'button';
      dismiss.addEventListener('click', () => { recovery.remove(); recovery = null; });
      actions.append(restore,dismiss); recovery.append(copy,actions);
      document.querySelector('#sec-source > .lede').after(recovery);
    }
    draftReady = true;
    for (const type of ['input','change','click','pointerup','keyup']) document.addEventListener(type,scheduleDraft);
    addEventListener('pagehide', () => { if (draftDirty && !recovery) saveDraft(); });
    // Desktop boot focuses the first panel. The phone starts with its frame and
    // source visible together; later section changes retain the editor behavior.
    scrollTo({top:0,left:0,behavior:'instant'});
  }
  async function jobHistory() {
    const {node,body} = dialog('Recent tasks'); body.classList.add('mobile-history');
    const intro = make('p','help','Reopen completed clips and posting kits, or follow a task that is still processing.');
    const list = make('div','mobile-history-list'); list.setAttribute('aria-live','polite');
    const refresh = button('Refresh tasks',load); body.append(intro,refresh,list);
    async function load() {
      refresh.disabled = true; list.textContent = 'Loading tasks…';
      try {
        const response = await fetch('/api/mobile/jobs',{cache:'no-store'});
        if (!response.ok) throw new Error('Could not load recent tasks.');
        const data = await response.json(); list.textContent = '';
        const jobs = Array.isArray(data.jobs) ? data.jobs : [];
        if (!jobs.length) list.append(make('p','help','Your generated clips and tasks will appear here.'));
        for (const job of jobs) {
          if (typeof job.job_id !== 'string') continue;
          const row = make('div','mobile-history-row');
          const copy = make('div'); copy.append(make('b','',job.job_id));
          const state = {done:'Complete',running:'Processing',queued:'Queued',selected:'Selection ready',failed:'Stopped',cancelled:'Cancelled'}[job.status] || 'Saved';
          copy.append(make('p','help',state + ' · ' + (Number(job.clips)||0) + ' clips'));
          if (job.message) copy.append(make('p','help mobile-job-message',String(job.message)));
          const open = make('button','btn btn-ghost','Open'); open.type = 'button';
          open.setAttribute('aria-label','Open task ' + job.job_id);
          open.addEventListener('click', async () => {
            if (S.busy) return toast('Wait for the current task before opening another task.');
            open.disabled = true;
            try { await reopenJob(job.job_id); node.close(); }
            catch(error) { toast(error.message); }
            finally { open.disabled = false; }
          });
          row.append(copy,open); list.append(row);
        }
      } catch(error) { list.textContent = error.message; }
      finally { refresh.disabled = false; }
    }
    await load();
  }
  async function reopenJob(id) {
    const path = '/jobs/' + encodeURIComponent(id);
    const responses = await Promise.all([fetch(path,{cache:'no-store'}),fetch(path+'/clips',{cache:'no-store'})]);
    if (responses.some(r => !r.ok)) throw new Error('This task is no longer available.');
    const [job,list] = await Promise.all(responses.map(r => r.json()));
    if (S.busy) throw new Error('Wait for the current task before opening another task.');
    S.jobId = id; S.shown = new Set();
    document.getElementById('results').textContent = '';
    document.getElementById('results').hidden = true;
    document.getElementById('prog').hidden = true;
    goto(STEPS.length-1);
    const clips = Array.isArray(list.clips) ? list.clips : [];
    if (clips.length) showClips(clips);
    if (job.status === 'done' || list.complete) finish(clips.length);
    else if (job.status === 'running' || job.status === 'queued') {
      S.busy = true; document.getElementById('prog').hidden = false;
      setPhase(Math.max(0,phaseFor(job.message || '')),job.message || 'Processing…'); sync(); poll();
    } else {
      fail(job.message || 'This task stopped before rendering completed.');
      if (clips.length) loadKit();
    }
    document.getElementById('results').scrollIntoView({block:'start',behavior:'smooth'});
  }
  function mobilePolling() {
    // Android adds cancellation to the desktop job states. Use the same progress
    // and results renderers, and finish the UI for that terminal state too.
    poll = async function() {
      const id = S.jobId;
      if (!id || !S.busy) return;
      try {
        const response = await fetch('/jobs/' + encodeURIComponent(id),{cache:'no-store'});
        if (id !== S.jobId) return;
        if (response.status === 404) return fail('This task is no longer available.');
        if (!response.ok) throw new Error('Task status unavailable.');
        const job = await response.json();
        if (id !== S.jobId) return;
        const message = job.message || '';
        const phase = phaseFor(message);
        if (phase >= 0) setPhase(phase,message);
        else if (message) document.getElementById('progMsg').textContent = message;
        let list = {};
        try {
          const clipsResponse = await fetch('/jobs/' + encodeURIComponent(id) + '/clips',{cache:'no-store'});
          if (clipsResponse.ok) list = await clipsResponse.json();
        } catch { /* A terminal state must still clear the busy UI. */ }
        if (id !== S.jobId) return;
        const clips = Array.isArray(list.clips) ? list.clips : [];
        if (clips.length) showClips(clips);
        if (job.status === 'failed' || job.status === 'cancelled') {
          fail(message || (job.status === 'cancelled' ? 'Task cancelled. Finished clips remain available.' : 'This task failed.'));
          if (clips.length) loadKit();
          return;
        }
        if (list.total) document.getElementById('progMsg').textContent = `${list.ready || 0} of ${list.total} clips rendered…`;
        if (job.status === 'done' || list.complete) return finish(clips.length);
      } catch { /* Keep the original retry-on-transient-failure behavior. */ }
      if (id === S.jobId && S.busy) setTimeout(poll,1800);
    };
  }
  function nativeTextTools() {
    if (!window.AndroidStudio) return;
    if (typeof AndroidStudio.copyText === 'function') {
      // Keep the original posting-kit row and styling. Its desktop clipboard
      // fallback asks for Ctrl+C, which is replaced by the Android clipboard.
      const original = copyRow;
      copyRow = function(text) {
        const row = original(text), old = row.querySelector('button'), copy = old.cloneNode(true);
        old.replaceWith(copy);
        copy.addEventListener('click', () => {
          try {
            AndroidStudio.copyText(String(text)); copy.textContent = 'Copied'; copy.dataset.done = '1';
            setTimeout(() => { copy.textContent = 'Copy'; copy.dataset.done = '0'; },1700);
          } catch { toast('Could not copy this text. Press and hold the text to select it.'); }
        });
        return row;
      };
    }
    document.addEventListener('click',async event => {
      const link = event.target.closest('a[download]');
      if (!link || typeof AndroidStudio.saveText !== 'function') return;
      const url = new URL(link.href,location.href);
      const post = url.origin === location.origin && /^\/jobs\/[^/]+\/clips\/[^/]+\/post$/.test(url.pathname);
      if (!post && url.protocol !== 'blob:') return;
      event.preventDefault();
      try {
        const response = await fetch(url.href);
        if (!response.ok) throw new Error('Could not read this text export.');
        const blob = await response.blob();
        if (blob.size > 1048576 || (!post && !/^(text\/|application\/(json|xml))/.test(blob.type)))
          throw new Error('This export cannot be saved as text.');
        const match = (response.headers.get('Content-Disposition') || '').match(/filename="?([^";]+)"?/i);
        const name = link.getAttribute('download') || (match && match[1]) || (post ? decodeURIComponent(url.pathname.split('/').at(-2)).replace(/\.mp4$/i,'')+'_POST.txt' : 'Piksy-export.txt');
        AndroidStudio.saveText(name.replace(/[\\/]/g,'_').slice(0,240),await blob.text(),blob.type || 'text/plain');
      } catch(error) { toast(error.message); }
    },true);
  }
  async function deviceInfo() {
    const {body} = dialog('On this phone');
    body.append(make('p', 'help', 'FFmpeg processes your video on this device. Transcription and AI selection use the providers you set up in Keys.'));
    try {
      const response = await fetch('/api/mobile/info', {cache:'no-store'});
      if (!response.ok) throw new Error('Could not read the processing engine.');
      const info = await response.json(); const list = make('dl', 'mobile-info');
      for (const [label, value] of [
        ['Engine', info.engine || 'FFmpeg + libass'], ['FFmpeg', info.ffmpeg_version],
        ['Android', info.android_version], ['Device', info.device], ['Version', info.app_version],
        ['On-device AI', info.on_device_ai],
        ['Free space', Number.isFinite(info.free_bytes) ? (info.free_bytes/1073741824).toFixed(1)+' GB' : null]
      ]) {
        if (value == null) continue;
        const row = make('div'); row.append(make('dt','',label), make('dd','',String(value))); list.append(row);
      }
      body.append(list);
    } catch (error) { body.append(make('p', 'help', error.message)); }
  }
  function tools() {
    const {node, body} = dialog('Studio tools'); body.classList.add('mobile-tools');
    body.append(button('Edit layout', () => { node.close(); if (openLayout) openLayout(); else scrollTo({top:0,left:0,behavior:'smooth'}); }));
    body.append(button('Recent tasks', () => { node.close(); jobHistory(); }));
    body.append(button('Editor draft', () => { node.close(); draftTools(); }));
    body.append(button('Saved clips', () => {
      if (window.AndroidStudio) { node.close(); window.AndroidStudio.openLibrary(); }
      else toast('Saved clips are available in the Android app.');
    }));
    body.append(button('Device & engine', () => { node.close(); deviceInfo(); }));
    const cookieInput = make('input'); cookieInput.type = 'file'; cookieInput.accept = '.txt,text/plain'; cookieInput.hidden = true;
    body.append(button('Import download cookies', () => cookieInput.click()), cookieInput);
    body.append(make('p','help','Optional: import a Netscape cookies.txt file for video links that need your signed-in session. It stays in private app storage.'));
    cookieInput.addEventListener('change', async () => {
      if (!cookieInput.files[0]) return;
      const data = new FormData(); data.append('file', cookieInput.files[0]);
      try {
        const response = await fetch('/api/mobile/cookies', {method:'POST',body:data});
        if (!response.ok) throw new Error((await response.json()).detail || 'Cookie import failed.');
        toast('Download cookies imported.'); node.close();
      } catch(error) { toast(error.message); }
    });
    body.append(button('Stop current task', async () => {
      try {
        const response = await fetch('/api/mobile/cancel', {method:'POST'});
        if (!response.ok) throw new Error('Could not stop this task.');
        toast('Stopping the current task…'); node.close();
      } catch(error) { toast(error.message); }
    }));
  }
  function start() {
    document.documentElement.classList.add('android-studio');
    try {
      const theme = window.AndroidStudio && typeof AndroidStudio.readTheme === 'function' ? AndroidStudio.readTheme() : null;
      if (theme === 'dark' || theme === 'light') applyTheme(theme,false);
      else if (!localStorage.getItem('shortsai-theme')) applyTheme('dark',false);
    } catch { /* Theme still works without storage. */ }
    document.getElementById('themeBtn').addEventListener('click', () => {
      if (window.AndroidStudio && typeof AndroidStudio.saveTheme === 'function')
        AndroidStudio.saveTheme(document.documentElement.dataset.theme);
    });
    document.querySelector('.brand').append(beta());
    const more = make('button', 'btn btn-ghost btn-icon', '⋯'); more.type = 'button';
    more.setAttribute('aria-label','Studio tools, beta features'); more.addEventListener('click',tools);
    document.querySelector('body > header').append(more);
    const source = document.querySelector('#sec-source > .lede');
    source.textContent = 'Paste a link or choose a video from your phone. All video processing stays on this device.';
    const tree = document.createTreeWalker(document.querySelector('.shell'), NodeFilter.SHOW_TEXT);
    const texts = []; while(tree.nextNode()) texts.push(tree.currentNode);
    for(const text of texts) if(text.textContent.includes('this computer')) text.textContent = text.textContent.replaceAll('this computer','this phone');
    nativeTextTools();
    layoutEditor();
    mobilePolling();
    // The original editor loads fonts and model availability asynchronously.
    // Wait for its rail rather than race those defaults when restoring a draft.
    const ready = () => {
      if (document.querySelectorAll('#rail .step').length === STEPS.length) beginDrafts();
      else setTimeout(ready,100);
    };
    ready();
  }

  /* Full-screen layout editor. The inline preview is too small to place anything
     with a finger, so tapping it opens the Studio's OWN preview canvas full-screen:
     the same node, moved, so captions, fonts and sizes are exactly what the renderer
     burns. One finger moves the selected overlay; two fingers anywhere resize it.
     Every change writes the same S fields as the original controls. */
  let openLayout = null;
  function layoutEditor() {
    const canvas = document.getElementById('canvas');
    const box = canvas && canvas.parentElement;
    if (!box || typeof renderPreview !== 'function' || typeof CAP_SIZES === 'undefined') return;
    const ITEMS = [
      {key:'logo', id:'pvLogo', label:'Logo'},
      {key:'title', id:'pvTitle', label:'Headline'},
      {key:'cap', id:'pvCap', label:'Captions'},
      {key:'capEn', id:'pvCap2', label:'English line'},
      {key:'part', id:'pvPart', label:'Part label'},
    ];
    const clampTo = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
    const nearestCap = (v) => CAP_SIZES.reduce((best, step) =>
      Math.abs(step - v) < Math.abs(best - v) ? step : best, CAP_SIZES[0]);
    const captionSize = {
      min:.6, max:1.8, initial:1, get:() => S.capSize,
      set:(v) => { S.capSize = nearestCap(clampTo(v, .6, 1.8)); },
      step:(d) => CAP_SIZES[clampTo(CAP_SIZES.indexOf(nearestCap(S.capSize)) + d, 0, CAP_SIZES.length - 1)],
      text:() => 'Caption size ' + Math.round(S.capSize * 100) + '%',
    };
    const SIZES = {
      logo:{min:.03, max:.6, initial:.18, get:() => S.logoScale,
        set:(v) => { S.logoScale = Math.round(clampTo(v, .03, .6) * 200) / 200; },
        step:(d) => S.logoScale + d * .02,
        text:() => 'Logo ' + Math.round(S.logoScale * 100) + '% of the width'},
      title:{min:.6, max:1.8, initial:1, get:() => S.titleSize,
        set:(v) => { S.titleSize = Math.round(clampTo(v, .6, 1.8) * 20) / 20; },
        step:(d) => S.titleSize + d * .1,
        text:() => 'Headline size ' + Math.round(S.titleSize * 100) + '%'},
      cap:captionSize,
      capEn:captionSize,   // one caption size drives both tracks, as in the renderer
    };

    const root = make('div', 'mobile-layout'); root.hidden = true;
    root.setAttribute('role', 'dialog'); root.setAttribute('aria-modal', 'true');
    root.setAttribute('aria-label', 'Edit layout');
    const top = make('div', 'ml-top'); const heading = make('div', 'ml-title');
    heading.append(make('b', '', 'Edit layout'), make('span', '', 'Drag to move · pinch with two fingers to resize'));
    const done = make('button', 'btn btn-primary ml-done', 'Done'); done.type = 'button';
    top.append(heading, done);
    const stage = make('div', 'ml-stage');
    const sheet = make('div', 'ml-sheet');
    const chips = make('div', 'ml-chips'); chips.setAttribute('role', 'toolbar');
    chips.setAttribute('aria-label', 'Choose what to edit');
    const sizeRow = make('div', 'ml-size');
    const minus = make('button', 'btn btn-ghost ml-step', '−'); minus.type = 'button';
    minus.setAttribute('aria-label', 'Smaller');
    const value = make('span', 'ml-value'); value.setAttribute('aria-live', 'polite');
    const plus = make('button', 'btn btn-ghost ml-step', '+'); plus.type = 'button';
    plus.setAttribute('aria-label', 'Bigger');
    sizeRow.append(minus, value, plus);
    const actions = make('div', 'ml-actions');
    const center = make('button', 'btn btn-ghost', 'Center'); center.type = 'button';
    const reset = make('button', 'btn btn-ghost', 'Reset'); reset.type = 'button';
    const zones = make('button', 'btn btn-ghost', 'Safe zones'); zones.type = 'button';
    zones.setAttribute('aria-pressed', 'true');
    actions.append(center, reset, zones);
    sheet.append(chips, sizeRow, actions);
    root.append(top, stage, sheet);
    document.body.append(root);

    // Where Reels / Shorts draw their own buttons and text over the video.
    const safe = make('div', 'ml-safe'); safe.setAttribute('aria-hidden', 'true');
    safe.append(make('div', 'ml-zone ml-zone-top'), make('div', 'ml-zone ml-zone-side'),
      make('div', 'ml-zone ml-zone-bottom', 'Reels / Shorts buttons cover this area'));
    const guide = make('div', 'ml-guide'); guide.hidden = true; guide.setAttribute('aria-hidden', 'true');

    let open = false, selected = 'cap', home = null;
    const pointers = new Map();
    let drag = null, pinch = null, pinched = false;
    const itemOf = (key) => ITEMS.find((item) => item.key === key);
    const keyOf = (node) => (ITEMS.find((item) => item.id === node.id) || {}).key;
    const shown = () => ITEMS.filter((item) => {
      const node = document.getElementById(item.id); return node && !node.hidden;
    });
    const fraction = (e) => {
      const r = canvas.getBoundingClientRect();
      return {x:(e.clientX - r.left) / r.width, y:(e.clientY - r.top) / r.height};
    };
    const centreOf = (node) => ({x:parseFloat(node.style.left) / 100, y:parseFloat(node.style.top) / 100});
    const spread = () => {
      const [a, b] = [...pointers.values()]; return Math.hypot(a.x - b.x, a.y - b.y) || 1;
    };

    function markDraft() {
      if (!draftReady) return;
      draftDirty = true; clearTimeout(saveTimer); saveTimer = setTimeout(saveDraft, 350);
    }
    function commit() { if (typeof sync === 'function') sync(); else renderPreview(); markDraft(); }
    function refresh() {
      renderPreview();
      for (const item of ITEMS) {
        const node = document.getElementById(item.id);
        // An attribute, not a class: renderPreview() rewrites each overlay's className.
        if (node) node.toggleAttribute('data-ml-sel', open && item.key === selected);
      }
      for (const chip of chips.children) chip.setAttribute('aria-pressed', String(chip.dataset.key === selected));
      const size = SIZES[selected];
      minus.disabled = !size || size.get() <= size.min + 1e-6;
      plus.disabled = !size || size.get() >= size.max - 1e-6;
      value.textContent = size ? size.text() : 'This label has a fixed size';
      center.disabled = reset.disabled = !itemOf(selected);
    }
    function select(key) { if (key) { selected = key; refresh(); } }
    function buildChips() {
      chips.replaceChildren();
      for (const item of shown()) {
        const chip = make('button', 'ml-chip', item.label); chip.type = 'button'; chip.dataset.key = item.key;
        chip.addEventListener('click', () => select(item.key)); chips.append(chip);
      }
    }

    // Capture phase on the canvas: the original one-finger drag on each overlay never
    // sees editor touches, so it cannot fight the pinch or jump the overlay.
    canvas.addEventListener('pointerdown', (e) => {
      if (!open) return;
      e.preventDefault(); e.stopPropagation();
      pointers.set(e.pointerId, {x:e.clientX, y:e.clientY});
      try { canvas.setPointerCapture(e.pointerId); } catch { /* The pointer already lifted. */ }
      if (pointers.size === 1) {
        const node = e.target.closest('.ov');
        const key = node && keyOf(node);
        if (key) {
          select(key);
          const at = fraction(e), c = centreOf(node);
          drag = {id:e.pointerId, key, dx:at.x - c.x, dy:at.y - c.y};
        }
      } else if (pointers.size === 2 && SIZES[selected]) {
        drag = null; pinched = true;
        pinch = {spread:spread(), start:SIZES[selected].get()};
      }
    }, true);
    canvas.addEventListener('pointermove', (e) => {
      if (!open || !pointers.has(e.pointerId)) return;
      e.preventDefault(); e.stopPropagation();
      pointers.set(e.pointerId, {x:e.clientX, y:e.clientY});
      if (pinch && pointers.size >= 2) {
        SIZES[selected].set(pinch.start * spread() / pinch.spread); refresh(); return;
      }
      // After a pinch the remaining finger must not drag the overlay to itself.
      if (!drag || pinched || drag.id !== e.pointerId) return;
      const at = fraction(e);
      let x = clampTo(at.x - drag.dx, .02, .98);
      const y = clampTo(at.y - drag.dy, .02, .98);
      const snapped = Math.abs(x - .5) < .025;
      if (snapped) x = .5;
      guide.hidden = !snapped;
      S.xy[drag.key] = {x, y};
      refresh();
    }, true);
    const lift = (e) => {
      if (!pointers.delete(e.pointerId)) return;
      if (pointers.size < 2) pinch = null;
      if (pointers.size === 0) {
        const changed = Boolean(drag) || pinched;
        drag = null; pinched = false; guide.hidden = true;
        if (changed) commit();
      }
    };
    canvas.addEventListener('pointerup', lift, true);
    canvas.addEventListener('pointercancel', lift, true);

    const stepSize = (d) => {
      const size = SIZES[selected]; if (!size) return;
      size.set(size.step(d)); refresh(); commit();
    };
    minus.addEventListener('click', () => stepSize(-1));
    plus.addEventListener('click', () => stepSize(1));
    center.addEventListener('click', () => {
      const item = itemOf(selected); if (!item) return;
      S.xy[selected] = {x:.5, y:centreOf(document.getElementById(item.id)).y || .5};
      refresh(); commit();
    });
    reset.addEventListener('click', () => {
      if (!itemOf(selected)) return;
      S.xy[selected] = null;
      if (SIZES[selected]) SIZES[selected].set(SIZES[selected].initial);
      refresh(); commit();
    });
    zones.addEventListener('click', () => {
      const on = zones.getAttribute('aria-pressed') !== 'true';
      zones.setAttribute('aria-pressed', String(on)); safe.hidden = !on;
    });

    function openEditor() {
      if (open) return;
      const items = shown();
      if (!items.length) { toast('Turn on captions, a headline or a logo first.'); return; }
      open = true;
      home = {parent:box.parentNode, next:box.nextSibling};
      stage.append(box);
      const footage = canvas.querySelector('.video');
      canvas.insertBefore(safe, footage ? footage.nextSibling : canvas.firstChild);
      canvas.append(guide);
      buildChips();
      selected = (items.find((item) => item.key === selected) || items[0]).key;
      root.hidden = false;
      document.documentElement.classList.add('ml-open');
      history.pushState({piksyLayout:true}, '');
      requestAnimationFrame(refresh);
      done.focus();
    }
    function closeEditor() {
      if (!open) return;
      open = false; pointers.clear(); drag = pinch = null; pinched = false;
      safe.remove(); guide.remove();
      home.parent.insertBefore(box, home.next);
      root.hidden = true;
      document.documentElement.classList.remove('ml-open');
      commit(); refresh();
    }
    // Android's back button closes the editor rather than leaving the Studio.
    done.addEventListener('click', () => {
      if (history.state && history.state.piksyLayout) history.back(); else closeEditor();
    });
    addEventListener('popstate', () => { if (open) closeEditor(); });

    // The inline preview becomes one big "edit" target: dragging inside it was the
    // fiddly part, so a touch there opens the editor instead.
    box.setAttribute('role', 'button'); box.tabIndex = 0;
    box.setAttribute('aria-label', 'Edit layout: move and resize captions, headline and logo');
    box.addEventListener('pointerdown', (e) => { if (!open) { e.preventDefault(); e.stopPropagation(); } }, true);
    box.addEventListener('click', () => { if (!open) openEditor(); });
    box.addEventListener('keydown', (e) => {
      if (!open && (e.key === 'Enter' || e.key === ' ')) { e.preventDefault(); openEditor(); }
    });
    const resetButton = document.getElementById('resetXY');
    if (resetButton) {
      const edit = make('button', 'btn btn-sm btn-block ml-launch', 'Edit layout · drag & pinch');
      edit.type = 'button'; edit.addEventListener('click', openEditor); resetButton.before(edit);
    }
    openLayout = openEditor;
  }
  if(document.readyState === 'loading') document.addEventListener('DOMContentLoaded',start,{once:true}); else start();
})();
