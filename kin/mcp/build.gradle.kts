description = "Kin MCP support: use tools from MCP servers, and publish tools as an MCP endpoint"

base { archivesName.set("kin-mcp") }

dependencies {
    api(project(":kin-core"))
    api(libs.pekko.http)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testRuntimeOnly(libs.logback)
}
