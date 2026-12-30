description = "Kin model gateway on LangChain4j: any ChatModel or StreamingChatModel, with OpenAI and Ollama helpers"

base { archivesName.set("kin-langchain4j") }

dependencies {
    api(project(":kin-core"))
    api(libs.langchain4j)
    compileOnly(libs.langchain4j.open.ai)
    compileOnly(libs.langchain4j.ollama)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.logback)
}
