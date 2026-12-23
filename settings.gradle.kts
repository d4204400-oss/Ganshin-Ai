pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "AutonomousMultiGameAI"

include(
    ":ai-core",
    ":game-core",
    ":evolution-core",
    ":dev-engine",
    ":app"
)
