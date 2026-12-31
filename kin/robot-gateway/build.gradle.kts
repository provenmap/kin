import com.google.protobuf.gradle.id

plugins {
    alias(libs.plugins.protobuf)
}

description = "Kin robot gateway: the RobotLink contract robots connect with, and a FleetConnector that serves it over gRPC"

base { archivesName.set("kin-robot-gateway") }

dependencies {
    api(project(":kin-core"))
    api(libs.grpc.protobuf)
    api(libs.grpc.stub)
    api(libs.protobuf.java)
    implementation(libs.grpc.netty.shaded)
    compileOnly(libs.javax.annotation)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testRuntimeOnly(libs.logback)
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}" }
    plugins {
        id("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}" }
    }
    generateProtoTasks {
        all().forEach { task ->
            task.plugins { id("grpc") }
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    // Generated code is not ours to lint.
    if (name == "compileJava") options.compilerArgs.removeAll(listOf("-Xlint:unchecked", "-Xlint:deprecation"))
}
