# Changelog

## 4.4.4 (2026-12-04)

- Исправлен вход в VK из WebView: после ввода номера (или по «Входу через приложение») экран мог уходить в чёрный и вход обрывался. Теперь следующий шаг (ввод кода) открывается в том же окне, приложение VK запускается, если установлено, а события входа пишутся в журнал.

## 4.4.3 (2026-12-04)

- VK 02.12.2026 закрыл анонимный вход в звонки (error 960/9005): Fturn теперь входит в звонки через аккаунт VK. Токен сохраняется на устройстве (не попадает в бэкап) и обновляется автоматически, пока жива сессия VK.
- FTcore обновлён до 4.2.8.

## 4.4.2 (2026-11-20)

- Добавлена настройка подключения OpenWrt из Fturn по SSH. После установки помощника он автоматически обнаруживает USB-модем Android и LAN роутера.
- Добавлен раздельный сброс IP-туннеля в приложении и настроек помощника на роутере. Режим экспериментальный.

## 4.4.1 (2026-11-17)

- RAW 1.1.1: перенос после паузы ждёт освобождения локальной очереди и требует пакета с данными.
- Быстрый переход при ретрансмиссии и совместимость с текущими RAW-профилями сохранены.

## 4.4.0 (2026-11-15)

- Обновлены FTcore 4.2.7 и RAW 1.1.0-captcha.2; улучшены буферы и тайм-ауты TURN.
- Исправлены подсчёт трафика и скорости, сохранение объёма при перезапуске ядра.
- TCP-flow включён по умолчанию для новых RAW-профилей; добавлен выбор канала по нагрузке и RTT.

- Фоновая работа и sticky-восстановление действуют автоматически вместе с VPN, без дополнительного раздела настроек или переключателя.
- Исправлена потеря sticky-восстановления службы после продолжения авторизации из уведомления.
- Добавлена запись доступной системной причины завершения основного процесса на Android 11+.
- Уведомление VPN показывается сразу; удаление карточки приложения не останавливает службы. Ручное отключение сохраняется.

## 4.3.9 (2026-11-14)

- Добавлен экспериментальный IP-туннель OpenWrt-роутера через USB без root на телефоне, с автоматической привязкой и MTU 1350. SOCKS5 для этого пути не требуется.
- Исправлено зависание на «Продолжаю авторизацию» и снятие устаревшей плашки при готовом соединении; ручное ожидание сохраняется.
- FTcore обновлён до 4.2.6; RAW — до Android-варианта 1.1.0-captcha.1 с исправлением путей ресурсов капчи.
- Импорт принимает звонок из поля `vk` и прежнего `links`. При отсутствии звонка поле ввода доступно в обычном режиме и получает фокус.
- Переписаны пользовательские инструкции, добавлены руководства раздачи и сборки, прежние журналы помечены как архив. В архив помощника добавлен определитель USB-адресов.
- Исправлен запуск нативных VLESS-регрессий: используется тот же флаг компоновщика, что и в сборке libbox.
- Прямые USB-проверки: RAW 6/6, TURN 6/6 с закрытым SOCKS5. Итоговый повтор на Omni, длительная нагрузка и свежая ручная капча отдельно не подтверждены; подробности в [заметках выпуска](docs/releases/v4.3.9.md).

## 4.3.8 (2026-11-09)

- Add complete background browser proof solving and authorization for RAW and TURN; keep manual verification when required by VK.
- Enable advanced CAPTCHA by default and expose its persistent switch in ordinary Application settings.
- End incoming SOCKS5 UDP associations when control TCP closes, resets, or is cancelled; clean up early handshake failures.
- Fix RAW shutdown deadline races that could prevent the server slot from being released on quick reconnect; add deterministic regressions and a 100-run race gate.
- Start TURN's DTLS handshake budget after credentials and channel preparation; retain the primary failure cause.
- Pin RAW 1.0.1-beta.android.7 and TURN 4.2.4-test.4 source snapshots; verify original-certificate APK packaging and source metadata.
- Physical-device functional checks include 22 passing SOCKS sharing checks across both modes. See docs/releases/v4.3.8.md for the tested scope and remaining DNS/transport observations.

## 4.2.5 (2026-10-22)

- Show a one-time alert when the core switches from UDP DNS to DoH or the selected physical network has no DNS servers.
- Use one physical-network selection policy for carrier DNS, handover detection and sing-box's underlay. Ignore VPN DNS and respect the active physical default network.
- Keep manual DNS precedence and avoid claiming that intentionally selected DoH is a fallback. WG/VLESS core 4.2.3 and RAW 1.0.0 remain pinned.

## 4.2.4 (2026-10-22)

- Stop restarting the entire core after a per-session TURN allocation quota error. Healthy sessions and in-memory authorization are preserved while the core retries affected sessions.
- Retain the watchdog for actual process exits and recovery after network changes.
- WG/VLESS core remains 4.2.3; RAW remains 1.0.0.

## 4.2.3 (2026-10-22)

- Update the WG/VLESS core to Fturn Core 4.2.3 with detailed CAPTCHA diagnostics. RAW remains 1.0.0.
- Recognize CAPTCHA outcome events: failures are red, accepted submissions are green, and token receipt is not reported as acceptance.
- Includes the installer and CAPTCHA dialog fixes from the unpublished 4.2.1/4.2.2 builds.

## 4.2.2 (2026-10-22)

- Исправлено автоматическое закрытие окна капчи после ручного прохождения в обычном и RAW-ядре.
- Включены обновление обычного ядра до 4.2.2 и исправления установки APK из промежуточной сборки 4.2.1.


## 4.2.1 (2026-10-22)

- Обычное ядро для WireGuard и VLESS обновлено с 4.1.3 до **Fturn Core 4.2.2**. В нём исправлены восстановление после капчи и паузы авторизации. RAW остаётся на **FturnRaw 1.0.0**.
- После скачивания окно готовности к установке и сообщения об ошибках показываются на любом экране, включая настройки.
- На Android 8+ приложение открывает разрешение «Установка из этого источника» и продолжает установку после разрешения и возврата.
- Скачанный и проверенный APK сохраняется для повторной установки и восстанавливается после перезапуска приложения без повторной загрузки.
- Ошибки пакета, подписи и версии APK объясняются отдельно. Обычный релиз не может обновить отладочные пакеты Fturn RAW/.debug.
- В «О приложении» отображаются версии обоих ядер. Сборка использует закреплённые версии; опубликованный APK проверяется на соответствие выбранному ядру.

Пакет релиза: `com.litar.freeturn`, прежняя подпись Fturn. Android 7.0+, arm64-v8a. Загрузка обновлений через активный WG/VLESS/RAW сохранена.


## 4.2.0 (2026-10-21)

- Добавлен RAW VPN с ядром FturnRaw **1.0.0**, импортом `fturnraw://` и поддержкой нескольких устройств на совместимом RAW-сервере 1.0.0.
- Обход IP-подсетей и поддерживаемых `.srs` списков работает в WG, VLESS и RAW. Меню «Обход сайтов» доступно в обычном клиентском режиме.
- Списки можно скачивать и импортировать при включённом VPN. Загрузка идёт через туннель, новые правила применяются при следующем подключении.
- Проверка обновлений и скачивание APK с GitHub проходят через активный WG/VLESS/RAW, включая перенаправления к файлу. При выключенном VPN используется обычное подключение. В окне загрузки отображается использование VPN.
- SOCKS5 Hotspot раздаёт VPN через настраиваемый порт без root. Поддержаны TCP и UDP, логин `fturn` и обязательный пароль. На получающем устройстве нужно указать SOCKS5-прокси.
- Обновлён интерфейс: тёплые светлые поверхности и бордовые акценты, полноценная тёмная тема. По умолчанию тема следует системной.
- В логах успешные соединения выделены зелёным, ошибки красным, предупреждения янтарным.
- Настройки темы и SOCKS5 включены в бэкапы.

Релизный пакет `com.litar.freeturn` обновляет обычную установку Fturn с сохранением профилей. Отдельное тестовое приложение `com.litar.freeturn.raw` остаётся отдельным.

Ограничения: Android 7.0+ (API 24), arm64-v8a, IPv4. RAW-мост передаёт TCP/UDP; ICMP/ping через него не проходит. Старый RAW-сервер без мультиустройственной поддержки не получит её от обновления клиента.


## 4.0.0 (2026-09-30)

Fturn теперь использует sing-box для WireGuard и VLESS. Импорт существующих ссылок и WG-конфигов сохранён.

- Добавлен импорт VLESS TCP без TLS из поля `sb` в ссылках FreeTurn.
- WireGuard перенесён в общий VPN-сервис sing-box 1.12.0.
- Ядро FreeTurn обновлено до v4.1.3.
- Список RU IPv4 от IPdeny встроен в APK и включён по умолчанию. Доступны обновление списка и импорт `.srs`, `.zone` и `.txt`.
- В раздельном туннелировании по умолчанию отмечены известные российские приложения и установленные приложения с сегментом `ru` в имени пакета: `ru.*`, `*.ru.*`, `*.ru`. Отмеченные приложения в режиме исключений работают напрямую. Ручной выбор сохраняется.
- VPN использует IPv4; IPv6-подключения отклоняются. Обычные DNS-запросы перенаправляются через выбранный VPN.
- Исправлены два одновременно отображавшихся уведомления и задержка обработки больших списков правил.
- Название приложения — Fturn.

Android 7.0+ (API 24), arm64-v8a. Пакет `com.litar.freeturn` сохранён для обновления существующей установки. Release APK подписан ключом проекта.

VLESS поддерживает TCP с `encryption=none` и `security=none`; удалённый сервер FreeTurn должен быть настроен на соответствующий VLESS-вход. TLS/REALITY, WebSocket и gRPC пока не поддерживаются. Приложения, исключённые из VPN, используют собственные подключения и DNS.


## [3.5.3](https://github.com/LiTarPc/Fturn-Android/compare/v3.5.2...v3.5.3) (2026-08-21)


### Fixes

* обязательная проверка поля provider при парсинге ссылки ([dd804b2](https://github.com/LiTarPc/Fturn-Android/commit/dd804b2d7acd7386b572b0319d37fa1c7b18b108))

## [3.5.2](https://github.com/samosvalishe/turn-proxy-android/compare/v3.5.1...v3.5.2) (2026-08-04)


### Fixes

* **logs:** починен автоскролл к хвосту ([d52cceb](https://github.com/samosvalishe/turn-proxy-android/commit/d52cceb90c5a1fdbb1699b9ea9267b6f0a1d1ca5))
* **ui:** в шторке при WG - "Туннель активен" ([0cfaae2](https://github.com/samosvalishe/turn-proxy-android/commit/0cfaae2ac34d6bd91c1ab44357ddfb73d85b4008))
* **ui:** статистика и статус туннеля в WG-режиме ([009baae](https://github.com/samosvalishe/turn-proxy-android/commit/009baaeabc77d2e3b0ab275e71a2b661d3c1d492))

## [3.5.1](https://github.com/samosvalishe/turn-proxy-android/compare/v3.5.0...v3.5.1) (2026-07-30)


### Fixes

* **a11y:** описание QR-кода и роль кнопки у чипа split-tunnel ([2573d47](https://github.com/samosvalishe/turn-proxy-android/commit/2573d47c1c33193dd9fe302763f63e1a779673d9))
* **setup:** поля не затираются дефолтом до приезда DataStore ([50a03f5](https://github.com/samosvalishe/turn-proxy-android/commit/50a03f5ff49717aeeb8d25482c07717cc6e572a2))
* update бинарников ([2775435](https://github.com/samosvalishe/turn-proxy-android/commit/2775435472579a395626f55ba7ac9cf63c8d4392))
* гонки в колбэке камеры и в отложенном reconnect ([2607bd7](https://github.com/samosvalishe/turn-proxy-android/commit/2607bd7dc2e6bb91b5cc5ea67b4f5a912c5ecd83))


### Performance

* **ui:** меньше аллокаций и рекомпозиций на кадр ([f99e18c](https://github.com/samosvalishe/turn-proxy-android/commit/f99e18c024c91712a78edcdb8bff3d0d257299d4))


### Refactoring

* **logs:** уровень строки считается один раз в domain ([e78c335](https://github.com/samosvalishe/turn-proxy-android/commit/e78c335e2fee783780f046789339e4a688cb5e18))

## [3.5.0](https://github.com/samosvalishe/turn-proxy-android/compare/v3.4.2...v3.5.0) (2026-07-29)


### Features

* **client:** убран выбор браузерного профиля ([85e7b87](https://github.com/samosvalishe/turn-proxy-android/commit/85e7b87b9c5d3c1bc7232b1c013484d719ebd1ca))
* **logs:** маскировка аргументов ядра под приватным режимом ([8846e57](https://github.com/samosvalishe/turn-proxy-android/commit/8846e573cb05939599606bb7f595b64f7c93b556))
* **split:** убрана загрузка пресета РФ ([a30625f](https://github.com/samosvalishe/turn-proxy-android/commit/a30625f4a88daef57f2505f9655795613b99eef6))


### Fixes

* **backup:** восстановление заменяет профиль целиком ([93e1fc6](https://github.com/samosvalishe/turn-proxy-android/commit/93e1fc68bae14995d9ca84b7519dcb3bbb0f60d1))
* **captcha:** исправлена работоспособность автосолвера ([f0d0db3](https://github.com/samosvalishe/turn-proxy-android/commit/f0d0db3e5f1b2c0d6a5a0c0fcf07b6b00a8546df))
* **haptics:** вибра не глушится legacy-ключом системы ([e90c5f6](https://github.com/samosvalishe/turn-proxy-android/commit/e90c5f67709dd7d1576f6ac80dc637ea71def3fe))
* **proxy:** не ждать 5 минут при падении старта FGS ([bd48667](https://github.com/samosvalishe/turn-proxy-android/commit/bd486671ac1082975c6d52b19243dc565ffd69f1))
* **ssh:** StrictHostKeyChecking=yes для блокировки MITM ([ece9090](https://github.com/samosvalishe/turn-proxy-android/commit/ece90902f731a2db2efda676d33ee209cd36237e))
* **ui:** плавный переход состояний главной кнопки ([7708415](https://github.com/samosvalishe/turn-proxy-android/commit/77084151f649db1d02f9beb8a76f450b3a47529a))
* **wg:** MTU 1280 константой транспорта + MSS clamp на сервере ([f208597](https://github.com/samosvalishe/turn-proxy-android/commit/f208597cdea3c096e94a026ea3524eb5940d0650))
* временный блок socks 5 hotspot ([1460bfb](https://github.com/samosvalishe/turn-proxy-android/commit/1460bfb59f6f749e2dbb3be08b04f4d7a50e69f5))

## [3.4.2](https://github.com/samosvalishe/turn-proxy-android/compare/v3.4.1...v3.4.2) (2026-07-13)


### Fixes

* **captcha:** -platform mobile и WebView для ручной капчи ([e3ca640](https://github.com/samosvalishe/turn-proxy-android/commit/e3ca6407396f9c137a3ed9e357e63fec3cd6cd2c))

## [3.4.1](https://github.com/samosvalishe/turn-proxy-android/compare/v3.4.0...v3.4.1) (2026-07-12)


### Fixes

* **captcha:** адаптировать авторешение под SPA-капчу VK, обновление бинарника ([8c06c7e](https://github.com/samosvalishe/turn-proxy-android/commit/8c06c7ef99a530d8cccbea57e3e51ed7180357cb))
* формат телеграм поста ([bc9e459](https://github.com/samosvalishe/turn-proxy-android/commit/bc9e459b08cae003d6694c8e5d9eb39420c11cbf))

## [3.4.0](https://github.com/samosvalishe/turn-proxy-android/compare/v3.3.2...v3.4.0) (2026-07-08)


### Features

* add Russian preset and .srs rules to split tunneling ([9383401](https://github.com/samosvalishe/turn-proxy-android/commit/9383401188e3e65fc685c63f6ad3e66bb1c4b2d0))
* обновление бинарников ([28fed63](https://github.com/samosvalishe/turn-proxy-android/commit/28fed63359894d0c076fbf9856b779fc0092fbe4))


### Fixes

* **server:** диагностика скипов рестарта и гонка перезапуска прокси ([8e56023](https://github.com/samosvalishe/turn-proxy-android/commit/8e560234492d495191b20c09c657f0cf6efd0718))
* unit ([2e310b2](https://github.com/samosvalishe/turn-proxy-android/commit/2e310b27155a349a99dac8b90dd9932753f96395))
