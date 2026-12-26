pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "LegendaPtBr"

include(":app")
include(":whispercpplib")
project(":whispercpplib").projectDir = file("whispercpp/examples/whisper.android/lib")
