# Engineering Harness

Локальный MCP-сервер для работы с инженерными проектами из Codex и других клиентов. Клиент задаёт требования и выбирает действия. Сервер строит схему, запускает проверки и публикует ревизию только после получения обязательных подтверждений. Для этого не нужны ключ модели, облачный сервис или отдельный платный LLM API.

Основной маршрут создаёт комбинационные КМОП-схемы в Electric VLSI. Поддерживаются 11 встроенных функций и [полные таблицы](docs/verification/tables.md) с 1–4 входами и 1–3 выходами. Доступны редактирование транзисторов, иерархия, JELIB, генерация layout, GDSII, SPICE, расчёт задержки, мощности и площади. Для [тепловых сетей](docs/specifications/thermal.md) есть отдельный модуль с двумя решателями. [VLSI-Bench](docs/benchmarks/vlsi.md) проверяет встроенные RTL-проекты от логических элементов до учебной SoC.

## Первый запуск

Нужны JDK 17 с настроенным `JAVA_HOME`, Python 3.11+ с `tarfile.data_filter`, Git и curl. Команды рассчитаны на POSIX, запуск из корня проекта без пробелов в пути. Скрипт цифровых инструментов поддерживает macOS и Linux на x86_64 и arm64. Оставьте минимум 7 ГиБ для распаковки комплекта и дополнительное место для Gradle и результатов.

Следующие команды получают внешние файлы и сверяют их с закреплёнными SHA-256. Архив Electric находится в `vendor/electric`, остальные зависимости и кэши остаются в рабочем каталоге. Установка в систему не требуется.

```sh
export GRADLE_USER_HOME="$PWD/.work/gradle"
export PYTHONDONTWRITEBYTECODE=1
python3 scripts/fetch.py electric
python3 scripts/digital_tools.py
export EH_TEST_TOOL_DIRS="$PWD/.work/digital/bin"
export PATH="$EH_TEST_TOOL_DIRS:$PATH"
./gradlew --max-workers=2 :harness:installDist
python3 scripts/distribution_test.py
```

Проверьте сервер без подключения модели. Для каждого запуска используйте отдельное пустое хранилище.

```sh
RUN=$(mktemp -d "$PWD/.work/first-XXXXXXXX")
python3 scripts/protocol_test.py --workspace "$RUN"
python3 scripts/verify_store.py "$RUN" --minimum STANDARD
```

Первый сценарий открывает `inverter`, создаёт INV, сохраняет JELIB и читает его в другой JVM. Затем Icarus и Yosys проверяют схему. Сценарий изменяет ширину pMOS, проверяет конфликт, восстанавливает контрольную точку и импортирует исходный файл в `mirror`. В `$RUN/exports` останутся `design.jelib`, `design.spi` и `switches.v`. Итоговый аудит должен подтвердить три публикации в `inverter` и одну в `mirror`.

## Подключение к Codex

```sh
python3 scripts/codex_config.py --workspace "$PWD/.work/designs"
python3 scripts/codex_probe.py
```

Первая команда печатает TOML для проверки оператором. Вторая использует установленный Codex CLI и временную конфигурацию для реального вызова MCP без запуска модели. Пользовательская конфигурация не изменяется. [Инструкция подключения](docs/operations/codex.md) описывает параметры запуска и проверку доступности.

Для первого проекта вызовите `engine_capabilities`, затем `project_open` с аргументом `{"project":"demo"}`. В пустом проекте передайте `design_create` следующие аргументы.

```json
{"project":"demo","name":"inv","gate":"INV","idempotencyKey":"initial","mode":"STANDARD"}
```

Проверьте `verification.accepted`. Сохраните `publication.revision` для следующего изменения и `publication.proof` для `evidence_read` или `project_context`. Повтор того же запроса с тем же ключом возвращает исходный результат. Для другого изменения нужен новый ключ и актуальный `base`. [Справочник MCP](docs/protocols/mcp.md) содержит схемы операций, очередь и коды ошибок.

## Полная проверка

Для аналогового расчёта и статического временного анализа нужны ngspice и OpenSTA. Требования к компиляторам и автономной установке описаны в [руководстве по движкам](docs/operations/engines.md).

```sh
python3 scripts/build_engines.py ngspice sta
export EH_TEST_TOOL_DIRS="$PWD/.work/digital/bin:$PWD/.work/eda/bin"
export PATH="$EH_TEST_TOOL_DIRS:$PATH"
./gradlew --max-workers=2 clean test :harness:installDist :bench:installDist
python3 scripts/distribution_test.py --test-results
python3 scripts/tables_test.py
python3 scripts/rail_faults_test.py
python3 scripts/evidence_test.py
python3 scripts/evidence_test.py --all-presets
python3 scripts/bench_test.py T1 T2 T3 T4 T5 T6 T7
```

Для `python3 scripts/bench_test.py PHYSICAL` требуется также OpenROAD. [Сценарий CI](.github/workflows/verification.yml) перечисляет остальные проверки. [Методика измерений](docs/benchmarks/performance.md) описывает тест графа, JMH и длительную нагрузку. Десятичасовой тест запускается отдельно.

## Условия применения

- `QUICK` проверяет структуру и статическую логику. `STANDARD` добавляет моделирование ключей и SAT. `RESEARCH` требует также переходного процесса и трёх модельных точек. `SIGN_OFF` проверяет неизменяемую опубликованную схему с layout, включая DRC, NCC, GDSII, STA, EQY и SBY. [Границы методов](docs/verification/cmos.md) и [формат доказательств](docs/verification/evidence.md) определяют, что означает успешный результат.
- Используются учебные модели. Промышленный PDK, сертификация для производства и универсальный импорт произвольного HDL или библиотек Electric не входят в этот профиль.
- Рабочее хранилище принадлежит одному серверу. Ограничения процессов и ресурсов кооперативные. Для обработки недоверенных проектов нужна изоляция средствами ОС. См. [безопасность](docs/operations/security.md), [лимиты](docs/operations/resources.md) и [восстановление](docs/operations/recovery.md).

## Документация проекта

[Архитектура](ARCHITECTURE.md) · [План](MASTER_PLAN.md) · [Результаты проверок](DEVELOPMENT_STATUS.md) · [Изменения](CHANGELOG.md) · [Состав Git](docs/operations/source-control.md) · [Лицензия](LICENSE) · [Сторонние компоненты](THIRD_PARTY_NOTICES.md)
