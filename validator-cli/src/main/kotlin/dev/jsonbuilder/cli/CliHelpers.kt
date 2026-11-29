package dev.jsonbuilder.cli

import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds

/**
 * Generic CLI helpers reusable across domain-specific CLIs.
 */
object CliHelpers {
    fun argValue(args: Array<String>, flag: String): String? {
        val idx = args.indexOf(flag)
        return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
    }

    fun watchFile(inputPath: Path, onModify: () -> Unit) {
        val watchService = FileSystems.getDefault().newWatchService()
        inputPath.parent.register(watchService, StandardWatchEventKinds.ENTRY_MODIFY)
        while (true) {
            val key = watchService.take()
            var changed = false
            for (event in key.pollEvents()) {
                val changedFile = event.context() as? Path ?: continue
                if (inputPath.fileName == changedFile) {
                    changed = true
                }
            }
            if (changed) {
                onModify()
            }
            if (!key.reset()) break
        }
    }
}
