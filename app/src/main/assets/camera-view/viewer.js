(() => {
  const WEB_REVISION = 25;
  const REVISION_HEADER = 'X-Byd-Viewer-Revision';
  const app = document.getElementById('app');
  // Keep the video on page composition only for desktop Firefox; mobile keeps its existing path.
  const desktopFirefox = /\bFirefox\/\d+/.test(navigator.userAgent)
    && /\b(?:Windows NT|Macintosh|X11)\b/.test(navigator.userAgent)
    && !/Android|Mobile|Tablet|iPhone|iPad|iPod/i.test(navigator.userAgent)
    && !/Android|iPhone|iPad|iPod|arm|aarch/i.test(navigator.platform)
    && !(navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  document.documentElement.classList.toggle('firefox-video-composition', desktopFirefox);
  const bootstrapNode = document.getElementById('viewer-bootstrap');
  const fallbackBootstrap = { locale: 'en', theme: 'dark', provider: 'tailscale', passwordRequired: true };
  let bootstrap = fallbackBootstrap;
  try { bootstrap = { ...fallbackBootstrap, ...JSON.parse(bootstrapNode?.textContent || '{}') }; }
  catch { /* Keep the public page usable if bootstrap data is malformed. */ }

  const locale = ['en', 'uk', 'ru', 'zh'].includes(bootstrap.locale) ? bootstrap.locale : 'en';
  const provider = ['tailscale', 'zrok'].includes(bootstrap.provider) ? bootstrap.provider : 'tailscale';
  const localeTags = { en: 'en-US', uk: 'uk-UA', ru: 'ru-RU', zh: 'zh-CN' };
  const text = {
    en: {
      quality: 'Quality', qualityAuto: 'Auto', qualityLow: 'Low', qualityMedium: 'Medium', qualityHigh: 'High', initialView: 'Initial view', initialCombined: 'Full composition', initialHint: 'Applies the next time you connect.',
      title: 'Remote cameras', subtitle: 'Secure camera viewer', loginTitle: 'Camera access', loginHint: 'Sign in to view cameras and recordings.', password: 'Password', signIn: 'Continue',
      live: 'Live', archive: 'Recordings', end: 'End session', composition: 'Composition', front: 'Front', rear: 'Rear', left: 'Left', right: 'Right',
      combined: 'Combined', exterior: 'Exterior', interior: 'Interior', cabin: 'Cabin', driver: 'Driver',
      loadingView: 'Loading view:', startLive: 'Start live viewing', resumeLive: 'Open live stream', waiting: 'Waiting for the first displayed frame…', preparing: 'Preparing cameras…', viewing: 'Viewing live', connected: 'Connected · waiting for video', ready: 'Signed in · viewing is off',
      lowBattery: 'Viewing is paused by the battery protection limit.', ended: 'This session has ended.', replacedTitle: 'Session ended', replaced: 'Another device connected.', errorTitle: 'Connection unavailable', error: 'The camera connection could not be completed.', retry: 'Try again', signInAgain: 'Sign in again',
      invalidPassword: 'Incorrect password.', busy: 'The session is in use. Try again shortly.', retryLater: 'Please wait before trying again.', unauthorized: 'This session is no longer authorized.',
      chargeUnavailable: 'Battery protection data unavailable:', soc: 'SOC', voltage: '12 V', chargeSuffix: 'Protection is unavailable for the missing readings.',
      battery12v: '12 V battery', battery12vSupply: '12 V supply', voltsUnit: 'V', batteryCurrent: 'Current vehicle state', batteryUnavailable: 'Current data unavailable', batteryPartial: 'Some readings unavailable',
      selectView: 'Choose camera view', selectLayout: 'Choose camera layout', selectCamera: 'Choose individual camera', expand: 'Full screen', minimize: 'Exit full screen', loading: 'Loading recordings…', loadError: 'Recordings could not be loaded.', retryLoad: 'Reload recordings',
      clips: 'Recordings', tablet: 'Tablet', sd: 'SD card', noRecordings: 'No recordings for this day.', archiveError: 'This recording is unavailable.', back: 'Back to recordings',
      yellowEvents: 'Yellow events', redEvents: 'Red events', duration: 'Duration', allRecordings: 'All recordings',
      play: 'Play', pause: 'Pause', restart: 'Restart', previous: 'Previous recording', next: 'Next recording', position: 'Playback position', speed: 'Playback speed',
      previousMonth: 'Previous month', nextMonth: 'Next month',
      streamError: 'Live video could not be played.', noScript: 'JavaScript is required to view cameras.',
      modes: 'Car modes', showOnTablet: 'Show on tablet', recordCameras: 'Record cameras', modeEnabled: 'Enabled', modeDisabled: 'Disabled',
      modeLoading: 'Loading settings…', modeUnavailable: 'Unavailable', modeLastKnown: 'Last known', modeSaving: 'Saving…',
      modeApplyPending: 'Saved; applying…', modeApplyError: 'The app could not apply this setting.', modeUpdateError: 'Could not update this setting.',
      modePermissionError: 'Permission is required. Change it in the app settings.',
      motionUnavailable: 'OEM motion detector unavailable',
      modeNote: 'Modes run under app conditions and battery protection.', mirrorCabin: 'Mirror cabin camera',
      recordingSensitivity: 'Recording sensitivity', sensitivityLow: 'Low', sensitivityMedium: 'Medium', sensitivityHigh: 'High',
      updateRequired: 'The viewer has changed. Refresh this page to continue.'
    },
    uk: {
      quality: 'Якість', qualityAuto: 'Авто', qualityLow: 'Низька', qualityMedium: 'Середня', qualityHigh: 'Висока', initialView: 'Стартова сторінка', initialCombined: 'Повна композиція', initialHint: 'Застосовується під час наступного підключення.',
      title: 'Віддалені камери', subtitle: 'Захищений перегляд камер', loginTitle: 'Доступ до камер', loginHint: 'Увійдіть, щоб переглядати камери й записи.', password: 'Пароль', signIn: 'Продовжити',
      live: 'Наживо', archive: 'Архів записів', end: 'Завершити сеанс', composition: 'Композиція', front: 'Перед', rear: 'Зад', left: 'Ліво', right: 'Право',
      combined: 'Усі камери', exterior: 'Зовнішні', interior: 'Внутрішні', cabin: 'Салон', driver: 'Водій',
      loadingView: 'Завантажується:', startLive: 'Почати перегляд', resumeLive: 'Відкрити відео', waiting: 'Очікуємо перше відображене зображення…', preparing: 'Готуємо камери…', viewing: 'Перегляд наживо', connected: 'Підключено · очікуємо відео', ready: 'Вхід виконано · перегляд вимкнено',
      lowBattery: 'Перегляд призупинено через обмеження захисту акумулятора.', ended: 'Цей сеанс завершено.', replacedTitle: 'Сеанс завершено', replaced: 'Під’єднався інший пристрій.', errorTitle: 'З’єднання недоступне', error: 'Не вдалося встановити з’єднання з камерами.', retry: 'Спробувати знову', signInAgain: 'Увійти знову',
      invalidPassword: 'Неправильний пароль.', busy: 'Сеанс зайнятий. Спробуйте трохи пізніше.', retryLater: 'Зачекайте перед наступною спробою.', unauthorized: 'Цей сеанс більше не авторизований.',
      chargeUnavailable: 'Дані захисту акумулятора недоступні:', soc: 'SOC', voltage: '12 В', chargeSuffix: 'Захист за відсутніми показниками недоступний.',
      battery12v: 'АКБ 12 V', battery12vSupply: 'Живлення 12 V', voltsUnit: 'V', batteryCurrent: 'Поточний стан авто', batteryUnavailable: 'Поточні дані недоступні', batteryPartial: 'Частина показників недоступна',
      selectView: 'Виберіть зображення камери', selectLayout: 'Виберіть компонування камер', selectCamera: 'Виберіть окрему камеру', expand: 'На весь екран', minimize: 'Вийти з повного екрана', loading: 'Завантаження записів…', loadError: 'Не вдалося завантажити записи.', retryLoad: 'Завантажити записи знову',
      clips: 'Записи', tablet: 'Планшет', sd: 'SD-карта', noRecordings: 'За цей день записів немає.', archiveError: 'Цей запис недоступний.', back: 'До записів',
      yellowEvents: 'Жовті події', redEvents: 'Червоні події', duration: 'Тривалість', allRecordings: 'Усі записи',
      play: 'Відтворити', pause: 'Пауза', restart: 'З початку', previous: 'Попередній запис', next: 'Наступний запис', position: 'Позиція відтворення', speed: 'Швидкість відтворення',
      previousMonth: 'Попередній місяць', nextMonth: 'Наступний місяць',
      streamError: 'Не вдалося відтворити відео наживо.', noScript: 'Для перегляду камер потрібен JavaScript.',
      modes: 'Режими авто', showOnTablet: 'Показ на планшеті', recordCameras: 'Запис камер', modeEnabled: 'Увімкнено', modeDisabled: 'Вимкнено',
      modeLoading: 'Завантаження налаштувань…', modeUnavailable: 'Недоступно', modeLastKnown: 'Останній стан', modeSaving: 'Збереження…',
      modeApplyPending: 'Збережено; застосовуємо…', modeApplyError: 'Застосунок не зміг застосувати цей параметр.', modeUpdateError: 'Не вдалося змінити параметр.',
      modePermissionError: 'Потрібен дозвіл. Змініть його в налаштуваннях застосунку.',
      motionUnavailable: 'Штатний детектор руху недоступний',
      modeNote: 'Режими працюють за умовами застосунку та захистом заряду.', mirrorCabin: 'Віддзеркалювати камеру салону',
      recordingSensitivity: 'Чутливість запису', sensitivityLow: 'Низька', sensitivityMedium: 'Середня', sensitivityHigh: 'Висока',
      updateRequired: 'Версія переглядача змінилася. Оновіть сторінку, щоб продовжити.'
    },
    ru: {
      quality: 'Качество', qualityAuto: 'Авто', qualityLow: 'Низкое', qualityMedium: 'Среднее', qualityHigh: 'Высокое', initialView: 'Стартовая страница', initialCombined: 'Полная композиция', initialHint: 'Применяется при следующем подключении.',
      title: 'Удалённые камеры', subtitle: 'Защищённый просмотр камер', loginTitle: 'Доступ к камерам', loginHint: 'Войдите, чтобы смотреть камеры и записи.', password: 'Пароль', signIn: 'Продолжить',
      live: 'Эфир', archive: 'Архив записей', end: 'Завершить сеанс', composition: 'Композиция', front: 'Перед', rear: 'Зад', left: 'Слева', right: 'Справа',
      combined: 'Все камеры', exterior: 'Внешние', interior: 'Внутренние', cabin: 'Салон', driver: 'Водитель',
      loadingView: 'Загружается:', startLive: 'Начать просмотр', resumeLive: 'Открыть видео', waiting: 'Ожидаем первый отображённый кадр…', preparing: 'Подготовка камер…', viewing: 'Просмотр в эфире', connected: 'Подключено · ожидание видео', ready: 'Вход выполнен · просмотр выключен',
      lowBattery: 'Просмотр приостановлен из-за ограничения защиты аккумулятора.', ended: 'Этот сеанс завершён.', replacedTitle: 'Сеанс завершён', replaced: 'Подключилось другое устройство.', errorTitle: 'Подключение недоступно', error: 'Не удалось подключиться к камерам.', retry: 'Повторить', signInAgain: 'Войти снова',
      invalidPassword: 'Неверный пароль.', busy: 'Сеанс занят. Повторите попытку позже.', retryLater: 'Подождите перед следующей попыткой.', unauthorized: 'Этот сеанс больше не авторизован.',
      chargeUnavailable: 'Данные защиты аккумулятора недоступны:', soc: 'SOC', voltage: '12 В', chargeSuffix: 'Защита по отсутствующим показателям недоступна.',
      battery12v: 'АКБ 12 V', battery12vSupply: 'Питание 12 V', voltsUnit: 'V', batteryCurrent: 'Текущее состояние авто', batteryUnavailable: 'Текущие данные недоступны', batteryPartial: 'Часть показателей недоступна',
      selectView: 'Выберите вид камеры', selectLayout: 'Выберите компоновку камер', selectCamera: 'Выберите отдельную камеру', expand: 'На весь экран', minimize: 'Выйти из полного экрана', loading: 'Загрузка записей…', loadError: 'Не удалось загрузить записи.', retryLoad: 'Загрузить записи снова',
      clips: 'Записи', tablet: 'Планшет', sd: 'SD-карта', noRecordings: 'За этот день записей нет.', archiveError: 'Эта запись недоступна.', back: 'К записям',
      yellowEvents: 'Жёлтые события', redEvents: 'Красные события', duration: 'Длительность', allRecordings: 'Все записи',
      play: 'Воспроизвести', pause: 'Пауза', restart: 'С начала', previous: 'Предыдущая запись', next: 'Следующая запись', position: 'Позиция воспроизведения', speed: 'Скорость воспроизведения',
      previousMonth: 'Предыдущий месяц', nextMonth: 'Следующий месяц',
      streamError: 'Не удалось воспроизвести видео в эфире.', noScript: 'Для просмотра камер требуется JavaScript.',
      modes: 'Режимы авто', showOnTablet: 'Показ на планшете', recordCameras: 'Запись камер', modeEnabled: 'Включено', modeDisabled: 'Выключено',
      modeLoading: 'Загрузка настроек…', modeUnavailable: 'Недоступно', modeLastKnown: 'Последнее состояние', modeSaving: 'Сохранение…',
      modeApplyPending: 'Сохранено; применяется…', modeApplyError: 'Приложение не смогло применить этот параметр.', modeUpdateError: 'Не удалось изменить параметр.',
      modePermissionError: 'Требуется разрешение. Измените его в настройках приложения.',
      motionUnavailable: 'Штатный детектор движения недоступен',
      modeNote: 'Режимы работают с учётом условий приложения и защиты заряда.', mirrorCabin: 'Отражать камеру салона',
      recordingSensitivity: 'Чувствительность записи', sensitivityLow: 'Низкая', sensitivityMedium: 'Средняя', sensitivityHigh: 'Высокая',
      updateRequired: 'Версия просмотрщика изменилась. Обновите страницу, чтобы продолжить.'
    },
    zh: {
      quality: '画质', qualityAuto: '自动', qualityLow: '低', qualityMedium: '中', qualityHigh: '高', initialView: '初始视图', initialCombined: '完整组合', initialHint: '下次连接时生效。',
      title: '远程摄像头', subtitle: '安全摄像头查看器', loginTitle: '摄像头访问', loginHint: '登录以查看摄像头和录像。', password: '密码', signIn: '继续',
      live: '实时', archive: '录像', end: '结束会话', composition: '全景', front: '前方', rear: '后方', left: '左侧', right: '右侧',
      combined: '组合画面', exterior: '车外', interior: '车内', cabin: '座舱', driver: '驾驶员',
      loadingView: '正在加载：', startLive: '开始实时查看', resumeLive: '打开实时视频', waiting: '正在等待首帧显示…', preparing: '正在准备摄像头…', viewing: '正在实时查看', connected: '已连接 · 等待视频', ready: '已登录 · 查看未启动',
      lowBattery: '电池保护限制已暂停查看。', ended: '此会话已结束。', replacedTitle: '会话已结束', replaced: '另一台设备已连接。', errorTitle: '连接不可用', error: '无法完成摄像头连接。', retry: '重试', signInAgain: '重新登录',
      invalidPassword: '密码错误。', busy: '会话正在使用，请稍后重试。', retryLater: '请稍候再试。', unauthorized: '此会话已不再授权。',
      chargeUnavailable: '电池保护数据不可用：', soc: 'SOC', voltage: '12 V', chargeSuffix: '缺少读数时无法启用保护。',
      battery12v: '12 V 电池', battery12vSupply: '12 V 供电', voltsUnit: 'V', batteryCurrent: '车辆当前状态', batteryUnavailable: '当前数据不可用', batteryPartial: '部分读数不可用',
      selectView: '选择摄像头画面', selectLayout: '选择摄像头布局', selectCamera: '选择单个摄像头', expand: '全屏', minimize: '退出全屏', loading: '正在加载录像…', loadError: '无法加载录像。', retryLoad: '重新加载录像',
      clips: '录像', tablet: '平板', sd: 'SD 卡', noRecordings: '这一天没有录像。', archiveError: '此录像不可用。', back: '返回录像列表',
      yellowEvents: '黄色事件', redEvents: '红色事件', duration: '时长', allRecordings: '全部录像',
      play: '播放', pause: '暂停', restart: '重新开始', previous: '上一段录像', next: '下一段录像', position: '播放位置', speed: '播放速度',
      previousMonth: '上个月', nextMonth: '下个月',
      streamError: '无法播放实时视频。', noScript: '查看摄像头需要启用 JavaScript。',
      modes: '车辆模式', showOnTablet: '在平板上显示', recordCameras: '录制摄像头', modeEnabled: '已开启', modeDisabled: '已关闭',
      modeLoading: '正在加载设置…', modeUnavailable: '不可用', modeLastKnown: '上次状态', modeSaving: '正在保存…',
      modeApplyPending: '已保存；正在应用…', modeApplyError: '应用无法启用此设置。', modeUpdateError: '无法更新此设置。',
      modePermissionError: '需要权限。请在应用设置中更改。',
      motionUnavailable: '原厂运动检测器不可用',
      modeNote: '模式按应用条件和电量保护规则运行。', mirrorCabin: '车厢摄像头镜像',
      recordingSensitivity: '录像灵敏度', sensitivityLow: '低', sensitivityMedium: '中', sensitivityHigh: '高',
      updateRequired: '查看器已更新。请刷新页面以继续。'
    }
  }[locale];
  const recordingText = {
    en: { labels: ['Off', 'Once', 'Always'], hint: 'Once arms the next parking session, or the current session if the car is already off. It resets to Off when the car is next switched on.' },
    uk: { labels: ['Вимкнено', 'Разово', 'Постійно'], hint: '«Разово» активує запис на наступну стоянку, а на вже вимкненому авто — на поточну. Після наступного увімкнення авто режим зміниться на «Вимкнено».' },
    ru: { labels: ['Выключено', 'Однократно', 'Постоянно'], hint: '«Однократно» активирует запись на следующую стоянку, а на уже выключенном авто — на текущую. При следующем включении авто режим сменится на «Выключено».' },
    zh: { labels: ['关闭', '单次', '始终'], hint: '单次模式用于下一次停车；车辆已关闭时立即用于本次停车。下次启动车辆时恢复为关闭。' }
  }[locale];
  const cameras = ['composition', 'front', 'rear', 'left', 'right'];
  function normalizeInteriorCameraMask(value) {
    return Number.isInteger(value) && value >= 0 && value <= 3 ? value : null;
  }
  function liveCameras() {
    const mask = state.interiorCameras;
    const views = [...cameras];
    if (mask) views.push('combined', 'interior');
    if (mask & 1) views.push('cabin');
    if (mask & 2) views.push('driver');
    return views;
  }
  const preferredMode = () => {
    try { return sessionStorage.getItem('viewer.mode') === 'archive' ? 'archive' : 'live'; }
    catch { return 'live'; }
  };
  const rememberMode = (mode) => {
    try { sessionStorage.setItem('viewer.mode', mode === 'archive' ? 'archive' : 'live'); }
    catch { /* Tab preference is optional and never contains credentials. */ }
  };
  const state = {
    authenticated: false, replaced: false, mode: 'live', status: 'ready', view: 'composition', wantsLive: false,
    interiorCameras: 0, selectionPending: false, selectionFailed: false, selectionSegment: null,
    selectionProgramTimeMs: null,
    liveFailed: false, firstLiveFrame: false, archiveView: 'composition', recordings: [], archiveLoaded: false,
    archiveLoading: false, archiveError: false, selectedDay: null, month: null, selectedRecord: null,
    playerError: false, playerFrameReported: false, missingCharge: 0, poll: null, mainKey: '', seeking: false,
    localFirstFrame: false, liveRequest: null, liveStreamId: null, liveSelectionRevision: 0, livePlaylist: null,
    battery: null, batteryExpiresAt: 0, extendedDiagnostics: false, diagnosticsRevision: null,
    modes: { available: null, tabletEnabled: null, recordingEnabled: null, applyState: null, error: null },
    settings: { available: null, mirrorCabin: null, recordingSensitivity: null,
      mirrorApplyState: null, sensitivityApplyState: null, error: null, errorRef: null },
    lastKnownModes: { tabletEnabled: null, recordingEnabled: null },
    lastKnownSettings: { mirrorCabin: null, recordingSensitivity: null },
    modePending: null, modeError: null, settingPending: new Map(), mirrorWait: null,
    archiveRevision: 0, archiveSelectionActive: false, settingError: null, settingErrorRef: null, modesOpen: false
  };
  const cameraLabels = Object.fromEntries(cameras.map((key) => [key, text[key]]));
  let hlsScriptPromise;
  let actionGeneration = 0;
  let mediaGeneration = 0;
  let livePlayer = null;
  let pendingLivePlayer = null;
  let selectionWait = null;
  let lastPlaybackSnapshot = -Infinity;
  let playbackSnapshotInFlight = false;
  let controlQueue = Promise.resolve();
  let modeQueue = Promise.resolve();
  let modeWriteGeneration = 0;
  let settingWriteGeneration = 0;
  let settingWrites = Promise.resolve();
  let refreshAfterPoll = false;
  let statusRequestGeneration = 0;
  let statusPollInFlight = false;
  let lastStatusPoll = 0;
  let archiveFrameToken = 0;
  let archiveResizeObserver = null;
  let contractBlocked = false;

  function checkRevision(revision, fromServer = false) {
    if (contractBlocked) return false;
    if (Number(revision) === WEB_REVISION) {
      if (fromServer) {
        try { sessionStorage.removeItem('viewer.contractReload'); } catch { /* Optional tab storage. */ }
      }
      return true;
    }
    contractBlocked = true;
    ++actionGeneration;
    clearInterval(state.poll); state.poll = null;
    state.authenticated = false;
    stopLiveMedia();
    const archiveVideo = document.getElementById('archive-video');
    if (archiveVideo) { archiveVideo.pause(); archiveVideo.removeAttribute('src'); archiveVideo.load(); }
    renderLogin(text.updateRequired);
    // One reload per target revision; unavailable storage must not create a reload loop.
    const target = /^[1-9][0-9]{0,5}$/.test(String(revision)) ? String(revision) : 'legacy';
    try {
      if (sessionStorage.getItem('viewer.contractReload') !== target) {
        sessionStorage.setItem('viewer.contractReload', target);
        window.location.reload();
      }
    } catch { /* Keep the explicit refresh message when tab storage is unavailable. */ }
    return false;
  }

  document.documentElement.lang = locale;
  document.documentElement.dataset.theme = ['dark', 'light'].includes(bootstrap.theme) ? bootstrap.theme : 'dark';

  const escapeHtml = (value) => String(value ?? '').replace(/[&<>"']/g, (character) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[character]));
  const iconPaths = {
    camera: '<path d="M14 5h-2l-1.5-2h-5L4 5H2a2 2 0 0 0-2 2v10a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2h-2l-2-2h-2"/><circle cx="10" cy="12" r="3"/>',
    video: '<rect x="3" y="5" width="13" height="14" rx="2"/><path d="m16 10 5-3v10l-5-3"/>',
    archive: '<rect x="3" y="4" width="18" height="17" rx="2"/><path d="M3 9h18M8 3v3m8-3v3m-6 8h4"/>',
    stop: '<rect x="5" y="5" width="14" height="14" rx="2"/>',
    play: '<path d="m7 4 13 8-13 8z"/>', pause: '<path d="M7 5h4v14H7zm7 0h4v14h-4z"/>',
    maximize: '<path d="M8 3H5a2 2 0 0 0-2 2v3m13-5h3a2 2 0 0 1 2 2v3M3 16v3a2 2 0 0 0 2 2h3m8 0h3a2 2 0 0 0 2-2v-3"/>',
    minimize: '<path d="M8 3v5H3m13-5v5h5M3 16h5v5m8 0v-5h5"/>',
    left: '<path d="m14 5-7 7 7 7"/>', right: '<path d="m10 5 7 7-7 7"/>',
    clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
    calendar: '<rect x="3" y="4" width="18" height="17" rx="2"/><path d="M16 2v4M8 2v4M3 9h18"/>',
    grid: '<rect x="3" y="3" width="8" height="8" rx="1"/><rect x="13" y="3" width="8" height="8" rx="1"/><rect x="3" y="13" width="8" height="8" rx="1"/><rect x="13" y="13" width="8" height="8" rx="1"/>',
    chevronLeft: '<path d="m15 18-6-6 6-6"/>', chevronRight: '<path d="m9 18 6-6-6-6"/>',
    wifi: '<path d="M5 12.5a11 11 0 0 1 14 0M8 16a6 6 0 0 1 8 0m-5 3h2"/>',
    warning: '<path d="M10.3 3.9 1.8 18.5A1.7 1.7 0 0 0 3.3 21h17.4a1.7 1.7 0 0 0 1.5-2.5L13.7 3.9a2 2 0 0 0-3.4 0Z"/><path d="M12 9v4m0 4h.01"/>',
    rotate: '<path d="M3 12a9 9 0 1 0 2.6-6.4L3 8"/><path d="M3 3v5h5"/>',
    skipBack: '<path d="M5 5v14m14-14L8 12l11 7z"/>', skipForward: '<path d="M19 5v14M5 5l11 7-11 7z"/>',
    empty: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M3 9h18M8 14h.01M12 14h.01M16 14h.01"/>',
    sliders: '<path d="M4 21v-7m0-4V3m8 18v-9m0-4V3m8 18v-5m0-4V3"/><path d="M2 14h4m4-6h4m4 8h4"/>',
    chevronDown: '<path d="m6 9 6 6 6-6"/>',
    battery: '<rect x="2" y="6" width="18" height="12" rx="2"/><path d="M22 10v4M6 10v4m4-4v4"/>',
    zap: '<path d="m13 2-10 12h8l-1 8 11-12h-8z"/>'
  };
  const icon = (name) => `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${iconPaths[name] || iconPaths.camera}</svg>`;
  const clock = (seconds) => {
    const safe = Math.max(0, Math.floor(Number(seconds) || 0));
    const hours = Math.floor(safe / 3600);
    return hours ? `${hours}:${String(Math.floor(safe / 60) % 60).padStart(2, '0')}:${String(safe % 60).padStart(2, '0')}`
      : `${Math.floor(safe / 60)}:${String(safe % 60).padStart(2, '0')}`;
  };
  const safeId = (value) => typeof value === 'string' && /^[A-Za-z0-9_-]{1,256}$/.test(value);
  const dateParts = (day) => /^\d{4}-\d{2}-\d{2}$/.test(day || '') ? day.split('-').map(Number) : null;
  const localDate = (day) => {
    const parts = dateParts(day);
    return parts ? new Date(parts[0], parts[1] - 1, parts[2], 12) : new Date();
  };
  const formatDate = (day, options = { day: 'numeric', month: 'long' }) => new Intl.DateTimeFormat(localeTags[locale], options).format(localDate(day));
  const dayLabel = (day) => formatDate(day, { day: '2-digit', month: '2-digit', year: 'numeric' });
  const monthKey = (date) => `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}`;
  const todayKey = () => `${new Date().getFullYear()}-${String(new Date().getMonth() + 1).padStart(2, '0')}-${String(new Date().getDate()).padStart(2, '0')}`;
  const addMonth = (value, delta) => {
    const [year, month] = (value || monthKey(new Date())).split('-').map(Number);
    return monthKey(new Date(year, month - 1 + delta, 1, 12));
  };

  async function api(path, options = {}, raw = false) {
    if (contractBlocked) throw new Error('viewer_update_required');
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 15000);
    try {
    const response = await fetch(path, {
      credentials: 'same-origin', cache: 'no-store', ...options, signal: controller.signal,
      headers: { ...(options.body ? { 'Content-Type': 'application/json' } : {}), ...(options.headers || {}),
        [REVISION_HEADER]: String(WEB_REVISION) }
    });
    if (!checkRevision(response.headers.get(REVISION_HEADER), true)) throw new Error('viewer_update_required');
    const bodyText = await response.text();
    let body = {};
    try { body = bodyText ? JSON.parse(bodyText) : {}; } catch { body = {}; }
    if (!response.ok) {
      const failure = new Error(body.status || `HTTP ${response.status}`);
      failure.statusCode = response.status;
      failure.body = body;
      throw failure;
    }
    return raw ? bodyText : body;
    } finally { clearTimeout(timeout); }
  }
  const post = (path, body = {}) => {
    const send = () => api(path, { method: 'POST', body: JSON.stringify(body) });
    if (path === '/modes' || path === '/settings') {
      const pending = modeQueue.then(send, send);
      modeQueue = pending.catch(() => {});
      return pending;
    }
    if (!['/live', '/archive/open', '/archive/select', '/archive/close', '/stop', '/session'].includes(path)) return send();
    const pending = controlQueue.then(send, send);
    controlQueue = pending.catch(() => {});
    return pending;
  };

  function pageHeader() {
    return `<header class="head"><span class="brandmark">${icon('camera')}</span><div><div class="brand">BYD Extend</div><div class="subtitle">${escapeHtml(text.subtitle)} · ${escapeHtml(provider)}</div></div></header>`;
  }

  function renderLogin(message = '') {
    applyBatterySnapshot(null);
    app.classList.remove('is-expanded', 'has-player');
    if (contractBlocked) {
      app.innerHTML = `${pageHeader()}<div class="login-wrap"><section class="login-card" role="alert"><p>${escapeHtml(text.updateRequired)}</p></section></div>`;
      return;
    }
    app.innerHTML = `${pageHeader()}<div class="login-wrap"><section class="login-card" aria-labelledby="login-title"><h1 id="login-title">${escapeHtml(text.loginTitle)}</h1><p>${escapeHtml(text.loginHint)}</p><form id="login-form">${bootstrap.passwordRequired ? `<label>${escapeHtml(text.password)}<input id="password" type="password" maxlength="1024" autocomplete="off" required></label>` : ''}<p class="error-note" id="login-error" role="alert">${escapeHtml(message)}</p><button class="primary" type="submit">${escapeHtml(text.signIn)}</button></form></section></div>`;
  }

  function cameraButton(view, selected, archive = false) {
    const glyph = ['combined', 'composition'].includes(view) ? 'grid' : view === 'interior' ? 'camera' : '';
    const label = view === 'composition' && !archive ? text.exterior : text[view];
    return `<button type="button" data-action="camera" data-view="${view}" aria-pressed="${selected === view}"${!archive && state.selectionPending ? ' disabled' : ''}${view === 'composition' ? ` data-composition="true"` : ''}>${glyph ? icon(glyph) : ''}${escapeHtml(label)}</button>`;
  }

  function cameraTabs(selected, archive = false, order = null) {
    if (!archive) {
      const layouts = state.interiorCameras ? ['combined', 'composition', 'interior'] : ['composition'];
      const individualCameras = liveCameras().filter((view) => !['combined', 'interior', 'composition'].includes(view));
      return `<div class="camera-controls"><div class="live-layouts" role="group" aria-label="${escapeHtml(text.selectLayout)}">${layouts.map((view) => cameraButton(view, selected)).join('')}</div><div class="camera-tabs live-cameras" role="group" aria-label="${escapeHtml(text.selectCamera)}">${individualCameras.map((view) => cameraButton(view, selected)).join('')}</div></div>`;
    }
    const views = !Array.isArray(order) || order.length !== 4
      ? ['composition'] : ['composition', ...order.map((direction) => cameras[direction + 1])];
    return `<div class="camera-tabs" role="group" aria-label="${escapeHtml(text.selectView)}">${views.map((view) => cameraButton(view, selected, true)).join('')}</div>`;
  }

  function refreshLiveCameraTabs() {
    const tabs = document.querySelector('#live-panel > .camera-controls');
    if (tabs) {
      const rendered = Array.from(tabs.querySelectorAll('button[data-view]'), (button) => button.dataset.view);
      const wanted = liveCameras();
      if (rendered.length !== wanted.length || wanted.some((view) => !rendered.includes(view)))
        tabs.outerHTML = cameraTabs(state.view);
      else tabs.querySelectorAll('button[data-view]').forEach((button) => {
        button.disabled = state.selectionPending;
        button.setAttribute('aria-pressed', String(button.dataset.view === state.view));
      });
    }
    const caption = document.getElementById('live-caption');
    if (caption) {
      caption.classList.toggle('selection-pending', state.selectionPending || state.selectionFailed);
      const label = state.selectionPending || state.selectionFailed
        ? `${state.selectionFailed ? text.error : text.loadingView} ${state.view === 'composition' ? text.exterior : text[state.view]}`
        : state.localFirstFrame ? text.viewing : text.waiting;
      if (caption.textContent !== label) caption.textContent = label;
    }
  }

  function chargeNote() {
    const mask = Number(state.missingCharge) || 0;
    if (!mask) return '';
    const missing = [];
    if (mask & 1) missing.push(text.soc);
    if (mask & 2) missing.push(text.voltage);
    return missing.length ? `<p class="charge-note">${escapeHtml(text.chargeUnavailable)} ${escapeHtml(missing.join(' / '))}. ${escapeHtml(text.chargeSuffix)}</p>` : '';
  }

  function batteryPanel() {
    return `<section class="telemetry" aria-label="${escapeHtml(text.batteryCurrent)}"><span class="telemetry-item">${icon('battery')}<span class="telemetry-label">${escapeHtml(text.soc)}</span><strong id="battery-soc">—</strong></span><span class="telemetry-item" id="battery-voltage-item">${icon('zap')}<span class="telemetry-label" id="battery-voltage-label">${escapeHtml(text.battery12v)}</span><strong id="battery-voltage">—</strong></span><span class="telemetry-note" id="battery-note">${escapeHtml(text.batteryUnavailable)}</span></section>`;
  }

  function applyBatterySnapshot(battery, requestedAt = Date.now()) {
    state.battery = battery && typeof battery === 'object' ? battery : null;
    // The owner's 12 V choice survives an expired sample: 0 none, 1 battery, 2 supply.
    const source = state.battery?.voltageSource;
    if (Number.isInteger(source) && source >= 0 && source <= 2) state.voltageSource = source;
    const lifetime = state.battery?.validForMs;
    // Include request transit time; never extend an old helper sample on each HTTP poll.
    state.batteryExpiresAt = Number.isFinite(lifetime) && lifetime > 0
      ? requestedAt + Math.min(lifetime, 15000) : 0;
    updateBattery();
  }

  function updateBattery() {
    const socNode = document.getElementById('battery-soc');
    const voltageNode = document.getElementById('battery-voltage');
    const note = document.getElementById('battery-note');
    if (!socNode || !voltageNode || !note) return;
    const value = state.authenticated && !state.replaced && state.status !== 'ended' &&
      Date.now() < state.batteryExpiresAt ? state.battery : null;
    const mask = value?.missingMetrics;
    const validMask = Number.isInteger(mask) && mask >= 0 && mask <= 3;
    // Any number is shown as read; the helper already drops OEM service codes and read errors.
    const soc = validMask && !(mask & 1) && Number.isInteger(value.socPercent) ? value.socPercent : null;
    const voltage = validMask && !(mask & 2) && Number.isFinite(value.voltageVolts) ? value.voltageVolts : null;
    const source = state.voltageSource ?? 1;
    const voltageItem = document.getElementById('battery-voltage-item');
    const voltageLabel = document.getElementById('battery-voltage-label');
    if (voltageItem) voltageItem.hidden = source === 0;
    if (voltageLabel) voltageLabel.textContent = source === 2 ? text.battery12vSupply : text.battery12v;
    socNode.textContent = soc === null ? '—' : `${soc} %`;
    voltageNode.textContent = voltage === null ? '—' : `${new Intl.NumberFormat(localeTags[locale], {
      minimumFractionDigits: 1, maximumFractionDigits: 1 }).format(voltage)} ${text.voltsUnit}`;
    const voltageMissing = source !== 0 && voltage === null;
    note.textContent = soc === null && (source === 0 || voltage === null) ? text.batteryUnavailable
      : soc === null || voltageMissing ? `${text.batteryCurrent} · ${text.batteryPartial}` : text.batteryCurrent;
  }

  function modePanel() {
    return `<aside class="mode-panel" aria-label="${escapeHtml(text.modes)}">
      <h2 class="mode-heading mode-desktop-heading">${icon('sliders')}${escapeHtml(text.modes)}</h2>
      <details class="mode-disclosure" id="mode-disclosure"${state.modesOpen ? ' open' : ''}>
        <summary><span class="mode-summary-heading">${icon('sliders')}<span>${escapeHtml(text.modes)}<small>${escapeHtml(text.showOnTablet)} · ${escapeHtml(text.recordCameras)}</small></span></span>${icon('chevronDown')}</summary>
        <div class="mode-content">
          <div class="view-settings">
            <label><span>${escapeHtml(text.quality)}</span><select data-setting="viewingQuality" aria-label="${escapeHtml(text.quality)}">${[text.qualityAuto, text.qualityLow, text.qualityMedium, text.qualityHigh].map((v,i) => `<option value="${i}">${escapeHtml(v)}</option>`).join('')}</select></label>
            <label><span>${escapeHtml(text.initialView)}</span><select data-setting="initialView" aria-label="${escapeHtml(text.initialView)}">${[text.initialCombined, text.exterior, text.interior].map((v,i) => `<option value="${i}">${escapeHtml(v)}</option>`).join('')}</select></label>
          </div>
          <p class="view-settings-hint">${escapeHtml(text.initialHint)}</p>
          <label class="mode-row" for="mode-tablet"><span class="mode-label"><strong>${escapeHtml(text.showOnTablet)}</strong><small id="mode-state-tablet"></small></span><input class="mode-toggle" id="mode-tablet" type="checkbox" data-mode="tablet" aria-describedby="mode-state-tablet"></label>
          <section class="mode-setting" role="group" aria-labelledby="mode-setting-recording">
            <strong id="mode-setting-recording">${escapeHtml(text.recordCameras)}</strong>
            <div class="setting-choices">${recordingText.labels.map((label, value) => `<button type="button" data-setting="recordingMode" data-value="${value}" aria-pressed="false">${escapeHtml(label)}</button>`).join('')}</div>
            <p class="mode-note">${escapeHtml(recordingText.hint)}</p>
          </section>
          <label class="mode-row" for="mode-mirror-cabin"><span class="mode-label"><strong>${escapeHtml(text.mirrorCabin)}</strong><small id="mode-state-mirror-cabin"></small></span><input class="mode-toggle" id="mode-mirror-cabin" type="checkbox" role="switch" data-setting="mirrorCabin" aria-describedby="mode-state-mirror-cabin"></label>
          <section class="mode-setting" role="group" aria-labelledby="mode-setting-sensitivity">
            <strong id="mode-setting-sensitivity">${escapeHtml(text.recordingSensitivity)}</strong>
            <div class="setting-choices">
              <button type="button" data-setting="recordingSensitivity" data-value="0" aria-pressed="false">${escapeHtml(text.sensitivityLow)}</button>
              <button type="button" data-setting="recordingSensitivity" data-value="1" aria-pressed="false">${escapeHtml(text.sensitivityMedium)}</button>
              <button type="button" data-setting="recordingSensitivity" data-value="2" aria-pressed="false">${escapeHtml(text.sensitivityHigh)}</button>
            </div>
            <small class="mode-setting-state" id="mode-state-sensitivity"></small>
          </section>
          <p class="mode-note">${escapeHtml(text.modeNote)}</p>
          <p class="mode-feedback" id="mode-feedback" role="status" aria-live="polite"></p>
        </div>
      </details>
    </aside>`;
  }

  function resetModes() {
    state.modes = { available: null, tabletEnabled: null, recordingEnabled: null, applyState: null, error: null };
    state.settings = { available: null, mirrorCabin: null, recordingSensitivity: null,
      mirrorApplyState: null, sensitivityApplyState: null, error: null, errorRef: null };
    state.modePending = null;
    state.modeError = null;
    state.settingPending.clear();
    settingWrites = Promise.resolve();
    refreshAfterPoll = false;
    clearMirrorWait();
    state.settingError = null;
    state.settingErrorRef = null;
    state.lastKnownModes = { tabletEnabled: null, recordingEnabled: null };
    state.lastKnownSettings = { mirrorCabin: null, recordingSensitivity: null };
    ++modeWriteGeneration;
    ++settingWriteGeneration;
    ++statusRequestGeneration;
  }

  function applyModeSnapshot(modes) {
    if (!modes || typeof modes !== 'object') {
      state.modes = { available: null, tabletEnabled: null, recordingEnabled: null, applyState: null, error: null };
      return;
    }
    const available = typeof modes.available === 'boolean' ? modes.available : null;
    state.modes = {
      available,
      motionAvailable: modes.motionAvailable !== false,
      tabletEnabled: available && typeof modes.tabletEnabled === 'boolean' ? modes.tabletEnabled : null,
      recordingEnabled: available && typeof modes.recordingEnabled === 'boolean' ? modes.recordingEnabled : null,
      recordingMode: available && Number.isInteger(modes.recordingMode) && modes.recordingMode >= 0 && modes.recordingMode <= 2 ? modes.recordingMode : null,
      applyState: ['applied', 'pending', 'error'].includes(modes.applyState) ? modes.applyState : null,
      error: typeof modes.error === 'string' ? modes.error : null
    };
    for (const field of ['tabletEnabled', 'recordingEnabled']) {
      if (typeof state.modes[field] === 'boolean') state.lastKnownModes[field] = state.modes[field];
    }
  }

  function applySettingsSnapshot(settings) {
    if (!settings || typeof settings !== 'object') {
      state.settings = { available: null, mirrorCabin: null, recordingSensitivity: null,
        mirrorApplyState: null, sensitivityApplyState: null, error: null, errorRef: null };
      return;
    }
    const available = typeof settings.available === 'boolean' ? settings.available : null;
    const mirrorCabin = typeof settings.mirrorCabin === 'boolean' ? settings.mirrorCabin : null;
    const recordingSensitivity = Number.isInteger(settings.recordingSensitivity)
      && settings.recordingSensitivity >= 0 && settings.recordingSensitivity <= 2
      ? settings.recordingSensitivity : null;
    state.settings = {
      available,
      mirrorCabin,
      recordingSensitivity,
      recordingMode: Number.isInteger(settings.recordingMode) && settings.recordingMode >= 0 && settings.recordingMode <= 2 ? settings.recordingMode : null,
      viewingQuality: Number.isInteger(settings.viewingQuality) && settings.viewingQuality >= 0 && settings.viewingQuality <= 3 ? settings.viewingQuality : null,
      initialView: Number.isInteger(settings.initialView) && settings.initialView >= 0 && settings.initialView <= 2 ? settings.initialView : null,
      qualityApplyState: settings.qualityApplyState,
      qualityErrorRef: settings.qualityErrorRef,
      requestedBitrate: settings.requestedBitrate,
      submittedBitrate: settings.submittedBitrate,
      initialConfiguredBitrate: settings.initialConfiguredBitrate,
      mirrorApplyState: ['applied', 'pending', 'error'].includes(settings.mirrorApplyState) ? settings.mirrorApplyState : null,
      mirrorRevision: settings.mirrorRevision,
      mirrorStreamId: settings.mirrorStreamId,
      mirrorProgramTimeMs: settings.mirrorProgramTimeMs,
      sensitivityApplyState: ['applied', 'pending', 'error'].includes(settings.sensitivityApplyState) ? settings.sensitivityApplyState : null,
      error: typeof settings.error === 'string' ? settings.error : null,
      errorRef: typeof settings.errorRef === 'string' ? settings.errorRef : null
    };
    if (mirrorCabin !== null) state.lastKnownSettings.mirrorCabin = mirrorCabin;
    if (recordingSensitivity !== null) state.lastKnownSettings.recordingSensitivity = recordingSensitivity;
  }

  function modeValueLabel(field) {
    if (state.modes.motionAvailable === false) return text.motionUnavailable;
    if (state.modePending === (field === 'tabletEnabled' ? 'tablet' : 'recording')) return text.modeSaving;
    const value = state.modes[field];
    if (state.modes.available === true && typeof value === 'boolean') return value ? text.modeEnabled : text.modeDisabled;
    const lastKnown = state.lastKnownModes[field];
    if (typeof lastKnown === 'boolean') return `${text.modeUnavailable} · ${text.modeLastKnown.toLowerCase()}: ${lastKnown ? text.modeEnabled : text.modeDisabled}`;
    return state.modes.available === null ? text.modeLoading : text.modeUnavailable;
  }

  function settingValueLabel(setting) {
    if (state.settingPending.has(setting) || (setting === 'mirrorCabin' && state.mirrorWait)) return text.modeSaving;
    const value = state.settings[setting]
      ?? (state.settings.available === false ? state.lastKnownSettings[setting] : null);
    const known = setting === 'mirrorCabin' ? typeof value === 'boolean'
      : Number.isInteger(value) && value >= 0 && value <= 2;
    if (state.settings.available === null) return text.modeLoading;
    if (!known) return text.modeUnavailable;
    const label = setting === 'mirrorCabin' ? (value ? text.modeEnabled : text.modeDisabled)
      : [text.sensitivityLow, text.sensitivityMedium, text.sensitivityHigh][value];
    return state.settings.available === false
      ? `${text.modeUnavailable} · ${text.modeLastKnown.toLowerCase()}: ${label}` : label;
  }

  function modeFeedback() {
    if (state.modePending || state.settingPending.size || state.mirrorWait) return text.modeSaving;
    const settingApplyFailed = state.settings.mirrorApplyState === 'error'
      || state.settings.sensitivityApplyState === 'error' || state.settings.qualityApplyState === 'error';
    const settingCode = state.settingError || (settingApplyFailed
      ? state.settings.error || state.settings.qualityErrorRef || state.settings.errorRef || 'apply_error' : null);
    const code = state.modeError || (state.modes.applyState === 'error' ? state.modes.error || 'apply_error' : null);
    if (settingCode || code) {
      const failureCode = settingCode || code;
      const message = failureCode === 'detector_unavailable' ? text.motionUnavailable
        : failureCode === 'permission_required' ? text.modePermissionError
        : failureCode === 'modes_unavailable' || failureCode === 'settings_unavailable' ? text.modeUnavailable
          : state.modeError || state.settingError ? text.modeUpdateError : text.modeApplyError;
      const reference = state.settingErrorRef || (settingApplyFailed ? state.settings.errorRef : null);
      return `${message}${failureCode === 'permission_required' ? '' : ` (${escapeHtml(failureCode)})`}`
        + (reference ? ` [${escapeHtml(reference)}]` : '');
    }
    if (state.settings.mirrorApplyState === 'pending' || state.settings.sensitivityApplyState === 'pending')
      return text.modeApplyPending;
    if (state.modes.applyState === 'pending') return text.modeApplyPending;
    if (state.modes.available !== true) return state.modes.available === null ? text.modeLoading : text.modeUnavailable;
    return '';
  }

  function updateModePanel() {
    const panel = document.querySelector('.mode-panel');
    if (!panel) return;
    const controlsEnabled = state.authenticated && !state.replaced && !['ended', 'replaced'].includes(state.status) &&
      state.modes.available === true && state.modes.motionAvailable !== false && !state.modePending;
    for (const [mode, field] of [['tablet', 'tabletEnabled']]) {
      const input = panel.querySelector(`[data-mode="${mode}"]`);
      if (!input) continue;
      const known = state.modes.available === true && typeof state.modes[field] === 'boolean';
      input.checked = known && state.modes[field];
      input.indeterminate = !known;
      input.disabled = !controlsEnabled || !known;
      const label = panel.querySelector(`#mode-state-${mode}`);
      if (label && label.textContent !== modeValueLabel(field)) label.textContent = modeValueLabel(field);
    }
    for (const button of panel.querySelectorAll('button[data-setting="recordingMode"]')) {
      const known = Number.isInteger(state.settings.recordingMode);
      button.setAttribute('aria-pressed', String(known && Number(button.dataset.value) === (state.settingPending.get('recordingMode') ?? state.settings.recordingMode)));
      button.disabled = !state.authenticated || state.replaced || ['ended', 'replaced'].includes(state.status)
        || state.settings.available !== true || !known || state.settingPending.has('recordingMode');
    }
    for (const setting of ['viewingQuality', 'initialView']) {
      const input = panel.querySelector(`select[data-setting="${setting}"]`);
      if (!input) continue;
      const value = state.settingPending.get(setting) ?? state.settings[setting];
      input.disabled = !state.authenticated || state.replaced || state.settings.available !== true
        || !Number.isInteger(value) || state.settingPending.has(setting);
      if (Number.isInteger(value)) input.value = String(value);
    }
    const mirror = panel.querySelector('[data-setting="mirrorCabin"]');
    if (mirror) {
      const value = state.settingPending.get('mirrorCabin') ?? state.settings.mirrorCabin
        ?? (state.settings.available === false ? state.lastKnownSettings.mirrorCabin : null);
      const known = typeof value === 'boolean';
      mirror.checked = known && value;
      mirror.indeterminate = !known;
      mirror.disabled = !state.authenticated || state.replaced || ['ended', 'replaced'].includes(state.status)
        || state.settings.available !== true || !known || state.settingPending.has('mirrorCabin') || Boolean(state.mirrorWait);
      const label = panel.querySelector('#mode-state-mirror-cabin');
      if (label && label.textContent !== settingValueLabel('mirrorCabin'))
        label.textContent = settingValueLabel('mirrorCabin');
    }
    const sensitivityKnown = Number.isInteger(state.settings.recordingSensitivity)
      && state.settings.recordingSensitivity >= 0 && state.settings.recordingSensitivity <= 2;
    for (const button of panel.querySelectorAll('button[data-setting="recordingSensitivity"]')) {
      button.setAttribute('aria-pressed', String(sensitivityKnown
        && Number(button.dataset.value) === (state.settingPending.get('recordingSensitivity') ?? state.settings.recordingSensitivity)));
      button.disabled = !state.authenticated || state.replaced || ['ended', 'replaced'].includes(state.status)
        || state.settings.available !== true || !sensitivityKnown || state.settingPending.has('recordingSensitivity');
    }
    const sensitivityLabel = panel.querySelector('#mode-state-sensitivity');
    if (sensitivityLabel && sensitivityLabel.textContent !== settingValueLabel('recordingSensitivity'))
      sensitivityLabel.textContent = settingValueLabel('recordingSensitivity');
    const feedback = panel.querySelector('#mode-feedback');
    const message = modeFeedback();
    if (feedback && feedback.textContent !== message) feedback.textContent = message;
    feedback?.classList.toggle('is-error', Boolean(state.modeError || state.modes.applyState === 'error'
      || state.settingError || state.settings.mirrorApplyState === 'error' || state.settings.sensitivityApplyState === 'error' || state.settings.qualityApplyState === 'error'));
  }

  function syncModeDisclosure() {
    const disclosure = document.getElementById('mode-disclosure');
    if (disclosure) disclosure.open = !window.matchMedia('(max-width: 800px)').matches || state.modesOpen;
  }
  window.addEventListener('resize', syncModeDisclosure);

  async function changeMode(input) {
    const mode = input.dataset.mode;
    const field = mode === 'tablet' ? 'tabletEnabled' : mode === 'recording' ? 'recordingEnabled' : null;
    if (!field) return;
    const enabled = input.checked;
    if (!state.authenticated || state.modePending || state.modes.available !== true
        || state.modes.motionAvailable === false || typeof state.modes[field] !== 'boolean') {
      updateModePanel();
      return;
    }
    state.modePending = mode;
    state.modeError = null;
    const generation = ++modeWriteGeneration;
    ++statusRequestGeneration;
    updateModePanel();
    let refresh = false;
    try {
      const result = await post('/modes', { mode, enabled });
      if (generation !== modeWriteGeneration || !state.authenticated) return;
      if (result.modes && typeof result.modes === 'object') {
        applyModeSnapshot(result.modes);
        state.modeError = null;
      } else {
        state.modeError = 'mode_state_unavailable';
        refresh = true;
      }
    } catch (failure) {
      if (generation !== modeWriteGeneration) return;
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else {
        console.warn('Could not update remote camera mode', failure);
        if (failure.body?.modes && typeof failure.body.modes === 'object') applyModeSnapshot(failure.body.modes);
        state.modeError = failure.body?.modes?.error || failure.body?.status || 'request_failed';
        refresh = true;
      }
    } finally {
      if (generation === modeWriteGeneration) {
        state.modePending = null;
        ++modeWriteGeneration;
        ++statusRequestGeneration;
        updateModePanel();
      }
    }
    if (refresh && state.authenticated && !state.replaced) await pollStatus();
  }

  async function changeSetting(setting, value) {
    const valid = setting === 'mirrorCabin' ? typeof value === 'boolean'
      : ['recordingMode', 'recordingSensitivity', 'initialView', 'viewingQuality'].includes(setting) && Number.isInteger(value)
        && value >= 0 && value <= (setting === 'viewingQuality' ? 3 : 2);
    if (!valid) return;
    if (!state.authenticated || state.replaced || state.settingPending.has(setting)
      || (setting === 'mirrorCabin' && state.mirrorWait) || state.settings.available !== true
      || (setting === 'mirrorCabin' ? typeof state.settings.mirrorCabin !== 'boolean'
        : !Number.isInteger(state.settings[setting]))) {
      updateModePanel();
      return;
    }
    state.settingPending.set(setting, value);
    state.settingError = null;
    state.settingErrorRef = null;
    const generation = settingWriteGeneration;
    ++statusRequestGeneration;
    updateModePanel();
    settingWrites = settingWrites.then(() => writeSetting(generation, setting, value));
    return settingWrites;
  }

  async function writeSetting(generation, setting, value) {
    if (generation !== settingWriteGeneration || !state.authenticated || state.replaced) return;
    try {
      const result = await post('/settings', { setting, value });
      if (generation !== settingWriteGeneration || !state.authenticated) return;
      if (result.settings && typeof result.settings === 'object') {
        applySettingsSnapshot(result.settings);
        if (setting === 'mirrorCabin' && cabinVisible() && result.settings.mirrorApplyState !== 'error') {
          state.mirrorWait = { value, stream: state.liveStreamId, revision: result.settings.mirrorRevision };
          watchMirrorFrame();
        }
      }
      else {
        state.settingError = 'settings_state_unavailable';
      }
    } catch (failure) {
      if (generation !== settingWriteGeneration) return;
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else {
        console.warn('Could not update remote camera setting', failure);
        if (failure.body?.settings && typeof failure.body.settings === 'object')
          applySettingsSnapshot(failure.body.settings);
        state.settingError = failure.body?.settings?.error || failure.body?.settings?.errorRef
          || failure.body?.status || 'request_failed';
        state.settingErrorRef = failure.body?.errorRef || failure.body?.settings?.errorRef || null;
      }
    } finally {
      if (generation === settingWriteGeneration) {
        state.settingPending.delete(setting);
        ++statusRequestGeneration;
        updateModePanel();
        if (!state.settingPending.size && state.authenticated && !state.replaced) {
          if (statusPollInFlight) refreshAfterPoll = true;
          else void pollStatus();
        }
      }
    }
  }

  function connectionLabel() {
    if (state.replaced || state.status === 'replaced') return text.replaced;
    if (state.status === 'low_battery') return text.lowBattery;
    if (state.status === 'preparing') return text.preparing;
    if (state.status === 'connected') return state.firstLiveFrame ? text.viewing : text.connected;
    if (state.status === 'error') return text.errorTitle;
    if (state.status === 'ended') return text.ended;
    return text.ready;
  }

  function statusClass() {
    if (state.replaced) return 'replaced';
    return ['connected', 'preparing', 'low_battery', 'error', 'ended'].includes(state.status) ? state.status : 'ready';
  }

  function renderShell() {
    if (contractBlocked) { renderLogin(); return; }
    app.classList.remove('is-expanded');
    app.classList.remove('has-player');
    app.innerHTML = `${pageHeader()}<div class="statusrow"><div class="connection" id="connection" data-state="ready" role="status"><span class="dot"></span><span id="connection-label"></span></div><button class="quiet" type="button" data-action="end">${icon('stop')}${escapeHtml(text.end)}</button></div>${batteryPanel()}<div class="viewer-workspace"><section class="viewer-main"><nav class="nav" aria-label="${escapeHtml(text.title)}"><button type="button" data-action="tab" data-mode="live" aria-pressed="true">${icon('video')}${escapeHtml(text.live)}</button><button type="button" data-action="tab" data-mode="archive" aria-pressed="false">${icon('archive')}${escapeHtml(text.archive)}</button></nav><main class="content" id="main-panel"><div id="live-panel"></div><div id="archive-panel" hidden></div></main></section>${modePanel()}</div>`;
    const disclosure = document.getElementById('mode-disclosure');
    syncModeDisclosure();
    disclosure.addEventListener('toggle', (event) => {
      if (window.matchMedia('(max-width: 800px)').matches) state.modesOpen = event.currentTarget.open;
    });
    updateStatusBar();
    renderMain(true);
  }

  function updateStatusBar() {
    updateBattery();
    const connection = document.getElementById('connection');
    if (!connection) return;
    connection.dataset.state = statusClass();
    const label = document.getElementById('connection-label');
    if (label) label.textContent = connectionLabel();
    const main = document.getElementById('main-panel');
    if (main && state.mode === 'live' && ['low_battery', 'error', 'ended', 'replaced'].includes(state.status)) {
      const gate = main.querySelector('.gate');
      const gateNote = gate?.querySelector('.charge-note');
      if (gateNote && !state.missingCharge) gateNote.remove();
      else if (gateNote) gateNote.outerHTML = chargeNote();
      else if (gate && state.missingCharge) gate.insertAdjacentHTML('beforeend', chargeNote());
    }
    document.querySelectorAll('.nav [data-action="tab"]').forEach((tab) => tab.setAttribute('aria-pressed', String(tab.dataset.mode === state.mode)));
    updateModePanel();
  }

  function liveGate() {
    let title = text.ready, message = state.localFirstFrame ? text.viewing : text.ready, buttonLabel = text.startLive;
    let buttonAction = 'start-live', iconName = 'video';
    if (state.replaced || state.status === 'replaced') {
      title = text.replacedTitle; message = text.replaced; buttonLabel = text.signInAgain; buttonAction = 'signin-again'; iconName = 'warning';
    } else if (state.status === 'low_battery') {
      title = text.lowBattery; message = text.lowBattery; buttonLabel = ''; buttonAction = ''; iconName = 'warning';
    } else if (state.status === 'error' || state.selectionFailed) {
      title = text.errorTitle; message = text.error; buttonLabel = text.retry; iconName = 'wifi';
    } else if (state.status === 'ended') {
      title = text.ended; message = text.ended; buttonLabel = text.signInAgain; buttonAction = 'signin-again'; iconName = 'warning';
    } else if (state.wantsLive && state.status === 'preparing') {
      title = text.preparing; message = text.preparing; buttonLabel = ''; buttonAction = ''; iconName = 'camera';
    } else if (state.wantsLive && state.status === 'connected') {
      title = text.connected; message = text.waiting; buttonLabel = ''; buttonAction = ''; iconName = 'camera';
    } else if (state.status === 'connected') {
      title = text.connected; message = text.connected; buttonLabel = text.resumeLive; iconName = 'video';
    }
    const button = buttonLabel ? `<button class="primary" type="button" data-action="${buttonAction}">${icon(iconName)}${escapeHtml(buttonLabel)}</button>` : '';
    return `<section class="gate" role="status">${icon(iconName)}<h2>${escapeHtml(title)}</h2><p>${escapeHtml(message)}</p>${button}${chargeNote()}</section>`;
  }

  function liveMain() {
    if (state.wantsLive && (state.status === 'connected' || state.livePlaylist) && !state.liveFailed && !state.replaced) {
      return `${cameraTabs(state.view)}<section class="viewer" aria-label="${escapeHtml(text.live)}"><div class="live-stage"></div><div class="viewer-foot"><span class="muted" id="live-caption" role="status">${escapeHtml(text.waiting)}</span><div class="viewer-actions"><button class="icon-button" type="button" data-action="fullscreen" aria-label="${escapeHtml(text.expand)}" title="${escapeHtml(text.expand)}">${icon('maximize')}</button></div></div></section>`;
    }
    return `${cameraTabs(state.view)}${liveGate()}`;
  }

  function recordingOrder(record) {
    const order = record?.cameraOrder;
    return Array.isArray(order) && order.length === 4 && order.every((value) => Number.isInteger(value) && value >= 0 && value < 4) && new Set(order).size === 4 ? order : null;
  }

  function dayRecordings(day) { return state.recordings.filter((record) => record.day === day); }

  function calendarHtml() {
    const [year, month] = (state.month || monthKey(new Date())).split('-').map(Number);
    const start = new Date(year, month - 1, 1, 12);
    const daysInMonth = new Date(year, month, 0, 12).getDate();
    const offset = (start.getDay() + 6) % 7;
    const monthTitle = new Intl.DateTimeFormat(localeTags[locale], { month: 'long', year: 'numeric' }).format(start);
    const headings = Array.from({ length: 7 }, (_, index) => new Intl.DateTimeFormat(localeTags[locale], { weekday: 'short' }).format(new Date(2024, 0, 1 + index, 12)));
    const days = Array.from({ length: daysInMonth }, (_, index) => {
      const day = `${state.month}-${String(index + 1).padStart(2, '0')}`;
      const hasRecords = state.recordings.some((record) => record.day === day);
      return `<button class="day${hasRecords ? ' has-record' : ''}" type="button" data-action="date" data-day="${day}" aria-pressed="${state.selectedDay === day}" aria-label="${escapeHtml(dayLabel(day))}${hasRecords ? `, ${escapeHtml(text.clips)}` : ''}">${index + 1}</button>`;
    }).join('');
    return `<aside class="calendar" aria-label="${escapeHtml(text.archive)}"><div class="month"><button type="button" data-action="month" data-delta="-1" aria-label="${escapeHtml(text.previousMonth)}">${icon('chevronLeft')}</button><strong>${escapeHtml(monthTitle)}</strong><button type="button" data-action="month" data-delta="1" aria-label="${escapeHtml(text.nextMonth)}">${icon('chevronRight')}</button></div><div class="days">${headings.map((heading) => `<span class="weekday">${escapeHtml(heading)}</span>`).join('')}${'<span></span>'.repeat(offset)}${days}</div></aside>`;
  }

  function summaryHtml() {
    const tablet = state.recordings.filter((record) => record.storage === 'tablet').length;
    const sd = state.recordings.filter((record) => record.storage === 'sd').length;
    return `<div class="summary-cards"><div class="summary-card"><strong>${state.recordings.length}</strong><span>${escapeHtml(text.allRecordings)}</span></div><div class="summary-card"><strong>${tablet}</strong><span>${escapeHtml(text.tablet)}</span></div><div class="summary-card"><strong>${sd}</strong><span>${escapeHtml(text.sd)}</span></div></div>`;
  }

  function recordCounts(record) {
    const events = Array.isArray(record.events) ? record.events : [];
    const yellow = Number.isFinite(record.yellowCount) ? record.yellowCount : events.filter((event) => event.level === 'yellow').length;
    const red = Number.isFinite(record.redCount) ? record.redCount : events.filter((event) => event.level === 'red').length;
    return { yellow: Math.max(0, yellow), red: Math.max(0, red) };
  }

  function recordingCardsHtml(records) {
    if (!records.length) return `<div class="empty">${icon('empty')}<p>${escapeHtml(text.noRecordings)}</p></div>`;
    return `<div class="clips">${records.map((record) => {
      const counts = recordCounts(record);
      const storage = record.storage === 'sd' ? text.sd : text.tablet;
      const dateTime = `${dayLabel(record.day)}${record.time ? ` · ${record.time}` : ''}`;
      return `<button class="clip" type="button" data-action="record" data-id="${escapeHtml(record.id)}"><div class="poster"><span class="poster-fallback">${icon('camera')}</span><img src="/archive/thumbnail/${escapeHtml(record.id)}" loading="lazy" alt=""><span class="poster-play"><span>${icon('play')}</span></span></div><div class="clip-details"><div class="clip-title">${escapeHtml(record.name)}</div><div class="clip-datetime">${icon('calendar')}${escapeHtml(dateTime)}</div><div class="events">${counts.yellow ? `<span aria-label="${escapeHtml(text.yellowEvents)}"><b class="event-dot"></b>${counts.yellow}</span>` : ''}${counts.red ? `<span aria-label="${escapeHtml(text.redEvents)}"><b class="event-dot red"></b>${counts.red}</span>` : ''}</div><div class="clip-meta"><span>${icon('clock')}${escapeHtml(clock(Number(record.durationMs) / 1000))}</span><span>${icon(record.storage === 'sd' ? 'archive' : 'camera')}${escapeHtml(storage)}</span></div></div></button>`;
    }).join('')}</div>`;
  }

  function markerHtml(record) {
    const duration = Number(record.durationMs);
    if (!Number.isFinite(duration) || duration <= 0 || !Array.isArray(record.events)) return '';
    return record.events.map((event) => {
      if (!Number.isFinite(event.startMs) || !Number.isFinite(event.endMs) || event.endMs < event.startMs || event.endMs < 0 || event.startMs > duration) return '';
      const start = Math.max(0, Math.min(100, event.startMs / duration * 100));
      const end = Math.max(start, Math.min(100, event.endMs / duration * 100));
      return `<span class="marker${event.level === 'red' ? ' red' : ''}" style="left:min(${start}%,calc(100% - 2px));width:max(2px,${end - start}%)" aria-hidden="true"></span>`;
    }).join('');
  }

  function playerHtml(record) {
    const duration = Math.max(0, Number(record.durationMs) / 1000 || 0);
    const order = recordingOrder(record);
    const views = order ? cameraTabs(state.archiveView, true, order) : cameraTabs('composition', true, null);
    const counts = recordCounts(record);
    const sameDay = dayRecordings(record.day);
    const previousDisabled = sameDay[0]?.id === record.id;
    const nextDisabled = sameDay[sameDay.length - 1]?.id === record.id;
    const speeds = [0.25, 0.5, 1, 1.25, 1.5, 2, 2.5, 3];
    return `<section class="archive-player has-record" aria-label="${escapeHtml(record.name)}"><div class="record-head"><button class="quiet" type="button" data-action="back">${icon('left')}${escapeHtml(text.back)}</button><span class="record-name">${escapeHtml(record.name)}</span></div>${views}<div class="viewer" id="archive-viewer"><div class="archive-viewer"><video id="archive-video" class="archive-video" playsinline preload="metadata" aria-label="${escapeHtml(record.name)}"></video></div><div class="play-controls"><div class="timeline"><div class="timeline-track"><div class="timeline-fill" id="timeline-fill"></div>${markerHtml(record)}</div><input class="seek" id="seek" type="range" min="0" max="${duration}" step="0.1" value="0" aria-label="${escapeHtml(text.position)}"></div><div class="time-row"><span id="current-time">0:00</span><span id="total-time">${escapeHtml(clock(duration))}</span></div><div class="transport"><button type="button" data-action="previous" aria-label="${escapeHtml(text.previous)}" title="${escapeHtml(text.previous)}"${previousDisabled ? ' disabled' : ''}>${icon('skipBack')}</button><button class="play" type="button" data-action="play" aria-label="${escapeHtml(text.play)}" title="${escapeHtml(text.play)}">${icon('play')}</button><button type="button" data-action="next" aria-label="${escapeHtml(text.next)}" title="${escapeHtml(text.next)}"${nextDisabled ? ' disabled' : ''}>${icon('skipForward')}</button><button type="button" data-action="restart" aria-label="${escapeHtml(text.restart)}" title="${escapeHtml(text.restart)}">${icon('rotate')}</button><select id="playback-speed" aria-label="${escapeHtml(text.speed)}">${speeds.map((speed) => `<option value="${speed}"${speed === 1 ? ' selected' : ''}>×${new Intl.NumberFormat(localeTags[locale], { maximumFractionDigits: 2 }).format(speed)}</option>`).join('')}</select><button class="icon-button" type="button" data-action="fullscreen" aria-label="${escapeHtml(text.expand)}" title="${escapeHtml(text.expand)}">${icon('maximize')}</button></div><p id="archive-error" class="error-note" role="alert">${state.playerError ? escapeHtml(text.archiveError) : ''}</p></div></div></section>`;
  }

  function archiveHtml() {
    if (state.archiveLoading) return `<div class="empty">${escapeHtml(text.loading)}</div>`;
    if (state.archiveError) return `<div class="empty">${escapeHtml(text.loadError)}<button class="secondary" type="button" data-action="retry-archive">${escapeHtml(text.retryLoad)}</button></div>`;
    const record = state.recordings.find((item) => item.id === state.selectedRecord);
    const items = dayRecordings(state.selectedDay || '');
    return `<div class="archive-layout">${calendarHtml()}<section class="archive-list" aria-label="${escapeHtml(text.archive)}">${summaryHtml()}${record ? playerHtml(record) : `<div class="list-heading"><h2>${escapeHtml(formatDate(state.selectedDay || '', { day: 'numeric', month: 'long', year: 'numeric' }))}</h2><span class="muted tiny">${items.length} ${escapeHtml(text.clips.toLowerCase())}</span></div>${recordingCardsHtml(items)}`}</section></div>`;
  }

  function mainKey() {
    if (state.replaced) return 'replaced';
    if (state.mode === 'archive') return 'archive';
    if (state.wantsLive && !state.liveFailed && (state.status === 'connected' || state.livePlaylist)) return 'live';
    return `gate:${state.status}:${state.wantsLive}:${state.selectionFailed}`;
  }

  function renderMain(force = false) {
    if (contractBlocked) { renderLogin(); return; }
    const live = document.getElementById('live-panel');
    const archive = document.getElementById('archive-panel');
    if (!live || !archive) return;
    if (state.replaced || ['low_battery', 'error', 'ended'].includes(state.status)) stopLiveMedia();
    if (state.mode === 'archive') {
      if (livePlayer || pendingLivePlayer || selectionWait) stopLiveMedia();
      state.localFirstFrame = false;
    }
    if (!cabinVisible()) clearMirrorWait();
    live.hidden = state.mode === 'archive';
    archive.hidden = state.mode !== 'archive';
    const main = state.mode === 'archive' ? archive : live;
    const key = mainKey();
    app.classList.toggle('has-player', state.mode === 'archive' && Boolean(state.selectedRecord));
    if (key === 'live' && main.querySelector('.live-stage')) {
      state.mainKey = key;
      refreshLiveCameraTabs();
      updateStatusBar();
      startLiveMedia();
      return;
    }
    if (!force && key === state.mainKey) return;
    state.mainKey = key;
    disconnectArchiveResizeObserver();
    if (state.replaced || state.status === 'ended') main.innerHTML = liveGate();
    else if (state.mode === 'archive') main.innerHTML = archiveHtml();
    else if (key === 'live') main.innerHTML = liveMain();
    else main.innerHTML = `${cameraTabs(state.view)}${liveGate()}`;
    updateStatusBar();
    refreshLiveCameraTabs();
    if (key === 'live') startLiveMedia();
    if (state.mode === 'archive' && state.selectedRecord) attachArchivePlayer();
  }

  function normalizeArchive(payload) {
    const raw = Array.isArray(payload?.recordings) ? payload.recordings : [];
    const recordings = raw.filter((record) => safeId(record.id) && Number.isFinite(record.startEpochMs) && Number.isFinite(record.durationMs) && record.durationMs >= 0 && dateParts(record.day)).map((record) => ({
      ...record,
      cameraOrder: recordingOrder(record),
      events: Array.isArray(record.events) ? record.events.filter((event) => event && Number.isFinite(event.startMs) && Number.isFinite(event.endMs) && ['yellow', 'red'].includes(event.level)) : []
    })).sort((a, b) => b.startEpochMs - a.startEpochMs);
    const latest = dateParts(payload?.latestDay) ? payload.latestDay : recordings[0]?.day || null;
    return { recordings, latest };
  }

  async function loadArchive() {
    const action = actionGeneration;
    state.archiveLoading = true;
    state.archiveError = false;
    renderMain(true);
    try {
      const result = await api('/archive');
      if (action !== actionGeneration || state.mode !== 'archive') return;
      const catalog = normalizeArchive(result);
      state.recordings = catalog.recordings;
      state.selectedDay = catalog.latest || todayKey();
      state.month = state.selectedDay.slice(0, 7);
      state.archiveLoaded = true;
    } catch (failure) {
      if (action !== actionGeneration) return;
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else {
        console.warn('Could not load camera archive catalog', failure);
        state.archiveError = true;
      }
    } finally {
      if (action !== actionGeneration) return;
      state.archiveLoading = false;
      renderMain(true);
    }
  }

  async function openArchive() {
    if (state.mode === 'archive') return;
    const action = ++actionGeneration;
    if (!await closeArchivePlayer() || action !== actionGeneration) return;
    const selectionRevision = ++state.liveSelectionRevision;
    try {
      const result = await post('/archive/open', { revision: selectionRevision });
      if (action !== actionGeneration) return;
      if (result.selectionRevision !== selectionRevision || result.mode !== 'archive') {
        await pollStatus();
        return;
      }
      state.mode = 'archive';
      rememberMode('archive');
      state.status = result.status || 'ready';
      state.wantsLive = false;
      state.selectionPending = false;
      state.mainKey = '';
      renderMain(true);
      if (!state.archiveLoaded) await loadArchive();
    } catch (failure) {
      if (action !== actionGeneration) return;
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else {
        console.warn('Could not enter camera archive', failure);
        state.status = 'error';
        state.wantsLive = false;
        state.liveFailed = true;
        state.mainKey = '';
        updateStatusBar();
        renderMain(true);
      }
    }
  }

  async function startLive(view = state.view) {
    if (state.replaced) return;
    if (!state.authenticated) { await signIn(); return; }
    const previousView = state.view;
    const previousStatus = state.status;
    const previousLiveFailed = state.liveFailed;
    const previousSelectionFailed = state.selectionFailed;
    const previousSelectionRevision = state.liveSelectionRevision;
    const newLive = !state.liveStreamId;
    const action = ++actionGeneration;
    state.mode = 'live';
    rememberMode('live');
    state.view = liveCameras().includes(view) ? view : 'composition';
    state.wantsLive = true;
    state.liveFailed = false;
    state.status = 'preparing';
    state.selectionPending = true;
    state.selectionFailed = false;
    state.selectionSegment = null;
    state.selectionProgramTimeMs = null;
    if (newLive) {
      state.firstLiveFrame = false;
      state.localFirstFrame = false;
      state.liveRequest = null;
      state.liveStreamId = null;
      state.livePlaylist = null;
      state.mainKey = '';
      stopLiveMedia();
    }
    const selectionRevision = ++state.liveSelectionRevision;
    state.selectionPending = true;
    renderMain(true);
    try {
      const result = await post('/live', { view: state.view, revision: selectionRevision });
      if (action !== actionGeneration || selectionRevision !== state.liveSelectionRevision) return;
      if (typeof result.request !== 'string' || !/^[0-9a-f-]{36}$/.test(result.request))
        throw new Error('Missing live media request');
      if (result.selectionRevision !== selectionRevision || typeof result.streamId !== 'string'
          || !/^[0-9a-f-]{36}$/.test(result.streamId)) throw new Error('Missing live stream identity');
      const streamChanged = state.liveStreamId !== result.streamId;
      if (streamChanged) {
        stopLiveMedia();
        state.selectionPending = true;
        state.livePlaylist = null;
        state.liveStreamId = result.streamId;
        state.firstLiveFrame = false;
        state.localFirstFrame = false;
        state.mainKey = '';
      }
      state.liveRequest = result.request;
      if (!streamChanged && state.selectionPending && !currentSelectionWait()) {
        selectionWait = { stream: result.streamId, revision: selectionRevision, since: performance.now() };
      }
      state.status = result.status === 'ready' || !result.status ? 'preparing' : result.status;
      if (['error', 'ended'].includes(state.status)) state.wantsLive = false;
      renderMain(true);
      if (state.status === 'connected') startLiveMedia();
      updateStatusBar();
      await pollStatus();
    } catch (failure) {
      if (action !== actionGeneration || selectionRevision !== state.liveSelectionRevision) return;
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else if (!newLive) {
        console.warn('Could not switch live camera view', failure);
        if (currentSelectionWait() || livePlayer?.revision === selectionRevision) return;
        if (!failure.statusCode && state.liveStreamId && state.firstLiveFrame) {
          // The request may have reached the server. Let /status confirm it or the selection time out.
          selectionWait = { stream: state.liveStreamId, revision: selectionRevision, since: performance.now() };
          return;
        }
        state.view = previousView;
        state.status = previousStatus;
        state.liveFailed = previousLiveFailed;
        state.selectionFailed = previousSelectionFailed;
        state.selectionPending = false;
        if (failure.statusCode) state.liveSelectionRevision = previousSelectionRevision;
        refreshLiveCameraTabs();
        updateStatusBar();
      }
      else {
        console.warn('Could not start live camera view', failure);
        const lowBattery = failure.body?.status === 'low_battery';
        state.status = lowBattery ? 'low_battery' : 'error';
        state.liveFailed = !lowBattery;
        if (!lowBattery) state.wantsLive = false;
        stopLiveMedia();
        renderMain(true);
      }
    }
  }

  async function selectLiveView(view) {
    if (state.selectionPending || !liveCameras().includes(view)) return;
    if (view === state.view && !state.selectionFailed) return;
    if (state.wantsLive) await startLive(view);
    else { state.view = view; renderMain(true); }
  }

  async function openRecording(id) {
    const action = ++actionGeneration;
    if (!state.recordings.some((record) => record.id === id)) return;
    if (!await closeArchivePlayer() || action !== actionGeneration) return;
    if (state.replaced) return;
    const revision = ++state.archiveRevision;
    state.archiveSelectionActive = true;
    try {
      await post('/archive/select', { id, revision });
      if (action !== actionGeneration || state.mode !== 'archive') return;
    } catch (failure) {
      if (action !== actionGeneration) return;
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else { console.warn('Could not select archive recording', failure); state.archiveError = true; renderMain(true); }
      return;
    }
    state.selectedRecord = id;
    state.archiveView = 'composition';
    state.playerError = false;
    state.playerFrameReported = false;
    state.mainKey = '';
    renderMain(true);
  }

  async function closeArchivePlayer({ leave = false } = {}) {
    const action = actionGeneration;
    const video = document.getElementById('archive-video');
    if (!state.archiveSelectionActive && !state.selectedRecord && !video && !leave) return true;
    clearArchivePlayerLocally();
    try {
      const selectionRevision = leave ? ++state.liveSelectionRevision : null;
      await post('/archive/close', { playbackRevision: ++state.archiveRevision,
        ...(leave ? { leave: true, revision: selectionRevision } : {}) });
      if (action !== actionGeneration) return false;
    }
    catch (failure) {
      if (action !== actionGeneration) return false;
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else {
        console.warn('Could not close camera archive playback', failure);
        state.status = 'error';
        state.playerError = true;
        const note = document.getElementById('archive-error');
        if (note) note.textContent = text.archiveError;
        updateStatusBar();
      }
      return false;
    }
    return true;
  }

  function applyArchiveCrop() {
    const video = document.getElementById('archive-video');
    if (!video) return;
    const record = state.recordings.find((item) => item.id === state.selectedRecord);
    const order = recordingOrder(record);
    const direction = cameras.indexOf(state.archiveView) - 1;
    const cell = order && direction >= 0 ? order.indexOf(direction) : -1;
    video.classList.toggle('cropped', cell >= 0);
    if (cell < 0) {
      video.style.removeProperty('width');
      video.style.removeProperty('height');
      video.style.removeProperty('left');
      video.style.removeProperty('top');
      video.style.removeProperty('clip-path');
      return;
    }

    const sourceWidth = video.videoWidth;
    const sourceHeight = video.videoHeight;
    const viewport = document.querySelector('.archive-viewer');
    const bounds = viewport?.getBoundingClientRect();
    if (!sourceWidth || !sourceHeight || !bounds?.width || !bounds?.height) return;

    const crop = cameraRectForCell(cell, sourceWidth, sourceHeight);
    if (!crop) return;
    const scale = Math.min(bounds.width / crop.width, bounds.height / crop.height);
    const offsetX = (bounds.width - crop.width * scale) / 2;
    const offsetY = (bounds.height - crop.height * scale) / 2;
    video.style.width = `${sourceWidth * scale}px`;
    video.style.height = `${sourceHeight * scale}px`;
    video.style.left = `${offsetX - crop.left * scale}px`;
    video.style.top = `${offsetY - crop.top * scale}px`;
    video.style.clipPath = `inset(${crop.top * scale}px ${(sourceWidth - crop.right) * scale}px ${(sourceHeight - crop.bottom) * scale}px ${crop.left * scale}px)`;
  }

  function cameraRectForCell(cell, outputWidth, outputHeight) {
    if (!Number.isInteger(cell) || cell < 0 || cell >= 4 || outputWidth < 2 || outputHeight < 2) return null;
    const cellWidth = Math.floor(outputWidth / 2);
    const cellHeight = Math.floor(outputHeight / 2);
    // Mirrors MotionCompositionLayout.cameraRectForCell's 1920:1300 source camera fit.
    const cameraWidth = 1920;
    const cameraHeight = 1300;
    let imageWidth;
    let imageHeight;
    if (cellWidth * cameraHeight <= cellHeight * cameraWidth) {
      imageWidth = cellWidth;
      imageHeight = Math.floor(cellWidth * cameraHeight / cameraWidth);
    } else {
      imageHeight = cellHeight;
      imageWidth = Math.floor(cellHeight * cameraWidth / cameraHeight);
    }
    if (!imageWidth || !imageHeight) return null;
    const left = Math.floor((outputWidth - imageWidth * 2) / 2) + cell % 2 * imageWidth;
    const top = Math.floor((outputHeight - imageHeight * 2) / 2) + Math.floor(cell / 2) * imageHeight;
    return { left, top, right: left + imageWidth, bottom: top + imageHeight, width: imageWidth, height: imageHeight };
  }

  function disconnectArchiveResizeObserver() {
    if (archiveResizeObserver) archiveResizeObserver.disconnect();
    archiveResizeObserver = null;
  }

  function clearArchivePlayerLocally() {
    state.archiveSelectionActive = false;
    archiveFrameToken++;
    disconnectArchiveResizeObserver();
    const video = document.getElementById('archive-video');
    if (video) {
      video.pause();
      video.removeAttribute('src');
      video.load();
    }
    state.selectedRecord = null;
    state.playerFrameReported = false;
    state.playerError = false;
  }

  function reconcileViewerMode(data) {
    const nextMode = data.mode;
    if (!['live', 'archive'].includes(nextMode)) return false;
    if (nextMode !== state.mode) {
      clearArchivePlayerLocally();
      state.mode = nextMode;
      rememberMode(nextMode);
      state.mainKey = '';
      if (nextMode === 'archive') {
        state.wantsLive = false;
        state.selectionPending = false;
      } else {
        state.wantsLive = true;
        state.liveFailed = false;
        state.selectionPending = true;
        state.selectionSegment = null;
      }
    }
    if (nextMode === 'live' && liveCameras().includes(data.view)) state.view = data.view;
    return true;
  }

  function attachArchivePlayer() {
    const video = document.getElementById('archive-video');
    const record = state.recordings.find((item) => item.id === state.selectedRecord);
    if (!video || !record) return;
    video.src = `/archive/video/${state.archiveRevision}/${record.id}`;
    video.playbackRate = Number(document.getElementById('playback-speed')?.value) || 1;
    applyArchiveCrop();
    const viewport = document.querySelector('.archive-viewer');
    if (viewport && typeof ResizeObserver === 'function') {
      archiveResizeObserver = new ResizeObserver(applyArchiveCrop);
      archiveResizeObserver.observe(viewport);
    }
    video.load();
    const play = video.play();
    if (play?.catch) play.catch(() => {});
  }

  function updateArchiveControls() {
    const video = document.getElementById('archive-video');
    if (!video) return;
    const duration = Number.isFinite(video.duration) && video.duration > 0 ? video.duration : Math.max(0, Number(state.recordings.find((item) => item.id === state.selectedRecord)?.durationMs) / 1000 || 0);
    const seek = document.getElementById('seek');
    if (seek) {
      if (duration > 0) seek.max = duration;
      if (!state.seeking) seek.value = Number.isFinite(video.currentTime) ? video.currentTime : 0;
    }
    const position = state.seeking && seek ? Number(seek.value) : Number.isFinite(video.currentTime) ? video.currentTime : 0;
    const current = document.getElementById('current-time');
    if (current) current.textContent = clock(position);
    const total = document.getElementById('total-time');
    if (total) total.textContent = clock(duration);
    const fill = document.getElementById('timeline-fill');
    if (fill) fill.style.width = duration > 0 ? `${Math.max(0, Math.min(100, position / duration * 100))}%` : '0%';
    const button = document.querySelector('[data-action="play"]');
    if (button) {
      button.innerHTML = icon(video.paused ? 'play' : 'pause');
      button.setAttribute('aria-label', video.paused ? text.play : text.pause);
      button.title = video.paused ? text.play : text.pause;
    }
  }

  function fullscreenTarget() {
    return document.querySelector(state.mode === 'archive' ? '#archive-panel .archive-player' : '#live-panel .viewer');
  }
  function updateFullscreenButton() {
    const button = document.querySelector(`#${state.mode === 'archive' ? 'archive' : 'live'}-panel [data-action="fullscreen"]`);
    if (!button) return;
    const expanded = Boolean(document.fullscreenElement || app.classList.contains('is-expanded'));
    const label = expanded ? text.minimize : text.expand;
    button.innerHTML = icon(expanded ? 'minimize' : 'maximize');
    button.setAttribute('aria-label', label);
    button.title = label;
  }
  async function toggleFullscreen() {
    const target = fullscreenTarget();
    if (!target) return;
    if (document.fullscreenElement) {
      await document.exitFullscreen().catch(() => {});
      return;
    }
    if (app.classList.contains('is-expanded')) {
      app.classList.remove('is-expanded');
      updateFullscreenButton();
      return;
    }
    if (target.requestFullscreen) {
      await target.requestFullscreen().catch(() => { app.classList.add('is-expanded'); updateFullscreenButton(); });
    } else {
      app.classList.add('is-expanded');
      updateFullscreenButton();
    }
  }

  async function loadHlsLibrary() {
    if (window.Hls) return window.Hls;
    if (!hlsScriptPromise) hlsScriptPromise = new Promise((resolve, reject) => {
      const script = document.createElement('script');
      script.src = `/static/${WEB_REVISION}/hls.js`;
      script.onload = () => window.Hls ? resolve(window.Hls) : reject(new Error('HLS library did not expose its player'));
      script.onerror = () => reject(new Error('HLS library could not be loaded'));
      document.head.appendChild(script);
    });
    return hlsScriptPromise.catch((failure) => { hlsScriptPromise = null; throw failure; });
  }

  function reportArchiveFrame(video) {
    const token = ++archiveFrameToken;
    presentedFrame(video, () => token === archiveFrameToken && state.authenticated && !state.replaced, () => {
      if (state.playerFrameReported || !state.selectedRecord) return;
      state.playerFrameReported = true;
      post('/diagnostic', { event: 'first_frame', mode: 'archive' })
        .catch((failure) => console.warn('Could not report first displayed frame', failure));
    });
  }

  function disposeLivePlayer(player) {
    if (!player) return;
    if (state.mirrorWait?.player === player) clearMirrorWait();
    clearSelectionWatcher(player);
    player.hls?.destroy();
    player.video.onerror = null;
    player.video.pause();
    player.video.removeAttribute('src');
    player.video.load();
    player.video.remove();
  }

  function cabinVisible() {
    return state.mode === 'live' && state.wantsLive && (state.interiorCameras & 1)
      && ['cabin', 'interior', 'combined'].includes(state.view);
  }

  function clearMirrorWait() {
    const wait = state.mirrorWait;
    if (!wait) return;
    if (wait.callback != null) wait.player?.video.cancelVideoFrameCallback?.(wait.callback);
    if (wait.listener) wait.player?.video.removeEventListener('timeupdate', wait.listener);
    state.mirrorWait = null;
    updateModePanel();
  }

  function presentedProgramTime(player, mediaTime) {
    const video = player.video;
    const date = player.hls?.playingDate;
    const start = !player.hls && typeof video.getStartDate === 'function' ? video.getStartDate() : null;
    return date instanceof Date ? date.getTime() + (mediaTime - video.currentTime) * 1000
      : start instanceof Date ? start.getTime() + mediaTime * 1000 : NaN;
  }

  function watchMirrorFrame() {
    const wait = state.mirrorWait;
    if (!wait) return;
    if (!cabinVisible() || wait.stream !== state.liveStreamId || state.settings.mirrorApplyState === 'error'
      || state.settings.mirrorCabin !== wait.value) { clearMirrorWait(); return; }
    const player = livePlayer;
    const target = state.settings.mirrorProgramTimeMs;
    if (!player || player.stream !== wait.stream || wait.player || state.settings.mirrorApplyState !== 'applied'
      || state.settings.mirrorStreamId !== wait.stream || state.settings.mirrorRevision < wait.revision
      || !Number.isSafeInteger(target) || target < 0) return;
    wait.player = player;
    const video = player.video;
    const displayed = (mediaTime) => {
      if (state.mirrorWait !== wait) return true;
      if (!cabinVisible() || livePlayer !== player) { clearMirrorWait(); return true; }
      if (!video.paused && video.readyState >= 2 && presentedProgramTime(player, mediaTime) >= target) {
        clearMirrorWait();
        return true;
      }
      return false;
    };
    if (typeof video.requestVideoFrameCallback === 'function') {
      const frame = (_, metadata) => {
        if (!displayed(metadata.mediaTime)) wait.callback = video.requestVideoFrameCallback(frame);
      };
      wait.callback = video.requestVideoFrameCallback(frame);
    } else {
      wait.listener = () => displayed(video.currentTime);
      video.addEventListener('timeupdate', wait.listener);
    }
  }

  function presentedFrame(video, valid, onFrame) {
    if (typeof video.requestVideoFrameCallback === 'function') {
      video.requestVideoFrameCallback(() => { if (valid()) onFrame(); });
    } else {
      const progress = () => {
        if (!valid()) { video.removeEventListener('timeupdate', progress); return; }
        if (!video.paused && video.readyState >= 2) {
          video.removeEventListener('timeupdate', progress);
          onFrame();
        }
      };
      video.addEventListener('timeupdate', progress);
    }
  }

  function selectionDisplayed(player, revision) {
    if (revision !== state.liveSelectionRevision || state.mode !== 'live' || !state.wantsLive) return;
    clearSelectionWatcher(player);
    selectionWait = null;
    state.selectionPending = false;
    state.localFirstFrame = true;
    if (!state.firstLiveFrame) {
      state.firstLiveFrame = true;
      post('/diagnostic', { event: 'first_frame', mode: 'live' }).catch(console.warn);
    }
    refreshLiveCameraTabs();
    updateStatusBar();
    post('/diagnostic', { event: 'view_frame', revision, streamId: player.stream }).catch(console.warn);
  }

  const finiteMs = (value) => Number.isFinite(value) && value >= 0 ? Math.round(value) : undefined;
  function liveEdge(player) {
    const details = player.hls?.levels[player.hls.currentLevel]?.details;
    if (Number.isFinite(details?.edge)) return details.edge;
    const seekable = player.video.seekable;
    return seekable.length ? seekable.end(seekable.length - 1) : NaN;
  }
  function bufferAhead(video) {
    for (let i = 0; i < video.buffered.length; i++) {
      if (video.buffered.start(i) <= video.currentTime && video.currentTime < video.buffered.end(i))
        return video.buffered.end(i) - video.currentTime;
    }
    return 0;
  }
  function reportPlaybackFeedback(player, current, fragment, stalled, reportSnapshot) {
    const now = performance.now(), video = player.video;
    if (!current() || document.hidden || video.paused || video.seeking || state.selectionPending
        || !Number.isInteger(state.settings.viewingQuality) || player.feedbackInFlight
        || now - (player.feedbackAt ?? -Infinity) < 2000) return;
    const advancing = player.feedbackPosition != null && video.currentTime > player.feedbackPosition + 0.05;
    player.feedbackPosition = video.currentTime;
    player.feedbackAt = now;
    const edge = liveEdge(player), lag = Number.isFinite(edge) ? Math.max(0, edge - video.currentTime) : -1;
    const fresh = fragment && fragment.sequence !== player.feedbackFragment && now - fragment.at <= 5000;
    if (fresh) player.feedbackFragment = fragment.sequence;
    const throughput = fresh && fragment.bytes > 0 && fragment.loadMs > 0
      ? Math.min(1000000000, Math.round(fragment.bytes * 8000 / fragment.loadMs)) : -1;
    const sample = { event: 'playback_feedback', streamId: player.stream, revision: player.revision,
      atMs: Math.round(now), quality: state.settings.viewingQuality, stalled, advancing,
      bufferAheadMs: Math.min(3600000, Math.round(bufferAhead(video) * 1000)),
      lagMs: lag < 0 ? -1 : Math.min(3600000, Math.round(lag * 1000)), throughputBps: throughput,
      downloadPressure: Boolean(fresh && fragment.durationMs > 0 && fragment.loadMs >= fragment.durationMs) };
    player.feedbackInFlight = true;
    post('/diagnostic', sample).catch((failure) => {
      if (current() && failure.statusCode === 401) handleUnauthorized(failure);
      else console.warn('Could not report live quality feedback', failure);
    }).finally(() => { player.feedbackInFlight = false; });
    if (state.extendedDiagnostics) reportSnapshot('progress');
  }

  function clearSelectionCutover(player) {
    if (!player.cutoverListener) return;
    player.video.removeEventListener('progress', player.cutoverListener);
    player.hls?.off(window.Hls.Events.FRAG_BUFFERED, player.cutoverListener);
    player.cutoverListener = null;
  }

  function clearSelectionWatcher(player) {
    clearSelectionCutover(player);
    player.frameToken = (player.frameToken || 0) + 1;
    if (player.frameCallback != null && player.video.cancelVideoFrameCallback)
      player.video.cancelVideoFrameCallback(player.frameCallback);
    if (player.frameListener) player.video.removeEventListener('timeupdate', player.frameListener);
    player.frameCallback = null;
    player.frameListener = null;
    player.frameRevision = null;
    player.frameTargetMs = null;
  }

  function watchLiveSelection(player, cutover = false) {
    clearSelectionWatcher(player);
    const revision = player.revision;
    const targetMs = state.selectionProgramTimeMs;
    if (!Number.isFinite(targetMs)) return;
    const token = player.frameToken;
    player.frameRevision = revision;
    player.frameTargetMs = targetMs;
    const video = player.video;
    const valid = () => livePlayer === player && player.frameToken === token &&
      revision === state.liveSelectionRevision && state.mode === 'live' && state.wantsLive &&
      state.authenticated && !state.replaced && !state.selectionFailed;
    if (cutover) {
      const seekWhenBuffered = () => {
        if (!valid()) { clearSelectionCutover(player); return; }
        const fragments = player.hls?.levels[player.hls.currentLevel]?.details?.fragments || [];
        const startDate = !player.hls && typeof video.getStartDate === 'function' ? video.getStartDate() : null;
        const candidates = player.hls ? fragments.flatMap((fragment) => {
          const date = fragment.programDateTime;
          if (!Number.isFinite(date) || date + fragment.duration * 1000 <= targetMs) return [];
          return [{ start: fragment.start + Math.max(0, (targetMs - date) / 1000),
            end: fragment.start + fragment.duration }];
        }) : startDate instanceof Date && Number.isFinite(startDate.getTime())
          ? [{ start: (targetMs - startDate.getTime()) / 1000, end: Infinity }] : [];
        for (const candidate of candidates) {
          for (let i = 0; i < video.buffered.length; i++) {
            const start = Math.max(candidate.start, video.buffered.start(i));
            const end = Math.min(candidate.end, video.buffered.end(i));
            if (end - start < 0.02) continue;
            // Cut over once into downloaded new-layout media, never an unloaded live edge.
            clearSelectionCutover(player);
            if (video.currentTime < start || video.currentTime >= video.buffered.end(i))
              video.currentTime = start + 0.01;
            return;
          }
        }
      };
      player.cutoverListener = seekWhenBuffered;
      video.addEventListener('progress', seekWhenBuffered);
      player.hls?.on(window.Hls.Events.FRAG_BUFFERED, seekWhenBuffered);
      seekWhenBuffered();
    }
    const displayed = (mediaTime) => {
      if (!valid()) return true;
      // Program dates map the actual presented frame to the selected encoded fragment.
      // A playing event or an advancing composite alone does not prove the new layout was shown.
      const frameMs = presentedProgramTime(player, mediaTime);
      player.presentedTimeMs = frameMs;
      if (!Number.isFinite(frameMs) || frameMs < targetMs || video.paused || video.readyState < 2) return false;
      selectionDisplayed(player, revision);
      return true;
    };
    if (typeof video.requestVideoFrameCallback === 'function') {
      const frame = (_, metadata) => {
        if (!displayed(metadata.mediaTime)) player.frameCallback = video.requestVideoFrameCallback(frame);
      };
      player.frameCallback = video.requestVideoFrameCallback(frame);
    } else {
      const progress = () => {
        if (displayed(video.currentTime)) video.removeEventListener('timeupdate', progress);
      };
      player.frameListener = progress;
      video.addEventListener('timeupdate', progress);
    }
  }

  function currentSelectionWait() {
    return selectionWait && selectionWait.stream === state.liveStreamId &&
      selectionWait.revision === state.liveSelectionRevision && state.mode === 'live' &&
      state.authenticated && state.wantsLive && !state.replaced ? selectionWait : null;
  }

  // A retained stream can keep playing old frames. Only progress toward this view counts.
  function checkSelection(cause) {
    const wait = currentSelectionWait();
    if (!wait || wait.failed || !state.selectionPending) return;
    const now = performance.now();
    const ready = state.livePlaylist && state.selectionSegment != null && state.selectionProgramTimeMs != null;
    if (ready && !wait.ready) { wait.ready = true; wait.since = now; }
    if (!cause && document.hidden) { wait.since = now; return; }
    // Match the helper's 30 s preparation budget and the player's 10 s stall window.
    if (!cause && now - wait.since < (wait.ready ? 10000 : 30000)) return;
    const retry = ready && !wait.retried;
    post('/diagnostic', { event: 'playback_snapshot', streamId: wait.stream, revision: wait.revision,
      reason: cause ? 'fatal' : 'stall', pending: 1, recovery: retry ? 'refresh_playlist' : 'stop',
      targetMs: state.selectionProgramTimeMs ?? undefined, stallMs: Math.round(now - wait.since),
      httpStatus: cause?.response?.code, mediaCode: (pendingLivePlayer || livePlayer)?.video.error?.code
    }).catch(console.warn);
    if (retry) {
      wait.retried = true;
      wait.since = now;
      if (livePlayer) {
        clearSelectionWatcher(livePlayer);
        livePlayer.hls?.stopLoad();
      }
      // Reload only the browser player. The existing camera lease and encoder stay active.
      void startLiveMedia(true).catch((error) => {
        if (wait === currentSelectionWait()) checkSelection(error);
      });
      return;
    }
    stopLiveMedia();
    wait.failed = true;
    selectionWait = wait;
    state.selectionFailed = true;
    state.localFirstFrame = false;
    renderMain(true);
  }

  async function startLiveMedia(force = false) {
    const stage = document.querySelector('#live-panel .live-stage');
    if (!stage || state.mode !== 'live' || !state.wantsLive || state.liveFailed || state.selectionFailed || !state.livePlaylist ||
      !Number.isSafeInteger(state.selectionSegment) || !Number.isFinite(state.selectionProgramTimeMs)) return;
    const revision = state.liveSelectionRevision;
    const stream = state.liveStreamId;
    const view = state.view;
    if (!force && pendingLivePlayer?.revision === revision && pendingLivePlayer.stream === stream) return;
    if (!force && !pendingLivePlayer && livePlayer?.stream === stream) {
      if (livePlayer.switchFailure && currentSelectionWait() && state.selectionPending) {
        checkSelection(livePlayer.switchFailure);
        return;
      }
      if (livePlayer.revision !== revision) {
        livePlayer.revision = revision;
        livePlayer.view = view;

        const player = livePlayer;
        if (player.video.paused) player.video.play().catch((error) => {
          if (revision === state.liveSelectionRevision) player.fail(error);
        });
        watchLiveSelection(player, true);
      } else if (state.selectionPending && livePlayer.frameRevision !== revision) {
        // First playing can precede the selected fragment's program date at the same revision.
        watchLiveSelection(livePlayer, true);
      }
      return;
    }
    const generation = ++mediaGeneration;
    disposeLivePlayer(pendingLivePlayer);
    const video = document.createElement('video');
    video.className = 'live-video staging-video';
    video.muted = true; video.playsInline = true; video.preload = 'auto';
    video.setAttribute('aria-label', text.live);
    const player = { video, hls: null, view, stream, revision };
    pendingLivePlayer = player;
    stage.appendChild(video);
    const current = () => generation === mediaGeneration && video.isConnected && state.authenticated &&
      !state.replaced && state.mode === 'live'
      && ((pendingLivePlayer === player && revision === state.liveSelectionRevision) || livePlayer === player);
    let lastFragment = null, lastBuffered = null, recovery = null, hasPlayed = false, stallStarted = null, lastStallMs;
    let lastProgressSnapshot = -Infinity;
    const snapshot = (reason, cause, terminal = false) => {
      const now = performance.now();
      const progress = reason === 'progress';
      if (!current() || now - (progress ? lastProgressSnapshot : lastPlaybackSnapshot) < 10000
          || (!terminal && playbackSnapshotInFlight)) return;
      if (progress) lastProgressSnapshot = now; else lastPlaybackSnapshot = now;
      let bufferAheadMs = 0;
      for (let i = 0; i < video.buffered.length; i++) {
        if (video.buffered.start(i) <= video.currentTime && video.currentTime < video.buffered.end(i)) {
          bufferAheadMs = Math.round((video.buffered.end(i) - video.currentTime) * 1000);
          break;
        }
      }
      return { event: 'playback_snapshot', reason, streamId: stream, revision: player.revision,
        currentMs: Math.round(video.currentTime * 1000), bufferAheadMs, ready: video.readyState,
        playbackRatePermille: Math.round(video.playbackRate * 1000),
        seeking: video.seeking ? 1 : 0, pending: state.selectionPending && player.revision === state.liveSelectionRevision ? 1 : 0,
        watcher: player.frameRevision === player.revision ? 1 : 0,
        targetMs: Number.isFinite(player.frameTargetMs) ? Math.round(player.frameTargetMs) : undefined,
        presentedMs: finiteMs(presentedProgramTime(player, video.currentTime)),
        edgeMs: finiteMs(liveEdge(player) * 1000), lagMs: finiteMs((liveEdge(player) - video.currentTime) * 1000),
        targetLatencyMs: 2000, quality: state.settings.viewingQuality,
        requestedBitrate: state.settings.requestedBitrate, submittedBitrate: state.settings.submittedBitrate,
        initialConfiguredBitrate: state.settings.initialConfiguredBitrate,
        hidden: document.hidden ? 1 : 0,
        stallMs: stallStarted == null ? undefined : Math.round(now - stallStarted), lastStallMs,
        fragment: cause?.frag?.sn, httpStatus: cause?.response?.code, mediaCode: video.error?.code,
        lastFragment: lastFragment?.sequence, lastLoadMs: lastFragment?.loadMs,
        lastFirstByteMs: lastFragment?.firstByteMs, lastReceiveMs: lastFragment?.receiveMs,
        lastBufferedFragment: lastBuffered?.sequence, lastAppendMs: lastBuffered?.appendMs,
        lastBufferedAgeMs: lastBuffered ? Math.round(now - lastBuffered.at) : undefined,
        lastBytes: lastFragment?.bytes, lastFragmentAgeMs: lastFragment ? Math.round(now - lastFragment.at) : undefined,
        recovery: terminal ? 'stop' : recovery?.action || 'none',
        recoveryAgeMs: !terminal && recovery ? Math.round(now - recovery.at) : undefined };
    };
    const reportSnapshot = (reason, cause) => {
      const sample = snapshot(reason, cause);
      if (!sample) return;
      playbackSnapshotInFlight = true;
      post('/diagnostic', sample).catch((error) => console.warn('Could not report playback snapshot', error))
        .finally(() => { playbackSnapshotInFlight = false; });
    };
    video.addEventListener('playing', () => {
      hasPlayed = true;
      if (stallStarted != null) {
        lastStallMs = Math.round(performance.now() - stallStarted);
        stallStarted = null;
        reportSnapshot('recovered');
      }
    });
    video.addEventListener('waiting', () => {
      if (!hasPlayed) return;
      if (stallStarted == null) stallStarted = performance.now();
      reportSnapshot('stall');
    });
    const fail = (cause, category = 'play') => {
      if (!current()) return;
      console.warn('Live playback failed', category, cause);
      if (state.selectionFailed) return;
      if (player.revision !== state.liveSelectionRevision) {
        // The retained loader has stopped, but the new playlist may not yet be available.
        if (player === livePlayer && player.stream === state.liveStreamId && state.selectionPending && !player.switchFailure)
          player.switchFailure = cause || new Error(category);
        return;
      }
      if (currentSelectionWait() && state.selectionPending) {
        checkSelection(cause || new Error(category));
        return;
      }
      ++actionGeneration;
      clearInterval(state.poll); state.poll = null;
      state.liveFailed = true; state.wantsLive = false; state.status = 'error';
      post('/stop', { origin: 'playback_error', category, mediaCode: video.error?.code,
        exception: cause?.error?.name || cause?.name, hlsType: cause?.type, hlsDetails: cause?.details,
        fragment: cause?.frag?.sn, httpStatus: cause?.response?.code, clientRevision: WEB_REVISION,
        snapshot: snapshot('fatal', cause, true) }).catch(() => {});
      state.authenticated = false;
      stopLiveMedia();
      renderMain(true);
    };
    player.fail = fail;
    player.feedback = () => reportPlaybackFeedback(player, current, lastFragment, stallStarted != null, reportSnapshot);
    player.recover = () => {};

    video.onerror = () => {
      const cause = video.error;
      const switching = state.selectionPending && (currentSelectionWait() || player.revision !== state.liveSelectionRevision);
      if (player.nativeRecovery && !switching && cause?.code !== 3) {
        player.nativeRecovery(cause).then((recovered) => { if (!recovered && current()) fail(cause, 'load'); })
          .catch((error) => { console.warn('Native HLS recovery failed', error, cause); if (current()) fail(cause, 'load'); });
      } else fail(cause, cause?.code === 3 ? 'decode' : 'load');
    };
    video.addEventListener('playing', () => {
      if (!current()) return;
      disposeLivePlayer(livePlayer);
      livePlayer = player; pendingLivePlayer = null;
      video.classList.remove('staging-video');
      video.id = 'live-video';
      watchLiveSelection(player);
    }, { once: true });
    const playlist = `/media/${stream}/live-${state.selectionSegment}.m3u8`;
    try {
      if (video.canPlayType('application/vnd.apple.mpegurl') && typeof video.getStartDate === 'function') {
        let recoveryPending = false, nativeTarget = null;
        const nativeTick = () => {
          if (!current() || video.seeking || !video.seekable.length) return;
          const first = video.seekable.start(0), edge = liveEdge(player);
          const ranges = Array.from({ length: video.buffered.length }, (_, i) =>
            ({ start: video.buffered.start(i), end: video.buffered.end(i) }));
          if (nativeTarget != null && video.currentTime >= nativeTarget) {
            nativeTarget = null; player.nativeStarted = true;
          }
          if (nativeTarget == null) nativeTarget = !player.nativeStarted
            ? Math.max(first + 0.01, edge - 2)
            : BydLiveRecovery.liveTarget(video.currentTime, first, edge, state.settings.viewingQuality === 0 ? 4 : 6);
          if (nativeTarget == null) return;
          if (nativeTarget < first) nativeTarget = Math.max(first + 0.01, edge - 2);
          if (BydLiveRecovery.bufferedAt(nativeTarget, ranges)) {
            video.currentTime = nativeTarget;
            nativeTarget = null; player.nativeStarted = true;
          } else if (player.nativeStarted && !state.selectionPending && !pendingLivePlayer && !recoveryPending &&
              !ranges.some((range) => range.start <= nativeTarget && range.end > nativeTarget)) {
            // Native HLS cannot request a fragment independently. Keep the old picture until
            // a fresh browser player is ready, without releasing the server/OEM camera lease.
            recoveryPending = true;
            startLiveMedia(true).catch((failure) => { recoveryPending = false; if (current()) fail(failure); });
          }
        };
        player.recover = nativeTick;
        player.nativeRecovery = async (cause) => {
          if (!current() || recoveryPending) return true;
          recoveryPending = true;
          try {
            const content = await api(playlist, {}, true);
            const firstDate = content.match(/#EXT-X-PROGRAM-DATE-TIME:([^\r\n]+)/);
            const oldestMs = firstDate ? Date.parse(firstDate[1]) : NaN;
            const presented = presentedProgramTime(player, video.currentTime);
            if (!current()) return true;
            if (state.selectionPending && (currentSelectionWait() || player.revision !== state.liveSelectionRevision))
              return false;
            if (!Number.isFinite(oldestMs) || !Number.isFinite(presented) || presented >= oldestMs) return false;
            console.warn('Native HLS expired media; staging current playlist', cause);
            reportSnapshot('expired', cause);
            await startLiveMedia(true);
            return true;
          } finally { recoveryPending = false; }
        };
        video.addEventListener('progress', nativeTick);
        video.addEventListener('loadedmetadata', nativeTick);
        video.src = playlist;
        await video.play();
        return;
      }
      const Hls = await loadHlsLibrary();
      if (!current()) return;
      if (!Hls || !Hls.isSupported()) { fail(null, 'hls'); return; }
      let transport = null, transportRevision = null;
      let lastTransportReport = -Infinity;
      let transportReportInFlight = false;
      const activeTransport = () => {
        if (!state.extendedDiagnostics) return null;
        if (!transport || transportRevision !== state.diagnosticsRevision) {
          transportRevision = state.diagnosticsRevision;
          transport = { requests: 0, completed: 0, aborted: 0, failed: 0, receivedBytes: 0,
            completedBytes: 0, loadMs: 0, firstByteMs: 0, firstBytes: 0, lastStatus: 0,
            bufferedRecoveries: 0, missingFragments: 0 };
          lastTransportReport = -Infinity;
        }
        return transport;
      };
      const reportTransport = (reason) => {
        if (!state.extendedDiagnostics || !current() || transportReportInFlight) return;
        const sample = activeTransport();
        if (!sample ||
            performance.now() - lastTransportReport < 10000) return;
        lastTransportReport = performance.now();
        transportReportInFlight = true;
        post('/diagnostic', { event: 'playback_transport', reason, streamId: stream,
          revision: player.revision, ...sample, atMs: Math.round(lastTransportReport),
          currentMs: Math.round(video.currentTime * 1000), ready: video.readyState,
          playbackRatePermille: Math.round(video.playbackRate * 1000),
          seeking: video.seeking ? 1 : 0, pending: state.selectionPending ? 1 : 0,
          bufferEndMs: Math.round((video.buffered.length ? video.buffered.end(video.buffered.length - 1) : 0) * 1000)
        }).catch((error) => console.warn('Could not report playback transport', error))
          .finally(() => { transportReportInFlight = false; });
      };
      const hls = new Hls({ liveSyncDuration: 2, liveSyncOnStallIncrease: 0,
        maxLiveSyncPlaybackRate: 1.5, maxBufferLength: 3,
        xhrSetup: (xhr, url) => {
          xhr.setRequestHeader(REVISION_HEADER, String(WEB_REVISION));
          if (!state.extendedDiagnostics || !new URL(url, location.href).pathname.match(/\/segment\/\d+\.m4s$/)) return;
          const sample = activeTransport();
          sample.requests++;
          const started = performance.now();
          let bytes = 0, completed = false, aborted = false, first = false;
          xhr.addEventListener('progress', (event) => { if (activeTransport() === sample) bytes = event.loaded; });
          xhr.addEventListener('readystatechange', () => {
            if (activeTransport() !== sample) return;
            if (xhr.readyState === 2 && !first) {
              first = true; sample.firstBytes++;
              sample.firstByteMs += Math.round(performance.now() - started);
            }
          });
          xhr.addEventListener('load', () => { completed = xhr.status >= 200 && xhr.status < 300; });
          xhr.addEventListener('abort', () => { aborted = true; });
          xhr.addEventListener('loadend', () => {
            if (activeTransport() !== sample) return;
            if (completed) bytes = Math.max(bytes, xhr.response?.byteLength || 0);
            sample.receivedBytes += bytes;
            sample.loadMs += Math.round(performance.now() - started);
            sample.lastStatus = xhr.status;
            if (completed) { sample.completed++; sample.completedBytes += bytes; }
            else if (aborted) sample.aborted++;
            else sample.failed++;
            reportTransport(video.readyState < 3 || video.seeking ? 'stall' : 'progress');
          });
        } });
      player.hls = hls;
      hls.on(Hls.Events.FRAG_LOADED, (_, data) => {
        if (!current() || data.frag.type !== 'main' || !Number.isSafeInteger(data.frag.sn)) return;
        const stats = data.part?.stats || data.frag.stats;
        const loading = stats.loading;
        lastFragment = { sequence: data.frag.sn, durationMs: Math.round(data.frag.duration * 1000), loadMs: Math.round(loading.end - loading.start),
          firstByteMs: Math.round(loading.first - loading.start),
          receiveMs: Math.round(loading.end - loading.first),
          bytes: Number.isSafeInteger(stats.loaded) && stats.loaded >= 0 ? stats.loaded : undefined,
          at: performance.now() };
      });
      hls.on(Hls.Events.FRAG_BUFFERED, (_, data) => {
        if (!current() || data.frag.type !== 'main' || !Number.isSafeInteger(data.frag.sn)) return;
        const stats = data.part?.stats || data.frag.stats;
        lastBuffered = { sequence: data.frag.sn,
          appendMs: Math.round(stats.buffering.end - stats.loading.end), at: performance.now() };
      });
      {
        player.recover = BydLiveRecovery.install(hls, Hls, (kind, detail) => {
          recovery = { action: kind === 'missing' ? detail.action : 'buffered_seek', at: performance.now() };
          const sample = activeTransport();
          if (!sample) return;
          if (kind === 'missing') {
            sample.missingFragments++;
            sample.lastMissingSequence = detail.sequence;
          } else {
            sample.bufferedRecoveries++;
            sample.recoveryFromMs = detail.fromMs;
            sample.recoveryTargetMs = detail.targetMs;
          }
          reportTransport('recovery');
        }, () => state.settings.viewingQuality === 0 ? 4 : 6);
      }
      hls.on(Hls.Events.MANIFEST_PARSED, () => {
        if (current()) video.play().catch((error) => fail(error));
      });
      hls.on(Hls.Events.ERROR, (_, data) => {
        if (data.fatal) { fail(data, 'hls'); return; }
        if (data.response?.code === 404) reportSnapshot('http404', data);
        if (data.details === Hls.ErrorDetails.BUFFER_STALLED_ERROR) {
          reportTransport('stall');
          if (hasPlayed) reportSnapshot('stall', data);
        }
      });
      {
        video.addEventListener('waiting', () => reportTransport('stall'));
        video.addEventListener('playing', () => reportTransport('playing'));
        reportTransport('start');
      }
      hls.loadSource(playlist);
      hls.attachMedia(video);
    } catch (failure) {
      // A native load error also rejects play(); keep it on the same recovery path.
      if (!current()) return;
      if (player.nativeRecovery && video.error) {
        console.warn('Native HLS play rejected after media error', failure, video.error);
        video.onerror();
      } else fail(failure);
    }
  }

  function stopLiveMedia() {
    selectionWait = null;
    clearMirrorWait();
    mediaGeneration++;
    disposeLivePlayer(pendingLivePlayer); pendingLivePlayer = null;
    disposeLivePlayer(livePlayer); livePlayer = null;
    state.selectionPending = false;
    state.selectionFailed = false;
    state.selectionSegment = null;
    state.selectionProgramTimeMs = null;
  }

  function handleUnauthorized(failure) {
    applyBatterySnapshot(null);
    actionGeneration++;
    stopLiveMedia();
    const video = document.getElementById('archive-video');
    if (video) { video.pause(); video.removeAttribute('src'); video.load(); }
    clearInterval(state.poll);
    state.poll = null;
    state.replaced = failure.body?.status === 'replaced';
    state.status = state.replaced ? 'replaced' : 'ended';
    state.wantsLive = false;
    state.liveRequest = null;
    state.liveStreamId = null;
    state.livePlaylist = null;
    state.selectedRecord = null;
    state.mainKey = '';
    updateStatusBar();
    renderMain(true);
  }

  async function pollStatus() {
    updateBattery();
    if (!state.authenticated || state.replaced || statusPollInFlight) return;
    statusPollInFlight = true;
    const requestedAt = Date.now();
    lastStatusPoll = requestedAt;
    const action = actionGeneration;
    const modeWrite = modeWriteGeneration;
    const request = ++statusRequestGeneration;
    try {
      const previous = state.status;
      const data = await api('/status');
      if (action !== actionGeneration || !state.authenticated || modeWrite !== modeWriteGeneration || request !== statusRequestGeneration) return;
      state.extendedDiagnostics = data.extendedDiagnostics === true;
      state.diagnosticsRevision = data.diagnosticsRevision;
      if (data.status === 'replaced') {
        handleUnauthorized({ body: { status: 'replaced' } });
        return;
      }
      const selectionRevision = data.selectionRevision;
      const currentSelectionSnapshot = Number.isSafeInteger(selectionRevision)
        && selectionRevision >= state.liveSelectionRevision;
      const interiorCameras = normalizeInteriorCameraMask(data.interiorCameras);
      if (interiorCameras !== null && interiorCameras !== state.interiorCameras) {
        state.interiorCameras = interiorCameras;
        if (!liveCameras().includes(state.view)) state.view = 'composition';
        if (currentSelectionSnapshot && data.mode === 'live' && liveCameras().includes(data.view)) state.view = data.view;
        if (state.mode === 'live' && state.wantsLive && currentSelectionSnapshot && data.mode !== 'archive') {
          await startLive(state.view);
          return;
        }
        if (state.mode === 'live') refreshLiveCameraTabs();
      }
      if (!state.modePending) applyModeSnapshot(data.modes);
      if (!state.settingPending.size) applySettingsSnapshot(data.settings);
      watchMirrorFrame();
      updateModePanel();
      if (!['ready', 'preparing', 'connected', 'low_battery', 'error', 'ended'].includes(data.status)) {
        applyBatterySnapshot(null);
        console.warn('Unexpected camera viewer status', data.status);
        return;
      }
      applyBatterySnapshot(data.battery, requestedAt);
      if (currentSelectionSnapshot && reconcileViewerMode(data)) {
        state.liveSelectionRevision = selectionRevision;
      }
      if (state.mode === 'live' && state.wantsLive) {
        if (!Number.isSafeInteger(selectionRevision) || selectionRevision < state.liveSelectionRevision) return;
        if (selectionRevision > state.liveSelectionRevision) state.liveSelectionRevision = selectionRevision;
        state.liveRequest = typeof data.request === 'string' && /^[0-9a-f-]{36}$/.test(data.request)
          ? data.request : null;
        if (liveCameras().includes(data.view)) state.view = data.view;
        if (data.streamId && !/^[0-9a-f-]{36}$/.test(data.streamId)) {
          console.warn('Camera viewer returned an invalid live stream identity');
        }
        const streamId = typeof data.streamId === 'string' && /^[0-9a-f-]{36}$/.test(data.streamId)
          ? data.streamId : null;
        if (streamId !== state.liveStreamId) {
          stopLiveMedia();
          state.selectionPending = true;
          state.liveStreamId = streamId;
          state.livePlaylist = null;
          state.firstLiveFrame = false;
          state.localFirstFrame = false;
          state.mainKey = '';
        }
        const playlist = streamId && data.playlist === `/media/${streamId}/live.m3u8`
          ? data.playlist : null;
        if (playlist !== state.livePlaylist) state.mainKey = '';
        state.livePlaylist = playlist;
        state.selectionSegment = Number.isSafeInteger(data.selectionSegment) && data.selectionSegment >= 0
          ? data.selectionSegment : null;
        state.selectionProgramTimeMs = Number.isSafeInteger(data.selectionProgramTimeMs) && data.selectionProgramTimeMs >= 0
          ? data.selectionProgramTimeMs : null;
        if (!livePlayer || livePlayer.stream !== streamId || livePlayer.view !== state.view ||
            livePlayer.revision !== selectionRevision)
          state.selectionPending = true;
        state.selectionFailed = data.selectionFailed === true || currentSelectionWait()?.failed === true;
        if (state.selectionFailed) state.selectionPending = false;
        // Status can confirm a retained selection even if the /live response was lost.
        if (streamId && state.firstLiveFrame && state.selectionPending && !currentSelectionWait())
          selectionWait = { stream: streamId, revision: selectionRevision, since: performance.now() };
        if (livePlayer && (state.selectionFailed || state.selectionPending &&
            (!Number.isFinite(state.selectionProgramTimeMs) || state.selectionSegment == null)))
          clearSelectionWatcher(livePlayer);
        if (data.status === 'connected' && !state.livePlaylist) data.status = 'preparing';
      }
      if (state.mode === 'archive' && currentSelectionSnapshot && data.streamId !== state.liveStreamId) {
        stopLiveMedia();
        state.liveStreamId = null;
        state.livePlaylist = null;
      }
      state.status = data.status;
      if (state.status === 'ready' && state.wantsLive) state.status = previous === 'connected' ? 'connected' : 'preparing';
      state.missingCharge = Number(data.missingCharge) || 0;
      if (['error', 'ended'].includes(state.status)) state.wantsLive = false;
      if (state.status === 'ready' && !state.wantsLive) state.liveFailed = false;
      if (state.status !== previous) state.mainKey = '';
      updateStatusBar();
      renderMain();
      if (state.mode === 'archive' && !state.archiveLoaded && !state.archiveLoading) await loadArchive();
    } catch (failure) {
      if (action !== actionGeneration || !state.authenticated || modeWrite !== modeWriteGeneration || request !== statusRequestGeneration) return;
      applyBatterySnapshot(null);
      if (failure.statusCode === 401) handleUnauthorized(failure);
      else console.warn('Camera viewer status poll failed', failure);
    } finally {
      statusPollInFlight = false;
      if (refreshAfterPoll) {
        refreshAfterPoll = false;
        if (!state.settingPending.size) void pollStatus();
      }
    }
  }

  async function endSession() {
    applyBatterySnapshot(null);
    const action = ++actionGeneration;
    clearInterval(state.poll);
    state.poll = null;
    stopLiveMedia();
    await closeArchivePlayer();
    if (action !== actionGeneration) return;
    try { await post('/stop', { origin: 'manual' }); }
    catch (failure) { console.warn('Could not stop camera viewer session', failure); }
    if (action !== actionGeneration) return;
    state.authenticated = false;
    state.replaced = false;
    state.status = 'ended';
    state.wantsLive = false;
    state.mode = 'live';
    state.liveRequest = null;
    state.liveStreamId = null;
    state.liveSelectionRevision = 0;
    state.livePlaylist = null;
    state.archiveLoaded = false;
    state.recordings = [];
    state.selectedDay = null;
    state.month = null;
    state.firstLiveFrame = false;
    state.localFirstFrame = false;
    resetModes();
    renderLogin(text.ended);
  }

  async function signIn() {
    ++actionGeneration;
    clearInterval(state.poll);
    state.poll = null;
    state.authenticated = false;
    resetModes();
    state.archiveLoaded = false;
    state.recordings = [];
    state.selectedRecord = null;
    renderLogin();
  }

  function loginError(failure) {
    const status = failure.body?.status;
    if (status === 'unauthorized') return text.invalidPassword;
    if (status === 'busy') return text.busy;
    if (status === 'retry') return text.retryLater;
    return text.error;
  }

  async function submitLogin(form) {
    const password = document.getElementById('password');
    const secret = password?.value || '';
    if (password) password.value = '';
    const button = form.querySelector('button[type="submit"]');
    button.disabled = true;
    const error = document.getElementById('login-error');
    if (error) error.textContent = '';
    try {
      const result = await post('/session', { password: secret });
      if (result.status !== 'ready') throw Object.assign(new Error(result.status || 'session unavailable'), { body: result });
      resetModes();
      state.authenticated = true;
      state.replaced = false;
      state.archiveLoaded = false;
      state.recordings = [];
      state.selectedRecord = null;
      state.mode = 'live';
      state.status = 'ready';
      state.wantsLive = false;
      state.liveFailed = false;
      state.liveRequest = null;
      state.liveStreamId = null;
      state.liveSelectionRevision = 0;
      state.livePlaylist = null;
      state.firstLiveFrame = false;
      state.localFirstFrame = false;
      state.interiorCameras = 0;
      try {
        const current = await api('/status');
        state.interiorCameras = normalizeInteriorCameraMask(current.interiorCameras) ?? 0;
        applySettingsSnapshot(current.settings);
        if (!Number.isInteger(state.settings.initialView)) throw new Error('initial_view_unavailable');
        state.view = ['combined', 'composition', 'interior'][state.settings.initialView];
        if (Number.isSafeInteger(current.selectionRevision) && current.selectionRevision >= 0)
          state.liveSelectionRevision = current.selectionRevision;
      } catch (failure) {
        if (failure.statusCode === 401 || contractBlocked) {
          state.authenticated = false;
          throw failure;
        }
        throw failure;
      }

      renderShell();
      if (preferredMode() === 'archive') await openArchive();
      else await startLive();
      if (state.authenticated && !state.replaced) await pollStatus();
      if (state.authenticated && !state.replaced) state.poll = setInterval(() => {
        if (state.selectionPending || Date.now() - lastStatusPoll >= 2000) pollStatus();
        checkSelection();
        const player = pendingLivePlayer || livePlayer;
        player?.recover?.();
        player?.feedback?.();
      }, 500);
    } catch (failure) {
      console.warn('Camera viewer sign-in failed', failure);
      const message = loginError(failure);
      if (error) error.textContent = message;
      else renderLogin(message);
    } finally {
      if (button.isConnected) button.disabled = false;
    }
  }

  app.addEventListener('submit', (event) => {
    if (event.target.id !== 'login-form') return;
    event.preventDefault();
    submitLogin(event.target);
  });

  app.addEventListener('click', async (event) => {
    const setting = event.target.closest('button[data-setting="recordingSensitivity"],button[data-setting="recordingMode"]');
    if (setting && !setting.disabled) {
      await changeSetting(setting.dataset.setting, Number(setting.dataset.value));
      return;
    }
    const button = event.target.closest('button[data-action]');
    if (!button || button.disabled) return;
    const action = button.dataset.action;
    if (action === 'tab') {
      if (button.dataset.mode === 'archive') await openArchive();
      else {
        const action = ++actionGeneration;
        const wasArchive = state.mode === 'archive';
        if (!await closeArchivePlayer({ leave: wasArchive }) || action !== actionGeneration) return;
        if (state.replaced) return;
        state.mode = 'live';
        rememberMode('live');
        await startLive(state.view);
      }
      document.querySelectorAll('.nav [data-action="tab"]').forEach((tab) => tab.setAttribute('aria-pressed', String(tab.dataset.mode === state.mode)));
      return;
    }
    if (action === 'end') { await endSession(); return; }
    if (action === 'start-live') { await startLive(); return; }
    if (action === 'signin-again') { await signIn(); return; }
    if (action === 'retry-archive') { state.archiveLoaded = false; await loadArchive(); return; }
    if (action === 'camera') {
      if (state.mode === 'archive') {
        const record = state.recordings.find((item) => item.id === state.selectedRecord);
        if (!record || !recordingOrder(record) && button.dataset.view !== 'composition') return;
        state.archiveView = button.dataset.view;
        document.querySelectorAll('.archive-player .camera-tabs button').forEach((tab) => tab.setAttribute('aria-pressed', String(tab.dataset.view === state.archiveView)));
        applyArchiveCrop();
      } else await selectLiveView(button.dataset.view);
      return;
    }
    if (action === 'record') { await openRecording(button.dataset.id); return; }
    if (action === 'date') {
      ++actionGeneration;
      if (!await closeArchivePlayer()) return;
      state.selectedDay = button.dataset.day;
      state.month = state.selectedDay.slice(0, 7);
      state.mainKey = '';
      renderMain(true);
      return;
    }
    if (action === 'month') {
      ++actionGeneration;
      if (!await closeArchivePlayer()) return;
      state.month = addMonth(state.month, Number(button.dataset.delta));
      state.selectedDay = `${state.month}-01`;
      state.mainKey = '';
      renderMain(true);
      return;
    }
    if (action === 'back') {
      ++actionGeneration;
      if (!await closeArchivePlayer()) return;
      state.mainKey = '';
      renderMain(true);
      return;
    }
    if (action === 'play') {
      const video = document.getElementById('archive-video');
      if (video?.paused) video.play().catch(() => {}); else video?.pause();
      updateArchiveControls();
      return;
    }
    if (action === 'restart') {
      const video = document.getElementById('archive-video');
      if (video) video.currentTime = 0;
      updateArchiveControls();
      return;
    }
    if (action === 'previous' || action === 'next') {
      const list = dayRecordings(state.selectedDay || '');
      const index = list.findIndex((record) => record.id === state.selectedRecord);
      const next = list[index + (action === 'next' ? 1 : -1)];
      if (next) await openRecording(next.id);
      return;
    }
    if (action === 'fullscreen') { await toggleFullscreen(); return; }
  });

  app.addEventListener('input', (event) => {
    if (event.target.id !== 'seek') return;
    state.seeking = true;
    const video = document.getElementById('archive-video');
    if (!video) return;
    const value = Number(event.target.value);
    if (Number.isFinite(value)) video.currentTime = value;
    updateArchiveControls();
  });
  app.addEventListener('change', async (event) => {
    if (event.target.matches('select[data-setting]')) {
      await changeSetting(event.target.dataset.setting, Number(event.target.value)); return;
    }
    if (event.target.matches('input[data-mode]')) { await changeMode(event.target); return; }
    if (event.target.matches('input[data-setting="mirrorCabin"]')) {
      await changeSetting(event.target.dataset.setting, event.target.checked);
      return;
    }
    if (event.target.id === 'seek') { state.seeking = false; updateArchiveControls(); return; }
    if (event.target.id === 'playback-speed') {
      const video = document.getElementById('archive-video');
      if (video) video.playbackRate = Number(event.target.value) || 1;
    }
  });
  app.addEventListener('timeupdate', (event) => { if (event.target.id === 'archive-video') updateArchiveControls(); }, true);
  app.addEventListener('durationchange', (event) => { if (event.target.id === 'archive-video') updateArchiveControls(); }, true);
  app.addEventListener('seeked', (event) => { if (event.target.id === 'archive-video') updateArchiveControls(); }, true);
  app.addEventListener('play', (event) => { if (event.target.id === 'archive-video') updateArchiveControls(); }, true);
  app.addEventListener('pause', (event) => { if (event.target.id === 'archive-video') updateArchiveControls(); }, true);
  app.addEventListener('error', (event) => {
    if (event.target.id === 'archive-video' && state.selectedRecord
      && event.target.getAttribute('src') === `/archive/video/${state.archiveRevision}/${state.selectedRecord}`) {
      console.warn('Archive video playback failed', event.target.error || event);
      state.playerError = true;
      const note = document.getElementById('archive-error');
      if (note) note.textContent = text.archiveError;
    }
    if (event.target instanceof HTMLImageElement && event.target.closest('.poster')) event.target.hidden = true;
  }, true);
  app.addEventListener('loadedmetadata', (event) => {
    if (event.target.id !== 'archive-video') return;
    applyArchiveCrop();
    updateArchiveControls();
    reportArchiveFrame(event.target);
  }, true);
  document.addEventListener('fullscreenchange', () => {
    if (!document.fullscreenElement) app.classList.remove('is-expanded');
    applyArchiveCrop();
    updateFullscreenButton();
  });
  window.addEventListener('resize', applyArchiveCrop);
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) updateBattery();
  });
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && app.classList.contains('is-expanded') && !document.fullscreenElement) {
      app.classList.remove('is-expanded');
      updateFullscreenButton();
    }
  });
  window.addEventListener('pagehide', () => {
    clearInterval(state.poll);
    disconnectArchiveResizeObserver();
    stopLiveMedia();
    if (state.authenticated && navigator.sendBeacon) navigator.sendBeacon('/stop', new Blob(['{"origin":"pagehide"}'], { type: 'application/json' }));
  });

  if (checkRevision(bootstrap.webRevision)) {
    renderLogin();
    const video = document.createElement('video');
    if (!(video.canPlayType('application/vnd.apple.mpegurl') && typeof video.getStartDate === 'function')) {
      loadHlsLibrary().catch((failure) => console.warn('HLS preloading failed; playback can retry', failure));
    }
  }
})();
