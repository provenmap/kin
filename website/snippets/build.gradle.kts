plugins {
    application
}

description = "The Java code shown in the documentation site, compiled and run so that it cannot drift from the API"

dependencies {
    implementation(project(":kin-core"))
    implementation(project(":kin-postgres"))
    implementation(project(":kin-langchain4j"))
    implementation(project(":kin-mcp"))
    implementation(project(":kin-grpc"))
    implementation(project(":kin-robot-gateway"))
    implementation(project(":kin-robot-testkit"))
    implementation(project(":kin-vda5050"))
    implementation(project(":kin-viewer"))
    implementation(project(":kin-governance"))
    implementation(project(":kin-console"))
    implementation(project(":kin-console-mcp"))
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
    testImplementation(libs.grpc.inprocess)
}

application {
    mainClass.set(providers.gradleProperty("mainClass").orElse("quickstart.FirstAgent"))
}
