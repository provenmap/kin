description = "Durable Agents on Postgres: the R2DBC journal, snapshot and payload store tables, and a dev Postgres helper"

base { archivesName.set("durable-agents-postgres") }

dependencies {
    api(project(":durable-agents-core"))
    api(libs.pekko.persistence.r2dbc)
    api(libs.r2dbc.postgresql)

    // DevPostgres starts a throwaway Postgres for demos and tests. Add these at runtime to use it.
    compileOnly(libs.embedded.postgres)
    compileOnly(platform(libs.postgres.binaries.bom))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.embedded.postgres)
    testImplementation(platform(libs.postgres.binaries.bom))
    testRuntimeOnly(libs.postgres.binaries.darwin.arm64)
    testRuntimeOnly(libs.postgres.binaries.linux.arm64)
    testRuntimeOnly(libs.postgresql.jdbc)
    testRuntimeOnly(libs.logback)
}
