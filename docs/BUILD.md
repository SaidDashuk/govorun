# Сборка Говоруна

Разработка Саида Нигматулина.

## Android

Требуются JDK 21, Android SDK Platform 36 и Build Tools 36.0.0. Укажите JAVA_HOME и ANDROID_HOME. В Windows используйте gradlew.bat вместо ./gradlew.

```sh
./gradlew :shared:jvmTest :app:testDebugUnitTest :app:assembleDebug
```

Отладочная сборка находится в app/build/outputs/apk/debug. В Windows при наличии кириллицы в пути каталог сборки переносится в системный временный каталог. Точный путь покажет gradlew.bat printOutput. Для проверки APK используйте apksigner verify --verbose и установку adb install -r только на собственный тестовый телефон. Минимальная версия Android 9. Для теста двух телефонов нужна общая сеть Wi-Fi без изоляции клиентов.

Для получения четырёх экранов с тестовыми именами выполните `./gradlew :app:testDebugUnitTest -Pscreenshots --tests ru.govorun.intercom.ScreensTest` в каталоге с латинским путём. Используются Robolectric и обычные компоненты Compose. Данные и ключи телефона не копируются. Результат сохраняется в `app/build/screenshots`. Если рабочий каталог находится на другом диске, чем каталог сборки, для этой задачи используйте чистую копию в одном каталоге.

## iPhone

Требуются macOS, Xcode 26, JDK 21 и XcodeGen. Проверьте, что Android SDK доступен Gradle для конфигурации Android-модулей. Разрешите Xcode загрузить пакеты WebRTC и LiveKit. Библиотека GovorunCore собирается сценарием перед компиляцией Swift.

```sh
chmod +x gradlew
cd ios
xcodegen generate
open Govorun.xcodeproj
```

Для симулятора на Apple Silicon выберите iOS Simulator, для телефона укажите свою команду подписи, доступный Bundle ID и целевое устройство. В CI используется неподписанная сборка симулятора. Для публикации нужен отдельный профиль. Не храните ключи в репозитории.

## Тестовые документы

Публичные документы берутся из legal/public. При изменении условий обновите одновременно номер редакции, дату, строку version в Mesh.kt и тесты согласий. Для официального выпуска подготовьте реквизиты издателя отдельно.
