// OmniShelf web. the little behaviour htmx doesn't cover. Everything uses event delegation, so it keeps
// working when htmx swaps parts of the page.
(() => {
  'use strict';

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

  const ART_CLASSES = ['art', 'header-art', 'list-art', 'match-art', 'rec-art', 'quick-rate-art'];

  function showMissingArt(img) {
    const placeholder = document.createElement('div');
    placeholder.className = `${img.className} art-missing`.trim();
    placeholder.setAttribute('aria-hidden', 'true');
    placeholder.innerHTML = '<svg class="icon" aria-hidden="true" focusable="false"><use href="#i-gamepad"/></svg>';
    img.replaceWith(placeholder);
  }

  // Steam artwork: try the next candidate URL when an image is missing (newer games use hashed paths).
  document.addEventListener('error', (event) => {
    const img = event.target;
    if (!(img instanceof HTMLImageElement)) return;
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
  }, true);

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

  function toast(message, kind = 'info', action = null) {
    const box = $('#toasts');
    if (!box || !message) return;
    // Deduplicate identical active toasts (e.g. repeated transient network errors).
    if (!action) {
      const dup = Array.from(box.children).find((node) => node.dataset.msg === message && node.classList.contains(kind));
      if (dup) removeToast(dup, false);
    }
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
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'toast-action';
      btn.textContent = action.label;
      btn.addEventListener('click', () => {
        removeToast(el, false);
        action.onClick();
      });
      controls.append(btn);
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
    announce(action ? `${message} Actions available.` : message);
    schedule(kind === 'error' ? 8000 : action ? 6000 : 4500);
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
  document.body.addEventListener('clear-search', () => {
    const q = $('#q');
    if (q) q.value = '';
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

  // ---- Filters sheet (small screens) ----
  // Below 1024px the filters panel is a modal bottom sheet; above it, a sidebar. While the sheet is open,
  // everything else on the page is inert, so focus can't leave it and no hand-made focus trap is needed.

  let filtersTrigger = null;
  let sheetInerted = [];
  const sidebarMedia = window.matchMedia?.('(min-width: 1024px)');
  const filtersOpen = () => document.body.classList.contains('filters-open');

  function setSheetBackgroundInert(on) {
    sheetInerted.forEach((el) => { el.inert = false; });
    sheetInerted = [];
    const panel = $('#filters');
    if (!on || !panel) return;
    // The backdrop must still take the tap that closes the sheet, and notifications stay reachable.
    const keep = new Set([$('.sheet-backdrop'), $('#toasts'), $('#announcer')?.parentElement]);
    for (let node = panel; node.parentElement && node !== document.body; node = node.parentElement) {
      for (const sibling of node.parentElement.children) {
        if (sibling === node || keep.has(sibling) || !(sibling instanceof HTMLElement) || sibling.inert) continue;
        sibling.inert = true;
        sheetInerted.push(sibling);
      }
    }
  }

  function setFiltersOpen(open) {
    const panel = $('#filters');
    if (open === filtersOpen()) return;
    if (open && sidebarMedia?.matches) return;
    document.body.classList.toggle('filters-open', open);
    document.querySelectorAll('[data-filters-open]').forEach((b) => b.setAttribute('aria-expanded', String(open)));
    if (panel) {
      if (open) {
        panel.setAttribute('role', 'dialog');
        panel.setAttribute('aria-modal', 'true');
      } else {
        panel.removeAttribute('role');
        panel.removeAttribute('aria-modal');
      }
    }
    setSheetBackgroundInert(open);
    if (open) {
      $('#filters .filters-head button')?.focus({ preventScroll: true });
    } else {
      if (filtersTrigger?.isConnected) filtersTrigger.focus();
      filtersTrigger = null;
    }
  }

  // Widening the window turns the sheet into the sidebar, which is never modal.
  sidebarMedia?.addEventListener?.('change', (e) => {
    if (e.matches) setFiltersOpen(false);
  });
  // htmx replaces #results (and other parts) while the sheet is open: make the new elements inert too.
  document.body.addEventListener('htmx:afterSettle', () => {
    if (filtersOpen()) setSheetBackgroundInert(true);
  });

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

    const hideBtn = target.closest('[data-game-hide]');
    if (hideBtn) {
      e.preventDefault();
      handleGameHide(hideBtn);
      return;
    }

    const openBtn = target.closest('[data-filters-open]');
    if (openBtn) {
      filtersTrigger = openBtn;
      setFiltersOpen(true);
    } else if (target.closest('[data-filters-close]')) {
      setFiltersOpen(false);
    }

    const copyBtn = target.closest('[data-copy]');
    if (copyBtn) {
      copyText(copyBtn.dataset.copy).then((ok) => {
        toast(ok ? 'Copied to clipboard.' : 'Could not copy to clipboard.', ok ? 'info' : 'error');
      });
    }

    const more = target.closest('[data-tags-more]');
    if (more) {
      const list = $('#tag-list');
      const collapsed = list.classList.toggle('collapsed');
      more.textContent = collapsed ? more.dataset.more : more.dataset.less;
      more.setAttribute('aria-expanded', String(!collapsed));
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

    const toTop = target.closest('[data-back-to-top]');
    if (toTop) {
      window.scrollTo({ top: 0, behavior: reducedMotion() ? 'auto' : 'smooth' });
      const main = $('#main');
      if (main) {
        if (!main.hasAttribute('tabindex')) main.setAttribute('tabindex', '-1');
        main.focus({ preventScroll: true });
      }
    }

    // "Library" goes back in history when we came from it, so the list keeps its filters and scroll position.
    const mediaBack = target.closest('a[data-media-back]');
    if (mediaBack && document.referrer && history.length > 1) {
      const from = new URL(document.referrer);
      if (from.origin === location.origin && from.pathname === '/media' && !from.searchParams.has('key')) {
        e.preventDefault();
        history.back();
        return;
      }
    }
    const back = target.closest('a[data-back]');
    if (back && document.referrer) {
      const from = new URL(document.referrer);
      if (from.origin === location.origin && from.pathname === '/' && history.length > 1) {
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

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      if (filtersOpen()) {
        e.preventDefault();
        setFiltersOpen(false);
        return;
      }
      const q = $('#q');
      if (document.activeElement === q && q instanceof HTMLInputElement) {
        if (q.value.length > 0) {
          q.value = '';
          q.dispatchEvent(new Event('input', { bubbles: true }));
        } else {
          q.blur();
        }
        return;
      }
    }
    // "/" jumps to the search box, as on many sites.
    if (e.key === '/' && !e.ctrlKey && !e.metaKey && !e.altKey) {
      if (document.querySelector('dialog[open]')) return;
      const active = document.activeElement;
      const typing = active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.tagName === 'SELECT' || active.isContentEditable);
      const search = $('#q');
      if (!typing && search) {
        e.preventDefault();
        search.focus();
        search.select();
      }
    }
  });

  // Tag search inside the filters: hides tags that don't match (client-side; nothing is submitted).
  document.addEventListener('input', (e) => {
    if (!(e.target instanceof HTMLInputElement) || e.target.id !== 'tag-search') return;
    const list = $('#tag-list');
    if (!list) return;
    const needle = e.target.value.trim().toLowerCase();
    list.classList.toggle('searching', needle.length > 0);
    list.querySelectorAll('.chip').forEach((chip) => {
      chip.classList.toggle('no-match', needle.length > 0 && !chip.dataset.name.includes(needle));
    });
  });

  // A bare "/" opens the saved view; record which one it was, so Back returns to it rather than to
  // whatever the saved view is by then.
  const library = $('#library');
  if (library?.dataset.url && location.pathname === '/' && !location.search) {
    history.replaceState(history.state, '', library.dataset.url);
  }

  // ---- Quick hide / unhide in main library view ----

  async function postGameStatus(appId, status) {
    const res = await fetch(`/library/games/${encodeURIComponent(appId)}/status${location.search}`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded',
        'Accept': 'application/json',
        'HX-Request': 'true',
      },
      body: new URLSearchParams({ status: status || '' }),
    });
    if (res.status === 401) {
      location.assign(res.headers.get('HX-Redirect') || '/login');
      return null;
    }
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    return res.json();
  }

  function refreshLibraryResults() {
    if (!$('#library')) return;
    htmx.ajax('GET', location.pathname + location.search, {
      target: '#results', select: '#results', swap: 'outerHTML',
      headers: { 'X-SteamShelf-Refresh': '1' },
    });
  }

  function decrementMoreOffset(list) {
    const more = list?.querySelector('li.more[hx-get]');
    if (!more) return;
    const raw = more.getAttribute('hx-get');
    if (!raw) return;
    const url = new URL(raw, location.origin);
    const offset = Number(url.searchParams.get('offset'));
    if (!Number.isFinite(offset)) return;
    url.searchParams.set('offset', String(Math.max(0, offset - 1)));
    more.setAttribute('hx-get', url.pathname + url.search);
    if (window.htmx?.process) htmx.process(more);
  }

  function updateCardHiddenState(btn, nowHidden, name) {
    btn.disabled = false;
    btn.dataset.hidden = String(nowHidden);
    btn.title = nowHidden ? 'Unhide game' : 'Hide from library';
    btn.setAttribute('aria-label', nowHidden ? `Unhide ${name}` : `Hide ${name} from library`);
    const use = btn.querySelector('use');
    if (use) use.setAttribute('href', nowHidden ? '#i-eye' : '#i-eye-off');

    const card = btn.closest('.game-row, .game-cell');
    const pills = card?.querySelector('.pills');
    if (!pills) return;
    pills.querySelectorAll('.status-pill').forEach((el) => el.remove());
    if (nowHidden) {
      const pill = document.createElement('span');
      pill.className = 'pill muted status-pill';
      pill.innerHTML = '<svg class="icon" aria-hidden="true" focusable="false"><use href="#i-eye-off"/></svg><span>Hidden</span>';
      const sourcePills = pills.querySelectorAll('.source-pill');
      const lastSourcePill = sourcePills[sourcePills.length - 1];
      pills.insertBefore(pill, lastSourcePill ? lastSourcePill.nextSibling : pills.firstChild);
    }
  }

  async function handleGameHide(btn) {
    if (btn.disabled) return;
    const appId = btn.dataset.appId;
    if (!appId) return;
    const name = btn.dataset.gameName || 'Game';
    const currentlyHidden = btn.dataset.hidden === 'true';
    const nextStatus = currentlyHidden ? '' : 'hidden';
    btn.disabled = true;

    try {
      const data = await postGameStatus(appId, nextStatus);
      if (!data) return;

      const stats = $('#results .stats');
      if (stats) stats.textContent = data.statsLine;
      const sheetCount = $('#sheet-count');
      if (sheetCount) sheetCount.textContent = data.sheetCount;
      const reviewChip = $('#results button[name="toggle"][value="hltb_review"] span');
      if (reviewChip) {
        reviewChip.textContent = data.reviewCount > 0
          ? `Check HLTB matches · ${data.reviewCount}`
          : 'Check HLTB matches';
      }

      if (!data.stillVisible) {
        const li = btn.closest('li');
        const ul = li?.closest('ul.games');
        li?.remove();
        decrementMoreOffset(ul);
        const remaining = ul?.querySelectorAll('li:not(.more)').length ?? 0;
        const more = ul?.querySelector('li.more');
        if (data.itemCount === 0 || (remaining === 0 && !more)) {
          refreshLibraryResults();
        } else if (remaining === 0 && more && window.htmx?.trigger) {
          htmx.trigger(more, 'revealed');
        }
      } else {
        updateCardHiddenState(btn, data.status === 'hidden', name);
      }

      const prevStatus = data.previousStatus || '';
      toast(
        currentlyHidden ? `Shown "${name}".` : `Hidden "${name}".`,
        'info',
        {
          label: 'Undo',
          onClick: async () => {
            try {
              const undone = await postGameStatus(appId, prevStatus);
              if (!undone) return;
              refreshLibraryResults();
              toast(currentlyHidden ? `Hidden "${name}".` : `Restored "${name}".`);
            } catch {
              toast("Couldn't undo that change.", 'error');
            }
          },
        },
      );
    } catch {
      btn.disabled = false;
      toast("Couldn't update game status. Check your connection.", 'error');
    }
  }

  // ---- Custom lists drag-and-drop reordering ----

  const listItems = (list) => Array.from(list.children).filter((el) => el.classList.contains('custom-list-item'));
  const listOrder = (list) => listItems(list).map((el) => el.dataset.appId);

  function syncListMetadata(list) {
    const items = listItems(list);
    items.forEach((el, index) => {
      const badge = el.querySelector('.list-rank');
      if (badge) {
        badge.textContent = String(index + 1);
        badge.classList.toggle('top', index === 0);
      }
      const up = el.querySelector('[data-move-dir="up"]');
      if (up) up.disabled = index === 0;
      const down = el.querySelector('[data-move-dir="down"]');
      if (down) down.disabled = index === items.length - 1;
    });
  }

  function applyOrderToList(list, order) {
    const byId = new Map(listItems(list).map((el) => [el.dataset.appId, el]));
    order.forEach((id) => {
      const node = byId.get(id);
      if (node) list.append(node);
    });
    syncListMetadata(list);
  }

  const listSaves = new Map();

  function persistListOrder(list, newOrder, previousOrder) {
    const listId = list.dataset.listId || list.dataset.reorderUrl;
    const url = list.dataset.reorderUrl;
    if (!listId || !url) return;

    let state = listSaves.get(listId);
    if (!state) {
      state = { inFlight: false, pending: null, confirmedOrder: previousOrder, list, url };
      listSaves.set(listId, state);
    }
    state.list = list;
    state.url = url;
    state.pending = newOrder;
    if (state.inFlight) return;

    (async () => {
      state.inFlight = true;
      try {
        while (state.pending) {
          const order = state.pending;
          state.pending = null;
          const res = await fetch(state.url, {
            method: 'POST',
            headers: {
              'Content-Type': 'application/x-www-form-urlencoded',
              'HX-Request': 'true',
              'X-SteamShelf-Reorder': '1',
            },
            body: new URLSearchParams({ appIds: order.join(',') }),
          });
          if (res.status === 401) {
            location.assign(res.headers.get('HX-Redirect') || '/login');
            return;
          }
          if (!res.ok) throw new Error(`HTTP ${res.status}`);
          state.confirmedOrder = order;
        }
      } catch {
        state.pending = null;
        if (state.list.isConnected && activeDrag?.list !== state.list) {
          applyOrderToList(state.list, state.confirmedOrder);
        }
        toast("Couldn't save the new list order.", 'error');
      } finally {
        state.inFlight = false;
        if (!state.pending) listSaves.delete(listId);
      }
    })();
  }

  let activeDrag = null;
  let suppressClickItem = null;

  document.addEventListener('click', (e) => {
    if (suppressClickItem && e.target instanceof Element && suppressClickItem.contains(e.target)) {
      e.preventDefault();
      e.stopPropagation();
      suppressClickItem = null;
    }
  }, true);

  // Prevent native link/image ghost-drag inside reorderable custom lists.
  document.addEventListener('dragstart', (e) => {
    const target = e.target instanceof Element ? e.target : null;
    const list = target?.closest('.custom-list-games[data-reorder-url]');
    if (list && listItems(list).length > 1) e.preventDefault();
  });

  const itemName = (item) => item.querySelector('.list-game-name')?.textContent.trim() || 'Game';

  function announceListPosition(list, item) {
    const items = listItems(list);
    announce(`${itemName(item)} moved to position ${items.indexOf(item) + 1} of ${items.length}.`, 500);
  }

  /** Moves the existing node, so focus and other state survive; moveBefore() keeps even more where supported. */
  function moveListItem(list, item, reference) {
    const focused = item.contains(document.activeElement) ? document.activeElement : null;
    let moved = false;
    if ('moveBefore' in Element.prototype) {
      try {
        list.moveBefore(item, reference);
        moved = true;
      } catch {
        // Fall back to a plain move below.
      }
    }
    if (!moved) {
      if (reference) reference.before(item);
      else list.append(item);
    }
    if (focused && document.activeElement !== focused) focused.focus({ preventScroll: true });
  }

  /**
   * Where the dragged card would land, from layout midpoints (offsetTop ignores the in-flight translate):
   * before the first other card whose middle is below the pointer, or at the end (null).
   */
  function dropReference(list, item, clientY) {
    const rect = list.getBoundingClientRect();
    const y = Math.max(0, Math.min(list.scrollHeight, clientY - rect.top - list.clientTop + list.scrollTop));
    for (const el of listItems(list)) {
      if (el !== item && el.offsetTop + el.offsetHeight / 2 > y) return el;
    }
    return null;
  }

  function nextListItem(item) {
    let next = item.nextElementSibling;
    while (next && !next.classList.contains('custom-list-item')) next = next.nextElementSibling;
    return next;
  }

  function clearDropMarker(list) {
    delete list.dataset.drop;
    ['--drop-x', '--drop-y', '--drop-w'].forEach((prop) => list.style.removeProperty(prop));
  }

  /** Draws the drop marker in the gap where the card would land; dropping it in its own slot shows none. */
  function updateDropMarker(drag) {
    const { list, item } = drag;
    const reference = dropReference(list, item, drag.clientY);
    if (reference === nextListItem(item)) {
      drag.dropReference = undefined;
      clearDropMarker(list);
      return;
    }
    drag.dropReference = reference;
    const others = listItems(list).filter((el) => el !== item);
    const above = (reference ? others[others.indexOf(reference) - 1] : others.at(-1))?.getBoundingClientRect();
    const below = reference?.getBoundingClientRect();
    const gap = parseFloat(getComputedStyle(list).rowGap) || 0;
    const y = above && below ? (above.bottom + below.top) / 2 : below ? below.top - gap / 2 : above.bottom + gap / 2;
    const rect = list.getBoundingClientRect();
    list.style.setProperty('--drop-x', `${rect.left}px`);
    list.style.setProperty('--drop-y', `${y}px`);
    list.style.setProperty('--drop-w', `${rect.width}px`);
    list.dataset.drop = '';
  }

  /** The lifted card follows the pointer; the other cards stay put until it's released. */
  function updateDragPosition() {
    const drag = activeDrag;
    if (!drag?.active) return;
    const { list, item, clientY, grabOffset, itemHeight } = drag;
    const listTop = list.getBoundingClientRect().top;
    const minTop = listTop - 24;
    const maxTop = listTop + list.offsetHeight - itemHeight + 24;
    const desiredTop = Math.max(minTop, Math.min(maxTop, clientY - grabOffset));
    item.style.translate = `0 ${desiredTop - (listTop + item.offsetTop)}px`;
    updateDropMarker(drag);
  }

  // Scroll the page while the pointer is near the top or bottom edge, faster the deeper it goes; speed is in
  // pixels per second so it doesn't depend on the display's frame rate.
  function autoScrollTick(time) {
    const drag = activeDrag;
    if (!drag?.active) return;
    const elapsed = drag.lastFrame ? Math.min(64, time - drag.lastFrame) : 16;
    drag.lastFrame = time;
    const topZone = 112;
    const bottomZone = window.innerHeight - 64;
    const rect = drag.list.getBoundingClientRect();
    let speed = 0;
    if (drag.clientY < topZone && rect.top < topZone) {
      speed = -Math.min(1, (topZone - drag.clientY) / topZone) * 840;
    } else if (drag.clientY > bottomZone && rect.bottom > bottomZone) {
      speed = Math.min(1.5, (drag.clientY - bottomZone) / 64) * 840;
    }
    const delta = Math.round((speed * elapsed) / 1000);
    if (delta !== 0) window.scrollBy(0, delta); // the scroll listener re-runs the drop-spot detection
    drag.rafId = requestAnimationFrame(autoScrollTick);
  }

  function onDragScroll() {
    updateDragPosition();
  }

  function activateDrag() {
    const drag = activeDrag;
    if (!drag || drag.active) return;
    drag.active = true;
    const { list, item } = drag;
    // A card released a moment ago may still be settling: finish that first so measurements are final.
    listItems(list).forEach((el) => el.getAnimations().forEach((a) => a.finish()));
    drag.grabOffset = drag.startY - (list.getBoundingClientRect().top + item.offsetTop);
    drag.itemHeight = item.offsetHeight;
    try {
      drag.captureEl.setPointerCapture(drag.pointerId);
    } catch {
      // The pointer is already gone; the window listeners still end the drag.
    }
    list.classList.add('is-dragging-list');
    item.classList.add('dragging');
    document.body.classList.add('is-dragging');
    window.addEventListener('scroll', onDragScroll, { passive: true });
    drag.rafId = requestAnimationFrame(autoScrollTick);
  }

  function detachDragListeners() {
    window.removeEventListener('pointermove', onDragMove);
    window.removeEventListener('pointerup', onDragUp);
    window.removeEventListener('pointercancel', onDragCancel);
    window.removeEventListener('lostpointercapture', onDragLostCapture);
    window.removeEventListener('keydown', onDragKeyDown);
    window.removeEventListener('blur', onDragCancel);
    window.removeEventListener('scroll', onDragScroll);
  }

  function finishDrag(cancelled) {
    const drag = activeDrag;
    if (!drag) return;
    activeDrag = null;
    detachDragListeners();
    if (drag.rafId) cancelAnimationFrame(drag.rafId);
    if (drag.captureEl.hasPointerCapture?.(drag.pointerId)) drag.captureEl.releasePointerCapture(drag.pointerId);
    if (!drag.active) return;

    const { list, item } = drag;
    // Swallow the click that ends the drag anywhere in the list: the lifted card ignores the pointer, so it
    // could otherwise land on the link of the card underneath.
    suppressClickItem = list;
    setTimeout(() => {
      if (suppressClickItem === list) suppressClickItem = null;
    }, 0);
    document.body.classList.remove('is-dragging');
    list.classList.remove('is-dragging-list');
    clearDropMarker(list);

    if (!list.isConnected) {
      item.style.translate = '';
      item.classList.remove('dragging');
      return;
    }

    // Move once, on release, then animate every card from where it was on screen (FLIP).
    const move = !cancelled && drag.dropReference !== undefined;
    const scrollBefore = window.scrollY;
    const before = new Map(listItems(list).map((el) => [el, el.getBoundingClientRect().top]));
    item.style.translate = '';
    if (move) {
      moveListItem(list, item, drag.dropReference);
      syncListMetadata(list);
      item.scrollIntoView({ block: 'nearest', inline: 'nearest' });
    }

    const settled = [];
    if (!reducedMotion()) {
      for (const [el, oldTop] of before) {
        const dy = oldTop + scrollBefore - (el.getBoundingClientRect().top + window.scrollY);
        if (Math.abs(dy) < 0.5) continue;
        const animation = el.animate(
          { translate: [`0 ${dy}px`, '0 0'] },
          { duration: el === item ? 180 : 200, easing: 'cubic-bezier(0.2, 0, 0, 1)' },
        );
        if (el === item) settled.push(animation.finished.catch(() => {}));
      }
    }
    // Keep the card raised until it has landed, unless it has been picked up again meanwhile.
    Promise.all(settled).then(() => {
      if (activeDrag?.item !== item) item.classList.remove('dragging');
    });

    if (cancelled) {
      announce('Reorder cancelled.');
      return;
    }
    if (!move) return;
    announceListPosition(list, item);
    persistListOrder(list, listOrder(list), drag.initialOrder);
  }

  function onDragMove(e) {
    if (!activeDrag || e.pointerId !== activeDrag.pointerId) return;
    activeDrag.clientY = e.clientY;
    if (!activeDrag.active) {
      const dx = e.clientX - activeDrag.startX;
      const dy = e.clientY - activeDrag.startY;
      const threshold = activeDrag.fromHandle ? 3 : 6;
      if (Math.hypot(dx, dy) < threshold) return;
      if (!activeDrag.fromHandle && Math.abs(dx) > Math.abs(dy) * 1.5) {
        finishDrag(false);
        return;
      }
      activateDrag();
    }
    e.preventDefault();
    updateDragPosition();
  }

  function onDragUp(e) {
    if (!activeDrag || e.pointerId !== activeDrag.pointerId) return;
    finishDrag(false);
  }

  function onDragCancel(e) {
    if (!activeDrag) return;
    if (e && 'pointerId' in e && e.pointerId !== activeDrag.pointerId) return;
    finishDrag(true);
  }

  // Only a capture lost by our own element ends the drag: taking over the browser's implicit touch capture
  // also fires lostpointercapture, on the element that was first pressed.
  function onDragLostCapture(e) {
    if (activeDrag?.active && e.pointerId === activeDrag.pointerId && e.target === activeDrag.captureEl) finishDrag(true);
  }

  function onDragKeyDown(e) {
    if (e.key === 'Escape' && activeDrag) {
      e.preventDefault();
      finishDrag(true);
    }
  }

  document.addEventListener('pointerdown', (e) => {
    if (activeDrag || !e.isPrimary) return;
    if (e.pointerType === 'mouse' && (e.button !== 0 || e.ctrlKey || e.metaKey || e.shiftKey || e.altKey)) return;
    const target = e.target instanceof Element ? e.target : null;
    if (!target) return;
    const item = target.closest('.custom-list-item');
    const list = item?.closest('.custom-list-games[data-reorder-url]');
    if (!item || !list || listItems(list).length < 2) return;

    const handle = target.closest('.drag-handle');
    if (!handle) {
      if (e.pointerType !== 'mouse') return;
      if (target.closest('.list-item-actions, button, input, select, textarea')) return;
    } else {
      e.preventDefault();
    }

    activeDrag = {
      list,
      item,
      captureEl: handle || item,
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      clientY: e.clientY,
      fromHandle: Boolean(handle),
      active: false,
      grabOffset: 0,
      itemHeight: 0,
      dropReference: undefined,
      initialOrder: listOrder(list),
      lastFrame: 0,
      rafId: 0,
    };
    window.addEventListener('pointermove', onDragMove, { passive: false });
    window.addEventListener('pointerup', onDragUp);
    window.addEventListener('pointercancel', onDragCancel);
    window.addEventListener('lostpointercapture', onDragLostCapture);
    window.addEventListener('keydown', onDragKeyDown);
    window.addEventListener('blur', onDragCancel);
  });

  // The Move up / Move down buttons post through htmx, which redraws #lists and drops focus. Put focus back
  // on the same button of the moved game (or its other arrow at either end) and announce the new position.
  let pendingListMove = null;
  document.addEventListener('click', (e) => {
    const btn = e.target instanceof Element ? e.target.closest('[data-move-dir]') : null;
    const item = btn?.closest('.custom-list-item');
    const list = item?.closest('.custom-list-games');
    if (!btn || !item || !list || btn.disabled) return;
    pendingListMove = {
      listId: list.dataset.listId,
      appId: item.dataset.appId,
      dir: btn.dataset.moveDir,
      from: listItems(list).indexOf(item),
    };
  });
  const clearPendingListMove = () => { pendingListMove = null; };
  document.body.addEventListener('htmx:responseError', clearPendingListMove);
  document.body.addEventListener('htmx:sendError', clearPendingListMove);

  function restoreListMoveFocus() {
    const move = pendingListMove;
    pendingListMove = null;
    if (!move) return;
    const list = document.querySelector(`.custom-list-games[data-list-id="${CSS.escape(move.listId)}"]`);
    const item = list && listItems(list).find((el) => el.dataset.appId === move.appId);
    if (!item) return;
    const other = move.dir === 'up' ? 'down' : 'up';
    const sameBtn = item.querySelector(`[data-move-dir="${move.dir}"]`);
    const btn = sameBtn && !sameBtn.disabled ? sameBtn : item.querySelector(`[data-move-dir="${other}"]`);
    item.scrollIntoView({ block: 'nearest', inline: 'nearest' });
    btn?.focus({ preventScroll: true });
    if (listItems(list).indexOf(item) !== move.from) announceListPosition(list, item);
  }

  document.body.addEventListener('htmx:afterSwap', (e) => {
    if (e.detail.target?.id === 'lists') {
      if (activeDrag && !activeDrag.list.isConnected) finishDrag(true);
      restoreListMoveFocus();
    }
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
    initChipsFadeFallback(root);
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

  // ---- Back-to-top scroll fallback & focus management ----

  document.addEventListener('focusout', (e) => {
    const btn = e.target;
    if (!(btn instanceof Element) || btn.id !== 'back-to-top') return;
    if (!e.relatedTarget && getComputedStyle(btn).visibility === 'hidden') {
      const main = $('#main');
      if (main) {
        if (!main.hasAttribute('tabindex')) main.setAttribute('tabindex', '-1');
        main.focus({ preventScroll: true });
      }
    }
  });

  let backToTopObserver = null;
  function initBackToTop() {
    backToTopObserver?.disconnect();
    backToTopObserver = null;
    if (window.CSS?.supports?.('container-type', 'scroll-state') || !('IntersectionObserver' in window)) return;
    const sentinel = $('#back-to-top') ? $('.scroll-sentinel') : null;
    if (!sentinel) {
      document.body.classList.remove('is-scrolled');
      return;
    }
    backToTopObserver = new IntersectionObserver((entries) => {
      for (const entry of entries) {
        document.body.classList.toggle('is-scrolled', !entry.isIntersecting);
      }
    });
    backToTopObserver.observe(sentinel);
  }
  initBackToTop();
  document.body.addEventListener('htmx:historyRestore', initBackToTop);

  // ---- Horizontal chips scrollability fade fallback ----

  let chipsFadeObserver = null;
  function initChipsFadeFallback(root = document) {
    if (window.CSS?.supports?.('animation-timeline', 'scroll()') || !('IntersectionObserver' in window)) return;
    const chips = root.matches?.('.chips') ? root : root.querySelector?.('.chips');
    if (!chips) return;
    chipsFadeObserver?.disconnect();
    chipsFadeObserver = null;
    const first = chips.firstElementChild;
    const last = chips.lastElementChild;
    if (!first || !last || first === last) {
      chips.classList.remove('more-start', 'more-end');
      return;
    }
    chipsFadeObserver = new IntersectionObserver((entries) => {
      for (const { target, intersectionRatio } of entries) {
        if (target === first) chips.classList.toggle('more-start', intersectionRatio < 1);
        if (target === last) chips.classList.toggle('more-end', intersectionRatio < 1);
      }
    }, { root: chips, threshold: 1, rootMargin: '1px' });
    chipsFadeObserver.observe(first);
    chipsFadeObserver.observe(last);
  }
  initChipsFadeFallback();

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

  // Fresh results replaced #results: dismiss any stale "refresh the list" prompt only when the
  // request started after the latest sync update arrived.
  document.body.addEventListener('htmx:afterSwap', (e) => {
    if (e.detail.target?.id !== 'results') return;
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
    const form = $('#library');
    if (!form) return;
    const busy = document.body.classList.contains('filters-open') || document.querySelector('dialog[open]');
    if (window.scrollY < 600 && !busy) {
      // The address bar holds the canonical view, so the URL alone describes what to fetch.
      htmx.ajax('GET', location.pathname + location.search, {
        target: '#results', select: '#results', swap: 'outerHTML',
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
  window.addEventListener('pagehide', disconnect);
  window.addEventListener('pageshow', connect);
  connect();
})();
