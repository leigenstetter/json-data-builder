plugins {
    application
}

dependencies {
    implementation(project(":validator-core"))
}

application {
    mainClass.set("dev.jsonbuilder.cli.MainKt")
}
