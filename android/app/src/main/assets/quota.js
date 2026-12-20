(() => {
  try {
    if (location.protocol !== 'https:') return;
    if (window !== window.top) return;
    if (window.__museQuotaRuntimeInstalled) return;
    window.__museQuotaRuntimeInstalled = true;

    const initHost = (location.hostname || '').toLowerCase();
    const isMuseHost = initHost === 'muse.ai' || initHost.endsWith('.muse.ai');
    const origFetch = window.fetch;
    const authCheck = window.__museAuthCheck || { status: 'unknown', reason: '', checkedAt: 0, inflight: false };
    window.__museAuthCheck = authCheck;

    const markAuthInvalid = (reason) => {
      authCheck.status = 'invalid'; authCheck.reason = String(reason || 'unauthorized'); authCheck.checkedAt = Date.now();
      window.__museQuota = null; window.__museQuotaDetail = null;
      try { localStorage.removeItem('__muse_cached_quota__'); localStorage.removeItem('__muse_cached_quota_detail_v2__'); localStorage.removeItem('__muse_cached_quota_detail_v2_at__'); } catch (_) {}
    };
    const markAuthOk = () => { authCheck.status = 'ok'; authCheck.reason = ''; authCheck.checkedAt = Date.now(); };

    const setQuota = (text, pct) => {
      if (!text) return;
      const cleanPct = typeof pct === 'number' && Number.isFinite(pct) ? Math.max(0, Math.min(100, Math.round(pct))) : null;
      const obj = { text: String(text).slice(0, 48), pct: cleanPct };
      window.__museQuota = obj;
      try { localStorage.setItem('__muse_cached_quota__', JSON.stringify(obj)); } catch (_) {}
    };
    const saveDetail = (detail) => {
      if (!detail || !detail.planLabel) return;
      window.__museQuotaDetail = detail; window.__museQuotaDetailAt = Date.now();
      try { localStorage.setItem('__muse_cached_quota_detail_v2__', JSON.stringify(detail)); localStorage.setItem('__muse_cached_quota_detail_v2_at__', String(window.__museQuotaDetailAt)); } catch (_) {}
      const rem = typeof detail.planUsedPercent === 'number' ? Math.max(0, Math.min(100, 100 - detail.planUsedPercent)) : null;
      setQuota(detail.planValue || detail.planLabel, rem);
    };
    window.__museSaveDetail = saveDetail;

    const saveInviteCode = (raw) => {
      if (typeof raw !== 'string') return;
      const val = raw.trim();
      if (val.length < 4 || val.length > 180) return;
      window.__museInviteCode = val;
      try { localStorage.setItem('__muse_cached_invite_code__', val); } catch (_) {}
    };

    const mapMuseSub = (node) => {
      if (!node || typeof node !== 'object') return null;
      const s = (node.subscription && typeof node.subscription === 'object' && node.subscription.usage) ? node.subscription : node;
      const u = s.usage;
      if (!u || typeof u !== 'object') return null;
      if (!('state' in u) && !('percentUsed' in u) && !('percent_used' in u) && !('quotaStatus' in u) && !('quota_status' in u)) return null;
      const subType = s.subscriptionType || s.subscription_type || '';
      const tierName = (s.tier && typeof s.tier.name === 'string' && s.tier.name.trim()) || '';
      const planLabel = (typeof s.usageRowLabel === 'string' && s.usageRowLabel.trim()) || (typeof s.usage_row_label === 'string' && s.usage_row_label.trim()) || tierName || (subType === 'PAID' ? 'Paid plan' : subType === 'FREE' ? 'Free plan' : 'Base quota');
      const rawPct = typeof u.percentUsed === 'number' ? u.percentUsed : u.percent_used;
      const qStatus = u.quotaStatus || u.quota_status || '';
      let planUsedPercent = null;
      if (u.state !== 'UNLIMITED' && typeof rawPct === 'number' && Number.isFinite(rawPct)) planUsedPercent = Math.max(0, Math.min(100, Math.round(rawPct)));
      else if (qStatus === 'DEPLETED') planUsedPercent = 100;
      const rawVal = (typeof s.usageRowValueLabel === 'string' && s.usageRowValueLabel.trim()) || (typeof s.usage_row_value_label === 'string' && s.usage_row_value_label.trim()) || '';
      const planValue = rawVal || (u.state === 'UNLIMITED' ? 'Unlimited quota' : planUsedPercent !== null ? ('Used ' + planUsedPercent + '%') : qStatus === 'DEPLETED' ? 'Quota exhausted' : qStatus === 'LOW' ? 'Low quota' : 'Sufficient quota');
      let planSubtext = (typeof s.statusSubtitle === 'string' && s.statusSubtitle.trim()) || (typeof s.usageRowFooter === 'string' && s.usageRowFooter.trim()) || null;
      if (!planSubtext) {
        const rawReset = u.resetsAt ?? u.resets_at;
        if (typeof rawReset === 'number' && rawReset > 1000000000) {
          const d = new Date(rawReset > 100000000000 ? rawReset : rawReset * 1000);
          if (!Number.isNaN(d.getTime())) planSubtext = 'Resets on ' + (d.getMonth() + 1) + '/' + d.getDate();
        }
      }
      const topupVal = (typeof s.topupRowValueLabel === 'string' && s.topupRowValueLabel.trim()) || '';
      const topupBal = typeof s.topupBalance === 'number' ? s.topupBalance : s.topup_balance;
      const topupTot = typeof s.topupTotal === 'number' ? s.topupTotal : s.topup_total;
      let extraLabel = null, extraValue = null, extraSubtext = null, extraUsedPercent = null;
      if (topupVal || (typeof topupTot === 'number' && topupTot > 0)) {
        extraLabel = (typeof s.topupRowLabel === 'string' && s.topupRowLabel.trim()) || 'Extra usage quota';
        if (typeof topupTot === 'number' && topupTot > 0 && typeof topupBal === 'number') extraUsedPercent = Math.max(0, Math.min(100, Math.round(((topupTot - topupBal) / topupTot) * 100)));
        else if (topupVal) {
          const mp = topupVal.match(/(\d{1,3})\s*%/);
          if (mp) extraUsedPercent = Math.max(0, Math.min(100, parseInt(mp[1], 10)));
        }
        extraValue = topupVal || (extraUsedPercent !== null ? ('Used ' + extraUsedPercent + '%') : null);
        extraSubtext = 'Never expires';
      }
      return { planLabel, planValue, planSubtext, planUsedPercent, extraLabel, extraValue, extraSubtext, extraUsedPercent };
    };

    const SKIP_INSPECT_KEYS = new Set([
      'messages', 'message', 'conversation', 'conversations', 'turns', 'history', 'content', 'contents',
      'prompt', 'prompts', 'choices', 'parts', 'examples', 'samples', 'suggestions', 'tool_calls', 'toolCalls', 'delta', 'deltas',
      // Never inspect third-party connected mailboxes / OAuth integrations / MCP connectors as the Meta login email
      'integrations', 'integration', 'connectors', 'connector', 'connected_accounts', 'connectedAccounts',
      'linked_accounts', 'linkedAccounts', 'third_party_accounts', 'thirdPartyAccounts',
      'oauth_accounts', 'oauthAccounts', 'external_accounts', 'externalAccounts',
      'mailboxes', 'mailbox', 'mail_accounts', 'mailAccounts', 'gmail', 'smtp', 'imap',
      'connections', 'connection', 'apps', 'tools', 'plugins', 'mcp', 'mcp_servers', 'mcpServers',
      'channels', 'channel', 'webhooks', 'recipients', 'senders', 'emails', 'from', 'to', 'cc', 'bcc'
    ]);
    // Quota-only trim of the desktop inspectNode: identity/email/avatar extraction,
    // integration-node detection, and the remaining_credits text fallback are dropped
    // (none of them fed __museQuotaDetail; mapMuseSub was called unconditionally).
    const inspectNode = (node, depth, skipSub) => {
      if (!node || typeof node !== 'object' || depth > 10) return;
      if (Array.isArray(node)) { for (let i = 0; i < node.length && i < 30; i++) inspectNode(node[i], depth + 1, skipSub); return; }
      let nextSkip = Boolean(skipSub);
      if (!nextSkip) { const mapped = mapMuseSub(node); if (mapped) { saveDetail(mapped); nextSkip = true; } }
      const keys = Object.keys(node);
      for (let i = 0; i < keys.length && i < 40; i++) {
        const k = keys[i];
        if (SKIP_INSPECT_KEYS.has(k)) continue;
        const v = node[k];
        if (typeof v === 'string' && /^(?:invite_?code|referral_?code|invite_?link|referral_?link|share_?code)$/i.test(k)) {
          saveInviteCode(v);
        }
        if (v && typeof v === 'object') inspectNode(v, depth + 1, nextSkip);
      }
    };

    const inspectText = (txt) => {
      if (typeof txt !== 'string' || txt.length < 2 || txt.length > 600000) return;
      if (!/percent_used|percentUsed|quota_status|quotaStatus|usage_row_value_label|usageRowValueLabel|topup_balance|topupBalance|remaining_credits|credit_balance|out_of_credits|UNLIMITED|email|credits|allowance|balance|usage|tokens|billing|subscription|displayName|display_name|invite_?code|referral_?code|invite_?link|referral_?link/i.test(txt)) return;
      try { inspectNode(JSON.parse(txt), 0, false); return; } catch (_) {}
      const lines = txt.split('\n');
      for (let i = 0; i < lines.length && i < 400; i++) {
        const idx = lines[i].indexOf(':');
        if (idx > 0 && idx < 16) {
          const rest = lines[i].slice(idx + 1).trim();
          if (rest.startsWith('{') || rest.startsWith('[')) { try { inspectNode(JSON.parse(rest), 0, false); } catch (_) {} }
        }
      }
    };

    const scanTpChunk = (chunk) => {
      if (!Array.isArray(chunk)) return;
      for (let i = 0; i < chunk.length; i++) {
        const item = chunk[i];
        if (Array.isArray(item)) { scanTpChunk(item); continue; }
        if (typeof item === 'function') {
          let src = ''; try { src = Function.prototype.toString.call(item); } catch (_) { continue; }
          if (src.includes('fetchSubscriptionAction')) {
            const mAct = src.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
            if (mAct) window.__museSubActionId = mAct[1];
            if (i > 0 && typeof chunk[i - 1] === 'number') window.__museSubModId = chunk[i - 1];
          }
          if (src.includes('preloadHatchSettingsData')) {
            const mPre = src.match(/\.A\((\d+)\)\.then\(\(\{preloadHatchSettingsData\b/);
            if (mPre) window.__musePreloadModId = parseInt(mPre[1], 10);
          }
        }
      }
    };

    // Critical: Hook globalThis.TURBOPACK getter/setter AND push() at document_start so chunks loaded later are ALWAYS intercepted!
    if (isMuseHost) {
      try {
        const tpArr = Array.isArray(globalThis.TURBOPACK) ? globalThis.TURBOPACK : [];
        tpArr.forEach(scanTpChunk);
        const origArrPush = Array.prototype.push;
        tpArr.push = function(...items) {
          items.forEach(scanTpChunk);
          return origArrPush.apply(this, items);
        };
        let tpRuntime = (!Array.isArray(globalThis.TURBOPACK) && globalThis.TURBOPACK) ? globalThis.TURBOPACK : null;
        if (tpRuntime && typeof tpRuntime.push === 'function') {
          const origObjPush = tpRuntime.push.bind(tpRuntime);
          tpRuntime.push = function(...items) {
            items.forEach(scanTpChunk);
            return origObjPush(...items);
          };
        } else {
          Object.defineProperty(globalThis, 'TURBOPACK', {
            configurable: true,
            enumerable: true,
            get() { return tpRuntime || tpArr; },
            set(val) {
              if (val && typeof val === 'object' && !Array.isArray(val) && typeof val.push === 'function') {
                const origPush = val.push.bind(val);
                val.push = function(...items) {
                  items.forEach(scanTpChunk);
                  return origPush(...items);
                };
                tpRuntime = val;
                setTimeout(() => {
                  if (typeof window.__museRefreshBackendQuota === 'function') window.__museRefreshBackendQuota(false);
                }, 1200);
              } else {
                tpRuntime = val;
              }
            }
          });
        }
      } catch (_) {}

      window.__museVerifySession = async (force) => {
        if (authCheck.inflight) return;
        if (!force && authCheck.checkedAt && Date.now() - authCheck.checkedAt < 12000) return;
        const fetchFn = typeof origFetch === 'function' ? origFetch : window.fetch;
        if (typeof fetchFn !== 'function') return;
        authCheck.inflight = true;
        try {
          const r1 = await fetchFn.call(window, '/api/client-version', { credentials: 'same-origin', cache: 'no-store', headers: { Accept: 'application/json' } });
          if (r1 && r1.status === 401) { markAuthInvalid('client_version_401'); return; }
          if (r1 && r1.ok) {
            try { r1.clone().text().then(inspectText).catch(() => {}); } catch (_) {}
            const r2 = await fetchFn.call(window, '/api/auth/check', { method: 'POST', credentials: 'include', cache: 'no-store', headers: { Accept: 'application/json' } });
            if (r2 && (r2.status === 401 || r2.status === 403)) { markAuthInvalid('auth_check_' + r2.status); return; }
            if (r2 && r2.ok) { try { r2.clone().text().then(inspectText).catch(() => {}); } catch (_) {} markAuthOk(); return; }
          }
          authCheck.checkedAt = Date.now();
        } catch (_) { authCheck.checkedAt = Date.now(); }
        finally { authCheck.inflight = false; }
      };

      window.__museRefreshBackendQuota = async (force) => {
        if (window.__museQuotaInflight) return;
        if (!force && window.__museQuotaFetchedAt && Date.now() - window.__museQuotaFetchedAt < 90000) return;
        const tpGlobal = globalThis.TURBOPACK;
        if (!tpGlobal || Array.isArray(tpGlobal) || typeof tpGlobal.push !== 'function') return;
        window.__museQuotaInflight = true;
        try {
          if (!window.__museTp) {
            tpGlobal.push(['__muse_init__', 999999991, (ctx) => { window.__museTp = ctx; }]);
            tpGlobal.push(['__muse_run__', { otherChunks: [], runtimeModuleIds: [999999991] }]);
          }
          const tp = window.__museTp;
          if (!tp) return;
          if (!window.__museSubModId && !window.__musePreloadModId && !window.__museScriptsScanned) {
            window.__museScriptsScanned = true;
            for (const sc of Array.from(document.querySelectorAll('script[src*="/_next/static/"]'))) {
              if (!sc.src) continue;
              try {
                const txt = await origFetch.call(window, sc.src, { cache: 'force-cache' }).then((r) => r.text());
                const mPre = txt.match(/\.A\((\d+)\)\.then\(\(\{preloadHatchSettingsData\b/);
                if (mPre) window.__musePreloadModId = parseInt(mPre[1], 10);
                const mAct = txt.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
                if (mAct) window.__museSubActionId = mAct[1];
                if (window.__musePreloadModId && window.__museSubActionId) break;
              } catch (_) {}
            }
          }
          if (!window.__museSubModId && window.__musePreloadModId && typeof tp.A === 'function') {
            await tp.A(window.__musePreloadModId).catch(() => {});
          }
          if (window.__museSubModId && typeof tp.i === 'function') {
            const mod = tp.i(window.__museSubModId);
            const fn = mod && (mod.f || mod.default || Object.values(mod).find((x) => typeof x === 'function'));
            if (typeof fn === 'function') {
              const res = await fn({ includeAgreement: true });
              inspectNode(res, 0, true);
              const mapped = mapMuseSub(res);
              if (mapped) { markAuthOk(); window.__museQuotaFetchedAt = Date.now(); saveDetail(mapped); return; }
            }
          }
          let callServerFn = null;
          if (tp.c && typeof tp.c.values === 'function') {
            for (const m of tp.c.values()) { if (m && m.exports && typeof m.exports.callServer === 'function') { callServerFn = m.exports.callServer; break; } }
          }
          const aid = window.__museSubActionId || '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
          if (callServerFn && aid) {
            const res = await callServerFn(aid, [{ includeAgreement: true }]);
            inspectNode(res, 0, true);
            const mapped = mapMuseSub(res);
            if (mapped) { markAuthOk(); window.__museQuotaFetchedAt = Date.now(); saveDetail(mapped); }
          }
        } catch (err) {
          const msg = String(err && (err.message || err));
          if (/401|403|unauthenticated|unauthorized|authentication required|checkpoint/i.test(msg)) {
            markAuthInvalid('muse_sub_auth');
          }
        } finally {
          window.__museQuotaInflight = false;
        }
      };


      try {
        if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
          const origWriteText = navigator.clipboard.writeText.bind(navigator.clipboard);
          navigator.clipboard.writeText = function(text) {
            try {
              if (typeof text === 'string') {
                const t = text.trim();
                if (/muse\.ai\/(?:invite|r|ref|referral)\//i.test(t) ||
                    (/^[A-Z0-9_-]{5,24}$/i.test(t) && /invite|referral|gift|teman|undang/i.test(document.body && document.body.innerText || ''))) {
                  saveInviteCode(t);
                }
              }
            } catch (_) {}
            return origWriteText(text);
          };
        }
      } catch (_) {}

      if (typeof origFetch === 'function') {
        const prevFetch = window.fetch;
        window.fetch = function(...args) {
          const reqUrl = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
          const p = prevFetch.apply(this, args);
          p.then((res) => {
            try {
              let reqPath = null;
              try {
                const parsedUrl = new URL(reqUrl || '', location.origin);
                if (parsedUrl.origin === location.origin && parsedUrl.pathname.startsWith('/api/')) reqPath = parsedUrl.pathname;
              } catch (_) {}
              const ct = (res.headers && res.headers.get('content-type')) || '';
              if (reqPath && reqPath !== '/api/logout' && reqPath !== '/api/auth/checkpoint/terminate' && !reqPath.startsWith('/api/falco') && reqPath !== '/api/metaconfig/exposure_sessionless' && !reqPath.startsWith('/api/marketing/')) {
                if (res.status === 401) markAuthInvalid('http_401');
                else if (res.status === 403) {
                  if (reqPath === '/api/auth/check') markAuthInvalid('auth_check_403');
                  else if (ct.includes('json')) {
                    res.clone().text().then((body) => {
                      if (/"type"\s*:\s*"checkpointRequired"|"error"\s*:\s*"Authentication required"|"invalidation"/i.test(body)) markAuthInvalid('auth_403');
                    }).catch(() => {});
                  }
                } else if (res.ok && (reqPath === '/api/client-version' || reqPath === '/api/auth/check' || reqPath.startsWith('/api/messages') || reqPath.startsWith('/api/chat'))) {
                  markAuthOk();
                }
              }
              if (res.status !== 204 && !ct.includes('event-stream') && !ct.includes('ndjson') && !ct.includes('text/x-component') && (ct.includes('json') || ct.includes('text/plain'))) {
                res.clone().text().then(inspectText).catch(() => {});
              }
              if (reqUrl.includes('/api/chat') || reqUrl.includes('/api/messages')) {
                clearTimeout(window.__musePostChatTimer);
                window.__musePostChatTimer = setTimeout(() => {
                  if (typeof window.__museRefreshBackendQuota === 'function') window.__museRefreshBackendQuota(true);
                }, 8000);
              }
            } catch (_) {}
          }).catch(() => {});
          return p;
        };
      }

      const OrigWS = window.WebSocket;
      if (typeof OrigWS === 'function') {
        window.WebSocket = new Proxy(OrigWS, {
          construct(target, args, newTarget) {
            const ws = Reflect.construct(target, args, newTarget);
            ws.addEventListener('message', (ev) => {
              if (typeof ev.data === 'string') inspectText(ev.data);
            });
            return ws;
          }
        });
      }
    }
  } catch (_) {}
})();
