plugins {
    alias(libs.plugins.spring.boot)
}

description = "A Spring Boot application that runs a support agent with Durable Agents. Not published."

dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    testImplementation(platform(libs.spring.boot.dependencies))
    implementation(project(":durable-agents-spring-boot-starter"))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.actuator)
    runtimeOnly(libs.postgresql.jdbc)
    // For a real model: start with --sample.model=ollama:llama3.2
    implementation(project(":durable-agents-langchain4j"))
    runtimeOnly(libs.langchain4j.ollama)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.embedded.postgres)
    testImplementation(platform(libs.postgres.binaries.bom))
    testRuntimeOnly(libs.postgres.binaries.darwin.arm64)
    testRuntimeOnly(libs.postgres.binaries.linux.arm64)
    testRuntimeOnly(libs.junit.launcher)
}

// The test starts the application the way it is deployed: java -jar, from the packaged jar.
tasks.named<Test>("test") {
    val jar = tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar")
    dependsOn(jar)
    systemProperty("sample.jar", jar.get().archiveFile.get().asFile.absolutePath)
    val launcher = javaLauncher.get()
    systemProperty("sample.java", launcher.executablePath.asFile.absolutePath)
}
