plugins { java }

dependencies {
    implementation(project(":core"))
    implementation(libs.lsp4j)
    testImplementation(testFixtures(project(":core")))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

// The DAP and LSP gates start the same test node on ports 7777 and 7790: never at once.
tasks.test { mustRunAfter(":dap:test") }
