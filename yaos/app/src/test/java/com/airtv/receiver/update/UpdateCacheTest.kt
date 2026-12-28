package com.airtv.receiver.update

import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.rules.TemporaryFolder

class UpdateCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun removesOnlyInstalledOrOlderUpdatePackages() {
        val versions = mapOf("FreeCast-TV-0.5.26.apk" to 5026L, "local-update-123.apk" to 5027L,
            "FreeCast-TV-0.5.28.apk" to 5028L, "download.tmp.apk" to 5026L,
            "another.apk" to 5026L, "local-update-incomplete.apk" to null)
        versions.keys.forEach { folder.newFile(it) }
        UpdateCache.prune(folder.root, 5027) { versions[it.name] }
        assertEquals(setOf("FreeCast-TV-0.5.28.apk", "download.tmp.apk", "another.apk",
            "local-update-incomplete.apk"), folder.root.list().orEmpty().toSet())
    }
}
