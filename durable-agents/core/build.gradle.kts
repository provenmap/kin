description = "Durable Agents core: agents, durable workflows, tools, approvals, budgets, payload store and replay on Apache Pekko"

base { archivesName.set("durable-agents-core") }

dependencies {
    api(platform(libs.pekko.bom))
    api(libs.pekko.actor.typed)
    api(libs.pekko.cluster.typed)
    api(libs.pekko.cluster.sharding.typed)
    api(libs.pekko.persistence.typed)
    api(libs.pekko.persistence.query)
    api(libs.pekko.serialization.jackson)
    api(libs.pekko.stream)
    implementation(libs.pekko.slf4j)
    api(libs.jackson.databind)
    implementation(libs.jackson.yaml)
    implementation(libs.jsonata)
    implementation(libs.json.schema.validator)
    api(libs.otel.api)

    // Optional at runtime: the in-memory journal used by tests and quick starts.
    compileOnly(libs.pekko.persistence.testkit)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}
