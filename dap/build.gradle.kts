plugins { java }

dependencies {
    implementation(project(":core"))
    implementation(libs.lsp4j.debug)
    testImplementation(testFixtures(project(":core")))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

// gradlew :dap:test -Dtargetcore.debug.trace=true prints the debug link's traffic.
tasks.test {
    systemProperty("targetcore.debug.trace", providers.systemProperty("targetcore.debug.trace").getOrElse("false"))
}
