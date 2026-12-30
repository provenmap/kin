description = "Kin dev viewer: a read-only page with live workflow graphs, cluster, timelines and replay reports"

base { archivesName.set("kin-viewer") }

dependencies {
    api(project(":kin-core"))
    // Only for the demo scenario that changes a budget; the viewer works without governance installed.
    compileOnly(project(":kin-governance"))
    testImplementation(project(":kin-governance"))
    api(libs.pekko.http)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}
