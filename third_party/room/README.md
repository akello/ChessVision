# Room / AndroidX SQLite / KSP

Проверено 03.12.2026. Используются бинарные зависимости без копирования исходников:

- Room runtime/compiler **2.8.5**, AndroidX SQLite/SQLite Framework **2.6.2** — Apache-2.0, Android Open Source Project.
- Kotlin Symbol Processing **2.3.15** — Apache-2.0, Google; только инструмент сборки.

Официальные источники: [Room releases](https://developer.android.com/jetpack/androidx/releases/room),
[Room guide](https://developer.android.com/training/data-storage/room),
[AGP built-in Kotlin](https://developer.android.com/build/migrate-to-built-in-kotlin),
[KSP 2.3.15](https://github.com/google/ksp/releases/tag/2.3.15).

Лицензии проверены по POM скачанных артефактов и `META-INF/androidx/**/LICENSE.txt`
в AAR. `LICENSE` — неизменённый текст из Room runtime AAR; копия поставляется
в APK как `assets/ROOM-LICENSE`. AndroidX SQLite AAR содержит тот же Apache-2.0.
Room использует системный SQLite Android, отдельный bundled SQLite не добавлен.

Точные артефакты Google Maven:

- https://dl.google.com/dl/android/maven2/androidx/room/room-runtime-android/2.8.5/room-runtime-android-2.8.5.pom
- https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-android/2.6.2/sqlite-android-2.6.2.pom
- https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-framework-android/2.6.2/sqlite-framework-android-2.6.2.pom

SHA-256 полученных AAR:

| Артефакт | SHA-256 |
|---|---|
| room-runtime-android 2.8.5 | `ab6f951f6e7b63ed419eaf740b34dbe51560532f78289fd9c5dadabf46401dba` |
| sqlite-android 2.6.2 | `514f8de4f7bdba2fa8d748d2b22fdcdfb623bd3770a667bf0adc0ad259f03ed2` |
| sqlite-framework-android 2.6.2 | `b19125c7fff34222e0f380361fc179ab214e4d82e1a50b0c068ca26c851a6231` |

Версии закреплены в Gradle; схема Room экспортируется в `app/schemas`.
Лицензии модели, recorder и остальных зависимостей остаются отдельными.
