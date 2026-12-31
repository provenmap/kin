plugins {
    application
}

description = "Kin robot test kit: a scriptable robot that speaks RobotLink, an in-process gateway server, and a development server for client libraries"

base { archivesName.set("kin-robot-testkit") }

dependencies {
    api(project(":kin-robot-gateway"))
    api(libs.grpc.inprocess)
    implementation(libs.grpc.netty.shaded)
    // The development server keeps its journal in memory.
    implementation(libs.pekko.persistence.testkit)
    implementation(libs.pekko.cluster.typed)
    runtimeOnly(libs.logback)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
}

application {
    mainClass.set("com.provenmap.kin.robot.testkit.RobotDevServer")
    applicationName = "kin-robot-dev-server"
    applicationDefaultJvmArgs = listOf("-Dlogback.configurationFile=kin-robot-dev-server-logback.xml")
}

// Only the install directory is used; the archives would be published by mistake.
tasks.named("distZip") { enabled = false }
tasks.named("distTar") { enabled = false }
