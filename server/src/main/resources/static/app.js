// OmniShelf web. the little behaviour htmx doesn't cover. Everything uses event delegation, so it keeps
// working when htmx swaps parts of the page.
(() => {
  'use strict';

  document.documentElement.classList.add('js');
  const $ = (selector, root = document) => root.querySelector(selector);
  document.addEventListener('submit', event => {
    const form = event.target;
    const button = event.submitter;
    const isAiGuide = Boolean(button && (button.hasAttribute('data-ai-submit') || button.getAttribute('formaction')?.startsWith('/media/guide')));
    if (!isAiGuide && !form.matches('.om-connection form, .page-media form[action^="/media/analyze"]')) return;
    if (!button) return;
    const es = document.documentElement.lang === 'es';
    button.dataset.idleLabel = button.textContent;
    button.disabled = true;
    button.setAttribute('aria-busy', 'true');
    button.textContent = form.elements.namedItem('secret')
      ? (es ? 'Comprobando…' : 'Verifying…')
      : (isAiGuide ? (es ? 'Consultando a la IA…' : 'Asking AI…') : (es ? 'Procesando…' : 'Processing…'));
    form.querySelectorAll('button[type="submit"], input[type="submit"]').forEach(el => {
      if (el !== button) el.disabled = true;
    });
  });
  window.addEventListener('pagehide', () => {
    document.querySelectorAll('.om-connection [name=secret]').forEach(field => { field.value = ''; });
  });
  window.addEventListener('pageshow', () => {
    document.querySelectorAll('[data-idle-label]').forEach(button => {
      button.disabled = false;
      button.removeAttribute('aria-busy');
      button.textContent = button.dataset.idleLabel;
      delete button.dataset.idleLabel;
      button.form?.querySelectorAll('button[type="submit"], input[type="submit"]').forEach(el => {
        el.disabled = false;
      });
    });
  });
  const reducedMotion = () => Boolean(window.matchMedia?.('(prefers-reduced-motion: reduce)').matches);

  const ART_CLASSES = ['art', 'header-art', 'match-art', 'rec-art', 'quick-rate-art'];

  function showMissingArt(img) {
    const placeholder = document.createElement('div');
    placeholder.className = `${img.className} art-missing`.trim();
    placeholder.setAttribute('aria-hidden', 'true');
    placeholder.innerHTML = '<svg class="icon" aria-hidden="true" focusable="false"><use href="#i-gamepad"/></svg>';
    img.replaceWith(placeholder);
  }

  // Steam artwork: try the next candidate URL when an image is missing (newer games use hashed paths).
  function imageFailed(img) {
    const fallbacks = (img.dataset.fallback || '').split(' ').filter(Boolean);
    if (fallbacks.length > 0) {
      const [next, ...rest] = fallbacks;
      img.dataset.fallback = rest.join(' ');
      img.src = next;
    } else if (ART_CLASSES.some((cls) => img.classList.contains(cls))) {
      showMissingArt(img);
    } else {
      delete img.dataset.fallback;
      img.classList.add('missing');
    }
  }
  document.addEventListener('error', (event) => {
    if (event.target instanceof HTMLImageElement) imageFailed(event.target);
  }, true);
  // This script is deferred, so images at the top of the page can fail before anyone is listening.
  // decode() rejects for those; one that is still loading, or waiting to scroll into view, isn't complete yet.
  document.querySelectorAll('img[src]').forEach((img) => {
    if (img.complete && img.naturalWidth === 0) {
      const { src } = img;
      img.decode().catch(() => { if (img.src === src && !img.classList.contains('missing')) imageFailed(img); });
    }
  });

  function focusMain() {
    const main = $('#main');
    if (!main) return;
    if (!main.hasAttribute('tabindex')) main.setAttribute('tabindex', '-1');
    main.focus({ preventScroll: true });
  }

  // ---- Screen-reader announcements ----
  // ariaNotify() where the browser has it; otherwise the polite live region the layout renders on every page.

  let announceTimer = 0;
  function announce(message, delay = 150) {
    if (!message) return;
    if (typeof document.ariaNotify === 'function') {
      clearTimeout(announceTimer);
      // The delay lets a focus change be announced first instead of swallowing the message.
      announceTimer = setTimeout(() => document.ariaNotify(message), delay);
      return;
    }
    const region = document.getElementById('announcer');
    if (!region) return;
    clearTimeout(announceTimer);
    // Emptying first makes a repeated message count as new.
    region.textContent = '';
    announceTimer = setTimeout(() => { region.textContent = message; }, delay);
  }

  // ---- Toasts ----

  // Where focus was before it entered the notifications region, so dismissing the last toast can return there.
  let focusBeforeToasts = null;
  document.addEventListener('focusin', (e) => {
    const box = $('#toasts');
    if (box?.contains(e.target) && e.relatedTarget instanceof HTMLElement && !box.contains(e.relatedTarget)) {
      focusBeforeToasts = e.relatedTarget;
    }
  });

  /** A toast that holds focus is going away: move focus to the next toast, else back to where it came from. */
  function moveFocusOutOfToast(el) {
    if (!el.contains(document.activeElement)) return;
    const live = (node) => node instanceof HTMLElement && node !== el && !node.classList.contains('is-leaving');
    let sibling = el.nextElementSibling;
    while (sibling && !live(sibling)) sibling = sibling.nextElementSibling;
    if (!sibling) {
      sibling = el.previousElementSibling;
      while (sibling && !live(sibling)) sibling = sibling.previousElementSibling;
    }
    const target = sibling?.querySelector('.toast-close')
      || (focusBeforeToasts?.isConnected && !focusBeforeToasts.closest('[inert]') ? focusBeforeToasts : null);
    target?.focus({ preventScroll: true });
    if (!target || document.activeElement !== target) focusMain();
  }

  function removeToast(el, animate = true) {
    if (!el.isConnected || el.classList.contains('is-leaving')) return;
    clearTimeout(el._toastTimer);
    moveFocusOutOfToast(el);
    if (!animate || reducedMotion()) {
      el.remove();
      return;
    }
    el.classList.add('is-leaving');
    setTimeout(() => el.remove(), 180);
  }

  /** [action], if there is one, is a button next to Close: { label, run }. */
  function toast(message, kind = 'info', action = null) {
    const box = $('#toasts');
    if (!box || !message) return;
    // Deduplicate identical active toasts (e.g. repeated transient network errors).
    const dup = Array.from(box.children).find((node) => node.dataset.msg === message && node.classList.contains(kind));
    if (dup) removeToast(dup, false);
    const el = document.createElement('div');
    el.className = `toast ${kind}`;
    el.dataset.msg = message;
    const text = document.createElement('span');
    text.className = 'toast-msg';
    text.textContent = message;
    el.append(text);
    const controls = document.createElement('span');
    controls.className = 'toast-actions';
    if (action) {
      const actionBtn = document.createElement('button');
      actionBtn.type = 'button';
      actionBtn.className = 'toast-action';
      actionBtn.textContent = action.label;
      actionBtn.addEventListener('click', () => { actionBtn.disabled = true; action.run(() => removeToast(el)); });
      controls.append(actionBtn);
    }
    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'toast-close';
    closeBtn.setAttribute('aria-label', 'Dismiss notification');
    closeBtn.innerHTML = '<svg class="icon" aria-hidden="true" focusable="false"><use href="#i-x"/></svg>';
    closeBtn.addEventListener('click', () => removeToast(el));
    controls.append(closeBtn);
    el.append(controls);

    // The timer never removes a toast that holds keyboard focus or the mouse pointer. Once both have left,
    // it starts again with a short grace period.
    let pointerInside = false;
    const schedule = (ms) => {
      clearTimeout(el._toastTimer);
      el._toastTimer = setTimeout(() => {
        if (pointerInside || el.contains(document.activeElement)) return;
        removeToast(el);
      }, ms);
    };
    el.addEventListener('pointerenter', (e) => {
      if (e.pointerType === 'mouse') pointerInside = true;
    });
    el.addEventListener('pointerleave', () => {
      pointerInside = false;
      if (!el.contains(document.activeElement)) schedule(3000);
    });
    el.addEventListener('focusout', (e) => {
      if (!pointerInside && !el.contains(e.relatedTarget)) schedule(3000);
    });

    box.append(el);
    // Only the visible message is announced, never the button names.
    const es = document.documentElement.lang === 'es';
    announce(action ? `${message}. ${es ? 'Se puede deshacer' : 'Actions available'}` : message);
    schedule(kind === 'error' || action ? 8000 : 4500);
  }

  // ---- Top-layer dialog close animation (fallback for Firefox/Safari) ----

  let supportsDisplayTransition;
  function canTransitionDisplay() {
    if (supportsDisplayTransition !== undefined) return supportsDisplayTransition;
    if (!window.CSS?.supports?.('transition-behavior', 'allow-discrete') || !document.body) {
      return false;
    }
    const probe = document.createElement('div');
    probe.style.cssText = 'transition: display 1s allow-discrete !important; display: block;';
    document.body.appendChild(probe);
    getComputedStyle(probe).display;
    probe.style.display = 'none';
    supportsDisplayTransition = getComputedStyle(probe).display === 'block';
    probe.remove();
    return supportsDisplayTransition;
  }

  function supportsTopLayerExit() {
    return Boolean(window.CSS?.supports?.('overlay', 'auto') && canTransitionDisplay());
  }

  async function closeDialog(dialog) {
    if (!(dialog instanceof HTMLDialogElement) || !dialog.open) return;
    if (!supportsTopLayerExit() && !reducedMotion()) {
      if (dialog.hasAttribute('data-closing')) return;
      dialog.setAttribute('data-closing', '');
      const animations = dialog.getAnimations({ subtree: true });
      if (animations.length > 0) {
        await Promise.race([
          Promise.allSettled(animations.map((a) => a.finished)),
          new Promise((r) => setTimeout(r, 400)),
        ]);
      }
      if (!dialog.hasAttribute('data-closing')) return;
      dialog.removeAttribute('data-closing');
    }
    if (dialog.open) dialog.close();
  }

  // Server responses can ask for a toast or to close the dialog through the HX-Trigger header.
  document.body.addEventListener('toast', (e) => toast(e.detail.value));
  // A one-tap log can be taken back while its toast is up.
  document.body.addEventListener('undo-toast', (e) => {
    const { message, id, label } = e.detail;
    toast(message, 'info', {
      label,
      run: async (close) => {
        const es = document.documentElement.lang === 'es';
        try {
          const response = await fetch('/log/undo', { method: 'POST', body: new URLSearchParams({ id }) });
          if (response.ok) { location.reload(); return; }
        } catch { /* Told below. */ }
        close();
        toast(es ? 'Ya no se puede deshacer.' : "That can't be undone any more.", 'error');
      },
    });
  });
  document.body.addEventListener('dialog-close', () => document.querySelectorAll('dialog[open]').forEach((d) => closeDialog(d)));
  // Let inline form validation responses (422) swap into the page instead of showing a generic error toast.
  document.body.addEventListener('htmx:beforeSwap', (e) => {
    if (e.detail.xhr.status === 422) {
      e.detail.shouldSwap = true;
      e.detail.isError = false;
    }
  });
  document.body.addEventListener('htmx:responseError', (e) => {
    if (e.detail.xhr.status === 401) return; // htmx follows HX-Redirect to the sign-in page
    if (e.detail.elt?.id === 'game' && e.detail.elt.dataset.pollErrorShown === '1') return;
    toast(`Something went wrong (HTTP ${e.detail.xhr.status}).`, 'error');
  });
  document.body.addEventListener('htmx:sendError', (e) => {
    if (e.detail.elt?.id === 'game' && e.detail.elt.dataset.pollErrorShown === '1') return;
    toast("Couldn't reach OmniShelf. Check your connection.", 'error');
  });

  // Game detail page: keep dialog match buttons disabled while a #game write is in flight,
  // stop metadata polling on terminal errors, and back off transiently with deduplicated toasts.
  const activeGameWrites = new Set();
  let gamePollRetryTimer = null;

  function scheduleGamePollRetry(gameEl, delayMs) {
    if (gamePollRetryTimer !== null) clearTimeout(gamePollRetryTimer);
    gamePollRetryTimer = setTimeout(() => {
      gamePollRetryTimer = null;
      if (gameEl.isConnected && gameEl.hasAttribute('hx-get') && gameEl.dataset.pollStopped !== '1') {
        gameEl.dispatchEvent(new CustomEvent('game-poll-retry'));
      }
    }, delayMs);
  }

  function disableGameDialogMatches(root) {
    root.querySelectorAll('button[hx-post]').forEach((btn) => {
      if (!btn.hasAttribute('disabled')) {
        btn.setAttribute('disabled', '');
        btn.setAttribute('data-disabled-by-game-write', '');
      }
    });
  }

  function isEditingGameForm(gameEl) {
    const active = document.activeElement;
    return Boolean(gameEl && active && gameEl.contains(active) && active.matches('input, textarea, select'));
  }

  document.body.addEventListener('htmx:beforeRequest', (e) => {
    if (e.detail.elt?.id === 'game') {
      if (e.detail.elt.dataset.pollStopped === '1') {
        e.preventDefault();
        return;
      }
      if (activeGameWrites.size > 0 || isEditingGameForm(e.detail.elt)) {
        e.preventDefault();
        scheduleGamePollRetry(e.detail.elt, 2000);
      }
    }
  });
  document.body.addEventListener('htmx:beforeSend', (e) => {
    const xhr = e.detail.xhr;
    if (e.detail.target?.id === 'game' && e.detail.elt?.id !== 'game' && xhr) {
      activeGameWrites.add(xhr);
      xhr.addEventListener('loadend', () => {
        if (activeGameWrites.delete(xhr) && activeGameWrites.size === 0) {
          document.querySelectorAll('[data-disabled-by-game-write]').forEach((el) => {
            el.removeAttribute('disabled');
            el.removeAttribute('data-disabled-by-game-write');
          });
        }
      }, { once: true });
    }
  });
  document.body.addEventListener('htmx:afterSwap', (e) => {
    const target = e.detail.target;
    if (activeGameWrites.size > 0 && (target?.id === 'hltb-results' || target?.id === 'steam-results')) {
      disableGameDialogMatches(target);
    }
  });
  const onGameRequestError = (e) => {
    const elt = e.detail.elt;
    const target = e.detail.target;
    const status = e.detail.xhr?.status || 0;
    const terminal = status === 401 || status === 403 || status === 404;
    if (elt?.id === 'game') {
      elt.dataset.pollErrorShown = '1';
      if (terminal) {
        elt.dataset.pollStopped = '1';
        if (gamePollRetryTimer !== null) {
          clearTimeout(gamePollRetryTimer);
          gamePollRetryTimer = null;
        }
      } else {
        const failures = Number(elt.dataset.pollFailures || 0) + 1;
        elt.dataset.pollFailures = String(failures);
        scheduleGamePollRetry(elt, Math.min(30000, 1500 * (2 ** failures)));
      }
    } else if (target?.id === 'game' && target.hasAttribute('hx-get') && target.dataset.pollStopped !== '1') {
      if (terminal) {
        target.dataset.pollStopped = '1';
        if (gamePollRetryTimer !== null) {
          clearTimeout(gamePollRetryTimer);
          gamePollRetryTimer = null;
        }
      } else {
        scheduleGamePollRetry(target, 1500);
      }
    }
  };
  document.body.addEventListener('htmx:responseError', onGameRequestError);
  document.body.addEventListener('htmx:sendError', onGameRequestError);
  document.body.addEventListener('htmx:timeout', onGameRequestError);

  async function copyText(text) {
    if (navigator.clipboard?.writeText) {
      try {
        await navigator.clipboard.writeText(text);
        return true;
      } catch {
        // Fall back to a hidden textarea (e.g. plain HTTP on localhost).
      }
    }
    const area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.opacity = '0';
    document.body.append(area);
    area.select();
    const ok = document.execCommand('copy');
    area.remove();
    return ok;
  }

  document.addEventListener('click', (e) => {
    const target = e.target instanceof Element ? e.target : null;
    if (!target) return;

    const copyBtn = target.closest('[data-copy]');
    if (copyBtn) {
      copyText(copyBtn.dataset.copy).then((ok) => {
        toast(ok ? 'Copied to clipboard.' : 'Could not copy to clipboard.', ok ? 'info' : 'error');
      });
    }

    const opener = target.closest('[data-dialog-open]');
    if (opener) {
      const dialog = document.getElementById(opener.dataset.dialogOpen);
      if (dialog) {
        dialog.removeAttribute('data-closing');
        const game = $('#game');
        if (game) {
          const subtitle = dialog.querySelector('[data-dialog-subtitle]');
          if (subtitle && game.dataset.gameName) subtitle.textContent = game.dataset.gameName;
          const queryAttr = dialog.dataset.queryAttr;
          const input = dialog.querySelector('input[type="search"]');
          if (input && queryAttr && game.dataset[queryAttr] != null) {
            input.value = game.dataset[queryAttr];
          }
        }
        dialog.showModal();
        const searchInput = dialog.querySelector('input[type="search"]');
        if (searchInput) searchInput.focus();
        // The dialog runs its automatic search each time it opens, like the app.
        const results = dialog.querySelector('[hx-trigger="dialog-open"]');
        if (results) htmx.trigger(results, 'dialog-open');
      }
    }
    if (target.closest('[data-dialog-close]')) closeDialog(target.closest('dialog'));

    // A back link goes back in history when we came from where it points, so that page keeps its filters and
    // scroll position.
    const back = target.closest('a[data-back]');
    if (back && document.referrer && history.length > 1) {
      const from = new URL(document.referrer);
      if (from.origin === location.origin && from.pathname === new URL(back.href).pathname) {
        e.preventDefault();
        history.back();
      }
    }
  });

  // Route native cancel events (Esc, closedby light dismiss) through animated close on browsers without top-layer exit.
  document.addEventListener('cancel', (e) => {
    if (e.target instanceof HTMLDialogElement && !supportsTopLayerExit() && !reducedMotion()) {
      e.preventDefault();
      closeDialog(e.target);
    }
  }, true);

  // Fallback for browsers without <dialog closedby="any"> support (e.g. Safari).
  // Both the press and the release must land outside the dialog, so a text selection that starts in the
  // search box and ends on the backdrop doesn't close it. Test the pointer position, not the target: the
  // <dialog> is also the target for its own padding and the gaps between its children.
  if (typeof HTMLDialogElement !== 'undefined' && !('closedBy' in HTMLDialogElement.prototype)) {
    const outside = (e, dialog) => {
      const r = dialog.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    let pressedOutside = null;
    document.addEventListener('pointerdown', (e) => {
      const dialog = e.target;
      pressedOutside = dialog instanceof HTMLDialogElement && dialog.open && dialog.matches('[closedby="any"]') && outside(e, dialog)
        ? dialog
        : null;
    });
    document.addEventListener('pointerup', (e) => {
      const dialog = pressedOutside;
      pressedOutside = null;
      if (dialog?.open && outside(e, dialog)) closeDialog(dialog);
    });
  }

  // The Library search box: "/" jumps to it, as on many sites; Escape clears it, then leaves it.
  document.addEventListener('keydown', (e) => {
    const q = $('#shelf-q');
    if (e.key === 'Escape' && q instanceof HTMLInputElement && document.activeElement === q) {
      if (q.value.length > 0) {
        q.value = '';
        q.dispatchEvent(new Event('input', { bubbles: true }));
      } else {
        q.blur();
      }
      return;
    }
    if (e.key === '/' && !e.ctrlKey && !e.metaKey && !e.altKey) {
      if (document.querySelector('dialog[open]')) return;
      const active = document.activeElement;
      const typing = active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.tagName === 'SELECT' || active.isContentEditable);
      if (!typing && q) {
        e.preventDefault();
        q.focus();
        q.select();
      }
    }
  });

  document.body.addEventListener('htmx:afterSwap', () => {
    const game = $('#game');
    if (game?.dataset.gameName) {
      const nextTitle = `${game.dataset.gameName} · OmniShelf`;
      if (document.title !== nextTitle) document.title = nextTitle;
    }
  });

  // ---- Rating slider (1..10 in 0.5 steps) ----

  function formatRating(raw) {
    const rounded = Math.round(Number(raw) * 2) / 2;
    return Number.isInteger(rounded) ? String(rounded) : rounded.toFixed(1);
  }

  function syncRatingSlider(slider) {
    if (!(slider instanceof HTMLInputElement)) return;
    const min = Number(slider.min || 1);
    const max = Number(slider.max || 10);
    const current = Number(slider.value);
    const formatted = formatRating(current);
    slider.style.setProperty('--attr-min', String(min));
    slider.style.setProperty('--attr-max', String(max));
    slider.style.setProperty('--control-value', slider.value);
    slider.setAttribute('aria-valuetext', `${formatted} out of 10`);
    const form = slider.closest('[data-rating-form]');
    if (!form) return;
    const readout = form.querySelector('[data-rating-value]');
    if (readout) readout.textContent = formatted;
    const dec = form.querySelector('[data-rating-step="-0.5"]');
    if (dec) dec.disabled = current <= min;
    const inc = form.querySelector('[data-rating-step="0.5"]');
    if (inc) inc.disabled = current >= max;
    const saved = form.dataset.savedRating || '';
    const submit = form.querySelector('[data-rating-submit]');
    const stateBadge = form.querySelector('[data-rating-state]');
    if (saved) {
      const dirty = formatted !== saved;
      if (submit) submit.disabled = !dirty;
      if (stateBadge) {
        stateBadge.hidden = !dirty;
        stateBadge.textContent = 'Unsaved change';
        stateBadge.classList.toggle('unsaved', dirty);
      }
    } else {
      if (submit) submit.disabled = false;
      if (stateBadge) {
        stateBadge.hidden = false;
        stateBadge.textContent = 'Not saved yet';
        stateBadge.classList.remove('unsaved');
      }
    }
  }

  function syncAllRatingSliders(root = document) {
    if (root instanceof HTMLInputElement && root.matches('[data-rating-slider]')) syncRatingSlider(root);
    root.querySelectorAll?.('[data-rating-slider]').forEach(syncRatingSlider);
  }

  document.addEventListener('input', (e) => {
    const target = e.target;
    if (target instanceof HTMLInputElement && target.matches('[data-rating-slider]')) {
      syncRatingSlider(target);
    }
  });

  document.addEventListener('click', (e) => {
    const stepBtn = e.target instanceof Element ? e.target.closest('[data-rating-step]') : null;
    if (!stepBtn) return;
    const form = stepBtn.closest('[data-rating-form]');
    const slider = form?.querySelector('[data-rating-slider]');
    if (!(slider instanceof HTMLInputElement)) return;
    const delta = Number(stepBtn.dataset.ratingStep);
    const min = Number(slider.min || 1);
    const max = Number(slider.max || 10);
    const next = Math.min(max, Math.max(min, Math.round((Number(slider.value) + delta) * 2) / 2));
    slider.value = formatRating(next);
    syncRatingSlider(slider);
  });

  function swapRoot(e) {
    return e.detail?.elt instanceof Element && e.detail.elt.isConnected
      ? e.detail.elt
      : (e.target instanceof Element && e.target.isConnected ? e.target : document);
  }

  document.body.addEventListener('htmx:afterSwap', (e) => {
    const root = swapRoot(e);
    syncThemeControls(root);
  });
  document.body.addEventListener('htmx:afterSettle', (e) => {
    syncAllRatingSliders(swapRoot(e));
  });
  syncAllRatingSliders();

  // ---- Theme preference (System / Light / Dark) ----

  const THEME_STORAGE_KEY = 'color-scheme';
  const darkSchemeMedia = window.matchMedia?.('(prefers-color-scheme: dark)');

  function readStoredTheme() {
    try {
      const value = localStorage.getItem(THEME_STORAGE_KEY);
      return value === 'light' || value === 'dark' ? value : 'system';
    } catch {
      return 'system';
    }
  }

  let activeThemeMode = readStoredTheme();

  function applyTheme(mode) {
    const meta = document.querySelector('meta[name="color-scheme"]');
    if (meta) meta.setAttribute('content', mode === 'light' || mode === 'dark' ? mode : 'light dark');
    let themeColorOverride = document.querySelector('meta[name="theme-color"][data-theme-override]');
    if (mode === 'light' || mode === 'dark') {
      if (!themeColorOverride) {
        themeColorOverride = document.createElement('meta');
        themeColorOverride.name = 'theme-color';
        themeColorOverride.setAttribute('data-theme-override', '');
        const firstThemeColor = document.head.querySelector('meta[name="theme-color"]');
        if (firstThemeColor) firstThemeColor.before(themeColorOverride);
        else document.head.append(themeColorOverride);
      }
      themeColorOverride.content = mode === 'light' ? '#f6f8fb' : '#10151c';
    } else if (themeColorOverride) {
      themeColorOverride.remove();
    }
  }

  function syncThemeControls(root = document) {
    const mode = activeThemeMode;
    const systemText = darkSchemeMedia ? (darkSchemeMedia.matches ? 'System (Dark)' : 'System (Light)') : 'System';
    const syncGroup = (group) => {
      const sysLabel = group.querySelector('[data-theme-system-label]');
      if (sysLabel) sysLabel.textContent = systemText;
      group.querySelectorAll('input[name="theme_scheme"]').forEach((input) => {
        if (input instanceof HTMLInputElement) input.checked = input.value === mode;
      });
    };
    if (root instanceof Element && root.matches('[data-theme-control]')) syncGroup(root);
    root.querySelectorAll?.('[data-theme-control]').forEach(syncGroup);
  }

  document.addEventListener('change', (e) => {
    const target = e.target;
    if (!(target instanceof HTMLInputElement) || target.name !== 'theme_scheme' || !target.checked) return;
    const mode = target.value === 'light' || target.value === 'dark' ? target.value : 'system';
    activeThemeMode = mode;
    try {
      if (mode === 'system') localStorage.removeItem(THEME_STORAGE_KEY);
      else localStorage.setItem(THEME_STORAGE_KEY, mode);
    } catch {
      // Storage blocked: still apply for this document.
    }
    applyTheme(mode);
    syncThemeControls();
  });

  window.addEventListener('storage', (e) => {
    if (e.key === null || e.key === THEME_STORAGE_KEY) {
      activeThemeMode = readStoredTheme();
      applyTheme(activeThemeMode);
      syncThemeControls();
    }
  });

  darkSchemeMedia?.addEventListener?.('change', () => {
    // Only update the "System (Dark/Light)" hint; never erase an explicit user override.
    syncThemeControls();
  });

  applyTheme(activeThemeMode);
  syncThemeControls();

  // ---- Live sync status (server-sent events) ----

  const syncBar = () => $('#sync');
  let source = null;
  let last = null;
  let syncEpoch = 0;
  let shownErrorId = Number(syncBar()?.dataset.errorId || 0);

  document.body.addEventListener('htmx:beforeRequest', (e) => {
    if (e.detail.xhr) e.detail.xhr._ssSyncEpoch = syncEpoch;
  });

  function renderSync(s) {
    const bar = syncBar();
    if (!bar) return;
    bar.hidden = !s.running && !bar.querySelector('.refresh-list');
    bar.dataset.running = String(s.running);
    $('.sync-label', bar).textContent = s.label;
    const track = $('.bar', bar);
    const hasTotal = s.total > 0;
    const pct = hasTotal ? Math.round((s.done * 100) / s.total) : 0;
    track.classList.toggle('indeterminate', !hasTotal);
    if (hasTotal) {
      track.setAttribute('aria-valuenow', String(pct));
    } else {
      track.removeAttribute('aria-valuenow');
    }
    $('span', track).style.width = hasTotal ? `${pct}%` : '0%';
    const syncNow = $('#sync-now');
    if (syncNow) {
      syncNow.disabled = s.running;
      syncNow.classList.toggle('spinning', s.running);
    }
    const status = $('#settings-sync-status');
    if (status && s.running) status.textContent = `${s.label}…`;
  }

  // Fresh results replaced #shelf-results: dismiss any stale "refresh the list" prompt only when the
  // request started after the latest sync update arrived.
  document.body.addEventListener('htmx:afterSwap', (e) => {
    if (e.detail.target?.id !== 'shelf-results') return;
    if (e.detail.xhr?._ssSyncEpoch !== syncEpoch) return;
    const bar = syncBar();
    const prompt = bar?.querySelector('.refresh-list');
    if (prompt) {
      prompt.remove();
      if (bar.dataset.running !== 'true') bar.hidden = true;
    }
  });

  /** New data arrived (a sync phase finished): refresh the list when that won't disturb the user. */
  function libraryChanged() {
    syncEpoch += 1;
    const form = $('#shelf');
    if (!form) return;
    const busy = document.querySelector('dialog[open]');
    if (window.scrollY < 600 && !busy) {
      // The address bar holds the canonical view, so the URL alone describes what to fetch.
      htmx.ajax('GET', location.pathname + location.search, {
        target: '#shelf-results', select: '#shelf-results', swap: 'outerHTML',
        headers: { 'X-SteamShelf-Refresh': '1' },
      });
      return;
    }
    const bar = syncBar();
    if (bar && !bar.querySelector('.refresh-list')) {
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'link-btn refresh-list';
      button.textContent = 'New data — refresh the list';
      button.addEventListener('click', () => location.reload());
      bar.append(button);
      bar.hidden = false;
    }
  }

  function onSync(event) {
    const s = JSON.parse(event.data);
    renderSync(s);
    if (last && last.running && (!s.running || last.phase !== s.phase)) libraryChanged();
    if (s.error && s.errorId > shownErrorId) toast(s.error, 'error');
    shownErrorId = Math.max(shownErrorId, s.errorId);
    // The settings page shows when the library last synced; redraw it unless the user is typing there.
    const typingInSettings = document.activeElement?.closest?.('#settings form');
    if (last && last.running && !s.running && $('#settings-sync-status') && !typingInSettings) {
      htmx.ajax('GET', '/settings', { target: '#settings', select: '#settings', swap: 'outerHTML' });
    }
    last = s;
  }

  function connect() {
    if (!syncBar() || source) return;
    source = new EventSource('/events');
    source.addEventListener('sync', onSync);
  }

  function disconnect() {
    source?.close();
    source = null;
  }

  // Closed while the page is hidden in the back/forward cache, reopened when it comes back.
  // ---- Lists: drag a row by its handle. The arrows next to it are the keyboard and screen reader way. ----

  const EDGE = 72;
  const KEPT_SCROLL = 'list-scroll';
  // Saving a move loads the page again: stay where the title was dropped.
  try {
    const kept = sessionStorage.getItem(KEPT_SCROLL);
    sessionStorage.removeItem(KEPT_SCROLL);
    if (kept && $('[data-reorder]')) window.scrollTo({ top: Number(kept), behavior: 'instant' });
  } catch { /* Storage is off. */ }

  document.addEventListener('pointerdown', (e) => {
    const grip = e.target.closest?.('[data-reorder] .s-grip');
    if (!grip || e.button !== 0 || !e.isPrimary) return;
    const row = grip.closest('li');
    const list = row.parentElement;
    if (list.dataset.busy) return;
    e.preventDefault();
    const next = row.nextElementSibling;
    let pointerY = e.clientY;
    // Where in the row it was grabbed, so the row stays under the pointer as others make room.
    const grabbed = pointerY - row.getBoundingClientRect().top;
    // The header stays on top of the page, so the upper zone starts below it.
    const upper = EDGE + ($('.s-header')?.offsetHeight ?? 0);
    let frame = 0;
    grip.setPointerCapture(e.pointerId);
    row.classList.add('dragging');

    const place = () => {
      row.style.transform = '';
      const height = row.offsetHeight;
      // The others move around the row: taking the row itself out of the page would end the drag.
      for (;;) {
        const top = pointerY - grabbed;
        const before = row.previousElementSibling;
        const after = row.nextElementSibling;
        if (before && top < before.getBoundingClientRect().top + before.offsetHeight / 2) list.insertBefore(before, after);
        else if (after && top + height > after.getBoundingClientRect().top + after.offsetHeight / 2) list.insertBefore(after, row);
        else break;
      }
      row.style.transform = `translateY(${pointerY - grabbed - row.getBoundingClientRect().top}px)`;
    };
    const tick = () => {
      const speed = pointerY < upper ? pointerY - upper : Math.max(0, pointerY - (window.innerHeight - EDGE));
      if (speed) {
        window.scrollBy({ top: speed / 5, behavior: 'instant' });
        place();
      }
      frame = requestAnimationFrame(tick);
    };
    const move = (ev) => {
      if (ev.pointerId !== e.pointerId) return;
      pointerY = ev.clientY;
      place();
    };
    const finish = (dropped) => {
      cancelAnimationFrame(frame);
      stop.abort();
      row.classList.remove('dragging');
      row.style.transform = '';
      const from = Number(row.dataset.position);
      const at = (el) => Number(el?.dataset.position ?? NaN);
      // Positions count titles the page leaves out, so take them from the neighbours it landed between.
      const above = at(row.previousElementSibling);
      const position = above > from ? above : at(row.nextElementSibling) < from ? at(row.nextElementSibling) : from;
      if (!dropped) list.insertBefore(row, next);
      else if (position !== from) {
        const form = document.getElementById(list.dataset.reorder);
        form.elements.namedItem('key').value = row.dataset.key;
        form.elements.namedItem('value').value = position;
        list.dataset.busy = '1';
        try { sessionStorage.setItem(KEPT_SCROLL, String(window.scrollY)); } catch { /* Storage is off. */ }
        form.requestSubmit();
      }
    };
    const stop = new AbortController();
    const options = { signal: stop.signal };
    grip.addEventListener('pointermove', move, options);
    grip.addEventListener('pointerup', (ev) => { if (ev.pointerId === e.pointerId) finish(true); }, options);
    grip.addEventListener('pointercancel', (ev) => { if (ev.pointerId === e.pointerId) finish(false); }, options);
    grip.addEventListener('lostpointercapture', () => finish(false), options);
    document.addEventListener('keydown', (ev) => { if (ev.key === 'Escape') finish(false); }, options);
    frame = requestAnimationFrame(tick);
  });

  window.addEventListener('pagehide', disconnect);
  window.addEventListener('pageshow', connect);
  connect();
})();

// Local-only annual recap PNG export: rasterizes the already-rendered inline SVG in browser memory.
document.addEventListener('click', function (event) {
    const button = event.target && event.target.closest ? event.target.closest('#recap-download-png') : null;
    if (!button) return;
    event.preventDefault();
    const wrap = document.getElementById('recap-svg-wrap');
    const svg = wrap && wrap.querySelector('svg');
    if (!svg) return;
    const year = button.getAttribute('data-year') || 'recap';
    const previousLabel = button.textContent;
    button.setAttribute('aria-busy', 'true');
    button.textContent = button.textContent + '…';
    try {
        const clone = svg.cloneNode(true);
        clone.setAttribute('xmlns', 'http://www.w3.org/2000/svg');
        const markup = new XMLSerializer().serializeToString(clone);
        const svgBlob = new Blob([markup], { type: 'image/svg+xml;charset=utf-8' });
        const url = URL.createObjectURL(svgBlob);
        const img = new Image();
        img.onload = function () {
            try {
                const canvas = document.createElement('canvas');
                canvas.width = 1200;
                canvas.height = 1500;
                const ctx = canvas.getContext('2d');
                ctx.drawImage(img, 0, 0, 1200, 1500);
                canvas.toBlob(function (blob) {
                    URL.revokeObjectURL(url);
                    button.removeAttribute('aria-busy');
                    button.textContent = previousLabel;
                    if (!blob) return;
                    const pngUrl = URL.createObjectURL(blob);
                    const link = document.createElement('a');
                    link.href = pngUrl;
                    link.download = 'omnishelf-recap-' + year + '.png';
                    document.body.appendChild(link);
                    link.click();
                    link.remove();
                    setTimeout(function () { URL.revokeObjectURL(pngUrl); }, 10000);
                }, 'image/png');
            } catch (err) {
                URL.revokeObjectURL(url);
                button.removeAttribute('aria-busy');
                button.textContent = previousLabel;
            }
        };
        img.onerror = function () {
            URL.revokeObjectURL(url);
            button.removeAttribute('aria-busy');
            button.textContent = previousLabel;
        };
        img.src = url;
    } catch (err) {
        button.removeAttribute('aria-busy');
        button.textContent = previousLabel;
    }
});
