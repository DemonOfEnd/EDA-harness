plugins { `java-library` }
dependencies {
    api(project(":kernel"))
    implementation(project(":storage"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}
