# CamOverlay

[English](README.md)

CamOverlay показывает карточки домофона, снимки и видео HLS поверх открытого приложения на Android TV. Приложение на Android-телефоне служит пультом. Оба приложения подключаются напрямую к MQTT-брокеру. Home Assistant можно подключить по желанию.

## Установка и обновление

Скачайте APK для своего устройства из [GitHub Releases](https://github.com/pastukhov/hass-camoverlay/releases/latest).

| Устройство | APK | Минимальная версия Android |
| --- | --- | --- |
| Android TV | [CamOverlay-TV.apk](https://github.com/pastukhov/hass-camoverlay/releases/latest/download/CamOverlay-TV.apk) | 4.2 (API 17) |
| Android-телефон | [CamOverlay-Remote.apk](https://github.com/pastukhov/hass-camoverlay/releases/latest/download/CamOverlay-Remote.apk) | 8.0 (API 26) |

Откройте APK через системный установщик Android. Если ТВ позволяет устанавливать APK только с флешки, скопируйте на неё ТВ-сборку и откройте её в файловом менеджере телевизора. Для обновлений [откройте CamOverlay напрямую в Komi Store](https://komistore.app/app/?repo=pastukhov%2Fhass-camoverlay) и выберите нужный APK. В [Obtainium](https://github.com/ImranR98/Obtainium) добавьте `https://github.com/pastukhov/hass-camoverlay`. В Obtainium можно задать фильтр `CamOverlay-TV\.apk$` или `CamOverlay-Remote\.apk$`.

Устанавливайте обновления поверх текущей версии форка, чтобы сохранить настройки. Идентификатор приложения ТВ — `com.local.camoverlay.intercom`, пульта — `com.local.camoverlay.remote`.

## Подключение ТВ и телефона

1. Откройте CamOverlay на ТВ и разрешите **показ поверх других приложений**. Укажите адрес, порт и учётные данные MQTT-брокера, а также уникальный ID телевизора. Сохраните настройки и проверьте соединение с MQTT. Если телевизор требует отдельного разрешения на автозапуск, включите его в системных настройках.
2. Нажмите на ТВ **Показать QR для пульта**. Добавьте ТВ в CamOverlay Remote, отсканировав QR или введя MQTT ID вручную. Используйте отдельные учётные данные телефона. QR содержит адрес и порт брокера, признак TLS и ID телевизора.
3. Откройте на телефоне вкладку **Управление**, выберите телевизор и отправьте тестовую карточку. Ответ приложения подтверждает, что телевизор применил команду.

CamOverlay Remote управляет часами, затемнением фона, закреплёнными индикаторами, временными карточками и пресетами через [MQTT v2](docs/protocol/README.md). Для пересылки уведомлений нужно разрешение Android, TLS и права брокера на приватный топик. Подробности есть в [настройке пульта и прав доступа](remote/README.md).

## Подключение видео с домофона

Телевизор получает доверенный адрес HLS из retained-сообщения в топике `camoverlay/<device>/hls_origin`. Опубликуйте его как текст UTF-8, например `http://broker.example:19846`. Имя или IP хоста HLS должен совпадать с адресом настроенного MQTT-брокера. За видео телевизор обращается к HLS-серверу.

Карточки домофона и команды показа HLS публикуются без retain в топик `camoverlay/<device>/cmd`. Формат команд, права и статусы воспроизведения описаны в [руководстве по ТВ](android/README.md#mqtt-notices).

## Выпуск новой версии

Чтобы выпустить новую версию, отправьте тег вида `v1.3.2`. GitHub Actions запустит тесты, соберёт и подпишет оба APK прежними ключами и опубликует релиз. Версия обоих APK берётся из тега. Подробности есть в [руководстве по релизам](release/README.md).

## Документация

- [Настройка ТВ, MQTT v1 и локальная сборка](android/README.md)
- [Пульт Android, подключение и пересылка уведомлений](remote/README.md)
- [Топики MQTT v2, права и схемы сообщений](docs/protocol/README.md)
- [Сборка и публикация Android-релизов](release/README.md)
- [Исходная интеграция Home Assistant, примеры сервисов и скриншоты](docs/upstream.md#-русский)

[Лицензия MIT](LICENSE)
