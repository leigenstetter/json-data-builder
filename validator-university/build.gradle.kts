plugins {
    application
}

dependencies {
    api(project(":validator-core"))
    implementation(project(":validator-cli"))
    implementation(project(":validator-lsp"))

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("dev.jsonbuilder.university.UniversityLspKt")
}
