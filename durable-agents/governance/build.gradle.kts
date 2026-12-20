description = "Durable Agents governance: a live policy shared by every node (autonomy, rules, limits, budgets, switches, rollouts, hooks), roles and scopes for every control, second review and scheduled changes, and the audit log"

base { archivesName.set("durable-agents-governance") }

dependencies {
    api(project(":durable-agents-core"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}
