pluginManagement {
    repositories { mavenCentral() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
}
rootProject.name = "engineering-harness"
include("kernel", "storage", "execution", "electric-worker", "vlsi", "harness", "bench", "thermal")
