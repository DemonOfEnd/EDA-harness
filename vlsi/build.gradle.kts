plugins { `java-library` }
dependencies {
    api(project(":kernel"))
    implementation(project(":execution"))
    implementation(project(":storage"))
    implementation(project(":electric-worker"))
}

// Engine changes outside Gradle's dependency graph must never reuse a prior verification run.
tasks.test {
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}
