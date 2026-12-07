# LETHE Android

Нативный клиент Android для существующего сервера LETHE. Package: `app.lethe.android`.

- Android 10+ (API29), ARM64, target API35, совместимая упаковка для страниц 16 КБ.
- HTTPS/TCP через NaiveProxy; UDP/HTTP3 через Hysteria2/sing-box.
- Android VpnService + HEV SOCKS tunnel; собственный UID исключён из VPN,
  чтобы соединения движков и SSH не попадали обратно в туннель.
- IPv4 и IPv6 маршруты захватываются. DNS обрабатывается mapdns внутри HEV;
  синтетические A-адреса возвращаются в домены при отправке в SOCKS.
- Строгая проверка TLS и закреплённого SSH SHA256-отпечатка.
- Службы VPN и деплоя используют foreground notifications.
- Профиль хранится через Android Keystore AES-GCM, резервное копирование выключено.

## Сборка

Нужны JDK17+ (проверено JBR25), Android SDK platform37.0/build-tools36.0.0.
Сборка проверена Gradle9.6.0 / Android Gradle Plugin9.4.0.

На Windows запустите `BUILD-APK.ps1` (можно указать `-JavaHome` и `-AndroidSdk`).
Скрипт выполняет unit tests, Android lint, release build и проверку подписи.
Ключ подписи создаётся один раз вне исходников в соседней папке
`android-toolchain/signing`; сохраните эту папку для последующих обновлений APK.
Другой ключ подписи потребует удаления ранее установленного приложения.

Включённые native binaries и AAR проверяются по `native/engine-files.json`.
Инструкции восстановления и пересборки находятся в `native/ENGINE-INTEGRATION.md`.
HEV имеет minSdk29. Для sing-box используется собственная сборка с `with_quic`
и выравниванием ELF LOAD-сегментов на16КБ; скрипт сборки приложен.

## Перенос профиля Windows

В исходный архив персональный профиль и ключ не включены. В подписанном APK,
переданном пользователю, есть только зашифрованный `assets/bootstrap.lethe`.
Он создаётся через `tools/Export-WindowsProfile.ps1`:

```powershell
.\tools\Export-WindowsProfile.ps1 -Destination .\app\src\main\assets\bootstrap.lethe -KeyDestination .\profile-key.txt
```

Экспорт выполняйте под тем Windows-пользователем, который сохранил LETHE-профиль.
Программа читает `%LOCALAPPDATA%\LETHE-One`, расшифровывает DPAPI в памяти и
создаёт AES-256-CBC + HMAC-SHA256 конверт с отдельным случайным ключом.
PBKDF2-HMAC-SHA256:210000 итераций, случайные salt и IV. Секреты в вывод не пишутся.
После успешного импорта на Android используется отдельный ключ Android Keystore.
Не включайте `profile-key.txt` и signing keys в Git/архив исходников.

## Проверки и ограничения

JUnit покрывает SSH-проверки/планы/подтверждения и совместимость шифрования .NET→Java.
Дополнительно проверены генерация конфигов, `sing-box check`, ELF alignment,
lint и подпись APK. GUI smoke использует Android16/API36 без настоящих доступов.
Физический телефон не подключался; реальные TUN, VPN-трафик и SSH предстоит
проверить на устройстве. Во время сборки реальные операции на VPS не выполнялись.

## Компоненты и источники

- [Android VPN API](https://developer.android.com/develop/connectivity/vpn)
- [Android Keystore](https://developer.android.com/privacy-and-security/keystore)
- [NaiveProxy](https://github.com/klzgrad/naiveproxy)
- [sing-box](https://github.com/SagerNet/sing-box)
- [HEV SOCKS5 tunnel](https://github.com/heiher/hev-socks5-tunnel)
- [JSch](https://github.com/mwiede/jsch)
- [Bouncy Castle](https://www.bouncycastle.org/)

Версии, исходные URL и SHA256 находятся в lock-файлах `native/`.
Лицензии находятся в `vendor/licenses/` и включены в assets APK.
