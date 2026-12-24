plugins {
    application
}

description = "The Java code shown in the documentation site, compiled and run so that it cannot drift from the API"

dependencies {
    implementation(project(":durable-agents-core"))
    implementation(project(":durable-agents-postgres"))
    implementation(project(":durable-agents-langchain4j"))
    implementation(project(":durable-agents-mcp"))
    implementation(project(":durable-agents-grpc"))
    implementation(project(":durable-agents-viewer"))
    implementation(project(":durable-agents-governance"))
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
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
}

application {
    mainClass.set(providers.gradleProperty("mainClass").orElse("quickstart.FirstAgent"))
}
