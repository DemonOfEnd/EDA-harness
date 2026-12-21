# Сторонние компоненты

[LICENSE](LICENSE) содержит GNU GPL версии 3 для собственного кода Engineering Harness. Сторонние компоненты имеют отдельные условия. Этот перечень описывает зависимости проекта и места хранения их уведомлений. Для распространения собранного дистрибутива необходимо проверить условия конкретных включённых файлов и сохранить требуемые уведомления.

## Что поставляется с исходным кодом

Единственный сторонний бинарный файл Git — Gradle Wrapper 8.13. Лицензия Apache-2.0 находится внутри `gradle/wrapper/gradle-wrapper.jar` в `META-INF/LICENSE`, заголовки скриптов сохранены. [Контрольная сумма Wrapper](https://services.gradle.org/distributions/gradle-8.13-wrapper.jar.sha256) проверяется загрузчиком. Сам дистрибутив Gradle загружается по [свойствам Wrapper](gradle/wrapper/gradle-wrapper.properties).

Исходники Electric, сторонние библиотеки JVM, нативные компиляторы и готовые движки в Git не входят. [Правила репозитория](docs/operations/source-control.md) описывают проверку истории. Версии и контрольные суммы JVM-пакетов определены в `gradle.lockfile` модулей и [метаданных Gradle](gradle/verification-metadata.xml). Внешние загрузки движков описаны в [манифесте](scripts/dependencies.json).

## Исполняемый сервер

В `installDist` входят семь собственных JAR и 21 внешняя библиотека. Список для повторной сверки приведён в [runtimeClasspath](harness/gradle.lockfile). Команда `python3 scripts/distribution_test.py` проверяет состав и SHA-256 файлов внешних библиотек.

| Пакет | Версия | Основные условия |
|---|---|---|
| [MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk/releases) · mcp, mcp-core, mcp-json-jackson3 | 2.2.1 | MIT |
| Kotlin stdlib, JetBrains annotations | 2.2.21, 23.0.0 | Apache-2.0 |
| kotlinx-coroutines-core-jvm | 1.10.2 | Apache-2.0 |
| kotlinx-serialization-core-jvm и json-jvm | 1.9.0 | Apache-2.0 |
| Xerial sqlite-jdbc | 3.55.0.0 | Apache-2.0, отдельные уведомления ZENTUS и SQLite |
| Jackson annotations, core, databind, dataformat-yaml | 2.22, 3.2.1, 3.2.1, 3.2.1 | Apache-2.0 и вложенные уведомления, включая FastDoubleParser (MIT) |
| NetworkNT json-schema-validator, ITU | 3.0.8, 1.14.0 | Apache-2.0 |
| SnakeYAML Engine | 3.0.1 | Apache-2.0 |
| JSpecify | 1.0.1 | Apache-2.0 |
| Reactor Core | 3.9.0 | Apache-2.0 |
| Reactive Streams | 1.0.4 | MIT-0 |
| SLF4J API, SLF4J Simple | 2.0.20, 2.0.17 | MIT |

Дополнительные условия, авторство и уведомления находятся в POM и файлах `META-INF/LICENSE*` и `META-INF/NOTICE*` соответствующего пакета. В sqlite-jdbc входят нативные сборки SQLite. Сам код SQLite опубликован как public domain.

## Программы, вызываемые отдельно

| Компонент | Проверенная поставка | Условия и источник |
|---|---|---|
| [Electric VLSI](https://www.staticfreesoft.com/productsFree.html) | Архив GNU 9.08.1, строка движка 9.08 | GPL-3.0-or-later по заголовкам исходников. JAR запрашивается отдельно, полная копия исходников содержит 1 610 Java-файлов |
| Icarus Verilog и vvp | 14.0 devel, `8b25229ed` | GNU GPL v2, сведения в `LICENSE.iverilog` |
| Yosys, yosys-smtbmc | 0.71+164, `9e75a4385` | ISC, дополнительные условия библиотек и ABC в уведомлениях поставщика |
| EQY, SymbiYosys | `d35005d5`, `b21f7783` | ISC, `LICENSE.eqy` и `LICENSE.sby` |
| Z3 | 4.15.5 | MIT |
| [ngspice](https://ngspice.sourceforge.io/download.html) | 47 | Modified BSD. В `COPYING` указаны исключения для отдельных файлов и компонентов |
| [OpenSTA](https://github.com/The-OpenROAD-Project/OpenSTA/tree/a259399c861a807c2592f7097eafdc45338e234f) | 3.2.0, `a259399c` | GPL-3.0-or-later по заголовкам исходников и `LICENSE` |
| [OpenROAD](https://github.com/The-OpenROAD-Project/OpenROAD/tree/a944d9eab55f2e793d4c152f49cef06123d3bc96) | `a944d9ea` | Базовый проект BSD-3-Clause. Вложенные компоненты имеют собственные условия, включая OpenSTA `480a5f4e` |

Версии цифровых инструментов относятся к проверенному архиву Darwin x64 [OSS CAD Suite 2026-12-01](https://github.com/YosysHQ/oss-cad-suite-build/releases/tag/2026-12-01). В каталоге `.work/digital/license/` после установки находятся уведомления поставщика по отдельным пакетам. Комплект содержит дополнительные программы, в том числе не используемые сервером. Для другой платформы следует сверить именно её архив. Лицензия одного из движков не распространяется автоматически на весь комплект.

## Сборка, тесты и измерения

- JDK 17 предоставляется оператором, условия определяет поставщик JDK. Для компиляции применяется Kotlin 2.2.21 (Apache-2.0).
- JUnit Jupiter 5.13.4 использует EPL-2.0, Kotest Property 5.9.1 — Apache-2.0. Измерения используют JMH 1.37 под GPL-2.0 с Classpath Exception, jopt-simple 5.0.4 под MIT и Apache Commons Math 3.6.1 под Apache-2.0.
- Для локальной сборки OpenSTA закреплены Tcl 8.6.18 с условиями Tcl, CUDD 3.0.0 под BSD-3-Clause, Eigen 5.0.1 с основными условиями MPL-2.0 и исключениями из `COPYING.README`, SWIG 4.5.1 с условиями из `LICENSE`, `LICENSE-GPL` и `LICENSE-UNIVERSITIES`. Для сканеров используется [Flex 2.6.4](https://github.com/westes/flex/releases/tag/v2.6.4) с условиями [COPYING](https://github.com/westes/flex/blob/v2.6.4/COPYING) и отдельным уведомлением в [FlexLexer.h](https://github.com/westes/flex/blob/v2.6.4/src/FlexLexer.h). Отдельно закреплён архив GoogleTest 1.18.0 (BSD-3-Clause).
- Для OpenROAD предусмотрена сборка Bazel 9.3.2 (Apache-2.0). Входы сборки самого OpenROAD задаются также его файлами Bazel. Уведомления для этих компонентов проверяются в соответствующих исходных дистрибутивах.

Инструкции по выбору комплектов и повторной проверке приведены в [руководстве по движкам](docs/operations/engines.md).
