package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import eh.vlsi.*
import eh.thermal.ThermalDispatch
import io.modelcontextprotocol.json.McpJsonDefaults
import io.modelcontextprotocol.json.McpJsonMapper
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpServerFeatures
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.serialization.json.*
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

class Options(args: Array<String>) {
    var workspace = Path.of(".engineering-harness").toAbsolutePath().normalize()
    var electric = Path.of("vendor/electric/electric-9.08.1.jar").toAbsolutePath().normalize()
    var limits: Limits? = null
    var readOnly = false
    var minimal = false
    var minimumPublishMode = Mode.QUICK
    var exchange: Path? = null
    var exchangeKey: Path? = null
    var workerOnce = false
    var maxCandidates = 5
    val tools = mutableListOf<Path>()

    init {
        var index = 0
        fun next(): Path = Path.of(args.getOrNull(index++) ?: fail(Code.INVALID_INPUT, "Missing option value")).toAbsolutePath().normalize()
        while (index < args.size) {
            when (val option = args[index++]) {
                "--workspace" -> workspace = next()
                "--exchange" -> exchange = next()
                "--exchange-key" -> exchangeKey = next()
                "--once" -> workerOnce = true
                "--electric" -> electric = next()
                "--tool-dir" -> tools.add(next())
                "--limits" -> {
                    val config = next()
                    ensure(Files.isRegularFile(config,java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "Regular limits file required" }
                    val data = Files.newInputStream(config,java.nio.file.LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(65537) }
                    ensure(data.size <= 65536,Code.RESOURCE_LIMIT) { "Limits file exceeds 64 KiB" }
                    limits = Canonical.parse<Limits>(data.decodeToString(throwOnInvalidSequence=true))
                }
                "--minimum-publish-mode" -> {
                    val value = args.getOrNull(index++)
                    minimumPublishMode = Mode.entries.firstOrNull { it != Mode.SIGN_OFF && it.name == value }
                        ?: fail(Code.INVALID_INPUT,"Expected QUICK, STANDARD or RESEARCH")
                }
                "--read-only" -> readOnly = true
                "--minimal" -> minimal = true
                "--max-candidates" -> maxCandidates = args.getOrNull(index++)?.toIntOrNull()?.takeIf { it in 2..64 }
                    ?: fail(Code.INVALID_INPUT, "Candidate budget must be 2..64")
                else -> fail(Code.INVALID_INPUT, "Unknown option $option")
            }
        }
        ensure(!minimal || exchange == null) { "The baseline adapter cannot dispatch tasks" }
        ensure((exchange == null) == (exchangeKey == null)) { "Specify both exchange directory and private key" }
    }

    fun transport(): FileExchange? = exchange?.let { FileExchange(it,exchangeKey!!) }
}

/** SDK 2.2 validates before invoking a handler. Preserve that validation and add our error contract. */
private class ErrorEnvelope(private val delegate: McpJsonMapper, private val window: RequestWindow) : McpJsonMapper by delegate {
    override fun writeValueAsString(value: Any?): String {
        if (value is McpSchema.JSONRPCResponse) {
            window.complete(value.id())
            val result = value.result() as? McpSchema.CallToolResult
            if (result?.isError() == true && result.structuredContent() == null) {
                val validation = result.content().filterIsInstance<McpSchema.TextContent>()
                    .any { it.text().startsWith("Tool (") && ") input validation failed:" in it.text() }
                val text = if (validation)
                    """{"ok":false,"error":{"code":"INVALID_INPUT","message":"Arguments do not match tool schema"}}"""
                else """{"ok":false,"error":{"code":"ENGINE_ERROR","message":"MCP tool execution failed"}}"""
                val content = McpSchema.CallToolResult.builder().addTextContent(text)
                    .structuredContent(delegate, text).isError(true).build()
                return delegate.writeValueAsString(McpSchema.JSONRPCResponse.result(value.id(), content))
            }
        }
        return delegate.writeValueAsString(value)
    }
}

private fun serve(gateway: Gateway, readOnly: Boolean, shutdown: CountDownLatch) {
    val output = System.out
    System.setOut(System.err)
    val window = RequestWindow(gateway.requestCapacity)
    val input = object : FilterInputStream(RpcFrames(System.`in`, output, window)) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            try {
                return super.read(b, off, len).also { if (it == -1) shutdown.countDown() }
            } catch (e: java.io.IOException) { shutdown.countDown(); throw e }
        }
        override fun close() { shutdown.countDown(); super.close() }
    }
    val mapper = ErrorEnvelope(McpJsonDefaults.getMapper(),window)
    val transport = StdioDispatch(mapper, input, output, shutdown::countDown)
    val tools = gateway.tools.filterNot { readOnly && it.write }.map { definition ->
        val tool = McpSchema.Tool.builder(definition.name, mapper, definition.input.schema.toString())
            .description(definition.description)
            .outputSchema(mapper, outputSchema(definition.name).toString())
            .build()
        McpServerFeatures.SyncToolSpecification.Builder().tool(tool).callHandler { exchange, request ->
            val response = try {
                val args = Canonical.codec.parseToJsonElement(mapper.writeValueAsString(request.arguments() ?: emptyMap<String, Any>())).jsonObject
                gateway.clientCapabilities = Canonical.codec.parseToJsonElement(mapper.writeValueAsString(exchange.clientCapabilities)).jsonObject
                val result = definition.call(args, readOnly)
                buildJsonObject { put("ok", true); put("data", result) }
            } catch (e: Exception) {
                val error = when (e) {
                    is HarnessFailure -> e
                    is IllegalArgumentException -> HarnessFailure(Code.INVALID_INPUT, "Invalid argument")
                    else -> {
                        System.err.println("engineering-harness ${definition.name} ${e.javaClass.simpleName}")
                        HarnessFailure(Code.INTERNAL, "Operation failed. Inspect local diagnostics.")
                    }
                }
                buildJsonObject {
                    put("ok", false)
                    putJsonObject("error") {
                        put("code", error.code.name)
                        put("message", error.message.take(1024))
                        error.details?.let { put("details", it) }
                    }
                }
            }
            val text = Canonical.render(response)
            McpSchema.CallToolResult.builder().addTextContent(text).structuredContent(mapper, text)
                .isError(!response.getValue("ok").jsonPrimitive.boolean).build()
        }.build()
    }
    val server = McpServer.sync(transport).serverInfo("engineering-harness", "0.1.0")
        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
        .requestTimeout(Duration.ofMinutes(5)).tools(tools).build()
    try { shutdown.await() } finally {
        try { server.closeGracefully() } finally { transport.stopProducer() }
    }
}

fun main(args: Array<String>) {
    // The SDK's normal startup log can echo client-provided strings.
    System.setProperty("org.slf4j.simpleLogger.defaultLogLevel","error")
    if ("--help" in args) {
        System.err.println("engineering-harness [--workspace DIR] [--electric JAR] [--tool-dir DIR] [--limits FILE] [--max-candidates N] [--minimum-publish-mode MODE] [--read-only] [--minimal] [--exchange DIR --exchange-key FILE]")
        System.err.println("engineering-harness maintain integrity --workspace DIR")
        System.err.println("engineering-harness maintain rebuild --workspace DIR --project ID")
        System.err.println("engineering-harness maintain collect --workspace DIR [--apply]")
        System.err.println("engineering-harness thermal-worker --exchange DIR --exchange-key FILE [--limits FILE] [--once]")
        return
    }
    if (args.firstOrNull() == "maintain") {
        try {
            println(Canonical.render(maintain(args.drop(1))))
        } catch (e: Exception) {
            val failure = e as? HarnessFailure
            System.err.println(Canonical.render(buildJsonObject {
                put("code",(failure?.code ?: Code.INTEGRITY).name)
                put("message",failure?.message ?: "Maintenance failed in ${e.javaClass.simpleName}")
            }))
            exitProcess(1)
        }
        return
    }
    if (args.firstOrNull() == "thermal-worker") {
        val options = Options(args.drop(1).toTypedArray())
        val transport = options.transport() ?: fail(Code.POLICY,"Worker requires an exchange and a private key")
        val dir = options.exchange!!.toRealPath()
        val governor = Governor(dir,options.limits ?: Limits.adaptive(Hardware.discover(dir)))
        val idle = Cancellation(governor.limits.taskSeconds)
        while (true) {
            if (options.workerOnce) idle.check()
            val processed = try { ThermalDispatch.workOnce(transport,governor) }
            catch (e: HarnessFailure) {
                if (e.code != Code.CANCELLED) throw e
                false
            }
            if (processed && options.workerOnce) return
            if (!processed) Thread.sleep(150)
        }
    }
    val options = Options(args)
    ensure(!options.workerOnce) { "--once applies only to thermal-worker" }
    options.exchange?.let { dir ->
        val workspace = options.workspace.toFile().canonicalFile.toPath()
        val exchange = dir.toRealPath()
        ensure(!exchange.startsWith(workspace) && !workspace.startsWith(exchange) &&
            !options.exchangeKey!!.toRealPath().startsWith(workspace),
            Code.POLICY) { "Keep the exchange and key outside the controller state tree" }
    }
    val hw = Hardware.discover(options.workspace.toFile().let { generateSequence(it) { f -> f.parentFile }.first { f -> f.exists() }.toPath() })
    val limits = options.limits ?: Limits.adaptive(hw)
    val shutdown = CountDownLatch(1)
    val exited = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread {
        shutdown.countDown()
        exited.await(10, java.util.concurrent.TimeUnit.SECONDS)
    })
    try {
        val policies = installedPolicies()
        Repository(options.workspace, limits.diskMiB * MIB, policies).use { repo ->
            val governor = Governor(repo.workspace.root, limits)
            ProcessRunner(governor, Tools(options.tools)).use { runner ->
                Gateway(repo, runner, options).use { gateway -> serve(gateway, options.readOnly, shutdown) }
            }
        }
    } finally { exited.countDown() }
    exitProcess(0)
}
