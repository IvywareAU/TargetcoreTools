plugins { java }

dependencies {
    implementation(project(":core"))
    implementation(project(":lsp"))
    implementation(project(":dap"))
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
