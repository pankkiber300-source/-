# DX12 mod для Minecraft 26.3 (Fabric)

Порт [DirectXmod](https://github.com/366862732/DirectXmod) (xiaozi Graphics Development Team, Apache 2.0) с Minecraft 26.2 на 26.3.
Добавляет нативный бэкенд Direct3D 12 к встроенным бэкендам OpenGL/Vulkan.

## Изменения относительно оригинала
- Цель — Minecraft 26.3, Fabric Loader 0.19.5, Fabric API 0.161.0+26.3, Loom 1.17, Gradle 9.6.0.
- Убраны диагностические и профилировочные миксины (меньше точек, которые ломаются при обновлении игры).
- Автосборка через GitHub Actions: DLL на Windows (MSVC), jar на Linux. Готовый jar появляется в релизе `dx12-latest`.

## Установка
1. Windows 10/11, видеокарта с поддержкой DirectX 12.
2. Установи Fabric Loader для 26.3 и Fabric API.
3. Скачай `gl4dx12-*.jar` из релиза **dx12-latest** и положи его в `.minecraft/mods`.
4. Запусти игру. DX12 пробуется первым; если не запустится, игра сама откатится на OpenGL или Vulkan.

## Если что-то не так
Пришли `logs/latest.log` (и `crash-reports/*.txt`, если игра вылетела).
Подробный лог: перед запуском задай переменную окружения `DX12_LOG_VERBOSE=1` (дополнительно пишет в `%TEMP%\dx12-native.log`).
