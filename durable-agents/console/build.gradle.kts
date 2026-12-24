description = "Durable Agents console: approvals, controls, policies and audit for the people who run an application"

base { archivesName.set("durable-agents-console") }

dependencies {
    api(project(":durable-agents-core"))
    api(project(":durable-agents-governance"))
    api(libs.pekko.http)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}

// The front end (console/frontend, TypeScript with Vite and Preact) is built into
// src/main/resources/com/provenmap/durableagents/console/ui and that output is committed, so building the library needs no
// Node. After changing the front end, run `npm run build` in console/frontend.

// The front end bundled in this jar includes Preact and the Atkinson Hyperlegible typeface; their licences go with it.
tasks.named<Jar>("jar") {
    from(file("licenses")) { into("META-INF/third-party") }
}

