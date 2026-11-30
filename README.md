# ChessVision Android

Некоммерческий проект полностью локального Android-приложения для распознавания физических шахматных партий в реальном времени. Цель: отображать виртуальную доску, формировать FEN/PGN, сохранять видео и позволять исправлять ошибки распознавания.

**Статус на 30.11.2026:** техническое исследование. MVP-приложение ещё не создавалось; в `experiments/litert-probe` есть отдельная Android-проба с локальной моделью, камерой и видеозаписью до 30 минут. Файл модели не хранится в Git.

## Результат первого этапа

- [Архитектура и исследование](docs/ARCHITECTURE.md): актуальные ChessCam, ChessQ, recorder, модельный контракт, лицензии, варианты Android и Capacitor, состояние Mac.
- [Закреплённые upstream-артефакты](docs/UPSTREAM.md): версии, хеши, проверенные файлы исходников и бинарный контракт `.tflite`.
- [Проба LiteRT Android](docs/LITERT_PROBE.md): запуск модели в эмуляторе и численное сравнение с LiteRT.js.
- [Проверка на телефоне](docs/DEVICE_PROBE.md): CameraX, инференс, 30-минутная запись MP4 и обнаруженный сбой двухпоточного LiteRT.
- [База паритета трекера](docs/TRACKER_PARITY.md): результаты upstream-тестов и сценарии для будущего Kotlin-порта.
- [План MVP](docs/ROADMAP.md): последовательность работ и критерии проверки.
- [Правила разработки](AGENTS.md).

Предварительный выбор — нативный Kotlin/Compose + CameraX + LiteRT. Запуск конкретного `.tflite` и совместная работа CameraX `Preview` + `ImageAnalysis` + `VideoCapture` подтверждены 30-минутной пробой на одном телефоне. До MVP нужны реальные шахматные кадры, паритет трекера и проверки на других устройствах. OpenCV, chesslib и Room подключать лишь там, где подтверждена нужная функция и лицензия.

## Проверенные первоисточники

- [ChessCam](https://github.com/Pbatch/ChessCam) — веб-приложение, AGPL-3.0-only; старый URL [CameraChessWeb](https://github.com/Pbatch/CameraChessWeb) перенаправляет сюда.
- [ChessCamRecorder](https://github.com/Pbatch/ChessCamRecorder) / [@chesscam/recorder](https://www.npmjs.com/package/@chesscam/recorder) — библиотека трекинга, MIT.
- [ChessQ ChessCam](https://huggingface.co/PBatch23888/chessq-chesscam) — модель v2, PolyForm Noncommercial 1.0.0, с обязательным уведомлением автора.

Не следует считать лицензии кода, весов модели и обучающих данных одинаковыми. Перед включением сторонних файлов в репозиторий требуется сохранить их лицензионные тексты и уведомления.
