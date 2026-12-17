plugins { `java-library` }
dependencies {
    api(project(":kernel"))
    implementation(project(":execution"))
    implementation(project(":storage"))
    implementation(project(":electric-worker"))
}
