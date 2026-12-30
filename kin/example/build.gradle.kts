plugins {
    application
}

description = "Kin example: a returns desk with two agents, one workflow and MCP tools, on embedded Postgres, with the dev viewer"

base { archivesName.set("kin-example") }

dependencies {
    implementation(project(":kin-core"))
    implementation(project(":kin-governance"))
    implementation(project(":kin-postgres"))
    implementation(project(":kin-langchain4j"))
    implementation(project(":kin-mcp"))
    implementation(project(":kin-viewer"))
    implementation(project(":kin-console"))
    implementation(libs.langchain4j.ollama)
    implementation(libs.langchain4j.open.ai)
    implementation(libs.embedded.postgres)
    implementation(platform(libs.postgres.binaries.bom))
    runtimeOnly(libs.postgres.binaries.darwin.arm64)
    runtimeOnly(libs.postgres.binaries.linux.arm64)
    runtimeOnly(libs.postgresql.jdbc)
    runtimeOnly(libs.logback)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
}

application {
    mainClass.set("com.provenmap.kin.example.Main")
    applicationDefaultJvmArgs = listOf("-Xmx512m")
}

tasks.named<JavaExec>("run") {
    // Ctrl+C stops the example and the worker nodes it started.
    standardInput = System.`in`
    workingDir = rootProject.projectDir
}
