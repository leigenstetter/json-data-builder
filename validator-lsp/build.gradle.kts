plugins {
    application
}

dependencies {
    implementation(project(":validator-core"))
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j:0.22.0")
}

application {
    mainClass.set("dev.jsonbuilder.lsp.MainKt")
}
