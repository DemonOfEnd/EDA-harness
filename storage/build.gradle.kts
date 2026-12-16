plugins { `java-library` }
dependencies {
    api(project(":kernel"))
    implementation("org.xerial:sqlite-jdbc:3.55.0.0")
}
