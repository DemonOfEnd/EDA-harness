plugins { `java-library` }
dependencies {
    api(project(":kernel"))
    implementation("org.xerial:sqlite-jdbc:3.55.0.0")
}
tasks.test {
    systemProperty("test.classpath", sourceSets.test.get().runtimeClasspath.asPath)
}

tasks.register<JavaExec>("scaleGraph") {
    description = "Index, update and verify a streaming graph in a dedicated local workspace"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("eh.storage.GraphScale")
    maxHeapSize = "384m"
    jvmArgs("-XX:ActiveProcessorCount=1")
    args(providers.gradleProperty("vertices").orElse("100000").get(), rootProject.file(".work/scale").absolutePath)
}
