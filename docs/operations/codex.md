# Локальное подключение к Codex

Соберите дистрибутив и проверьте JDK 17. Запускайте установленный скрипт приложения напрямую. Gradle при сборке пишет служебный текст в стандартный вывод, поэтому запускать MCP через `gradlew run` в конфигурации клиента нельзя.

```sh
./gradlew :harness:installDist
python3 scripts/codex_config.py --workspace "$PWD/.work/designs"
```

Команда печатает секцию TOML с абсолютными путями. Проверьте перечень каталогов исполняемых файлов. Используйте только доверенные установки. Добавьте секцию один раз в конфигурацию Codex на выбранном уровне доверия. Скрипт сам не записывает пользовательский конфиг и не читает данные входа. Пример для локального каталога `/opt/EngineeringHarness` приведён с условным расположением JDK.

```toml
[mcp_servers.engineering_harness]
command = "/opt/EngineeringHarness/harness/build/install/engineering-harness/bin/engineering-harness"
args = ["--workspace", "/opt/EngineeringHarness/.work/designs", "--electric", "/opt/EngineeringHarness/vendor/electric/electric-9.08.1.jar", "--tool-dir", "/opt/EngineeringHarness/.work/eda/bin", "--minimum-publish-mode", "STANDARD"]
cwd = "/opt/EngineeringHarness"
startup_timeout_sec = 120
tool_timeout_sec = 300

[mcp_servers.engineering_harness.env]
JAVA_HOME = "/opt/jdk17"
```

Поддерживаемые параметры описаны в [руководстве Codex по MCP](https://developers.openai.com/codex/mcp/). После обновления конфигурации запустите новую сессию и проверьте `codex mcp list --json`. Для нескольких одновременных серверов используйте разные каталоги состояния. Если нет доступа к серверу, сначала проверьте занятость `owner.lock`, пути JDK и право запуска скрипта. После подтверждения доступности вызовите `engine_capabilities`. Для длинных операций используйте `task_submit`, сохраняйте идентификатор и читайте `task_status`.

По умолчанию генератор задаёт минимальный режим публикации STANDARD. В тестовой среде можно явно указать `--minimum QUICK`. Для просмотра существующего проекта доступен `--read-only`, он скрывает операции изменения и не запускает диспетчер. Само открытие каталога штатно выполняет восстановление и миграции. Для независимого чтения снимка без запуска JVM используйте `scripts/verify_store.py`.

## Проверка без запроса к модели

```sh
python3 scripts/codex_probe.py
```

Утилита запускает установленный Codex CLI с отдельными временными HOME и CODEX_HOME, собственной конфигурацией и без передачи ключей из окружения. На macOS при наличии sandbox-exec вводится дополнительный запрет исходящих IP-соединений. Через [App Server](https://developers.openai.com/codex/app-server/) утилита создаёт временный контекст `thread/start`, читает `mcpServerStatus/list`, вызывает `mcpServer/tool/call` и отписывается. Вызовов `turn/start` нет. Тест использует официальный клиент, сервер Engineering Harness, Electric, Icarus и Yosys. Требуются актуальная версия CLI с этими методами и настроенные локальные движки.

В проверенном запуске 17 декабря 2026 года CLI 0.177.4 обнаружил 26 инструментов. Через клиент созданы проект и инвертор, получены подтверждения повторного чтения и функциональных проверок, прочитана опубликованная ревизия и экспортирован JELIB. SHA-256 файла — `cf0beecbe1730c5f53aa59bffffb18de04c6484ce975a3b19c15a9d5a1e5270f`. Это тест транспорта и вызова инструментов. Он не измеряет качество ответов модели, токены или оплату.
