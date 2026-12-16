import java.security.MessageDigest
import java.util.HexFormat

plugins { `java-library` }

val electric = rootProject.file("vendor/electric/electric-9.08.1.jar")
dependencies { compileOnly(files(electric)) }

tasks.compileJava {
    doFirst {
        check(electric.isFile) { "Provide the Electric JAR as described in README.md" }
        val digest = MessageDigest.getInstance("SHA-256").digest(electric.readBytes())
        check(HexFormat.of().formatHex(digest) == "a4fabcedfb50cf8fb04d9e0f91be80c55c026f2f5c5b1214e493128f2b8e022c") {
            "Unexpected Electric build. Verify the pinned distribution."
        }
    }
}
