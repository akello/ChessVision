# ChessVision Android

Некоммерческий проект полностью локального Android-приложения для распознавания физических шахматных партий в реальном времени. Цель: отображать виртуальную доску, формировать FEN/PGN, сохранять видео и позволять исправлять ошибки распознавания.

**Статус на 30.11.2026:** техническое исследование. Android-приложения, Gradle-конфигурации и включённой модели пока нет.

## Результат первого этапа

- [Архитектура и исследование](docs/ARCHITECTURE.md): актуальные ChessCam, ChessQ, recorder, модельный контракт, лицензии, варианты Android и Capacitor, состояние Mac.
- [Закреплённые upstream-артефакты](docs/UPSTREAM.md): версии, хеши, проверенные файлы исходников и бинарный контракт `.tflite`.
- [Проба LiteRT Android](docs/LITERT_PROBE.md): запуск модели в эмуляторе и численное сравнение с LiteRT.js.
- [План MVP](docs/ROADMAP.md): последовательность работ и критерии проверки.
- [Правила разработки](AGENTS.md).

Предварительный выбор — нативный Kotlin/Compose + CameraX + LiteRT. Выбор зависит от проверки запуска конкретного `.tflite` на Android и совместной работы CameraX `Preview` + `ImageAnalysis` + `VideoCapture` на целевых телефонах. OpenCV, chesslib и Room подключать лишь там, где подтверждена нужная функция и лицензия.

## Проверенные первоисточники

- [ChessCam](https://github.com/Pbatch/ChessCam) — веб-приложение, AGPL-3.0-only; старый URL [CameraChessWeb](https://github.com/Pbatch/CameraChessWeb) перенаправляет сюда.
- [ChessCamRecorder](https://github.com/Pbatch/ChessCamRecorder) / [@chesscam/recorder](https://www.npmjs.com/package/@chesscam/recorder) — библиотека трекинга, MIT.
- [ChessQ ChessCam](https://huggingface.co/PBatch23888/chessq-chesscam) — модель v2, PolyForm Noncommercial 1.0.0, с обязательным уведомлением автора.

Не следует считать лицензии кода, весов модели и обучающих данных одинаковыми. Перед включением сторонних файлов в репозиторий требуется сохранить их лицензионные тексты и уведомления.
