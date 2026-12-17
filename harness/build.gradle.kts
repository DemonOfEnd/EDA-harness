plugins { application }
application {
    mainClass.set("eh.harness.MainKt")
    applicationName = "engineering-harness"
}
dependencies {
    implementation(project(":kernel"))
    implementation(project(":storage"))
    implementation(project(":execution"))
    implementation(project(":vlsi"))
    implementation(project(":thermal"))
    implementation("io.modelcontextprotocol.sdk:mcp:2.2.1")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")
}
tasks.named<JavaExec>("run") { standardInput = System.`in` }
val vectors = layout.buildDirectory.dir("generated/rtl-vectors")
val generateVectors by tasks.registering(Exec::class) {
    val script = rootProject.file("benchmarks/rtl/oracles.py")
    inputs.file(script)
    outputs.dir(vectors)
    val python = providers.gradleProperty("python").orElse("python3")
    commandLine(python.get(),"-I","-B",script.absolutePath,vectors.get().asFile.absolutePath)
}

tasks.processResources {
    dependsOn(generateVectors)
    from(vectors) {
        include("t?.in", "t?.out")
        into("eh/bench/rtl")
    }
    from(rootProject.file("benchmarks/rtl")) {
        include("t?.sv", "memory.sv", "rv32.sv", "oracles.py")
        into("eh/bench/rtl")
    }
    from(rootProject.file("benchmarks/physical")) {
        include("chain.v", "chain.sdc", "chain.tcl", "route.tcl", "tutorial.lib", "tutorial.lef")
        into("eh/bench/physical")
    }
}
