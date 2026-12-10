plugins {
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(libs.jtreesitter)
    implementation(libs.targetcore.java)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

// FakeDebugLink and canned node replies, shared with dap's tests.

// tree-sitter.dll and tree-sitter-cpp.dll, built with Visual Studio 2026 from pinned sources.
val nativesBuildDir = layout.buildDirectory.dir("natives-build")
val buildNatives = tasks.register<Exec>("buildNatives") {
    description = "Builds tree-sitter and tree-sitter-cpp DLLs (Windows x64, VS 2026)"
    val script = rootProject.file("natives/build-natives.ps1")
    val tsVersion = libs.versions.treeSitter.get()
    val cppVersion = libs.versions.treeSitterCpp.get()
    inputs.file(script)
    inputs.property("treeSitter", tsVersion)
    inputs.property("treeSitterCpp", cppVersion)
    outputs.dir(nativesBuildDir.map { it.dir("natives") })
    commandLine(
        "pwsh", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.absolutePath,
        "-BuildDir", nativesBuildDir.get().asFile.absolutePath,
        "-TreeSitterVersion", tsVersion, "-CppGrammarVersion", cppVersion,
    )
}

// Packaged as resources: natives/windows-x64/*.dll
sourceSets.main {
    resources.srcDir(files(nativesBuildDir).builtBy(buildNatives))
    resources.exclude("natives-src/**", "natives-obj/**")
}
