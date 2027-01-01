(function () {
  'use strict';

  var LETTERS = ['А', 'Б', 'В', 'Г'];
  // Keep in sync with Palette.OPTION_COLORS in the TV app: amber, indigo-blue,
  // pink, emerald — four clearly different colours on both screens.
  var OPTION_COLORS = ['#EBA83C', '#5C8DFF', '#E8669A', '#3FCB7A'];
  var KEY_NAME = 'tq_name';
  var KEY_TOKEN = 'tq_token';
  var KEY_AUTOCONNECT = 'tq_autoconnect';
  var CONNECT_ERROR =
    'Не удалось подключиться к телевизору. Проверьте, что он включён и находится в той же Wi‑Fi сети, затем попробуйте ещё раз.';

  var els = {
    joinScreen: document.getElementById('join-screen'),
    gameScreen: document.getElementById('game-screen'),
    joinForm: document.getElementById('join-form'),
    waitingCard: document.getElementById('waiting-card'),
    waitingTitle: document.getElementById('waiting-title'),
    waitingText: document.getElementById('waiting-text'),
    nameInput: document.getElementById('name-input'),
    joinBtn: document.getElementById('join-btn'),
    joinStatus: document.getElementById('join-status'),
    gameContent: document.getElementById('game-content'),
    topbarRound: document.getElementById('topbar-round'),
    playerName: document.getElementById('player-name'),
    playerHostBadge: document.getElementById('player-host-badge'),
    playerScore: document.getElementById('player-score'),
    connBanner: document.getElementById('conn-banner')
  };

  var ws = null;
  var state = null;
  var you = null;
  var myId = null;
  var myToken = null;
  var joinRequest = null;
  var viewKey = '';
  var localDeadline = 0;
  var localDuration = 0;
  var localAnswered = false;
  var pendingOption = null;
  var inSession = false;
  var fatalJoin = false;
  var reconnectTimer = null;
  var reconnectDelay = 300;
  var isJoining = false;
  var socketReady = false;
  var lastServerMessageAt = 0;
  var connBannerTimer = null;
  // Guards against slow/hanging handshakes and against false-positive
  // reconnects when the tab was hidden or timers were throttled.
  var connectTimer = null;
  var probeTimer = null;
  var themesCatalog = [];
  var hostModeSelect = false;
  var hostStartPending = false;
  var hostNotice = '';
  // Player answer breakdown sheet (opened by tapping a name on the results).
  var detailSheet = null;
  var detailSheetVersion = null;
  // Host-only "finish the game early" confirmation.
  var finishConfirm = null;
  // True while the TV is in an active game and this phone is waiting for the
  // next lobby (for example after a longer network drop or a page reload).
  var waitingForLobby = false;
  var connectFailures = 0;

  // Dynamic references for the current view.
  var timerEl = null;
  var progressEl = null;
  var answerButtons = [];
  var answerStatusEl = null;
  var introCountdownEl = null;
  var introProgressEl = null;

  // ------------------------------------------------------------- storage

  function lsGet(key) {
    try { return window.localStorage.getItem(key); } catch (_) { return null; }
  }
  function lsSet(key, value) {
    try { window.localStorage.setItem(key, value); } catch (_) { /* private mode */ }
  }
  function ssGet(key) {
    try { return window.sessionStorage.getItem(key); } catch (_) { return null; }
  }
  function ssSet(key, value) {
    try { window.sessionStorage.setItem(key, value); } catch (_) { /* private mode */ }
  }
  function ssRemove(key) {
    try { window.sessionStorage.removeItem(key); } catch (_) { /* private mode */ }
  }

  // ------------------------------------------------------------- helpers

  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function append(parent) {
    for (var i = 1; i < arguments.length; i++) {
      var child = arguments[i];
      if (child !== null && child !== undefined) parent.appendChild(child);
    }
    return parent;
  }

  function clear(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
  }

  function formatScore(value) {
    var n = Math.round(Number(value) || 0);
    return String(n).replace(/\B(?=(\d{3})+(?!\d))/g, '\u00A0');
  }

  function plural(number, one, few, many) {
    var n = Math.abs(Math.round(Number(number) || 0));
    var mod10 = n % 10;
    var mod100 = n % 100;
    if (mod10 === 1 && mod100 !== 11) return one;
    if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return few;
    return many;
  }

  function pointsText(value) {
    var n = Math.round(Number(value) || 0);
    return formatScore(n) + '\u00A0' + plural(n, 'очко', 'очка', 'очков');
  }

  function wsUrl() {
    var proto = window.location.protocol === 'https:' ? 'wss://' : 'ws://';
    return proto + window.location.host + '/ws';
  }

  function socketOpen() {
    return !!(ws && ws.readyState === WebSocket.OPEN);
  }

  function sendJson(payload) {
    if (!socketOpen()) return false;
    try {
      ws.send(JSON.stringify(payload));
      return true;
    } catch (_) {
      return false;
    }
  }

  // ------------------------------------------------------------- connection

  function clearConnectTimer() {
    if (connectTimer) {
      window.clearTimeout(connectTimer);
      connectTimer = null;
    }
  }

  function clearProbeTimer() {
    if (probeTimer) {
      window.clearTimeout(probeTimer);
      probeTimer = null;
    }
  }

  function dropSocket() {
    if (reconnectTimer) {
      window.clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    if (connBannerTimer) {
      window.clearTimeout(connBannerTimer);
      connBannerTimer = null;
    }
    clearConnectTimer();
    clearProbeTimer();
    socketReady = false;
    var old = ws;
    ws = null;
    if (old) {
      old.onopen = null;
      old.onmessage = null;
      old.onclose = null;
      old.onerror = null;
      try { old.close(); } catch (_) { /* ignore */ }
    }
  }

  function openSocket() {
    if (fatalJoin || !joinRequest) return;
    if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;
    var sock;
    try {
      sock = new WebSocket(wsUrl());
    } catch (_) {
      handleSocketClosed();
      return;
    }
    socketReady = false;
    ws = sock;

    // A handshake that hangs in CONNECTING (dead Wi-Fi, captive portal) must
    // not block reconnection forever.
    clearConnectTimer();
    connectTimer = window.setTimeout(function () {
      connectTimer = null;
      if (ws !== sock || sock.readyState !== WebSocket.CONNECTING) return;
      ws = null;
      socketReady = false;
      try {
        sock.onopen = null;
        sock.onmessage = null;
        sock.onclose = null;
        sock.onerror = null;
        sock.close();
      } catch (_) { /* ignore */ }
      handleSocketClosed();
    }, 8000);

    sock.onopen = function () {
      if (ws !== sock || !joinRequest) return;
      clearConnectTimer();
      reconnectDelay = 300;
      var payload = { type: 'join', name: joinRequest.name };
      if (joinRequest.token) payload.token = joinRequest.token;
      try {
        sock.send(JSON.stringify(payload));
      } catch (_) {
        try { sock.close(); } catch (__) { /* ignore */ }
      }
    };

    sock.onmessage = function (event) {
      if (ws !== sock) return;
      var msg;
      try { msg = JSON.parse(event.data); } catch (_) { return; }
      handleMessage(msg);
    };

    sock.onclose = function () {
      if (ws !== sock) return;
      clearConnectTimer();
      clearProbeTimer();
      ws = null;
      socketReady = false;
      handleSocketClosed();
    };

    sock.onerror = function () { /* onclose will follow */ };
  }

  function scheduleReconnect() {
    if (reconnectTimer || fatalJoin || !joinRequest) return;
    var delay;
    if (waitingForLobby) {
      // Gently check once every ~2 seconds whether the game has ended.
      delay = 2000 + Math.floor(Math.random() * 400);
    } else {
      delay = reconnectDelay + Math.floor(Math.random() * 150);
      reconnectDelay = Math.min(3000, Math.max(300, Math.round(reconnectDelay * 1.7)));
    }
    reconnectTimer = window.setTimeout(function () {
      reconnectTimer = null;
      if (!fatalJoin && joinRequest) openSocket();
    }, delay);
  }

  function handleSocketClosed() {
    if (fatalJoin) return;
    if (inSession) {
      if (waitingForLobby) {
        // Keep the "waiting for the next lobby" screen; retry quietly.
        showWaitingForLobby();
      } else if (state == null) {
        // Automatic reconnect after a reload/reopen: never fall back to the
        // name form on a transient failure — show "connecting" and retry.
        connectFailures++;
        if (connectFailures >= 4) {
          inSession = false;
          showJoinScreen(CONNECT_ERROR, true, false);
          return;
        }
        showConnectingScreen();
      } else {
        // A game session is already on screen: stay on it, show the banner and
        // reconnect in the background. Never throw the player to the start.
        showGameScreen();
        scheduleConnBanner();
        refreshQuestionUi();
      }
      scheduleReconnect();
    } else {
      showJoinScreen(CONNECT_ERROR, true, false);
    }
  }

  function handleFatal(message) {
    fatalJoin = true;
    inSession = false;
    waitingForLobby = false;
    dropSocket();
    ssRemove(KEY_AUTOCONNECT);
    state = null;
    you = null;
    myId = null;
    viewKey = '';
    hostModeSelect = false;
    hostStartPending = false;
    hostNotice = '';
    resetViewRefs();
    showJoinScreen(message || 'Не удалось войти в игру.', true, false);
  }

  function handleMessage(msg) {
    if (!msg || typeof msg.type !== 'string') return;
    lastServerMessageAt = Date.now();
    clearProbeTimer();

    if (msg.type === 'pong') {
      return;
    }

    if (msg.type === 'welcome') {
      fatalJoin = false;
      inSession = true;
      waitingForLobby = false;
      connectFailures = 0;
      socketReady = true;
      reconnectDelay = 300;
      if (reconnectTimer) {
        window.clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      myId = msg.playerId;
      myToken = msg.token;
      you = msg.you || null;
      state = msg.state;
      if (Array.isArray(msg.themes)) themesCatalog = msg.themes;
      // Keep hostModeSelect across a reconnect in the lobby: a short socket
      // blip must not throw the host out of the mode-selection screen.
      if (state.phase !== 'LOBBY') {
        hostModeSelect = false;
        hostStartPending = false;
      }
      hostNotice = '';
      var name = (you && you.name) || (joinRequest && joinRequest.name) || '';
      lsSet(KEY_NAME, name);
      lsSet(KEY_TOKEN, myToken);
      ssSet(KEY_AUTOCONNECT, '1');
      joinRequest = { name: name, token: myToken };
      viewKey = '';
      localAnswered = false;
      pendingOption = null;
      showConnBanner(false);
      showGameScreen();
      renderState();
      return;
    }

    if (msg.type === 'state') {
      if (!inSession || !msg.state) return;
      state = msg.state;
      you = msg.you || null;
      if (Array.isArray(msg.themes)) themesCatalog = msg.themes;
      if (state.phase !== 'LOBBY') {
        hostModeSelect = false;
        hostStartPending = false;
        hostNotice = '';
      }
      renderState();
      return;
    }

    if (msg.type === 'error') {
      // The TV is in the middle of a game while this phone was away (long
      // network drop, screen off, page reload). Do not throw the player back
      // to the start: wait on a calm screen and join automatically as soon as
      // the lobby is back.
      if (msg.code === 'GAME_IN_PROGRESS' && joinRequest) {
        waitingForLobby = true;
        inSession = true;
        socketReady = false;
        reconnectDelay = 300;
        showWaitingForLobby();
        return;
      }
      if (msg.fatal) {
        handleFatal(msg.message);
      } else {
        hostStartPending = false;
        hostNotice = msg.message || 'Не удалось выполнить действие.';
        rerender();
      }
    }
  }

  function forceReconnect() {
    if (fatalJoin || !inSession || !joinRequest) return;
    clearProbeTimer();
    if (ws) {
      try { ws.close(); } catch (_) { /* ignore */ }
      return;
    }
    if (reconnectTimer) {
      window.clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    reconnectDelay = 300;
    openSocket();
  }

  /**
   * Liveness probe used by the heartbeat, on tab focus and when the network
   * comes back. Instead of dropping a socket just because no frame arrived
   * for a while (timers are throttled in background tabs, the screen may have
   * been off), send a ping first and give the pong a few seconds. Only if the
   * socket stays silent after that fresh probe is it considered dead.
   * A socket that is already closed is reopened immediately, keeping the
   * grace period of the game server.
   */
  function probeConnection() {
    if (!inSession || fatalJoin || !joinRequest) return;
    if (!ws || ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
      if (reconnectTimer) {
        window.clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      reconnectDelay = 300;
      openSocket();
      return;
    }
    if (ws.readyState !== WebSocket.OPEN) return; // CONNECTING: guarded by connectTimer
    var now = Date.now();
    if (now - lastServerMessageAt > 26000 && !probeTimer) {
      probeTimer = window.setTimeout(function () {
        probeTimer = null;
        if (!inSession || fatalJoin || !socketOpen()) return;
        if (Date.now() - lastServerMessageAt > 26000) {
          forceReconnect();
        }
      }, 4000);
    }
    sendJson({ type: 'ping' });
  }

  function showConnBanner(show) {
    if (show) {
      if (connBannerTimer) {
        window.clearTimeout(connBannerTimer);
        connBannerTimer = null;
      }
      els.connBanner.classList.remove('hidden');
    } else {
      if (connBannerTimer) {
        window.clearTimeout(connBannerTimer);
        connBannerTimer = null;
      }
      els.connBanner.classList.add('hidden');
    }
  }

  // Do not flash the banner for a short Wi-Fi blip: show it only if
  // reconnecting takes longer than ~1.2 seconds.
  function scheduleConnBanner() {
    if (connBannerTimer || waitingForLobby || !els.connBanner.classList.contains('hidden')) return;
    connBannerTimer = window.setTimeout(function () {
      connBannerTimer = null;
      if (inSession && !fatalJoin && !socketReady && !waitingForLobby) {
        els.connBanner.classList.remove('hidden');
      }
    }, 1200);
  }

  function showWaitingCard(title, text) {
    els.gameScreen.classList.add('hidden');
    els.joinScreen.classList.remove('hidden');
    els.joinForm.classList.add('hidden');
    els.waitingCard.classList.remove('hidden');
    if (els.waitingTitle) els.waitingTitle.textContent = title;
    if (els.waitingText) els.waitingText.textContent = text;
    showConnBanner(false);
  }

  function showWaitingForLobby() {
    showWaitingCard(
      'Игра уже идёт',
      'Оставайтесь на этой странице — подключимся автоматически, когда на телевизоре снова появится лобби.'
    );
  }

  function showConnectingScreen() {
    showWaitingCard(
      'Подключаемся к телевизору…',
      'Проверяем связь с игрой. Если телевизор доступен, вы вернётесь в игру автоматически.'
    );
  }

  function showJoinScreen(message, isError, busy) {
    els.gameScreen.classList.add('hidden');
    els.joinScreen.classList.remove('hidden');
    els.joinForm.classList.remove('hidden');
    els.waitingCard.classList.add('hidden');
    showConnBanner(false);
    isJoining = !!busy;
    els.nameInput.disabled = isJoining;
    els.joinBtn.disabled = isJoining;
    els.joinBtn.textContent = isJoining ? 'Подключаемся…' : 'Войти в игру';
    els.joinStatus.textContent = message || '';
    els.joinStatus.classList.toggle('is-error', !!isError && !!message);
  }

  function showGameScreen() {
    els.joinScreen.classList.add('hidden');
    els.gameScreen.classList.remove('hidden');
    showConnBanner(false);
  }

  // ------------------------------------------------------------- join form

  els.joinForm.addEventListener('submit', function (event) {
    event.preventDefault();
    if (isJoining) return;

    var name = els.nameInput.value.replace(/\s+/g, ' ').trim();
    if (!name) {
      els.joinStatus.textContent = 'Введите имя.';
      els.joinStatus.classList.add('is-error');
      els.nameInput.focus();
      return;
    }

    var token = null;
    var savedName = lsGet(KEY_NAME) || '';
    var savedToken = lsGet(KEY_TOKEN) || '';
    if (savedToken && savedName === name) token = savedToken;

    dropSocket();
    fatalJoin = false;
    inSession = false;
    waitingForLobby = false;
    reconnectDelay = 300;
    state = null;
    you = null;
    myId = null;
    viewKey = '';
    hostModeSelect = false;
    hostStartPending = false;
    hostNotice = '';
    socketReady = false;
    resetViewRefs();
    clear(els.gameContent);
    joinRequest = { name: name, token: token };
    showJoinScreen('Подключаемся к телевизору…', false, true);
    openSocket();
  });

  els.nameInput.addEventListener('input', function () {
    if (!isJoining) els.joinStatus.classList.remove('is-error');
  });

  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState !== 'visible') return;
    if (!inSession || fatalJoin || !joinRequest) return;
    // Returning to the tab after it was hidden: timers were throttled, so the
    // clock gap means nothing. Probe the existing socket instead of dropping it.
    clearProbeTimer();
    probeConnection();
  });

  window.addEventListener('online', function () {
    if (!inSession || fatalJoin || !joinRequest) return;
    clearProbeTimer();
    probeConnection();
  });

  window.addEventListener('pagehide', function () {
    clearConnectTimer();
    clearProbeTimer();
    if (ws) {
      try { ws.close(1000); } catch (_) { /* ignore */ }
    }
  });

  // Application-level heartbeat: the phone sends "ping" and the server sends
  // a tiny {"type":"keepalive"} text frame; idle connections stay alive from
  // both sides without WebSocket Ping frames.
  window.setInterval(function () {
    if (!inSession || fatalJoin) return;
    probeConnection();
  }, 8000);

  // ------------------------------------------------------------- rendering

  function isHost() {
    return !!(you && you.isHost);
  }

  function rerender() {
    if (!state) return;
    viewKey = '';
    renderState();
  }

  function stateKey(s) {
    if (s.paused) {
      return 'PAUSED:' + s.phase + ':' + s.roundIndex + ':' + s.questionIndex + ':' + s.version;
    }
    if (s.phase === 'LOBBY' && hostModeSelect && isHost()) {
      return 'HOST_MODE:' + s.version + ':' + (hostStartPending ? 'p' : 'r');
    }
    switch (s.phase) {
      case 'LOBBY':
        return 'LOBBY:' + s.version;
      case 'ROUND_INTRO': {
        var round = (s.rounds && s.rounds[s.roundIndex]) || {};
        return 'INTRO:' + s.roundIndex + ':' + (round.themeId || '');
      }
      case 'QUESTION':
        return 'QUESTION:' + s.roundIndex + ':' + s.questionIndex;
      case 'REVEAL':
        return 'REVEAL:' + s.roundIndex + ':' + s.questionIndex + ':' + s.version;
      case 'ROUND_RESULT':
        return 'ROUND_RESULT:' + s.roundIndex + ':' + s.version;
      case 'FINAL':
        return 'FINAL:' + s.version;
      default:
        return String(s.phase);
    }
  }

  function resetViewRefs() {
    timerEl = null;
    progressEl = null;
    answerButtons = [];
    answerStatusEl = null;
    introCountdownEl = null;
    introProgressEl = null;
  }

  function updateTopbar() {
    var s = state;
    var label = 'Лобби';
    if (s.phase === 'FINAL') {
      label = 'Итоги';
    } else if (s.phase !== 'LOBBY') {
      label = 'Раунд ' + (s.roundIndex + 1) + ' из ' + s.config.rounds;
    }
    els.topbarRound.textContent = label;
  }

  function updatePlayerBar() {
    var me = null;
    for (var i = 0; i < state.players.length; i++) {
      if (state.players[i].id === myId) { me = state.players[i]; break; }
    }
    els.playerName.textContent = me ? me.name : ((you && you.name) || '');
    els.playerHostBadge.classList.toggle('hidden', !isHost());
    els.playerScore.textContent = pointsText(me ? me.score : 0);
  }

  function renderState() {
    if (!state) return;
    if (state.phase !== 'LOBBY') {
      hostModeSelect = false;
      hostStartPending = false;
      hostNotice = '';
    }
    if (hostModeSelect && !isHost()) {
      hostModeSelect = false;
      hostStartPending = false;
      hostNotice = '';
    }
    updateTopbar();
    updatePlayerBar();

    if (detailSheet) {
      var stillResult =
        !state.paused && (state.phase === 'FINAL' || state.phase === 'ROUND_RESULT');
      if (!stillResult || detailSheetVersion !== state.version) closePlayerDetails();
    }
    if (finishConfirm && (state.phase === 'LOBBY' || state.phase === 'FINAL')) {
      closeFinishConfirm();
    }

    var key = stateKey(state);
    var keyChanged = key !== viewKey;

    if (keyChanged) {
      viewKey = key;
      resetViewRefs();
      localAnswered = state.phase === 'QUESTION' && !!(you && you.answered);
      pendingOption =
        state.phase === 'QUESTION' && localAnswered && typeof you.chosenIndex === 'number'
          ? you.chosenIndex
          : null;
    } else if (state.phase === 'QUESTION' && !state.paused) {
      if (you && you.answered && !localAnswered) {
        localAnswered = true;
        if (typeof you.chosenIndex === 'number') pendingOption = you.chosenIndex;
      }
    }

    if (
      !state.paused &&
      (state.phase === 'QUESTION' || state.phase === 'ROUND_INTRO') &&
      typeof state.durationMs === 'number'
    ) {
      localDuration = state.durationMs;
      localDeadline =
        window.performance.now() + (typeof state.remainingMs === 'number' ? state.remainingMs : 0);
    }

    if (keyChanged) buildView();

    if (!state.paused && state.phase === 'QUESTION') refreshQuestionUi();
    updateTimer();
  }

  function canResumeFromPhone() {
    if (!state || !state.paused) return false;
    return isHost() || (!!state.pausedByPlayerId && state.pausedByPlayerId === myId);
  }

  function pauseFromPhone() {
    if (!state || !state.paused) {
      if (!sendJson({ type: 'pause' })) {
        scheduleConnBanner();
      }
    }
  }

  function buildPauseButton() {
    var button = el('button', 'btn btn-secondary btn-block btn-pause', 'Пауза');
    button.type = 'button';
    button.addEventListener('click', pauseFromPhone);
    return button;
  }

  function buildHostContinueButton(label) {
    var button = el('button', 'btn btn-primary btn-block btn-host-action', label);
    button.type = 'button';
    button.addEventListener('click', function () {
      button.disabled = true;
      if (!sendJson({ type: 'host_continue' })) {
        button.disabled = false;
      }
    });
    return button;
  }

  function buildPaused() {
    var s = state;
    var round = (s.rounds && s.rounds[s.roundIndex]) || {};
    var canResume = canResumeFromPhone();
    var view = el('div', 'view pause-view');
    var card = el('section', 'card pause-card');
    append(
      card,
      el('div', 'pause-kicker', 'Пауза'),
      el('h2', 'pause-title', 'Игра приостановлена')
    );
    var contextLine = '';
    if (s.phase === 'ROUND_INTRO') {
      contextLine =
        'Раунд ' + (s.roundIndex + 1) + ' из ' + s.config.rounds +
        ' · тема «' + (s.roundTheme || round.themeTitle || '—') + '»';
    } else if (s.phase === 'QUESTION' || s.phase === 'REVEAL') {
      contextLine =
        'Раунд ' + (s.roundIndex + 1) + ' из ' + s.config.rounds +
        ' · вопрос ' + (s.questionIndex + 1) + ' из ' + s.config.questionsPerRound;
    }
    if (contextLine) card.appendChild(el('div', 'pause-context', contextLine));
    card.appendChild(
      el('p', 'pause-text', 'Таймер остановлен. Все игроки видят экран паузы, ответы сейчас не принимаются.')
    );

    if (canResume) {
      var resume = el('button', 'btn btn-primary btn-block btn-resume', 'Продолжить');
      resume.type = 'button';
      resume.addEventListener('click', function () {
        resume.disabled = true;
        if (!sendJson({ type: 'resume' })) {
          resume.disabled = false;
        }
      });
      card.appendChild(resume);
      card.appendChild(el('div', 'pause-caption', 'Нажмите, когда все будут готовы.'));
    } else {
      card.appendChild(el('div', 'pause-wait', 'Продолжит ведущий или тот, кто поставил паузу.'));
    }

    append(
      view,
      card,
      el(
        'p',
        'wait-note',
        canResume
          ? 'После продолжения отсчёт пойдёт с того же места.'
          : 'Как только игру продолжат, отсчёт пойдёт с того же места.'
      )
    );
    return view;
  }

  function closeFinishConfirm() {
    if (finishConfirm && finishConfirm.parentNode) {
      finishConfirm.parentNode.removeChild(finishConfirm);
    }
    finishConfirm = null;
  }

  function openFinishGameConfirm() {
    if (!isHost() || !state || state.phase === 'LOBBY' || state.phase === 'FINAL') return;
    closeFinishConfirm();
    var overlay = el('div', 'sheet-overlay finish-overlay');
    overlay.addEventListener('click', function (ev) {
      if (ev.target === overlay) closeFinishConfirm();
    });
    var card = el('section', 'sheet finish-sheet');
    card.setAttribute('role', 'dialog');
    card.setAttribute('aria-modal', 'true');
    card.appendChild(el('div', 'eyebrow', 'Досрочное завершение'));
    card.appendChild(el('h2', 'finish-title', 'Завершить игру?'));
    card.appendChild(
      el(
        'p',
        'finish-text',
        'Текущая партия завершится, а все игроки вернутся в лобби. Использованные вопросы не будут повторяться.'
      )
    );
    var actions = el('div', 'finish-actions');
    var cancel = el('button', 'btn btn-secondary btn-block', 'Продолжить игру');
    cancel.type = 'button';
    cancel.addEventListener('click', closeFinishConfirm);
    var confirm = el('button', 'btn btn-block btn-finish-confirm', 'Завершить игру');
    confirm.type = 'button';
    confirm.addEventListener('click', function () {
      confirm.disabled = true;
      if (!sendJson({ type: 'abort_game' })) {
        confirm.disabled = false;
        closeFinishConfirm();
        scheduleConnBanner();
        return;
      }
      closeFinishConfirm();
    });
    append(actions, cancel, confirm);
    card.appendChild(actions);
    overlay.appendChild(card);
    document.body.appendChild(overlay);
    finishConfirm = overlay;
    cancel.focus();
  }

  function buildFinishGameBlock() {
    var wrap = el('div', 'finish-game-block');
    var button = el('button', 'btn btn-block btn-finish-game', 'Завершить игру');
    button.type = 'button';
    button.addEventListener('click', openFinishGameConfirm);
    wrap.appendChild(button);
    wrap.appendChild(el('p', 'finish-game-note', 'Досрочно завершить партию и вернуться в лобби'));
    return wrap;
  }

  function buildView() {
    clear(els.gameContent);
    if (state.paused) {
      var pausedView = buildPaused();
      if (isHost() && state.phase !== 'LOBBY' && state.phase !== 'FINAL') {
        pausedView.appendChild(buildFinishGameBlock());
      }
      els.gameContent.appendChild(pausedView);
      return;
    }
    if (state.phase === 'LOBBY' && hostModeSelect && isHost()) {
      els.gameContent.appendChild(buildHostModeSelect());
      return;
    }
    var view = null;
    switch (state.phase) {
      case 'LOBBY':
        view = buildLobby();
        break;
      case 'ROUND_INTRO':
        view = buildIntro();
        break;
      case 'QUESTION':
        view = buildQuestion();
        break;
      case 'REVEAL':
        view = buildReveal();
        break;
      case 'ROUND_RESULT':
        view = buildRoundResult();
        break;
      case 'FINAL':
        view = buildFinal();
        break;
      default:
        view = el('div', 'view');
        break;
    }
    // Host-only: finish the game early and return everyone to the lobby.
    if (view && isHost() && state.phase !== 'LOBBY' && state.phase !== 'FINAL') {
      view.appendChild(buildFinishGameBlock());
    }
    if (view) els.gameContent.appendChild(view);
  }

  function startGameFromPhone(themeId) {
    if (!isHost() || hostStartPending) return;
    hostStartPending = true;
    hostNotice = '';
    var payload = { type: 'start_game' };
    if (themeId) payload.themeId = themeId;
    if (!sendJson(payload)) {
      hostStartPending = false;
      hostNotice = 'Нет связи с телевизором. Попробуйте ещё раз.';
    }
    rerender();
  }

  function buildModeButton(themeId, title, subtitle) {
    var button = el('button', 'mode-option' + (themeId ? '' : ' mode-option-mix'));
    button.type = 'button';
    button.disabled = hostStartPending;
    var textWrap = el('span', 'mode-option-text');
    textWrap.appendChild(el('span', 'mode-option-title', title));
    if (subtitle) {
      textWrap.appendChild(el('span', 'mode-option-sub', subtitle));
    }
    button.appendChild(textWrap);
    button.addEventListener('click', function () {
      startGameFromPhone(themeId);
    });
    return button;
  }

  function buildHostModeSelect() {
    var s = state;
    var totalQuestions = s.config.rounds * s.config.questionsPerRound;
    var view = el('div', 'view host-mode-view');
    var head = el('div', 'section-head');
    append(
      head,
      el('div', 'eyebrow', 'Вы ведущий'),
      el('h2', 'section-title', 'Выберите режим')
    );
    view.appendChild(head);
    // The game format is explained once here, not repeated on every theme.
    view.appendChild(
      el(
        'p',
        'mode-hint',
        s.config.rounds + ' ' + plural(s.config.rounds, 'раунд', 'раунда', 'раундов') +
          ' × ' + s.config.questionsPerRound + ' ' +
          plural(s.config.questionsPerRound, 'вопрос', 'вопроса', 'вопросов') + ' · ' +
          totalQuestions + ' ' + plural(totalQuestions, 'вопрос', 'вопроса', 'вопросов') +
          ' · ' + Math.round(s.config.questionDurationMs / 1000) + ' секунд на вопрос'
      )
    );
    view.appendChild(
      buildModeButton(
        null,
        'Микс',
        s.config.rounds + ' ' + plural(
          s.config.rounds,
          'разная случайная тема',
          'разные случайные темы',
          'разных случайных тем'
        )
      )
    );

    var list = el('div', 'mode-list');
    themesCatalog.forEach(function (theme) {
      list.appendChild(
        buildModeButton(
          theme.id,
          theme.title,
          ''
        )
      );
    });
    view.appendChild(list);

    if (hostStartPending) {
      view.appendChild(el('p', 'mode-status', 'Запускаем игру…'));
    }
    if (hostNotice) {
      view.appendChild(el('p', 'mode-status is-error', hostNotice));
    }

    var back = el('button', 'btn btn-secondary btn-block', 'Назад в лобби');
    back.type = 'button';
    back.disabled = hostStartPending;
    back.addEventListener('click', function () {
      hostModeSelect = false;
      hostStartPending = false;
      hostNotice = '';
      rerender();
    });
    view.appendChild(back);
    return view;
  }

  function buildLobby() {
    var s = state;
    var view = el('div', 'view lobby-view');

    var hero = el('section', 'card lobby-hero');
    append(
      hero,
      el('div', 'eyebrow', 'Лобби'),
      el('h2', 'lobby-title', 'Вы в игре!'),
      el('p', 'lobby-sub', 'Сейчас ведущий запустит игру. Вопросы будут появляться на этом экране.')
    );

    var card = el('section', 'card lobby-card');
    append(
      card,
      append(
        el('div', 'lobby-card-head'),
        el('span', null, 'Игроки'),
        el('span', null, s.players.length + ' из 12')
      )
    );

    var list = el('div', 'lobby-list');
    s.players.forEach(function (player, index) {
      var isMe = player.id === myId;
      var isHostPlayer = player.id === s.hostPlayerId;
      var row = el(
        'div',
        'lobby-player' +
          (isMe ? ' is-me' : '') +
          (!player.connected ? ' is-offline' : '')
      );
      append(row, el('span', 'num', index + 1), el('span', 'name', player.name));
      var tags = el('span', 'player-tags');
      if (!player.connected) tags.appendChild(el('span', 'offline-tag', 'нет связи'));
      if (isHostPlayer) tags.appendChild(el('span', 'host-tag', 'ведущий'));
      if (isMe) tags.appendChild(el('span', 'me-tag', 'это вы'));
      if (tags.childNodes.length) row.appendChild(tags);
      list.appendChild(row);
    });
    card.appendChild(list);
    view.appendChild(hero);
    view.appendChild(
      el(
        'p',
        'lobby-scoring-note',
        'Очки: 1000 за верный ответ + 100–500 за скорость (чем быстрее ответ, тем больше бонус)'
      )
    );
    view.appendChild(card);

    var hostPlayer = null;
    for (var i = 0; i < s.players.length; i++) {
      if (s.players[i].id === s.hostPlayerId) { hostPlayer = s.players[i]; break; }
    }

    if (isHost()) {
      var start = el('button', 'btn btn-primary btn-block btn-start-game', 'Начать игру');
      start.type = 'button';
      start.addEventListener('click', function () {
        if (!isHost()) return;
        hostModeSelect = true;
        hostStartPending = false;
        hostNotice = '';
        rerender();
      });
      view.appendChild(start);
      view.appendChild(
        el('p', 'wait-note', 'Вы ведущий: запустите игру кнопкой выше или с пульта ТВ.')
      );
    } else if (hostPlayer) {
      view.appendChild(
        el('p', 'wait-note', 'Запустить игру может ведущий — ' + hostPlayer.name + '.')
      );
    } else {
      view.appendChild(el('p', 'wait-note', 'Ожидаем ведущего…'));
    }
    return view;
  }

  function buildIntro() {
    var s = state;
    var round = (s.rounds && s.rounds[s.roundIndex]) || {};
    var theme = s.roundTheme || round.themeTitle || '—';
    var view = el('div', 'view intro-view');

    var card = el('section', 'card intro-card');
    append(
      card,
      el('div', 'intro-round', 'Раунд ' + (s.roundIndex + 1) + ' из ' + s.config.rounds),
      el('div', 'intro-label', 'Тема раунда'),
      el('h2', 'intro-theme', theme),
      el(
        'p',
        'intro-sub',
        s.config.questionsPerRound +
          ' вопросов · ' +
          Math.round(s.config.questionDurationMs / 1000) +
          ' секунд на ответ'
      )
    );
    introCountdownEl = el('div', 'intro-countdown', 'Приготовьтесь…');
    card.appendChild(introCountdownEl);
    var progress = el('div', 'progress');
    introProgressEl = el('div', 'progress-fill');
    progress.appendChild(introProgressEl);
    card.appendChild(progress);

    append(
      view,
      card,
      buildPauseButton(),
      el('p', 'wait-note', 'Отвечайте быстро и точно: чем быстрее верный ответ, тем больше очков.')
    );
    return view;
  }

  function buildQuestion() {
    var s = state;
    var q = s.question;
    var view = el('div', 'view question-view');

    if (!q) {
      view.appendChild(el('p', 'wait-note', 'Вопрос загружается…'));
      return view;
    }

    var top = el('div', 'qtop');
    append(
      top,
      el('span', 'qtop-label', 'Вопрос ' + (s.questionIndex + 1) + ' из ' + s.config.questionsPerRound)
    );
    timerEl = el('span', 'timer-pill', Math.round(s.config.questionDurationMs / 1000) + ' с');
    top.appendChild(timerEl);

    var progress = el('div', 'progress');
    progressEl = el('div', 'progress-fill');
    progress.appendChild(progressEl);

    var qCard = el('section', 'card question-card');
    qCard.appendChild(el('h2', 'question-text', q.text));

    var answers = el('div', 'answers');
    answerButtons = [];
    q.options.forEach(function (text, index) {
      var button = el('button', 'answer');
      button.type = 'button';
      button.dataset.index = String(index);
      var key = el('span', 'answer-key', LETTERS[index] || String(index + 1));
      key.style.background = OPTION_COLORS[index] || '#5C8DFF';
      append(button, key, el('span', 'answer-text', text));
      button.addEventListener('click', function () { submitAnswer(index); });
      answers.appendChild(button);
      answerButtons.push(button);
    });

    var statusWrap = el('div', 'answer-status');
    answerStatusEl = el('span', 'status-pill is-neutral', 'Выберите один вариант');
    statusWrap.appendChild(answerStatusEl);

    append(view, top, progress, qCard, answers, statusWrap, buildPauseButton());
    refreshQuestionUi();
    return view;
  }

  function refreshQuestionUi() {
    if (!state || state.paused || state.phase !== 'QUESTION' || !state.question) return;
    var remaining = localDeadline - window.performance.now();
    var expired = remaining <= 0;
    var open = socketOpen();

    for (var i = 0; i < answerButtons.length; i++) {
      var button = answerButtons[i];
      button.classList.remove('is-picked', 'is-correct', 'is-wrong');
      if (localAnswered && pendingOption === i) button.classList.add('is-picked');
      button.disabled = localAnswered || expired || !open;
    }

    if (!answerStatusEl) return;
    var text = 'Выберите один вариант';
    var cls = 'is-neutral';
    if (localAnswered) {
      text = 'Ответ принят';
      cls = 'is-accent';
    } else if (expired) {
      text = 'Время вышло';
      cls = 'is-danger';
    } else if (!open) {
      text = 'Подключение к телевизору…';
      cls = 'is-neutral';
    }
    if (answerStatusEl.textContent !== text || answerStatusEl.className !== 'status-pill ' + cls) {
      answerStatusEl.textContent = text;
      answerStatusEl.className = 'status-pill ' + cls;
    }
  }

  function submitAnswer(index) {
    if (!state || state.paused || state.phase !== 'QUESTION' || localAnswered) return;
    if (window.performance.now() >= localDeadline) {
      refreshQuestionUi();
      return;
    }
    var sent = sendJson({
      type: 'answer',
      roundIndex: state.roundIndex,
      questionIndex: state.questionIndex,
      optionIndex: index
    });
    if (!sent) {
      scheduleConnBanner();
      refreshQuestionUi();
      return;
    }
    localAnswered = true;
    pendingOption = index;
    refreshQuestionUi();
  }

  function buildReveal() {
    var s = state;
    var reveal = s.reveal;
    var q = s.question;
    var view = el('div', 'view reveal-view');
    if (!reveal || !q) {
      view.appendChild(el('p', 'wait-note', 'Подводим итоги вопроса…'));
      return view;
    }

    var mine = null;
    for (var i = 0; i < reveal.results.length; i++) {
      if (reveal.results[i].playerId === myId) { mine = reveal.results[i]; break; }
    }
    if (!mine) mine = { chosenIndex: -1, correct: false, points: 0 };

    var cardClass = 'card result-card ';
    var title;
    var subtitle;
    if (mine.correct) {
      cardClass += 'is-correct';
      title = 'Верно! +' + pointsText(mine.points);
      subtitle = 'Ваш ответ: ' + (q.options[mine.chosenIndex] || '');
    } else if (mine.chosenIndex < 0) {
      cardClass += 'is-missed';
      title = 'Время вышло';
      subtitle = 'Вы не успели ответить. Правильный ответ подсвечен ниже.';
    } else {
      cardClass += 'is-wrong';
      title = 'Неверно';
      subtitle = 'Ваш ответ: ' + (q.options[mine.chosenIndex] || '') + '. Правильный ответ подсвечен ниже.';
    }

    var resultCard = el('section', cardClass);
    append(
      resultCard,
      el('div', 'result-kicker', 'Правильный ответ'),
      el('div', 'result-title', title),
      el('div', 'result-sub', subtitle)
    );

    var list = el('div', 'reveal-list');
    q.options.forEach(function (text, index) {
      var isCorrect = index === reveal.correctIndex;
      var isMine = index === mine.chosenIndex;
      var cls = 'reveal-item' + (isCorrect ? ' is-correct' : isMine ? ' is-wrong' : ' is-dim');
      var item = el('div', cls);
      var key = el('span', 'answer-key', LETTERS[index] || String(index + 1));
      key.style.background = OPTION_COLORS[index] || '#5C8DFF';
      append(item, key, el('span', 'answer-text', text));
      if (isCorrect) {
        item.appendChild(el('span', 'reveal-tag', isMine ? 'ваш ответ · верно' : 'верно'));
      } else if (isMine) {
        item.appendChild(el('span', 'reveal-tag', 'ваш ответ'));
      }
      list.appendChild(item);
    });

    append(
      view,
      resultCard,
      el('p', 'reveal-q', q.text),
      list,
      buildPauseButton(),
      el('p', 'wait-note', 'Следующий вопрос начнётся автоматически.')
    );
    return view;
  }

  function marksNode(answers, perRound) {
    var wrap = el('span', 'marks');
    var list = answers || [];
    for (var i = 0; i < list.length; i++) {
      if (i > 0 && perRound > 0 && i % perRound === 0) {
        wrap.appendChild(el('span', 'marks-gap'));
      }
      var m = list[i];
      var cls = m.correct ? 'ok' : (m.answered ? 'bad' : 'miss');
      var glyph = m.correct ? '✓' : (m.answered ? '✗' : '–');
      wrap.appendChild(el('span', 'mark ' + cls, glyph));
    }
    return wrap;
  }

  function buildTable(rows, mode) {
    var s = state;
    var wrap = el('div', 'table table-' + mode);
    var head = el('div', 'table-head');
    if (mode === 'round') {
      append(
        head,
        el('span', 'place', '№'),
        el('span', 'name', 'Игрок'),
        el('span', 'num', 'Раунд'),
        el('span', 'num', 'Всего')
      );
    } else {
      append(
        head,
        el('span', 'place', '№'),
        el('span', 'name', 'Игрок'),
        el('span', 'num', 'Очки'),
        el('span', 'num', 'Верных')
      );
    }
    wrap.appendChild(head);

    var perRound = mode === 'round' ? s.config.questionsPerRound : 0;
    rows.forEach(function (row) {
      var rowEl = el(
        'div',
        'table-row' + (row.playerId === myId ? ' is-me' : '') + (row.place === 1 ? ' is-first' : '')
      );
      var nameCell = el('div', 'name-cell');
      var nameBtn = el('button', 'name-link', row.name);
      nameBtn.type = 'button';
      nameBtn.setAttribute('aria-label', 'Разбор ответов: ' + row.name);
      nameBtn.addEventListener('click', function () {
        openPlayerDetails(row.playerId);
      });
      nameCell.appendChild(nameBtn);
      if (row.answers && row.answers.length) {
        nameCell.appendChild(marksNode(row.answers, perRound));
      }
      append(rowEl, el('span', 'place', row.place), nameCell);
      if (mode === 'round') {
        append(
          rowEl,
          el('span', 'num', formatScore(row.roundScore)),
          el('span', 'num total', formatScore(row.score))
        );
      } else {
        append(
          rowEl,
          el('span', 'num total', formatScore(row.score)),
          el('span', 'num', row.correctCount)
        );
      }
      wrap.appendChild(rowEl);
    });
    return wrap;
  }

  function closePlayerDetails() {
    if (detailSheet && detailSheet.parentNode) {
      detailSheet.parentNode.removeChild(detailSheet);
    }
    detailSheet = null;
    detailSheetVersion = null;
  }

  function openPlayerDetails(playerId) {
    var s = state;
    if (!s) return;
    var rows = s.finalResults || s.roundResults || [];
    var row = null;
    for (var i = 0; i < rows.length; i++) {
      if (rows[i].playerId === playerId) { row = rows[i]; break; }
    }
    if (!row) return;
    var details = s.answerDetails || [];
    var marks = row.answers || [];
    closePlayerDetails();

    var overlay = el('div', 'sheet-overlay');
    overlay.addEventListener('click', function (ev) {
      if (ev.target === overlay) closePlayerDetails();
    });
    var sheet = el('section', 'sheet');
    sheet.setAttribute('role', 'dialog');
    sheet.setAttribute('aria-modal', 'true');

    var head = el('div', 'sheet-head');
    var titles = el('div', 'sheet-titles');
    titles.appendChild(
      el(
        'div',
        'eyebrow',
        s.phase === 'FINAL' ? 'Разбор ответов' : 'Разбор ответов · раунд ' + (s.roundIndex + 1)
      )
    );
    titles.appendChild(el('h2', 'sheet-name', row.name));
    titles.appendChild(
      el(
        'div',
        'sheet-summary',
        row.place + ' место · ' + formatScore(row.score) + '\u00A0' +
          plural(row.score, 'очко', 'очка', 'очков')
      )
    );
    var closeBtn = el('button', 'sheet-close', '✕');
    closeBtn.type = 'button';
    closeBtn.setAttribute('aria-label', 'Закрыть');
    closeBtn.addEventListener('click', closePlayerDetails);
    append(head, titles, closeBtn);
    sheet.appendChild(head);

    var correctCount = 0;
    var wrongCount = 0;
    var missedCount = 0;
    marks.forEach(function (m) {
      if (m.correct) correctCount++;
      else if (m.answered) wrongCount++;
      else missedCount++;
    });
    var counts = el('div', 'sheet-counts');
    append(
      counts,
      el('span', 'count-chip ok', '✓ Верно: ' + correctCount),
      el('span', 'count-chip bad', '✗ Ошибок: ' + wrongCount),
      el('span', 'count-chip miss', '– Без ответа: ' + missedCount)
    );
    sheet.appendChild(counts);

    var body = el('div', 'sheet-body');
    if (!details.length) {
      body.appendChild(el('p', 'sheet-empty', 'Нет данных для разбора.'));
    }
    details.forEach(function (d, idx) {
      var mark = marks[idx] || null;
      var status;
      var statusCls = 'miss';
      if (mark && mark.correct) {
        status = '✓ Верно · +' + formatScore(mark.points);
        statusCls = 'ok';
      } else if (mark && mark.answered) {
        status = '✗ Ошибка · +0';
        statusCls = 'bad';
      } else {
        status = '– Нет ответа';
      }
      var card = el('article', 'review review-' + statusCls);
      var top = el('div', 'review-top');
      var roundInfo = s.rounds && s.rounds[d.roundIndex] ? s.rounds[d.roundIndex].themeTitle : '';
      top.appendChild(
        el(
          'span',
          'review-label',
          'Вопрос ' + (idx + 1) + ' · Раунд ' + (d.roundIndex + 1) +
            (roundInfo ? ' · ' + roundInfo : '')
        )
      );
      top.appendChild(el('span', 'review-status', status));
      card.appendChild(top);
      card.appendChild(el('p', 'review-question', d.text));

      var opts = el('div', 'review-options');
      d.options.forEach(function (text, optionIndex) {
        var isCorrect = optionIndex === d.correctIndex;
        var isChosen = !!(mark && mark.answered && mark.chosenIndex === optionIndex);
        var cls =
          'review-option' +
          (isCorrect ? ' is-correct' : '') +
          (isChosen && !isCorrect ? ' is-chosen-wrong' : '');
        if (isCorrect && isChosen) cls += ' is-chosen-correct';
        var opt = el('div', cls);
        opt.appendChild(el('span', 'review-letter', LETTERS[optionIndex] || '?'));
        opt.appendChild(el('span', 'review-option-text', text));
        var tag = '';
        if (isCorrect && isChosen) tag = 'ваш ответ · верно';
        else if (isCorrect) tag = 'правильный ответ';
        else if (isChosen) tag = 'ваш ответ';
        if (tag) opt.appendChild(el('span', 'review-tag', tag));
        opts.appendChild(opt);
      });
      card.appendChild(opts);
      body.appendChild(card);
    });
    sheet.appendChild(body);

    overlay.appendChild(sheet);
    document.body.appendChild(overlay);
    detailSheet = overlay;
    detailSheetVersion = s.version;
    closeBtn.focus();
  }

  function buildRoundResult() {
    var s = state;
    var rows = s.roundResults || [];
    var view = el('div', 'view result-view');

    var head = el('div', 'section-head');
    append(
      head,
      el('div', 'eyebrow', 'Раунд ' + (s.roundIndex + 1) + ' завершён'),
      el('h2', 'section-title', 'Тема «' + (s.roundTheme || '—') + '»')
    );

    var mine = null;
    var me = null;
    for (var i = 0; i < rows.length; i++) {
      if (rows[i].playerId === myId) { mine = rows[i]; break; }
    }
    for (var j = 0; j < s.players.length; j++) {
      if (s.players[j].id === myId) { me = s.players[j]; break; }
    }

    var resultCard = el('section', 'card my-result-card');
    var a = el('div');
    append(a, el('div', 'stat-label', 'За раунд'), el('div', 'stat-value accent', '+' + formatScore(mine ? mine.roundScore : 0)));
    var b = el('div');
    append(b, el('div', 'stat-label', 'Всего очков'), el('div', 'stat-value', formatScore(me ? me.score : 0)));
    append(resultCard, a, b);

    var tableCard = el('section', 'card table-card');
    tableCard.appendChild(buildTable(rows, 'round'));

    view.appendChild(head);
    view.appendChild(resultCard);
    view.appendChild(tableCard);
    if (isHost()) {
      var isLastRound = (s.roundIndex + 1) >= s.config.rounds;
      view.appendChild(
        buildHostContinueButton(isLastRound ? 'Показать итоги' : 'Следующий раунд')
      );
      view.appendChild(
        el('p', 'wait-note', 'Как только будете готовы, запустите продолжение игры.')
      );
    } else {
      view.appendChild(el('p', 'wait-note', 'Ждём, пока ведущий продолжит игру…'));
    }
    return view;
  }

  function buildFinal() {
    var s = state;
    var rows = s.finalResults || [];
    var view = el('div', 'view final-view');

    var mine = null;
    for (var i = 0; i < rows.length; i++) {
      if (rows[i].playerId === myId) { mine = rows[i]; break; }
    }

    var hero = el('section', 'card final-hero');
    append(hero, el('div', 'eyebrow', 'Игра завершена'));
    if (mine) {
      hero.appendChild(el('div', 'final-place' + (mine.place === 1 ? ' is-first' : ''), mine.place + ' место'));
      hero.appendChild(el('div', 'final-score', pointsText(mine.score)));
      hero.appendChild(
        el(
          'div',
          'final-meta',
          'Верных ответов: ' +
            mine.correctCount +
            ' из ' +
            s.config.rounds * s.config.questionsPerRound
        )
      );
    } else {
      hero.appendChild(el('div', 'final-place', 'Итоги игры'));
    }

    var tableCard = el('section', 'card table-card');
    tableCard.appendChild(buildTable(rows, 'final'));

    append(view, hero, tableCard);
    if (isHost()) {
      view.appendChild(buildHostContinueButton('Сыграть ещё'));
      view.appendChild(
        el('p', 'wait-note', 'Нажмите «Сыграть ещё», чтобы вернуться в лобби.')
      );
    } else {
      view.appendChild(
        el(
          'p',
          'wait-note',
          'Ждём следующую игру. Оставайтесь на странице — ведущий скоро начнёт новую партию.'
        )
      );
    }
    return view;
  }

  function updateTimer() {
    if (!state || state.paused) return;
    if (state.phase !== 'QUESTION' && state.phase !== 'ROUND_INTRO') return;

    var remaining = Math.max(0, localDeadline - window.performance.now());
    var seconds = Math.ceil(remaining / 1000);
    var pct = localDuration > 0 ? Math.max(0, Math.min(100, (remaining / localDuration) * 100)) : 0;

    if (state.phase === 'QUESTION') {
      if (timerEl) timerEl.textContent = seconds + ' с';
      if (progressEl) progressEl.style.width = pct + '%';
      refreshQuestionUi();
    } else {
      if (introCountdownEl) {
        introCountdownEl.textContent = seconds > 0 ? 'Начинаем через ' + seconds + ' с' : 'Начинаем…';
      }
      if (introProgressEl) introProgressEl.style.width = pct + '%';
    }
  }

  window.setInterval(updateTimer, 100);

  document.addEventListener('keydown', function (ev) {
    if (ev.key !== 'Escape') return;
    if (finishConfirm) {
      closeFinishConfirm();
    } else if (detailSheet) {
      closePlayerDetails();
    }
  });

  // ------------------------------------------------------------- boot

  (function boot() {
    var savedName = lsGet(KEY_NAME) || '';
    var savedToken = lsGet(KEY_TOKEN) || '';
    els.nameInput.value = savedName;

    // Returning visitor (or page reloaded/discarded by the phone browser):
    // restore the session from the saved token automatically and show a calm
    // "connecting" card instead of the name form.
    if (savedName && savedToken) {
      joinRequest = { name: savedName, token: savedToken };
      inSession = true;
      reconnectDelay = 300;
      showConnectingScreen();
      openSocket();
    } else {
      showJoinScreen('', false, false);
    }
  })();
})();
