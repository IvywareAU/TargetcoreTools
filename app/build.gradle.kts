plugins { java }

dependencies {
    implementation(project(":core"))
    implementation(project(":lsp"))
    implementation(project(":dap"))
    testImplementation(libs.lsp4j)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

// One executable jar, three entry points: java -jar targetcore-tools.jar lsp|dap|index <folder>
val fatJar = tasks.register<Jar>("fatJar") {
    description = "Builds targetcore-tools.jar with every runtime dependency merged in"
    archiveFileName.set("targetcore-tools.jar")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Main-Class" to "com.ivyware.targetcore.tools.app.Main",
            "Enable-Native-Access" to "ALL-UNNAMED",
        )
    }
    from(sourceSets.main.map { it.output })
    val runtime = configurations.runtimeClasspath
    dependsOn(runtime)
    from(runtime.map { cp -> cp.filter { it.name.endsWith(".jar") }.map { zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF")
    }
}
tasks.named("assemble") { dependsOn(fatJar) }

// The smoke test runs the packaged jar as a child process.
tasks.named<Test>("test") {
    dependsOn(fatJar)
    val jar = fatJar.flatMap { it.archiveFile }
    inputs.file(jar)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dtargetcore.jar=" + jar.get().asFile.absolutePath) })
}
