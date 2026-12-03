// SteamShelf web: the little behaviour htmx doesn't cover. Everything uses event delegation, so it keeps
// working when htmx swaps parts of the page.
(() => {
  'use strict';

  const $ = (selector, root = document) => root.querySelector(selector);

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

  // ---- Toasts ----

  function toast(message, kind = 'info', action = null) {
    const box = $('#toasts');
    if (!box || !message) return;
    const el = document.createElement('div');
    el.className = `toast ${kind}`;
    const text = document.createElement('span');
    text.textContent = message;
    el.append(text);
    let timer = null;
    if (action) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'toast-action';
      btn.textContent = action.label;
      btn.addEventListener('click', () => {
        clearTimeout(timer);
        el.remove();
        action.onClick();
      });
      el.append(btn);
    }
    box.append(el);
    timer = setTimeout(() => el.remove(), kind === 'error' ? 8000 : action ? 6000 : 4500);
  }

  // Server responses can ask for a toast or to close the dialog through the HX-Trigger header.
  document.body.addEventListener('toast', (e) => toast(e.detail.value));
  document.body.addEventListener('clear-search', () => {
    const q = $('#q');
    if (q) q.value = '';
  });
  document.body.addEventListener('dialog-close', () => document.querySelectorAll('dialog[open]').forEach((d) => d.close()));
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
    toast("Couldn't reach SteamShelf. Check your connection.", 'error');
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

  document.body.addEventListener('htmx:beforeRequest', (e) => {
    if (e.detail.elt?.id === 'game' && e.detail.elt.dataset.pollStopped === '1') {
      e.preventDefault();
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

  let filtersTrigger = null;

  function setFiltersOpen(open) {
    document.body.classList.toggle('filters-open', open);
    document.querySelectorAll('[data-filters-open]').forEach((b) => b.setAttribute('aria-expanded', String(open)));
    if (open) {
      $('#filters .filters-head button')?.focus();
    } else if (filtersTrigger?.isConnected) {
      filtersTrigger.focus();
      filtersTrigger = null;
    }
  }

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
        // The dialog runs its automatic search each time it opens, like the app.
        const results = dialog.querySelector('[hx-trigger="dialog-open"]');
        if (results) htmx.trigger(results, 'dialog-open');
      }
    }
    if (target.closest('[data-dialog-close]')) target.closest('dialog')?.close();

    // "Library" goes back in history when we came from it, so the list keeps its filters and scroll position.
    const back = target.closest('a[data-back]');
    if (back && document.referrer) {
      const from = new URL(document.referrer);
      if (from.origin === location.origin && from.pathname === '/' && history.length > 1) {
        e.preventDefault();
        history.back();
      }
    }
  });

  // Clicking the dialog backdrop closes it.
  document.addEventListener('click', (e) => {
    if (e.target instanceof HTMLDialogElement && e.target.open) {
      const r = e.target.getBoundingClientRect();
      const inside = e.clientX >= r.left && e.clientX <= r.right && e.clientY >= r.top && e.clientY <= r.bottom;
      if (!inside) e.target.close();
    }
  });

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && document.body.classList.contains('filters-open')) setFiltersOpen(false);
    // "/" jumps to the search box, as on many sites.
    if (e.key === '/' && !e.ctrlKey && !e.metaKey && !e.altKey) {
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

  const reducedMotion = () => Boolean(window.matchMedia?.('(prefers-reduced-motion: reduce)').matches);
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

  function clearItemSettle(item) {
    if (item._ssSettleTimer) {
      clearTimeout(item._ssSettleTimer);
      item._ssSettleTimer = 0;
    }
    item.style.transition = '';
    item.style.transform = '';
    item.classList.remove('dragging');
  }

  function updateDragPosition() {
    if (!activeDrag || !activeDrag.active) return;
    const { list, item, clientY, grabOffset, itemHeight } = activeDrag;
    const listTop = list.getBoundingClientRect().top;
    const minTop = listTop - 24;
    const maxTop = listTop + list.offsetHeight - itemHeight + 24;
    const desiredTop = Math.max(minTop, Math.min(maxTop, clientY - grabOffset));
    const visualBottom = desiredTop + itemHeight;

    let moved = false;
    let beforeTops = null;
    const recordBefore = () => {
      if (beforeTops) return;
      beforeTops = new Map();
      for (const el of listItems(list)) {
        if (el !== item) beforeTops.set(el, el.getBoundingClientRect().top);
      }
    };

    while (true) {
      const prev = item.previousElementSibling;
      if (prev?.classList.contains('custom-list-item')) {
        const prevCenter = listTop + prev.offsetTop + prev.offsetHeight / 2;
        if (desiredTop < prevCenter) {
          recordBefore();
          list.insertBefore(item, prev);
          moved = true;
          continue;
        }
      }
      const next = item.nextElementSibling;
      if (next?.classList.contains('custom-list-item')) {
        const nextCenter = listTop + next.offsetTop + next.offsetHeight / 2;
        if (visualBottom > nextCenter) {
          recordBefore();
          list.insertBefore(item, next.nextElementSibling);
          moved = true;
          continue;
        }
      }
      break;
    }

    if (moved) {
      if (!reducedMotion() && beforeTops) {
        const newListTop = list.getBoundingClientRect().top;
        const toAnimate = [];
        for (const [el, oldTop] of beforeTops) {
          const dy = oldTop - (newListTop + el.offsetTop);
          if (Math.abs(dy) > 0.5) {
            el.style.transition = 'none';
            el.style.transform = `translate3d(0, ${dy}px, 0)`;
            toAnimate.push(el);
          }
        }
        if (toAnimate.length > 0) {
          void list.offsetHeight;
          for (const el of toAnimate) {
            el.style.transition = 'transform 180ms cubic-bezier(0.2, 0, 0, 1)';
            el.style.transform = '';
          }
        }
      }
      syncListMetadata(list);
    }

    const naturalTop = list.getBoundingClientRect().top + item.offsetTop;
    item.style.transform = `translate3d(0, ${desiredTop - naturalTop}px, 0)`;
  }

  function autoScrollTick() {
    if (!activeDrag || !activeDrag.active) return;
    const topZone = 112;
    const bottomZone = window.innerHeight - 64;
    const rect = activeDrag.list.getBoundingClientRect();
    let delta = 0;
    if (activeDrag.clientY < topZone && rect.top < topZone) {
      delta = -Math.ceil(((topZone - activeDrag.clientY) / topZone) * 14);
    } else if (activeDrag.clientY > bottomZone && rect.bottom > bottomZone) {
      delta = Math.ceil(((activeDrag.clientY - bottomZone) / 64) * 14);
    }
    if (delta !== 0) {
      const before = window.scrollY;
      window.scrollBy(0, delta);
      if (window.scrollY !== before) updateDragPosition();
    }
    activeDrag.rafId = requestAnimationFrame(autoScrollTick);
  }

  function activateDrag() {
    if (!activeDrag || activeDrag.active) return;
    activeDrag.active = true;
    const { list, item } = activeDrag;
    listItems(list).forEach((el) => {
      if (el._ssSettleTimer) {
        clearTimeout(el._ssSettleTimer);
        el._ssSettleTimer = 0;
      }
      el.style.transition = '';
      el.style.transform = '';
      el.classList.remove('dragging');
    });
    const listTop = list.getBoundingClientRect().top;
    activeDrag.grabOffset = activeDrag.startY - (listTop + item.offsetTop);
    activeDrag.itemHeight = item.offsetHeight;
    list.classList.add('is-dragging-list');
    item.classList.add('dragging');
    document.body.classList.add('is-dragging');
    activeDrag.rafId = requestAnimationFrame(autoScrollTick);
  }

  function detachDragListeners() {
    window.removeEventListener('pointermove', onDragMove);
    window.removeEventListener('pointerup', onDragUp);
    window.removeEventListener('pointercancel', onDragCancel);
    window.removeEventListener('keydown', onDragKeyDown);
    window.removeEventListener('blur', onDragCancel);
  }

  function finishDrag(cancelled) {
    if (!activeDrag) return;
    const drag = activeDrag;
    activeDrag = null;
    detachDragListeners();
    if (drag.rafId) cancelAnimationFrame(drag.rafId);

    if (!drag.active) return;
    suppressClickItem = drag.item;
    setTimeout(() => {
      if (suppressClickItem === drag.item) suppressClickItem = null;
    }, 0);
    document.body.classList.remove('is-dragging');
    drag.list.classList.remove('is-dragging-list');

    if (cancelled || !drag.list.isConnected) {
      listItems(drag.list).forEach((el) => {
        el.style.transition = '';
        el.style.transform = '';
      });
      drag.item.classList.remove('dragging');
      if (drag.list.isConnected) {
        drag.initialNodes.forEach((node) => drag.list.append(node));
        syncListMetadata(drag.list);
      }
      return;
    }

    const item = drag.item;
    if (!reducedMotion()) {
      item.style.transition = 'transform 150ms cubic-bezier(0.2, 0, 0, 1)';
      item.style.transform = '';
      const cleanup = () => {
        if (activeDrag?.item === item) return;
        clearItemSettle(item);
      };
      item.addEventListener('transitionend', cleanup, { once: true });
      item._ssSettleTimer = setTimeout(cleanup, 200);
    } else {
      clearItemSettle(item);
    }

    syncListMetadata(drag.list);
    const newOrder = listOrder(drag.list);
    if (newOrder.join(',') !== drag.initialOrder.join(',')) {
      persistListOrder(drag.list, newOrder, drag.initialOrder);
    }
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

    const fromHandle = Boolean(target.closest('.drag-handle'));
    if (!fromHandle) {
      if (e.pointerType !== 'mouse') return;
      if (target.closest('.list-item-actions, button, input, select, textarea')) return;
    } else {
      e.preventDefault();
    }

    activeDrag = {
      list,
      item,
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      clientY: e.clientY,
      fromHandle,
      active: false,
      grabOffset: 0,
      itemHeight: 0,
      initialOrder: listOrder(list),
      initialNodes: listItems(list),
      rafId: 0,
    };
    window.addEventListener('pointermove', onDragMove, { passive: false });
    window.addEventListener('pointerup', onDragUp);
    window.addEventListener('pointercancel', onDragCancel);
    window.addEventListener('keydown', onDragKeyDown);
    window.addEventListener('blur', onDragCancel);
  });

  document.body.addEventListener('htmx:afterSwap', (e) => {
    if (e.detail.target?.id === 'lists') {
      if (activeDrag && !activeDrag.list.isConnected) finishDrag(true);
    }
    const game = $('#game');
    if (game?.dataset.gameName) {
      const nextTitle = `${game.dataset.gameName} · SteamShelf`;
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
    const min = slider.min || '1';
    const max = slider.max || '10';
    const formatted = formatRating(slider.value);
    slider.style.setProperty('--attr-min', min);
    slider.style.setProperty('--attr-max', max);
    slider.style.setProperty('--control-value', slider.value);
    slider.setAttribute('aria-valuetext', `${formatted} out of 10`);
    const form = slider.closest('[data-rating-form]');
    const readout = form?.querySelector('[data-rating-value]');
    if (readout) readout.textContent = formatted;
  }

  function syncAllRatingSliders(root = document) {
    root.querySelectorAll('[data-rating-slider]').forEach(syncRatingSlider);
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

  document.body.addEventListener('htmx:afterSwap', (e) => {
    syncAllRatingSliders(e.detail.target || document);
  });
  syncAllRatingSliders();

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
    track.classList.toggle('indeterminate', !(s.total > 0));
    $('span', track).style.width = s.total > 0 ? `${Math.round((s.done * 100) / s.total)}%` : '0%';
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
