package eh.vlsi

import eh.execution.Tools
import java.io.File
import java.nio.file.Path

/** CLI integration tests and JVM engine tests accept the same operator search path. */
internal fun testTools(root: Path): Tools {
    val supplied = System.getenv("EH_TEST_TOOL_DIRS")
    val dirs = if (supplied == null) listOf(root.resolve(".work/bin"))
        else supplied.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
    require(dirs.all { it.isAbsolute }) { "Use absolute test tool directories" }
    return Tools(dirs)
}
