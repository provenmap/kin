plugins {
    base
}

allprojects {
    group = "com.provenmap.durableagents"
    version = "0.1.0-SNAPSHOT"
}

subprojects {
    apply(plugin = "java-library")

    repositories {
        mavenCentral()
    }

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(21))
        }
        withSourcesJar()
    }

    // Every jar carries the licence and notice.
    tasks.withType<Jar>().configureEach {
        from(rootProject.file("LICENSE")) { into("META-INF") }
        from(rootProject.file("NOTICE")) { into("META-INF") }
        manifest {
            attributes(
                "Implementation-Title" to project.name,
                "Implementation-Version" to project.version,
                "Automatic-Module-Name" to "com.provenmap.durableagents." + project.name.removePrefix("durable-agents-").replace('-', '.'),
            )
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(21)
        options.compilerArgs.addAll(listOf("-parameters", "-Xlint:unchecked", "-Xlint:deprecation"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        maxHeapSize = "1g"
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = providers.gradleProperty("showTestOutput").isPresent
        }
        // Tests that start Postgres or several cluster nodes share one machine; run test classes one at a time.
        maxParallelForks = 1
    }
}

// Library modules are published as Maven artifacts; the example, the Spring Boot sample and the documentation's snippets are not.
// ./gradlew publishToMavenLocal installs them in ~/.m2/repository for other projects on this machine.
// Publishing to Maven Central also needs signing, a project URL, source control and developers in the POM.
val notPublished = setOf("durable-agents-example", "durable-agents-spring-boot-sample", "docs-snippets")
val libraryModules = subprojects.filter { it.name !in notPublished }
configure(libraryModules) {
    apply(plugin = "maven-publish")

    extensions.configure<JavaPluginExtension> {
        withJavadocJar()
    }

    tasks.withType<Javadoc>().configureEach {
        (options as StandardJavadocDocletOptions).apply {
            encoding = "UTF-8"
            addStringOption("Xdoclint:none", "-quiet")
        }
    }

    extensions.configure<PublishingExtension> {
        publications {
            create<MavenPublication>("maven") {
                from(components["java"])
                // Write the resolved versions into the POM, so Maven users get the versions this build was tested with.
                versionMapping {
                    usage("java-api") { fromResolutionOf("runtimeClasspath") }
                    usage("java-runtime") { fromResolutionResult() }
                }
                pom {
                    name.set(project.name)
                    description.set(provider { project.description })
                    licenses {
                        license {
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("repo")
                        }
                    }
                }
            }
        }
    }
}

// One Javadoc site for every library module, for the documentation site's API reference.
// Entities and messages in the "internal" packages are left out.
tasks.register<Javadoc>("apiDocs") {
    description = "Writes the API reference of all library modules into website/static/api"
    group = "documentation"
    val mains = libraryModules.map { it.extensions.getByType<SourceSetContainer>()["main"] }
    mains.forEach { main ->
        source(main.allJava.matching {
            exclude("**/internal/**", "com/provenmap/durableagents/grpc/v1/**")
        })
        classpath += main.output + main.compileClasspath
    }
    setDestinationDir(file("website/static/api"))
    javadocTool.set(project(":durable-agents-core").extensions.getByType<JavaToolchainService>().javadocToolFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    })
    (options as StandardJavadocDocletOptions).apply {
        encoding = "UTF-8"
        windowTitle = "Durable Agents API"
        docTitle = "Durable Agents for Java, version ${project.version}"
        noTimestamp(true)
        addStringOption("Xdoclint:none", "-quiet")
    }
}
