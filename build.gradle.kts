// Shared conventions for every module: Java 25 toolchain, JUnit, native access for FFM.
// Each module applies `java` or `java-library` itself (so its script gets typed accessors).
subprojects {
    group = "com.ivyware.targetcore.tools"
    version = "0.1.0"

    repositories {
        mavenCentral()
        // Only the Targetcore Java binding (MSCS_JavaBindings, `mvn install`) comes from ~/.m2.
        mavenLocal { content { includeGroup("com.targetcore") } }
    }

    plugins.withType<JavaPlugin> {
        extensions.configure<JavaPluginExtension> {
            toolchain { languageVersion.set(JavaLanguageVersion.of(25)) }
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = true
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}
