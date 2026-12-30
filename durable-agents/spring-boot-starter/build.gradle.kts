description = "Durable Agents Spring Boot starter: runs the runtime on the application's Postgres, finds @AgentTool methods on beans, and starts and stops with the application"

base { archivesName.set("durable-agents-spring-boot-starter") }

dependencies {
    api(project(":durable-agents-core"))
    api(project(":durable-agents-postgres"))

    // Versions come from Spring Boot's own list. An application's Spring Boot plugin or BOM decides them there.
    implementation(platform(libs.spring.boot.dependencies))
    annotationProcessor(platform(libs.spring.boot.dependencies))
    testImplementation(platform(libs.spring.boot.dependencies))

    api(libs.spring.boot.autoconfigure)
    // The database's address comes from spring.datasource.*, Testcontainers or Docker Compose.
    api(libs.spring.boot.jdbc)
    // Used when they are there.
    compileOnly(libs.spring.boot.health)
    compileOnly(project(":durable-agents-langchain4j"))
    annotationProcessor(libs.spring.boot.configuration.processor)
    annotationProcessor(libs.spring.boot.autoconfigure.processor)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.boot.starter.jdbc)
    testImplementation(libs.spring.boot.starter.webmvc)
    testImplementation(libs.spring.boot.starter.actuator)
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(project(":durable-agents-langchain4j"))
    testImplementation(libs.embedded.postgres)
    testImplementation(platform(libs.postgres.binaries.bom))
    testRuntimeOnly(libs.postgres.binaries.darwin.arm64)
    testRuntimeOnly(libs.postgres.binaries.linux.arm64)
    testRuntimeOnly(libs.postgresql.jdbc)
    testRuntimeOnly(libs.junit.launcher)
}
