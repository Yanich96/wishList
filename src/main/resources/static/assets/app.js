'use strict';

const app = document.querySelector('#app');
const modal = document.querySelector('#modal');
const markets = {
    OZON: 'Ozon',
    WILDBERRIES: 'Wildberries',
    YANDEX_MARKET: 'Яндекс Маркет',
    ALIEXPRESS: 'AliExpress',
    OTHER: 'Другие магазины',
};
const state = {
    session: null,
    challenge: null,
    routeVersion: 0,
    tab: 'all',
    contents: null,
    list: null,
    bookings: [],
    filter: null,
    publicBaseUrl: '',
};
const errors = {
    INTERNAL_ERROR: 'Не удалось обработать запрос. Попробуйте позже.',
    VALIDATION: 'Проверьте поля: даты, цену и формат ссылки. Ссылки должны начинаться с https://.',
    EXPIRATION_BEFORE_OCCASION:
        'Срок доступности должен быть позже даты праздника. Можно оставить его пустым для бессрочного списка.',
    INVALID_REQUEST: 'Не удалось прочитать данные. Проверьте заполненные поля.',
    UNAUTHENTICATED: 'Войдите через Telegram, чтобы продолжить.',
    ACCESS_DENIED: 'Сессия устарела или нет доступа. Обновите страницу и повторите действие.',
    FORBIDDEN: 'Это действие недоступно. Владелец не может бронировать подарки в своём списке.',
    NOT_FOUND: 'Список, подарок или приглашение не найдено.',
    EXPIRED: 'Срок действия списка, кода или приглашения закончился.',
    ARCHIVED: 'Список находится в архиве. Его можно только просматривать.',
    RESERVATION_LIMIT: 'На один список можно забронировать не больше трёх подарков.',
    ALREADY_RESERVED: 'Этот подарок уже выбрали. Обновите список.',
    OWNER_LIMIT: 'У списка уже два владельца.',
    INVALID_CODE: 'Код не подошёл. Проверьте цифры из сообщения бота.',
    ATTEMPTS_EXHAUSTED: 'Попытки ввода закончились. Начните вход заново.',
    RATE_LIMITED: 'Слишком много запросов. Подождите минуту и повторите.',
    TELEGRAM_NOT_CONFIGURED: 'Вход через Telegram пока не настроен на сервере.',
    DELIVERY_FAILED: 'Не удалось отправить сообщение в Telegram. Попробуйте позже.',
    LOGIN_TAKEN:
        'Этот логин уже занят. Для входа в свой аккаунт укажите привязанный Telegram username. Если username изменился или привязка не восстановлена, отправьте боту /start и повторите вход.',
    LOGIN_MISMATCH: 'Этот Telegram уже зарегистрирован с другим логином. Введите свой прежний логин.',
    SESSION_MISMATCH: 'Откройте код в том браузере, в котором начали вход.',
    NOT_LINKED: 'Сначала откройте Telegram по ссылке и нажмите Start / Запустить.',
    TELEGRAM_IDENTITY_MISMATCH:
        'Запустите бота из того аккаунта Telegram, username которого указали при входе.',
    ALREADY_USED: 'Приглашение или код уже использованы. Запросите новую ссылку или начните вход заново.',
    OWN_LIST: 'Вы владелец этого списка и не можете бронировать в нём подарки.',
    RESERVED_ITEM: 'Этот подарок уже забронирован, поэтому удалить его нельзя.',
    NOT_FRIEND: 'Сначала примите приглашение в друзья.',
    SELF_INVITATION: 'Нельзя принять собственное приглашение. Отправьте его другому человеку.',
};

function escapeHtml(value) {
    return String(value ?? '').replace(
        /[&<>"']/g,
        (char) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[char],
    );
}
const e = escapeHtml;
const money = (value) =>
    value == null
        ? 'Цена не указана'
        : new Intl.NumberFormat('ru-RU', {
              style: 'currency',
              currency: 'RUB',
              maximumFractionDigits: 2,
          }).format(value);
const date = (value) =>
    value
        ? new Intl.DateTimeFormat('ru-RU', {
              day: 'numeric',
              month: 'long',
              year: 'numeric',
              timeZone: 'UTC',
          }).format(new Date(value + 'T00:00:00Z'))
        : 'Без даты';
const action = (name, label, extra = '', style = '') =>
    /* HTML */ `<button type="button" data-action="${name}" ${extra} class="${style}">${label}</button>`;

function notify(message, error = false) {
    const notice = document.querySelector('#notice');
    notice.textContent = message;
    notice.dataset.error = String(error);
    notice.hidden = false;
    clearTimeout(notify.timer);
    notify.timer = setTimeout(
        () => {
            notice.hidden = true;
        },
        error ? 11000 : 6000,
    );
}

async function api(path, method = 'GET', body) {
    const headers = { Accept: 'application/json' };
    if (method !== 'GET' && state.session) {
        headers[state.session.csrfHeader] = state.session.csrfToken;
    }
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    let response;
    try {
        response = await fetch('/api' + path, {
            method,
            headers,
            credentials: 'same-origin',
            body: body === undefined ? undefined : JSON.stringify(body),
        });
    } catch (_) {
        throw new Error('Нет соединения с сервером. Проверьте подключение и повторите.');
    }
    const text = await response.text();
    let data;
    try {
        data = text ? JSON.parse(text) : null;
    } catch (_) {
        data = null;
    }
    if (!response.ok) {
        const code = data?.code || String(response.status);
        const requestId = data?.requestId || response.headers.get('X-Request-ID');
        const description = errors[code] || `Не удалось выполнить действие (${code}).`;
        const error = new Error(
            response.status >= 500 && requestId ? `${description} Код обращения: ${requestId}` : description,
        );
        error.code = code;
        throw error;
    }
    return data;
}

async function refreshSession() {
    const [session, site] = await Promise.all([api('/session'), api('/public/site')]);
    state.session = session;
    state.publicBaseUrl = site.baseUrl;
    state.telegramBotUrl = site.telegramBotUrl;
    const user = state.session.user;
    document.querySelector('#navigation').innerHTML = user
        ? /* HTML */ `<a href="#home">Мои вишлисты</a><a href="#friends">Друзья</a
              ><span class="meta">${e(user.login)}</span>${action('logout', 'Выйти', '', 'text-button')}`
        : '<span class="meta">Дарить — просто</span><a class="button secondary" href="#login">Войти / создать список</a>';
}

function showModal(title, html) {
    document.querySelector('#modal-title').textContent = title;
    document.querySelector('#modal-body').innerHTML = html;
    updateExpirationBounds(document.querySelector('#create-list-form, #expiration-form'));
    if (!modal.open) modal.showModal();
}

function empty(title, description) {
    return /* HTML */ `<div class="empty">
        <span class="flower" aria-hidden="true">✳</span>
        <h2>${e(title)}</h2>
        <p>${e(description)}</p>
    </div>`;
}

function hero(title, subtitle, note = true) {
    return /* HTML */ `<section class="hero">
        <div>
            <div class="eyebrow">Место для ваших маленьких мечт</div>
            <h1>${title}</h1>
            <p class="subtitle">${e(subtitle)}</p>
        </div>
        ${note
            ? '<aside class="hero-note"><span class="flower" aria-hidden="true">✳</span><p>Лучший подарок —<br>тот, о котором<br>давно мечталось.</p><small>Оставьте близким маленькую подсказку</small></aside>'
            : ''}
    </section>`;
}

function pager(page, route) {
    if (page.total <= page.size) return '';
    return /* HTML */ `<div class="pager">
        ${page.page > 0
            ? /* HTML */ `<a class="button secondary" href="#${route}/${page.page - 1}">← Назад</a>`
            : ''}<span class="meta">${page.page + 1} / ${Math.ceil(page.total / page.size)}</span
        >${(page.page + 1) * page.size < page.total
            ? /* HTML */ `<a class="button secondary" href="#${route}/${page.page + 1}">Дальше →</a>`
            : ''}
    </div>`;
}

function listCard(list, href, index) {
    return /* HTML */ `<a class="card list-card" href="${e(href)}">
        <span class="list-symbol" aria-hidden="true">${['✳', '✧', '♡'][index % 3]}</span>${list.state ===
        'ARCHIVED'
            ? '<span class="badge">В архиве</span>'
            : ''}
        <h3>${e(list.title)}</h3>
        <div class="meta">
            ${list.occasionDate ? date(list.occasionDate) : 'Для особенного повода'}<br />${list.expiresOn
                ? 'Доступен до ' + date(list.expiresOn)
                : 'Желания без срока действия'}
        </div>
    </a>`;
}

async function home(pageNumber, version) {
    if (!state.session.authenticated) return login();
    const page = await api('/lists?page=' + pageNumber + '&size=12');
    if (version !== state.routeVersion) return;
    app.innerHTML =
        hero(
            'Желания, которые<br><em>сближают.</em>',
            'Собирайте идеи подарков, делитесь с близкими и оставляйте место для приятных сюрпризов.',
        ) +
        /* HTML */ `<div class="section-heading">
            <h2>Мои вишлисты <span class="meta">${page.total}</span></h2>
            <div class="actions">
                ${action('share-profile', 'Поделиться всеми', '', 'secondary')}${action(
                    'create-list',
                    '+ Новый вишлист',
                )}
            </div>
        </div>` +
        (page.items.length
            ? /* HTML */ `<div class="grid">
                  ${page.items.map((list, i) => listCard(list, '#owner/' + list.id, i)).join('')}
              </div>`
            : empty('С чего начнётся ваша мечта?', 'Создайте первый вишлист — к празднику или просто так.')) +
        pager(page, 'home');
}

function login() {
    app.innerHTML = /* HTML */ `<section class="login-layout">
        <div>
            <div class="eyebrow">Тёплые желания · вход</div>
            <h1>Пусть подарки<br /><em>радуют.</em></h1>
            <p class="subtitle">
                Ваши желания — в одном месте. Для дня рождения, нового года и всех маленьких поводов.
            </p>
            <p class="meta">
                Чтобы выбрать подарок близкому, регистрация не нужна.<br />Чтобы создать свой список — войдите
                через Telegram.
            </p>
        </div>
        <div class="card">
            <h2>Добро пожаловать</h2>
            <p class="muted">Без пароля. Код придёт в личный чат с ботом.</p>
            ${state.telegramBotUrl ? `<p><a class="button secondary" href="${e(state.telegramBotUrl)}" target="_blank" rel="noopener noreferrer">Зарегистрироваться в Telegram</a></p><p class="help">Бот предложит придумать логин. Затем с этим логином и вашим @username можно войти здесь.</p>` : ''}
            <form id="login-form">
                <label for="login">Логин в Wishlist</label
                ><input
                    id="login"
                    name="login"
                    required
                    minlength="3"
                    maxlength="40"
                    pattern="[A-Za-z](?:[A-Za-z0-9_.]|-){2,39}"
                    autocomplete="username"
                    placeholder="Например, vanga"
                />
                <p class="help">3–40 символов. Латинские буквы, цифры, точка, дефис и _. Начните с буквы.</p>
                <label for="telegram">Ваш username в Telegram</label
                ><input
                    id="telegram"
                    name="telegramHint"
                    required
                    pattern="@?[A-Za-z0-9_]{3,32}"
                    maxlength="33"
                    placeholder="@username"
                    autocomplete="off"
                    autocapitalize="none"
                    spellcheck="false"
                    aria-describedby="telegram-help"
                />
                <p id="telegram-help" class="help">
                    Например, @username. Можно без @: username — это тот же аккаунт.
                </p>
                <div class="actions">
                    <button type="submit">Получить код в Telegram →</button>
                </div>
            </form>
            <p id="login-error" role="alert" class="banner" hidden></p>
            <div id="code-step" hidden></div>
        </div>
    </section>`;
    if (state.challenge) renderCodeStep();
}

function renderCodeStep() {
    document.querySelector('#login-form').hidden = true;
    const step = document.querySelector('#code-step');
    step.hidden = false;
    step.innerHTML = /* HTML */ `<p>
            ${state.challenge.codeSent
                ? 'Код отправлен в ваш Telegram. Введите его ниже.'
                : 'При первом входе откройте бота, нажмите <strong>Start / Запустить</strong> и вернитесь сюда с кодом. При следующих входах код придёт сразу после заполнения формы.'}
        </p>
        <a class="button" href="${e(state.challenge.botStartUrl)}" target="_blank" rel="noopener noreferrer"
            >Открыть Telegram ↗</a
        >
        <form id="verify-form">
            <label for="code">Код из сообщения</label
            ><input
                id="code"
                name="code"
                required
                inputmode="numeric"
                pattern="[0-9]{6}"
                maxlength="6"
                autocomplete="one-time-code"
                placeholder="000000"
            />
            <p class="help">Код действует 5 минут. Введите его в этом браузере.</p>
            <div class="actions">
                <button type="submit">Войти</button>${action(
                    'resend',
                    'Отправить ещё раз',
                    '',
                    'secondary',
                )}${action('restart-login', 'Начать заново', '', 'text-button')}
            </div>
        </form>`;
}

async function profile(token, pageNumber, version) {
    const page = await api(
        '/public/profiles/' + encodeURIComponent(token) + '?page=' + pageNumber + '&size=12',
    );
    if (version !== state.routeVersion) return;
    app.innerHTML =
        hero(
            'Поводы для<br><em>маленького счастья.</em>',
            'Выберите вишлист и найдите подарок, который точно порадует. Для бронирования достаточно вашего имени.',
        ) +
        '<div class="section-heading"><h2>Вишлисты</h2></div>' +
        (page.items.length
            ? /* HTML */ `<div class="grid">
                  ${page.items
                      .map((entry, i) => listCard(entry.list, '#list/' + entry.shareToken, i))
                      .join('')}
              </div>`
            : empty(
                  'Пока нет активных списков',
                  'Загляните сюда позже: новые списки появятся по этой же ссылке.',
              )) +
        pager(page, 'profile/' + token);
}

async function listPage(owner, id, version) {
    if (owner && !state.session.authenticated) return login();
    const base = owner ? '/lists/' : '/public/lists/';
    const [list, contents] = await Promise.all([api(base + id), api(base + id + '/items')]);
    let bookings;
    if (owner) bookings = await api('/lists/' + id + '/reservations');
    else {
        try {
            bookings = await api('/guest/reservations/' + id);
        } catch (error) {
            if (['FORBIDDEN', 'VALIDATION', 'NOT_FOUND', 'UNAUTHENTICATED'].includes(error.code))
                bookings = [];
            else throw error;
        }
    }
    if (version !== state.routeVersion) return;
    state.list = { ...list, owner, key: id };
    state.contents = contents;
    state.bookings = bookings;
    state.tab = 'all';
    state.filter = { min: '', max: '', includeUnpriced: true };
    const archived = list.state === 'ARCHIVED';
    app.innerHTML =
        /* HTML */ `<a class="breadcrumb" href="#home">← ${owner ? 'Все мои вишлисты' : 'Создать свой вишлист'}</a><section><div class="eyebrow">${owner ? 'Мой вишлист' : 'Вишлист для близких'}</div><h1>${e(list.title)}</h1><p class="subtitle">${list.occasionDate ? date(list.occasionDate) + ' · ' : ''}${list.expiresOn ? 'Доступен до ' + date(list.expiresOn) : 'Без срока действия'}${owner ? ' · Владельцев: ' + list.owners.length + ' из 2' : ''}</p><div class="actions">${owner && !archived ? action('add-wish', '+ Добавить желание') + action('share-list', 'Поделиться', '', 'secondary') + (state.telegramBotUrl ? action('share-telegram', 'Отправить в Telegram', '', 'secondary') : '') + action('expiration', 'Срок действия', '', 'secondary') + (list.owners.length < 2 ? action('coowner', 'Второй владелец', '', 'secondary') : '') : ''}${!owner ? action('my-bookings', 'Мои брони (' + bookings.length + '/3)', '', 'secondary') + action('refresh-list', 'Обновить', '', 'text-button') : ''}</div></section>` +
        (archived
            ? '<p class="banner">Этот список в архиве. Ваши желания сохранены и доступны владельцам для просмотра.</p>'
            : '') +
        (!owner
            ? '<p class="banner">Забронируйте до трёх подарков. Они исчезнут из списка для остальных гостей, а вы найдёте их в «Моих бронях». Брони сохраняются в этом браузере.</p>'
            : '') +
        /* HTML */ `<form id="filter-form" class="filter">
                <div class="field">
                    <label for="min-price">Цена от, ₽</label
                    ><input id="min-price" name="min" type="number" min="0" step="0.01" placeholder="0" />
                </div>
                <div class="field">
                    <label for="max-price">До, ₽</label
                    ><input
                        id="max-price"
                        name="max"
                        type="number"
                        min="0"
                        step="0.01"
                        placeholder="Без лимита"
                    />
                </div>
                <label class="check"
                    ><input name="includeUnpriced" type="checkbox" checked /> С неизвестной ценой</label
                ><button class="secondary" type="submit">Применить</button>
            </form>
            <div id="wish-tabs" class="tabs" aria-label="Категории пожеланий"></div>
            <div id="wish-grid"></div>`;
    renderWishes();
}

function renderWishes() {
    const contents = state.contents;
    const filter = state.filter;
    const categories = [
        ['all', 'Все желания'],
        ['text', 'Пожелания'],
        ...Object.keys(contents.marketplaceGroups).map((key) => [key, markets[key] || key]),
    ];
    document.querySelector('#wish-tabs').innerHTML = categories
        .map(([key, label]) =>
            action('tab', e(label), `data-tab="${key}" aria-pressed="${state.tab === key}"`),
        )
        .join('');
    let wishes = contents.textWishes.map((wish) => ({
        ...wish,
        description: wish.text,
        group: 'text',
    }));
    for (const [group, products] of Object.entries(contents.marketplaceGroups)) {
        wishes.push(...products.map((wish) => ({ ...wish, description: wish.title, group })));
    }
    wishes = wishes.filter(
        (wish) =>
            (state.tab === 'all' || wish.group === state.tab) &&
            (wish.price == null
                ? filter.includeUnpriced
                : (filter.min === '' || Number(wish.price) >= Number(filter.min)) &&
                  (filter.max === '' || Number(wish.price) <= Number(filter.max))),
    );
    document.querySelector('#wish-grid').innerHTML = wishes.length
        ? /* HTML */ `<div class="grid">${wishes.map((wish) => wishCard(wish)).join('')}</div>`
        : empty(
              'Здесь пока тихо',
              state.list.owner
                  ? 'Добавьте желание или измените фильтр цены.'
                  : 'Попробуйте другую категорию или цену. Возможно, подарки уже выбрали.',
          );
}

function wishCard(wish, mine = false) {
    const reserved =
        state.list.owner && state.bookings.some((booking) => booking.itemId === wish.id && booking.reserved);
    let controls = '';
    if (mine) controls = action('cancel', 'Отменить бронь', `data-id="${e(wish.id)}"`, 'secondary');
    else if (state.list.owner) {
        controls = reserved
            ? '<span class="badge">Уже выбрали в подарок</span>'
            : state.list.state !== 'ARCHIVED'
              ? action('delete-wish', 'Удалить', `data-id="${e(wish.id)}"`, 'text-button')
              : '';
    } else
        controls = action(
            'reserve',
            'Подарю это ♡',
            `data-id="${e(wish.id)}" ${state.bookings.length >= 3 ? 'disabled' : ''}`,
        );
    const url = safeHttps(wish.url);
    return /* HTML */ `<article class="card wish-card">
        <div class="wish-kind">
            ${mine
                ? 'МОЯ БРОНЬ'
                : wish.group === 'text'
                  ? '✧ ПОЖЕЛАНИЕ'
                  : e(markets[wish.group] || 'ПОДАРОК')}
        </div>
        <h3>${e(wish.description)}</h3>
        <div class="price">${e(money(wish.price))}</div>
        <div class="actions">
            ${url
                ? /* HTML */ `<a href="${e(url)}" target="_blank" rel="noopener noreferrer">В магазин ↗</a>`
                : ''}${controls}
        </div>
    </article>`;
}

function safeHttps(value) {
    try {
        const url = new URL(value);
        return url.protocol === 'https:' && !url.username && !url.password ? url.href : null;
    } catch (_) {
        return null;
    }
}

async function friends(version) {
    if (!state.session.authenticated) return login();
    const people = await api('/friends');
    if (version !== state.routeVersion) return;
    app.innerHTML =
        hero(
            'Радости, которыми<br><em>хочется делиться.</em>',
            'Пригласите друга по ссылке. После принятия приглашения его можно добавить вторым владельцем вишлиста.',
            false,
        ) +
        /* HTML */ `<div class="section-heading">
            <h2>Мои друзья</h2>
            ${action('invite-friend', '+ Пригласить друга')}
        </div>` +
        (people.length
            ? /* HTML */ `<div class="grid">
                  ${people
                      .map(
                          (person) =>
                              /* HTML */ `<article class="card">
                                  <span class="badge">Друг</span>
                                  <h3>${e(person.login)}</h3>
                                  <p class="meta">
                                      Чтобы вести список вместе, добавьте друга в разделе «Второй владелец»
                                      нужного вишлиста.
                                  </p>
                              </article>`,
                      )
                      .join('')}
              </div>`
            : empty(
                  'Здесь будут ваши близкие',
                  'Отправьте ссылку-приглашение человеку, с которым хотите вести списки.',
              ));
}

async function invitation(kind, token) {
    if (!state.session.authenticated) {
        login();
        app.insertAdjacentHTML(
            'afterbegin',
            '<p class="banner">Вас пригласили ' +
                (kind === 'friend' ? 'в друзья' : 'вести вишлист вместе') +
                '. Войдите, чтобы принять приглашение.</p>',
        );
        return;
    }
    const details = kind === 'invite' ? await api('/owner-invitations/' + encodeURIComponent(token)) : null;
    app.innerHTML =
        hero(
            'Хорошее начинается<br><em>вместе.</em>',
            kind === 'friend'
                ? 'Примите приглашение в друзья. Общие списки можно будет настроить отдельно.'
                : 'Примите приглашение, чтобы просматривать и пополнять общий вишлист.' +
                      (details?.addAsFriend
                          ? ' При принятии вы также добавите друг друга в друзья.'
                          : ' Дружба не добавляется.'),
            false,
        ) + action('accept-invite', 'Принять приглашение', `data-kind="${kind}" data-token="${e(token)}"`);
}

async function route() {
    const version = ++state.routeVersion;
    if (modal.open) modal.close();
    const [page = 'home', id = '', number = '0'] = location.hash.slice(1).split('/');
    app.innerHTML = '<p class="loading">Собираем ваши желания…</p>';
    try {
        if (page === 'login') login();
        else if (page === 'home' || !page) await home(Math.max(0, Number(id) || 0), version);
        else if (page === 'owner') await listPage(true, encodeURIComponent(id), version);
        else if (page === 'list') await listPage(false, encodeURIComponent(id), version);
        else if (page === 'profile') await profile(id, Math.max(0, Number(number) || 0), version);
        else if (page === 'friends') await friends(version);
        else if (page === 'friend' || page === 'invite') await invitation(page, id);
        else
            app.innerHTML = empty('Страница не найдена', 'Перейдите на главную по логотипу вверху страницы.');
    } catch (error) {
        if (version !== state.routeVersion) return;
        app.innerHTML =
            empty('Не удалось открыть страницу', error.message) +
            '<div class="pager">' +
            action('refresh-list', 'Попробовать снова', '', 'secondary') +
            '</div>';
    }
}

function shareLink(title, hash, explanation = '') {
    const local = ['localhost', '127.0.0.1', '[::1]'].includes(location.hostname);
    const baseUrl = local ? state.publicBaseUrl : location.origin;
    if (!baseUrl || !baseUrl.startsWith('https://')) {
        throw new Error(
            'Для отправки ссылок настройте PUBLIC_BASE_URL: публичный HTTPS-адрес туннеля или домена. Локальный адрес не подходит для приглашений.',
        );
    }
    const url = baseUrl + '/#' + hash;
    showModal(
        title,
        /* HTML */ `<p>${e(explanation || 'Отправьте эту ссылку близким.')}</p>
            <label for="share-url">Ссылка</label><input id="share-url" value="${e(url)}" readonly />
            <div class="actions">${action('copy-link', 'Скопировать ссылку')}</div>
            <p class="help">
                Ссылка использует публичный HTTPS-адрес. Пока работает временный туннель, приложение и туннель
                должны оставаться запущенными.
            </p>`,
    );
}

function createListForm() {
    showModal(
        'Новый вишлист',
        /* HTML */ `<form id="create-list-form">
            <label for="title">Название</label
            ><input
                id="title"
                name="title"
                required
                maxlength="120"
                placeholder="Например, мой день рождения"
            />
            <div class="form-row">
                <div>
                    <label for="occasion">Дата праздника</label
                    ><input id="occasion" name="occasionDate" type="date" />
                </div>
                <div>
                    <label for="expires">Доступен до</label
                    ><input id="expires" name="expiresOn" type="date" />
                </div>
            </div>
            <p class="help">
                Срок доступности должен быть позже даты праздника. Оставьте его пустым для бессрочного списка.
            </p>
            <label for="zone">Часовой пояс</label
            ><input
                id="zone"
                name="zone"
                required
                value="${e(Intl.DateTimeFormat().resolvedOptions().timeZone || 'Europe/Moscow')}"
            />
            <div class="actions"><button type="submit">Создать вишлист</button></div>
        </form>`,
    );
}

function nextCalendarDay(value) {
    if (!value) return '';
    const next = new Date(value + 'T00:00:00Z');
    next.setUTCDate(next.getUTCDate() + 1);
    return next.toISOString().split('T')[0];
}

function updateExpirationBounds(form) {
    if (!form) return;
    const expiration = form.querySelector('[name="expiresOn"]');
    const occasion =
        form.id === 'create-list-form'
            ? form.querySelector('[name="occasionDate"]').value
            : state.list?.occasionDate;
    const minimum = nextCalendarDay(occasion);
    expiration.min = minimum;
    expiration.setCustomValidity(
        expiration.value && minimum && expiration.value < minimum ? errors.EXPIRATION_BEFORE_OCCASION : '',
    );
}

function validateDateOrder(occasion, expiration) {
    if (occasion && expiration && expiration <= occasion) {
        throw new Error(errors.EXPIRATION_BEFORE_OCCASION);
    }
}

function addWishForm() {
    showModal(
        'Ещё одно желание',
        /* HTML */ `<form id="wish-form">
            <label for="kind">Что добавляем?</label
            ><select id="kind" name="kind">
                <option value="TEXT">Просто пожелание</option>
                <option value="PRODUCT">Товар по ссылке</option></select
            ><label for="description">Название или пожелание</label
            ><input
                id="description"
                name="description"
                required
                maxlength="5000"
                placeholder="О чём вы мечтаете?"
            />
            <div id="url-field" hidden>
                <label for="url">Ссылка на товар</label
                ><input id="url" name="url" type="url" placeholder="https://…" />
                <p class="help">Магазин определится по ссылке автоматически.</p>
            </div>
            <label for="price">Примерная цена, ₽</label
            ><input
                id="price"
                name="price"
                type="number"
                min="0"
                max="9999999999.99"
                step="0.01"
                placeholder="Можно оставить пустой"
            />
            <div class="actions"><button type="submit">Добавить желание</button></div>
        </form>`,
    );
}

async function coownerForm() {
    const people = await api('/friends');
    showModal(
        'Вести список вместе',
        /* HTML */ `<p>
                У вишлиста может быть два владельца. Второй сможет видеть и добавлять желания только в этом
                списке. При создании приглашения можно выбрать, добавлять ли человека в друзья.
            </p>
            ${people.length
                ? /* HTML */ `<form id="coowner-form">
                      <label for="friend">Выберите друга</label
                      ><select id="friend" name="friend">
                          ${people
                              .map(
                                  (person) =>
                                      /* HTML */ `<option value="${e(person.id)}">
                                          ${e(person.login)}
                                      </option>`,
                              )
                              .join('')}
                      </select>
                      <div class="actions">
                          <button type="submit">Добавить владельца</button>
                      </div>
                  </form>`
                : '<p class="muted">Пока нет друзей. Можно пригласить владельца по отдельной ссылке.</p>'}
            <div class="actions">
                ${action('invite-owner', 'Создать ссылку-приглашение', '', 'secondary')}
            </div>`,
    );
}

async function reserve(itemId, displayName) {
    if (displayName) await api('/guest/session', 'POST', { displayName });
    await api('/guest/reservations/' + state.list.key + '/' + itemId, 'POST');
    modal.close();
    await route();
    notify('Подарок забронирован. Он находится в «Моих бронях».');
}

async function handleAction(button) {
    const name = button.dataset.action;
    if (name === 'create-list') createListForm();
    else if (name === 'add-wish') addWishForm();
    else if (name === 'refresh-list') await route();
    else if (name === 'tab') {
        state.tab = button.dataset.tab;
        renderWishes();
    } else if (name === 'restart-login') {
        state.challenge = null;
        login();
    } else if (name === 'resend') {
        await api('/auth/challenges/' + state.challenge.id + '/resend', 'POST');
        state.challenge.codeSent = true;
        renderCodeStep();
        notify('Код отправлен в Telegram.');
    } else if (name === 'logout') {
        await api('/auth/logout', 'POST');
        state.challenge = null;
        await refreshSession();
        location.hash = 'login';
        await route();
    } else if (name === 'share-list') {
        const result = await api('/lists/' + state.list.key + '/share', 'POST');
        shareLink('Поделиться вишлистом', 'list/' + result.token);
    } else if (name === 'share-telegram') {
        const result = await api('/lists/' + state.list.key + '/telegram-share', 'POST');
        const chooser = 'https://t.me/share/url?url=' + encodeURIComponent(result.url);
        showModal('Вишлист в Telegram',
            `<p>Отправьте ссылку другу. Он откроет список в боте и сможет забронировать подарок.</p>
             <label for="share-url">Ссылка на список в боте</label>
             <input id="share-url" value="${e(result.url)}" readonly />
             <div class="actions"><a class="button" href="${e(chooser)}" target="_blank" rel="noopener noreferrer">Отправить другу</a>
             ${action('copy-link', 'Скопировать ссылку', '', 'secondary')}</div>`);
    } else if (name === 'share-profile') {
        const result = await api('/profile/share', 'POST');
        shareLink(
            'Все ваши вишлисты',
            'profile/' + result.token,
            'По этой ссылке будут доступны все ваши активные списки, включая те, которые вы создадите позже.',
        );
    } else if (name === 'copy-link') {
        const input = document.querySelector('#share-url');
        input.select();
        try {
            await navigator.clipboard.writeText(input.value);
            notify('Ссылка скопирована.');
        } catch (_) {
            notify('Ссылка выделена. Нажмите ⌘C или Ctrl+C, чтобы скопировать.');
        }
    } else if (name === 'expiration') {
        showModal(
            'Срок действия',
            /* HTML */ `<form id="expiration-form">
                <label for="expiration-date">Список доступен до</label
                ><input
                    id="expiration-date"
                    name="expiresOn"
                    type="date"
                    value="${e(state.list.expiresOn || '')}"
                />
                <p class="help">
                    ${state.list.occasionDate
                        ? 'Срок должен быть позже ' + date(state.list.occasionDate) + '. '
                        : ''}Пустое
                    поле — бессрочный список. Часовой пояс: ${e(state.list.zone)}.
                </p>
                <div class="actions"><button type="submit">Сохранить</button></div>
            </form>`,
        );
    } else if (name === 'delete-wish') {
        showModal(
            'Удалить желание?',
            /* HTML */ `<p>Желание будет удалено из списка.</p>
                <div class="actions">
                    ${action('confirm-delete', 'Удалить', `data-id="${e(button.dataset.id)}"`, 'danger')}
                </div>`,
        );
    } else if (name === 'confirm-delete') {
        await api('/lists/' + state.list.key + '/items/' + button.dataset.id, 'DELETE');
        await route();
        notify('Желание удалено.');
    } else if (name === 'coowner') await coownerForm();
    else if (name === 'invite-owner') {
        showModal(
            'Добавить второго владельца в друзья?',
            `<p>Дружба появится после принятия приглашения. Права владельца будут выданы в любом случае.</p>
            <div class="actions">
                ${action('create-owner-invite', 'Да, добавить в друзья', 'data-add-friend="true"')}
                ${action('create-owner-invite', 'Нет, только владелец', 'data-add-friend="false"', 'secondary')}
            </div>`,
        );
    } else if (name === 'create-owner-invite') {
        const addAsFriend = button.dataset.addFriend === 'true';
        const result = await api('/lists/' + state.list.key + '/owner-invitations', 'POST', { addAsFriend });
        shareLink(
            'Пригласить второго владельца',
            'invite/' + result.token,
            (addAsFriend
                ? 'При принятии приглашения вы также добавите друг друга в друзья. '
                : 'Человек станет только владельцем списка, без добавления в друзья. ') +
                'Ссылка одноразовая, действует 24 часа. Для принятия понадобится вход через Telegram.',
        );
    } else if (name === 'invite-friend') {
        const result = await api('/friends/invitations', 'POST');
        shareLink(
            'Пригласить друга',
            'friend/' + result.token,
            'Одноразовая ссылка действует 24 часа. Дружба сама по себе не открывает доступ к редактированию списков.',
        );
    } else if (name === 'accept-invite') {
        const friend = button.dataset.kind === 'friend';
        await api(
            (friend ? '/friends/invitations/' : '/owner-invitations/') +
                encodeURIComponent(button.dataset.token) +
                '/accept',
            'POST',
        );
        location.hash = friend ? 'friends' : 'home';
        notify('Приглашение принято.');
    } else if (name === 'reserve') {
        showModal(
            'Подарить с теплом',
            /* HTML */ `<form id="reserve-form" data-id="${e(button.dataset.id)}">
                <p>Подарок скроется от других гостей. На один список можно выбрать до трёх подарков.</p>
                <label for="guest-name">Как вас зовут?</label
                ><input
                    id="guest-name"
                    name="displayName"
                    required
                    maxlength="80"
                    autocomplete="given-name"
                    placeholder="Ваше имя"
                />
                <p class="help">Если вы уже бронировали в этом браузере, прежнее имя и брони сохранятся.</p>
                <div class="actions">
                    <button type="submit">Подтвердить бронь</button>
                </div>
            </form>`,
        );
    } else if (name === 'my-bookings') {
        showModal(
            'Мои брони · ' + state.bookings.length + ' из 3',
            state.bookings.length
                ? state.bookings.map((wish) => wishCard(wish, true)).join('')
                : '<p>Пока ничего не выбрано. Забронируйте подарок в списке.</p>',
        );
    } else if (name === 'cancel') {
        await api('/guest/reservations/' + state.list.key + '/' + button.dataset.id, 'DELETE');
        await route();
        notify('Бронь отменена. Подарок снова доступен гостям.');
    }
}

async function handleForm(form) {
    const data = Object.fromEntries(new FormData(form));
    if (form.id === 'login-form') {
        state.challenge = await api('/auth/challenges', 'POST', {
            login: data.login.trim(),
            telegramHint: data.telegramHint.trim(),
        });
        renderCodeStep();
    } else if (form.id === 'verify-form') {
        await api('/auth/challenges/' + state.challenge.id + '/verify', 'POST', {
            code: data.code.trim(),
        });
        state.challenge = null;
        await refreshSession();
        if (location.hash.startsWith('#invite/') || location.hash.startsWith('#friend/')) await route();
        else {
            location.hash = 'home';
            await route();
        }
        notify('Вы вошли. Пусть желания сбываются!');
    } else if (form.id === 'create-list-form') {
        validateDateOrder(data.occasionDate, data.expiresOn);
        const list = await api('/lists', 'POST', {
            title: data.title.trim(),
            occasionDate: data.occasionDate || null,
            expiresOn: data.expiresOn || null,
            zone: data.zone.trim(),
        });
        modal.close();
        location.hash = 'owner/' + list.id;
    } else if (form.id === 'wish-form') {
        const body = {
            kind: data.kind,
            description: data.description.trim(),
            price: data.price === '' ? null : data.price,
        };
        if (data.kind === 'PRODUCT') body.url = data.url.trim();
        await api('/lists/' + state.list.key + '/items', 'POST', body);
        await route();
        notify('Желание добавлено.');
    } else if (form.id === 'expiration-form') {
        validateDateOrder(state.list.occasionDate, data.expiresOn);
        await api('/lists/' + state.list.key + '/expiration', 'PATCH', {
            expiresOn: data.expiresOn || null,
        });
        await route();
    } else if (form.id === 'coowner-form') {
        await api('/lists/' + state.list.key + '/owners/' + data.friend, 'PUT');
        await route();
        notify('Второй владелец добавлен.');
    } else if (form.id === 'reserve-form') await reserve(form.dataset.id, data.displayName.trim());
    else if (form.id === 'filter-form') {
        if (data.min && data.max && Number(data.min) > Number(data.max))
            throw new Error('Минимальная цена не может быть больше максимальной.');
        state.filter = {
            min: data.min,
            max: data.max,
            includeUnpriced: data.includeUnpriced === 'on',
        };
        renderWishes();
    }
}

// Keep controls disabled during writes to prevent accidental duplicate requests.
async function runWithBusy(control, task) {
    if (control.disabled) return;
    control.disabled = true;
    const loginError = document.querySelector('#login-error');
    if (loginError) loginError.hidden = true;
    try {
        await task();
    } catch (error) {
        if (loginError?.isConnected) {
            loginError.textContent = error.message;
            loginError.hidden = false;
        }
        notify(error.message, true);
    } finally {
        control.disabled = false;
    }
}

document.addEventListener('click', (event) => {
    const button = event.target.closest('[data-action]');
    if (button) runWithBusy(button, () => handleAction(button));
});
document.addEventListener('submit', (event) => {
    event.preventDefault();
    const button = event.target.querySelector('button[type=submit]');
    if (button) runWithBusy(button, () => handleForm(event.target));
});
document.addEventListener('change', (event) => {
    if (['occasionDate', 'expiresOn'].includes(event.target.name)) {
        updateExpirationBounds(event.target.form);
    }
    if (event.target.id === 'kind') {
        const product = event.target.value === 'PRODUCT';
        document.querySelector('#url-field').hidden = !product;
        document.querySelector('#url').required = product;
    }
});
document.addEventListener('input', (event) => {
    if (['occasionDate', 'expiresOn'].includes(event.target.name)) {
        updateExpirationBounds(event.target.form);
    }
});
document.querySelector('#close-modal').addEventListener('click', () => modal.close());
window.addEventListener('hashchange', route);

(async () => {
    try {
        await refreshSession();
        await route();
    } catch (error) {
        app.innerHTML = empty(
            'Сервис пока недоступен',
            error.message + ' Обновите страницу, когда соединение восстановится.',
        );
    }
})();
