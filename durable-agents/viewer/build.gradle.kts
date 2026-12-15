description = "Durable Agents dev viewer: a read-only page with live workflow graphs, cluster, timelines and replay reports"

base { archivesName.set("durable-agents-viewer") }

dependencies {
    api(project(":durable-agents-core"))
    api(libs.pekko.http)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}
