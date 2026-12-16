plugins { application }
application { mainClass.set("org.openjdk.jmh.Main") }
dependencies {
    implementation(project(":storage"))
    implementation("org.openjdk.jmh:jmh-core:1.37")
    annotationProcessor("org.openjdk.jmh:jmh-generator-annprocess:1.37")
}
