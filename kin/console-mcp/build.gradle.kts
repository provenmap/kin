description = "Kin console over MCP: the console's views and controls as tools for an MCP client"

base { archivesName.set("kin-console-mcp") }

dependencies {
    api(project(":kin-console"))
    api(project(":kin-mcp"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}
