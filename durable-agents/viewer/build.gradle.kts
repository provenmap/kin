description = "Durable Agents dev viewer: a read-only page with live workflow graphs, cluster, timelines and replay reports"

base { archivesName.set("durable-agents-viewer") }

dependencies {
    api(project(":durable-agents-core"))
    // Only for the demo scenario that changes a budget; the viewer works without governance installed.
    compileOnly(project(":durable-agents-governance"))
    testImplementation(project(":durable-agents-governance"))
    api(libs.pekko.http)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}
