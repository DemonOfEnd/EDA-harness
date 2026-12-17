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
    implementation("io.modelcontextprotocol.sdk:mcp:2.2.1")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")
}
tasks.named<JavaExec>("run") { standardInput = System.`in` }
tasks.processResources {
    from(rootProject.file("benchmarks/physical")) {
        include("chain.v", "chain.sdc", "chain.tcl", "route.tcl", "tutorial.lib", "tutorial.lef")
        into("eh/bench/physical")
    }
}
