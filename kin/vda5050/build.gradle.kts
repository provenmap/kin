description = "Kin VDA 5050 connector: a FleetConnector that sends orders to AGVs and reads their state over MQTT"

base { archivesName.set("kin-vda5050") }

dependencies {
    api(project(":kin-core"))
    // Only PahoMqttLink needs it; an application with its own MQTT client implements MqttLink instead.
    api(libs.paho.mqttv3)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.pekko.actor.testkit.typed)
    testImplementation(libs.pekko.persistence.testkit)
    testImplementation(libs.moquette.broker) {
        // The tests log through logback.
        exclude(group = "org.slf4j", module = "slf4j-reload4j")
        exclude(group = "ch.qos.reload4j")
    }
    testRuntimeOnly(libs.logback)
}
