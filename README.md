# ChessVision Android

Некоммерческий проект полностью локального Android-приложения для распознавания физических шахматных партий в реальном времени. Цель: отображать виртуальную доску, формировать FEN/PGN, сохранять видео и позволять исправлять ошибки распознавания.

**Статус на 30.11.2026:** нативный MVP начат. APK на Kotlin/Compose показывает CameraX preview, находит область доски, запускает ChessQ локально и записывает MP4 по нажатию. Виртуальная доска и FEN строятся из истории ходов; прогноз модели показан отдельно. Вероятностный трекер с несколькими историями и chesslib проверяет легальные ходы и может пересматривать показанные ходы; поле SAN позволяет исправить историю вручную. Для фигур подключена ChessQ Nano V6 через ONNX Runtime; ChessCam v2/LiteRT находит геометрию доски, OpenCV проверяет её на последующих кадрах. Восстановлен ранее пропущенный Be2; ложные подтверждения g3/Nh4 подавлены проверкой занятости внутри трекера. После исправления локализации Bd3 держался 114 секунд без исчезновений и посторонних ходов. На физических Nc5/Re1 проверено и исправлено восстановление после перекрытия рукой; ложных ходов в этой проверке нет. Короткая запись видео вместе с распознаванием проверена на Nxd3/cxd3/Re8: около 3 мин 10 с без ложных ходов, MP4 полностью декодирован. Качество полной партии ещё не подтверждено. Сохранение партии после перезапуска и экспорт PGN ещё не реализованы.

## Сборка и запуск

Нужны Android Studio/SDK и JDK 21. Загрузить закреплённые модели. Геометрия — из [ChessQ v2](docs/UPSTREAM.md) в `app/src/main/assets/chessq-v2.tflite` (файл исключён из Git):

```sh
curl -L --fail --output app/src/main/assets/chessq-v2.tflite 'https://huggingface.co/PBatch23888/chessq-chesscam/resolve/88c6e78d5e88725d199e5cbb6aa19acf80e143f8/chessq-chesscam-mnv4m-320-v2-fp16.tflite'
shasum -a 256 app/src/main/assets/chessq-v2.tflite
curl -L --fail --output app/src/main/assets/chessq-nano-v6.onnx 'https://huggingface.co/joelseytre/chessq-lite/resolve/e0eb22a7f59040f60af1d09f7036c26c4bd0911d/cq-nano-384-v6-onnx-int8-r1.onnx'
shasum -a 256 app/src/main/assets/chessq-nano-v6.onnx
./gradlew :app:assembleDebug
```

SHA-256 Nano V6: `e6633a41da9b4b8ba90abc21a43d860f05b7c232471d164a932cb92d383e86b0`. Контракт и лицензии — [third_party/chessq-nano-v6](third_party/chessq-nano-v6/contract.json). Веса исключены из Git, обе модели проверяются при сборке. ONNX Runtime 1.30.0 и его [уведомления](third_party/onnxruntime/SOURCE.md) включены в APK.

SHA-256 ChessCam v2: `a878e9c60a660fa68f5b00ccb6cd22cbbf91a0421448d0647bbce0d6e40f4cb2`; сборка также проверяет его. APK: `app/build/outputs/apk/debug/app-debug.apk`. Модель и её полные [LICENSE](third_party/chessq/LICENSE) и [NOTICE](third_party/chessq/NOTICE), лицензии [MIT recorder](third_party/recorder/LICENSE), [chesslib](third_party/chesslib/LICENSE) и [Commons Lang](third_party/commons-lang3/LICENSE) с [NOTICE](third_party/commons-lang3/NOTICE) входят в APK. Приложению нужен только доступ к камере; сетевого разрешения нет. Видео сохраняется во внутреннем каталоге приложения `files/recordings` и удаляется вместе с приложением.

## Результат первого этапа

- [Архитектура и исследование](docs/ARCHITECTURE.md): актуальные ChessCam, ChessQ, recorder, модельный контракт, лицензии, варианты Android и Capacitor, состояние Mac.
- [Закреплённые upstream-артефакты](docs/UPSTREAM.md): версии, хеши, проверенные файлы исходников и бинарный контракт `.tflite`.
- [Проба LiteRT Android](docs/LITERT_PROBE.md): запуск модели в эмуляторе и численное сравнение с LiteRT.js.
- [Проверка на телефоне](docs/DEVICE_PROBE.md): CameraX, инференс, 30-минутная запись MP4 и обнаруженный сбой двухпоточного LiteRT.
- [База паритета трекера](docs/TRACKER_PARITY.md): результаты upstream-тестов и сценарии проверки текущего Kotlin-порта и будущего BeamTracker.
- [Первая реальная доска](docs/LIVE_BOARD_TEST.md): найденная область, ошибочная автоматическая запись `Nf3 e5` и проверенная ручная коррекция `e4 e5`.
- [Проверка входного изображения](docs/INPUT_IMAGE_CHECK.md): точный поворот, RGBA-тензор, ROI и обнаруженные ошибки координат модели.
- [Чувствительность к ROI](docs/ROI_SENSITIVITY.md): 82 варианта на одном кадре; расширение области до ×1,4 дало 64/64 правильных клеток.
- [Широкий ROI на телефоне](docs/ROI_SEQUENCE.md): 80 парных кадров, 73/80 правильных позиций и устойчивое `e4 e5`; по результату ROI ×1,4 включён в основной pipeline; [новые ходы d4 и exd4 распознаны](docs/WIDE_ROI_MAIN_TEST.md).
- [Исправление Qxd4](docs/QUEEN_RECOGNITION_FIX.md): причина ошибки, выбор полного кадра с резервным ROI и проверка реального Nc6.
- [Фильтр предварительных ходов](docs/PROVISIONAL_MOVE_FILTER.md): ложный Qd1 подавлен проверкой занятости клеток; настоящий возврат ферзя проверен на телефоне.
- [Проверка следующих ходов](docs/FOLLOWUP_MOVE_TEST.md): Nf6, Nc3, Bb4, Nf3 и O-O распознаны без посторонних предложений на проверенном отрезке.
- [Устойчивость предварительных ходов](docs/PROVISIONAL_STABILITY.md): проверенный кандидат сохраняется при краткой неопределённости до секунды; строгая проверка новых кандидатов сохранена, все 33 теста проходят.
- [Повторная проверка Be2/d6 — не пройдена](docs/STABILITY_FOLLOWUP.md): модель пропускает Be2, появляются ложные предложения и неверная подтверждённая история. Удержание кандидатов не решает эти ошибки; сохранены данные для воспроизведения.
- [Исправление Be2 и сравнение моделей](docs/BISHOP_NANO_FIX.md): Nano/Lite V6 проверены на тех же кадрах, Nano V6 установлен; добавлена защита подтверждений внутри трекера.
- [Следующие ходы с Nano V6](docs/NANO_FOLLOWUP_MOVES.md): Bxc3, bxc3, Nxe4, Bd3 распознаны без посторонних ходов; выявлены исчезновения Bd3 при потере пригодной геометрии; исправление описано ниже.
- [Исправление локализации Bd3](docs/BOARD_LOCALIZATION_STABILITY.md): OpenCV проверяет найденную доску на свежих кадрах при сбоях fit v2; фильтры ложных ходов сохранены. Лицензия и исходники — [OpenCV 4.12.0](third_party/opencv/README.md).
- [Восстановление после перекрытия рукой](docs/OPTICAL_HAND_RECOVERY.md): физические Nc5/Re1, выявленный дефект удаления опоры и успешная повторная проверка после исправления.
- [Ходы при параллельной записи видео](docs/OPTICAL_VIDEO_MOVES.md): три новых полухода, завершённый MP4 и полное декодирование 5690 кадров.
- [План MVP](docs/ROADMAP.md): последовательность работ и критерии проверки.
- [Правила разработки](AGENTS.md).

Для MVP выбран нативный Kotlin/Compose + CameraX + LiteRT. Запуск `.tflite` и одновременная работа CameraX `Preview` + `ImageAnalysis` + `VideoCapture` подтверждены в исследовательской 30-минутной пробе на одном телефоне. Поиск доски и BeamTracker подключены; На 80 реальных кадрах покадровый результат совпал с upstream, включая ошибку `Nf3 e5`. Поворот и RGBA проверены, выходы Android и LiteRT.js на одном реальном входе совпали в допуске 10⁻⁵. Основной pipeline предпочитает полный кадр при хорошем fit и использует ROI ×1,4 как резерв. На телефоне Qxd4 и Nc6 подтвердились правильно после исправления нестабильности хода ферзя. Следующий шаг — проверка новых физических ходов и разных положений камеры; полный replay-паритет остаётся открытым. OpenCV и Room подключать там, где подтверждена нужная функция и лицензия.

## Проверенные первоисточники

- [ChessCam](https://github.com/Pbatch/ChessCam) — веб-приложение, AGPL-3.0-only; старый URL [CameraChessWeb](https://github.com/Pbatch/CameraChessWeb) перенаправляет сюда.
- [ChessCamRecorder](https://github.com/Pbatch/ChessCamRecorder) / [@chesscam/recorder](https://www.npmjs.com/package/@chesscam/recorder) — библиотека трекинга, MIT.
- [ChessQ ChessCam](https://huggingface.co/PBatch23888/chessq-chesscam) — модель v2, PolyForm Noncommercial 1.0.0, с обязательным уведомлением автора.

Не следует считать лицензии кода, весов модели и обучающих данных одинаковыми. Перед включением сторонних файлов в репозиторий требуется сохранить их лицензионные тексты и уведомления.
