# Журнал разработки

## 2026-12-16 · Инвентаризация

Рабочая папка содержала только vendor/electric. Обнаружены Microsoft OpenJDK 17, локальный дистрибутив Gradle 8.13, Icarus 13.0, Yosys 0.71+post, Z3 5.3.3 и Verilator 5.054. В PATH нет ngspice, eqy, sby, openroad и sta. Electric содержит исходники и GPL v3. Файл electric-9.08.1.jar имеет SHA-256 a4fabcedfb50cf8fb04d9e0f91be80c55c026f2f5c5b1214e493128f2b8e022c. Константа исходника Version.ELECTRIC_VERSION равна 9.08.

Проверены файлы и команды вывода версий. Интеграционные тесты пока не запускались. Следующий шаг — запуск StandAlone и исследование записи и чтения JELIB.
