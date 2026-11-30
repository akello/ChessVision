# LiteRT Android probe

Исследовательский Java/Android проект для проверки ChessQ v2 на локальном LiteRT 2.4.0 CPU. `ProbeActivity` принимает нулевой RGBA `uint8 [1,320,320,4]` (тот же warm-up тензор, что в `ChessCamRecorder/src/vision/model.ts`) и синтетическую доску 8×8 с клетками 40×40 пикселей, оттенками 220/80 и alpha 255. Проба записывает выходы в `{blank,board}-{13,2,3}.bin` во внутренние файлы приложения. Она не использует камеру; приложение объявляет разрешение камеры для отдельной `CameraProbeActivity`. Сетевых вызовов нет.

Модель не хранится в Git. Поместить закреплённый файл из [UPSTREAM.md](../../docs/UPSTREAM.md) в `app/src/main/assets/chessq-v2.tflite`, проверить SHA-256. В `local.properties` указать `sdk.dir`, затем выполнить `./gradlew :app:assembleDebug`. Установить APK через `adb install -r app/build/outputs/apk/debug/app-debug.apk` и запустить `adb shell am start -n dev.chessvision.probe/.ProbeActivity`. Результат виден по тегу `ChessVisionProbe` в logcat. Эмулятор показывает совместимость операторов, но не скорость или нагрев на реальном телефоне.

Для веб-сравнения клонировать закреплённый ChessCamRecorder v0.4.2 в отдельный каталог и выполнить в нём `npm ci --ignore-scripts`. Скопировать туда `web-probe.html` как `probe.html`, а модель — как `probe-assets/model.tflite`. Запустить в этом каталоге `python3 -m http.server 8765 --bind 127.0.0.1`. Затем выполнить headless Chrome с `--virtual-time-budget=60000 --dump-dom http://127.0.0.1:8765/probe.html` и сохранить stdout в `web-output.html`. Страница использует только локальные LiteRT.js/WASM и модель.

Для каждого `fixture` из `blank`, `board` и `width` из `13`, `2`, `3` выгрузить файл из эмулятора: `adb exec-out run-as dev.chessvision.probe cat files/<fixture>-<width>.bin > <fixture>-<width>.bin`. Сложить шесть файлов в один каталог и запустить `python3 compare_outputs.py web-output.html <каталог>`. Допуск абсолютной ошибки — `10⁻⁵`. Проверенные значения записаны в [LITERT_PROBE.md](../../docs/LITERT_PROBE.md).

## Проба камеры и видео

После установки APK выдать разрешение `adb shell pm grant dev.chessvision.probe android.permission.CAMERA`. Запустить `adb shell am start -n dev.chessvision.probe/.CameraProbeActivity --ez no_inference true` для 30-секундной проверки Preview + ImageAnalysis + VideoCapture без LiteRT. Для проверки с моделью использовать `--ez no_inference false`; в этом режиме LiteRT работает на одном CPU-потоке. Дополнительный параметр `--ei duration_seconds 1800` задаёт 30 минут; допустимо от 1 до 1800 секунд, по умолчанию 30 секунд. Проба пишет MP4 без звука во внутренний файл `camera-probe.mp4` и выводит статистику под тегом `ChessVisionCameraProbe` в logcat. Экран должен быть разблокирован в момент запуска; затем приложение удерживает его включённым. Ориентация фиксируется как портретная; в конце записи анализ и камера останавливаются.

Для изучения файла: `adb exec-out run-as dev.chessvision.probe cat files/camera-probe.mp4 > camera-probe.mp4`. После проверки удалить приложение с его видео командой `adb uninstall dev.chessvision.probe`. Не использовать эту пробу для оценки распознавания ходов: она запускает модель на полном кадре, без ROI и трекера. Результаты физического телефона: [DEVICE_PROBE.md](../../docs/DEVICE_PROBE.md).

## Реальный сохранённый RGBA-вход

`ProbeActivity` теперь использует один CPU-поток. Для сравнения реального входа записать ровно 409600 байт в приватный `files/input.rgba` через `adb exec-in run-as dev.chessvision.probe sh -c 'cat > files/input.rgba' < input.rgba`. Запустить Activity с `--ez real_input true` после force-stop; получить `real-{13,2,3}.bin` через `run-as`. Проба печатает SHA-256 входа.

Для браузера положить тот же `input.rgba` в `probe-assets` рядом с моделью и открыть `probe.html?real`. Страница читает бинарный файл напрямую, проверяет размер и вычисляет SHA-256. Сохранить dump-dom в `web-output.html`; в каталоге Android-выходов сохранить исходный `input.rgba`. Запустить обычный `compare_outputs.py`: он автоматически выбирает реальный сценарий и проверяет SHA входа, все значения трёх тензоров и argmax 64 клеток. Никаких внешних загрузок эта страница не делает. Результат на физической доске: [INPUT_IMAGE_CHECK.md](../../docs/INPUT_IMAGE_CHECK.md).

Эксперимент масштаба и границ ROI: `roi-sweep.html` и `run-browser-probe.mjs`. Методика, локальная подготовка файлов и 82 результата: [ROI_SENSITIVITY.md](../../docs/ROI_SENSITIVITY.md).
