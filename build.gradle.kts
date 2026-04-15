val kotlinVersion: String by project
val ktorVersion: String by project
val exposedVersion: String by project
val logbackVersion: String by project
val flywayVersion: String by project
val hikariVersion: String by project
val postgresVersion: String by project
val lettuceVersion: String by project
val natsVersion: String by project
val mockkVersion: String by project
val testcontainersVersion: String by project
val kotlinxSerializationVersion: String by project
val kotlinxDatetimeVersion: String by project
val kotlinxCoroutinesVersion: String by project
val logstashEncoderVersion: String by project

plugins {
    kotlin("jvm") version "2.0.21"
    kotlin("plugin.serialization") version "2.0.21"
    id("io.ktor.plugin") version "2.3.13"
    id("com.github.johnrengelman.shadow") version "8.1.1"
}

group = "com.klevar"
version = "0.1.0"

application {
    mainClass.set("com.klevar.invoicerecon.ApplicationKt")

    val isDevelopment: Boolean = project.ext.has("development")
    applicationDefaultJvmArgs = listOf("-Dio.ktor.development=$isDevelopment")
}

repositories {
    mavenCentral()
}

dependencies {
    // Ktor Server
    implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-netty-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-cors-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-config-yaml:$ktorVersion")

    // Ktor Client (for ecosystem HTTP calls)
    implementation("io.ktor:ktor-client-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-client-cio-jvm:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation-jvm:$ktorVersion")

    // Serialization
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:$ktorVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$kotlinxSerializationVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:$kotlinxDatetimeVersion")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$kotlinxCoroutinesVersion")

    // Database — Exposed DSL + PostgreSQL + HikariCP
    implementation("org.jetbrains.exposed:exposed-core:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-dao:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-kotlin-datetime:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-json:$exposedVersion")
    implementation("org.postgresql:postgresql:$postgresVersion")
    implementation("com.zaxxer:HikariCP:$hikariVersion")

    // Flyway migrations
    implementation("org.flywaydb:flyway-core:$flywayVersion")
    implementation("org.flywaydb:flyway-database-postgresql:$flywayVersion")

    // Redis — Lettuce
    implementation("io.lettuce:lettuce-core:$lettuceVersion")

    // NATS JetStream
    implementation("io.nats:jnats:$natsVersion")

    // Logging
    implementation("ch.qos.logback:logback-classic:$logbackVersion")
    implementation("net.logstash.logback:logstash-logback-encoder:$logstashEncoderVersion")

    // Testing
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
    testImplementation("io.ktor:ktor-client-content-negotiation-jvm:$ktorVersion")
    testImplementation("io.ktor:ktor-client-mock-jvm:$ktorVersion")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5:$kotlinVersion")
    testImplementation("io.mockk:mockk:$mockkVersion")
    testImplementation("org.testcontainers:testcontainers:$testcontainersVersion")
    testImplementation("org.testcontainers:postgresql:$testcontainersVersion")
    testImplementation("org.testcontainers:junit-jupiter:$testcontainersVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$kotlinxCoroutinesVersion")
}

kotlin {
    jvmToolchain(21)
}

// --- E2E Test Source Set ---
sourceSets {
    create("e2eTest") {
        kotlin.srcDir("src/e2eTest/kotlin")
        resources.srcDir("src/e2eTest/resources")
        compileClasspath += sourceSets["main"].output
        runtimeClasspath += output + compileClasspath
    }
}

configurations["e2eTestImplementation"].extendsFrom(configurations["implementation"])
configurations["e2eTestImplementation"].extendsFrom(configurations["testImplementation"])
configurations["e2eTestRuntimeOnly"].extendsFrom(configurations["runtimeOnly"])
configurations["e2eTestRuntimeOnly"].extendsFrom(configurations["testRuntimeOnly"])

tasks.withType<Test> {
    useJUnitPlatform()
}

val e2eTest by tasks.registering(Test::class) {
    description = "Runs E2E tests against a running server."
    group = "verification"
    testClassesDirs = sourceSets["e2eTest"].output.classesDirs
    classpath = sourceSets["e2eTest"].runtimeClasspath
    useJUnitPlatform()

    // E2E tests should not run as part of regular `test` task
    mustRunAfter(tasks.test)
}

// Avoid duplicate resource conflicts for e2eTest source set
tasks.named<Copy>("processE2eTestResources") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.shadowJar {
    archiveBaseName.set("invoice-reconciliation-engine")
    archiveClassifier.set("all")
    mergeServiceFiles()
}

ktor {
    fatJar {
        archiveFileName.set("invoice-reconciliation-engine-all.jar")
    }
}
