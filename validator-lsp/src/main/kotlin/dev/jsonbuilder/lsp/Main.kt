package dev.jsonbuilder.lsp

import dev.jsonbuilder.core.WorkspaceValidatorFactory
import org.eclipse.lsp4j.launch.LSPLauncher

fun launchLspServer(factory: WorkspaceValidatorFactory) {
    val server = JsonBuilderLanguageServer(factory)
    val launcher = LSPLauncher.createServerLauncher(server, System.`in`, System.out)
    server.connect(launcher.remoteProxy)
    launcher.startListening().get()
}
