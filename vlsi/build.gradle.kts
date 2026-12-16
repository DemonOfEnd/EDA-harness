plugins { `java-library` }
dependencies {
    api(project(":kernel"))
    implementation(project(":execution"))
    implementation(project(":electric-worker"))
}
