package dev.jsonbuilder.lsp

import org.eclipse.lsp4j.launch.LSPLauncher

fun main() {
    val server = JsonBuilderLanguageServer()
    val launcher = LSPLauncher.createServerLauncher(server, System.`in`, System.out)
    server.connect(launcher.remoteProxy)
    launcher.startListening().get()
}
