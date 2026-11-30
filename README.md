# ChessVision Android

Некоммерческий проект полностью локального Android-приложения для распознавания физических шахматных партий в реальном времени. Цель: отображать виртуальную доску, формировать FEN/PGN, сохранять видео и позволять исправлять ошибки распознавания.

**Статус на 30.11.2026:** нативный MVP начат. Первый APK на Kotlin/Compose показывает CameraX preview, запускает ChessQ локально и позволяет вручную начать и остановить локальную запись MP4. Распознавание доски и ходов, виртуальная доска, FEN/PGN и правки ещё не подключены. Отдельная исследовательская проба остаётся в `experiments/litert-probe`.

## Сборка и запуск

Нужны Android Studio/SDK и JDK 21. Загрузить закреплённую модель из [ChessQ v2](docs/UPSTREAM.md) в `app/src/main/assets/chessq-v2.tflite` (файл исключён из Git):

```sh
curl -L --fail --output app/src/main/assets/chessq-v2.tflite 'https://huggingface.co/PBatch23888/chessq-chesscam/resolve/88c6e78d5e88725d199e5cbb6aa19acf80e143f8/chessq-chesscam-mnv4m-320-v2-fp16.tflite'
shasum -a 256 app/src/main/assets/chessq-v2.tflite
./gradlew :app:assembleDebug
```

Ожидаемый SHA-256: `a878e9c60a660fa68f5b00ccb6cd22cbbf91a0421448d0647bbce0d6e40f4cb2`; сборка также проверяет его. APK: `app/build/outputs/apk/debug/app-debug.apk`. Модель и её полные [LICENSE](third_party/chessq/LICENSE) и [NOTICE](third_party/chessq/NOTICE) входят в APK. Приложению нужен только доступ к камере; сетевого разрешения нет. Видео сохраняется во внутреннем каталоге приложения `files/recordings` и удаляется вместе с приложением.

## Результат первого этапа

- [Архитектура и исследование](docs/ARCHITECTURE.md): актуальные ChessCam, ChessQ, recorder, модельный контракт, лицензии, варианты Android и Capacitor, состояние Mac.
- [Закреплённые upstream-артефакты](docs/UPSTREAM.md): версии, хеши, проверенные файлы исходников и бинарный контракт `.tflite`.
- [Проба LiteRT Android](docs/LITERT_PROBE.md): запуск модели в эмуляторе и численное сравнение с LiteRT.js.
- [Проверка на телефоне](docs/DEVICE_PROBE.md): CameraX, инференс, 30-минутная запись MP4 и обнаруженный сбой двухпоточного LiteRT.
- [База паритета трекера](docs/TRACKER_PARITY.md): результаты upstream-тестов и сценарии для будущего Kotlin-порта.
- [План MVP](docs/ROADMAP.md): последовательность работ и критерии проверки.
- [Правила разработки](AGENTS.md).

Для MVP выбран нативный Kotlin/Compose + CameraX + LiteRT. Запуск `.tflite` и одновременная работа CameraX `Preview` + `ImageAnalysis` + `VideoCapture` подтверждены в исследовательской 30-минутной пробе на одном телефоне. Следующий шаг приложения — локализация доски и паритетный перенос трекера. OpenCV, chesslib и Room подключать там, где подтверждена нужная функция и лицензия.

## Проверенные первоисточники

- [ChessCam](https://github.com/Pbatch/ChessCam) — веб-приложение, AGPL-3.0-only; старый URL [CameraChessWeb](https://github.com/Pbatch/CameraChessWeb) перенаправляет сюда.
- [ChessCamRecorder](https://github.com/Pbatch/ChessCamRecorder) / [@chesscam/recorder](https://www.npmjs.com/package/@chesscam/recorder) — библиотека трекинга, MIT.
- [ChessQ ChessCam](https://huggingface.co/PBatch23888/chessq-chesscam) — модель v2, PolyForm Noncommercial 1.0.0, с обязательным уведомлением автора.

Не следует считать лицензии кода, весов модели и обучающих данных одинаковыми. Перед включением сторонних файлов в репозиторий требуется сохранить их лицензионные тексты и уведомления.
