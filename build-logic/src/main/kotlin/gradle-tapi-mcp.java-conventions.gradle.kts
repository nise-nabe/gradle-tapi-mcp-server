import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    java
}

group = "com.example"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val junitVersion = versionCatalog.findVersion("junit").get().requiredVersion
val kotestBom = versionCatalog.findLibrary("kotest.bom").get()
val kotestAssertionsCore = versionCatalog.findLibrary("kotest.assertions.core").get()

testing {
    suites {
        @Suppress("UnstableApiUsage")
        getByName<JvmTestSuite>("test") {
            useJUnitJupiter(junitVersion)
            dependencies {
                implementation(platform(kotestBom))
                implementation(kotestAssertionsCore)
            }
        }
    }
}
