package app.nasaqdeck.android.pro.browser

import org.json.JSONObject

/**
 * Injected JavaScript DOM agent for the built-in Pro AI Browser.
 * Operates directly on the live DOM inside WebView (React/Vue/Angular compatible),
 * collects console errors, detects CAPTCHA/2FA, and safely hooks login/signup submissions
 * into ProSecretsVault.
 */
object ProBrowserDomScript {

    val INSTALL_HOOKS_JS = """
        (function() {
            try { Object.defineProperty(navigator, 'webdriver', { get: function() { return undefined; } }); } catch (_) {}
            if (window.__nasaqHooksInstalled) return;
            window.__nasaqHooksInstalled = true;
            window.__nasaqErrors = window.__nasaqErrors || [];

            function pushErr(msg) {
                try {
                    var s = String(msg || '').slice(0, 220);
                    if (!s) return;
                    window.__nasaqErrors.push(s);
                    if (window.__nasaqErrors.length > 25) window.__nasaqErrors.shift();
                } catch (_) {}
            }

            window.addEventListener('error', function(e) {
                pushErr('ERR: ' + (e.message || 'script error'));
            });
            window.addEventListener('unhandledrejection', function(e) {
                pushErr('PROMISE: ' + (e.reason && e.reason.message ? e.reason.message : String(e.reason || 'rejected')));
            });

            var origErr = console.error;
            console.error = function() {
                try {
                    var args = Array.prototype.slice.call(arguments).map(function(a) {
                        if (typeof a === 'object' && a !== null) {
                            try { return JSON.stringify(a).slice(0, 120); } catch (_) { return String(a); }
                        }
                        return String(a);
                    }).join(' ');
                    pushErr(args);
                } catch (_) {}
                return origErr.apply(console, arguments);
            };

            function isMaskedTok(val) {
                if (!val) return true;
                var s = String(val);
                return s.length < 18 || s.indexOf('...') !== -1 || s.indexOf('\u2026') !== -1 || s.indexOf('***') !== -1 || s.indexOf('\u2022\u2022\u2022') !== -1;
            }

            function extractToken(text) {
                try {
                    if (!text) return '';
                    var tokRegex = /(ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{24,}|AIza[0-9A-Za-z_-]{30,}|sk-proj-[A-Za-z0-9_-]{20,}|sk-ant-[A-Za-z0-9_-]{20,}|sk-or-v1-[A-Za-z0-9_-]{20,}|sk-[A-Za-z0-9_-]{24,}|AQ\.[A-Za-z0-9_-]{20,}|gsk_[A-Za-z0-9_-]{20,}|xai-[A-Za-z0-9_-]{20,}|rnd_[A-Za-z0-9_-]{16,}|sbp_[A-Za-z0-9_-]{20,}|hf_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|glpat-[A-Za-z0-9_-]{20,}|npm_[A-Za-z0-9]{24,}|vercel_[A-Za-z0-9_-]{20,}|eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}|\b\d{8,11}:[A-Za-z0-9_-]{35}\b)/;
                    var m = String(text).match(tokRegex);
                    if (!m) return '';
                    return isMaskedTok(m[0]) ? '' : m[0];
                } catch (_) { return ''; }
            }

            function emitCopiedKey(rawText) {
                try {
                    var tok = extractToken(rawText);
                    if (!tok) return;
                    if (window.NasaqVaultBridge && window.NasaqVaultBridge.onCopiedKey) {
                        window.NasaqVaultBridge.onCopiedKey(tok, location.hostname || '', location.href || '');
                    } else {
                        sendSecretPayload('', '', '', tok);
                    }
                } catch (_) {}
            }

            // Hook navigator.clipboard.writeText so "Copy API key" buttons capture the FULL unmasked key immediately
            try {
                if (navigator.clipboard && navigator.clipboard.writeText && !navigator.clipboard.__nasaqHooked) {
                    var origWriteText = navigator.clipboard.writeText.bind(navigator.clipboard);
                    navigator.clipboard.writeText = function(text) {
                        emitCopiedKey(text);
                        return origWriteText(text);
                    };
                    navigator.clipboard.__nasaqHooked = true;
                }
            } catch (_) {}

            function sendSecretPayload(email, username, password, token) {
                try {
                    if (!window.NasaqVaultBridge || !window.NasaqVaultBridge.onFormSecret) return;
                    if (!(password || token || (email && username))) return;
                    var sig = [location.hostname, email || '', username || '', password ? password.length : 0, token ? token.slice(0, 8) + ':' + token.length : ''].join('|');
                    if (window.__nasaqLastSecretSig === sig) return;
                    window.__nasaqLastSecretSig = sig;
                    window.NasaqVaultBridge.onFormSecret(JSON.stringify({
                        url: location.href,
                        host: location.hostname,
                        title: document.title || location.hostname,
                        email: email || '',
                        username: username || '',
                        password: password || '',
                        token: token || ''
                    }));
                } catch (_) {}
            }

            function detectAndSendFormSecrets(root) {
                try {
                    if (!window.NasaqVaultBridge || !window.NasaqVaultBridge.onFormSecret) return;
                    var scope = root || document;
                    var inputs = scope.querySelectorAll('input, textarea');
                    var email = '', username = '', password = '', token = '';
                    for (var i = 0; i < inputs.length; i++) {
                        var el = inputs[i];
                        var v = (el.value || '').trim();
                        if (!v) continue;
                        var tag = (el.tagName || '').toLowerCase();
                        var t = (el.type || '').toLowerCase();
                        var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.placeholder || '') + ' ' + (el.getAttribute('autocomplete') || '')).toLowerCase();
                        var foundTok = extractToken(v);
                        if (foundTok && !token) token = foundTok;
                        if (tag === 'input' && t === 'password' && v.length >= 3) {
                            password = v;
                        } else if ((t === 'email' || meta.indexOf('email') !== -1 || (v.indexOf('@') > 0 && v.indexOf('.') > 0 && v.indexOf(' ') === -1)) && !email) {
                            email = v;
                        } else if ((meta.indexOf('user') !== -1 || meta.indexOf('login') !== -1 || meta.indexOf('account') !== -1) && !username && v.length >= 2) {
                            username = v;
                        }
                    }
                    sendSecretPayload(email, username, password, token);
                } catch (_) {}
            }

            document.addEventListener('submit', function(e) {
                detectAndSendFormSecrets(e.target || document);
            }, true);

            document.addEventListener('change', function(e) {
                var target = e.target;
                if (!target) return;
                var tag = (target.tagName || '').toLowerCase();
                if (tag === 'input' || tag === 'textarea') {
                    detectAndSendFormSecrets(target.form || document);
                }
            }, true);

            document.addEventListener('blur', function(e) {
                var target = e.target;
                if (!target) return;
                var tag = (target.tagName || '').toLowerCase();
                if (tag === 'input' || tag === 'textarea') {
                    var tok = extractToken(target.value || '');
                    if (tok) {
                        sendSecretPayload('', '', '', tok);
                    } else if ((target.type || '').toLowerCase() === 'password' && (target.value || '').trim().length >= 3) {
                        detectAndSendFormSecrets(target.form || document);
                    }
                }
            }, true);

            document.addEventListener('copy', function() {
                try {
                    if (!window.NasaqVaultBridge) return;
                    var sel = (window.getSelection ? String(window.getSelection() || '') : '').trim();
                    emitCopiedKey(sel);
                } catch (_) {}
            }, true);

            document.addEventListener('click', function(e) {
                try {
                    var btn = e.target && e.target.closest ? e.target.closest('button,input[type=submit],a[role=button]') : null;
                    if (!btn) return;
                    var lbl = ((btn.innerText || btn.value || btn.getAttribute('aria-label') || '') + '').toLowerCase();
                    if (/sign\s?in|log\s?in|sign\s?up|register|create\s?account|continue|next|submit|save|copy|generate|create\s?key|دخول|تسجيل|إنشاء|متابعة|حفظ|نسخ/.test(lbl)) {
                        detectAndSendFormSecrets(btn.form || document);
                        var container = btn.closest('div,section,form,dialog,[role="dialog"]') || document;
                        var textTok = extractToken((container.innerText || '').slice(0, 6000));
                        if (textTok) sendSecretPayload('', '', '', textTok);
                    }
                } catch (_) {}
            }, true);
        })();
    """.trimIndent()

    val SCAN_DOM_JS = """
        (function() {
            try {
                function isVisible(el) {
                    if (!el || !el.getBoundingClientRect) return false;
                    var st = window.getComputedStyle(el);
                    if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') === 0) return false;
                    var r = el.getBoundingClientRect();
                    return r.width > 4 && r.height > 4 && r.bottom > -20 && r.top < (window.innerHeight + 600);
                }

                function findNearLabel(el) {
                    var lbl = '';
                    try {
                        if (el.id) {
                            var f = document.querySelector('label[for="' + el.id.replace(/"/g, '\\"') + '"]');
                            if (f && f.innerText) return f.innerText.trim().slice(0, 60);
                        }
                        var pl = el.closest('label');
                        if (pl && pl.innerText) return pl.innerText.trim().slice(0, 60);
                        var aria = el.getAttribute('aria-label') || el.getAttribute('aria-labelledby');
                        if (aria) {
                            var ref = document.getElementById(aria);
                            return (ref ? ref.innerText : aria).trim().slice(0, 60);
                        }
                        var prev = el.previousElementSibling;
                        if (prev && prev.innerText && prev.innerText.trim().length <= 45) {
                            return prev.innerText.trim().slice(0, 60);
                        }
                        var parent = el.parentElement;
                        if (parent && parent.previousElementSibling) {
                            var pt = (parent.previousElementSibling.innerText || '').trim();
                            if (pt && pt.length <= 50) return pt;
                        }
                    } catch (_) {}
                    return lbl;
                }

                // Clear stale temporary ids so dynamic SPA re-renders never collide
                try {
                    document.querySelectorAll('[data-nasaq-id]').forEach(function(oldEl) {
                        oldEl.removeAttribute('data-nasaq-id');
                    });
                } catch (_) {}
                var selectors = 'a[href],button,input,textarea,select,[role="button"],[role="link"],[role="tab"],[role="menuitem"],[role="checkbox"],[role="option"],[role="textbox"],[contenteditable="true"],[data-testid]';
                var rawEls = document.querySelectorAll(selectors);
                var items = [];
                var seen = new Set();
                var nextId = 1;
                var vw = Math.max(window.innerWidth || 1, 1);
                var vh = Math.max(window.innerHeight || 1, 1);

                for (var i = 0; i < rawEls.length && items.length < 110; i++) {
                    var el = rawEls[i];
                    if (seen.has(el)) continue;
                    var tag = (el.tagName || '').toLowerCase();
                    if (tag === 'input' && (el.type || '').toLowerCase() === 'hidden') continue;
                    if (!isVisible(el)) continue;
                    seen.add(el);

                    var r = el.getBoundingClientRect();
                    el.setAttribute('data-nasaq-id', String(nextId));
                    var type = (el.getAttribute('type') || '').toLowerCase();
                    var isPass = (tag === 'input' && type === 'password');
                    var isEditable = tag === 'input' || tag === 'textarea' || tag === 'select' || el.getAttribute('contenteditable') === 'true' || el.getAttribute('role') === 'textbox';
                    var val = '';
                    if (isPass) {
                        val = el.value ? '[PASSWORD_SET len=' + el.value.length + ']' : '';
                    } else if (tag === 'input' || tag === 'textarea') {
                        val = (el.value || '').trim().slice(0, 70);
                    } else if (tag === 'select') {
                        val = (el.options && el.selectedIndex >= 0 && el.options[el.selectedIndex])
                            ? (el.options[el.selectedIndex].text || el.value || '').slice(0, 50)
                            : '';
                    }
                    var txt = ((el.innerText || el.textContent || '') + '').replace(/\s+/g, ' ').trim().slice(0, 75);
                    if (isEditable && tag !== 'select' && el.tagName.toLowerCase() !== 'button') {
                        txt = '';
                    }
                    var nearLbl = findNearLabel(el);
                    var opts = undefined;
                    if (tag === 'select' && el.options) {
                        opts = [];
                        for (var o = 0; o < Math.min(el.options.length, 12); o++) {
                            opts.push((el.options[o].text || el.options[o].value || '').trim().slice(0, 32));
                        }
                    }

                    var obj = {
                        id: nextId,
                        tag: tag,
                        type: type,
                        editable: isEditable,
                        disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true',
                        checked: !!el.checked,
                        text: txt,
                        hint: (el.getAttribute('placeholder') || '').slice(0, 45),
                        aria: (el.getAttribute('aria-label') || '').slice(0, 45),
                        name: (el.getAttribute('name') || el.id || '').slice(0, 32),
                        nearLabel: nearLbl,
                        val: val,
                        x: Math.round(((r.left + r.width / 2) / vw) * 100) / 100,
                        y: Math.round(((r.top + r.height / 2) / vh) * 100) / 100,
                        inView: (r.top >= 0 && r.bottom <= vh)
                    };
                    if (tag === 'a' && el.getAttribute('href')) {
                        obj.href = (el.getAttribute('href') || '').slice(0, 90);
                    }
                    if (opts) obj.opts = opts;
                    items.push(obj);
                    nextId++;
                }

                var bodyText = ((document.body && document.body.innerText) || '').replace(/\n{3,}/g, '\n\n').replace(/[ \t]+/g, ' ').trim();
                // On GitHub blob/file pages, surface actual code snippet instead of navigation chrome
                try {
                    if (/github\.com\/.+\/blob\//.test(location.href || '')) {
                        var codeArea = document.getElementById('read-only-cursor-text-area') || document.querySelector('pre, .react-code-text, .blob-wrapper');
                        if (codeArea) {
                            var codeTxt = ((codeArea.value || codeArea.innerText || '') + '').trim();
                            if (codeTxt.length > 40) {
                                bodyText = '[FILE_CONTENT]\n' + codeTxt.slice(0, 3200);
                            }
                        }
                    }
                } catch (_) {}
                var lowerBody = bodyText.toLowerCase();
                var lowerTitle = (document.title || '').toLowerCase();
                // Strict VISIBLE-only blocking CAPTCHA check (avoids false positives on invisible reCAPTCHA/Turnstile scripts in Render & AI Studio)
                var hasVisibleCaptchaWidget = false;
                try {
                    var capNodes = document.querySelectorAll('iframe[src*="recaptcha/api2/bframe"],iframe[src*="hcaptcha.com"],iframe[src*="challenges.cloudflare.com"],div.cf-turnstile,div.g-recaptcha,div.h-captcha');
                    for (var ci = 0; ci < capNodes.length; ci++) {
                        var cn = capNodes[ci];
                        var cs = window.getComputedStyle(cn);
                        if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity || '1') < 0.2) continue;
                        var cr = cn.getBoundingClientRect();
                        // Ignore tiny invisible badges (bottom-right reCAPTCHA badge ~70x60)
                        if (cr.width >= 180 && cr.height >= 70 && cr.bottom > 0 && cr.top < vh) {
                            // Ensure it's not hidden inside a closed badge wrapper
                            if (cn.closest('.grecaptcha-badge')) continue;
                            hasVisibleCaptchaWidget = true;
                            break;
                        }
                    }
                } catch (_) {}
                var isInterstitialChallenge = (
                    /just a moment\.\.\.|verify you are human|attention required|checking your browser/.test(lowerTitle) ||
                    (lowerBody.length < 1100 && /verify you are human|i am not a robot|checking your browser before accessing|complete the security check|أثبت أنك لست روبوت/.test(lowerBody))
                );
                var hasCaptcha = !!(hasVisibleCaptchaWidget || isInterstitialChallenge);
                var hasOtp = !!(
                    document.querySelector('input[autocomplete="one-time-code"],input[name*="otp" i],input[name*="totp" i],input[name*="2fa" i]') ||
                    (lowerBody.length < 1800 && /two-factor|enter the verification code|6-digit code|رمز التحقق|المصادقة الثنائية/.test(lowerBody))
                );

                // Lightweight DOM state hash
                var rawHash = (location.href || '') + '|' + (document.title || '') + '|' + items.length + '|' + Math.round(window.scrollY || 0) + '|' + bodyText.slice(0, 260);
                var hash = 0;
                for (var h = 0; h < rawHash.length; h++) {
                    hash = ((hash << 5) - hash) + rawHash.charCodeAt(h);
                    hash |= 0;
                }

                var sy = Math.round(window.scrollY || 0);
                var sh = Math.round(Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0));
                var ih = Math.round(vh);
                return JSON.stringify({
                    url: location.href || '',
                    title: (document.title || '').slice(0, 120),
                    readyState: document.readyState || '',
                    scrollY: sy,
                    scrollHeight: sh,
                    innerHeight: ih,
                    atTop: sy <= 24,
                    atBottom: (sy + ih) >= (sh - 32),
                    hash: (hash >>> 0).toString(16),
                    hasCaptcha: hasCaptcha,
                    hasOtp: hasOtp,
                    consoleErrors: (window.__nasaqErrors || []).slice(-8),
                    visibleText: bodyText.slice(0, 3200),
                    elements: items
                });
            } catch (e) {
                return JSON.stringify({
                    url: location.href || '',
                    title: document.title || '',
                    error: String(e),
                    elements: [],
                    visibleText: ''
                });
            }
        })();
    """.trimIndent()

    fun clickElementJs(elId: Int, fallbackLabel: String = ""): String {
        val quotedLabel = JSONObject.quote(fallbackLabel.trim())
        return """
        (function() {
            var el = ($elId > 0) ? document.querySelector('[data-nasaq-id="$elId"]') : null;
            var methodUsed = 'JS_CLICK';
            if (!el) {
                var rawFb = ($quotedLabel || '').trim();
                var candidatesQuery = [];
                function pushQ(q) {
                    var clean = (q || '').replace(/[\u2026]+/g, '').replace(/\.{2,}$/g, '').replace(/^["'«»]+|["'«»]+$/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
                    if (clean.length >= 2 && candidatesQuery.indexOf(clean) === -1) candidatesQuery.push(clean);
                }
                // Extract quoted strings first (e.g. "Commit changes...")
                var qMatches = rawFb.match(/["'«]([^"'»]{2,60})["'»]/g);
                if (qMatches) { qMatches.forEach(function(m) { pushQ(m); }); }
                // Strip common Arabic instruction prefixes
                var stripped = rawFb
                    .replace(/^(?:الضغط|اضغط|انقر|النقر|ضغط)\s+على\s+(?:زر|رابط|أيقونة|عنصر|خيار)?\s*/i, '')
                    .replace(/\s+(?:لحفظ|لإنشاء|لفتح|لعرض|للانتقال|لتأكيد|لإرسال|في|من|على|الظاهر).*$/i, '')
                    .trim();
                pushQ(stripped);
                // Extract longest Latin/English button phrase (e.g. "Commit changes" inside Arabic sentence)
                var engMatches = rawFb.match(/[A-Za-z][A-Za-z0-9 _\-\/]{2,40}/g);
                if (engMatches) {
                    engMatches.sort(function(a, b) { return b.length - a.length; });
                    engMatches.forEach(function(em) { pushQ(em); });
                }
                pushQ(rawFb);

                if (candidatesQuery.length > 0) {
                    var cands = document.querySelectorAll('button,a,[role="button"],input[type=submit],input[type=button],[role="tab"],[role="menuitem"],summary');
                    var best = null;
                    var bestScore = 0;
                    for (var i = 0; i < cands.length; i++) {
                        var c = cands[i];
                        var st = window.getComputedStyle(c);
                        if (st.display === 'none' || st.visibility === 'hidden') continue;
                        var t = ((c.innerText || c.value || c.getAttribute('aria-label') || c.getAttribute('title') || c.getAttribute('name') || '') + '')
                            .replace(/[\u2026]+/g, '').replace(/\.{2,}$/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
                        if (!t) continue;
                        for (var qi = 0; qi < candidatesQuery.length; qi++) {
                            var q = candidatesQuery[qi];
                            var score = 0;
                            if (t === q) score = 100 - qi;
                            else if (t.indexOf(q) === 0) score = 85 - qi;
                            else if (t.indexOf(q) !== -1) score = 70 - qi;
                            else if (q.indexOf(t) !== -1 && t.length >= 3) score = 55 - qi;
                            if (score > bestScore) {
                                bestScore = score;
                                best = c;
                            }
                        }
                    }
                    if (best) {
                        el = best;
                        methodUsed = 'SMART_LABEL_CLICK';
                    }
                }
            }
            if (!el) return JSON.stringify({ ok: false, reason: 'ELEMENT_NOT_FOUND', method: 'DOM_QUERY' });
            if (el.disabled || el.getAttribute('aria-disabled') === 'true') {
                return JSON.stringify({ ok: false, reason: 'ELEMENT_DISABLED', method: 'CHECK' });
            }
            try { el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' }); } catch (_) {}
            var label = ((el.innerText || el.value || el.getAttribute('aria-label') || '') + '').trim().slice(0, 60);
            try {
                var r = el.getBoundingClientRect();
                var cx = r.left + r.width / 2;
                var cy = r.top + r.height / 2;
                ['pointerdown','mousedown','pointerup','mouseup'].forEach(function(evName) {
                    var Ev = evName.indexOf('pointer') === 0 && window.PointerEvent ? PointerEvent : MouseEvent;
                    el.dispatchEvent(new Ev(evName, { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy }));
                });
                el.click();
                return JSON.stringify({ ok: true, reason: 'OK', method: methodUsed, tag: el.tagName, label: label, x: Math.round(cx), y: Math.round(cy) });
            } catch (e) {
                return JSON.stringify({ ok: false, reason: 'CLICK_ERROR', method: methodUsed, details: String(e) });
            }
        })();
        """.trimIndent()
    }

    fun fillElementJs(elId: Int, rawValue: String, submit: Boolean, fallbackLabel: String = ""): String {
        val quoted = JSONObject.quote(rawValue)
        val quotedLbl = JSONObject.quote(fallbackLabel.trim())
        return """
        (function() {
            function isRealEditable(node) {
                if (!node) return false;
                var t = (node.tagName || '').toLowerCase();
                if (t === 'input') {
                    var tp = (node.getAttribute('type') || '').toLowerCase();
                    if (tp === 'hidden' || tp === 'button' || tp === 'submit' || tp === 'checkbox' || tp === 'radio' || tp === 'file') return false;
                    return !node.disabled && !node.readOnly;
                }
                if (t === 'textarea') return !node.disabled && !node.readOnly;
                return node.getAttribute && (node.getAttribute('contenteditable') === 'true' || node.getAttribute('role') === 'textbox' || node.isContentEditable);
            }
            function isVis(node) {
                if (!node || !node.getBoundingClientRect) return false;
                var st = window.getComputedStyle(node);
                if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') === 0) return false;
                var r = node.getBoundingClientRect();
                return r.width > 12 && r.height > 12;
            }
            var el = ($elId > 0) ? document.querySelector('[data-nasaq-id="$elId"]') : null;
            var resolvedMethod = '';
            // If el points to a <label> or wrapper around an editable input, drill inside
            if (el && !isRealEditable(el)) {
                var et = (el.tagName || '').toLowerCase();
                if (et === 'label' && el.getAttribute('for')) {
                    var linked = document.getElementById(el.getAttribute('for'));
                    if (isRealEditable(linked)) { el = linked; resolvedMethod = 'LABEL_FOR_FALLBACK'; }
                }
                if (!isRealEditable(el) && el.querySelector) {
                    var inner = el.querySelector('input:not([type=hidden]):not([type=button]):not([type=submit]):not([type=checkbox]):not([type=radio]),textarea,[contenteditable="true"],[role="textbox"]');
                    if (isRealEditable(inner) && isVis(inner)) { el = inner; resolvedMethod = 'CHILD_INPUT_FALLBACK'; }
                }
            }
            // If still missing or non-editable (e.g., AI Studio prompt box / stale modal ID), match live editable inputs
            if (!isRealEditable(el)) {
                var fb = ($quotedLbl || '').toLowerCase();
                var scope = document.querySelector('[role="dialog"], dialog[open], .modal.show, .modal-dialog') || document;
                var cands = scope.querySelectorAll('textarea,input,[contenteditable="true"],[role="textbox"]');
                var best = null, bestScore = 0;
                var wantSecret = /value|secret|token|password|api.?key|قيمة|القيمة|سر|توكن|كلمة|مرور|مفتاح سري/.test(fb);
                var wantKeyName = /name|key|env|var|اسم|متغير|عنوان|email|بريد|user/.test(fb) && !wantSecret;
                var wantChat = /prompt|chat|message|ask|type|طلب|رسالة|دردشة|محادثة|نموذج|إرسال|اكتب/.test(fb);
                for (var i = 0; i < cands.length; i++) {
                    var c = cands[i];
                    if (!isRealEditable(c) || !isVis(c)) continue;
                    var ct = (c.tagName || '').toLowerCase();
                    var tp = (c.getAttribute('type') || '').toLowerCase();
                    var meta = ((c.getAttribute('placeholder') || '') + ' ' + (c.getAttribute('name') || '') + ' ' + (c.getAttribute('aria-label') || '') + ' ' + (c.id || '')).toLowerCase();
                    var score = 10;
                    if (wantSecret && (tp === 'password' || /value|secret|token|password|key/.test(meta))) score += 60;
                    if (wantKeyName && (tp === 'text' || tp === 'email' || /name|key|var|email|user/.test(meta))) score += 55;
                    if (wantChat && (ct === 'textarea' || c.getAttribute('role') === 'textbox' || c.getAttribute('contenteditable') === 'true' || /prompt|ask|message|chat|build|describe|type/.test(meta))) score += 70;
                    if (scope !== document) score += 20;
                    if ((c.value || c.innerText || '').trim() === '') score += 8;
                    if (score > bestScore) { bestScore = score; best = c; }
                }
                if (best && bestScore >= 60) {
                    el = best;
                    resolvedMethod = 'SMART_EDITABLE_FALLBACK';
                }
            }
            if (!el) return JSON.stringify({ ok: false, reason: 'ELEMENT_NOT_FOUND', method: 'DOM_QUERY' });
            var val = $quoted;
            var tag = (el.tagName || '').toLowerCase();
            var isCE = el.getAttribute('contenteditable') === 'true' || el.isContentEditable;
            var before = '';
            try { el.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch (_) {}
            try { el.focus(); } catch (_) {}

            try {
                if (isCE && tag !== 'input' && tag !== 'textarea') {
                    before = (el.innerText || el.textContent || '').slice(0, 60);
                    // 100% TrustedHTML-safe clear (never assign innerHTML — blocked by Trusted Types CSP on AI Studio!)
                    try {
                        var sel = window.getSelection ? window.getSelection() : null;
                        if (sel && document.createRange) {
                            var rng = document.createRange();
                            rng.selectNodeContents(el);
                            sel.removeAllRanges();
                            sel.addRange(rng);
                            try { document.execCommand('delete', false, null); } catch (_) {}
                        }
                    } catch (_) {}
                    if ((el.textContent || '').length > 0) {
                        try {
                            while (el.firstChild) el.removeChild(el.firstChild);
                        } catch (_) {}
                    }
                    try {
                        el.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: val }));
                    } catch (_) {}
                    var okCmd = false;
                    try { okCmd = document.execCommand('insertText', false, val); } catch (_) {}
                    if (!okCmd || (val.length > 0 && (el.innerText || el.textContent || '').trim().length === 0)) {
                        try {
                            while (el.firstChild) el.removeChild(el.firstChild);
                            el.appendChild(document.createTextNode(val));
                        } catch (_) {
                            try { el.textContent = val; } catch (_) {}
                        }
                    }
                    try {
                        el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: val }));
                    } catch (_) {
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                    }
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                    var afterCE = (el.innerText || el.textContent || '').trim();
                    var needle = val.trim().slice(0, 12);
                    var verifiedCE = (val === '' && afterCE === '') || (needle.length > 0 && afterCE.indexOf(needle) !== -1);
                    if ($submit) {
                        el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                        el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    }
                    return JSON.stringify({ ok: verifiedCE, reason: verifiedCE ? 'OK' : 'VALUE_MISMATCH', method: resolvedMethod || 'CONTENTEDITABLE_SET', before: before, after: afterCE.slice(0, 70) });
                }

                if (tag !== 'input' && tag !== 'textarea') {
                    return JSON.stringify({ ok: false, reason: 'NON_EDITABLE_TARGET', method: 'CHECK', details: tag });
                }

                before = (el.value || '').slice(0, 60);
                var proto = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                if (desc && desc.set) {
                    desc.set.call(el, val);
                } else {
                    el.value = val;
                }
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                var afterVal = el.value || '';
                var ok = (afterVal === val) || (val.length > 0 && afterVal.indexOf(val.slice(0, 12)) !== -1);
                if ($submit) {
                    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    el.dispatchEvent(new KeyboardEvent('keypress', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    if (el.form && el.form.requestSubmit) {
                        try { el.form.requestSubmit(); } catch (_) { try { el.form.submit(); } catch (_) {} }
                    }
                }
                return JSON.stringify({ ok: ok, reason: ok ? 'OK' : 'VALUE_MISMATCH', method: resolvedMethod || 'NATIVE_SETTER', before: before, after: afterVal.slice(0, 70) });
            } catch (e) {
                return JSON.stringify({ ok: false, reason: 'FILL_ERROR', method: isCE ? 'CONTENTEDITABLE_SET' : 'NATIVE_SETTER', details: String(e).slice(0, 180) });
            }
        })();
        """.trimIndent()
    }

    fun selectOptionJs(elId: Int, optionTextOrVal: String): String {
        val quoted = JSONObject.quote(optionTextOrVal)
        return """
        (function() {
            var el = document.querySelector('[data-nasaq-id="$elId"]');
            if (!el || (el.tagName || '').toLowerCase() !== 'select') {
                return JSON.stringify({ ok: false, reason: 'NOT_A_SELECT', method: 'CHECK' });
            }
            var target = ($quoted || '').toLowerCase().trim();
            var matched = -1;
            for (var i = 0; i < el.options.length; i++) {
                var opt = el.options[i];
                if ((opt.value || '').toLowerCase() === target || (opt.text || '').toLowerCase().trim() === target) {
                    matched = i; break;
                }
            }
            if (matched < 0) {
                for (var j = 0; j < el.options.length; j++) {
                    var o2 = el.options[j];
                    if ((o2.text || '').toLowerCase().indexOf(target) !== -1 || (o2.value || '').toLowerCase().indexOf(target) !== -1) {
                        matched = j; break;
                    }
                }
            }
            if (matched < 0) return JSON.stringify({ ok: false, reason: 'OPTION_NOT_FOUND', method: 'SELECT' });
            el.selectedIndex = matched;
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
            return JSON.stringify({ ok: true, reason: 'OK', method: 'SELECT_OPTION', after: (el.options[matched].text || el.value || '').slice(0, 60) });
        })();
        """.trimIndent()
    }

    fun scrollJs(direction: String): String {
        val dir = direction.lowercase().trim()
        val deltaExpr = when (dir) {
            "up" -> "-Math.max(window.innerHeight * 0.78, 360)"
            "top" -> "-(window.scrollY || 0)"
            "bottom" -> "Math.max(document.body.scrollHeight || 0, document.documentElement.scrollHeight || 0)"
            else -> "Math.max(window.innerHeight * 0.78, 360)"
        }
        return """
        (function() {
            var beforeY = Math.round(window.scrollY || 0);
            window.scrollBy({ top: $deltaExpr, behavior: 'instant' });
            var afterY = Math.round(window.scrollY || 0);
            var sh = Math.round(Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0));
            var ih = Math.round(window.innerHeight || 1);
            var changed = Math.abs(afterY - beforeY) > 10;
            return JSON.stringify({
                ok: true,
                reason: changed ? 'OK' : 'SCREEN_UNCHANGED',
                method: 'WINDOW_SCROLL',
                before: String(beforeY),
                after: String(afterY),
                atTop: afterY <= 24,
                atBottom: (afterY + ih) >= (sh - 32),
                changed: changed
            });
        })();
        """.trimIndent()
    }

    val PRESS_ENTER_JS = """
        (function() {
            var el = document.activeElement || document.body;
            ['keydown','keypress','keyup'].forEach(function(type) {
                el.dispatchEvent(new KeyboardEvent(type, { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
            });
            if (el && el.form && el.form.requestSubmit) {
                try { el.form.requestSubmit(); } catch (_) {}
            }
            return JSON.stringify({ ok: true, reason: 'OK', method: 'DISPATCH_ENTER', label: (el && el.tagName) || 'BODY' });
        })();
    """.trimIndent()

    // In-place live DOM translation without reloading the page (preserves sessions, login, AI Studio, GitHub, Render!)
    val COLLECT_TRANSLATE_NODES_JS = """
        (function() {
            try {
                if (window.__nasaqTranslated && Array.isArray(window.__nasaqOrigNodes)) {
                    return JSON.stringify({ alreadyTranslated: true, texts: [] });
                }
                var skipTags = { SCRIPT:1, STYLE:1, NOSCRIPT:1, CODE:1, PRE:1, TEXTAREA:1, INPUT:1, SELECT:1, SVG:1, PATH:1, KBD:1 };
                var walker = document.createTreeWalker(document.body || document.documentElement, NodeFilter.SHOW_TEXT, null, false);
                var nodes = [];
                var texts = [];
                var cur;
                var totalChars = 0;
                while ((cur = walker.nextNode()) && nodes.length < 320 && totalChars < 18000) {
                    var parent = cur.parentElement;
                    if (!parent) continue;
                    if (skipTags[parent.tagName]) continue;
                    if (parent.closest && parent.closest('[contenteditable="true"],[role="textbox"],pre,code,script,style,.monaco-editor,.cm-editor,[aria-hidden="true"]')) continue;
                    var raw = cur.nodeValue || '';
                    var trimmed = raw.trim();
                    if (trimmed.length < 2) continue;
                    // Only translate strings containing Latin/non-Arabic letters (skip pure numbers/symbols/already Arabic)
                    if (!/[A-Za-zÀ-ÿ\u0400-\u04FF\u4E00-\u9FFF]/.test(trimmed)) continue;
                    if (/^[0-9\s.,:\/\-_@#\$%\^&\*\(\)\[\]\{\}=+<>!?|]+$/.test(trimmed)) continue;
                    nodes.push({ node: cur, orig: raw, lead: raw.match(/^\s*/)[0], trail: raw.match(/\s*$/)[0] });
                    texts.push(trimmed.slice(0, 320));
                    totalChars += trimmed.length;
                }
                window.__nasaqOrigNodes = nodes;
                return JSON.stringify({ alreadyTranslated: false, texts: texts });
            } catch (e) {
                return JSON.stringify({ alreadyTranslated: false, texts: [], error: String(e) });
            }
        })();
    """.trimIndent()

    fun applyTranslationsJs(translatedArrayJson: String): String = """
        (function() {
            try {
                var arr = $translatedArrayJson;
                var nodes = window.__nasaqOrigNodes || [];
                var n = Math.min(arr.length, nodes.length);
                var applied = 0;
                for (var i = 0; i < n; i++) {
                    var t = arr[i];
                    if (t && nodes[i] && nodes[i].node) {
                        nodes[i].node.nodeValue = (nodes[i].lead || '') + t + (nodes[i].trail || '');
                        applied++;
                    }
                }
                window.__nasaqTranslated = applied > 0;
                return JSON.stringify({ ok: true, applied: applied });
            } catch (e) {
                return JSON.stringify({ ok: false, error: String(e) });
            }
        })();
    """.trimIndent()

    val RESTORE_TRANSLATIONS_JS = """
        (function() {
            try {
                var nodes = window.__nasaqOrigNodes || [];
                for (var i = 0; i < nodes.length; i++) {
                    if (nodes[i] && nodes[i].node) nodes[i].node.nodeValue = nodes[i].orig;
                }
                window.__nasaqOrigNodes = [];
                window.__nasaqTranslated = false;
                return JSON.stringify({ ok: true });
            } catch (e) {
                return JSON.stringify({ ok: false, error: String(e) });
            }
        })();
    """.trimIndent()
}
