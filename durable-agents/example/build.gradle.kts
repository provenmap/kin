plugins {
    application
}

description = "Durable Agents example: a returns desk with two agents, one workflow and MCP tools, on embedded Postgres, with the dev viewer"

base { archivesName.set("durable-agents-example") }

dependencies {
    implementation(project(":durable-agents-core"))
    implementation(project(":durable-agents-governance"))
    implementation(project(":durable-agents-postgres"))
    implementation(project(":durable-agents-langchain4j"))
    implementation(project(":durable-agents-mcp"))
    implementation(project(":durable-agents-viewer"))
    implementation(project(":durable-agents-console"))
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
    mainClass.set("com.provenmap.durableagents.example.Main")
    applicationDefaultJvmArgs = listOf("-Xmx512m")
}

tasks.named<JavaExec>("run") {
    // Ctrl+C stops the example and the worker nodes it started.
    standardInput = System.`in`
    workingDir = rootProject.projectDir
}
