# Исследование и архитектура ChessVision Android

Дата проверки: **30 ноября 2026**. Это проектное решение для MVP. Исполнение модели и 30-минутная одновременная запись видео подтверждены на одном Android-телефоне; качество распознавания шахматной партии ещё не проверено. Ссылки ведут на первоисточники; версии upstream могут измениться.

## 1. Что есть в upstream

| Компонент | Актуальное состояние | Использование |
| --- | --- | --- |
| [ChessCam](https://github.com/Pbatch/ChessCam), прежний [CameraChessWeb](https://github.com/Pbatch/CameraChessWeb) | TypeScript/React/Vite PWA, `AGPL-3.0-only`; `package.json` зависит от `@chesscam/recorder ^0.4.2` и LiteRT.js 2.6.0. Работает в браузере, офлайн после первой загрузки. | Референс поведения и UX. Прямой перенос кода только после решения по AGPL. |
| [ChessCamRecorder](https://github.com/Pbatch/ChessCamRecorder) / [npm](https://www.npmjs.com/package/@chesscam/recorder) | Отдельная MIT-библиотека, извлечённая из `src/vision` и `src/chess` ChessCam на commit `880c130`. Исходники закреплены как [v0.4.2](UPSTREAM.md), commit `4e56faa…`. | Для Capacitor можно использовать непосредственно; для Kotlin портировать трекер с паритетными тестами. |
| [ChessQ ChessCam](https://huggingface.co/PBatch23888/chessq-chesscam) | Актуальная MobileNetV4 Conv-M v2, `chessq-chesscam-mnv4m-320-v2-fp16.tflite`, около 24 МБ. Модель и её лицензия отдельны от npm-пакета. | Выбрана для локального LiteRT Android после проверки операторов, тензоров и 30-минутной пробы. |

Источники: [ChessCam package.json](https://github.com/Pbatch/ChessCam/blob/main/package.json), [лицензия ChessCam](https://github.com/Pbatch/ChessCam/blob/main/LICENSE.md), [README recorder](https://github.com/Pbatch/ChessCamRecorder), [лицензия recorder](https://github.com/Pbatch/ChessCamRecorder/blob/main/LICENSE.md), [карточка модели](https://huggingface.co/PBatch23888/chessq-chesscam).

По README recorder библиотека сама находит область доски, отслеживает её, читает до 4 кадров/с по умолчанию, исправляет ранее выданные ходы и выдаёт полную обновлённую историю. Публичные API включают `createRecorder`, `loadModel`, `readPosition`, `BeamTracker`, шахматные правила и `replay`. `Game` содержит `moves`, `fen`, `start`, `lastMove`, `times`; есть `setGame` для правок и `setRoi` для ручной области. Библиотека основана на DOM `<video>`, Web Worker и LiteRT.js; на JVM её нельзя подключить как есть. [Источник](https://github.com/Pbatch/ChessCamRecorder#readme).

Исходники и тесты recorder v0.4.2 просмотрены локально; список файлов, зависимостей и алгоритмов записан в [UPSTREAM.md](UPSTREAM.md). Паритет Kotlin-порта ещё не проверен, потому что сам порт не начинался.

## 2. Контракт модели

Для **v2** из [карточки модели](https://huggingface.co/PBatch23888/chessq-chesscam#input-and-output):

| Тензор | Форма / тип | Значение |
| --- | --- | --- |
| Вход | `uint8 [1,320,320,4]` | RGBA, изображение масштабируется до 320×320 **без** сохранения пропорций; нормализация внутри модели. Порядок каналов и поворот сверять на эталонных кадрах. |
| Классы | `float32 [1,64,13]` | Softmax вероятности в порядке клеток FEN `a8…h1`, классы `. P N B R Q K p n b r q k`. |
| Attention | `float32 [1,64,2]` | Нормированные `(x,y)` внимания для каждой клетки; годится для направления, **не** для точных центров клеток. |
| Position head, только v2 | `float32 [1,64,3]` | Нормированные `(x,y)` центра клетки и стандартное отклонение; координаты могут выходить за `[0,1]`, если клетка вне кадра. |

Порядок выходов зависит от runtime; различать по форме. Версия v1 не имеет position head и требует заранее обрезанную доску. В v2 по предсказанным центрам ChessCam оценивает гомографию: для уверенного поиска нужны минимум 40 согласованных клеток и медианная неопределённость не более 0,6 размера клетки. Это описание upstream, а не готовая Android-реализация. Вероятности избыточно уверенные; в веб-трекере применяется `softmax(log p / 3.0)` с весом свидетельства 2.5. [Источник](https://huggingface.co/PBatch23888/chessq-chesscam#input-and-output).

Файл `.safetensors` — checkpoint для PyTorch и не подходит для непосредственного исполнения LiteRT Android. Загруженный `.tflite` проверен на уровне FlatBuffer: реальные формы и типы совпали с карточкой; см. [UPSTREAM.md](UPSTREAM.md). Запуск через Android LiteRT 2.4.0 CPU в эмуляторе и сравнение с LiteRT.js прошли, см. [LITERT_PROBE.md](LITERT_PROBE.md). Указанные на карточке ~103 мс на Pixel 7a измерены в Chrome/LiteRT.js CPU, а не на Android LiteRT и не одновременно с записью видео. [Источник](https://huggingface.co/PBatch23888/chessq-chesscam#speed).

## 3. Лицензии и происхождение

| Объект | Условия | Решение |
| --- | --- | --- |
| Веб-приложение ChessCam | [AGPL-3.0-only](https://github.com/Pbatch/ChessCam/blob/main/LICENSE.md) | Считать код веб-приложения отдельным от MIT-библиотеки. При копировании/переработке соблюдать AGPL и решить лицензию всего производного продукта. |
| Recorder | [MIT](https://github.com/Pbatch/ChessCamRecorder/blob/main/LICENSE.md), Copyright (c) 2026 ChessCam | Допустим кандидат для порта с сохранением текста лицензии и copyright. Проверить закреплённую версию и её зависимости. |
| ChessQ weights | [PolyForm Noncommercial 1.0.0](https://huggingface.co/PBatch23888/chessq-chesscam), Required Notice: Copyright (c) 2026 Joël Seytre | Некоммерческое использование соответствует заявленной цели, но перед распространением сверить полный текст лицензии и notices в репозитории модели; разместить необходимые уведомления в приложении и дистрибутиве. |
| LiteRT.js | [Apache-2.0](https://github.com/google-ai-edge/LiteRT); по README recorder модель загружается отдельно | Для Android использовать отдельный LiteRT runtime с его собственными условиями. |

Успех некоммерческого проекта сам по себе не делает AGPL-код или модель свободными от обязательств. Лицензии обучающих датасетов также неодинаковы; план не включает их копирование или дообучение. Окончательную лицензию **нашего** репозитория пока не выбирать до решения о включаемом коде и файлах.

## 4. Архитектурное решение ADR-001: нативный MVP

**Статус:** принято 30.11.2026 для начала MVP после проверки модели и 30-минутной совместной записи на телефоне. Качество распознавания и перенос трекера проверять в ходе реализации. Код ChessCam AGPL в нативный проект не копировать; MIT recorder портировать с атрибуцией после фикстур паритета. Модель ChessQ упаковывать только с её PolyForm Noncommercial LICENSE и NOTICE.

```text
CameraX Preview ───────────────────────────────> Compose UI
       │
       ├─ ImageAnalysis → RGBA/rotation/ROI → LiteRT v2 → observation
       │                                              │
       │                               ROI + orientation + BeamTracker
       │                                              │
       │                                confirmed game / corrections
       │                                              │
       │                                 chess rules → FEN / PGN → Room
       │                                              │
       └─ VideoCapture → local MP4 ───────────────────┘
```

Слои: `camera` (Preview, ImageAnalysis, VideoCapture и время кадра); `vision` (предобработка, runtime, ROI, ориентация); `game` (порт MIT-трекера и шахматные правила); `data` (Room, ссылка на MP4, версии истории); `ui` (Compose, виртуальная доска, правки, экспорт). Между слоями — данные наблюдения клеток и событий партии, без Android-зависимостей внутри трекера. Все ресурсы для инференса включать в пакет приложения, чтобы первый запуск работал без интернета.

Первый срез реализован в `app/`: `CameraSession` связывает три CameraX use cases и запускает анализ не чаще 4 раз/с на отдельном потоке; `ChessQEngine` проверяет формы/типы тензоров и возвращает сырые выходы по форме, используя один CPU-поток; Compose-экран показывает preview и статус, позволяет включить MP4 во внутреннем хранилище. ROI, ориентация шахматной доски, трекер и FEN/PGN ещё не реализованы. Модель исключена из Git, но проверенный файл включается в локальный APK вместе с полными LICENSE/NOTICE. Версии сборки и библиотек закреплены в Gradle. [Документация Compose](https://developer.android.com/develop/ui/compose/setup-compose-dependencies-and-compiler), [документация CameraX](https://developer.android.com/media/camera/camerax/architecture).

Для шахматных правил оценить [chesslib](https://github.com/bhlangonijr/chesslib) (Apache-2.0) отдельно: не менять механику трекера без сравнения его ходов с upstream на одинаковых последовательностях вероятностей. OpenCV пригоден для гомографии/геометрии, если перенос алгоритма поиска ROI этого требует; подключать после прототипа. Room — для метаданных/истории, видео хранить как файл с URI/путём. Сохранять сырые выводы модели в тестовых фикстурах, а не постоянно в пользовательском хранилище.

Камера: [CameraX](https://developer.android.com/media/camera/camerax/architecture) допускает сочетание use cases, но поддержка конкретной комбинации зависит от устройства. [VideoCapture](https://developer.android.com/media/camera/camerax/video-capture) поддерживает запись в локальный файл. Комбинация `Preview + ImageAnalysis + VideoCapture` и локальный MP4 проверены 30-минутной пробой на HONOR VER-N49, см. [DEVICE_PROBE.md](DEVICE_PROBE.md). Для MVP пока выбрать один CPU-поток LiteRT: двухпоточный запуск в совместной пробе завершился native crash. Требуются другие устройства и измерение расхода батареи без зарядки. При перегрузке снижать частоту анализа, сохраняя непрерывность видео; не блокировать поток камеры инференсом.

Ручная правка должна менять авторитетную последовательность ходов и заново выводить FEN/PGN для следующих полуходов. Видео остаётся независимым свидетельством, привязанным по монотонным временным меткам. Не строить PGN простым дописыванием нового хода: upstream может пересмотреть ранний ход.

## 5. Сравнение с Capacitor

| Критерий | Нативный Kotlin/Compose | Capacitor + веб-ядро |
| --- | --- | --- |
| Переиспользование recorder | Порт MIT-логики, тесты паритета | Непосредственный npm-пакет и браузерный LiteRT.js |
| Камера + параллельное видео | CameraX с явной проверкой use cases | Нужен Android-плагин/мост для надёжной записи MP4 и подачи кадров в WebView; проверить потери кадров и синхронизацию |
| Полностью локальный первый запуск | Поставить `.tflite` как asset | Поставить модель и WASM локально; дефолтный `loadModel()` скачивает модель с Hugging Face, runtime может идти с CDN |
| Производительность | Потенциально меньше накладных расходов, но замер обязателен | Есть референс браузерной работы; WebView и медиа-bridge добавляют риск |
| Лицензия | Можно портировать MIT recorder отдельно от AGPL UI | Переиспользование самого ChessCam UI вовлекает AGPL; отдельный UI + MIT recorder требует меньше заимствований |

Для MVP выбран нативный путь ради управления видеозаписью, жизненным циклом камеры и локальными файлами. [Capacitor Android](https://capacitorjs.com/docs/android) предоставляет WebView и мост к Kotlin/Java через плагины; наличие отдельного API `recordVideo` не подтверждает одновременную передачу кадров в recorder, поэтому эту комбинацию надо испытать отдельно. Если эксперимент с LiteRT Android выявит неподдерживаемые операторы или неприемлемую скорость, резервный путь — Capacitor с локальными model/WASM assets и нативным видеоплагином. Не принимать окончательное решение на основании браузерного бенчмарка.

## 6. Проверка локального Mac

Проверено 30.11.2026: macOS 26.6.2 arm64; Android Studio установлена в `/Applications`; JBR/OpenJDK 21.0.11; SDK в `~/Library/Android/sdk`, платформы `android-35` и `android-37.0`, build-tools `34.0.0` и `36.0.0`, system image `android-37.2`; `adb` 37.0.1; Node 26.5.0, npm 11.17.0; Git 2.54.0; кэш Gradle wrapper 9.7.1. Глобальных `gradle` и `sdkmanager` в PATH нет — Gradle wrapper проекта будет достаточен после создания. Xcode не нужен Android-проекту.

Первый вызов `adb devices -l` в sandbox не запустил локальный daemon (`smartsocket listener: Operation not permitted`). После разрешённого запуска ADB проверены эмулятор и физический телефон; пробное Android-приложение собрано Gradle wrapper и запущено на обоих, см. [LITERT_PROBE.md](LITERT_PROBE.md) и [DEVICE_PROBE.md](DEVICE_PROBE.md). Обычный sandbox shell не разрешил DNS к GitHub; после разрешённого сетевого вызова recorder v0.4.2 и модель загружены во временный каталог для исследования. Они не добавлены в Git.

## 7. Дальнейшие проверки во время реализации

1. Выполнено: закрепить recorder и модель, сохранить SHA-256, лицензии и notices; просмотреть реальные `src`-файлы, тесты и runtime-зависимости. См. [UPSTREAM.md](UPSTREAM.md).
2. Выполнено на эмуляторе и физическом телефоне: LiteRT Interpreter CPU, совместимость операторов и сравнение двух детерминированных RGBA-входов с LiteRT.js. См. [LITERT_PROBE.md](LITERT_PROBE.md) и [DEVICE_PROBE.md](DEVICE_PROBE.md). Реальные шахматные кадры остаются открытыми.
3. 30-минутная проба CameraX с тремя use cases выполнена на одном телефоне: MP4, ~3,75 инференса/с и температура батареи до 42 °C. Проверить на втором телефоне, измерить расход батареи без зарядки и качество реальных шахматных кадров.
4. Тесты закреплённого upstream пройдены (171 из 171); сценарии будущего паритета перечислены в [TRACKER_PARITY.md](TRACKER_PARITY.md). Перед Kotlin-портом зафиксировать машинные фикстуры с полной историей после каждого кадра, включая автоисправления.
5. После этих ворот уточнить зависимости, лицензию собственного дистрибутива и финальный ADR.
