package com.airtv.receiver.update

import java.io.File

internal object UpdateCache {
    fun prune(directory: File, installed: Long, version: (File) -> Long?) {
        directory.listFiles()?.forEach { file ->
            if (!file.isFile || file.extension != "apk" ||
                !(file.name.startsWith("FreeCast-TV-") || file.name.startsWith("local-update-"))) return@forEach
            val code = version(file) ?: return@forEach
            if (code <= installed) file.delete()
        }
    }
}
