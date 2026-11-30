# Закреплённые источники

Проверено 30.11.2026. Сторонний код и веса не включены в Git-репозиторий ChessVision.

| Объект | Ревизия | SHA-256 локальной копии | Лицензия |
| --- | --- | --- | --- |
| ChessCam | [`edf122a994cbf1994f7d241e42dcf26709b744e7`](https://github.com/Pbatch/ChessCam/commit/edf122a994cbf1994f7d241e42dcf26709b744e7) (HEAD при проверке) | Не скачан | AGPL-3.0-only |
| ChessCamRecorder | [`v0.4.2` / `4e56faa778a42789f018a70f4e152c3aadb58267`](https://github.com/Pbatch/ChessCamRecorder/tree/v0.4.2) | Git commit фиксирует дерево; `LICENSE.md`: `18a7e3f58dcbb9697ed075a1a854680faaa12095d686e77b379d37e108f73feb` | MIT, Copyright (c) 2026 ChessCam |
| ChessQ v2 FP16 `.tflite` | [HF revision `88c6e78d5e88725d199e5cbb6aa19acf80e143f8`](https://huggingface.co/PBatch23888/chessq-chesscam/tree/88c6e78d5e88725d199e5cbb6aa19acf80e143f8), `chessq-chesscam-mnv4m-320-v2-fp16.tflite` | `a878e9c60a660fa68f5b00ccb6cd22cbbf91a0421448d0647bbce0d6e40f4cb2` | PolyForm Noncommercial 1.0.0 |
| Лицензия модели | Та же ревизия, `LICENSE` | `c0ea4a896d2c8c394b29f9427589996db826cd501c512279ff0ed3ef48fabbe5` | PolyForm Noncommercial 1.0.0 |
| Уведомления модели | Та же ревизия, `NOTICE` | `4139f2e05cc5544037a663d7feb1a52afd8ede20287a0a59914ea13977935314` | Обязательный notice и сведения о компонентах |

## Проверка исходников recorder 0.4.2

- `package.json`: единственная runtime-зависимость `@litertjs/core` 2.6.0; lockfile добавляет `@litertjs/wasm-utils` 2.6.0. У обеих в lockfile указана Apache-2.0. Dev-зависимости не нужны внутри Android-приложения.
- `src/vision/model.ts`: закреплён тот же HF revision и файл v2; выходы различаются по длине, а не номеру; `toUpdate` переставляет клетки из FEN-порядка `a8…h1` во внутренний `a1…h8` и переводит классы через `LABEL_MAP`. Предобработка использует canvas RGBA 320×320 с растяжением без сохранения пропорций.
- `src/vision/board.ts`: робастная гомография по предсказанным центрам; хороший fit требует минимум 40 клеток, sigma ≤0,6 клетки и выпуклый контур. `src/vision/autoCrop.ts`: поиск по полному кадру, повторный анализ предложенного crop, сопровождение ROI и сброс после потери.
- `src/vision/bayesianTracker.ts` и `beamTracker.ts`: вероятностный учёт легальных ходов и нескольких историй; параметры v2 `temperature=3.0`, `evidenceWeight=2.5`, `width=4`, `horizon=10` секунд. `src/recorder.ts`: до 4 анализируемых кадров/с по умолчанию; выдаёт полную историю после исправления.
- `src/rules`, `src/chess`: собственные правила, SAN/FEN/PGN; `src/vision/replay.ts` и `*.test.ts` дают исходную базу для тестов паритета порта.
- Браузерные части `worker.ts`, `model.ts` (DOM/OffscreenCanvas), `video.ts` и таймер в `recorder.ts` на Android напрямую не работают. Геометрию, трекер, правила и replay можно портировать с MIT-атрибуцией.

## Проверка бинарной модели

Прочитан FlatBuffer заголовок `.tflite`: идентификатор `TFL3`, schema version 3. Реальные тензоры первого subgraph:

| Направление | Индекс | Форма | TFLite TensorType |
| --- | ---: | --- | --- |
| Вход | 0 | `[1,320,320,4]` | `UINT8` (enum 3) |
| Выход | 734 | `[1,64,13]` | `FLOAT32` (enum 0) |
| Выход | 735 | `[1,64,2]` | `FLOAT32` (enum 0) |
| Выход | 736 | `[1,64,3]` | `FLOAT32` (enum 0) |

Это проверка метаданных файла. Позднее совместимость операторов и численное соответствие на двух синтетических входах подтверждены в [LITERT_PROBE.md](LITERT_PROBE.md); работа вместе с камерой и видео на телефоне подтверждена в [DEVICE_PROBE.md](DEVICE_PROBE.md). Эталонные реальные шахматные кадры ещё нужны для проверки качества распознавания.

## Условия распространения

### Добавление Nano V6, 30.11.2026

Официальный индекс автора: `joelseytre/chessq-lite`, ревизия `253a517920a3601a06f93b0bfb02b3fee96fc35f`. Для рабочего Android выбрана `cq-nano-384-v6-onnx-int8-r1.onnx`, ревизия файла `e0eb22a7f59040f60af1d09f7036c26c4bd0911d`, SHA-256 `e6633a41da9b4b8ba90abc21a43d860f05b7c232471d164a932cb92d383e86b0`, 12 194 069 байт. Вход float32 RGB `[1,3,384,384]`, антиалиасинг bilinear, ImageNet normalization; выход logits `[1,64,13]`, без геометрии. Полный контракт сохранён в [third_party/chessq-nano-v6/contract.json](../third_party/chessq-nano-v6/contract.json).

Также локально проверена Lite V6 INT8: ревизия `a0393fdd5a7dfafd1a6d91e0d9b7c50aeacff025`, SHA-256 `b5469a816bbc0c0574c4c02da6aff95286b1e3c90cb233e4e3d8750e1eed6e51`, 35 905 331 байт, вход 644×644; в APK не включена. [Сравнение](BISHOP_NANO_FIX.md).

Nano V6 — PolyForm Noncommercial 1.0.0, Required Notice: Copyright (c) 2026 Joël Seytre. Сохранены LICENSE, NOTICE и Apache-2.0 для исходного MobileNetV4 в `third_party/chessq-nano-v6` и assets. ONNX Runtime Android закреплён на 1.30.0, лицензия MIT; происхождение уведомлений зафиксировано в [SOURCE.md](../third_party/onnxruntime/SOURCE.md). Новые веса скачаны локально, пользовательские изображения никуда не отправлялись.

`NOTICE` модели содержит строку `Required Notice: Copyright (c) 2026 Joël Seytre.` Полный `LICENSE` требует передавать получателю текст условий или ссылку на них и все строки `Required Notice:`. `NOTICE` также называет исходные MobileNetV4 веса Apache-2.0 и атрибуцию части обучающих данных. Перед упаковкой приложения включить точные `LICENSE` и `NOTICE`; новое обучение на этих данных не планируется.
