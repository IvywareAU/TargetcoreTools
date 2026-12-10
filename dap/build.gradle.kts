plugins { java }

dependencies {
    implementation(project(":core"))
    implementation(libs.lsp4j.debug)
    testImplementation(testFixtures(project(":core")))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
