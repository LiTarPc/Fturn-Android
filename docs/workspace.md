# VK WorkSpace (гостевой звонок)

Ветка `feat/workspace-core-5.1.1` добавляет второй источник TURN-реквизитов:
гостевой вход в звонок **VK WorkSpace / VK Teams** вместо обычного звонка VK.

## Что это даёт

- Ссылка вида `https://calls.myteam.mail.ru/join/<код>` работает **без аккаунта VK**:
  не нужны куки, вход в WebView и `vk-session.json`.
- Обычные звонки VK (`https://vk.com/call/join/…`, `https://vk.ru/call/join/…`)
  продолжают работать как раньше — через веб-сессию VK.
- Обе ссылки хранятся в профиле раздельно, переключение не теряет вторую.

## Как включить

1. Главный экран → лист серверов → чип провайдера (открывает диалог ссылки).
2. В диалоге переключатель **«Звонок VK» / «VK WorkSpace»**.
3. Вставьте гостевую ссылку активного звонка WorkSpace и сохраните.

Вставка ссылки сама определяет источник: хост `calls.myteam.mail.ru` → WorkSpace,
хост `vk.com`/`vk.ru`/`vk.me` со `join` в пути → VK. Неполный ввод источник не меняет.

В настройках клиента (`ClientSetupScreen`) поле ссылки показывает подсказку WorkSpace,
если сохранена гостевая ссылка.

## Требования к серверу

Ядро 5.1.1 требует подтверждения Client ID (`clientsdb`, ACK). **Сервер на VPS тоже
должен быть 5.1.x.** Со старым сервером клиент завершится с ошибкой
`server did not acknowledge client ID (server outdated?)` — она распознаётся как
фатальная и показывается в статусе запуска.

## Капча

Гостевой вход WorkSpace может запросить капчу (`error_code=14`). Ядро поднимает
локальный captcha-proxy и через captcha-IPC (`FTURN_EVENT`, протокол 1, режим
`browser`) просит Android показать WebView — тот же механизм, что у RAW-ядра.
Без IPC-окружения (обычный CLI) автоматического решателя нет: капча завершается
явной ошибкой, а не зависанием.

## Совместимость профилей

Поля `relaySource` и `otherRelayLink` добавлены аддитивно:

- старые профили/бэкапы читаются как раньше (`relaySource` пуст → источник
  определяется по сохранённой ссылке);
- поле `vkLink` не переименовано и остаётся контрактом JSON;
- неизвестное значение `relaySource` отбрасывается при импорте.

Share-ссылка `freeturn://` с `provider=workspace` импортируется как профиль VK
с включённым источником WorkSpace.

## Сборка

Отдельный workflow `.github/workflows/workspace-branch.yml` (push в ветку или
`workflow_dispatch`): тесты ядра и Android-юниты → `assembleDebug` → артефакт
`workspace-debug-apks`. Существующие `ci.yml`, `release.yml`, `signed-apk.yml`
не меняются, релизы не публикуются.

Вендорное ядро: `third_party/freeturn-core` = upstream 5.1.1
(`LiTarPc/fturn-core` `2c4e640`) + Android-надстройки (`internal/captchaipc`,
`cmd/client/workspace_captcha.go`, `[TRAFFIC]`-фид). Манифест `SOURCE.json`
и `freeturn-core.properties` (Go 1.27.4) обновлены.

## Проверено вживую

- Гостевая ссылка WorkSpace отработала ядром 5.1.1 без капчи: получены
  TURN-реквизиты, выделен relay, сервер подтвердил Client ID.
- Сквозной тест: клиент 5.1.1 (Windows) → сервер 5.1.1 → TCP-форвард на
  loopback-страницу; HTTP-ответ прошёл через TURN, фид `[TRAFFIC] tx/rx`
  печатается (его читает `CoreLogParser`).
- Сервер 5.1.1 обратно совместим со старыми клиентами: ACK отправляется
  только когда клиент объявляет версию протокола с подтверждением
  (`internal/clientsdb/db.go`, `AcceptClientID`). После обновления
  продакшен-сервера действующие клиенты переподключились без ошибок.

## Тестовый стенд

На `ft-main` рядом с продакшеном поднят тестовый инстанс
`freeturn-test-511.service` (TCP `56670`, без allowlist, форвард на
loopback-страницу `127.0.0.1:51899`). Продакшен `free-turn-proxy.service`
(UDP `56660` → WireGuard) обновлён до 5.1.1, allowlist и obf-ключ сохранены;
бэкап прежнего бинарника — в `/root/freeturn-backup-4.2.1-*`.

Проверка на телефоне: debug APK ставится рядом с релизным (`applicationId`
`com.litar.freeturn.routerip`, отдельные данные). Рабочий профиль переносится
share-ссылкой `freeturn://` из релизного приложения (в ссылку входят WG-conf
и Client ID), затем в диалоге ссылки выбирается источник «VK WorkSpace» и
вставляется гостевая ссылка звонка.

## Пул ссылок и старые ключи

- Админка ft-fins (Раздел «Настройки», панель «Ссылки VK»):
  - **Пул VK WorkSpace-ссылок** (`freeturn_workspace_links`) — основной режим,
    по одной ссылке на строку; новые ключи получают WorkSpace-ссылку из этого пула.
  - **Пул VK-ссылок (легаси)** (`freeturn_vk_links`) — резервный режим с
    авторизацией VK; используется, если пул WorkSpace пуст.
- Приложение при подключении тянет актуальный пул с сервера по client ID ключа:
  `GET https://fturnconnect.mooo.com/api/relay/pool?cid=<client id>`
  (endpoint отвечает только для client ID, присутствующих в базе ключей):
  - старый ключ (включён только VK) автоматически переключается на WorkSpace,
    а VK-ссылка остаётся в переключателе «Звонок VK / VK WorkSpace» как резерв;
  - новый WorkSpace-ключ получает резервную VK-ссылку для переключателя.
- Если сервер недоступен или ключ не найден — профиль работает с тем, что
  записано в ключе (ошибка сети не фатальна).
- Цепочка endpoint: nginx `fturnconnect.mooo.com` (ft-main, location `/api/relay/`)
  → `fturn-admin-relay.service` (ft-main, SSH `-L 18082:127.0.0.1:8080`)
  → `freeturn-admin` (ft-fins). В `authorized_keys` на ft-fins для relay-ключа
  разрешён `permitopen="127.0.0.1:8080"`.
